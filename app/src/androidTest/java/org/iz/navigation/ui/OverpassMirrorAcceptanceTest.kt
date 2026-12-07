package org.iz.navigation.ui

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.Bundle
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.iz.navigation.BuildConfig
import org.iz.navigation.data.OsmRef
import org.iz.navigation.data.OsmType
import org.iz.navigation.data.SelectedOsmPlace
import org.iz.navigation.integration.OsmPlaces
import org.iz.navigation.placeinfo.PlaceInfoKey
import org.iz.navigation.placeinfo.PlaceInfoState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(AndroidJUnit4::class)
class OverpassMirrorAcceptanceTest {
    @get:Rule val compose = createComposeRule()

    private lateinit var owner: PlaceInformationDiscoveryOwner
    private var context: IsolatedContext? = null
    private var transport: OkHttpClient? = null
    private var selected by mutableStateOf<SelectedOsmPlace?>(null)
    private val finished = AtomicBoolean()

    @After fun releaseFixture() {
        transport?.dispatcher?.cancelAll()
        context?.close()
    }

    @Test fun main502FallsBackToLivePublicHamamAndOpensItsInformationCard() {
        check(InstrumentationRegistry.getArguments().getString("livePublicOverpassMirror") == "true")
        val calls = Requests()
        show(calls)
        val state = tapPublicPoint()
        report(calls, state)
        assertRequestOrder(calls)

        val mirrorCode = calls.mirrorHttp
        assertNotNull("The live mirror did not return an HTTP response", mirrorCode)
        assertTrue("Mirror HTTP did not succeed", requireNotNull(mirrorCode) in 200..299)
        assertTrue("Expected an uncached network response", calls.mirrorNetworkResponse)
        assertTrue("The public node is missing from the actual provider result",
            state.visibleCandidates.any { it.place.osmRef == publicRef && it.place.name == publicName })
        openVerifiedCard(state)
    }

    @Test fun unavailableMirrorAnnouncesFailureInsteadOfAnEmptyResult() {
        val calls = Requests(fakeMirrorCode = 504)
        show(calls)
        val state = tapPublicPoint()
        report(calls, state)
        assertRequestOrder(calls)
        assertEquals(504, calls.mirrorHttp)
        assertFalse(calls.mirrorNetworkResponse)
        assertTrue(state.visibleCandidates.isEmpty())
        assertEquals("Private.coffee", state.diagnostic?.server)
        val status = discoveredNode(hasTestTag("place-info-discovery-status")).assertIsDisplayed()
        status.assertTextContains("HTTP 504", substring = true)
        status.assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        discoveredNode(hasTestTag("nearby-diagnostics-toggle")).assertIsEnabled().performClick()
        discoveredNode(hasText("Sunucu: Private.coffee")).assertIsDisplayed()
        compose.onAllNodesWithText("Yakında bir OSM yeri veya bina bulunamadı.", substring = true).assertCountEquals(0)
        compose.onNodeWithTag("place-information-card").assertDoesNotExist()
    }

    @Test fun emptyMirrorResponseAnnouncesNoPlacesWithoutAFailureNotice() {
        val calls = Requests(fakeMirrorCode = 200)
        show(calls)
        val state = tapPublicPoint()
        report(calls, state)
        assertRequestOrder(calls)
        assertTrue(state.visibleCandidates.isEmpty())
        assertEquals(null, state.diagnostic)
        val status = discoveredNode(hasTestTag("place-info-discovery-status")).assertIsDisplayed()
        status.assertTextContains("Yakında bir OSM yeri veya bina bulunamadı.", substring = true)
        status.assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        compose.onAllNodesWithText("HTTP ", substring = true).assertCountEquals(0)
        compose.onNodeWithTag("place-information-card").assertDoesNotExist()
    }

    private fun show(calls: Requests) {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        check(target.packageName == qaPackage && BuildConfig.OVERPASS_MIRROR_QA)
        val isolated = IsolatedContext(target.applicationContext).also { context = it }
        val client = OkHttpClient.Builder().retryOnConnectionFailure(false)
            .followRedirects(false).followSslRedirects(false)
            .connectTimeout(10, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS)
            .addNetworkInterceptor { chain ->
                val response = chain.proceed(chain.request())
                if (response.code == 503) response.newBuilder().header("Retry-After", "1").build() else response
            }
            .addInterceptor { chain ->
                val request = chain.request()
                check(request.url.isHttps && request.url.port == 443 &&
                    request.url.encodedPath == "/api/interpreter" && request.url.query == null && request.method == "POST")
                check(request.header("Authorization") == null && request.header("Cookie") == null)
                val form = requireNotNull(request.body as? FormBody)
                check(form.size == 1 && form.name(0) == "data")
                val query = form.value(0)
                check("around:100,39.9899,32.8714)" in query)
                val host = request.url.host
                check(host in setOf(primaryHost, mirrorHost) && host !in calls.order)
                calls.order += host
                if (host == primaryHost) {
                    calls.primaryQuery = query
                    fakeResponse(request, 502)
                } else {
                    check(calls.primaryQuery == query)
                    if (calls.fakeMirrorCode != null) {
                        calls.mirrorHttp = calls.fakeMirrorCode
                        fakeResponse(request, calls.fakeMirrorCode)
                    } else try {
                        chain.proceed(request).also {
                            calls.mirrorHttp = it.code
                            calls.mirrorNetworkResponse = it.networkResponse != null && it.cacheResponse == null
                        }
                    } catch (failure: IOException) {
                        calls.mirrorTransportFailed = true
                        throw failure
                    }
                }
            }.build().also { transport = it }
        val places = OsmPlaces(isolated, client)
        compose.setContent {
            IzTheme {
                val scope = rememberCoroutineScope()
                owner = remember {
                    PlaceInformationDiscoveryOwner(scope, nearby = { latitude, longitude ->
                        try {
                            places.nearbyCandidates(latitude, longitude)
                        } finally {
                            finished.set(true)
                        }
                    }, onSelect = { selected = it }, identity = { "public-overpass-mirror" })
                }
                PlaceInformationDiscoveryContent(owner)
                selected?.let { place -> PublicCard(place) }
            }
        }
    }

