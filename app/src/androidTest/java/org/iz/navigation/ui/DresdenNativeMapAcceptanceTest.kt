package org.iz.navigation.ui

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.PointF
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import okhttp3.Call
import okhttp3.FormBody
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.iz.navigation.BuildConfig
import org.iz.navigation.IzApplication
import org.iz.navigation.integration.LocalOsmMapPresentation
import org.iz.navigation.integration.OsmMapPresentation
import org.iz.navigation.integration.OsmPlaces
import org.iz.navigation.integration.OverpassHeaderWindow
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.roundToInt

@RunWith(AndroidJUnit4::class)
class DresdenNativeMapAcceptanceTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun nativePublicTapUsesRealOverpassAndOpensTheHamamCard() {
        runNativeTap(holdPrimaryHeaders = false)
    }

    @Test fun nativePublicTapWaitsForPrimaryHeadersThenOpensTheRealDresdenCard() {
        runNativeTap(holdPrimaryHeaders = true)
    }

    private fun runNativeTap(holdPrimaryHeaders: Boolean) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        check(InstrumentationRegistry.getArguments().getString("livePublicDresden") == "true")
        check(context.packageName == "org.iz.navigation.qaosmyon20261127" && BuildConfig.OVERPASS_MIRROR_QA)
        val app = context.applicationContext as IzApplication
        val before = app.navigation.state.value
        check(before.sessionId == null && !before.recording && !before.recordingPending && !before.guidance && before.trackFollow == null)
        val isolated = IsolatedContext(context.applicationContext)
        val wire = PublicOverpassWire(holdPrimaryHeaders)
        val client = OkHttpClient.Builder().cache(null).retryOnConnectionFailure(false)
            .followRedirects(false).followSslRedirects(false)
            .connectTimeout(15, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS)
            .addInterceptor(wire)
            .addNetworkInterceptor { chain ->
                val response = chain.proceed(chain.request())
                // Keep the actual headers in the evidence, and prevent OkHttp replaying a live 503.
                wire.record(response)
                if (response.code == 503) response.newBuilder().header("Retry-After", "1").build() else response
            }.build()
        val native = AtomicReference<MapLibreMap?>()
        val places = OsmPlaces(isolated, Call.Factory { request ->
            wire.beforeCall(request)
            client.newCall(request)
        })
        var nativeTapDispatched = false
        var resultRowVisited = false
        var dresdenSourceVisible = false
        var cardVerified = false
        var failureStage = "OPEN_MAP"
        try {
            ActivityScenario.launch<ComponentActivity>(Intent(context, ComponentActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)).use { activity ->
                val presentation = OsmMapPresentation(style = ::localStyle, onReady = { native.set(it) },
                    inspectionPlaces = places)
                activity.onActivity {
                    it.setContent {
                        CompositionLocalProvider(LocalOsmMapPresentation provides presentation) {
                            IzTheme { DiaryApp(null, {}) }
                        }
                    }
                }
                compose.waitUntil(12_000) { hasNode(hasTestTag("home-menu")) }
                compose.onNodeWithTag("home-menu").performClick()
                compose.onNodeWithTag("menu-inspect-map-place").performScrollTo().performClick()
                compose.onNodeWithTag("map-inspection-close").assertIsDisplayed()
                compose.waitUntil(12_000) { native.get() != null && hasNode(hasTestTag(viewportTag)) }

                failureStage = "NATIVE_TAP"
                val viewport = compose.onNodeWithTag(viewportTag)
                activity.onActivity { checkNotNull(native.get()).moveCamera(CameraUpdateFactory.newLatLngZoom(hamam, 18.0)) }
                compose.waitUntil(6_000) {
                    var ready = false
                    activity.onActivity {
                        val camera = checkNotNull(native.get()).cameraPosition
                        ready = camera.zoom in 17.99..18.01 && camera.target?.nearHamam() == true
                    }
                    ready
                }
                val bounds = viewport.fetchSemanticsNode().boundsInRoot
                var tap = Offset.Zero
                activity.onActivity { host ->
                    val view = checkNotNull(host.window.decorView.findMap())
                    check(view.isShown && abs(bounds.width - view.width) <= 1f && abs(bounds.height - view.height) <= 1f)
                    val projection = checkNotNull(native.get()).projection
                    val point = projection.toScreenLocation(hamam)
                    val pixel = PointF(point.x.roundToInt().toFloat(), point.y.roundToInt().toFloat())
                    check(pixel.x in view.width * .2f..view.width * .8f && pixel.y in view.height * .2f..view.height * .8f)
                    check(projection.fromScreenLocation(pixel).nearHamam())
                    tap = Offset(pixel.x, pixel.y)
                }
                assertTrue("Moving the camera must not read Overpass", wire.order.isEmpty())
                viewport.performTouchInput { click(tap) }
                nativeTapDispatched = true

                failureStage = "LIVE_RESULT"
                val panel = hasAnyAncestor(hasTestTag("place-info-discovery"))
                val card = hasAnyAncestor(hasTestTag("place-information-card"))
                val row = panel and hasText(hamamName)
                compose.waitUntil(28_000) {
                    hasNode(hasTestTag("place-information-card")) ||
                        hasNode(hasTestTag("place-info-discovery-choice-0") and panel) ||
                        hasNode(hasTestTag("place-info-discovery-status") and panel)
                }
                if (!hasNode(hasTestTag("place-information-card"))) {
                    val list = compose.onNode(hasScrollToIndexAction() and panel)
                    list.performScrollToNode(row)
                    val hamamRow = compose.onNode(row).assertIsDisplayed()
                    if (dresden in wire.order) {
                        hamamRow.assertTextContains("Kaynak: Dresel")
                        dresdenSourceVisible = true
                    }
                    hamamRow.performClick()
                    compose.onNodeWithTag("place-info-open-information").assertIsEnabled().performClick()
                    resultRowVisited = true
                }
                failureStage = "CARD"
                compose.waitUntil(8_000) { hasNode(card and hasText("node 14170085798", substring = true)) }
                compose.onNode(card and hasText(hamamName)).performScrollTo().assertIsDisplayed()
                compose.onNode(card and hasText("node 14170085798", substring = true)).performScrollTo().assertIsDisplayed()
                cardVerified = true

                failureStage = "WIRE_PROVENANCE"
                if (holdPrimaryHeaders || dresden in wire.order) {
                    assertEquals(listOf(primary, dresden), wire.order.toList())
                    assertEquals(200, wire.dresdenHttp)
                    assertTrue("Dresel must be an uncached wire response", wire.dresdenNetwork)
                    assertTrue("Dresel must receive the same production query", wire.sameQuery)
                    assertTrue("The live Dresel source must appear on the target row", dresdenSourceVisible)
                    if (holdPrimaryHeaders) {
                        assertEquals(null, wire.primaryHttp)
                        assertTrue("The real production header timer must cancel the controlled call",
                            wire.controlledPrimaryCancelled && wire.dresdenAtMillis - wire.primaryAtMillis >= wire.headerWindowMillis)
                    }
                } else {
                    assertEquals(listOf(primary), wire.order.toList())
                    assertEquals(200, wire.primaryHttp)
                    assertTrue("Primary result must be uncached", wire.primaryNetwork)
                }
                val after = app.navigation.state.value
                assertEquals(before.sessionId, after.sessionId)
                assertEquals(before.journey, after.journey)
                assertEquals(before.recording, after.recording)
                assertEquals(before.guidance, after.guidance)
                failureStage = "COMPLETE"
            }
        } finally {
            instrumentation.sendStatus(2, Bundle().apply {
                putString("acceptanceStage", failureStage)
                putString("nativeTapDispatched", nativeTapDispatched.toString())
                putString("resultRowVisited", resultRowVisited.toString())
                putString("dresdenSourceVisible", dresdenSourceVisible.toString())
                putString("targetCardVerified", cardVerified.toString())
                if (cardVerified) putString("publicOsmId", "N14170085798")
                putString("controlledPrimary", holdPrimaryHeaders.toString())
                putInt("primaryCalls", wire.order.count { it == primary })
                putInt("dresdenCalls", wire.order.count { it == dresden })
                wire.primaryHttp?.let { putInt("primaryHttp", it) }
                wire.dresdenHttp?.let { putInt("dresdenHttp", it) }
                putString("primaryNetwork", wire.primaryNetwork.toString())
                putString("dresdenNetwork", wire.dresdenNetwork.toString())
                putString("sameQuery", wire.sameQuery.toString())
                putString("controlledPrimaryCancelled", wire.controlledPrimaryCancelled.toString())
                putLong("headerWindowMillis", wire.headerWindowMillis)
                if (wire.dresdenAtMillis > 0L) putLong("primaryToDresdenMillis", wire.dresdenAtMillis - wire.primaryAtMillis)
            })
            client.dispatcher.cancelAll()
            client.connectionPool.evictAll()
            isolated.close()
        }
    }

    private fun hasNode(matcher: SemanticsMatcher) = compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()

    private class PublicOverpassWire(private val holdPrimaryHeaders: Boolean) : Interceptor {
        val order = CopyOnWriteArrayList<String>()
        @Volatile var primaryHttp: Int? = null
        @Volatile var dresdenHttp: Int? = null
        @Volatile var primaryNetwork = false
        @Volatile var dresdenNetwork = false
        @Volatile var sameQuery = false
        @Volatile var headerWindowMillis = 0L
        @Volatile var primaryAtMillis = 0L
        @Volatile var dresdenAtMillis = 0L
        @Volatile private var primaryQuery: String? = null
        @Volatile private var controlledCall: okhttp3.Call? = null
        val controlledPrimaryCancelled get() = controlledCall?.isCanceled() == true

        fun beforeCall(request: Request) {
            when (request.url.host) {
                primary -> {
                    primaryAtMillis = android.os.SystemClock.elapsedRealtime()
                    headerWindowMillis = checkNotNull(request.tag(OverpassHeaderWindow::class.java)).millis
                }
                dresden -> dresdenAtMillis = android.os.SystemClock.elapsedRealtime()
            }
        }

        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            val host = request.url.host
            check(host in setOf(primary, dresden) && request.url.isHttps && request.url.port == 443 &&
                request.url.encodedPath == "/api/interpreter" && request.url.query == null && request.method == "POST")
            check(request.header("Authorization") == null && request.header("Cookie") == null)
            val form = checkNotNull(request.body as? FormBody)
            check(form.size == 1 && form.name(0) == "data")
            val query = form.value(0)
            check("around:100,39.9899,32.8714)" in query)
            check(order.addIfAbsent(host)) { "Duplicate Overpass request" }
            if (host == primary) {
                primaryQuery = query
                if (holdPrimaryHeaders) {
                    val call = chain.call()
                    controlledCall = call
                    val limit = android.os.SystemClock.elapsedRealtime() + 25_000
                    while (!call.isCanceled() && android.os.SystemClock.elapsedRealtime() < limit) {
                        Thread.sleep(20)
                    }
                    throw IOException("Controlled primary supplied no HTTP headers")
                }
            } else {
                sameQuery = query == primaryQuery
                check(sameQuery) { "Dresel query differed from the public primary query" }
            }
            return chain.proceed(request).also { response ->
                val network = response.networkResponse != null && response.cacheResponse == null
                if (host == primary) primaryNetwork = network else dresdenNetwork = network
            }
        }

        fun record(response: Response) {
            if (response.request.url.host == primary) primaryHttp = response.code else dresdenHttp = response.code
        }
    }

    private class IsolatedContext(private val base: Context) : ContextWrapper(base) {
        private val prefix = "dresden-map-" + UUID.randomUUID()
        private val folder = File(base.cacheDir, prefix).apply { check(mkdir()) }
        private val names = linkedSetOf<String>()
        override fun getApplicationContext(): Context = this
        override fun getCacheDir(): File = folder
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val qualified = "$prefix-$name"
            synchronized(names) { names += qualified }
            return base.getSharedPreferences(qualified, mode)
        }
        fun close() {
            synchronized(names) { names.forEach(base::deleteSharedPreferences) }
            check(folder.deleteRecursively())
        }
    }

    private fun LatLng.nearHamam() =
        abs(latitude - hamam.latitude) < .00001 && abs(longitude - hamam.longitude) < .00001

    private fun View.findMap(): MapView? {
        if (this is MapView) return this
        if (this is ViewGroup) for (index in 0 until childCount) getChildAt(index).findMap()?.let { return it }
        return null
    }

    private fun localStyle(raw: String): String = JSONObject(raw).apply {
        val sources = getJSONObject("sources")
        sources.remove("osm-tiles")
        sources.keys().forEach { id ->
            val source = sources.getJSONObject(id)
            check(source.optString("type") == "geojson" && source.opt("data") is JSONObject &&
                !source.has("url") && !source.has("tiles"))
        }
        val layers = getJSONArray("layers")
        put("layers", JSONArray().put(JSONObject().put("id", "qa-background").put("type", "background")).apply {
            for (index in 0 until layers.length()) {
                val layer = layers.getJSONObject(index)
                if (layer.optString("source") != "osm-tiles" && layer.optString("type") != "symbol") put(layer)
            }
        })
        remove("glyphs")
        remove("sprite")
    }.toString()

    private companion object {
        const val viewportTag = "navigation-home-map"
        const val hamamName = "Keçiören Hamamı"
        const val primary = "overpass-api.de"
        const val dresden = "ovp.dresel.systems"
        // Public OSM node N14170085798. No device location is requested by this test.
        val hamam = LatLng(39.9899295, 32.8714155)
    }
}
