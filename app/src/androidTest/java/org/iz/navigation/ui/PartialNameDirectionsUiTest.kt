package org.iz.navigation.ui

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import okhttp3.FormBody
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.iz.navigation.data.OsmRef
import org.iz.navigation.data.OsmType
import org.iz.navigation.data.SelectedOsmPlace
import org.iz.navigation.data.Transport
import org.iz.navigation.integration.DirectionsPlaceSearch
import org.iz.navigation.integration.DirectionsSearchDiagnostic
import org.iz.navigation.integration.DirectionsSearchResult
import org.iz.navigation.integration.DirectionsSearchService
import org.iz.navigation.integration.DirectionsViewbox
import org.iz.navigation.integration.NominatimSearch
import org.iz.navigation.integration.OsmReadBudget
import org.iz.navigation.integration.OverpassRead
import org.iz.navigation.integration.PartialNameOverpassSearch
import org.iz.navigation.navigation.NavigationFix
import org.iz.navigation.navigation.NavigationState
import org.iz.navigation.navigation.QuickNavigationOrigin
import org.iz.navigation.weather.PlannedRoute
import org.iz.navigation.weather.RouteStop
import org.iz.navigation.weather.RouteVertex
import org.iz.navigation.weather.WeatherCoordinate
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** No socket, location provider, OSM account or route service. Uses the production search pipeline. */
@RunWith(AndroidJUnit4::class)
class PartialNameDirectionsUiTest {
    @get:Rule val compose = createComposeRule()
    private val publicOrigin = WeatherCoordinate(39.93, 32.85)

    @Test fun hamamPartialServiceResultReachesCarSelection() = serviceResultToTransport(
        "Kecioren Hamam", SelectedOsmPlace("Keçiören Hamamı", 40.0, 32.86, OsmRef(OsmType.NODE, 14170085798)),
        "[]", """{"elements":[{"type":"node","id":14170085798,"lat":40.0,"lon":32.86,"tags":{"name":"Keçiören Hamamı"}}]}""",
        "Adres bilgisi yok",
    )

    @Test fun tobbInitialsServiceResultKeepsUniversitySeparateAndReachesCarSelection() = serviceResultToTransport(
        "TOBB ET", SelectedOsmPlace("TOBB Ekonomi ve Teknoloji Üniversitesi", 39.921, 32.798, OsmRef(OsmType.WAY, 61403953)),
        """[{"osm_type":"node","osm_id":900000001,"name":"Több út","lat":"47.5","lon":"19.1"}]""",
        """{"elements":[{"type":"way","id":61403953,"center":{"lat":39.921,"lon":32.798},"tags":{"name":"TOBB Ekonomi ve Teknoloji Üniversitesi","addr:street":"Söğütözü Caddesi","addr:housenumber":"43"}},{"type":"way","id":900000003,"center":{"lat":39.922,"lon":32.799},"tags":{"name":"TOBB ETÜ Hastanesi"}}]}""",
        "Söğütözü Caddesi 43",
    )

    @Test fun gaboUsesTheBoundedSecondNominatimPageAndRanksTheRestaurantFirst() = serviceResultToTransport(
        "Gabo", SelectedOsmPlace("Gabo Kitchen Ankara", 39.925, 32.855, OsmRef(OsmType.NODE, 11011451353)),
        """[{"osm_type":"relation","osm_id":900000004,"name":"Gabon","lat":"-0.8","lon":"11.6","category":"boundary","type":"administrative","addresstype":"country"}]""",
        """[{"osm_type":"node","osm_id":11011451353,"name":"Gabo Kitchen Ankara","lat":"39.925","lon":"32.855","category":"amenity","type":"restaurant"},
            {"osm_type":"node","osm_id":900000005,"name":"Gabo Kitchen","lat":"40.5","lon":"33.3","category":"amenity","type":"restaurant"}]""",
        "Adres bilgisi yok", boundedSecond = true,
    )

