package org.iz.navigation.ui

import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.espresso.Espresso.pressBack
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
import org.iz.navigation.integration.NearbyStage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Real discovery owner and panel with synthetic service boundaries. */
@RunWith(AndroidJUnit4::class)
class PhoneNearbyNominatimUiTest {
    @get:Rule val compose = createComposeRule()
    private lateinit var owner: PlaceInformationDiscoveryOwner
    private val selected = mutableListOf<SelectedOsmPlace>()
    private val requests = mutableListOf<Pair<Double, Double>>()
    private val place = SelectedOsmPlace("Sentetik restoran", 1.12501, 2.12501, OsmRef(OsmType.NODE, 920_001))
    private val button get() = compose.onNodeWithTag("place-info-search-nominatim")

    @Test fun onlyCurrentExplicitTapSearchesAndOnlyConfirmationOpensTheRealCandidate() {
        show { listOf(candidate()) }
        compose.runOnIdle { owner.tap(1.0, 2.0, 17.0) }
        scrollTo("place-info-search-nominatim")
        val staleClick = requireNotNull(button.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        compose.onNodeWithTag("place-info-nominatim-disclosure").performScrollTo().assertIsDisplayed()
            .assertTextContains("yuvarlanmış koordinatları Nominatim'e gönderilir", substring = true)
        compose.onNodeWithTag("place-info-open-information").assertIsNotEnabled()
        compose.runOnIdle {
            assertTrue(requests.isEmpty())
            owner.tap(1.125, 2.125, 17.0)
        }
        scrollTo("place-info-search-nominatim")
        button.assertIsEnabled()
        compose.runOnIdle { staleClick(); assertTrue(requests.isEmpty()) }
        button.performScrollTo().assertIsDisplayed().performClick()
        button.assertDoesNotExist()
        scrollTo("place-info-discovery-choice-0")
        val choice = compose.onNodeWithTag("place-info-discovery-choice-0")
        choice.assertIsNotSelected().assertTextContains(place.name).assertTextContains("OSM node 920001")
        compose.onNodeWithTag("place-info-open-information").assertIsNotEnabled()
        choice.performScrollTo().performClick().assertIsSelected()
        compose.runOnIdle {
            assertEquals(listOf(1.125 to 2.125), requests)
            assertTrue(selected.isEmpty())
        }
        compose.onNodeWithTag("place-info-open-information").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(listOf(place), selected) }
    }

    @Test fun backRejectsAResultFromTheClosedSearch() {
        val release = CompletableDeferred<Unit>()
        try {
            show {
                withContext(NonCancellable) { release.await() }
                listOf(candidate())
            }
            compose.runOnIdle { owner.tap(1.125, 2.125, 17.0) }
            scrollTo("place-info-search-nominatim")
            button.performClick()
            compose.runOnIdle { assertEquals(listOf(1.125 to 2.125), requests) }
            pressBack()
            compose.onNodeWithTag("place-info-discovery").assertDoesNotExist()
            compose.runOnIdle { release.complete(Unit) }
            compose.onNodeWithTag("place-info-discovery-choice-0").assertDoesNotExist()
            compose.runOnIdle { assertTrue(selected.isEmpty()) }
        } finally {
            release.complete(Unit)
        }
    }

    private fun scrollTo(tag: String) {
        compose.onNode(hasScrollToIndexAction() and hasAnyAncestor(hasTestTag("place-info-discovery")))
            .performScrollToNode(hasTestTag(tag))
    }

    private fun candidate() = MapPlaceCandidate(place, "Restoran", requiresConfirmation = true)

    private fun show(alternative: suspend () -> List<MapPlaceCandidate>) {
        compose.setContent { IzTheme {
            val scope = rememberCoroutineScope()
            owner = remember {
                PlaceInformationDiscoveryOwner(scope,
                    nearby = { _, _ -> throw NearbyFailureException(
                        NearbyFailure(NearbyCode.ND_HTTP_REJECTED, NearbyStage.HTTP, httpStatus = 502)) },
                    onSelect = { selected += it }, identity = { "synthetic-screen" },
                    informationAt = { lat, lon -> requests += lat to lon; alternative() })
            }
            PlaceInformationDiscoveryContent(owner)
        } }
    }
}
