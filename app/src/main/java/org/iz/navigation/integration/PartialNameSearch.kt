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

// Common venue nouns and their possessive forms. The geographic/name qualifier is user input.
private val compoundHeads = mapOf("hamam" to "hamamı", "park" to "parkı", "müze" to "müzesi",
    "okul" to "okulu", "köprü" to "köprüsü", "saray" to "sarayı", "kule" to "kulesi",
    "bahçe" to "bahçesi", "çeşme" to "çeşmesi")

internal fun turkishCompoundQuery(query: String): String? {
    val prefix = query.substringBeforeLast(' ', "").trim()
    if (prefix.length < 2 || prefix.none(Char::isLetter)) return null
    val head = query.substringAfterLast(' ').lowercase(Locale.forLanguageTag("tr"))
    val inflected = compoundHeads[head] ?: return null
    return (query + inflected.removePrefix(head)).takeIf { it.length <= 200 }
}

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

    fun qualifiedNameTerms(displayName: String, checkActive: () -> Unit): Set<List<String>> = buildSet {
        if (words.size < 2) return@buildSet
        for (component in displayName.splitToSequence(',').drop(1).take(16)) {
            checkActive()
            if (component.length > 256) continue
            val qualifier = tokens(component)
            if (qualifier.isEmpty() || qualifier.size >= words.size) continue
            if (words.takeLast(qualifier.size) == qualifier) add(words.dropLast(qualifier.size))
            if (words.take(qualifier.size) == qualifier) add(words.drop(qualifier.size))
        }
    }

    fun matchesQualifiedName(name: String, terms: Set<List<String>>): Boolean {
        if (terms.isEmpty()) return false
        val candidate = tokens(name)
        return terms.any { matches(candidate, it) }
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
        val regex = if (words.size == 1) "(^|[^A-Za-z0-9])" + patterns.single() else patterns.joinToString(".*")
        val escaped = regex.replace("\\", "\\\\").replace("\"", "\\\"")
        return "[out:json][timeout:12][maxsize:16777216];nwr(${box.overpassValue})[~\"^(name|name:tr|short_name|alt_name|official_name)$\"~\"$escaped\",i];out center tags 50;"
    }

    private fun isInitials(word: String) = word.length in 2..4 && word.all(Char::isLetter)
    private fun letterPattern(letter: Char): String = when (letter) {
        'a' -> "(a|A|â|Â)"; 'c' -> "(c|C|ç|Ç)"; 'g' -> "(g|G|ğ|Ğ)"; 'i' -> "(i|I|ı|İ|î|Î)"
        'o' -> "(o|O|ö|Ö)"; 's' -> "(s|S|ş|Ş)"; 'u' -> "(u|U|ü|Ü|û|Û)"; else -> letter.toString()
    }

    companion object {
        private val stopWords = setOf("ve", "ile")
        private fun tokens(value: String): List<String> {
            val folded = Normalizer.normalize(value.lowercase(Locale.ROOT).replace('ı', 'i'), Normalizer.Form.NFD)
                .replace(Regex("\\p{M}+"), "")
            return Regex("[\\p{L}\\p{N}]+").findAll(folded).map { it.value }.toList()
        }
    }
}

/** Shares the existing Overpass gate and transport. No provider, retry or independent budget. */
internal class PartialNameOverpassSearch(
    private val mutex: Mutex,
    private val endpoint: () -> String,
    private val readCached: (String) -> String?,
    private val writeCache: (String, String) -> Unit,
    private val execute: suspend (query: String, endpoint: String) -> String,
) {
    suspend fun search(query: String, box: DirectionsViewbox, diagnostic: DirectionsSearchProbe.Read? = null): List<SelectedOsmPlace> = mutex.withLock {
        val context = coroutineContext
        val matcher = PartialNameMatcher(query)
        if (!matcher.canSearchNearby) return@withLock emptyList()
        val configured = endpoint()
        fun checkCurrent() {
            context.ensureActive()
            if (endpoint() != configured) throw CancellationException("Harita servisi değişti; eski yanıt iptal edildi.")
        }
        checkCurrent()
        val key = "directions-partial:v2:$configured:${normalizeNominatimQuery(query)}:${box.value}"
        val cached = readCached(key)?.let { json -> runCatching { parsePartialNamePage(json, matcher) }.getOrNull() }
        checkCurrent()
        val json = if (cached == null) execute(matcher.overpassQuery(box), configured) else null
        checkCurrent()
        val page = cached ?: parsePartialNamePage(requireNotNull(json), matcher)
        checkCurrent()
        if (json != null) writeCache(key, json)
        checkCurrent()
        diagnostic?.complete(cached != null, page.rawCount, page.places.size)
        page.places
    }
}

internal fun parsePartialNamePlaces(json: String, matcher: PartialNameMatcher): List<SelectedOsmPlace> =
    parsePartialNamePage(json, matcher).places

private data class PartialNamePage(val places: List<SelectedOsmPlace>, val rawCount: Int)

private fun parsePartialNamePage(json: String, matcher: PartialNameMatcher): PartialNamePage {
    require(json.toByteArray(Charsets.UTF_8).size <= 512_000)
    val root = JSONObject(json)
    require(!root.has("remark") || root.opt("remark") == "") { "Harita sorgusu tamamlanamadı." }
    require(!root.has("error") && !root.has("errors")) { "Harita sorgusu tamamlanamadı." }
    val elements = requireNotNull(root.optJSONArray("elements")) { "Harita yanıtı eksik." }
    require(elements.length() <= 50) { "Harita yanıtı aday sınırını aştı." }
    val places = (0 until elements.length()).mapNotNull { index ->
        val item = elements.getJSONObject(index)
        val type = when (item.getString("type")) {
            "node" -> OsmType.NODE; "way" -> OsmType.WAY; "relation" -> OsmType.RELATION
            else -> throw IllegalArgumentException("Geçersiz harita nesnesi.")
        }
        val rawId = item.get("id")
        require(rawId is Number && rawId.toDouble().isFinite() && rawId.toDouble() == rawId.toLong().toDouble())
        val id = rawId.toLong().also { require(it > 0) }
        val position = if (type == OsmType.NODE) item else item.getJSONObject("center")
        require(position.opt("lat") is Number && position.opt("lon") is Number)
        val lat = position.getDouble("lat"); val lon = position.getDouble("lon")
        require(validCoordinate(lat, lon)) { "Geçersiz harita koordinatı." }
        val tags = item.getJSONObject("tags")
        require(tags.keys().asSequence().all { tags.get(it) is String })
        fun tag(key: String) = (tags.opt(key) as? String)?.takeIf { it.isNotBlank() }
        val names = partialNameTags.flatMap { tag(it)?.split(';').orEmpty() }
        require(names.isNotEmpty()) { "Harita nesnesinin adı eksik." }
        if (names.none(matcher::matches)) return@mapNotNull null
        val name = tag("name:tr") ?: tag("name") ?: names.first()
        val street = listOfNotNull(tag("addr:street"), tag("addr:housenumber")).joinToString(" ")
        val address = tag("addr:full") ?: listOfNotNull(street.takeIf(String::isNotBlank), tag("addr:district"),
            tag("addr:city"), tag("addr:province")).joinToString(", ").takeIf(String::isNotBlank)
        SelectedOsmPlace(name, lat, lon, OsmRef(type, id), address)
    }
    return PartialNamePage(places, elements.length())
}
