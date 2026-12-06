package org.iz.navigation.ui

import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.iz.navigation.data.OsmRef
import org.iz.navigation.data.OsmType
import org.iz.navigation.data.SelectedOsmPlace
import org.iz.navigation.integration.MapPlaceCandidate
import org.iz.navigation.integration.NearbyCode
import org.iz.navigation.integration.NearbyFailure
import org.iz.navigation.integration.NearbyFailureException
import org.iz.navigation.integration.NearbyProbe
import org.iz.navigation.integration.NearbyStage
import org.iz.navigation.integration.OsmReadBudget
import org.iz.navigation.integration.OverpassRead
import org.iz.navigation.integration.osmEditorNearbyQuery
import org.iz.navigation.integration.parseOverpassPlaces
import org.iz.navigation.integration.recoverNearbyInformationFromCache
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Real discovery owner/choice UI with injected nearby IO; not native-map hit proof. */
@RunWith(AndroidJUnit4::class)
class PlaceInformationDiscoveryUiTest {
    @get:Rule val compose = createComposeRule()
    private lateinit var owner: PlaceInformationDiscoveryOwner
    private val endpoint = mutableStateOf("synthetic-endpoint-a")
    private val screen = mutableStateOf(1)
    private val selected = mutableStateListOf<SelectedOsmPlace>()
    private val first = SelectedOsmPlace("First synthetic place", 41.01, 29.01, OsmRef(OsmType.NODE, 11))
    private val second = SelectedOsmPlace("Second synthetic place", 41.02, 29.02, OsmRef(OsmType.WAY, 22))
    private val pending = mutableListOf<CompletableDeferred<Unit>>()
    @After fun releaseIgnoredCancellation() { pending.forEach { it.complete(Unit) } }
    private fun deferred() = CompletableDeferred<Unit>().also { pending += it }
    private fun show(nearby: suspend (Double, Double) -> List<SelectedOsmPlace>) =
        showCandidates { lat, lon ->
            nearby(lat, lon).map { MapPlaceCandidate(it, if (it.osmRef?.type == OsmType.NODE) "OSM yeri" else "Bina") }
        }

    private fun showCandidates(informationAt: (suspend (Double, Double) -> List<MapPlaceCandidate>)? = null,
        nearby: suspend (Double, Double) -> List<MapPlaceCandidate>) {
        compose.setContent { IzTheme {
            val scope = rememberCoroutineScope()
            owner = remember { PlaceInformationDiscoveryOwner(scope, nearby, { selected += it },
                identity = { screen.value to endpoint.value }, informationAt = informationAt) }
            Text("Synthetic discovery host")
            PlaceInformationDiscoveryContent(owner)
        } }
    }

    @Test fun nominatimNeedsConsentAndAReplacementTapDiscardsItsLateCandidate() {
        val firstTap = 41.0 to 29.0
        val nextTap = 41.001 to 29.001
        val late = deferred()
        val primary = mutableListOf<Pair<Double, Double>>()
        val secondary = mutableListOf<Pair<Double, Double>>()
        val accepted = second.copy(latitude = 41.00104, longitude = 29.00104, osmRef = OsmRef(OsmType.NODE, 22))
        showCandidates(informationAt = { lat, lon ->
            secondary += lat to lon
            if ((lat to lon) == firstTap) {
                withContext(NonCancellable) { late.await() }
                listOf(MapPlaceCandidate(first, "Kafe"))
            } else listOf(MapPlaceCandidate(accepted, "Kafe"))
        }) { lat, lon ->
            primary += lat to lon
            throw NearbyFailureException(NearbyFailure(NearbyCode.ND_HTTP_REJECTED, NearbyStage.HTTP, 502))
        }

        val alternative = compose.onNodeWithTag("place-info-search-nominatim")
        compose.runOnIdle { owner.tap(firstTap.first, firstTap.second, 17.0) }
        compose.onNodeWithTag("place-info-discovery-status").assertTextContains("HTTP 502", substring = true)
        compose.onNodeWithTag("place-info-nominatim-disclosure").performScrollTo()
            .assertTextContains("yuvarlanmış koordinatları", substring = true)
        compose.runOnIdle { assertTrue(secondary.isEmpty()); assertTrue(selected.isEmpty()) }
        alternative.performScrollTo().assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals(listOf(firstTap), secondary.toList())
            owner.tap(nextTap.first, nextTap.second, 17.0)
            late.complete(Unit)
        }
        compose.runOnIdle {
            assertEquals(listOf(firstTap, nextTap), primary.toList())
            assertEquals(listOf(firstTap), secondary.toList())
            assertTrue(owner.state.visibleCandidates.isEmpty())
            assertTrue(selected.isEmpty())
        }

