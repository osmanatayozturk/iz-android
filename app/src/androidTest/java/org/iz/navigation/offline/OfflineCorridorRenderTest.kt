package org.iz.navigation.offline

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import android.net.ConnectivityManager
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.io.IOException
import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.sinh
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.iz.navigation.integration.OsmMapRuntime
import org.iz.navigation.integration.OsmMapView
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap

/** Offline QA package only. Real Session/acquisition/SDK; fixed server responses, no sockets/cache seeding. */
class OfflineCorridorRenderTest {
    @get:Rule val ui = createComposeRule()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val center = LatLng(-0.043945308, 0.0439453125)
    private fun tilePoint(x: Int, y: Int): LatLng = LatLng(
        Math.toDegrees(atan(sinh(PI * (1 - 2 * (2048 + y / 4096.0) / 4096)))),
        (2048 + x / 4096.0) / 4096 * 360 - 180)
    private val overlay = """{"version":8,"sources":{"qa-route":{"type":"geojson","data":{"type":"Feature","properties":{},"geometry":{"type":"LineString","coordinates":[[0.0429453125,-0.044945308],[0.0449453125,-0.042945308]]}}}},"layers":[{"id":"qa-route-line","type":"line","source":"qa-route","paint":{"line-color":"#0066ee","line-width":3}}]}"""

