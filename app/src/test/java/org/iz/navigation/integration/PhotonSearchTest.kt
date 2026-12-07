package org.iz.navigation.integration

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.runTest
import okhttp3.Headers
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Timeout
import org.iz.navigation.data.OsmRef
import org.iz.navigation.data.OsmType
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

class PhotonSearchTest {
    @Test fun everyServiceUnavailableUsesAFixedTransportHintAndOnlyTheOriginalValidDelay() = runTest {
        val deadline = Instant.ofEpochSecond(Instant.now().epochSecond + 300)
        val date = DateTimeFormatter.RFC_1123_DATE_TIME.format(deadline.atZone(ZoneOffset.UTC))
        val field = PhotonSearch::class.java.getDeclaredField("photonHttp").apply { isAccessible = true }
        val seenHints = java.util.concurrent.atomic.AtomicReference<List<String>>()
        val client = (field.get(null) as OkHttpClient).newBuilder().addInterceptor { chain ->
            chain.proceed(chain.request()).also { seenHints.set(it.headers.values("Retry-After")) }
        }.build()
        for (hint in listOf(null, "invalid", "\u0660", "00300", date)) {
            seenHints.set(emptyList())
            MockWebServer().use { server ->
                val headers = Headers.Builder()
                if (hint != null) headers.addUnsafeNonAscii("Retry-After", hint)
                server.enqueue(MockResponse().setResponseCode(503).setHeaders(headers.build()).setBody(""))
                server.enqueue(MockResponse().setResponseCode(200).setBody(collection()))
                val url = server.url("/api/")
                val photon = PhotonSearch(newCall = { client.newCall(it.newBuilder().url(url).build()) })
                val started = System.currentTimeMillis()
                val failure = runCatching { photon.search("Park Yolu") }.exceptionOrNull() as NearbyFailureException
                val finished = System.currentTimeMillis()
                val until = requireNotNull(failure.failure.waitUntilMillis)
                assertEquals(503, failure.failure.httpStatus)
                assertEquals(1, server.requestCount)
                assertEquals(listOf("60"), seenHints.get())
                if (hint == date) assertTrue(until in (deadline.toEpochMilli() - 1_000)..(deadline.toEpochMilli() + 1_000))
                else if (hint == "00300") assertTrue(until in (started + 300_000)..(finished + 300_000))
                else assertTrue(until in (started + 60_000)..(finished + 60_000))
            }
        }
    }

    @Test fun unavailableResponseConsumesOneHttpRequestAndKeepsTheWait() = runTest {
        val field = PhotonSearch::class.java.getDeclaredField("photonHttp").apply { isAccessible = true }
        val client = field.get(null) as OkHttpClient
        val cases = listOf("00" to 60L, "000120" to 120L, "2147483648" to 86_400L,
            "9".repeat(24) to 86_400L)
        for ((hint, expectedSeconds) in cases) {
            MockWebServer().use { server ->
                server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", hint))
                server.enqueue(MockResponse().setResponseCode(200).setBody(collection()))
                val localUrl = server.url("/api/")
                val photon = PhotonSearch(newCall = { request ->
                    client.newCall(request.newBuilder().url(localUrl).build())
                })
                val before = System.currentTimeMillis()
                val failure = runCatching { photon.search("Park Yolu") }.exceptionOrNull() as NearbyFailureException
                val after = System.currentTimeMillis()
                assertEquals(503, failure.failure.httpStatus)
                assertEquals(NearbyStage.HTTP, failure.failure.stage)
                val wait = expectedSeconds * 1_000
                assertTrue(requireNotNull(failure.failure.waitUntilMillis) in (before + wait)..(after + wait))
                val blocked = runCatching { photon.search("Park Yolu") }.exceptionOrNull() as NearbyFailureException
                assertEquals(NearbyCode.ND_SERVICE_WAIT, blocked.failure.code)
                assertEquals(1, server.requestCount)
            }
        }
    }

    @Test fun sendsOnlyEscapedTextAndLimitOnTheFixedHttpsEndpointAndCachesExactQuery() = runTest {
        val transport = Transport()
        val photon = PhotonSearch(transport::call) { 0L }
        val probe = DirectionsSearchProbe()
        val typed = "Pado &limit=99"
        photon.search(typed, probe.start(DirectionsSearchService.PHOTON))
        photon.search(typed, probe.start(DirectionsSearchService.PHOTON))
        val url = transport.calls.single().request().url
        assertEquals("GET", transport.calls.single().request().method)
        assertEquals("https", url.scheme)
        assertEquals("photon.komoot.io", url.host)
        assertEquals("/api/", url.encodedPath)
        assertEquals(setOf("q", "limit"), url.queryParameterNames)
        assertEquals(listOf("10"), url.queryParameterValues("limit"))
        assertEquals(typed, url.queryParameter("q"))
        assertNull(transport.calls.single().request().header("Authorization"))
        assertNull(transport.calls.single().request().header("Cookie"))
        assertEquals(listOf(false, true), probe.snapshot(DirectionsSearchResult.EMPTY, 0).attempts.map { it.fromCache })
        assertTrue(photon.search("geo:39.93,32.85").isEmpty())
        assertTrue(photon.search("39.93,32.85").isEmpty())
        assertEquals(1, transport.calls.size)
    }

