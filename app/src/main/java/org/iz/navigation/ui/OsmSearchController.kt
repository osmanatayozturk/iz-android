package org.iz.navigation.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.iz.navigation.data.SelectedOsmPlace
import org.iz.navigation.integration.DirectionsSearchDiagnostic
import org.iz.navigation.integration.DirectionsSearchResult
import org.iz.navigation.integration.DirectionsViewbox
import org.iz.navigation.integration.OsmServiceException
import org.iz.navigation.navigation.QuickSearchLocationResult
import org.iz.navigation.weather.WeatherCoordinate
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

internal data class OsmSearchUiState(
    val query: String,
    val results: List<SelectedOsmPlace> = emptyList(),
    val busy: Boolean = false,
    val searched: Boolean = false,
    val error: String? = null,
    val diagnostic: DirectionsSearchDiagnostic? = null,
    val submissionId: Long = 0,
    val earlierLocalResults: List<SelectedOsmPlace> = emptyList(),
)

/** Dialog UI scope only. An edit invalidates responses even if the same text is entered again. */
internal class OsmSearchController private constructor(
    private val scope: CoroutineScope,
    initialQuery: String,
    private val locate: suspend () -> QuickSearchLocationResult?,
    private val search: SearchWithLocation,
) {
    constructor(scope: CoroutineScope, initialQuery: String, search: suspend (String) -> List<SelectedOsmPlace>) :
        this(scope, initialQuery, { null }, { query, _, _ -> search(query) })

    companion object {
        fun withDiagnostics(scope: CoroutineScope, initialQuery: String, search: SearchWithDiagnostics) =
            OsmSearchController(scope, initialQuery, { null }, { query, diagnostic, _ -> search(query, diagnostic) })

        fun withLocation(scope: CoroutineScope, initialQuery: String, locate: suspend () -> QuickSearchLocationResult?,
            search: SearchWithLocation) = OsmSearchController(scope, initialQuery, locate, search)
    }

    private val mutable = MutableStateFlow(OsmSearchUiState(initialQuery))
    val state = mutable.asStateFlow()
    private var generation = 0L
    private var job: Job? = null
    private var lastLocalResults: List<SelectedOsmPlace> = emptyList()

    fun edit(query: String) {
        if (query == mutable.value.query) return
        reset(query)
    }

    fun submit() {
        if (mutable.value.query.isBlank() || mutable.value.busy) return
        val request = ++generation
        val submitted = mutable.value.query.trim()
        mutable.value = OsmSearchUiState(mutable.value.query, busy = true, submissionId = request)
        job = scope.launch(start = CoroutineStart.LAZY) {
            var diagnostic: DirectionsSearchDiagnostic? = null
            var location: QuickSearchLocationResult? = null
            try {
                val results = search(submitted, { diagnostic = it }) {
                    locate().also { location = it }?.coordinate
                }
                if (request == generation && isActive) {
                    val summary = diagnostic?.let { it.copy(locationReason = location?.reason ?: it.locationReason) }
                    val box = location?.coordinate?.let(DirectionsViewbox::around)
                    if (summary?.hasViewbox == true && box != null) {
                        lastLocalResults = results.filter { (it.osmRef?.id ?: 0L) > 0 && box.contains(it) }
                            .distinctBy { it.osmRef }
                    }
                    mutable.value = mutable.value.copy(results = results, searched = true, diagnostic = summary,
                        error = if (summary?.result == DirectionsSearchResult.INCOMPLETE)
                            "Parçalı arama tamamlanamadı. Yeniden denemek için Ara düğmesine dokun." else null,
                        earlierLocalResults = earlierLocalResults(summary, results))
                }
            }
            catch (cancel: CancellationException) { throw cancel }
            catch (failure: Exception) {
                if (request == generation && isActive) {
                    val summary = diagnostic?.let { it.copy(locationReason = location?.reason ?: it.locationReason) }
                    mutable.value = mutable.value.copy(error = searchErrorMessage(failure), diagnostic = summary,
                        earlierLocalResults = earlierLocalResults(summary, emptyList()))
                }
            }
            finally {
                if (request == generation) { job = null; mutable.value = mutable.value.copy(busy = false) }
            }
        }
        job?.start()
    }

    fun settingsChanged() = reset(mutable.value.query)

    fun close() = reset("")

    fun canSelect(submissionId: Long, place: SelectedOsmPlace): Boolean {
        val current = mutable.value
        return current.submissionId == submissionId && !current.busy &&
            (place in current.results || place in current.earlierLocalResults)
    }

    private fun earlierLocalResults(diagnostic: DirectionsSearchDiagnostic?, results: List<SelectedOsmPlace>): List<SelectedOsmPlace> {
        if (diagnostic?.isGeneralSearch != true) return emptyList()
        val currentRefs = results.mapNotNull { it.osmRef }.toSet()
        return lastLocalResults.filterNot { it.osmRef in currentRefs }
    }

    private fun reset(query: String) {
        generation++
        job?.cancel()
        job = null
        lastLocalResults = emptyList()
        mutable.value = OsmSearchUiState(query)
    }
}

internal typealias SearchWithDiagnostics =
    suspend (String, (DirectionsSearchDiagnostic) -> Unit) -> List<SelectedOsmPlace>

internal typealias SearchWithLocation =
    suspend (String, (DirectionsSearchDiagnostic) -> Unit, suspend () -> WeatherCoordinate?) -> List<SelectedOsmPlace>

// Only this screen's existing controlled exception contracts may supply a specific UI message.
// Return local literals/reconstructed numeric codes; never forward arbitrary diagnostic text.
private const val searchConnectionMessage = "Arama servisine ulaşılamadı. Bağlantını kontrol edip yeniden ara."
private const val searchGenericMessage = "Arama tamamlanamadı. Biraz sonra yeniden dene."
private const val searchQueryLimitMessage = "Arama en fazla 200 karakter olabilir."
private val controlledSearchServiceMessages = setOf(
    "Yer arama servisi beklememizi istiyor. Biraz sonra yeniden ara.",
    "Servis boş yanıt verdi.",
    "Servis yanıtı boyut sınırını aştı.",
)
private val controlledSearchStateMessages = setOf(
    "Arama sınırı kaydedilemedi.",
    "Arama bekleme süresi kaydedilemedi.",
)
private val searchHttpMessage = Regex("""Yer araması şu an kullanılamıyor \(([1-5][0-9]{2})\)\.""")

private fun searchErrorMessage(failure: Exception): String = when (failure) {
    is OsmServiceException -> controlledSearchServiceMessages.firstOrNull { it == failure.message }
        ?: searchHttpMessage.matchEntire(failure.message.orEmpty())?.let {
            "Yer araması şu an kullanılamıyor (${it.groupValues[1].toInt()})."
        } ?: searchGenericMessage
    is UnknownHostException, is SocketException, is SocketTimeoutException -> searchConnectionMessage
    is IllegalArgumentException -> if (failure.message == searchQueryLimitMessage) searchQueryLimitMessage else searchGenericMessage
    is IllegalStateException -> controlledSearchStateMessages.firstOrNull { it == failure.message } ?: searchGenericMessage
    else -> searchGenericMessage
}
