package org.iz.navigation.ui

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.iz.navigation.data.OsmRef
import org.iz.navigation.data.OsmType
import org.iz.navigation.integration.DirectionsPlaceSearch
import org.iz.navigation.integration.DirectionsSearchDiagnostic
import org.iz.navigation.integration.DirectionsSearchResult
import org.iz.navigation.integration.DirectionsSearchService
import org.iz.navigation.integration.NominatimSearch
import org.iz.navigation.integration.PartialNameOverpassSearch
import org.iz.navigation.navigation.NavigationState
import org.iz.navigation.navigation.QuickSearchLocationReason
import org.iz.navigation.navigation.QuickSearchLocationResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class HamamWithoutLocationAcceptanceTest {
    @get:Rule val compose = createComposeRule()

    @Test fun staleLocationShortHamamQueryFindsPublicNodeAndOpensVehiclePicker() {
        val shortQuery = "Keçiören Hamam"
        val targetName = "Keçiören Hamamı"
        val expectedRef = OsmRef(OsmType.NODE, 14170085798)
        val requests = CopyOnWriteArrayList<Request>()
        val summaries = CopyOnWriteArrayList<DirectionsSearchDiagnostic>()
        val locationReads = AtomicInteger()
        val overpassCalls = AtomicInteger()
        val matched = CopyOnWriteArrayList<OsmRef?>()
        val nominatim = NominatimSearch(
            mutex = Mutex(), endpoint = { "https://fixture.invalid/search" },
            readCached = { null }, writeCache = { _, _ -> }, readLong = { 0 },
            writeLong = { _, _ -> true },
            execute = { request ->
                requests += request
                val body = when (request.url.queryParameter("q")) {
                    shortQuery -> "[]"
                    targetName -> """[
                        {"osm_type":"node","osm_id":910021,"name":"Keçiören Camii",
                        "lat":"40.0","lon":"32.86","category":"amenity","type":"place_of_worship"},
                        {"osm_type":"node","osm_id":14170085798,"name":"Keçiören Hamamı",
                        "display_name":"Keçiören Hamamı, Ankara","lat":"40.0","lon":"32.86",
                        "category":"amenity","type":"public_bath"}]"""
                    else -> error("Unexpected Nominatim query")
                }
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200)
                    .message("synthetic").body(body.toResponseBody()).build()
            },
        )
        val overpass = PartialNameOverpassSearch(Mutex(), { "https://fixture.invalid/overpass" }, { null }, { _, _ -> }) { _, _ ->
            overpassCalls.incrementAndGet()
            error("A search without a location must not query Overpass")
        }
        val pipeline = DirectionsPlaceSearch(nominatim, overpass)
        val search: SearchWithLocation = { query, diagnostic, locate ->
            pipeline.search(query, { summaries += it; diagnostic(it) }, locate).also { results ->
                matched.addAll(results.map { it.osmRef })
            }
        }
        val navigation = MutableStateFlow(NavigationState())
        compose.setContent {
            IzTheme {
                QuickDirectionsDialog(
                    places = emptyList(), navigationState = navigation,
                    locate = { error("A result card must not start routing") }, validateOrigin = {},
                    plan = { _, _, _, _ -> error("A route must not be computed") },
                    activate = { _, _, _ -> error("A route must not be activated") },
                    onDismiss = {}, onStarted = { error("A route must not start") },
                    searchLocation = {
                        locationReads.incrementAndGet()
                        QuickSearchLocationResult(null, QuickSearchLocationReason.STALE)
                    },
                    searchWithLocation = search,
                )
            }
        }

        val list = compose.onNodeWithTag("quick-destinations")
        list.performScrollToNode(hasTestTag("quick-search-query"))
        compose.onNodeWithTag("quick-search-query").performTextReplacement(shortQuery)
        assertTrue(requests.isEmpty())
        compose.onNodeWithTag("quick-search-submit").performClick()
        compose.waitUntil(8_000) { summaries.isNotEmpty() }
        compose.waitForIdle()

        assertEquals(listOf(shortQuery, targetName), requests.map { it.url.queryParameter("q") })
        assertEquals(listOf("GET", "GET"), requests.map { it.method })
        for (request in requests) {
            assertEquals("/search", request.url.encodedPath)
            assertNull(request.url.queryParameter("viewbox"))
            assertNull(request.url.queryParameter("bounded"))
        }
        assertEquals(0, overpassCalls.get())
        assertEquals(1, locationReads.get())
        assertEquals(listOf(expectedRef), matched.toList())
        val summary = summaries.single()
        assertFalse(summary.hasLocation)
        assertFalse(summary.hasViewbox)
        assertEquals(listOf(DirectionsSearchService.NOMINATIM_FIRST, DirectionsSearchService.NOMINATIM_COMPOUND),
            summary.attempts.map { it.service })
        assertEquals(listOf(0, 2), summary.attempts.map { it.rawCount })
        assertEquals(listOf(0, 1), summary.attempts.map { it.filteredCount })
        assertTrue(summary.attempts.none { it.fromCache })
        assertEquals(DirectionsSearchResult.RESULTS, summary.result)
        assertEquals(1, summary.resultCount)

        compose.onNodeWithTag("quick-search-query").assertTextContains(shortQuery)
        val toggle = "quick-search-diagnostics-toggle"
        list.performScrollToNode(hasTestTag(toggle))
        compose.onNodeWithTag(toggle).performClick()
        val details = hasAnyAncestor(hasTestTag("quick-search-diagnostics-details"))
        for (label in listOf("Konum kodu STALE", "Arama kutusu yok", "Nominatim · Tamlamalı ad",
            "Sonuç kodu RESULTS · 1 sonuç")) {
            val detail = details and hasText(label)
            list.performScrollToNode(detail)
            compose.onNode(detail).assertIsDisplayed()
        }
        val card = hasText(targetName) and hasClickAction()
        list.performScrollToNode(card)
        compose.onNode(card).assertIsDisplayed().performClick()
        val picker = compose.onNodeWithTag("quick-route-options")
        picker.assertIsDisplayed().performScrollToNode(hasTestTag("quick-mode-CAR"))
        compose.onNodeWithTag("quick-mode-CAR").assertIsEnabled()
        picker.performScrollToNode(hasText(targetName))
        compose.onNodeWithText(targetName).assertIsDisplayed()
    }
}