    @Test fun explicitGeographyUsesDistinctFieldsAndRetainsOnlyLiteralValidNamedOsmPoints() = runTest {
        val transport = Transport()
        transport.body = collection(
            point(14170085798, "Keçiören Hamamı", city = "Keçiören", province = "Ankara"),
            point(2, "Keçiören Hamamı", city = "Çankaya", province = "Ankara"),
            point(3, "Keçiören Hamamı", city = "Keçiören", province = "Bolu"),
            point(4, "Keçiören Tokat Hamamı", city = "Keçiören", province = "Ankara"),
            point(5, "Keçiören Hamamı", city = "Keçiören", province = "Ankara", osmType = "unknown"),
            point(6, "Keçiören Hamamı", city = "Keçiören", province = "Ankara").replace("[32.85,39.93]", "[\"32.85\",39.93]"),
            point(14170085798, "Keçiören Hamamı", city = "Keçiören", province = "Ankara"),
        )
        val photon = PhotonSearch(transport::call)
        val probe = DirectionsSearchProbe()
        val result = photon.search("çiören Hama, Kecioren, Ankara", probe.start(DirectionsSearchService.PHOTON))
        assertEquals(listOf(OsmRef(OsmType.NODE, 14170085798L)), result.map { it.osmRef })
        assertEquals(39.93, result.single().latitude, 0.0)
        assertEquals(32.85, result.single().longitude, 0.0)
        val attempt = probe.snapshot(DirectionsSearchResult.RESULTS, 1).attempts.single()
        assertEquals(7, attempt.rawCount)
        assertEquals(1, attempt.filteredCount)
    }

    @Test fun protectsNetworkBudgetAndCarriesLongDemoCooldown() = runTest {
        val transport = Transport()
        var now = 0L
        val photon = PhotonSearch(transport::call) { now }
        transport.status = 503
        transport.retryAfter = "300"
        val server = runCatching { photon.search("Keçiören Hama") }.exceptionOrNull() as NearbyFailureException
        assertEquals(503, server.failure.httpStatus)
        assertTrue(requireNotNull(server.failure.waitUntilMillis) - System.currentTimeMillis() > 60_000L)
        now += 65_000L
        val blocked = runCatching { photon.search("Gabo") }.exceptionOrNull() as NearbyFailureException
        assertEquals(NearbyCode.ND_SERVICE_WAIT, blocked.failure.code)
        assertEquals(1, transport.calls.size)
        now += 240_000L
        transport.status = 200
        photon.search("Gabo")
        val limited = runCatching { photon.search("Anıtkabir") }.exceptionOrNull() as NearbyFailureException
        assertEquals(NearbyCode.ND_LOCAL_LIMIT, limited.failure.code)
        assertEquals(2, transport.calls.size)
    }

    @Test fun malformedDeepAndOversizedResponsesFailWithoutLeakingOrCaching() = runTest {
        val transport = Transport()
        var now = 0L
        val photon = PhotonSearch(transport::call) { now }
        val samples = listOf(
            "{private-url" to NearbyCode.ND_INVALID_RESPONSE,
            "[".repeat(65) + "0" + "]".repeat(65) to NearbyCode.ND_INVALID_RESPONSE,
            " ".repeat(128_001) to NearbyCode.ND_RESPONSE_LIMIT,
            collection(*Array(11) { point(it.toLong() + 1, "Gabo", "Ankara", "Ankara") }) to NearbyCode.ND_OBJECT_LIMIT,
        )
        for ((body, expected) in samples) {
            transport.body = body
            val failure = runCatching { photon.search("Gabo") }.exceptionOrNull() as NearbyFailureException
            assertEquals(expected, failure.failure.code)
            assertEquals(200, failure.failure.httpStatus)
            assertFalse(failure.toString().contains("private-url"))
            now += 3_000L
        }
        assertEquals(samples.size, transport.calls.size)
    }

    @Test fun cancellingAnInFlightRequestCancelsTheCallAndDoesNotPublishOrCacheALateResponse() = runTest {
        val transport = Transport()
        var now = 0L
        transport.defer = true
        val photon = PhotonSearch(transport::call) { now }
        val probe = DirectionsSearchProbe()
        val search = async(start = CoroutineStart.UNDISPATCHED) {
            photon.search("Gabo", probe.start(DirectionsSearchService.PHOTON))
        }
        val first = transport.calls.single()
        search.cancelAndJoin()
        assertTrue(first.isCanceled())
        first.respond(200, collection(point(4, "Gabo", "Çankaya", "Ankara")))
        val attempt = probe.snapshot(DirectionsSearchResult.EMPTY, 0).attempts.single()
        assertNull(attempt.rawCount)
        assertNull(attempt.failure)
        now += 3_000L
        transport.defer = false
        assertTrue(photon.search("Gabo").isEmpty())
        assertEquals(2, transport.calls.size)
    }