    private fun tapPublicPoint(): PlaceInformationDiscoveryState {
        compose.runOnIdle { owner.tap(publicLatitude, publicLongitude, 18.0) }
        compose.waitUntil(38_000) { finished.get() }
        compose.waitForIdle()
        return compose.runOnIdle { owner.state }
    }

    private fun openVerifiedCard(state: PlaceInformationDiscoveryState) {
        if (compose.runOnIdle { selected == null }) {
            val index = state.candidates.indexOfFirst { it.place.osmRef == publicRef }
            assertTrue(index >= 0)
            val choice = "place-info-discovery-choice-$index"
            discoveredNode(hasTestTag(choice)).assertIsDisplayed().assertTextContains(publicName).performClick()
            compose.onNodeWithTag("place-info-open-information").assertIsEnabled().performClick()
        }
        compose.runOnIdle { assertEquals(publicRef, selected?.osmRef) }
        val inside = hasAnyAncestor(hasTestTag("place-information-card"))
        compose.onNode(inside and hasText(publicName)).assertIsDisplayed()
        compose.onNode(inside and hasText("node 14170085798", substring = true)).assertIsDisplayed()
    }

    private fun discoveredNode(matcher: SemanticsMatcher): SemanticsNodeInteraction {
        compose.onNode(hasScrollToIndexAction() and hasAnyAncestor(hasTestTag("place-info-discovery")))
            .performScrollToNode(matcher)
        return compose.onNode(matcher)
    }

    @Composable
    private fun PublicCard(place: SelectedOsmPlace) {
        val key = PlaceInfoKey("https://api.openstreetmap.org/api/0.6", requireNotNull(place.osmRef))
        PlaceInformationMapDialog(onDismiss = { selected = null }) {
            PlaceInformationContent(
                PlaceInfoState(key = key), key, place.name, Instant.EPOCH, ZoneId.of("UTC"), null,
                onZoneChange = {}, onRefresh = {}, onDirections = null, onSurvey = null,
                onCorrect = null, onNote = null, onExternal = { _, _ -> },
                onClose = { selected = null },
                modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
            )
        }
    }

    private fun assertRequestOrder(calls: Requests) {
        assertEquals(listOf(primaryHost, mirrorHost), calls.order.toList())
    }

    private fun report(calls: Requests, state: PlaceInformationDiscoveryState) {
        InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
            putInt("controlledPrimaryHttp", 502)
            putInt("controlledPrimaryCount", calls.order.count { it == primaryHost })
            putInt("mirrorCount", calls.order.count { it == mirrorHost })
            calls.mirrorHttp?.let { putInt("mirrorHttp", it) }
            putString("mirrorNetworkResponse", calls.mirrorNetworkResponse.toString())
            putString("mirrorTransportFailed", calls.mirrorTransportFailed.toString())
            putString("publicTargetPresent", state.visibleCandidates.any { it.place.osmRef == publicRef }.toString())
            state.diagnostic?.let {
                putString("failureCode", it.code.name)
                putString("failureStage", it.stage.name)
                it.server?.let { host -> putString("failureServer", host) }
            }
        })
    }

    private fun fakeResponse(request: Request, code: Int): Response =
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code)
            .message("Controlled QA response")
            .body(if (code == 200) """{"elements":[]}""".toResponseBody() else "".toResponseBody()).build()

    private class Requests(val fakeMirrorCode: Int? = null) {
        val order = CopyOnWriteArrayList<String>()
        @Volatile var primaryQuery: String? = null
        @Volatile var mirrorHttp: Int? = null
        @Volatile var mirrorNetworkResponse = false
        @Volatile var mirrorTransportFailed = false
    }

    private class IsolatedContext(private val original: Context) : ContextWrapper(original) {
        private val prefix = "overpass-mirror-" + UUID.randomUUID()
        private val directory = File.createTempFile("overpass-mirror-", ".qa", original.cacheDir).apply {
            check(delete() && mkdir())
        }
        private val preferences = linkedSetOf<String>()
        override fun getApplicationContext(): Context = this
        override fun getCacheDir(): File = directory
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val isolatedName = "$prefix-$name"
            synchronized(preferences) { preferences.add(isolatedName) }
            return original.getSharedPreferences(isolatedName, mode)
        }
        fun close() {
            synchronized(preferences) { preferences.forEach(original::deleteSharedPreferences) }
            directory.deleteRecursively()
        }
    }

    private companion object {
        const val qaPackage = "org.iz.navigation.qaosmyon20261127"
        const val primaryHost = "overpass-api.de"
        const val mirrorHost = "overpass.private.coffee"
        const val publicName = "Keçiören Hamamı"
        // Public node from https://api.openstreetmap.org/api/0.6/node/14170085798.json.
        const val publicLatitude = 39.9899295
        const val publicLongitude = 32.8714155
        val publicRef = OsmRef(OsmType.NODE, 14170085798L)
    }
}
