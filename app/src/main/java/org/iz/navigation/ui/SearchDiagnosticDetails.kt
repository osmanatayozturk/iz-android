package org.iz.navigation.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import org.iz.navigation.integration.DirectionsSearchDiagnostic
import org.iz.navigation.integration.DirectionsSearchService
import org.iz.navigation.navigation.QuickSearchLocationReason

internal const val PLACE_SEARCH_ATTRIBUTION = "Nominatim, Photon ve Overpass yer aramasında kullanılır. Sonuçlar © OpenStreetMap katkıcıları."

@Composable
internal fun SearchDiagnosticDetails(diagnostic: DirectionsSearchDiagnostic, submission: Long, prefix: String) {
    var expanded by remember(submission) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth()) {
        TextButton(onClick = { expanded = !expanded }, modifier = Modifier.heightIn(min = 48.dp)
            .testTag("$prefix-diagnostics-toggle")
            .semantics { stateDescription = if (expanded) "Açık" else "Kapalı" }) {
            Text("Teknik ayrıntı")
        }
        if (expanded) Column(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp).testTag("$prefix-diagnostics-details"),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            val style = MaterialTheme.typography.bodySmall
            Text(if (diagnostic.hasViewbox) "Arama kutusu var" else "Arama kutusu yok", style = style)
            diagnostic.locationReason?.let { Text("Konum kodu ${it.name}", style = style) }
            diagnostic.attempts.forEach { attempt ->
                Text(attempt.service.label, style = style)
                attempt.failure?.let { failure ->
                    Text("Aşama ${failure.stage.name} · ${failure.code.name}", style = style)
                    failure.httpStatus?.let { Text("HTTP $it", style = style) }
                }
                Text(if (attempt.fromCache) "Önbellek isabeti" else "Önbellek isabeti yok", style = style)
                attempt.rawCount?.let { Text("Ham kayıt $it", style = style) }
                attempt.filteredCount?.let { Text("Süzülen sonuç $it", style = style) }
            }
            Text("Sonuç kodu ${diagnostic.result.name} · ${diagnostic.resultCount} sonuç", style = style)
        }
    }
}

internal val DirectionsSearchDiagnostic.isGeneralSearch: Boolean
    get() = !hasViewbox && (hasLocation || locationReason != null)

@Composable
internal fun GeneralPlaceSearchNotice(diagnostic: DirectionsSearchDiagnostic, prefix: String) {
    val explanation = if (diagnostic.hasLocation) "Bu konumla yerel arama alanı oluşturulamadı." else when (diagnostic.locationReason) {
        QuickSearchLocationReason.NO_PERMISSION -> "Konum izni yok."
        QuickSearchLocationReason.STALE -> "Güncel konum alınamadı. Son konum ölçümü eski."
        QuickSearchLocationReason.TIMEOUT -> "Konum zamanında alınamadı."
        QuickSearchLocationReason.NO_USABLE_FIX, QuickSearchLocationReason.AVAILABLE, null ->
            "Kullanılabilir konum alınamadı."
    }
    val scope = if (diagnostic.attempts.any { it.service == DirectionsSearchService.OVERPASS }) {
        "Parçalı ad aramasında sorguda yazılan yer adı kullanılır."
    } else {
        "Yer adının yanına şehir veya ilçe ekleyip yeniden ara."
    }
    Text("$explanation $scope",
        Modifier.testTag("$prefix-general-notice").semantics { liveRegion = LiveRegionMode.Polite },
        style = MaterialTheme.typography.bodySmall)
}

@Composable
internal fun EarlierLocalPlaceSearchHeading() {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("Önceki yerel OSM sonuçları", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
        Text("Bu ekranda aynı sorguyla daha önce bulundu. Sıra önceki aramaya ait.",
            style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
internal fun GeneralPlaceSearchHeading() {
    Text("Genel arama sonuçları", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
}

private val DirectionsSearchService.label: String
    get() = when (this) {
        DirectionsSearchService.NOMINATIM_FIRST -> "Nominatim · İlk sayfa"
        DirectionsSearchService.NOMINATIM_CONTINUATION -> "Nominatim · Devam sayfası"
        DirectionsSearchService.NOMINATIM_BOUNDED -> "Nominatim · Yerel arama"
        DirectionsSearchService.OVERPASS -> "Overpass · Yerel ad araması"
        DirectionsSearchService.PHOTON -> "Photon · Yer adı araması"
    }
