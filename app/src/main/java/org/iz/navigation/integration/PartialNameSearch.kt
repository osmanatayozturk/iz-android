package org.iz.navigation.integration

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.iz.navigation.data.OsmRef
import org.iz.navigation.data.OsmType
import org.iz.navigation.data.SelectedOsmPlace
import org.json.JSONObject
import java.text.Normalizer
import java.util.Locale
import kotlin.coroutines.coroutineContext

internal val partialNameTags = listOf("name", "name:tr", "short_name", "alt_name", "official_name")

/** Literal tokens only. Server filtering is a bounded superset; the phone checks every token again. */
internal class PartialNameMatcher(query: String) {
    private val words = tokens(normalizeNominatimQuery(query))
    val canSearchNearby = query.count(Char::isLetterOrDigit) >= 3 && words.isNotEmpty()
    val isSingleToken = words.size == 1

    fun matches(name: String) = matches(tokens(name), words)

    fun matchesWithoutLocalBias(name: String) = matches(tokens(name), words, allowStandaloneInitials = true)

    fun matchesExactly(name: String) = words.isNotEmpty() && tokens(name) == words

    fun matchesWholeTokens(name: String): Boolean {
        val candidate = tokens(name)
        if (words.isEmpty() || candidate.size < words.size) return false
        for (start in 0..(candidate.size - words.size)) {
            var offset = 0
            while (offset < words.size && candidate[start + offset] == words[offset]) offset++
            if (offset == words.size) return true
        }
        return false
    }

    fun matchesNearbyName(name: String): Boolean {
        val candidate = tokens(name)
        return if (words.size == 1) words.single() in candidate else matches(candidate, words)
    }

    fun qualifiedNameTerms(displayName: String, checkActive: () -> Unit, includeLeading: Boolean = true): Set<List<String>> = buildSet {
        if (words.size < 2) return@buildSet
        for (component in displayName.splitToSequence(',').drop(1).take(16)) {
            checkActive()
            if (component.length > 256) continue
            val qualifier = tokens(component)
            if (qualifier.isEmpty() || qualifier.size >= words.size) continue
            if (words.takeLast(qualifier.size) == qualifier) add(words.dropLast(qualifier.size))
            if (includeLeading && words.take(qualifier.size) == qualifier) add(words.drop(qualifier.size))
        }
    }

    fun matchesQualifiedName(name: String, terms: Set<List<String>>): Boolean {
        if (terms.isEmpty()) return false
        val candidate = tokens(name)
        return terms.any { matches(candidate, it) }
    }

    fun matchesExactQualifiedName(name: String, terms: Set<List<String>>) = tokens(name) in terms

    fun matchesHouseAddress(display: String): Boolean {
        if (words.size < 2) return false
        val number = words.last()
        if (!houseNumber.matches(number)) return false
        val street = words.dropLast(1)
        val components = display.splitToSequence(',').take(16).filter { it.length <= 256 }.map(::tokens).toList()
        return components.any { it == street + number || it == listOf(number) + street } ||
            street in components && listOf(number) in components
    }

    private fun matches(candidate: List<String>, words: List<String>, allowStandaloneInitials: Boolean = false): Boolean {
        var next = 0
        for ((index, word) in words.withIndex()) {
            if ((index > 0 || allowStandaloneInitials) && index == words.lastIndex && isInitials(word)) {
                for (start in next until candidate.size) {
                    if (candidate[start].startsWith(word)) return true
                    val initials = candidate.drop(start).filterNot { it in stopWords }.take(word.length)
                    if (initials.size == word.length && initials.map { it.first() }.joinToString("") == word) return true
                }
                return false
            }
            val found = (next until candidate.size).firstOrNull { candidate[it].startsWith(word) } ?: return false
            next = found + 1
        }
        return words.isNotEmpty()
    }

    fun overpassQuery(box: DirectionsViewbox): String {
        val escaped = overpassNamePattern().replace("\\", "\\\\").replace("\"", "\\\"")
        return "[out:json][timeout:12][maxsize:16777216];nwr(${box.overpassValue})[~\"^(name|name:tr|short_name|alt_name|official_name)$\"~\"$escaped\",i];out center tags 50;"
    }

    fun overpassNamePattern(): String {
        check(canSearchNearby)
        // At most six tokens and eight wildcards. POSIX regex.h may operate on UTF-8 bytes:
        // use literal alternatives, never a multibyte bracket class or Unicode escape.
        // For one token, require consecutive letters at a word start before the server's output cap.
        // The ASCII boundary works across POSIX locales; the phone rechecks Unicode tokens.
        // Multi-token queries retain the more permissive server prefilter for names such as TOBB ET.
        val selected = words.take(6)
        val patterns = selected.mapIndexed { index, word ->
            val literal = word.map(::letterPattern).joinToString("")
            if (index > 0 && index == words.lastIndex && isInitials(word)) {
                val initials = word.map(::letterPattern).joinToString(".*")
                "($literal|$initials)"
            } else literal
        }
        return if (words.size == 1) "(^|[^A-Za-z0-9])" + patterns.single() else patterns.joinToString(".*")
    }

