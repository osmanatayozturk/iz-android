package org.iz.navigation.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.iz.navigation.data.OsmRef
import org.iz.navigation.data.OsmType
import org.iz.navigation.data.SelectedOsmPlace
import org.iz.navigation.integration.MapPlaceCandidate
import org.iz.navigation.integration.MapOutlineReadResult
import org.iz.navigation.integration.mapCandidateHits
import org.iz.navigation.integration.rankMapCandidates
import org.iz.navigation.integration.validCoordinate
import org.iz.navigation.integration.NearbyCode
import org.iz.navigation.integration.NearbyStage
import org.iz.navigation.integration.NearbyDiagnostic
import org.iz.navigation.integration.NearbyFailure
import org.iz.navigation.integration.NearbyProbe
import org.iz.navigation.integration.diagnostic

private const val MAP_READ_TIMEOUT_MILLIS = 20_000L

internal data class PlaceInformationDiscoveryState(val open: Boolean = false, val busy: Boolean = false,
    val candidates: List<MapPlaceCandidate> = emptyList(), val selectedRef: OsmRef? = null,
    val hitRefs: Set<OsmRef> = emptySet(), val message: String? = null, val retryable: Boolean = false,
    val outlineBusy: Boolean = false, val outlineRetryable: Boolean = false, val outlineMessage: String? = null,
    val generation: Long = 0, val identity: Any? = null, val diagnostic: NearbyDiagnostic? = null,
    val canSearchNominatim: Boolean = false) {
    val visibleCandidates get() = candidates.filter { hitRefs.isEmpty() || it.place.osmRef in hitRefs }
    val selectedCandidate get() = candidates.firstOrNull { it.place.osmRef == selectedRef }
    val choices get() = visibleCandidates.map { it.place }
    val overlay get() = candidates.map { it.place }
}