    @Test fun overpassRequiresBothOrderedAdministrativeProofsAndKeepsParentInTheCacheKey() = runTest {
        val venue = """{"type":"node","id":14170085798,"lat":39.93,"lon":32.85,"tags":{"name":"Keçiören Hamamı"}}"""
        val district = area(1001, "Keçiören", 8, 39.70, 32.60, 40.00, 33.00)
        val province = area(1002, "Ankara", 5, 39.30, 32.10, 40.40, 33.70)
        val elsewhere = area(1003, "Bolu", 5, 39.30, 30.10, 40.40, 32.60)
        val wrongLevel = area(1004, "Ankara", 9, 39.30, 32.10, 40.40, 33.70)
        val query = requireNotNull(SubstringPlaceSearch.from("Keçiören Hama, Keçiören, Ankara", null))
        assertTrue(query.matchesAddress("Keçiören Hamamı, Yakacık, Keçiören, Ankara, Türkiye"))
        assertFalse(query.matchesAddress("Keçiören Hamamı, Çankaya, Ankara, Türkiye"))
        assertFalse(query.matchesAddress("Keçiören Hamamı, Ankara, Keçiören, Türkiye"))
        assertTrue(query.overpassQuery().contains("nwr(area.scope)(area.province)"))
        assertTrue(query.overpassQuery().contains("rel(area.province)"))
        assertTrue(query.overpassQuery().contains(".parentChecked.u(t[\"admin_level\"])"))
        assertTrue(query.overpassQuery().contains(".regions.count(relations)==1"))

        var body = """{"elements":[$province,$district,$venue]}"""
        val cache = mutableMapOf<String, String>()
        var requests = 0
        val search = PartialNameOverpassSearch(Mutex(), { "https://fixture.invalid/overpass" }, cache::get, { key, json ->
            cache[key] = json
        }) { _, _ -> requests++; body }
        assertEquals(listOf(14170085798L), search.searchSubstring(query).map { it.osmRef!!.id })
        body = """{"elements":[$elsewhere,$district,$venue]}"""
        val otherParent = requireNotNull(SubstringPlaceSearch.from("Keçiören Hama, Keçiören, Bolu", null))
        assertTrue(runCatching { search.searchSubstring(otherParent) }.isFailure)
        assertEquals(2, requests)
        val noCache = PartialNameOverpassSearch(Mutex(), { "https://fixture.invalid/overpass" }, { null }, { _, _ -> }) { _, _ -> body }
        for (invalid in listOf(
            """{"elements":[$district,$venue]}""",
            """{"elements":[$wrongLevel,$district,$venue]}""",
            """{"elements":[$elsewhere,$district,$venue]}""",
        )) {
            body = invalid
            assertTrue(runCatching { noCache.searchSubstring(query) }.isFailure)
        }
    }

    private class Transport {
        val calls = mutableListOf<FakeCall>()
        var body = collection()
        var status = 200
        var retryAfter: String? = null
        var defer = false

        fun call(request: Request): Call = FakeCall(request) { call ->
            if (!defer) call.respond(status, body, retryAfter)
        }.also(calls::add)
    }

    private class FakeCall(private val request: Request, private val enqueueAction: (FakeCall) -> Unit) : Call {
        private var canceled = false
        private var callback: Callback? = null

        override fun request() = request
        override fun timeout(): Timeout = Timeout.NONE
        override fun isExecuted() = callback != null
        override fun isCanceled() = canceled
        override fun cancel() { canceled = true }
        override fun clone(): Call = FakeCall(request, enqueueAction)
        override fun execute(): Response = error("Expected a cancellable callback")
        override fun enqueue(responseCallback: Callback) {
            check(callback == null)
            callback = responseCallback
            enqueueAction(this)
        }

        fun respond(status: Int, body: String, retryAfter: String? = null) {
            val response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status)
                .message("fixture").body(body.toResponseBody())
            if (retryAfter != null) response.header("Retry-After", retryAfter)
            requireNotNull(callback).onResponse(this, response.build())
        }
    }

    private companion object {
        fun collection(vararg rows: String) = """{"type":"FeatureCollection","features":[${rows.joinToString(",")}]}"""

        fun point(id: Long, name: String, city: String, province: String, osmType: String = "N") =
            """{"type":"Feature","geometry":{"type":"Point","coordinates":[32.85,39.93]},"properties":{"name":"$name","district":"Yakacık","city":"$city","state":"$province","osm_type":"$osmType","osm_id":$id}}"""

        fun area(id: Long, name: String, level: Int, south: Double, west: Double, north: Double, east: Double) =
            """{"type":"relation","id":$id,"bounds":{"minlat":$south,"minlon":$west,"maxlat":$north,"maxlon":$east},"tags":{"name":"$name","boundary":"administrative","admin_level":"$level"}}"""
    }
}