    private fun isInitials(word: String) = word.length in 2..4 && word.all(Char::isLetter)
    private fun letterPattern(letter: Char): String = turkishNameLetters[letter] ?: letter.toString()

    companion object {
        private val stopWords = setOf("ve", "ile")
        private val houseNumber = Regex("[0-9]+[a-z]?")
        private fun tokens(value: String): List<String> {
            val folded = Normalizer.normalize(value.lowercase(Locale.ROOT).replace('ı', 'i'), Normalizer.Form.NFD)
                .replace(Regex("\\p{M}+"), "")
            return Regex("[\\p{L}\\p{N}]+").findAll(folded).map { it.value }.toList()
        }
    }
}

/** Shares the existing Overpass gate and transport. No provider, retry or independent budget. */
internal class PartialNameOverpassSearch private constructor(
    private val mutex: Mutex,
    private val endpoint: () -> String,
    private val readCached: (String) -> String?,
    private val writeCache: (String, String) -> Unit,
    private val execute: suspend (query: String, endpoint: String, probe: NearbyProbe) -> String,
) {
    constructor(mutex: Mutex, endpoint: () -> String, readCached: (String) -> String?,
                writeCache: (String, String) -> Unit, execute: suspend (String, String) -> String) :
        this(mutex, endpoint, readCached, writeCache, { query, url, _ -> execute(query, url) })

    companion object {
        fun withProbe(mutex: Mutex, endpoint: () -> String, readCached: (String) -> String?,
                      writeCache: (String, String) -> Unit, execute: suspend (String, String, NearbyProbe) -> String) =
            PartialNameOverpassSearch(mutex, endpoint, readCached, writeCache, execute)
    }

    suspend fun search(query: String, box: DirectionsViewbox, diagnostic: DirectionsSearchProbe.Read? = null): List<SelectedOsmPlace> {
        val matcher = PartialNameMatcher(query)
        if (!matcher.canSearchNearby) return emptyList()
        return read("directions-partial:v2", normalizeNominatimQuery(query) + ":" + box.value, diagnostic,
            buildQuery = { matcher.overpassQuery(box) }) { json -> parsePartialNamePage(json, matcher::matches) }
    }

    suspend fun searchSubstring(search: SubstringPlaceSearch, diagnostic: DirectionsSearchProbe.Read? = null): List<SelectedOsmPlace> {
        val scope = search.box?.value ?: search.area?.value ?: return emptyList()
        val scopeType = when {
            search.box != null -> "box"
            search.parentArea != null -> "area:" + search.parentArea.value
            else -> "area"
        }
        return read("directions-substring:v1", "$scopeType:$scope:" + search.hasInitials + ":" + search.name.value, diagnostic,
            buildQuery = { search.overpassQuery() }) { json ->
            parsePartialNamePage(json, search::matches, search.box, search.area, search.parentArea)
        }
    }

    private suspend fun read(
        cacheVersion: String,
        keySuffix: String,
        diagnostic: DirectionsSearchProbe.Read?,
        buildQuery: () -> String,
        parse: (String) -> PartialNamePage,
    ): List<SelectedOsmPlace> = mutex.withLock {
        val context = coroutineContext
        val configured = endpoint()
        fun checkCurrent() {
            context.ensureActive()
            if (endpoint() != configured) throw CancellationException("Harita servisi değişti; eski yanıt iptal edildi.")
        }
        checkCurrent()
        val key = "$cacheVersion:$configured:$keySuffix"
        val probe = NearbyProbe().apply { stage = NearbyStage.PREPARATION }
        var cacheFailure = false
        fun <T> accessCache(action: () -> T): T? = try {
            action()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            cacheFailure = true
            null
        }
        try {
            val cached = accessCache { readCached(key)?.let(parse) }
            checkCurrent()
            val page = cached ?: run {
                val query = buildQuery()
                probe.stage = NearbyStage.NETWORK
                val json = execute(query, configured, probe)
                checkCurrent()
                probe.stage = NearbyStage.PARSER
                val parsed = parse(json)
                checkCurrent()
                accessCache { writeCache(key, json) }
                parsed
            }
            checkCurrent()
            diagnostic?.complete(cached != null, page.rawCount, page.places.size)
            if (cacheFailure) diagnostic?.fail(NearbyFailure(NearbyCode.ND_LOCAL_STATE, NearbyStage.PREPARATION))
            page.places
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            checkCurrent()
            diagnostic?.fail(probe.failure(error))
            throw error
        }
    }
}

internal fun parsePartialNamePlaces(json: String, matcher: PartialNameMatcher): List<SelectedOsmPlace> =
    parsePartialNamePage(json, matcher::matches).places

private data class PartialNamePage(val places: List<SelectedOsmPlace>, val rawCount: Int)

