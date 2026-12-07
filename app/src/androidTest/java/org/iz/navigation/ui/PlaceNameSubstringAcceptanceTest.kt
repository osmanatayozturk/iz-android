package org.iz.navigation.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.iz.navigation.data.OsmRef
import org.iz.navigation.data.OsmType
import org.iz.navigation.data.SelectedOsmPlace
import org.iz.navigation.integration.DirectionsPlaceSearch
import org.iz.navigation.integration.DirectionsSearchDiagnostic
import org.iz.navigation.integration.DirectionsSearchResult
import org.iz.navigation.integration.DirectionsSearchService
import org.iz.navigation.integration.NominatimSearch
import org.iz.navigation.integration.PartialNameOverpassSearch
import org.iz.navigation.navigation.NavigationState
import org.iz.navigation.navigation.QuickSearchLocationReason
import org.iz.navigation.navigation.QuickSearchLocationResult
import org.iz.navigation.weather.WeatherCoordinate
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class PlaceNameSubstringAcceptanceTest {
    @get:Rule val compose = createComposeRule()

    @Test fun coldStaleShortHamamFindsThePublicNodeWithoutAViewbox() {
        val query = "Keçiören Hama"
        val fixture = SearchFixture(overpass = overpassRows(
            OverpassNode(UNRELATED, "Keçiören Merkez", address = "Keçiören Hamamı"),
            OverpassNode(HAMAM, HAMAM_NAME),
            OverpassNode(OUTSIDE, "Örnek Keçiören Hamamı", latitude = 41.00),
            namedArea = "Keçiören",
        ))
        val results = submit(query, QuickSearchLocationResult(null, QuickSearchLocationReason.STALE), fixture)

        fixture.assertTwoRequests(query)
        assertNull(fixture.primary.single().url.queryParameter("viewbox"))
        assertNull(fixture.primary.single().url.queryParameter("bounded"))
        val ql = fixture.overpassQueries.single()
        assertTrue("The cold search must use a unique named area", ".regions.count(relations)==1" in ql)
        assertTrue("Candidate search must stay in the named area", "nwr(area.scope)" in ql)
        assertEquals(listOf(node(HAMAM)), results.map { it.osmRef })
        assertDiagnostics(fixture, hasViewbox = false, expectedCount = 1)
        assertLocationDiagnostic("Konum kodu STALE", "Arama kutusu yok")
        selectAndCheckVehiclePicker(HAMAM_NAME)
    }

    @Test fun strongLocalHamamKeepsSearchingForContiguousNamesWithinTheSameBox() {
        val query = "Keçiören Hamam"
        val fixture = SearchFixture(
            first = JSONArray()
                .put(nominatimRow(ADDRESS_ONLY, "Örnek Kültür Merkezi").put("display_name", "Örnek Kültür Merkezi, Keçiören Hamamı"))
                .put(nominatimRow(HAMAM, HAMAM_NAME))
                .toString(),
            overpass = overpassRows(
                OverpassNode(HAMAM, HAMAM_NAME),
                OverpassNode(PREFIX_IN_WORD, "XKeçiören Hamamı"),
                OverpassNode(MIDDLE, "Eski KEÇİÖREN HAMAMI Kültür Alanı"),
                OverpassNode(END, "Tarihi Keçiören Hamam"),
                OverpassNode(UNRELATED, "Keçiören Başka Hamam"),
                OverpassNode(ADDRESS_ONLY, "Örnek Kültür Merkezi", address = "Keçiören Hamamı"),
            ),
        )
        val results = submit(query, QuickSearchLocationResult(PUBLIC_ORIGIN, QuickSearchLocationReason.AVAILABLE), fixture)

        fixture.assertTwoRequests(query)
        val primaryBox = requireNotNull(fixture.primary.single().url.queryParameter("viewbox"))
        assertEquals("0", fixture.primary.single().url.queryParameter("bounded"))
        val (west, north, east, south) = primaryBox.split(',')
        val ql = fixture.overpassQueries.single()
        assertTrue("Overpass must use the same search box", "nwr($south,$west,$north,$east)" in ql)
        val namePattern = candidateNameRegex(ql)
        for (name in listOf(HAMAM_NAME, "XKeçiören Hamamı", "Eski KEÇİÖREN  HAMAMI Kültür Alanı", "Tarihi Keçiören Hamam")) {
            assertTrue(name, namePattern.containsMatchIn(name))
        }
        for (name in listOf("Keçiören Başka Hamam", "Örnek Kültür Merkezi")) {
            assertFalse(name, namePattern.containsMatchIn(name))
        }
        val expected = setOf(HAMAM, PREFIX_IN_WORD, MIDDLE, END).map(::node).toSet()
        assertEquals(expected, results.map { it.osmRef }.toSet())
        assertEquals(expected.size, results.size)
        assertDiagnostics(fixture, hasViewbox = true, expectedCount = expected.size)
        val firstAttempt = requireNotNull(fixture.diagnostic.get()).attempts.first()
        assertEquals(2, firstAttempt.rawCount)
        assertEquals(1, firstAttempt.filteredCount)
        selectAndCheckVehiclePicker(HAMAM_NAME)
    }

    @Test fun aDifferentVenueAndFinalWordUseTheSameSubstringSearch() {
        val query = "Gabo Kitche"
        val fixture = SearchFixture(overpass = overpassRows(
            OverpassNode(UNRELATED, "Gabo Eski Kitchen"),
            OverpassNode(GABO, GABO_NAME),
        ))
        val results = submit(query, QuickSearchLocationResult(PUBLIC_ORIGIN, QuickSearchLocationReason.AVAILABLE), fixture)

        fixture.assertTwoRequests(query)
        assertEquals(listOf(node(GABO)), results.map { it.osmRef })
        assertDiagnostics(fixture, hasViewbox = true, expectedCount = 1)
        selectAndCheckVehiclePicker(GABO_NAME)
    }

    @Test fun incompleteSecondSearchShowsRetryAndKeepsItsFirstPlaceSelectable() {
        val warning = "Parçalı arama tamamlanamadı. Yeniden denemek için Ara düğmesine dokun."
        val empty = "Yer bulunamadı. Başka bir ad veya adres dene."
        val query = "Keçiören Hama"
        val firstPage = JSONArray().put(nominatimRow(HAMAM, HAMAM_NAME)).toString()
        val fixture = SearchFixture(
            overpass = overpassRows(),
            primaryReply = { attempt -> if (attempt == 1) firstPage else "[]" },
            nearbyReply = { attempt ->
                if (attempt == 1) throw IOException("Synthetic Overpass failure")
                overpassRows()
            },
        )
        val first = submit(query, QuickSearchLocationResult(PUBLIC_ORIGIN, QuickSearchLocationReason.AVAILABLE), fixture)

        assertEquals(listOf(node(HAMAM)), first.map { it.osmRef })
        assertEquals(DirectionsSearchResult.INCOMPLETE, fixture.diagnostic.get()?.result)
        val list = compose.onNodeWithTag("quick-destinations")
        list.performScrollToNode(hasText(warning))
        compose.onNodeWithText(warning).assertIsDisplayed()
        compose.onNodeWithTag("quick-search-diagnostics-details").assertDoesNotExist()

        selectAndCheckVehiclePicker(HAMAM_NAME)
        compose.onNodeWithTag("quick-back").performClick()
        fixture.results.set(null)
        list.performScrollToNode(hasTestTag("quick-search-submit"))
        compose.onNodeWithTag("quick-search-submit").performClick()
        compose.waitUntil(8_000) { fixture.results.get() != null }
        compose.waitForIdle()

        assertEquals(emptyList<SelectedOsmPlace>(), fixture.results.get())
        assertEquals(DirectionsSearchResult.EMPTY, fixture.diagnostic.get()?.result)
        assertEquals(listOf(query, query), fixture.primary.map { it.url.queryParameter("q") })
        assertEquals(2, fixture.overpassQueries.size)
        assertEquals(2, fixture.locationReads.get())
        list.performScrollToNode(hasText(empty))
        compose.onNodeWithText(empty).assertIsDisplayed()
        compose.onNodeWithText(warning).assertDoesNotExist()
        compose.onNodeWithTag("quick-search-diagnostics-details").assertDoesNotExist()
    }

    private fun submit(
        query: String,
        location: QuickSearchLocationResult,
        fixture: SearchFixture,
    ): List<SelectedOsmPlace> {
        val navigation = MutableStateFlow(NavigationState())
        compose.setContent {
            IzTheme {
                QuickDirectionsDialog(
                    places = emptyList(),
                    navigationState = navigation,
                    locate = { error("Selecting a result must not start routing") },
                    validateOrigin = {},
                    plan = { _, _, _, _ -> error("Selecting a result must not plan a route") },
                    activate = { _, _, _ -> error("Selecting a result must not activate a route") },
                    onDismiss = {},
                    onStarted = { error("A route must not start") },
                    searchLocation = {
                        fixture.locationReads.incrementAndGet()
                        location
                    },
                    searchWithLocation = { term, showDiagnostic, locate ->
                        fixture.search(term, showDiagnostic, locate)
                    },
                )
            }
        }
        val list = compose.onNodeWithTag("quick-destinations")
        list.performScrollToNode(hasTestTag("quick-search-query"))
        compose.onNodeWithTag("quick-search-query").performTextReplacement(query)
        assertTrue(fixture.primary.isEmpty())
        assertTrue(fixture.overpassQueries.isEmpty())
        compose.onNodeWithTag("quick-search-submit").performClick()
        compose.waitUntil(8_000) { fixture.results.get() != null }
        compose.waitForIdle()
        assertEquals(1, fixture.locationReads.get())
        return requireNotNull(fixture.results.get())
    }

    private fun assertDiagnostics(fixture: SearchFixture, hasViewbox: Boolean, expectedCount: Int) {
        val diagnostic = fixture.diagnostic.get() ?: error("Missing search diagnostic")
        assertEquals(hasViewbox, diagnostic.hasLocation)
        assertEquals(hasViewbox, diagnostic.hasViewbox)
        assertEquals(listOf(DirectionsSearchService.NOMINATIM_FIRST, DirectionsSearchService.OVERPASS),
            diagnostic.attempts.map { it.service })
        assertTrue(diagnostic.attempts.none { it.fromCache })
        assertEquals(DirectionsSearchResult.RESULTS, diagnostic.result)
        assertEquals(expectedCount, diagnostic.resultCount)
    }

    private fun assertLocationDiagnostic(vararg labels: String) {
        val list = compose.onNodeWithTag("quick-destinations")
        val toggle = "quick-search-diagnostics-toggle"
        val details = hasAnyAncestor(hasTestTag("quick-search-diagnostics-details"))
        list.performScrollToNode(hasTestTag(toggle))
        compose.onNodeWithTag(toggle).performClick()
        for (label in labels) {
            val detail = details and hasText(label)
            list.performScrollToNode(detail)
            compose.onNode(detail).assertIsDisplayed()
        }
    }

    private fun candidateNameRegex(ql: String): Regex {
        val filter = Regex("""\[~"[^"]*short_name[^"]*"~"([^"]+)",i]""")
        val pattern = filter.findAll(ql).last().groupValues[1]
        // Match the emitted expression with Java's spelling of POSIX whitespace.
        return Regex(pattern.replace("[[:space:]]", "\\s"), RegexOption.IGNORE_CASE)
    }

    private fun selectAndCheckVehiclePicker(name: String) {
        val card = hasText(name) and hasClickAction()
        compose.onNodeWithTag("quick-destinations").performScrollToNode(card)
        compose.onNode(card).assertIsDisplayed().performClick()
        val picker = compose.onNodeWithTag("quick-route-options")
        picker.assertIsDisplayed().performScrollToNode(hasTestTag("quick-mode-CAR"))
        compose.onNodeWithTag("quick-mode-CAR").assertIsEnabled()
        picker.performScrollToNode(hasText(name))
        compose.onNodeWithText(name).assertIsDisplayed()
    }

    private class SearchFixture(
        first: String = "[]",
        overpass: String,
        primaryReply: (Int) -> String = { first },
        nearbyReply: (Int) -> String = { overpass },
    ) {
        val primary = CopyOnWriteArrayList<Request>()
        val overpassQueries = CopyOnWriteArrayList<String>()
        val locationReads = AtomicInteger()
        val results = AtomicReference<List<SelectedOsmPlace>?>()
        val diagnostic = AtomicReference<DirectionsSearchDiagnostic>()

        private val nominatim = NominatimSearch(
            mutex = Mutex(), endpoint = { "https://fixture.invalid/search" },
            readCached = { null }, writeCache = { _, _ -> }, readLong = { 0 },
            writeLong = { _, _ -> true },
            execute = { request ->
                primary += request
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                    .code(200).message("synthetic").body(primaryReply(primary.size).toResponseBody()).build()
            },
        )
        private val nearby = PartialNameOverpassSearch(
            Mutex(), { "https://fixture.invalid/overpass" }, { null }, { _, _ -> },
        ) { ql, _ ->
            overpassQueries += ql
            nearbyReply(overpassQueries.size)
        }
        private val pipeline = DirectionsPlaceSearch(nominatim, nearby)

        suspend fun search(
            query: String,
            showDiagnostic: (DirectionsSearchDiagnostic) -> Unit,
            locate: suspend () -> WeatherCoordinate?,
        ): List<SelectedOsmPlace> = pipeline.search(query, {
            diagnostic.set(it)
            showDiagnostic(it)
        }, locate).also(results::set)

        fun assertTwoRequests(query: String) {
            assertEquals(listOf(query), primary.map { it.url.queryParameter("q") })
            assertEquals("GET", primary.single().method)
            assertEquals(1, overpassQueries.size)
        }
    }

    private data class OverpassNode(val id: Long, val name: String, val address: String? = null, val latitude: Double = 40.0)

    private companion object {
        val PUBLIC_ORIGIN = WeatherCoordinate(40.0, 32.86)
        const val HAMAM = 14170085798L
        const val GABO = 11011451353L
        const val PREFIX_IN_WORD = 910021L
        const val MIDDLE = 910022L
        const val END = 910023L
        const val UNRELATED = 910024L
        const val ADDRESS_ONLY = 910025L
        const val OUTSIDE = 910026L
        const val HAMAM_NAME = "Keçiören Hamamı"
        const val GABO_NAME = "Gabo Kitchen Ankara"

        fun node(id: Long) = OsmRef(OsmType.NODE, id)

        fun overpassRows(vararg nodes: OverpassNode, namedArea: String? = null): String {
            val elements = JSONArray()
            if (namedArea != null) {
                val tags = JSONObject().put("boundary", "administrative").put("admin_level", "6").put("name", namedArea)
                val bounds = JSONObject().put("minlat", 39.90).put("minlon", 32.75).put("maxlat", 40.15).put("maxlon", 33.05)
                elements.put(JSONObject().put("type", "relation").put("id", 910030L).put("tags", tags).put("bounds", bounds))
            }
            for ((id, name, address, latitude) in nodes) {
                val tags = JSONObject().put("name", name).put("amenity", "public_bath")
                if (address != null) tags.put("addr:full", address)
                elements.put(JSONObject().put("type", "node").put("id", id)
                    .put("lat", latitude).put("lon", 32.86).put("tags", tags))
            }
            return JSONObject().put("elements", elements).toString()
        }

        fun nominatimRow(id: Long, name: String): JSONObject =
            JSONObject().put("osm_type", "node").put("osm_id", id)
                .put("name", name).put("lat", "40.0").put("lon", "32.86")
                .put("category", "amenity").put("type", "public_bath")
    }
}
