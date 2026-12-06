package org.iz.navigation.ui

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.flow.MutableStateFlow
import org.iz.navigation.data.OsmRef
import org.iz.navigation.data.OsmType
import org.iz.navigation.data.SelectedOsmPlace
import org.iz.navigation.integration.DirectionsSearchAttempt
import org.iz.navigation.integration.DirectionsSearchDiagnostic
import org.iz.navigation.integration.DirectionsSearchResult
import org.iz.navigation.integration.DirectionsSearchService
import org.iz.navigation.navigation.NavigationState
import org.iz.navigation.navigation.QuickSearchLocationReason
import org.iz.navigation.navigation.QuickSearchLocationResult
import org.iz.navigation.weather.WeatherCoordinate
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(AndroidJUnit4::class)
class QuickDirectionsLocationFallbackAcceptanceTest {
    @get:Rule val compose = createComposeRule()
    private val publicOrigin = WeatherCoordinate(39.93, 32.85)
    private val gabo = SelectedOsmPlace("Gabo Kitchen Ankara", 39.925, 32.855, OsmRef(OsmType.NODE, 11011451353))
    private val gabon = SelectedOsmPlace("Gabon", -.59, 11.61, OsmRef(OsmType.RELATION, 192793))
    private val receivedOrigins = CopyOnWriteArrayList<WeatherCoordinate?>()
    private val destinations = "quick-destinations"
    private val earlierHeading = "Önceki yerel OSM sonuçları"
    private val generalHeading = "Genel arama sonuçları"

    @Test fun repeatWithoutFixKeepsEarlierLocalVenueSeparateAndSelectable() {
        render(QuickSearchLocationResult(publicOrigin, QuickSearchLocationReason.AVAILABLE),
            QuickSearchLocationResult(null, QuickSearchLocationReason.TIMEOUT))
        enterQuery()
        submit(expectedCount = 1)
        show(gabo.name)
        show(gabon.name)
        compose.onNodeWithText(earlierHeading).assertDoesNotExist()

        submit(expectedCount = 2)
        compose.onNodeWithTag(destinations).performScrollToNode(hasTestTag("quick-search-general-notice"))
        compose.onNodeWithTag("quick-search-general-notice").assertTextContains(
            "Konum zamanında alınamadı. Yer adının yanına şehir veya ilçe ekleyip yeniden ara.")
        show(earlierHeading)
        show(gabo.name)
        show(generalHeading)
        show(gabon.name)
        assertEquals(listOf(publicOrigin, null), receivedOrigins.toList())

        val restaurant = hasText(gabo.name) and !hasSetTextAction()
        compose.onNodeWithTag(destinations).performScrollToNode(restaurant)
        compose.onNode(restaurant).performClick()
        compose.onNodeWithTag("quick-route-options").performScrollToNode(hasText(gabo.name))
        compose.onNodeWithText(gabo.name).assertIsDisplayed()
    }

    @Test fun firstSearchWithoutFixShowsOnlyGeneralResultsAndCityHint() {
        render(QuickSearchLocationResult(null, QuickSearchLocationReason.NO_USABLE_FIX))
        enterQuery()
        submit(expectedCount = 1)
        compose.onNodeWithTag(destinations).performScrollToNode(hasTestTag("quick-search-general-notice"))
        compose.onNodeWithTag("quick-search-general-notice").assertTextContains(
            "Kullanılabilir konum alınamadı. Yer adının yanına şehir veya ilçe ekleyip yeniden ara.")
        show(generalHeading)
        show(gabon.name)
        compose.onNodeWithText(earlierHeading).assertDoesNotExist()
        compose.onNodeWithText(gabo.name).assertDoesNotExist()
        assertEquals(listOf<WeatherCoordinate?>(null), receivedOrigins.toList())
    }

    private fun render(vararg fixes: QuickSearchLocationResult) {
        val nav = MutableStateFlow(NavigationState())
        compose.setContent {
            IzTheme {
                QuickDirectionsDialog(
                    places = emptyList(), navigationState = nav,
                    locate = { error("Selecting the result must not start guidance") }, validateOrigin = {},
                    plan = { _, _, _, _ -> error("A route must not be computed") },
                    activate = { _, _, _ -> error("A route must not be activated") },
                    onDismiss = {}, onStarted = { error("A route must not start") },
                    searchLocation = { fixes[receivedOrigins.size] },
                    searchWithLocation = { query, diagnostic, locate ->
                        assertEquals("Gabo", query)
                        val origin = locate()
                        val local = origin != null
                        val results = if (local) listOf(gabo, gabon) else listOf(gabon)
                        val followUp = if (local) DirectionsSearchService.NOMINATIM_BOUNDED
                            else DirectionsSearchService.NOMINATIM_CONTINUATION
                        diagnostic(DirectionsSearchDiagnostic(local, local, listOf(
                            DirectionsSearchAttempt(DirectionsSearchService.NOMINATIM_FIRST, false, 1, 1),
                            DirectionsSearchAttempt(followUp, false, if (local) 1 else 0, if (local) 1 else 0),
                        ), DirectionsSearchResult.RESULTS, results.size))
                        receivedOrigins += origin
                        results
                    },
                )
            }
        }
    }

    private fun enterQuery() {
        compose.onNodeWithTag(destinations).performScrollToNode(hasTestTag("quick-search-query"))
        compose.onNodeWithTag("quick-search-query").performTextInput("Gabo")
    }

    private fun submit(expectedCount: Int) {
        val submit = hasTestTag("quick-search-submit")
        compose.onNodeWithTag(destinations).performScrollToNode(submit)
        compose.onNode(submit).performClick()
        compose.waitUntil(5_000) {
            receivedOrigins.size == expectedCount && compose.onAllNodes(submit and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        compose.waitForIdle()
    }

    private fun show(label: String) {
        compose.onNodeWithTag(destinations).performScrollToNode(hasText(label))
        compose.onNodeWithText(label).assertIsDisplayed()
    }
}
