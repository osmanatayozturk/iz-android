package org.iz.navigation.integration

import java.util.Locale
import kotlinx.coroutines.ensureActive
import org.iz.navigation.data.OsmType
import kotlin.coroutines.coroutineContext
import kotlin.math.roundToInt

internal const val NEARBY_PLACE_CACHE_AGE_MS = 600_000L
private const val PAST_OBJECT_RADIUS_METERS = 30.0
private val venueKeys = setOf("amenity", "shop", "tourism", "leisure", "office", "craft", "historic")
private val inactiveValues = setOf("no", "disused", "abandoned", "demolished", "proposed", "construction")

internal fun nearbyCachedKind(tags: Map<String, String>, type: OsmType): NearbyCachedKind? {
    if ("highway" in tags) return null
    fun present(key: String) = tags[key]?.takeIf { it.isNotBlank() && it !in inactiveValues }
    if (venueKeys.any { present(it) != null } && tags["amenity"] != "parking_entrance") return NearbyCachedKind.VENUE
    if (type != OsmType.NODE && present("building") != null) return NearbyCachedKind.BUILDING
    return null
}

internal enum class NearbyCachedKind { VENUE, BUILDING }

/** Same cache identity, endpoint and 10-minute expiry as the successful primary query. */
internal fun nearbyPlaceCacheKey(catalogDigest: String, endpoint: String, latitude: Double, longitude: Double): String {
    val lat = String.format(Locale.US, "%.4f", latitude)
    val lon = String.format(Locale.US, "%.4f", longitude)
    return "nearby:editor-v2:$catalogDigest:$endpoint:$lat:$lon"
}

internal suspend fun recoverNearbyInformationFromCache(
    latitude: Double,
    longitude: Double,
    readCell: (Double, Double) -> List<MapPlaceCandidate>,
): List<MapPlaceCandidate> {
    require(validCoordinate(latitude, longitude))
    val latCell = (latitude * 10_000).roundToInt()
    val lonCell = (longitude * 10_000).roundToInt()
    val previouslySeen = buildList {
        for (dy in -1..1) for (dx in -1..1) {
            coroutineContext.ensureActive()
            val cellLat = (latCell + dy) / 10_000.0
            val cellLon = (lonCell + dx) / 10_000.0
            if (validCoordinate(cellLat, cellLon)) addAll(readCell(cellLat, cellLon))
        }
    }
    coroutineContext.ensureActive()
    return rankMapCandidates(previouslySeen, latitude, longitude).candidates
        .filter { it.distanceMeters <= PAST_OBJECT_RADIUS_METERS }
        .map { it.copy(outline = null, requiresConfirmation = true) }
}
