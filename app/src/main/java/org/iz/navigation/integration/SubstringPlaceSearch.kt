package org.iz.navigation.integration

import java.text.Normalizer
import java.util.Locale

/** Normalize the literal phrase before matching. Punctuation remains literal and words cannot be skipped. */
internal class SubstringNameMatcher(text: String) {
    val value = foldName(text)

    fun matches(name: String) = value.isNotEmpty() && foldName(name).contains(value)

    fun matchesExactly(name: String) = value.isNotEmpty() && foldName(name) == value

    val overpassPattern: String get() = buildString {
        for (letter in value) {
            append(when {
                letter == ' ' -> "[[:space:]]+"
                letter in turkishNameLetters -> variants(turkishNameLetters.getValue(letter).removeSurrounding("(", ")").split('|'))
                letter in ereSpecial -> "\\" + letter
                letter.code > 127 && letter.isLetter() -> variants(listOf(letter.toString(), letter.uppercaseChar().toString()))
                else -> letter.toString()
            })
        }
    }

    companion object {
        private val spaces = Regex("\\s+")
        private const val ereSpecial = "\\.^$*+?()[]{}|"

        private fun variants(values: List<String>): String = values.flatMap {
            listOf(it, Normalizer.normalize(it, Normalizer.Form.NFD))
        }.distinct().joinToString("|", "(", ")")

        private fun foldName(value: String): String {
            val text = Normalizer.normalize(value, Normalizer.Form.NFC)
                .lowercase(Locale.ROOT).replace("i\u0307", "i").trim().replace(spaces, " ")
            return buildString(text.length) {
                for (letter in text) append(when (letter) {
                    'â' -> 'a'; 'ç' -> 'c'; 'ğ' -> 'g'; 'ı', 'î' -> 'i'
                    'ö' -> 'o'; 'ş' -> 's'; 'ü', 'û' -> 'u'; else -> letter
                })
            }
        }
    }
}

