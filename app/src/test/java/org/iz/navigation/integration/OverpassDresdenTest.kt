package org.iz.navigation.integration

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.BufferedSource
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.*
import org.junit.Test
import java.net.SocketTimeoutException
import org.iz.navigation.weather.WeatherCoordinate

class OverpassDresdenTest {
    @Test fun headerTimeoutStartsDresdenOnceWithOnlyTheRemainingTotalTime() = runBlocking {
        for (elapsedBeforeHeaders in listOf(1_500L, 7_000L)) {
            val f = Fixture()
            f.exchange = { request, consume ->
                if (f.calls.size == 1) {
                    f.elapsed += elapsedBeforeHeaders
                    throw OverpassHeadersTimedOut()
                }
                response(request, 200).use(consume)
            }
            assertEquals(EMPTY, f.reader.query(nearby(), PRIMARY))
            assertEquals(listOf(PRIMARY, DRESDEN), f.urls)
            assertEquals(listOf(20_000L, 20_000L - elapsedBeforeHeaders), f.calls.map { it.remaining })
            assertEquals(7_000L, f.calls.first().request.tag(OverpassHeaderWindow::class.java)?.millis)
            assertNull(f.calls.last().request.tag(OverpassHeaderWindow::class.java))
            assertEquals(listOf(nearby(), nearby()), f.calls.map { (it.request.body as FormBody).value(0) })
            assertEquals(2, f.budget.queries)
        }
    }

    @Test fun realNearbyAndBoundedPlaceQueriesQualifyButUnprovenFootprintsStayOnPrimary() = runBlocking {
        val box = requireNotNull(DirectionsViewbox.around(WeatherCoordinate(39.93, 32.85)))
        val named = requireNotNull(SubstringPlaceSearch.from("Keçiören Hama", box)).overpassQuery()
        val legacy = PartialNameMatcher("Gabo").overpassQuery(box)
        val escapedOptions = osmEditorNearbyQuery(39.93, 32.85, setOf("contact:website", "key.[quoted]"))
        for (query in listOf(nearby(), nearby(52.52, 13.40), escapedOptions, named, legacy)) {
            val f = Fixture()
            assertEquals(EMPTY, f.reader.query(query, PRIMARY))
            assertEquals(listOf(PRIMARY, DRESDEN), f.urls)
        }
        val unproven = listOf(
            nearby(35.68, 139.69),
            nearby(37.9999, 5.0),
            nearby(81.0, 20.0),
            nearby() + "nwr[amenity];out;",
            nearby().replace("around:100", "around:10000"),
            nearby().replace("out center tags qt;", "out geom;"),
            requireNotNull(SubstringPlaceSearch.from("Keçiören Hama, Keçiören, Ankara", null)).overpassQuery(),
            "[out:json][timeout:15];node(14170085798);out;",
        )
        for (query in unproven) {
            val f = Fixture()
            assertFailsWith<OsmServiceException> { f.reader.query(query, PRIMARY) }
            assertEquals(listOf(PRIMARY), f.urls)
            assertNull(f.calls.single().request.tag(OverpassHeaderWindow::class.java))
        }
    }

    @Test fun timeoutAfterHeadersPlainNetworkTimeoutAndUserCancellationNeverUseDresden() = runBlocking {
        val body = Fixture()
        body.exchange = { request, consume ->
            val stream = object : Source {
                override fun read(sink: Buffer, byteCount: Long): Long =
                    throw SocketTimeoutException("fixture body deadline")
                override fun close() = Unit
                override fun timeout(): Timeout = Timeout.NONE
            }.buffer()
            val brokenBody = object : ResponseBody() {
                override fun contentType() = null
                override fun contentLength() = -1L
                override fun source(): BufferedSource = stream
            }
            response(request, 200).newBuilder().body(brokenBody).build().use(consume)
        }
        assertFailsWith<SocketTimeoutException> { body.reader.query(nearby(), PRIMARY) }
        assertEquals(listOf(PRIMARY), body.urls)

        val plain = Fixture()
        plain.exchange = { _, _ -> throw SocketTimeoutException("fixture transport timeout") }
        assertFailsWith<SocketTimeoutException> { plain.reader.query(nearby(), PRIMARY) }
        assertEquals(listOf(PRIMARY), plain.urls)

        val cancelled = Fixture()
        cancelled.exchange = { _, _ -> throw CancellationException("fixture cancellation") }
        assertFailsWith<CancellationException> { cancelled.reader.query(nearby(), PRIMARY) }
        assertEquals(listOf(PRIMARY), cancelled.urls)
    }

