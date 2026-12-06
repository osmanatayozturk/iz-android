package org.iz.navigation.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.PointF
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
import kotlinx.coroutines.runBlocking
import org.iz.navigation.IzApplication
import org.iz.navigation.data.OsmRef
import org.iz.navigation.data.OsmType
import org.iz.navigation.integration.LocalOsmMapPresentation
import org.iz.navigation.integration.OsmMapPresentation
import org.iz.navigation.integration.OsmServiceSettings
import org.iz.navigation.osmcatalog.OsmPresetCatalog
import org.iz.navigation.placeinfo.PlaceInfoKey
import org.iz.navigation.placeinfo.PlaceInfoServices
import org.iz.navigation.placeinfo.PublicPlaceCache
import org.iz.navigation.placeinfo.PublicPlaceSnapshot
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.round

@RunWith(AndroidJUnit4::class)
class PlaceInformationRouteReturnAcceptanceTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun nativeInspectionOpensHoursMissingCardAndBackReturnsFromSameDestination() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "org.iz.navigation.qailktur20261206")
        @Suppress("DEPRECATION")
        val permissions = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
            .requestedPermissions.orEmpty()
        check(Manifest.permission.INTERNET !in permissions)
        val app = context.applicationContext as IzApplication
        val nonce = UUID.randomUUID().leastSignificantBits and 0x7fff_ffffL
        val id = 8_500_000_000_000L + nonce * 2
        val chosenName = "QA seçilen kafe $nonce"
        val otherName = "QA diğer kafe $nonce"
        val publicKey = PlaceInfoKey(PlaceInfoServices.DEFAULT_ENDPOINT, OsmRef(OsmType.NODE, id))
        val publicCache = PublicPlaceCache(File(context.cacheDir, "public-place-info"))
        val map = AtomicReference<MapLibreMap?>()
        var nearbyFile: File? = null
        var publicSeeded = false
        val before = app.navigation.state.value
        check(before.sessionId == null && !before.recording && !before.recordingPending && !before.guidance && before.trackFollow == null)
        try {
            ActivityScenario.launch<ComponentActivity>(Intent(context, ComponentActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)).use { activity ->
                val presentation = OsmMapPresentation(style = ::offlineStyle, onReady = { map.set(it) })
                activity.onActivity {
                    it.setContent {
                        CompositionLocalProvider(LocalOsmMapPresentation provides presentation) {
                            IzTheme { DiaryApp(null, {}) }
                        }
                    }
                }
                waitForTag("home-menu")
                compose.onNodeWithTag("home-menu").performClick()
                compose.onNodeWithTag("menu-inspect-map-place").performScrollTo().performClick()
                compose.onNodeWithTag("map-inspection-close").assertIsDisplayed()
                waitForTag("navigation-home-map")
                compose.waitUntil(12_000) { map.get() != null }

                val cameraCenter = LatLng(1.0 + nonce % 80_000 / 100_000.0, 2.0 + nonce / 80_000 % 80_000 / 100_000.0)
                activity.onActivity { checkNotNull(map.get()).moveCamera(CameraUpdateFactory.newLatLngZoom(cameraCenter, 17.0)) }
                compose.waitUntil(6_000) {
                    var fitted = false
                    activity.onActivity {
                        val camera = checkNotNull(map.get()).cameraPosition
                        val target = camera.target
                        fitted = camera.zoom in 16.99..17.01 && target != null &&
                            abs(target.latitude - cameraCenter.latitude) < 1e-7 &&
                            abs(target.longitude - cameraCenter.longitude) < 1e-7
                    }
                    fitted
                }

                var tap = Offset.Zero
                lateinit var tapped: LatLng
                val mapBounds = compose.onNodeWithTag("navigation-home-map").fetchSemanticsNode().boundsInRoot
                activity.onActivity {
                    val native = checkNotNull(it.window.decorView.findMap())
                    check(abs(mapBounds.width - native.width) <= 1f && abs(mapBounds.height - native.height) <= 1f)
                    val projection = checkNotNull(map.get()).projection
                    val point = sequenceOf(.50f, .47f, .55f).flatMap { y ->
                        sequenceOf(.50f, .46f, .54f).map { x -> PointF(
                            (native.width * x).toInt().toFloat(), (native.height * y).toInt().toFloat()) }
                    }.first { pixel ->
                        val location = projection.fromScreenLocation(pixel)
                        safeCacheCell(location.latitude) && safeCacheCell(location.longitude)
                    }
                    tap = Offset(point.x, point.y)
                    tapped = projection.fromScreenLocation(point)
                }
                val target = LatLng(tapped.latitude, tapped.longitude + .00022)
                val nearbyBody = JSONObject().put("elements", JSONArray()
                    .put(candidate(id, chosenName, target))
                    .put(candidate(id + 1, otherName, LatLng(tapped.latitude + .00012, tapped.longitude))))
                    .toString()
                val endpoint = OsmServiceSettings(context).read().overpass
                val cacheKey = "nearby:editor-v2:${OsmPresetCatalog.BUNDLED_SHA256}:$endpoint:" +
                    String.format(Locale.US, "%.4f:%.4f", tapped.latitude, tapped.longitude)
                MapSelectionCacheFixture.store(context, cacheKey, nearbyBody)
                val cacheName = MessageDigest.getInstance("SHA-256").digest(cacheKey.toByteArray())
                    .joinToString("") { "%02x".format(it) }
                nearbyFile = File(context.cacheDir, "osm_place_queries/$cacheName")
                check(runBlocking {
                    publicCache.put(PublicPlaceSnapshot(publicKey, 7L,
                        mapOf("name" to chosenName, "amenity" to "cafe"), System.currentTimeMillis()))
                })
                publicSeeded = true

                activity.onActivity {
                    val actual = checkNotNull(map.get()).projection.fromScreenLocation(PointF(tap.x, tap.y))
                    check(abs(actual.latitude - tapped.latitude) < 1e-7 && abs(actual.longitude - tapped.longitude) < 1e-7)
                }
                compose.onNodeWithTag("navigation-home-map").performTouchInput { click(tap) }
                val first = "place-info-discovery-choice-0"
                val selected = "place-info-discovery-choice-1"
                waitForTag(first)
                compose.onNodeWithTag("place-info-open-information").assertIsNotEnabled()
                compose.onNodeWithTag(first).assertTextContains(otherName).assertIsNotSelected()
                compose.onNode(hasScrollToIndexAction() and hasAnyAncestor(hasTestTag("place-info-discovery")))
                    .performScrollToNode(hasTestTag(selected))
                compose.onNodeWithTag(selected).assertTextContains(chosenName).performClick().assertIsSelected()
                compose.onNodeWithTag("place-info-open-information").assertIsEnabled().performClick()
                assertCard(chosenName, id)

                compose.onNodeWithTag("place-info-route").performScrollTo().assertIsEnabled().performClick()
                waitForTag("navigation-screen")
                val destination = "directions-destination"
                compose.onNodeWithTag("navigation-screen").performScrollToNode(hasTestTag(destination))
                compose.onNodeWithTag(destination).assertTextContains(chosenName)
                    .assertTextContains(String.format(Locale.US, "%.5f, %.5f", target.latitude, target.longitude))
                compose.onNodeWithTag("place-information-card").assertDoesNotExist()
                compose.onNodeWithTag("navigation-screen").performScrollToNode(hasTestTag("close-directions-planner"))
                compose.onNodeWithTag("close-directions-planner").performClick()
                assertCard(chosenName, id)
                compose.onNodeWithTag("directions-destination").assertDoesNotExist()

                val after = app.navigation.state.value
                assertEquals(before.sessionId, after.sessionId)
                assertEquals(before.journey, after.journey)
                assertFalse(after.recording || after.recordingPending || after.guidance)
                assertEquals(before.trackFollow, after.trackFollow)
            }
        } finally {
            if (publicSeeded) runBlocking { publicCache.invalidate(publicKey) }
            nearbyFile?.let { check(it.delete()) }
        }
    }

    private fun assertCard(name: String, id: Long) {
        val inside = hasAnyAncestor(hasTestTag("place-information-card"))
        val missingHours = hasTestTag("place-info-hours") and hasText("Saat bilgisi yok", substring = true)
        compose.waitUntil(10_000) {
            compose.onAllNodes(missingHours).fetchSemanticsNodes().size == 1
        }
        compose.onNode(inside and hasText(name)).performScrollTo().assertIsDisplayed()
        compose.onNode(inside and hasText("node $id", substring = true)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("place-info-hours").performScrollTo()
            .assertTextContains("Saat bilgisi yok", substring = true)
    }

    private fun waitForTag(tag: String) {
        compose.waitUntil(12_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().size == 1 }
    }

    private fun candidate(id: Long, name: String, position: LatLng) = JSONObject().put("type", "node")
        .put("id", id).put("version", 7).put("lat", position.latitude).put("lon", position.longitude)
        .put("tags", JSONObject().put("name", name).put("amenity", "cafe"))

    private fun safeCacheCell(value: Double): Boolean = abs(value * 10_000 - round(value * 10_000)) < .28

    private fun View.findMap(): MapView? {
        if (this is MapView) return this
        if (this is ViewGroup) for (index in 0 until childCount) getChildAt(index).findMap()?.let { return it }
        return null
    }

    private fun offlineStyle(raw: String): String = JSONObject(raw).apply {
        val sources = getJSONObject("sources")
        sources.remove("osm-tiles")
        sources.keys().forEach { name ->
            val source = sources.getJSONObject(name)
            check(source.optString("type") == "geojson" && !source.has("url") && !source.has("tiles"))
            check(source.opt("data") is JSONObject)
        }
        val original = getJSONArray("layers")
        put("layers", JSONArray().put(JSONObject().put("id", "qa-local-background").put("type", "background")
            .put("paint", JSONObject().put("background-color", "#E4EEE6"))).apply {
            for (i in 0 until original.length()) {
                val layer = original.getJSONObject(i)
                if (layer.optString("source") != "osm-tiles" && layer.optString("type") != "symbol") put(layer)
            }
        })
        remove("glyphs")
        remove("sprite")
    }.toString()
}
