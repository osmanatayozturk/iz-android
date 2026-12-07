package org.iz.navigation.ui

import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.iz.navigation.data.OsmRef
import org.iz.navigation.data.OsmType
import org.iz.navigation.data.SelectedOsmPlace
import org.iz.navigation.integration.MapPlaceCandidate
import org.iz.navigation.integration.NearbyCode
import org.iz.navigation.integration.NearbyFailureException
import org.iz.navigation.integration.NearbyProbe
import org.iz.navigation.integration.NearbyStage
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.time.LocalDateTime
import java.time.ZoneId

/** Synthetic loader with the real nearby discovery owner and panel. */
@RunWith(AndroidJUnit4::class)
class NearbyOverpassFailureUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun failureExposesSafeServerAndRetryThenShowsTheRecoveredRecordTime() {
        val requests = mutableListOf<Pair<Double, Double>>()
        val opened = mutableListOf<SelectedOsmPlace>()
        val tap = 1.0 to 2.0
        val cachedAt = LocalDateTime.of(2026, 12, 8, 7, 42)
            .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val place = SelectedOsmPlace("Sentetik önbellek adayı", tap.first, tap.second, OsmRef(OsmType.NODE, 900_401))
        val sensitive = "https://user:secret@fixture.invalid/interpreter?lat=1&lon=2"
        lateinit var owner: PlaceInformationDiscoveryOwner
        compose.setContent { IzTheme {
            val scope = rememberCoroutineScope()
            owner = remember {
                PlaceInformationDiscoveryOwner(scope, nearby = { latitude, longitude ->
                    requests += latitude to longitude
                    if (requests.size == 1) {
                        val probe = NearbyProbe().apply {
                            server = "Dresel"
                            stage = NearbyStage.HTTP
                            httpStatus = 502
                            fail(NearbyCode.ND_HTTP_REJECTED)
                        }
                        throw NearbyFailureException(probe.failure(IOException(sensitive)))
                    }
                    listOf(MapPlaceCandidate(place, "Kafe", requiresConfirmation = true, cachedAtMillis = cachedAt))
                }, onSelect = { opened += it }, identity = { "synthetic" })
            }
            PlaceInformationDiscoveryContent(owner)
        } }
        compose.runOnIdle { owner.tap(tap.first, tap.second, 17.0) }

        val status = hasTestTag("place-info-discovery-status")
        scrollTo(status)
        compose.onNode(status).assertIsDisplayed().assertTextContains("HTTP 502", substring = true)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        val retry = hasTestTag("place-info-discovery-retry")
        scrollTo(retry)
        compose.onNode(retry).assertIsDisplayed().assertIsEnabled().assertHeightIsAtLeast(48.dp)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))

        val details = hasTestTag("nearby-diagnostics-toggle")
        scrollTo(details)
        compose.onNode(details).performClick()
        listOf("Aşama: HTTP yanıtı", "Sunucu: Dresel", "Hata kodu: ND_HTTP_REJECTED", "HTTP durumu: 502").forEach {
            scrollTo(hasText(it))
            compose.onNodeWithText(it).assertIsDisplayed()
        }
        compose.onNodeWithText("fixture.invalid", substring = true).assertDoesNotExist()

        scrollTo(retry)
        compose.onNode(retry).performClick()
        val choice = hasTestTag("place-info-discovery-choice-0")
        scrollTo(choice)
        compose.onNode(choice).assertTextContains("Önbelleğe alınma · 08.12.2026 07:42")
            .assertIsNotSelected()
        compose.onNode(details).assertDoesNotExist()
        compose.onNodeWithTag("place-info-open-information").assertIsNotEnabled()
        compose.runOnIdle { assertEquals(listOf(tap, tap), requests); assertEquals(emptyList<SelectedOsmPlace>(), opened) }
    }

    private fun scrollTo(target: SemanticsMatcher) {
        compose.onNode(hasScrollToIndexAction() and hasAnyAncestor(hasTestTag("place-info-discovery")))
            .performScrollToNode(target)
    }

    @Test fun onlyLiveDresdenRowAnnouncesItsSource() {
        val place = SelectedOsmPlace("Sentetik yer", 1.0, 2.0, OsmRef(OsmType.NODE, 900_501))
        val live = MapPlaceCandidate(place, "Kafe", readServer = "Dresel")
        val cached = live.copy(place = place.copy(osmRef = OsmRef(OsmType.NODE, 900_502)),
            cachedAtMillis = 1_800_000_000_000)
        val primary = live.copy(place = place.copy(osmRef = OsmRef(OsmType.NODE, 900_503)), readServer = "Overpass")
        compose.setContent { IzTheme {
            PlaceInformationSelectionPanel(
                PlaceInformationDiscoveryState(open = true, candidates = listOf(live, cached, primary)),
                onChoose = {}, onInformation = {}, onClose = {}, onRetry = {}, onShowAll = {},
            )
        } }
        val source = hasText("Kaynak: Dresel")
        listOf(live, cached, primary).forEachIndexed { index, candidate ->
            val row = hasTestTag("place-info-discovery-choice-$index")
            scrollTo(row)
            compose.onNode(row).assert(if (candidate == live) source else !source)
        }
    }
}
