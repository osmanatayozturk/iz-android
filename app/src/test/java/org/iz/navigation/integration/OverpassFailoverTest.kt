package org.iz.navigation.integration

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import java.net.SocketTimeoutException
import java.time.Instant
import java.time.ZonedDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

class OverpassFailoverTest {
    @Test fun actual502RetriesIdenticalPostAtMirrorAndAccountsEachAttempt() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(502))
            server.enqueue(MockResponse().setResponseCode(200).setBody(EMPTY))
            val http = OkHttpClient.Builder().retryOnConnectionFailure(false).followRedirects(false).build()
            val f = Fixture()
            f.respond = { request ->
                http.newCall(request.newBuilder().url(server.url("/" + request.url.host)).build()).execute()
            }
            val probe = NearbyProbe()
            assertEquals(EMPTY, f.reader.query(QUERY, PRIMARY, probe))
            assertEquals(listOf(PRIMARY, MIRROR), f.urls)
            assertEquals(listOf("POST", "POST"), List(2) { server.takeRequest().method })
            assertEquals(listOf(QUERY, QUERY), f.requests.map { (it.body as FormBody).value(0) })
            assertEquals(2, f.budget.queries)
            assertEquals(EMPTY.toByteArray().size.toLong(), f.budget.bytes)
            assertTrue(f.budget.primaryUntil > f.now)
            assertEquals(200, probe.httpStatus)
            assertEquals("Dresel", probe.server)
        }
    }

    @Test fun specialEndpointDisabledMirrorAndExhaustedAttemptBudgetDoNotRetry() = runBlocking {
        for ((endpoint, enabled, maxAttempts) in listOf(
            Triple("https://custom.invalid/secure?secret=fixture", true, 2),
            Triple(PRIMARY, false, 2),
            Triple(PRIMARY, true, 1),
        )) {
            val f = Fixture(enabled)
            val probe = NearbyProbe()
            assertFailsWith<OsmServiceException> { f.reader.query(QUERY, endpoint, probe, maxAttempts) }
            assertEquals(listOf(endpoint), f.urls)
            assertEquals(1, f.budget.queries)
            assertEquals(if (endpoint == PRIMARY) "Overpass" else "Özel Overpass", probe.server)
            assertEquals(502, probe.httpStatus)
        }
    }

    @Test fun validEmptyMalformedAndHttpOtherThan502NeverRetry() = runBlocking {
        for (body in listOf(EMPTY, "", "{broken", """{"remark":"server failure","elements":[]}""")) {
            val f = Fixture()
            f.respond = { response(it, 200, body) }
            assertEquals(body, f.reader.query(QUERY, PRIMARY))
            assertEquals(listOf(PRIMARY), f.urls)
        }
        for (status in listOf(406, 429, 503, 504)) {
            val f = Fixture()
            f.respond = { response(it, status) }
            val probe = NearbyProbe()
            val error = assertFailsWith<OsmServiceException> { f.reader.query(QUERY, PRIMARY, probe) }
            assertEquals(listOf(PRIMARY), f.urls)
            assertEquals(status, probe.failure(error).httpStatus)
            assertEquals(status in listOf(406, 429), f.budget.cooldownUntil > f.now)
            assertEquals(0L, f.budget.primaryUntil)
        }
    }

    @Test fun primaryCooldownCanBypassOnlyThePrimaryAndNeverGlobalCooldownOrQuotas() = runBlocking {
        val f = Fixture()
        f.budget = OsmReadBudget(primaryUntil = f.now + 5000)
        f.respond = { response(it, 200, EMPTY) }
        assertEquals(EMPTY, f.reader.query(QUERY, PRIMARY, maxAttempts = 1))
        assertEquals(listOf(MIRROR), f.urls)
        assertEquals(1, f.budget.queries)

        val disabled = Fixture(false)
        disabled.budget = OsmReadBudget(primaryUntil = disabled.now + 5000)
        val disabledProbe = NearbyProbe()
        val waiting = assertFailsWith<OsmServiceException> { disabled.reader.query(QUERY, PRIMARY, disabledProbe) }
        assertEquals(NearbyCode.ND_SERVICE_WAIT, disabledProbe.failure(waiting).code)
        assertTrue(disabled.urls.isEmpty())

        for (capped in listOf(OsmReadBudget(queries = 90), OsmReadBudget(bytes = 9_000_000),
            OsmReadBudget(cooldownUntil = 60_000))) {
            val blocked = Fixture()
            blocked.budget = capped.copy(primaryUntil = blocked.now + 5000)
            assertFailsWith<OsmServiceException> { blocked.reader.query(QUERY, PRIMARY) }
            assertTrue(blocked.urls.isEmpty())
            assertEquals(capped.queries, blocked.budget.queries)
        }

        val last = Fixture()
        last.budget = OsmReadBudget(queries = 89)
        val probe = NearbyProbe()
        val error = assertFailsWith<OsmServiceException> { last.reader.query(QUERY, PRIMARY, probe) }
        assertEquals(listOf(PRIMARY), last.urls)
        assertEquals(90, last.budget.queries)
        val failure = probe.failure(error)
        assertEquals(NearbyCode.ND_LOCAL_LIMIT, failure.code)
        assertNull(failure.httpStatus)
    }

    @Test fun primary502BoundsSecondsAndDatesAndRetriesAtTheDeadline() = runBlocking {
        val date = ZonedDateTime.ofInstant(Instant.ofEpochMilli(90_001_000L), ZoneOffset.UTC)
            .format(DateTimeFormatter.RFC_1123_DATE_TIME)
        val validDate = DateTimeFormatter.RFC_1123_DATE_TIME.format(Instant.ofEpochMilli(301_000L).atZone(ZoneOffset.UTC))
        for ((retryAfter, deadline) in listOf("90000" to 86_401_000L, date to 86_401_000L,
            "300" to 301_000L, validDate to 301_000L, "60" to 61_000L,
            "+90000" to 61_000L, "9999999999999999999999999" to 86_401_000L)) {
            val f = Fixture(false)
            f.respond = {
                response(it, 502).newBuilder().header("Retry-After", retryAfter).build()
            }
            assertFailsWith<OsmServiceException> { f.reader.query(QUERY, PRIMARY) }
            assertEquals(deadline, f.budget.primaryUntil)
            assertEquals(0L, f.budget.cooldownUntil)
            f.now = deadline - 1
            assertFailsWith<OsmServiceException> { f.reader.query(QUERY, PRIMARY) }
            assertEquals(listOf(PRIMARY), f.urls)
            f.now = deadline
            f.respond = { response(it, 200, EMPTY) }
            assertEquals(EMPTY, f.reader.query(QUERY, PRIMARY))
            assertEquals(listOf(PRIMARY, PRIMARY), f.urls)
        }
    }

    @Test fun reopeningALegacyBudgetKeepsOneFixedRetryDeadline() = runBlocking {
        val first = Fixture()
        val original = OsmReadBudget(day = 1, queries = 5, bytes = 700, primaryUntil = Long.MAX_VALUE)
        first.now = 4 * 86_400_000L
        first.budget = OsmReadBudget.fromJson(original.toJson())
        val outsideCoverage = "[out:json];node(42);out;"
        assertFailsWith<OsmServiceException> { first.reader.query(outsideCoverage, PRIMARY) }
        val deadline = first.now + 86_400_000L
        assertEquals(original.copy(primaryUntil = deadline), first.budget)
        assertEquals(1, first.writes)
        assertTrue(first.urls.isEmpty())

        val reopened = Fixture()
        reopened.budget = OsmReadBudget.fromJson(first.budget.toJson())
        reopened.now = deadline - 1
        assertFailsWith<OsmServiceException> { reopened.reader.query(outsideCoverage, PRIMARY) }
        assertEquals(0, reopened.writes)
        assertTrue(reopened.urls.isEmpty())
        reopened.now = deadline
        reopened.respond = { response(it, 200, EMPTY) }
        assertEquals(EMPTY, reopened.reader.query(outsideCoverage, PRIMARY))
        assertEquals(listOf(PRIMARY), reopened.urls)
    }

    @Test fun directionsAllowanceAccountsPhysicalRequestsRatherThanOverpassInvocations() = runBlocking {
        val twoLeft = Fixture()
        twoLeft.respond = { if (twoLeft.urls.size == 1) response(it, 502) else response(it, 200, EMPTY) }
        val two = DirectionsRequestBudget()
        withContext(two) { assertEquals(EMPTY, twoLeft.reader.query(QUERY, PRIMARY)) }
        assertEquals(listOf(PRIMARY, MIRROR), twoLeft.urls)
        assertEquals(0, two.remaining)

        val oneLeft = Fixture()
        val one = DirectionsRequestBudget().apply { reserve() }
        withContext(one) {
            assertFailsWith<OsmServiceException> { oneLeft.reader.query(QUERY, PRIMARY) }
            assertFailsWith<OsmServiceException> { oneLeft.reader.query(QUERY, PRIMARY) }
        }
        assertEquals(listOf(PRIMARY), oneLeft.urls)
        assertEquals(0, one.remaining)
        assertEquals(1, oneLeft.budget.queries)
    }

    @Test fun secondAttemptGetsOnlyRemainingTimeAndItsOwnNetworkFailure() = runBlocking {
        val f = Fixture()
        f.respond = { request ->
            if (f.urls.size == 1) {
                f.elapsed += f.attemptMillis.first() / 2
                response(request, 502)
            } else throw SocketTimeoutException("sensitive host")
        }
        val probe = NearbyProbe()
        val error = assertFailsWith<SocketTimeoutException> { f.reader.query(QUERY, PRIMARY, probe) }
        assertEquals(listOf(PRIMARY, MIRROR), f.urls)
        assertTrue(f.attemptMillis.last() in 1 until f.attemptMillis.first())
        assertEquals("Dresel", probe.server)
        assertEquals(NearbyCode.ND_NETWORK_TIMEOUT, probe.failure(error).code)
        assertNull(probe.failure(error).httpStatus)
    }

    @Test fun noRetryAfterCancellationExpiredDeadlineOrFailedBudgetFinalization() = runBlocking {
        val cancelled = Fixture()
        cancelled.respond = { throw CancellationException("cancelled") }
        assertFailsWith<CancellationException> { cancelled.reader.query(QUERY, PRIMARY) }
        assertEquals(listOf(PRIMARY), cancelled.urls)
        assertEquals(1, cancelled.budget.queries)

        val obsolete = Fixture()
        obsolete.respond = {
            obsolete.current = false
            response(it, 502)
        }
        assertFailsWith<CancellationException> { obsolete.reader.query(QUERY, PRIMARY) }
        assertEquals(listOf(PRIMARY), obsolete.urls)

        val expired = Fixture()
        expired.respond = {
            expired.elapsed += expired.attemptMillis.first()
            response(it, 502)
        }
        assertFailsWith<SocketTimeoutException> { expired.reader.query(QUERY, PRIMARY) }
        assertEquals(listOf(PRIMARY), expired.urls)

        val badBudget = Fixture()
        badBudget.writeAllowed = { n -> n == 1 }
        assertFailsWith<IllegalStateException> { badBudget.reader.query(QUERY, PRIMARY) }
        assertEquals(listOf(PRIMARY), badBudget.urls)
    }

    private class Fixture(enabled: Boolean = true) {
        var budget = OsmReadBudget()
        var now = 1000L
        var elapsed = 1000L
        var current = true
        var writes = 0
        var writeAllowed: (Int) -> Boolean = { true }
        val requests = mutableListOf<Request>()
        val urls get() = requests.map { it.url.toString() }
        val attemptMillis = mutableListOf<Long>()
        var respond: (Request) -> Response = { response(it, 502) }
        val reader = OverpassRead(
            readBudget = { budget },
            writeBudget = {
                if (writeAllowed(++writes)) { budget = it; true } else false
            },
            execute = { error("Timed transport expected") },
            now = { now },
            mirrorEnabled = { enabled },
            executeWithin = { request, remaining, consume ->
                requests += request
                attemptMillis += remaining
                respond(request).use(consume)
            },
            isCurrent = { current },
            monotonicMillis = { elapsed },
        )
    }

    private companion object {
        suspend inline fun <reified T : Throwable> assertFailsWith(block: () -> Unit): T {
            val error = runCatching(block).exceptionOrNull()
            if (error is T) return error
            throw AssertionError("Expected ${T::class.java.simpleName}", error)
        }

        const val PRIMARY = "https://overpass-api.de/api/interpreter"
        const val MIRROR = "https://ovp.dresel.systems/api/interpreter"
        const val EMPTY = """{"elements":[]}"""
        val QUERY = osmEditorNearbyQuery(39.93, 32.85, setOf("amenity"))
        fun response(request: Request, status: Int, body: String = "") = Response.Builder()
            .request(request).protocol(Protocol.HTTP_1_1).code(status).message("fixture")
            .body(body.toResponseBody()).build()
    }
}
