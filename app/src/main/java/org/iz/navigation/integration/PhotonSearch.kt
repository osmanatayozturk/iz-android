package org.iz.navigation.integration

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.iz.navigation.data.OsmRef
import org.iz.navigation.data.OsmType
import org.iz.navigation.data.SelectedOsmPlace
import org.iz.navigation.offline.OfflineJsonDepth
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Occasional, explicitly submitted place search. A request contains only the typed q and a fixed limit. */
internal class PhotonSearch(
    private val newCall: (Request) -> Call = photonHttp::newCall,
    private val elapsedMillis: () -> Long = { TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) },
) {
    private data class Cached(val expiresAt: Long, val page: PhotonPage)
    private class ServiceWait(var millis: Long? = null)

    private val lock = Mutex()
    private val cache = LinkedHashMap<String, Cached>(MAX_CACHE_ENTRIES, 0.75f, true)
    private val requestTimes = ArrayDeque<Long>()
    private var waitUntil: Long? = null

    suspend fun search(query: String, diagnostic: DirectionsSearchProbe.Read? = null): List<SelectedOsmPlace> {
        val search = PhotonQuery.from(query) ?: return emptyList()
        return lock.withLock {
            val context = coroutineContext
            context.ensureActive()
            val now = elapsedMillis()
            val key = cacheKey(search.text)
            val cached = cache[key]
            if (cached != null && now < cached.expiresAt) {
                diagnostic?.complete(true, cached.page.rawCount, cached.page.places.size)
                return@withLock cached.page.places
            }
            cache.remove(key)
            val probe = NearbyProbe()
            try {
                context[DirectionsRequestBudget]?.reserve()
                reserveRead(now)
                val url = PHOTON_ENDPOINT.newBuilder().addQueryParameter("q", search.text)
                    .addQueryParameter("limit", RESULT_LIMIT.toString()).build()
                val request = Request.Builder().url(url).header("User-Agent", osmUserAgent)
                    .tag(ServiceWait::class.java, ServiceWait())
                    .header("Accept", "application/geo+json, application/json").get().build()
                val page = execute(request, search, probe)
                context.ensureActive()
                val ttl = if (page.places.isEmpty()) EMPTY_CACHE_MILLIS else CACHE_MILLIS
                cache[key] = Cached(elapsedMillis() + ttl, page)
                if (cache.size > MAX_CACHE_ENTRIES) cache.remove(cache.keys.first())
                diagnostic?.complete(false, page.rawCount, page.places.size)
                page.places
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                context.ensureActive()
                val reason = probe.failure(failure)
                reason.waitUntilMillis?.let { deadline ->
                    waitUntil = elapsedMillis() + (deadline - System.currentTimeMillis()).coerceAtLeast(0L)
                }
                diagnostic?.fail(reason)
                throw NearbyFailureException(reason)
            }
        }
    }

    private fun reserveRead(now: Long) {
        val serviceWait = waitUntil
        if (serviceWait != null && now < serviceWait) throw NearbyFailureException(
            NearbyFailure(NearbyCode.ND_SERVICE_WAIT, NearbyStage.LIMITS,
                waitUntilMillis = System.currentTimeMillis() + (serviceWait - now),
                limits = listOf(NearbyLimit.SERVICE_WAIT)))
        while (requestTimes.firstOrNull()?.let { now - it >= HOUR_MILLIS } == true) requestTimes.removeFirst()
        val latest = requestTimes.lastOrNull()
        if (requestTimes.size >= REQUESTS_PER_HOUR || latest != null && now - latest < MIN_INTERVAL_MILLIS) {
            throw NearbyFailureException(NearbyFailure(NearbyCode.ND_LOCAL_LIMIT, NearbyStage.LIMITS,
                limits = listOf(NearbyLimit.QUERY_COUNT)))
        }
        requestTimes.addLast(now)
    }

    private suspend fun execute(request: Request, search: PhotonQuery, probe: NearbyProbe): PhotonPage =
        suspendCancellableCoroutine { continuation ->
            val call = newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resumeWithException(NearbyFailureException(probe.failure(e)))
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        val page = response.use {
                            if (!continuation.isActive) return
                            probe.httpStatus = it.code
                            if (!it.isSuccessful) {
                                val wait = when (it.code) {
                                    429 -> System.currentTimeMillis() + maxOf(DEMO_WAIT_MILLIS, retryAfterMillis(it))
                                    503 -> System.currentTimeMillis() +
                                        (request.tag(ServiceWait::class.java)?.millis ?: serviceWaitMillis(it))
                                    else -> null
                                }
                                val code = if (it.code == 429) NearbyCode.ND_SERVICE_WAIT else NearbyCode.ND_HTTP_REJECTED
                                throw NearbyFailureException(NearbyFailure(code, NearbyStage.HTTP, it.code, wait,
                                    if (wait == null) emptyList() else listOf(NearbyLimit.SERVICE_WAIT)))
                            }
                            probe.stage = NearbyStage.RESPONSE
                            val json = readLimitedWithProbe(it, MAX_RESPONSE_BYTES, probe) {
                                if (!continuation.isActive) throw CancellationException()
                            }
                            if (json.isBlank()) throw NearbyFailureException(
                                NearbyFailure(NearbyCode.ND_MISSING_RESPONSE, NearbyStage.RESPONSE, it.code))
                            probe.stage = NearbyStage.PARSER
                            parsePhotonPage(json, search)
                        }
                        if (continuation.isActive) continuation.resume(page)
                    } catch (cancelled: CancellationException) {
                        continuation.cancel(cancelled)
                    } catch (error: Exception) {
                        if (continuation.isActive)
                            continuation.resumeWithException(NearbyFailureException(probe.failure(error)))
                    }
                }
            })
        }

    private companion object {
        val PHOTON_ENDPOINT = "https://photon.komoot.io/api/".toHttpUrl()
        const val MIN_INTERVAL_MILLIS = 2_000L
        const val REQUESTS_PER_HOUR = 10
        const val HOUR_MILLIS = 60 * 60 * 1_000L
        const val DEMO_WAIT_MILLIS = 60 * 1_000L
        const val CACHE_MILLIS = 15 * 60 * 1_000L
        const val EMPTY_CACHE_MILLIS = 60 * 1_000L
        const val MAX_CACHE_ENTRIES = 32
        const val MAX_RESPONSE_BYTES = 128_000L

        val photonHttp = OkHttpClient.Builder()
            .callTimeout(6, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .followRedirects(false)
            .followSslRedirects(false)
            .addNetworkInterceptor { chain ->
                val response = chain.proceed(chain.request())
                if (response.code != 503) return@addNetworkInterceptor response
                // Keep only the app's duration on this call. OkHttp always sees a positive ASCII value.
                chain.request().tag(ServiceWait::class.java)?.millis = serviceWaitMillis(response)
                response.newBuilder().header("Retry-After", "60").build()
            }
            .build()

        fun serviceWaitMillis(response: Response): Long {
            val hint = response.header("Retry-After") ?: return DEMO_WAIT_MILLIS
            if (hint.isEmpty() || hint.any { it !in ' '..'~' }) return DEMO_WAIT_MILLIS
            if (hint.all { it in '0'..'9' }) {
                val digits = hint.trimStart('0')
                if (digits.isEmpty()) return DEMO_WAIT_MILLIS
                val seconds = digits.toLongOrNull() ?: Long.MAX_VALUE
                return seconds.coerceIn(60, 86_400) * 1_000L
            }
            // HTTP dates start with a weekday. Signed numbers and other invalid hints use the default.
            return if (hint.first().isLetter()) maxOf(DEMO_WAIT_MILLIS, retryAfterMillis(response))
                else DEMO_WAIT_MILLIS
        }

        fun cacheKey(query: String): String = MessageDigest.getInstance("SHA-256")
            .digest(query.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }
}

private const val RESULT_LIMIT = 10

private class PhotonQuery(val text: String, val name: SubstringNameMatcher, val areas: List<SubstringNameMatcher>) {
    companion object {
        fun from(input: String): PhotonQuery? {
            if (input.length > 200 || input.any { it.isISOControl() } || "://" in input ||
                input.trimStart().startsWith("geo:", ignoreCase = true)) return null
            val text = normalizeNominatimQuery(input)
            val terms = text.split(',').map(String::trim)
            if (terms.size > 5 || terms.any(String::isBlank) || !terms.first().any(Char::isLetter) ||
                terms.first().count(Char::isLetterOrDigit) < 3 ||
                terms.drop(1).any { !it.any(Char::isLetter) }) return null
            return PhotonQuery(text, SubstringNameMatcher(terms.first()), terms.drop(1).map(::SubstringNameMatcher))
        }
    }
}

private data class PhotonPage(val rawCount: Int, val places: List<SelectedOsmPlace>)

private val photonAreaProperties = listOf("locality", "district", "county", "city", "state", "country")

private fun parsePhotonPage(json: String, search: PhotonQuery): PhotonPage {
    val root = JSONObject(OfflineJsonDepth.requireSafe(json))
    require(root.opt("type") == "FeatureCollection" && !root.has("error") && !root.has("errors"))
    val features = root.getJSONArray("features")
    if (features.length() > RESULT_LIMIT) throw NearbyFailureException(
        NearbyFailure(NearbyCode.ND_OBJECT_LIMIT, NearbyStage.PARSER, limits = listOf(NearbyLimit.OBJECT_COUNT)))
    val places = (0 until features.length()).mapNotNull { index ->
        val feature = features.optJSONObject(index) ?: return@mapNotNull null
        if (feature.opt("type") != "Feature") return@mapNotNull null
        val properties = feature.optJSONObject("properties") ?: return@mapNotNull null
        val type = when (properties.opt("osm_type")) {
            "N" -> OsmType.NODE
            "W" -> OsmType.WAY
            "R" -> OsmType.RELATION
            else -> return@mapNotNull null
        }
        val id = (properties.opt("osm_id") as? Number)?.toString()?.toLongOrNull()
            ?.takeIf { it > 0 } ?: return@mapNotNull null
        val name = photonText(properties, "name")?.takeIf(search.name::matches) ?: return@mapNotNull null
        val geometry = feature.optJSONObject("geometry") ?: return@mapNotNull null
        if (geometry.opt("type") != "Point") return@mapNotNull null
        val coordinates = geometry.optJSONArray("coordinates") ?: return@mapNotNull null
        if (coordinates.length() !in 2..3 ||
            coordinates.length() == 3 && (coordinates.opt(2) as? Number)?.toDouble()?.isFinite() != true) return@mapNotNull null
        val lon = (coordinates.opt(0) as? Number)?.toDouble() ?: return@mapNotNull null
        val lat = (coordinates.opt(1) as? Number)?.toDouble() ?: return@mapNotNull null
        if (!validCoordinate(lat, lon)) return@mapNotNull null

        // Explicit comma-separated areas are checked against separate ordered administrative fields.
        // The name and address/street text cannot prove the locality of a place.
        val hierarchy = photonAreaProperties.mapNotNull { photonText(properties, it) }
            .distinctBy { SubstringNameMatcher(it).value }
        var nextArea = 0
        for (area in hierarchy) {
            if (search.areas.getOrNull(nextArea)?.matchesExactly(area) == true) nextArea++
        }
        if (nextArea != search.areas.size) return@mapNotNull null
        val address = hierarchy.joinToString(", ").takeIf(String::isNotBlank)
        SelectedOsmPlace(name, lat, lon, OsmRef(type, id), address)
    }.distinctBy { it.osmRef }
    return PhotonPage(features.length(), places)
}

private fun photonText(properties: JSONObject, key: String): String? =
    (properties.opt(key) as? String)?.trim()?.takeIf { it.length in 1..256 && it.none(Char::isISOControl) }