internal class SubstringPlaceSearch private constructor(
    val name: SubstringNameMatcher,
    val box: DirectionsViewbox?,
    val area: SubstringNameMatcher?,
    val parentArea: SubstringNameMatcher?,
    val explicitArea: Boolean,
    val standalone: Boolean,
    private val initials: PartialNameMatcher?,
) {
    val hasInitials = initials != null

    fun matches(name: String) = this.name.matches(name) || initials?.matches(name) == true

    fun matchesAddress(displayName: String?): Boolean {
        if (!explicitArea) return true
        val parts = displayName?.takeIf { it.length <= 2048 }.orEmpty().splitToSequence(',').drop(1)
            .take(16).filter { it.length <= 256 }.toList()
        val districtIndex = parts.indexOfFirst { area?.matchesExactly(it) == true }
        return districtIndex >= 0 && (parentArea == null ||
            parts.drop(districtIndex + 1).any(parentArea::matchesExactly))
    }

    fun overpassQuery(): String {
        val pattern = initials?.let { "(" + name.overpassPattern + "|" + it.overpassNamePattern() + ")" }
            ?: name.overpassPattern
        val placeFilter = nameFilter(pattern)
        val prefix = "[out:json][timeout:12][maxsize:16777216];"
        val output = "out center tags 50;"
        if (box != null) return prefix + "nwr(" + box.overpassValue + ")" + placeFilter + ";" + output
        // Relate the name to an actual generated area. A unique administrative
        // relation and its bounds are returned ahead of the candidate rows.
        val areaFilter = exactAreaFilter(requireNotNull(area))
        if (parentArea != null) {
            return prefix + "rel" + administrativeFilter +
                exactAreaFilter(parentArea) + "->.provinces;if(.provinces.count(relations)==1){" +
                ".provinces map_to_area->.province;rel(pivot.province)->.parentChecked;" +
                "if(.parentChecked.count(relations)==1){" +
                "rel(area.province)" + administrativeFilter + areaFilter +
                "(if:t[\"admin_level\"]>.parentChecked.u(t[\"admin_level\"]))->.regions;if(.regions.count(relations)==1){" +
                ".regions map_to_area->.scope;rel(pivot.scope)->.checked;" +
                "if(.checked.count(relations)==1){.parentChecked out tags bb 1;.checked out tags bb 1;" +
                "nwr(area.scope)(area.province)" + placeFilter + ";" + output + "}}}}"
        }
        return prefix + "rel" + administrativeFilter +
            areaFilter + "->.regions;if(.regions.count(relations)==1){" +
            ".regions map_to_area->.scope;rel(pivot.scope)->.checked;" +
            "if(.checked.count(relations)==1){.checked out tags bb 1;" +
            "nwr(area.scope)" + placeFilter + ";" + output + "}}"
    }

    private fun exactAreaFilter(area: SubstringNameMatcher) =
        nameFilter("^[[:space:]]*" + area.overpassPattern + "[[:space:]]*$")

    private fun nameFilter(pattern: String): String {
        val escaped = pattern.replace("\\", "\\\\").replace("\"", "\\\"")
        return "[~\"^(name|name:tr|short_name|alt_name|official_name)$\"~\"$escaped\",i]"
    }

    companion object {
        private const val administrativeFilter = "[\"boundary\"=\"administrative\"][\"admin_level\"~\"^([4-9]|10)$\"]"

        fun from(query: String, box: DirectionsViewbox?): SubstringPlaceSearch? {
            val explicitName = query.substringBefore(',').trim()
            val explicit = query.indexOf(',')
            if (explicit >= 0) {
                val fields = query.substring(explicit + 1).split(',')
                if (fields.size > 2) return null
                val area = areaMatcher(fields.first()) ?: return null
                val parentArea = fields.getOrNull(1)?.let { areaMatcher(it) ?: return null }
                if (parentArea?.value == area.value) return null
                if (explicitName.count(Char::isLetterOrDigit) < 3) return null
                val terms = explicitName.split(' ')
                return SubstringPlaceSearch(SubstringNameMatcher(explicitName), null, area, parentArea, true, false,
                    PartialNameMatcher(explicitName).takeIf { isInitialsSearch(terms) })
            }
            val words = query.split(' ')
            if (query.count(Char::isLetterOrDigit) < 3 || words.size == 1 && box == null) return null
            val initialsSearch = isInitialsSearch(words)
            if (initialsSearch && box == null) return null
            val area = if (box == null) areaMatcher(query.substringBeforeLast(' ')) else null
            return SubstringPlaceSearch(SubstringNameMatcher(query), box, area, null, false, words.size == 1,
                PartialNameMatcher(query).takeIf { initialsSearch })
        }

        private fun areaMatcher(value: String): SubstringNameMatcher? {
            val area = value.trim()
            if (area.length !in 3..80 || area.count(Char::isLetter) < 3 ||
                area.any { !it.isLetter() && !it.isWhitespace() && it !in "-'’" }) return null
            return SubstringNameMatcher(area)
        }

        private fun isInitialsSearch(words: List<String>): Boolean {
            val last = words.last()
            if (last.length !in 2..3 || !last.all(Char::isUpperCase)) return false
            // Written initials, e.g. TOBB ET. Ordinary title case and long
            // words followed by capitalized incomplete terms are literal.
            return words.dropLast(1).any { it.length in 2..5 && it.all(Char::isUpperCase) }
        }
    }
}

/** Explicit UTF-8 alternatives avoid a multibyte bracket class in Overpass's POSIX regex engine. */
internal val turkishNameLetters = mapOf(
    'a' to "(a|A|â|Â)", 'c' to "(c|C|ç|Ç)", 'g' to "(g|G|ğ|Ğ)", 'i' to "(i|I|ı|İ|î|Î)",
    'o' to "(o|O|ö|Ö)", 's' to "(s|S|ş|Ş)", 'u' to "(u|U|ü|Ü|û|Û)",
)

internal val substringAdminLevels = (4..10).map(Int::toString).toSet()
