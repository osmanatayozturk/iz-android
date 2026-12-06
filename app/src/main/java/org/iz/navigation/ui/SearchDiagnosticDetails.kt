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
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import org.iz.navigation.integration.DirectionsSearchDiagnostic
import org.iz.navigation.integration.DirectionsSearchService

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
            diagnostic.attempts.forEach { attempt ->
                Text(attempt.service.label, style = style)
                Text(if (attempt.fromCache) "Önbellek isabeti" else "Önbellek isabeti yok", style = style)
                attempt.rawCount?.let { Text("Ham kayıt $it", style = style) }
                attempt.filteredCount?.let { Text("Süzülen sonuç $it", style = style) }
            }
            Text("Sonuç kodu ${diagnostic.result.name} · ${diagnostic.resultCount} sonuç", style = style)
        }
    }
}

private val DirectionsSearchService.label: String
    get() = when (this) {
        DirectionsSearchService.NOMINATIM_FIRST -> "Nominatim · İlk sayfa"
        DirectionsSearchService.NOMINATIM_CONTINUATION -> "Nominatim · Devam sayfası"
        DirectionsSearchService.NOMINATIM_BOUNDED -> "Nominatim · Yerel arama"
        DirectionsSearchService.OVERPASS -> "Overpass · Yerel ad araması"
    }