        alternative.performScrollTo().assertIsEnabled().performClick()
        val choice = compose.onNodeWithTag("place-info-discovery-choice-0")
        choice.assertTextContains(accepted.name).assertIsNotSelected()
        compose.onNodeWithTag("place-info-open-information").assertIsNotEnabled()
        compose.runOnIdle { assertEquals(listOf(firstTap, nextTap), secondary.toList()); assertTrue(selected.isEmpty()) }
        choice.performScrollTo().performClick()
        compose.onNodeWithTag("place-info-open-information").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(listOf(accepted), selected.toList()) }
    }

    @Test fun singleRecoveredVenueNeedsAnExplicitChoiceAndKeepsItsOsmIdentity() {
        val latitude = 41.0
        val longitude = 29.0
        val recovered = first.copy(latitude = 41.0001, longitude = longitude)
        val distant = second.copy(latitude = 41.0008, longitude = longitude)
        val readCells = mutableListOf<Pair<Double, Double>>()
        showCandidates(informationAt = { _, _ -> error("A usable nearby candidate needs no secondary request") }) { lat, lon ->
            recoverNearbyInformationFromCache(lat, lon) { cellLat, cellLon ->
                readCells += cellLat to cellLon
                if (cellLat == recovered.latitude && cellLon == recovered.longitude) {
                    listOf(MapPlaceCandidate(recovered, "Kafe"), MapPlaceCandidate(distant, "Kafe"))
                } else emptyList()
            }
        }

        compose.runOnIdle { owner.tap(latitude, longitude, 17.0) }
        val choice = compose.onNodeWithTag("place-info-discovery-choice-0")
        choice.assertTextContains(recovered.name).assertIsNotSelected()
        compose.onNodeWithTag("place-info-discovery-choice-1").assertDoesNotExist()
        compose.onNodeWithTag("place-info-search-nominatim").assertDoesNotExist()
        compose.onNodeWithTag("place-info-open-information").assertIsNotEnabled()
        compose.runOnIdle {
            assertTrue(selected.isEmpty())
            assertTrue(owner.state.visibleCandidates.single().requiresConfirmation)
            assertEquals(9, readCells.distinct().size)
        }

        choice.performClick().assertIsSelected()
        compose.runOnIdle { assertTrue(selected.isEmpty()) }
        compose.onNodeWithTag("place-info-open-information").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(listOf(recovered), selected.toList()) }
    }
    @Test fun explicitRasterTapDiscoversRealChoicesAndOpensOnlyTheChosenObjectOnce() {
        var reads = 0
        show { lat, lon ->
            assertEquals(41.0, lat, 0.0); assertEquals(29.0, lon, 0.0); reads++
            listOf(first, second, first.copy(osmRef = null), second.copy(latitude = Double.NaN))
        }
        compose.runOnIdle { assertEquals(0, reads); assertTrue(selected.isEmpty()); owner.tap(41.0, 29.0, 17.0) }
        compose.onNodeWithTag("place-info-discovery-choice-1").assertIsDisplayed().assertHeightIsAtLeast(48.dp)
        compose.runOnIdle { assertEquals(1, reads); assertTrue(selected.isEmpty()); assertEquals(listOf(first, second), owner.state.overlay) }
        val oldClick = requireNotNull(compose.onNodeWithTag("place-info-discovery-choice-1").fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        compose.onNodeWithTag("place-info-discovery-choice-1").performClick()
        compose.runOnIdle { assertTrue(selected.isEmpty()); assertEquals(second.osmRef, owner.state.selectedRef) }
        compose.onNodeWithTag("place-info-open-information").assertIsEnabled().performClick()
        compose.runOnIdle { oldClick(); assertEquals(1, selected.size); assertSame(second, selected.single()); assertEquals(1, reads) }
    }
    @Test fun httpErrorIsAnnouncedAndRetryReadsTheSamePoint() {
        val requests = mutableListOf<Pair<Double, Double>>()
        var budget = OsmReadBudget()
        val reads = OverpassRead({ budget }, { budget = it; true }, { request ->
            val unavailable = requests.size == 1
            val json = if (unavailable) "Bad Gateway" else """{"elements":[
                {"type":"node","id":11,"lat":41.01,"lon":29.01,"tags":{"name":"First synthetic place"}},
                {"type":"way","id":22,"center":{"lat":41.02,"lon":29.02},"tags":{"name":"Second synthetic place"}}]}"""
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(if (unavailable) 502 else 200)
                .message("Fixture").body(json.toResponseBody()).build()
        })
        show { lat, lon ->
            requests += lat to lon
            val probe = NearbyProbe()
            val json = try {
                reads.query(osmEditorNearbyQuery(lat, lon, setOf("amenity", "building")), "https://fixture.invalid/api", probe)
            } catch (e: Exception) { throw NearbyFailureException(probe.failure(e)) }
            parseOverpassPlaces(json)
        }
        compose.runOnIdle { owner.tap(41.0, 29.0, 17.0) }
        compose.onNodeWithTag("place-info-discovery-status").assertTextContains("HTTP 502", substring = true)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        compose.onNodeWithTag("place-info-discovery-retry").performScrollTo().assertIsEnabled()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .assertTextContains("Aynı noktada yeniden dene").performClick()
        compose.onNodeWithTag("place-info-discovery-choice-1").performScrollTo().performClick()
        compose.onNodeWithTag("place-info-open-information").performClick()
        compose.runOnIdle {
            assertEquals(listOf(41.0 to 29.0, 41.0 to 29.0), requests)
            assertEquals(listOf(second), selected.toList())
        }
    }

    @Test fun replacementAndCloseRejectIgnoredCancellationLateDiscovery() {
        val lateFirst = deferred()
        val lateClosed = deferred()
        var reads = 0
        show { _, _ ->
            reads++
            when (reads) {
                1 -> { withContext(NonCancellable) { lateFirst.await() }; listOf(first) }
                2 -> listOf(second)
                else -> { withContext(NonCancellable) { lateClosed.await() }; listOf(first) }
            }
        }
        compose.runOnIdle { owner.tap(41.0, 29.0, 17.0) }
        compose.runOnIdle { assertEquals(1, reads); owner.tap(41.1, 29.1, 17.0) }
        compose.runOnIdle { assertEquals(listOf(second), selected.toList()); lateFirst.complete(Unit) }
        compose.runOnIdle { assertEquals(listOf(second), selected.toList()); owner.tap(41.2, 29.2, 17.0) }
        compose.runOnIdle { assertEquals(3, reads); owner.close(); lateClosed.complete(Unit) }
        compose.runOnIdle { assertEquals(listOf(second), selected.toList()); assertFalse(owner.state.busy); assertTrue(owner.state.choices.isEmpty()) }
    }

    @Test fun unnamedBuildingKeepsItsRealIdentityAndRequiresChoiceAmongMultipleCandidates() {
        val building = SelectedOsmPlace("", 41.01, 29.01, OsmRef(OsmType.WAY, 804))
        show { _, _ -> listOf(building, first) }
        compose.runOnIdle { owner.tap(41.0, 29.0, 17.0) }
        compose.onNodeWithTag("place-info-discovery-choice-0").assertIsDisplayed()
            .assertTextContains("Adsız OSM nesnesi", substring = true)
        compose.onNodeWithTag("place-info-discovery-choice-1").assertIsDisplayed()
        compose.runOnIdle { assertTrue(selected.isEmpty()); assertEquals(listOf(building, first), owner.state.choices) }
        compose.onNodeWithTag("place-info-discovery-choice-0").performClick()
        compose.runOnIdle { assertTrue(selected.isEmpty()); assertEquals(building.osmRef, owner.state.selectedRef) }
        compose.onNodeWithTag("place-info-open-information").performClick()
        compose.runOnIdle { assertEquals(listOf(building), selected.toList()) }
    }
    @Test fun endpointAndScreenChangesRejectLateResultsAndRetainedChoice() {
        val late = deferred()
        var reads = 0
        show { _, _ -> reads++; if (reads == 1) withContext(NonCancellable) { late.await() }; listOf(first, second) }
        compose.runOnIdle { owner.tap(41.0, 29.0, 17.0) }
        compose.runOnIdle { endpoint.value = "synthetic-endpoint-b"; late.complete(Unit) }
        compose.runOnIdle { assertTrue(selected.isEmpty()); assertTrue(owner.state.overlay.isEmpty()); owner.tap(41.0, 29.0, 17.0) }
        val oldClick = requireNotNull(compose.onNodeWithTag("place-info-discovery-choice-0").fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        compose.runOnIdle { screen.value = 2; oldClick(); owner.close(); assertTrue(selected.isEmpty()) }
    }
    @Test fun zoomEmptyAndFailureStatesNeedExplicitTapOrRetry() {
        var reads = 0
        show { _, _ -> reads++; when (reads) { 1 -> emptyList(); 2 -> error("Synthetic offline"); else -> listOf(first) } }
        compose.runOnIdle { owner.tap(41.0, 29.0, 15.0) }
        compose.onNodeWithText("Yakındaki yerleri seçmek için haritayı yakınlaştır.").assertIsDisplayed()
        compose.runOnIdle { assertEquals(0, reads) }
        compose.onNodeWithTag("place-info-discovery-close").performClick()
        compose.runOnIdle { owner.tap(41.0, 29.0, 17.0) }
        compose.onNodeWithText("Yakında bir OSM yeri veya bina bulunamadı. Yeni OSM mekânı için haritaya uzun basabilirsin.").assertIsDisplayed()
        compose.runOnIdle { assertEquals(1, reads); assertTrue(selected.isEmpty()) }
        compose.onNodeWithTag("place-info-discovery-close").performClick()
        compose.runOnIdle { owner.tap(41.0, 29.0, 17.0) }
        compose.onNodeWithTag("place-info-discovery-retry").assertIsDisplayed()
        compose.runOnIdle { assertEquals(2, reads); assertTrue(selected.isEmpty()) }
        compose.onNodeWithTag("place-info-discovery-retry").performClick()
        compose.runOnIdle { assertEquals(3, reads); assertEquals(listOf(first), selected.toList()) }
    }
}
