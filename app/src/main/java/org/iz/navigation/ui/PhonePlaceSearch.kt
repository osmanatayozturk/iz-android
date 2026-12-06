package org.iz.navigation.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CoroutineScope
import org.iz.navigation.IzApplication
import org.iz.navigation.data.SelectedOsmPlace
import org.iz.navigation.integration.OsmPlaces
import org.iz.navigation.integration.OsmServiceSettings
import org.iz.navigation.navigation.QuickSearchLocationResult

@Composable
internal fun rememberPhonePlaceSearch(
    scope: CoroutineScope,
    initialQuery: String,
    searchPlaces: (suspend (String) -> List<SelectedOsmPlace>)?,
    searchWithDiagnostics: SearchWithDiagnostics?,
    searchLocation: (suspend () -> QuickSearchLocationResult?)? = null,
    searchWithLocation: SearchWithLocation? = null,
): OsmSearchController {
    val context = LocalContext.current
    val currentLocation by rememberUpdatedState(searchLocation)
    val settings = remember(context) { OsmServiceSettings(context) }
    val controller = remember(context, scope, initialQuery, searchPlaces, searchWithDiagnostics, searchWithLocation) {
        when {
            searchPlaces != null -> OsmSearchController(scope, initialQuery, searchPlaces)
            searchWithDiagnostics != null -> OsmSearchController.withDiagnostics(scope, initialQuery, searchWithDiagnostics)
            else -> {
                val service by lazy { OsmPlaces(context) }
                OsmSearchController.withLocation(scope, initialQuery, locate = {
                    val injected = currentLocation
                    if (injected != null) injected()
                    else (context.applicationContext as? IzApplication)?.navigation?.quickSearchLocation()
                }, search = searchWithLocation ?: { query, diagnostic, location ->
                    service.searchForDirections(query, diagnostic, location)
                })
            }
        }
    }
    DisposableEffect(controller, settings) {
        val stop = settings.observeChanges(controller::settingsChanged)
        onDispose { stop(); controller.close() }
    }
    return controller
}
