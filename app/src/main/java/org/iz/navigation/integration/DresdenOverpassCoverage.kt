package org.iz.navigation.integration

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor

/** Only accepts complete local queries emitted by İz's nearby and bounded place builders. */
internal object DresdenOverpassCoverage {
    private const val MAX_QUERY_LENGTH = 16_384
    private const val NEARBY_LATITUDE_MARGIN = 0.002
    private const val coordinate = "(-?[0-9]{1,3}(?:\\.[0-9]{1,6})?)"
    private const val quoted = """\x22(?:[^\x22\x5c\x00-\x1f]|\\(?:["\\/bfnrt]|u[0-9a-fA-F]{4}))*+\x22"""

    private val nearby = Regex(
        Regex.escape("[out:json][timeout:15][maxsize:16777216];nwr(around:100,") +
            coordinate + "," + coordinate + Regex.escape(")[~") + quoted +
            Regex.escape("~\".\"];out center tags qt;"),
    )
    private val boundedPlace = Regex(
        Regex.escape("[out:json][timeout:12][maxsize:16777216];nwr(") +
            listOf(coordinate, coordinate, coordinate, coordinate).joinToString(",") +
            Regex.escape(")[~\"^(name|name:tr|short_name|alt_name|official_name)$\"~") +
            quoted + Regex.escape(",i];out center tags 50;"),
    )

    fun supports(query: String): Boolean {
        if (query.length !in 1..MAX_QUERY_LENGTH) return false
        nearby.matchEntire(query)?.let { match ->
            val latitude = match.groupValues[1].toDouble()
            val longitude = match.groupValues[2].toDouble()
            if (!validCoordinate(latitude, longitude)) return false
            val poleward = abs(latitude) + NEARBY_LATITUDE_MARGIN
            if (poleward >= 90) return false
            // 0.002° is over 200 m of latitude. Scale longitude at the poleward edge
            // so the entire 100 m search circle, including rounded inputs, fits inside.
            val longitudeMargin = NEARBY_LATITUDE_MARGIN / cos(Math.toRadians(poleward))
            return contains(latitude - NEARBY_LATITUDE_MARGIN, longitude - longitudeMargin,
                latitude + NEARBY_LATITUDE_MARGIN, longitude + longitudeMargin)
        }
        val match = boundedPlace.matchEntire(query) ?: return false
        val (south, west, north, east) = match.groupValues.drop(1).map(String::toDouble)
        return north - south <= 1.0 && east - west <= 1.0 && contains(south, west, north, east)
    }

    private fun contains(south: Double, west: Double, north: Double, east: Double): Boolean {
        if (south >= north || west >= east || south < 30 || north > 81) return false
        return (floor(south).toInt() until ceil(north).toInt()).all { row ->
            EuropeBands.any { row in it.rows && west >= it.west && east <= it.east }
        }
    }

    private data class Band(val rows: IntRange, val west: Int, val east: Int)

    // Europe endpoint follows the Geofabrik import (ovp.dresel.systems/en/faq.html).
    // These are whole 1° cells from download.geofabrik.de/europe/europe.poly (2026-12-08):
    // cells touching the polygon boundary or with any corner outside were excluded.
    // Adjacent accepted cells are merged by latitude. Gaps remain separate bands.
    private val EuropeBands = listOf(
        Band(30 until 31, -17, -16),
        Band(31 until 32, -19, -15),
        Band(32 until 33, -21, -14),
        Band(33 until 34, -24, -13),
        Band(34 until 35, -26, -12),
        Band(34 until 35, 14, 33),
        Band(35 until 36, -29, -11),
        Band(35 until 36, 13, 34),
        Band(36 until 37, -31, -2),
        Band(36 until 37, 12, 36),
        Band(37 until 38, -32, 1),
        Band(37 until 38, 12, 40),
        Band(38 until 40, -32, 44),
        Band(40 until 42, -31, 43),
        Band(42 until 45, -31, 44),
        Band(45 until 50, -30, 44),
        Band(50 until 55, -29, 44),
        Band(55 until 61, -28, 44),
        Band(61 until 64, -27, 44),
        Band(64 until 65, -26, 44),
        Band(65 until 66, -24, 44),
        Band(66 until 67, -22, 44),
        Band(67 until 68, -20, 44),
        Band(68 until 69, -18, 44),
        Band(69 until 70, -17, 44),
        Band(70 until 71, -15, 44),
        Band(71 until 72, -13, 44),
        Band(72 until 73, -11, 44),
        Band(73 until 74, -9, 44),
        Band(74 until 75, -7, 44),
        Band(75 until 76, -5, 44),
        Band(76 until 77, -3, 43),
        Band(77 until 78, -1, 42),
        Band(78 until 79, 0, 41),
        Band(79 until 80, 2, 40),
        Band(80 until 81, 4, 40),
    )
}
