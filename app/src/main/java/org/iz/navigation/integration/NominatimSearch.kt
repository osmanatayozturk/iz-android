package org.iz.navigation.integration

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import org.iz.navigation.data.SelectedOsmPlace
import org.json.JSONArray
import java.util.Locale
import kotlin.coroutines.coroutineContext

/** Search-only flow; the caller supplies the shared process gate and persisted storage. */
internal class NominatimSearch(
    private val mutex: Mutex,
    private val endpoint: () -> String,
    private val readCached: (String) -> String?,
    private val writeCache: (String, String) -> Unit,
    private val readLong: (String) -> Long,
    private val writeLong: (String, Long) -> Boolean,
    private val execute: (Request) -> Response,
    private val now: () -> Long = System::currentTimeMillis,
    private val pause: suspend (Long) -> Unit = { delay(it) },
    private val readReverse: suspend (Request, (Response) -> String) -> String =
        { request, read -> execute(request).use(read) },
) {
    /** Invoked by the explicit map action, never by a primary tap or a search continuation. */
    suspend fun informationAt(latitude: Double, longitude: Double): List<MapPlaceCandidate> = mutex.withLock {
        require(validCoordinate(latitude, longitude))
        val configured = endpoint()
        val base = configured.toHttpUrl()
        val path = base.pathSegments.dropLastWhile { it.isEmpty() }
        require(path.lastOrNull() == "search") { "Nominatim adresi yakın yer aramasını desteklemiyor." }
        val url = base.newBuilder().encodedPath(base.encodedPath.trimEnd('/').substringBeforeLast('/') + "/reverse")
            .query(null).fragment(null)
            .addQueryParameter("lat", String.format(Locale.US, "%.4f", latitude))
            .addQueryParameter("lon", String.format(Locale.US, "%.4f", longitude))
            .addQueryParameter("layer", "poi").addQueryParameter("zoom", "18")
            .addQueryParameter("format", "jsonv2").addQueryParameter("addressdetails", "0").build()
        fun checkCurrent() {
            if (endpoint() != configured) throw CancellationException("Arama servisi değişti.")
        }
        val request = prepareRequest(url, ::checkCurrent)
        val context = coroutineContext
        val json = readReverse(request) { readResponse(it) { context.ensureActive() } }
        context.ensureActive()
        checkCurrent()
        val item = org.json.JSONObject(json)
        val id = item.opt("osm_id")?.toString()?.toLongOrNull() ?: return@withLock emptyList()
        val ref = osmRef(item.optString("osm_type"), id) ?: return@withLock emptyList()
        val name = (item.opt("name") as? String)?.trim().orEmpty()
        val lat = item.optDouble("lat", Double.NaN)
        val lon = item.optDouble("lon", Double.NaN)
        if (name.isEmpty() || !validCoordinate(lat, lon)) return@withLock emptyList()
        val category = item.opt("category") as? String ?: return@withLock emptyList()
        val type = item.opt("type") as? String ?: return@withLock emptyList()
        val kind = nearbyCachedKind(mapOf(category to type), ref.type)
            ?: return@withLock emptyList()
        val place = SelectedOsmPlace(name, lat, lon, ref, item.opt("display_name") as? String)
        val candidate = MapPlaceCandidate(place, if (kind == NearbyCachedKind.BUILDING) "Bina" else "Mekân",
            requiresConfirmation = true)
        rankMapCandidates(listOf(candidate), latitude, longitude).candidates.filter { it.distanceMeters <= 30.0 }
    }

    suspend fun search(query: String): List<SelectedOsmPlace> = search(query, directions = false, viewbox = null) { emptyList() }

    suspend fun searchForDirections(
        query: String,
        viewbox: DirectionsViewbox?,
        probe: DirectionsSearchProbe? = null,
        substring: SubstringPlaceSearch? = null,
        searchPhoton: (suspend () -> List<SelectedOsmPlace>)? = null,
        searchSubstring: suspend () -> List<SelectedOsmPlace> = { emptyList() },
        nearby: suspend () -> List<SelectedOsmPlace> = { emptyList() },
    ): List<SelectedOsmPlace> = search(query, directions = true, viewbox = viewbox, probe = probe,
        substring = substring, searchPhoton = searchPhoton, searchSubstring = searchSubstring, nearby = nearby)

    private suspend fun search(
        query: String,
        directions: Boolean,
        viewbox: DirectionsViewbox?,
        probe: DirectionsSearchProbe? = null,
        substring: SubstringPlaceSearch? = null,
        searchPhoton: (suspend () -> List<SelectedOsmPlace>)? = null,
        searchSubstring: suspend () -> List<SelectedOsmPlace> = { emptyList() },
        nearby: suspend () -> List<SelectedOsmPlace>,
    ): List<SelectedOsmPlace> {
        coroutineContext.ensureActive()
        val normalized = normalizeNominatimQuery(query)
        if (normalized.length < 2) return emptyList()
        return mutex.withLock {
            coroutineContext.ensureActive()
            val configuredEndpoint = endpoint()
            fun checkCurrent() {
                if (endpoint() != configuredEndpoint) throw CancellationException("Arama servisi değişti; eski yanıt iptal edildi.")
            }
            val endpointUrl = configuredEndpoint.toHttpUrl()
            val service = if (directions) endpointUrl.newBuilder()
                .removeAllQueryParameters("viewbox")
                .removeAllQueryParameters("bounded")
                .apply {
                    if (viewbox != null) {
                        setQueryParameter("viewbox", viewbox.value)
                        setQueryParameter("bounded", "0")
                    }
                }.build() else endpointUrl
            val context = coroutineContext
            val checkActive = { context.ensureActive() }
            val matcher = if (directions) PartialNameMatcher(normalized) else null
            var generalIntent = false
            val firstPage = page(searchUrl(service, normalized, directions = directions), directions, ::checkCurrent,
                probe?.start(DirectionsSearchService.NOMINATIM_FIRST)) { page ->
                generalIntent = matcher != null && substring != null && !substring.explicitArea &&
                    page.hasExplicitGeneralName(matcher, checkActive, substring.standalone)
                if (substring == null || generalIntent) page.rows else page.rows.filter { row ->
                    row.verifiedIdentity && substring.matchesAddress(row.place.displayName) &&
                        row.anyName(checkActive, substring::matches)
                }
            }
            val first = firstPage.places
            if (substring != null && !generalIntent) {
                val bounded = if (substring.standalone) substring.box else null
                val useBounded = matcher != null && bounded != null &&
                    firstPage.rows.none { row -> bounded.contains(row.place) && row.anyName(checkActive, substring.name::matches) } &&
                    firstPage.rows.any { row -> !bounded.contains(row.place) && row.anyName(checkActive, matcher::matches) }
                val matches = try {
                    checkActive()
                    checkCurrent()
                    if (useBounded && bounded != null) {
                        val boundedService = service.newBuilder().setQueryParameter("bounded", "1").build()
                        page(searchUrl(boundedService, normalized, directions = true), directions, ::checkCurrent,
                            probe?.start(DirectionsSearchService.NOMINATIM_BOUNDED)) { page ->
                            page.rows.filter { row -> row.verifiedIdentity && bounded.contains(row.place) &&
                                row.anyName(checkActive, substring.name::matches) }
                        }.places
                    } else if (first.isEmpty() && !substring.standalone && !substring.hasInitials && searchPhoton != null) {
                        searchPhoton()
                    } else searchSubstring()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    checkActive()
                    probe?.partialSearchFailed = true
                    emptyList()
                }
                checkActive()
                checkCurrent()
                return@withLock distinctPlaces(first + matches)
            }
            if (matcher != null && !firstPage.hasSuitableMatch(matcher, viewbox, checkActive)) {
                val fallback = if (!generalIntent && viewbox != null && matcher.canSearchNearby) {
                    try {
                        coroutineContext.ensureActive()
                        checkCurrent()
                        if (matcher.isSingleToken || firstPage.hasWholeTokenName(matcher, checkActive)) {
                            val bounded = service.newBuilder().setQueryParameter("bounded", "1").build()
                            page(searchUrl(bounded, normalized, directions = true), directions, ::checkCurrent,
                                probe?.start(DirectionsSearchService.NOMINATIM_BOUNDED)) { page ->
                                page.rows.filter { row -> viewbox.contains(row.place) && row.anyName(checkActive, matcher::matches) }
                            }.places
                        } else nearby()
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { coroutineContext.ensureActive(); emptyList() }
                } else emptyList()
                coroutineContext.ensureActive()
                checkCurrent()
                return@withLock if (fallback.isEmpty()) first else distinctPlaces(first + fallback)
            }
            val exclusions = first.mapNotNull { it.osmRef }
                .map { it.type.name.first().toString() + it.id }.distinct().sorted().joinToString(",")
            // One bounded continuation of this explicit submission, never an all-results loop.
            val extra = if (first.size in 1..9 && exclusions.isNotEmpty()) {
                try {
                    page(searchUrl(service, normalized, exclusions, directions), directions, ::checkCurrent,
                        probe?.start(DirectionsSearchService.NOMINATIM_CONTINUATION)).places
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // A failed optional page cannot discard a valid first page or hide cancellation.
                    coroutineContext.ensureActive()
                    emptyList()
                }
            } else emptyList()
            coroutineContext.ensureActive()
            checkCurrent()
            distinctPlaces(first + extra).take(20)
        }
    }

    private fun searchUrl(service: HttpUrl, query: String, exclusions: String = "", directions: Boolean = false): HttpUrl =
        service.newBuilder()
            .setQueryParameter("q", query).setQueryParameter("format", "jsonv2")
            .setQueryParameter("limit", "10").setQueryParameter("addressdetails", "0")
            .removeAllQueryParameters("exclude_place_ids")
            .apply {
                if (exclusions.isNotEmpty()) setQueryParameter("exclude_place_ids", exclusions)
                if (directions) setQueryParameter("namedetails", "1")
            }
            .build()

    private fun distinctPlaces(places: List<SelectedOsmPlace>) =
        places.distinctBy { it.osmRef ?: Triple(it.name, it.latitude, it.longitude) }

    private data class SearchRow(val place: SelectedOsmPlace, val names: List<String>, val geographicArea: Boolean,
                                 val houseAddress: Boolean, val verifiedIdentity: Boolean) {
        inline fun anyName(checkActive: () -> Unit, matches: (String) -> Boolean) = names.any {
            checkActive()
            matches(it)
        }
    }

    private data class Page(val rows: List<SearchRow>, val rawCount: Int, val retained: List<SearchRow> = rows) {
        val places = retained.map(SearchRow::place)

        fun hasExplicitGeneralName(matcher: PartialNameMatcher, checkActive: () -> Unit, standalone: Boolean): Boolean =
            rows.any { row ->
                val display = row.place.displayName?.takeIf { it.length <= 2048 }.orEmpty()
                if (row.houseAddress && matcher.matchesHouseAddress(display)) true
                else if (standalone) row.geographicArea && row.anyName(checkActive, matcher::matchesExactly)
                else {
                    val terms = matcher.qualifiedNameTerms(display, checkActive).filter { it.size >= 2 }
                        .map { SubstringNameMatcher(it.joinToString(" ")) }
                    val trailingArea = matcher.qualifiedNameTerms(display, checkActive, includeLeading = false)
                    row.anyName(checkActive) { name ->
                        terms.any { it.matches(name) } || matcher.matchesExactQualifiedName(name, trailingArea)
                    }
                }
            }

        fun hasWholeTokenName(matcher: PartialNameMatcher, checkActive: () -> Unit) =
            rows.any { row -> row.anyName(checkActive, matcher::matchesWholeTokens) }

        fun hasSuitableMatch(matcher: PartialNameMatcher, viewbox: DirectionsViewbox?, checkActive: () -> Unit): Boolean = rows.any { row ->
            checkActive()
            val display = row.place.displayName?.takeIf { it.length <= 2048 }.orEmpty()
            if (viewbox == null || !matcher.canSearchNearby) {
                row.anyName(checkActive, matcher::matchesWithoutLocalBias) || matcher.matchesWithoutLocalBias(display)
            } else {
                val nearby = viewbox.contains(row.place)
                val terms = matcher.qualifiedNameTerms(display, checkActive)
                row.anyName(checkActive) { name ->
                    (nearby && matcher.matchesNearbyName(name)) ||
                        (row.geographicArea && matcher.matchesExactly(name)) ||
                        matcher.matchesQualifiedName(name, terms)
                }
            }
        }
    }

    private suspend fun parsePage(json: String): Page {
        val context = coroutineContext
        context.ensureActive()
        val array = JSONArray(json)
        val selected = (0 until minOf(64, array.length())).asSequence().mapNotNull { index ->
            context.ensureActive()
            val item = array.optJSONObject(index) ?: return@mapNotNull null
            val place = parseNominatimPlaces(JSONArray().put(item).toString()).firstOrNull() ?: return@mapNotNull null
            item to place
        }.take(10).toList()
        return Page(selected.map { (item, place) ->
            context.ensureActive()
            val details = item.optJSONObject("namedetails")
            val names = buildList {
                val primaryName = item.opt("name") as? String
                if (!primaryName.isNullOrBlank() && primaryName.length <= 256) add(primaryName)
                for (key in partialNameTags) {
                    val field = details?.opt(key) as? String ?: continue
                    if (field.length > 2048) continue
                    for (alias in field.splitToSequence(';').take(32)) {
                        context.ensureActive()
                        if (size == 32) break
                        if (alias.length in 1..256 && alias.isNotBlank()) add(alias)
                    }
                }
            }
            val category = item.optString("category")
            val type = item.optString("type")
            val geographicArea = category == "place" && type in geographicPlaceTypes ||
                category == "boundary" && type == "administrative" && item.optString("addresstype") in geographicPlaceTypes
            val houseAddress = category == "place" && (type == "house" || type == "house_number") ||
                item.optString("addresstype") == "house"
            val id = item.opt("osm_id")?.toString()?.toLongOrNull()
            val verifiedIdentity = id != null && id > 0 && place.osmRef?.id == id
            SearchRow(place, names, geographicArea, houseAddress, verifiedIdentity)
        }, array.length())
    }

    private suspend fun page(
        url: HttpUrl,
        directions: Boolean,
        checkCurrent: () -> Unit,
        diagnostic: DirectionsSearchProbe.Read?,
        selectRows: ((Page) -> List<SearchRow>)? = null,
    ): Page {
        val context = coroutineContext
        context.ensureActive()
        fun selected(page: Page, fromCache: Boolean): Page {
            val kept = if (selectRows == null) page else page.copy(retained = selectRows(page))
            diagnostic?.complete(fromCache, page.rawCount, kept.retained.size)
            return kept
        }
        // Version and full request options isolate old one-page data and each exclusion page.
        val key = if (directions) {
            "search-v4:accept-language=tr:$url"
        } else {
            val cacheUrl = url.newBuilder()
                .setQueryParameter("q", url.queryParameter("q")!!.lowercase(Locale.ROOT)).build()
            "search-v2:accept-language=tr:$cacheUrl"
        }
        val cached = readCached(key)?.let { runCatching { parsePage(it) }.getOrNull() }
        context.ensureActive()
        checkCurrent()
        if (cached != null) return selected(cached, fromCache = true)

        val request = prepareRequest(url, checkCurrent)
        context[DirectionsRequestBudget]?.reserve()
        execute(request).use { response ->
            context.ensureActive()
            checkCurrent()
            val json = readResponse(response) { context.ensureActive() }
            val result = parsePage(json)
            context.ensureActive()
            checkCurrent()
            writeCache(key, json)
            context.ensureActive()
            return selected(result, fromCache = false)
        }
    }

    private suspend fun prepareRequest(url: HttpUrl, checkCurrent: () -> Unit): Request {
        val context = coroutineContext
        context.ensureActive()
        checkCooldown()
        val wait = (readLong("nominatim_last_request") + 1_000 - now()).coerceIn(0, 1_000)
        if (wait > 0) pause(wait)
        context.ensureActive()
        checkCurrent()
        checkCooldown()
        check(writeLong("nominatim_last_request", now())) { "Arama sınırı kaydedilemedi." }
        context.ensureActive()
        return Request.Builder().url(url).header("User-Agent", osmUserAgent)
            .header("Accept", "application/json").header("Accept-Language", "tr").get().build()
    }

    private fun readResponse(response: Response, checkActive: () -> Unit): String {
        checkActive()
        if (response.code == 429 || response.code == 406) {
            check(writeLong("nominatim_cooldown", now() + retryAfterMillis(response))) { "Arama bekleme süresi kaydedilemedi." }
            checkActive()
            throw OsmServiceException("Yer arama servisi beklememizi istiyor. Biraz sonra yeniden ara.")
        }
        if (!response.isSuccessful) throw OsmServiceException("Yer araması şu an kullanılamıyor (" + response.code + ").")
        return readLimited(response, 512_000) { checkActive() }
    }

    private fun checkCooldown() {
        if (now() < readLong("nominatim_cooldown")) {
            throw OsmServiceException("Yer arama servisi beklememizi istiyor. Biraz sonra yeniden ara.")
        }
    }

    private companion object {
        val geographicPlaceTypes = setOf("country", "state", "region", "province", "county",
            "municipality", "city", "town", "village", "borough", "district", "suburb", "neighbourhood")
    }
}

internal fun normalizeNominatimQuery(query: String): String {
    val normalized = query.trim().replace(Regex("\\s+"), " ")
    require(normalized.length <= 200) { "Arama en fazla 200 karakter olabilir." }
    return normalized
}