/** One transient selection shared by the real map and nonmodal list. IO starts only on explicit actions. */
internal class PlaceInformationDiscoveryOwner(private val scope: CoroutineScope,
    private val nearby: suspend (Double, Double) -> List<MapPlaceCandidate>,
    private val onSelect: (SelectedOsmPlace) -> Unit, private val identity: () -> Any?,
    private val stillCurrent: () -> Boolean = { true },
    private val outline: (suspend (MapPlaceCandidate) -> MapOutlineReadResult)? = null,
    private val nowMillis: () -> Long = { System.nanoTime() / 1_000_000 },
    private val informationAt: (suspend (Double, Double) -> List<MapPlaceCandidate>)? = null) {
    var state by mutableStateOf(PlaceInformationDiscoveryState())
        private set
    private var generation = 0L
    private var job: Job? = null
    private var deadline: Job? = null
    private var lastTap: Triple<Double, Double, Double>? = null
    private var selectionGeneration = 0L
    private var outlineJob: Job? = null
    private var outlineDeadline: Job? = null
    private fun cancelOutline() {
        selectionGeneration++
        outlineDeadline?.cancel(); outlineDeadline = null
        val previous = outlineJob
        outlineJob = null
        cancelRead(previous)
    }

    // A transport's cancellation handler can block while it closes a socket.
    private fun cancelRead(read: Job?) {
        if (read?.isActive == true) scope.launch(Dispatchers.IO) { read.cancel() }
    }

    private fun cancelDiscovery() {
        deadline?.cancel(); deadline = null
        val previous = job
        job = null
        cancelRead(previous)
    }

    fun tap(latitude: Double, longitude: Double, zoom: Double) {
        discover(latitude, longitude, zoom, nearby, alternative = false)
    }

    fun searchNominatim(token: Long) {
        val read = informationAt ?: return
        if (!state.canSearchNominatim || state.busy || !accepts(token, state.identity)) return
        val (lat, lon, zoom) = lastTap ?: return
        discover(lat, lon, zoom, read, alternative = true)
    }

    private fun discover(latitude: Double, longitude: Double, zoom: Double,
        read: suspend (Double, Double) -> List<MapPlaceCandidate>, alternative: Boolean) {
        if (!scope.isActive || !stillCurrent() || !validCoordinate(latitude, longitude)) return
        val token = ++generation
        cancelDiscovery()
        cancelOutline()
        val expected = identity()
        lastTap = Triple(latitude, longitude, zoom)
        if (zoom < 16) {
            state = PlaceInformationDiscoveryState(open = true, message = "Yakındaki yerleri seçmek için haritayı yakınlaştır.", generation = token, identity = expected)
            return
        }
        state = PlaceInformationDiscoveryState(open = true, busy = true, generation = token, identity = expected)
        val started = nowMillis()
        fun fail(cause: NearbyFailure) {
            val diagnostic = cause.diagnostic(nowMillis() - started)
            state = state.copy(busy = false, generation = generation, retryable = true, diagnostic = diagnostic,
                canSearchNominatim = !alternative && informationAt != null && cause.allowsNominatimLookup(),
                message = when (diagnostic.code) {
                    NearbyCode.ND_NETWORK_TIMEOUT, NearbyCode.ND_DISCOVERY_TIMEOUT -> "Yakındaki yerler zamanında alınamadı."
                    NearbyCode.ND_HTTP_REJECTED -> if ((diagnostic.httpStatus ?: 0) in 500..599)
                        "Harita servisi sorguyu tamamlayamadı (HTTP ${diagnostic.httpStatus}). Biraz sonra aynı noktada yeniden dene."
                    else "Harita servisi yer sorgusunu kabul etmedi."
                    NearbyCode.ND_SERVICE_WAIT -> "Harita servisi yeni bir sorgudan önce beklemeni istiyor."
                    NearbyCode.ND_LOCAL_LIMIT -> "Harita sorgularının kullanım sınırına ulaşıldı."
                    NearbyCode.ND_INVALID_RESPONSE, NearbyCode.ND_MISSING_RESPONSE -> "Harita servisinin yanıtı okunamadı."
                    else -> "Yakındaki yerler alınamadı. Nedeni için teknik ayrıntıya bakabilirsin."
                })
        }
        fun expire() {
            if (token != generation) return
            val active = accepts(token, expected)
            generation++
            if (active) fail(NearbyFailure(NearbyCode.ND_DISCOVERY_TIMEOUT, NearbyStage.DISCOVERY))
            else state = PlaceInformationDiscoveryState(generation = generation)
            cancelDiscovery()
        }
        // This deadline does not wait for the read or its cancellation to finish.
        deadline = scope.launch {
            delay(MAP_READ_TIMEOUT_MILLIS)
            expire()
        }
        job = scope.launch {
            try {
                if (!accepts(token, expected)) return@launch
                val found = read(latitude, longitude)
                ensureActive()
                if (!accepts(token, expected)) return@launch
                if (nowMillis() - started >= MAP_READ_TIMEOUT_MILLIS) {
                    expire()
                    return@launch
                }
                val result = rankMapCandidates(found, latitude, longitude)
                val single = result.candidates.singleOrNull()?.takeUnless { alternative || it.requiresConfirmation }
                state = PlaceInformationDiscoveryState(open = single == null, candidates = result.candidates,
                    selectedRef = single?.place?.osmRef,
                    message = when {
                        alternative && result.candidates.isEmpty() -> "Nominatim bu noktaya yeterince yakın bir mekân doğrulayamadı."
                        alternative -> "Nominatim’in önerdiği yeri kontrol edip seç."
                        result.candidates.isEmpty() -> "Yakında bir OSM yeri veya bina bulunamadı. Yeni OSM mekânı için haritaya uzun basabilirsin."
                        result.capped -> "İlk 50 yer gösteriliyor. Daha belirgin bir noktaya dokunarak daraltabilirsin."
                        else -> null }, generation = token, identity = expected)
                // One candidate keeps the existing direct information path; no preview geometry read.
                if (single != null) onSelect(single.place)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                if (accepts(token, expected)) {
                    if (nowMillis() - started >= MAP_READ_TIMEOUT_MILLIS) expire()
                    else fail(NearbyProbe().failure(failure))
                }
            } finally {
                if (generation == token) {
                    deadline?.cancel(); deadline = null
                    job = null
                    state = state.copy(busy = false)
                }
            }
        }
    }

    private fun accepts(token: Long, expected: Any?) = scope.isActive && token == generation && stillCurrent() && identity() == expected
    fun choose(place: SelectedOsmPlace, token: Long) {
        if (token != state.generation) return
        if (!accepts(token, state.identity)) { close(); return }
        if (place in state.choices) selectCandidate(place)
    }
    fun selectRendered(place: SelectedOsmPlace): Boolean = selectRendered(listOf(place))
    fun selectRendered(hits: List<SelectedOsmPlace>): Boolean {
        if (!accepts(state.generation, state.identity)) { close(); return false }
        val matched = mapCandidateHits(state.candidates, hits)
        if (matched.isEmpty()) return false
        if (matched.size == 1) {
            state = state.copy(open = true, hitRefs = emptySet())
            selectCandidate(matched.single().place)
        } else {
            cancelOutline()
            state = state.copy(open = true, selectedRef = null, hitRefs = matched.mapNotNull { it.place.osmRef }.toSet(),
                candidates = state.candidates.map { it.copy(outline = null) }, outlineBusy = false,
                outlineRetryable = false, outlineMessage = null, message = "Bu noktada birden fazla yer var. Listeden seçim yap.")
        }
        return true
    }
    private fun selectCandidate(place: SelectedOsmPlace, force: Boolean = false) {
        if (!force && state.selectedRef == place.osmRef) return
        cancelOutline()
        state = state.copy(selectedRef = place.osmRef, candidates = state.candidates.map { it.copy(outline = null) },
            outlineBusy = false, outlineRetryable = false, outlineMessage = null)
        val candidate = state.selectedCandidate ?: return
        if (place.osmRef?.type == OsmType.RELATION) {
            state = state.copy(outlineMessage = "Çok parçalı nesnenin sınırı çizilmiyor; konumu nokta olarak işaretlendi.")
            return
        }
        val read = outline ?: return
        if (place.osmRef?.type != OsmType.WAY) return
        val request = state.generation
        val expected = state.identity
        val selection = selectionGeneration
        fun current() = accepts(request, expected) && selection == selectionGeneration && state.selectedRef == place.osmRef
        state = state.copy(outlineBusy = true)
        val started = nowMillis()
        fun expire() {
            if (selection != selectionGeneration) return
            state = if (current()) state.copy(outlineBusy = false, outlineRetryable = true,
                outlineMessage = "Sınır 20 saniyede alınamadı. Konum noktası ve yer bilgileri kullanılabilir.")
            else state.copy(outlineBusy = false)
            cancelOutline()
        }
        outlineDeadline = scope.launch {
            delay(MAP_READ_TIMEOUT_MILLIS)
            expire()
        }
        outlineJob = scope.launch {
            try {
                if (!current()) return@launch
                val result = read(candidate)
                ensureActive()
                if (!current()) return@launch
                if (nowMillis() - started >= MAP_READ_TIMEOUT_MILLIS) {
                    expire()
                    return@launch
                }
                state = state.copy(candidates = state.candidates.map { if (it.place.osmRef == place.osmRef) it.copy(outline = result.outline) else it },
                    outlineMessage = result.message, outlineRetryable = result.outline == null)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                if (current()) {
                    if (nowMillis() - started >= MAP_READ_TIMEOUT_MILLIS) expire()
                    else state = state.copy(outlineRetryable = true,
                        outlineMessage = "Sınır alınamadı. Konum noktası ve yer bilgileri kullanılabilir; istersen yeniden dene.")
                }
            } finally {
                if (selection == selectionGeneration) {
                    outlineDeadline?.cancel(); outlineDeadline = null; outlineJob = null
                    state = state.copy(outlineBusy = false)
                }
            }
        }
    }
    fun retryOutline(token: Long = state.generation, selected: OsmRef? = state.selectedRef) {
        if (!state.outlineBusy && state.outlineRetryable && selected == state.selectedRef && accepts(token, state.identity))
            state.selectedCandidate?.let { selectCandidate(it.place, force = true) }
    }
    fun showAll() { if (accepts(state.generation, state.identity)) state = state.copy(hitRefs = emptySet(), message = null) }
    fun openInformation(token: Long = state.generation, selected: OsmRef? = state.selectedRef) {
        if (token != state.generation || selected != state.selectedRef) return
        if (!accepts(state.generation, state.identity)) { close(); return }
        state.selectedCandidate?.let { onSelect(it.place) } // Retain list, scroll and selection beneath information.
    }
    fun retry(token: Long = state.generation) {
        if (!state.busy && state.retryable && accepts(token, state.identity))
            lastTap?.let { tap(it.first, it.second, it.third) }
    }
    fun close() {
        generation++
        cancelOutline()
        cancelDiscovery()
        lastTap = null
        state = PlaceInformationDiscoveryState(generation = generation)
    }
}

private fun NearbyFailure.allowsNominatimLookup(): Boolean = when {
    httpStatus == 429 || code in setOf(NearbyCode.ND_LOCAL_LIMIT, NearbyCode.ND_LOCAL_STATE, NearbyCode.ND_SERVICE_WAIT) -> false
    httpStatus in setOf(502, 504) || code in setOf(NearbyCode.ND_NETWORK_TIMEOUT, NearbyCode.ND_DISCOVERY_TIMEOUT) -> true
    server == "Dresel" && httpStatus == null && stage == NearbyStage.NETWORK ->
        code in setOf(NearbyCode.ND_CONNECTION, NearbyCode.ND_DNS, NearbyCode.ND_TLS)
    else -> false
}