    private class Fixture(val directory: File, val missingTile: Boolean) {
        val calls = ConcurrentHashMap<String, Int>()
        val responseCodes = ConcurrentHashMap<String, Int>()
        private val upstreamOpen = AtomicBoolean(true)
        val upstreamReadsAfterReady = AtomicInteger()
        fun closeUpstream(): Map<String, Int> {
            upstreamOpen.set(false)
            return calls.toMap()
        }
        // Valid MVT v2 poi feature ID 73 at tile 12/2048/2048 midpoint.
        private val layer = byteArrayOf(10,3,112,111,105,18,11,8,73,24,1,34,5,9,-128,32,-128,32,40,-128,32,120,2)
        // Real MVT LineString ID 91, transportation: (1024,2688) -> (3072,2688).
        // MoveTo(1), zigzag(1024,2688), LineTo(1), zigzag(2048,0). Extent=4096.
        // Its green band is below the central poi and the independent blue GeoJSON route.
        private val roadFeature = byteArrayOf(8,91,24,2,34,9,9,-128,16,-128,42,10,-128,32,0)
        private val roadLayer = byteArrayOf(10,14) + "transportation".toByteArray() +
            byteArrayOf(18,roadFeature.size.toByte()) + roadFeature + byteArrayOf(40,-128,32,120,2)
        private val tile = byteArrayOf(26, layer.size.toByte()) + layer +
            byteArrayOf(26, roadLayer.size.toByte()) + roadLayer
        private val style = """{"version":8,"sources":{"openmaptiles":{"type":"vector","url":"https://tiles.openfreemap.org/planet"}},"layers":[{"id":"qa-background","type":"background","paint":{"background-color":"#ffffff"}},{"id":"qa-landmark","type":"circle","source":"openmaptiles","source-layer":"poi","paint":{"circle-radius":18,"circle-color":"#ff00aa"}},{"id":"qa-packaged-road","type":"line","source":"openmaptiles","source-layer":"transportation","paint":{"line-width":8,"line-color":"#00aa44"}},{"id":"qa-road-label","type":"symbol","source":"openmaptiles","source-layer":"transportation_name","layout":{"text-field":"Yol"}},{"id":"qa-place-label","type":"symbol","source":"openmaptiles","source-layer":"place","layout":{"text-field":"Yer"}}]}"""
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val url = chain.request().url.toString()
            calls.merge(url, 1) { previous, added -> previous + added }
            if (!upstreamOpen.get()) {
                upstreamReadsAfterReady.incrementAndGet()
                throw IOException("Synthetic upstream is closed after READY")
            }
            val bytes = when {
                url == OPEN_FREE_MAP_STYLE -> style.toByteArray()
                url == "https://tiles.openfreemap.org/planet" ->
                    """{"tiles":["https://tiles.openfreemap.org/planet/fixture/{z}/{x}/{y}.pbf"],"minzoom":12,"maxzoom":12,"scheme":"xyz"}""".toByteArray()
                url == "https://tiles.openfreemap.org/planet/fixture/12/2048/2048.pbf" && !missingTile -> tile
                else -> null
            }
            val code = if (bytes == null) 404 else 200
            responseCodes[url] = code
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(code).message("Isolated fixed response")
                .header("Cache-Control", "public, max-age=3600").header("ETag", "fixture")
                .body((bytes ?: ByteArray(0)).toResponseBody()).build()
        }.build()
    }

    private fun assertOfflineQa() {
        assertTrue("Use the isolated QA package", context.packageName.contains(".qa"))
        assertEquals(PackageManager.PERMISSION_DENIED, context.checkSelfPermission(Manifest.permission.INTERNET))
        @Suppress("DEPRECATION")
        val connected = context.getSystemService(ConnectivityManager::class.java).activeNetworkInfo?.isConnected == true
        assertFalse("Physical network must be disconnected before preparation and render", connected)
    }

    private fun request() = OfflineCorridorRequest("synthetic-" + UUID.randomUUID(), "a".repeat(64),
        listOf(OfflinePoint(center.latitude - 0.001, center.longitude - 0.001),
            OfflinePoint(center.latitude + 0.001, center.longitude + 0.001)), 100.0, 12, 12)

    private fun assertAcquisition(fixture: Fixture, session: OfflineCorridorSession, tileCode: Int) {
        val expected = mapOf(OPEN_FREE_MAP_STYLE to 200,
            "https://tiles.openfreemap.org/planet" to 200,
            "https://tiles.openfreemap.org/planet/fixture/12/2048/2048.pbf" to tileCode)
        val detail = "preparationFailure=${session.preparationFailure} fixedResponses=${fixture.calls.size}"
        assertEquals("Every intended acquisition request must reach its fixture once; $detail",
            expected.keys.associateWith { 1 }, fixture.calls.toMap())
        assertEquals("Style and TileJSON must succeed before the selected tile response; $detail",
            expected, fixture.responseCodes.toMap())
    }

    @Test fun normalPreparationThenDisconnectedPackagedRoadAndRouteReachPixels() {
        assertOfflineQa()
        val directory = File(context.noBackupFilesDir, "qa-offline-" + UUID.randomUUID())
        val fixture = Fixture(directory, false)
        var session: OfflineCorridorSession? = null
        val map = AtomicReference<MapLibreMap?>()
        var stage = "prepare"
        try {
            instrumentation.runOnMainSync {
                session = OfflineCorridorSession(context, directory) { fixture.client }
                val plan = session!!.prepare(request())
                assertEquals(OfflinePackStatus.PREPARED, plan.status)
                assertNull(session!!.renderStyle(overlay))
                assertTrue(session!!.download())
            }
            stage = "native READY after normal acquisition"
            ui.waitUntil(20_000) { session!!.state.value?.status in setOf(OfflinePackStatus.READY, OfflinePackStatus.ERROR) }
            assertAcquisition(fixture, session!!, 200)
            assertEquals("$stage preparationFailure=${session!!.preparationFailure}", OfflinePackStatus.READY, session!!.state.value?.status)
            assertTrue(session!!.state.value!!.downloadedBytes > 0)
            assertEquals(3, fixture.calls.size)
            assertTrue(fixture.calls.values.all { it == 1 })
            val acquisitionCalls = fixture.closeUpstream()
            val counts = AtomicReference<Map<OfflineLocalRole, OfflineLocalReadCounts>>()
            val renderStyle = AtomicReference<String>()
            instrumentation.runOnMainSync {
                counts.set(OsmMapRuntime.localOfflineResources(context).readCounts())
                assertTrue("SDK local transport override", MapLibre.isConnected())
                assertTrue(session!!.covers(OfflinePoint(center.latitude, center.longitude), 12.0))
                assertFalse(session!!.covers(OfflinePoint(1.0, 1.0), 12.0))
                assertFalse(session!!.covers(OfflinePoint(center.latitude, center.longitude), 13.0))
                renderStyle.set(requireNotNull(session!!.renderStyle(overlay)))
            }
            assertTrue("Native requested the local style", (counts.get()[OfflineLocalRole.STYLE]?.requests ?: 0) > 0)
            assertTrue("Native requested the local vector", (counts.get()[OfflineLocalRole.VECTOR]?.requests ?: 0) > 0)
            assertTrue("Active pinned vector body was fully supplied", (counts.get()[OfflineLocalRole.VECTOR]?.completedBodies ?: 0) > 0)
            // The rendered graph must retain the active package URL and the local route overlay.
            val graph = JSONObject(renderStyle.get())
            assertTrue(graph.getJSONObject("sources").getJSONObject("openmaptiles").getJSONArray("tiles")
                .getString(0).startsWith(OfflineLocalResources.ORIGIN))
            assertEquals("geojson", graph.getJSONObject("sources").getJSONObject("qa-route").getString("type"))
            stage = "render packaged transportation road 91 with upstream closed"
            ui.setContent { OsmMapView(renderStyle.get(), Modifier.fillMaxSize(), onReady = { ready ->
                map.set(ready)
                ready.moveCamera(CameraUpdateFactory.newLatLngZoom(center, 12.0))
            }) }
            var landmark = false; var route = false; var sourceFeature = false
            var roadSource = false; var renderedRoad = false
            val roadBand = AtomicReference<RectF>()
            ui.waitUntil(20_000) {
                instrumentation.runOnMainSync { map.get()?.let { ready ->
                    val p = ready.projection.toScreenLocation(center)
                    landmark = ready.queryRenderedFeatures(RectF(p.x - 22, p.y - 22, p.x + 22, p.y + 22), "qa-landmark")
                        .any { it.id() == "73" }
                    sourceFeature = ready.style?.getSourceAs<org.maplibre.android.style.sources.VectorSource>("openmaptiles")
                        ?.querySourceFeatures(arrayOf("poi"), null)?.any { it.id() == "73" } == true
                    roadSource = ready.style?.getSourceAs<org.maplibre.android.style.sources.VectorSource>("openmaptiles")
                        ?.querySourceFeatures(arrayOf("transportation"), null)?.any { it.id() == "91" } == true
                    val a = ready.projection.toScreenLocation(tilePoint(1280, 2688))
                    val b = ready.projection.toScreenLocation(tilePoint(2816, 2688))
                    val band = RectF(minOf(a.x, b.x), minOf(a.y, b.y) - 8,
                        maxOf(a.x, b.x), maxOf(a.y, b.y) + 8)
                    assertTrue("Packaged road pixel band must be separate from the central poi/route", band.top > p.y + 24)
                    roadBand.set(band)
                    renderedRoad = ready.queryRenderedFeatures(band, "qa-packaged-road").any { it.id() == "91" }
                    route = ready.queryRenderedFeatures(RectF(0f, 0f, 2000f, 2000f), "qa-route-line").isNotEmpty()
                } }
                sourceFeature && landmark && roadSource && renderedRoad && route
            }
            stage = "native bitmap"
            val bitmap = AtomicReference<Bitmap?>()
            instrumentation.runOnMainSync { map.get()!!.snapshot { bitmap.set(it) } }
            ui.waitUntil(8_000) { bitmap.get() != null }
            val image = requireNotNull(bitmap.get()); var pink = 0; var blue = 0; var greenRoad = 0
            for (y in 0 until image.height step 4) for (x in 0 until image.width step 4) {
                val color = image.getPixel(x, y)
                if (Color.red(color) > 210 && Color.green(color) < 55 && Color.blue(color) in 125..205) pink++
                if (Color.blue(color) > 190 && Color.red(color) < 55 && Color.green(color) in 65..150) blue++
                if (roadBand.get().contains(x.toFloat(), y.toFloat()) && Color.red(color) < 55 &&
                    Color.green(color) in 125..200 && Color.blue(color) in 35..105) greenRoad++
            }
            val evidence = File(context.filesDir, "qa-offline-corridor-evidence").apply { check(isDirectory || mkdirs()) }
            val png = File(evidence, directory.name + ".png")
            png.outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            val readProof = JSONObject()
            counts.get().forEach { (role, count) -> readProof.put(role.name, JSONObject()
                .put("nativeRequests", count.requests).put("completedLocalBodies", count.completedBodies)) }
            File(evidence, directory.name + ".json").writeText(JSONObject()
                .put("synthetic", true).put("preparation", "normal-session-fixed-responses")
                .put("localDeliveryBeforeRender", readProof).put("nativeSourceFeature73", sourceFeature)
                .put("renderedFeature73", landmark).put("renderedRoute", route)
                .put("nativeTransportationFeature91", roadSource).put("renderedTransportationFeature91", renderedRoad)
                .put("transportationGreenPixelsInSeparateBand", greenRoad)
                .put("upstreamClosedAfterReady", true).put("upstreamReadsAfterReady", fixture.upstreamReadsAfterReady.get())
                .put("upstreamCallsUnchanged", acquisitionCalls == fixture.calls.toMap())
                .put("pinkPixels", pink).put("bluePixels", blue).put("bitmap", png.name).toString())
            println("OFFLINE_NATIVE_EVIDENCE ${png.name} requests=$readProof pink=$pink blue=$blue transportationGreen=$greenRoad upstreamAfterReady=${fixture.upstreamReadsAfterReady.get()}")
            assertTrue("Packaged MVT transportation LineString 91 must paint its separate band; count=$greenRoad", greenRoad >= 20)
            assertTrue("MVT feature 73 must paint the native bitmap; count=$pink", pink >= 8)
            assertTrue("The same native bitmap must contain the local route; count=$blue", blue >= 2)
            assertEquals("No upstream reads after READY, including rejected reads", 0, fixture.upstreamReadsAfterReady.get())
            assertEquals("Rendering cannot acquire any new upstream resource", acquisitionCalls, fixture.calls.toMap())
            assertOfflineQa()
        } catch (failure: Throwable) {
            throw AssertionError("Offline stage=$stage state=${session?.state?.value?.status} fixedResponses=${fixture.calls.size} preparationFailure=${session?.preparationFailure}", failure)
        } finally {
            instrumentation.runOnMainSync {
                session?.setInUse(false)
                session?.close()
                assertFalse("Last corpus release restores system offline status", MapLibre.isConnected())
            }
            // Only this test's named root; production files and the Native SDK cache are preserved.
            directory.deleteRecursively()
        }
    }

    @Test fun failedNormalAcquisitionNeverPublishesReadyStyleOrCoverage() {
        assertOfflineQa()
        val directory = File(context.noBackupFilesDir, "qa-offline-" + UUID.randomUUID())
        val fixture = Fixture(directory, true)
        var session: OfflineCorridorSession? = null
        try {
            instrumentation.runOnMainSync {
                session = OfflineCorridorSession(context, directory) { fixture.client }
                session!!.prepare(request())
                assertTrue(session!!.download())
            }
            ui.waitUntil(20_000) { session!!.state.value?.status == OfflinePackStatus.ERROR }
            assertAcquisition(fixture, session!!, 404)
            instrumentation.runOnMainSync {
                assertNull(session!!.renderStyle(overlay))
                assertFalse(session!!.covers(OfflinePoint(center.latitude, center.longitude), 12.0))
                assertFalse(OsmMapRuntime.localOfflineResources(context).hasInstalledOwner())
                assertFalse(MapLibre.isConnected())
            }
        } finally {
            instrumentation.runOnMainSync { session?.close() }
            directory.deleteRecursively()
        }
    }
}
