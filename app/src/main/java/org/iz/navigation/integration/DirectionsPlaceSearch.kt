package org.iz.navigation.integration

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.iz.navigation.data.SelectedOsmPlace
import org.iz.navigation.weather.WeatherCoordinate
import org.iz.navigation.weather.WeatherEngine
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Shared only by the sequential provider reads of one explicit submission. Cache hits cost nothing. */
internal class DirectionsRequestBudget : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<DirectionsRequestBudget>
    var remaining = 2
        private set
    fun reserve() {
        check(remaining > 0) { "Arama istek sınırına ulaşıldı." }
        remaining--
    }
}

/** Shared production seam for the explicit phone submission, including the one-time origin lookup. */
internal class DirectionsPlaceSearch(
    private val nominatim: NominatimSearch,
    private val nearby: PartialNameOverpassSearch,
    private val searchPhoton: (suspend (String, DirectionsSearchProbe.Read?) -> List<SelectedOsmPlace>)? = null,
    private val allowPublicPhoton: () -> Boolean = { true },
) {
    suspend fun search(query: String, location: suspend () -> WeatherCoordinate?): List<SelectedOsmPlace> =
        search(query, null, location)

    suspend fun search(
        query: String,
        onDiagnostic: ((DirectionsSearchDiagnostic) -> Unit)?,
        location: suspend () -> WeatherCoordinate?,
    ): List<SelectedOsmPlace> {
        val probe = onDiagnostic?.let { DirectionsSearchProbe() }
        val result = try {
            resolve(query, probe, location)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            coroutineContext.ensureActive()
            if (probe != null) onDiagnostic?.invoke(probe.snapshot(DirectionsSearchResult.FAILED, 0))
            throw failure
        }
        coroutineContext.ensureActive()
        if (probe != null) {
            val kind = if (result.isEmpty()) DirectionsSearchResult.EMPTY else DirectionsSearchResult.RESULTS
            onDiagnostic?.invoke(probe.snapshot(kind, result.size))
        }
        return result
    }

    private suspend fun resolve(query: String, probe: DirectionsSearchProbe?, location: suspend () -> WeatherCoordinate?): List<SelectedOsmPlace> {
        coroutineContext.ensureActive()
        val normalized = normalizeNominatimQuery(query)
        if (normalized.length < 2) return emptyList()
        val origin = location()
        val box = origin?.let(DirectionsViewbox::around)
        val substring = SubstringPlaceSearch.from(normalized, box)
        probe?.hasLocation = origin != null
        probe?.hasViewbox = box != null
        return withContext(Dispatchers.IO + DirectionsRequestBudget()) {
            val photonLookup: (suspend () -> List<SelectedOsmPlace>)? = searchPhoton?.takeIf { allowPublicPhoton() }?.let { lookup ->
                {
                    if (!allowPublicPhoton()) throw CancellationException("Arama servisi değişti.")
                    lookup(normalized, probe?.start(DirectionsSearchService.PHOTON))
                }
            }
            val places = nominatim.searchForDirections(normalized, box, probe, substring, searchPhoton = photonLookup, searchSubstring = {
                if (substring == null || substring.box == null && substring.area == null) emptyList()
                else nearby.searchSubstring(substring, probe?.start(DirectionsSearchService.OVERPASS))
            }) {
                if (box == null) emptyList() else nearby.search(normalized, box, probe?.start(DirectionsSearchService.OVERPASS))
            }
            coroutineContext.ensureActive()
            rankDirectionsPlaces(places, origin).take(20)
        }
    }
}

internal class DirectionsViewbox private constructor(val value: String) {
    private val bounds = value.split(',')
    val overpassValue: String = bounds.let { (west, north, east, south) -> "$south,$west,$north,$east" }
    private val longitude = bounds[0].toDouble()..bounds[2].toDouble()
    private val latitude = bounds[3].toDouble()..bounds[1].toDouble()

    fun contains(place: SelectedOsmPlace) = place.latitude in latitude && place.longitude in longitude

    companion object {
        fun around(origin: WeatherCoordinate): DirectionsViewbox? {
            // Round the center before expanding it. Use integer hundredths for the boundary checks.
            val latitude = roundedHundredths(origin.latitude)
            val longitude = roundedHundredths(origin.longitude)
            val west = longitude - 25
            val east = longitude + 25
            val north = latitude + 20
            val south = latitude - 20
            if (west < -18_000 || east > 18_000 || south < -9_000 || north > 9_000) return null
            return DirectionsViewbox(String.format(Locale.ROOT, "%.2f,%.2f,%.2f,%.2f",
                west / 100.0, north / 100.0, east / 100.0, south / 100.0))
        }

        private fun roundedHundredths(value: Double): Int =
            BigDecimal.valueOf(value).setScale(1, RoundingMode.HALF_UP).movePointRight(2).toInt()
    }
}

internal fun rankDirectionsPlaces(places: List<SelectedOsmPlace>, origin: WeatherCoordinate?): List<SelectedOsmPlace> {
    if (origin == null) return places
    return places.map { place ->
        place to WeatherEngine.distanceMeters(origin, WeatherCoordinate(place.latitude, place.longitude))
    }.sortedBy { it.second }.map { it.first }
}