    @Test fun directDresdenDuringPrimaryWaitStillRequiresProvenCoverage() = runBlocking {
        val inCoverage = Fixture()
        inCoverage.budget = OsmReadBudget(primaryUntil = 10_000L)
        inCoverage.exchange = { request, consume -> response(request, 200).use(consume) }
        assertEquals(EMPTY, inCoverage.reader.query(nearby(), PRIMARY, maxAttempts = 1))
        assertEquals(listOf(DRESDEN), inCoverage.urls)
        assertNull(inCoverage.calls.single().request.tag(OverpassHeaderWindow::class.java))

        val outside = Fixture()
        outside.budget = OsmReadBudget(primaryUntil = 10_000L)
        assertFailsWith<OsmServiceException> { outside.reader.query(nearby(35.68, 139.69), PRIMARY) }
        assertTrue(outside.calls.isEmpty())
    }

    @Test fun customEndpointAndSingleRemainingRequestReceiveNoHeaderWindowOrRetry() = runBlocking {
        for ((endpoint, remaining) in listOf(PRIMARY to 1, "https://fixture.invalid/api/interpreter" to 2)) {
            val f = Fixture()
            val allowance = DirectionsRequestBudget().apply { if (remaining == 1) reserve() }
            withContext(allowance) { assertFailsWith<OsmServiceException> { f.reader.query(nearby(), endpoint) } }
            assertEquals(listOf(endpoint), f.urls)
            assertNull(f.calls.single().request.tag(OverpassHeaderWindow::class.java))
            assertEquals(20_000L, f.calls.single().remaining)
            assertEquals(remaining - 1, allowance.remaining)
        }
    }

    @Test fun expiredTotalDuringHeaderTimeoutNeverOpensDresden() = runBlocking {
        val f = Fixture()
        f.exchange = { _, _ ->
            f.elapsed += 20_000
            throw OverpassHeadersTimedOut()
        }
        assertFailsWith<SocketTimeoutException> { f.reader.query(nearby(), PRIMARY) }
        assertEquals(listOf(PRIMARY), f.urls)
        assertEquals(1, f.budget.queries)
    }

    private data class Dispatch(val request: Request, val remaining: Long)

    private class Fixture {
        var elapsed = 1_000L
        var budget = OsmReadBudget()
        val calls = mutableListOf<Dispatch>()
        val urls get() = calls.map { it.request.url.toString() }
        var exchange: (Request, (Response) -> String) -> String = { request, consume ->
            response(request, if (calls.size == 1) 502 else 200).use(consume)
        }
        val reader = OverpassRead(
            readBudget = { budget },
            writeBudget = { budget = it; true },
            execute = { error("Timed transport expected") },
            now = { 1_000L },
            mirrorEnabled = { true },
            executeWithin = { request, remaining, read ->
                calls += Dispatch(request, remaining)
                exchange(request, read)
            },
            monotonicMillis = { elapsed },
        )
    }

    private companion object {
        const val PRIMARY = "https://overpass-api.de/api/interpreter"
        const val DRESDEN = "https://ovp.dresel.systems/api/interpreter"
        const val EMPTY = """{"elements":[]}"""

        fun nearby(lat: Double = 39.93, lon: Double = 32.85): String =
            osmEditorNearbyQuery(lat, lon, setOf("amenity", "shop", "leisure"))

        fun response(request: Request, status: Int): Response = Response.Builder()
            .request(request).protocol(Protocol.HTTP_1_1).code(status).message("fixture")
            .body(EMPTY.toResponseBody()).build()

        suspend inline fun <reified T : Throwable> assertFailsWith(block: () -> Unit): T {
            val error = runCatching(block).exceptionOrNull()
            if (error is T) return error
            throw AssertionError("Expected ${T::class.java.simpleName}", error)
        }
    }
}