    private fun serviceResultToTransport(query: String, target: SelectedOsmPlace, primary: String, secondary: String,
        address: String, boundedSecond: Boolean = false) {
        val requests = CopyOnWriteArrayList<Request>()
        val summaries = CopyOnWriteArrayList<DirectionsSearchDiagnostic>()
        val locations = AtomicInteger()
        var budget = OsmReadBudget()
        fun execute(request: Request): Response {
            requests += request
            val isSecondary = request.method == "POST" || request.url.queryParameter("bounded") == "1"
            return Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("synthetic")
                .body((if (isSecondary) secondary else primary).toResponseBody()).build()
        }
        val overpass = OverpassRead({ budget }, { budget = it; true }, ::execute)
        val nearby = PartialNameOverpassSearch(Mutex(), { "https://fixture.invalid/overpass" }, { null }, { _, _ -> }, overpass::query)
        val nominatim = NominatimSearch(Mutex(), { "https://fixture.invalid/search" }, { null }, { _, _ -> },
            { 0 }, { _, _ -> true }, ::execute)
        val pipeline = DirectionsPlaceSearch(nominatim, nearby)
        val submit: SearchWithDiagnostics = { original, showDiagnostic ->
            pipeline.search(original, { summaries += it; showDiagnostic(it) }) {
                locations.incrementAndGet()
                publicOrigin
            }.also { results ->
                val actual = results.single { it.osmRef == target.osmRef }
                assertEquals(target.name, actual.name)
                assertEquals(target.latitude, actual.latitude, 0.0); assertEquals(target.longitude, actual.longitude, 0.0)
                if (boundedSecond) assertEquals(listOf(target.osmRef, OsmRef(OsmType.RELATION, 900000004)),
                    results.map { it.osmRef })
                if (query == "TOBB ET") assertEquals(listOf(OsmRef(OsmType.WAY, 900000003), target.osmRef,
                    OsmRef(OsmType.NODE, 900000001)), results.map { it.osmRef })
            }
        }
        val fix = QuickNavigationOrigin(NavigationFix(publicOrigin, 100L, 200f), precise = false,
            routeRevision = 0L, sessionId = null, requiresFinePermission = false)
        val planned = CopyOnWriteArrayList<RouteStop>()
        val activated = CopyOnWriteArrayList<PlannedRoute>()
        val navigationState = MutableStateFlow(NavigationState())
        var completed = 0
        compose.setContent {
            IzTheme {
                QuickDirectionsDialog(
                    places = emptyList(), navigationState = navigationState, locate = { fix }, validateOrigin = {},
                    plan = { coordinate, destination, transport, _ ->
                        planned += destination
                        PlannedRoute("partial-synthetic", listOf(RouteStop("Konum", coordinate), destination),
                            listOf(RouteVertex(coordinate, 0.0), RouteVertex(destination.coordinate, 60.0)),
                            1_200.0, 60.0, 100L, transport = transport)
                    },
                    activate = { route, _, _ -> activated += route; route.id },
                    onDismiss = {}, onStarted = { completed++ }, hasLocationPermission = { true },
                    searchPlaces = if (boundedSecond) null else { query -> submit(query) {} },
                    searchWithDiagnostics = if (boundedSecond) submit else null,
                )
            }
        }
        val list = compose.onNodeWithTag("quick-destinations")
        list.performScrollToNode(hasTestTag("quick-search-query"))
        compose.onNodeWithTag("quick-search-query").performTextInput(query)
        compose.runOnIdle { assertTrue("Typing must not send any request", requests.isEmpty()) }
        compose.onNodeWithTag("quick-search-submit").performClick()
        compose.waitUntil(5_000) {
            requests.size == 2 && compose.onAllNodes(hasTestTag("quick-search-submit") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        compose.waitForIdle()
        compose.onNodeWithTag("quick-search-query").assertTextContains(query)
        if (boundedSecond) {
            val toggle = "quick-search-diagnostics-toggle"
            list.performScrollToNode(hasTestTag(toggle))
            compose.onNodeWithTag(toggle).performClick()
            val details = hasAnyAncestor(hasTestTag("quick-search-diagnostics-details"))
            for (text in listOf("Arama kutusu var", "Nominatim · İlk sayfa", "Nominatim · Yerel arama",
                "Sonuç kodu RESULTS · 2 sonuç")) {
                val row = details and hasText(text)
                list.performScrollToNode(row)
                compose.onNode(row).assertIsDisplayed()
            }
        }
        val targetRow = hasText(target.name) and !hasSetTextAction()
        list.performScrollToNode(targetRow)
        compose.onNode(targetRow).assertIsDisplayed()
        compose.onNodeWithText(address, useUnmergedTree = true).assertIsDisplayed()
        compose.onNode(targetRow).performClick()
        compose.onNodeWithTag("quick-route-options").performScrollToNode(hasTestTag("quick-mode-CAR"))
        compose.onNodeWithTag("quick-mode-CAR").performClick()
        compose.waitForIdle()
        compose.runOnIdle {
            assertEquals(listOf("GET", if (boundedSecond) "GET" else "POST"), requests.map { it.method })
            assertEquals(query, requests.first().url.queryParameter("q"))
            val box = requireNotNull(DirectionsViewbox.around(publicOrigin))
            assertEquals(box.value, requests.first().url.queryParameter("viewbox"))
            if (boundedSecond) {
                assertEquals(listOf("0", "1"), requests.map { it.url.queryParameter("bounded") })
                assertEquals(listOf(query, query), requests.map { it.url.queryParameter("q") })
                assertEquals(box.value, requests.last().url.queryParameter("viewbox"))
                assertEquals(null, requests.last().url.queryParameter("exclude_place_ids"))
                assertEquals(0, budget.queries)
                val summary = summaries.single()
                assertTrue(summary.hasLocation)
                assertTrue(summary.hasViewbox)
                assertEquals(listOf(DirectionsSearchService.NOMINATIM_FIRST, DirectionsSearchService.NOMINATIM_BOUNDED),
                    summary.attempts.map { it.service })
                assertEquals(listOf(false, false), summary.attempts.map { it.fromCache })
                assertEquals(listOf(1, 2), summary.attempts.map { it.rawCount })
                assertEquals(listOf(1, 1), summary.attempts.map { it.filteredCount })
                assertEquals(DirectionsSearchResult.RESULTS, summary.result)
                assertEquals(2, summary.resultCount)
            } else {
                assertTrue((requests.last().body as FormBody).value(0).contains("nwr(${box.overpassValue})"))
                assertEquals(1, budget.queries)
            }
            assertEquals(1, locations.get())
            val destination = planned.single()
            assertEquals(target.name, destination.label)
            assertEquals(WeatherCoordinate(target.latitude, target.longitude), destination.coordinate)
            assertEquals(Transport.CAR, activated.single().transport)
            assertEquals(destination, activated.single().stops.last()); assertEquals(1, completed)
        }
    }
}
