package org.iz.navigation.lean

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class HandlebarImuCodecTest {
    private val curve = LeanCurveResult(1_000_000_000, 2_000_000_000, 18.5, null, null, null,
        imuSource = LeanImuSource.IMU_BRIDGED)
    private val result = LeanEstimate(HandlebarImuEstimator.VERSION, "profile", 18.5, null, 1000, 1600,
        emptySet(), listOf(curve), imuRejectMillis = mapOf("GYRO_GAP" to 600L))

    @Test fun bridgeKeepsItsSourceWithoutCoordinatesAndWithRejectionDuration() {
        val payload = LeanCodec.estimateJson(result)
        val previous = result.copy(algorithmVersion = "handlebar-imu-v3")
        assertEquals(previous, LeanCodec.estimate(LeanCodec.estimateJson(previous)))
        assertEquals(2, JSONObject(payload).getInt("version"))
        assertEquals(result, LeanCodec.estimate(payload))
        val mixed = result.copy(curves = listOf(curve.copy(imuSource = LeanImuSource.GNSS_CORRECTED,
            latitude = 1.0, longitude = 2.0, startUtcMillis = 1000, endUtcMillis = 2000, imuIncludesBridge = true)))
        assertEquals(mixed, LeanCodec.estimate(LeanCodec.estimateJson(mixed)))
        val frame = LeanCalibration("profile", 1000, listOf(0.0, 0.0, 9.8), listOf(0.0, 0.0, 0.0))
        assertFalse(frame.acceptsAlgorithm(HandlebarImuEstimator.VERSION))
        assertTrue(frame.copy(bodyConfirmed = false).acceptsAlgorithm(HandlebarImuEstimator.VERSION))
    }

    @Test fun missingSourceUnrecognizedSourceFalseLocationAndInconsistentPeakAreRejected() {
        fun invalid(mutate: (JSONObject) -> Unit) {
            val payload = JSONObject(LeanCodec.estimateJson(result))
            mutate(payload)
            assertThrows(Exception::class.java) { LeanCodec.estimate(payload.toString()) }
        }
        invalid { it.getJSONArray("curves").getJSONObject(0).remove("imuSource") }
        invalid { it.getJSONArray("curves").getJSONObject(0).put("imuIncludesBridge", false) }
        invalid { it.getJSONArray("curves").getJSONObject(0).put("imuSource", "UNKNOWN") }
        invalid { it.getJSONArray("curves").getJSONObject(0).put("lat", 0).put("lon", 0) }
        invalid { it.put("left", 42.0) }
        invalid { it.remove("imuRejectMillis") }
        invalid { it.getJSONObject("imuRejectMillis").put("GYRO_GAP", -1) }
    }

    @Test fun v2TimingAndV1PayloadKeepTheirOriginalContract() {
        val v2 = result.copy(algorithmVersion = HandlebarLeanEstimator.VERSION,
            curves = listOf(curve.copy(imuSource = null, imuIncludesBridge = false, timingEstimated = true)),
            partialReasons = setOf("HANDLEBAR_TIMING_ESTIMATED"), imuRejectMillis = emptyMap())
        val encoded = JSONObject(LeanCodec.estimateJson(v2))
        assertEquals(v2, LeanCodec.estimate(encoded.toString()))
        encoded.getJSONArray("curves").getJSONObject(0).remove("timingEstimated")
        assertThrows(Exception::class.java) { LeanCodec.estimate(encoded.toString()) }
        val v1 = v2.copy(algorithmVersion = HandlebarLeanEstimator.LEGACY_VERSION,
            curves = listOf(curve.copy(imuSource = null, imuIncludesBridge = false)), partialReasons = emptySet())
        assertEquals(v1, LeanCodec.estimate(LeanCodec.estimateJson(v1)))
    }
}
