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
import org.iz.navigation.integration.OsmServiceException
import org.iz.navigation.navigation.NavigationState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PhonePlaceSearchDiagnosticsUiTest {
    @get:Rule val compose = createComposeRule()

    private val place = SelectedOsmPlace("Sentetik kafe", 1.234567, 2.345678, OsmRef(OsmType.NODE, 910_001))

    @Test fun placeDialogKeepsOnlyTheLatestSubmissionSummary() {
        val requests = mutableListOf<String>()
        var selected: SelectedOsmPlace? = null
        val firstQuery = "Sentetik arama"
        val secondQuery = "Sentetik hata"
        val search: SearchWithDiagnostics = { query, publish ->
            requests += query
            if (query == firstQuery) {
                publish(DirectionsSearchDiagnostic(
                    hasLocation = true, hasViewbox = true, result = DirectionsSearchResult.RESULTS, resultCount = 1,
                    attempts = listOf(DirectionsSearchAttempt(DirectionsSearchService.NOMINATIM_BOUNDED, true, 3, 1)),
                ))
                listOf(place)
            } else {
                check(query == secondQuery)
                publish(DirectionsSearchDiagnostic(
                    hasLocation = false, hasViewbox = false, result = DirectionsSearchResult.FAILED, resultCount = 0,
                    attempts = listOf(DirectionsSearchAttempt(DirectionsSearchService.NOMINATIM_FIRST, false, null, null)),
                ))
                throw OsmServiceException("Yer araması şu an kullanılamıyor (502).")
            }
        }
        compose.setContent { IzTheme {
            OsmSearchDialog(onDismiss = {}, onSelect = { selected = it }, searchWithDiagnostics = search)
        } }

        val input = compose.onNodeWithTag("osm-search-query")
        input.performScrollTo().performTextReplacement(firstQuery)
        compose.onNodeWithTag("osm-search-diagnostics-toggle").assertDoesNotExist()
        compose.runOnIdle { assertEquals(emptyList<String>(), requests) }
        input.performImeAction()
        compose.onNodeWithTag("osm-search-diagnostics-toggle").performScrollTo().performClick()
        assertDetail("osm-search", "Arama kutusu var")
        assertDetail("osm-search", "Nominatim · Yerel arama")
        assertDetail("osm-search", "Önbellek isabeti")
        assertDetail("osm-search", "Ham kayıt 3")
        assertDetail("osm-search", "Süzülen sonuç 1")
        assertDetail("osm-search", "Sonuç kodu RESULTS · 1 sonuç")
        assertAbsentFromDetails("osm-search", firstQuery, place.name, "1.234567", "910001")
        compose.runOnIdle { assertNull(selected) }

        input.performScrollTo().performTextReplacement(secondQuery)
        compose.onNodeWithTag("osm-search-diagnostics-toggle").assertDoesNotExist()
        input.performImeAction()
        compose.onNodeWithTag("osm-search-error").performScrollTo().assertTextContains("502", substring = true)
        compose.onNodeWithTag("osm-search-diagnostics-details").assertDoesNotExist()
        compose.onNodeWithTag("osm-search-diagnostics-toggle").performScrollTo().performClick()
        assertDetail("osm-search", "Arama kutusu yok")
        assertDetail("osm-search", "Nominatim · İlk sayfa")
        assertDetail("osm-search", "Sonuç kodu FAILED · 0 sonuç")
        assertAbsentFromDetails("osm-search", "Yerel arama", "Ham kayıt 3", firstQuery, secondQuery)
        compose.runOnIdle { assertEquals(listOf(firstQuery, secondQuery), requests) }
    }

    @Test fun quickDirectionsShowsItsSummaryAndWaitsForAnExplicitResultChoice() {
        val requests = mutableListOf<String>()
        val search: SearchWithDiagnostics = { query, publish ->
            requests += query
            publish(DirectionsSearchDiagnostic(
                hasLocation = true, hasViewbox = true, result = DirectionsSearchResult.RESULTS, resultCount = 1,
                attempts = listOf(
                    DirectionsSearchAttempt(DirectionsSearchService.NOMINATIM_FIRST, true, 0, 0),
                    DirectionsSearchAttempt(DirectionsSearchService.OVERPASS, false, 5, 1),
                ),
            ))
            listOf(place)
        }
        val navigation = MutableStateFlow(NavigationState())
        compose.setContent { IzTheme {
            QuickDirectionsDialog(
                places = emptyList(), navigationState = navigation, locate = { error("Konum okunmamalı") },
                validateOrigin = {}, plan = { _, _, _, _ -> error("Rota planlanmamalı") },
                activate = { _, _, _ -> error("Tarif başlatılmamalı") },
                onDismiss = {}, onStarted = { error("Tarif başlatılmamalı") },
                searchWithDiagnostics = search,
            )
        } }
        val list = compose.onNodeWithTag("quick-destinations")
        val input = compose.onNodeWithTag("quick-search-query")
        input.performTextReplacement("Sentetik ka")
        compose.runOnIdle { assertEquals(emptyList<String>(), requests) }
        input.performImeAction()
        list.performScrollToNode(hasTestTag("quick-search-diagnostics-toggle"))
        compose.onNodeWithTag("quick-search-diagnostics-toggle").performClick()
        assertDetail("quick-search", "Overpass · Yerel ad araması")
        assertDetail("quick-search", "Ham kayıt 5")
        assertDetail("quick-search", "Süzülen sonuç 1")
        assertAbsentFromDetails("quick-search", "Sentetik ka", place.name, "2.345678", "910001")
        compose.onNodeWithTag("quick-route-options").assertDoesNotExist()

        val result = hasText(place.name) and hasClickAction()
        list.performScrollToNode(result)
        compose.onNode(result).performClick()
        compose.onNodeWithTag("quick-route-options").assertIsDisplayed()
        compose.onNodeWithText(place.name).assertIsDisplayed()
        compose.onNodeWithTag("quick-search-diagnostics-details").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(listOf("Sentetik ka"), requests)
            assertEquals(NavigationState(), navigation.value)
        }
    }

    private fun assertDetail(prefix: String, text: String) {
        compose.onNode(hasAnyAncestor(hasTestTag("$prefix-diagnostics-details")) and hasText(text)).assertExists()
    }

    private fun assertAbsentFromDetails(prefix: String, vararg text: String) {
        val details = hasAnyAncestor(hasTestTag("$prefix-diagnostics-details"))
        text.forEach { compose.onNode(details and hasText(it, substring = true)).assertDoesNotExist() }
    }
}
