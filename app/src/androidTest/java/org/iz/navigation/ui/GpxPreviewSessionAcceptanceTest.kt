package org.iz.navigation.ui

import android.Manifest
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import android.os.SystemClock
import android.provider.MediaStore
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.view.descendants
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.iz.navigation.IzApplication
import org.iz.navigation.MainActivity
import org.iz.navigation.data.DiaryRepository
import org.iz.navigation.tracking.TrackingService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Point
import kotlin.math.abs

@RunWith(AndroidJUnit4::class)
class GpxPreviewSessionAcceptanceTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Test fun keepsTheSelectedLineAcrossBackAndPickerCancelAndReplacesItOnImport() {
        check(context.packageName == "org.iz.navigation.qailktur20261206")
        check(context.packageManager.checkPermission(Manifest.permission.INTERNET, context.packageName) ==
            PackageManager.PERMISSION_DENIED)
        val app = context.applicationContext as IzApplication
        val repository = DiaryRepository(app)
        val before = runBlocking { repository.journeys.first().map { it.id }.toSet() }
        val marker = System.nanoTime().toString()
        val original = "QA-sections-$marker"
        val replacement = "QA-replacement-$marker"
        val files = mutableListOf<Uri>()
        try {
            files += document(original, """
                <trkseg><trkpt lat="0.10" lon="0.10"/><trkpt lat="0.11" lon="0.11"/></trkseg>
                <trkseg><trkpt lat="0.20" lon="0.200"/><trkpt lat="0.202" lon="0.206"/></trkseg>
            """.trimIndent())
            files += document(replacement, """
                <trkseg><trkpt lat="0.30" lon="0.300"/><trkpt lat="0.302" lon="0.306"/></trkseg>
            """.trimIndent())

            openFromMenu()
            openPicker()
            chooseDocument(original)
            waitForTitle(original)
            compose.onNodeWithTag("gpx-segment").performScrollTo().performClick()
            compose.onNodeWithTag("gpx-segment-1").performScrollTo().performClick()
            compose.onNodeWithTag("gpx-reverse").performScrollTo().performClick()
            assertPreview(original, "2/2", "Yön: ters")

            val (view, map) = awaitSelectedLine(LatLng(0.202, 0.206), LatLng(0.20, 0.200))
            val middle = LatLng(0.201, 0.203)
            selectNativeStart(view, map, middle)
            awaitSelectedLine(middle, LatLng(0.20, 0.200))

            compose.onNodeWithTag("gpx-segment").performScrollTo().performClick()
            compose.onNodeWithTag("gpx-segment-1").assertExists()
            pressBack()
            compose.onNodeWithTag("gpx-segment-1").assertDoesNotExist()
            assertPreview(original, "2/2", "Yön: ters")
            awaitSelectedLine(middle, LatLng(0.20, 0.200))

            openPicker()
            pressBack()
            waitForTitle(original)
            assertPreview(original, "2/2", "Yön: ters")
            awaitSelectedLine(middle, LatLng(0.20, 0.200))

            pressBack()
            compose.onNodeWithTag("navigation-home-map").assertIsDisplayed()
            openFromMenu()
            assertPreview(original, "2/2", "Yön: ters")
            awaitSelectedLine(middle, LatLng(0.20, 0.200))

            openPicker()
            chooseDocument(replacement)
            waitForTitle(replacement)
            assertPreview(replacement, "1/1", "Yön: dosya yönü")
            compose.onNodeWithTag("gpx-reset-start").assertDoesNotExist()
            awaitSelectedLine(LatLng(0.30, 0.300), LatLng(0.302, 0.306))

            val navigation = app.navigation.state.value
            assertNull(navigation.trackFollow)
            assertFalse(navigation.recording)
            assertFalse(TrackingService.isRunning)
            assertEquals(before, runBlocking { repository.journeys.first().map { it.id }.toSet() })
        } finally {
            files.forEach { context.contentResolver.delete(it, null, null) }
        }
    }

    private fun document(name: String, segments: String): Uri {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "$name.gpx")
            put(MediaStore.MediaColumns.MIME_TYPE, "application/gpx+xml")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = requireNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values))
        try {
            val xml = """<gpx xmlns="http://www.topografix.com/GPX/1/1" version="1.1" creator="Iz QA">
                <trk><name>$name</name>$segments</trk></gpx>""".trimIndent()
            requireNotNull(resolver.openOutputStream(uri)).use { it.write(xml.toByteArray(Charsets.UTF_8)) }
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            return uri
        } catch (error: Throwable) {
            resolver.delete(uri, null, null)
            throw error
        }
    }

    private fun openFromMenu() {
        compose.onNodeWithTag("home-menu").performClick()
        compose.onNodeWithTag("menu-gpx-follow").performScrollTo().performClick()
        compose.onNodeWithTag("gpx-screen").assertExists()
    }

    private fun openPicker() {
        compose.onNodeWithTag("gpx-import").performScrollTo().performClick()
        compose.waitUntil(10_000) {
            instrumentation.uiAutomation.rootInActiveWindow?.packageName?.contains("documentsui") == true
        }
    }

    private fun chooseDocument(name: String) {
        var row: AccessibilityNodeInfo? = null
        compose.waitUntil(12_000) {
            row = instrumentation.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByText(name)
                ?.firstOrNull { it.text?.toString() in setOf(name, "$name.gpx") }
            row != null
        }
        var target = row
        while (target != null && !target.isClickable) target = target.parent
        check(target?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) { "GPX document row could not be selected" }
    }

    private fun waitForTitle(name: String) {
        compose.waitUntil(12_000) {
            compose.onAllNodesWithText(name).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun pressBack() {
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        compose.waitForIdle()
    }

    private fun assertPreview(name: String, part: String, direction: String) {
        compose.onNodeWithText(name).assertExists()
        compose.onNodeWithTag("gpx-segment").assertTextContains(part, substring = true)
        compose.onNodeWithTag("gpx-reverse").assertTextContains(direction, substring = true)
    }

    private fun awaitSelectedLine(start: LatLng, end: LatLng): Pair<MapView, MapLibreMap> {
        val node = compose.onNodeWithTag("gpx-map")
        node.performScrollTo().assertIsDisplayed()
        var view: MapView? = null
        var map: MapLibreMap? = null
        compose.waitUntil(14_000) {
            compose.runOnIdle {
                val visible = (compose.activity.window.decorView as ViewGroup).descendants
                    .filterIsInstance<MapView>().firstOrNull { it.isShown && it.width > 0 && it.height > 0 }
                if (visible !== view) {
                    view = visible
                    map = null
                    visible?.getMapAsync { if (view === visible) map = it }
                }
                val current = map ?: return@runOnIdle false
                val viewport = RectF(0f, 0f, current.width, current.height)
                markerMatches(current, "gpx-start", start) && markerMatches(current, "gpx-end", end) &&
                    current.queryRenderedFeatures(viewport, "gpx-selection-line").isNotEmpty()
            }
        }
        return requireNotNull(view) to requireNotNull(map)
    }

    private fun selectNativeStart(view: MapView, map: MapLibreMap, middle: LatLng) {
        val (x, y) = compose.runOnIdle {
            val position = IntArray(2).also(view::getLocationOnScreen)
            val visible = Rect()
            check(view.getLocalVisibleRect(visible)) { "GPX native map is not visible" }
            val local = map.projection.toScreenLocation(middle)
            check(visible.contains(local.x.toInt(), local.y.toInt())) {
                "GPX projected start is outside the visible native map"
            }
            (position[0] + local.x) to (position[1] + local.y)
        }
        val downAt = SystemClock.uptimeMillis()
        fun send(action: Int) {
            val event = MotionEvent.obtain(downAt, SystemClock.uptimeMillis(), action, x, y, 0)
                .apply { source = InputDevice.SOURCE_TOUCHSCREEN }
            try {
                check(instrumentation.uiAutomation.injectInputEvent(event, true)) {
                    "GPX native start touch injection was rejected"
                }
            } finally {
                event.recycle()
            }
        }
        send(MotionEvent.ACTION_DOWN)
        try {
            SystemClock.sleep(ViewConfiguration.getLongPressTimeout().toLong() + 200)
            send(MotionEvent.ACTION_UP)
        } catch (failure: Throwable) {
            send(MotionEvent.ACTION_CANCEL)
            throw failure
        }
        try {
            compose.waitUntil(8_000) { compose.onAllNodesWithTag("gpx-reset-start").fetchSemanticsNodes().size == 1 }
        } catch (failure: ComposeTimeoutException) {
            val candidateDialog = compose.onAllNodesWithTag("gpx-start-candidate-0").fetchSemanticsNodes().isNotEmpty()
            val endPointRejected = compose.onAllNodesWithText("Bölüm sonundan önce bir nokta seç.").fetchSemanticsNodes().isNotEmpty()
            throw AssertionError(
                "GPX native long press left no selected start (candidate dialog=$candidateDialog, end point rejected=$endPointRejected)",
                failure,
            )
        }
    }

    private fun markerMatches(map: MapLibreMap, source: String, expected: LatLng): Boolean =
        map.style?.getSourceAs<GeoJsonSource>(source)?.querySourceFeatures(null).orEmpty()
            .mapNotNull { it.geometry() as? Point }.any { point ->
                abs(point.latitude() - expected.latitude) < .00005 &&
                    abs(point.longitude() - expected.longitude) < .00005
            }
}