private fun parsePartialNamePage(
    json: String,
    matches: (String) -> Boolean,
    box: DirectionsViewbox? = null,
    area: SubstringNameMatcher? = null,
    parentArea: SubstringNameMatcher? = null,
): PartialNamePage {
    if (json.toByteArray(Charsets.UTF_8).size > 512_000) throw NearbyResponseException(
        NearbyFailure(NearbyCode.ND_RESPONSE_LIMIT, NearbyStage.RESPONSE, limits = listOf(NearbyLimit.RESPONSE_BYTES)),
        "Harita yanıtı boyut sınırını aştı.")
    val root = JSONObject(json)
    if ((root.has("remark") && root.opt("remark") != "") || root.has("error") || root.has("errors")) {
        throw NearbyResponseException(NearbyFailure(NearbyCode.ND_SERVICE_ERROR, NearbyStage.RESPONSE),
            "Harita sorgusu tamamlanamadı.")
    }
    val elements = root.getJSONArray("elements")
    val parent = if (parentArea != null && elements.length() != 0)
        readSubstringScope(elements.getJSONObject(0), parentArea) else null
    val scope = if (area != null && elements.length() != 0) {
        val index = if (parent != null) 1 else 0
        readSubstringScope(elements.getJSONObject(index), area)
    } else null
    if (parent != null && scope != null) require(parent.id != scope.id && scope.adminLevel > parent.adminLevel &&
        parent.contains(scope.latitude.start, scope.longitude.start) &&
        parent.contains(scope.latitude.endInclusive, scope.longitude.endInclusive))
    val first = if (parent != null) 2 else if (scope != null) 1 else 0
    if (elements.length() - first > 50) throw NearbyResponseException(
        NearbyFailure(NearbyCode.ND_OBJECT_LIMIT, NearbyStage.PARSER, limits = listOf(NearbyLimit.OBJECT_COUNT)),
        "Harita yanıtı aday sınırını aştı.")
    val places = (first until elements.length()).mapNotNull { index ->
        val item = elements.getJSONObject(index)
        val type = when (item.getString("type")) {
            "node" -> OsmType.NODE; "way" -> OsmType.WAY; "relation" -> OsmType.RELATION
            else -> throw IllegalArgumentException("Geçersiz harita nesnesi.")
        }
        val id = readPartialOsmId(item)
        if (type == OsmType.RELATION && (id == scope?.id || id == parent?.id)) return@mapNotNull null
        val tags = item.getJSONObject("tags")
        require(tags.keys().asSequence().all { tags.get(it) is String })
        fun tag(key: String) = (tags.opt(key) as? String)?.takeIf { it.isNotBlank() }
        val names = partialNameTags.flatMap { tag(it)?.split(';').orEmpty() }
        require(names.isNotEmpty()) { "Harita nesnesinin adı eksik." }
        // Overpass can omit center for a way or relation whose geometry is unavailable.
        val position = when {
            type == OsmType.NODE -> item
            item.has("center") -> item.getJSONObject("center")
            else -> return@mapNotNull null
        }
        require(position.opt("lat") is Number && position.opt("lon") is Number)
        val lat = position.getDouble("lat"); val lon = position.getDouble("lon")
        require(validCoordinate(lat, lon)) { "Geçersiz harita koordinatı." }
        if (names.none(matches)) return@mapNotNull null
        val name = tag("name:tr") ?: tag("name") ?: names.first()
        val street = listOfNotNull(tag("addr:street"), tag("addr:housenumber")).joinToString(" ")
        val address = tag("addr:full") ?: listOfNotNull(street.takeIf(String::isNotBlank), tag("addr:district"),
            tag("addr:city"), tag("addr:province")).joinToString(", ").takeIf(String::isNotBlank)
        val place = SelectedOsmPlace(name, lat, lon, OsmRef(type, id), address)
        place.takeIf { (box == null || box.contains(it)) && (scope == null || scope.contains(lat, lon)) }
    }
    return PartialNamePage(places, elements.length() - first)
}

private fun readPartialOsmId(item: JSONObject): Long {
    val rawId = item.get("id")
    require(rawId is Number)
    return requireNotNull(rawId.toString().toLongOrNull()).also { require(it > 0) }
}

private data class SubstringAreaScope(val id: Long, val adminLevel: Int, val latitude: ClosedFloatingPointRange<Double>,
                                      val longitude: ClosedFloatingPointRange<Double>) {
    fun contains(lat: Double, lon: Double) = lat in latitude && lon in longitude
}

private fun readSubstringScope(row: JSONObject, area: SubstringNameMatcher): SubstringAreaScope {
    require(row.getString("type") == "relation")
    val id = readPartialOsmId(row)
    val tags = row.getJSONObject("tags")
    val adminLevel = tags.optString("admin_level")
    require(tags.optString("boundary") == "administrative" && adminLevel in substringAdminLevels)
    require(partialNameTags.any { tag -> (tags.opt(tag) as? String)?.split(';')?.any(area::matchesExactly) == true })
    val bounds = row.getJSONObject("bounds")
    require(listOf("minlat", "minlon", "maxlat", "maxlon").all { bounds.opt(it) is Number })
    val south = bounds.getDouble("minlat")
    val north = bounds.getDouble("maxlat")
    val west = bounds.getDouble("minlon")
    val east = bounds.getDouble("maxlon")
    require(validCoordinate(south, west) && validCoordinate(north, east) && south < north && west < east)
    return SubstringAreaScope(id, adminLevel.toInt(), south..north, west..east)
}
