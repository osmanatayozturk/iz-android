package org.iz.navigation.lean

import org.iz.navigation.data.Journey
import org.iz.navigation.data.Transport
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class HandlebarStoragePolicyTest {
    @Test fun imuReportsRequireCoverageAndSessionAlignedCurveTimes() {
        val start = 2_000_000_000L
        val utc = 1_700_000_000_000L
        val input = LeanInputSession(LeanSessionToken("11111111-2222-4333-8444-555555555555", "trip", 1),
            bars, "boot", utc, start, start + 4_000_000_000L, "0".repeat(64), emptySet(), 0)
        val curve = LeanCurveResult(start + 1_000_000_000L, start + 2_000_000_000L, null, 15.0, null, null,
            utc + 1185, utc + 2185, imuSource = LeanImuSource.GNSS_CORRECTED)
        for (version in listOf("handlebar-imu-v3", HandlebarImuEstimator.VERSION)) {
            val estimate = LeanEstimate(version, bars.epoch, null, 15.0, 1000, 4000, emptySet(), listOf(curve))
            fun session(result: LeanEstimate) = listOf(LeanBackupSession(input, "COMPLETE", emptyList(), result))
            fun accepted(result: LeanEstimate) {
                assertEquals(session(result), LeanBackupCodec.decode(LeanBackupCodec.encode(session(result))))
            }
            fun rejected(result: LeanEstimate) {
                assertThrows(IllegalArgumentException::class.java) { LeanBackupCodec.validate(session(result)) }
            }
            accepted(estimate)
            accepted(estimate.copy(curves = listOf(curve.copy(startUtcMillis = null, endUtcMillis = null,
                imuSource = LeanImuSource.IMU_BRIDGED, imuIncludesBridge = true))))
            accepted(estimate.copy(validMillis = 0, rightDegrees = null, curves = emptyList()))
            rejected(estimate.copy(validMillis = 0))
            rejected(estimate.copy(curves = listOf(curve.copy(startUtcMillis = utc + 814))))
            rejected(estimate.copy(curves = listOf(curve.copy(endUtcMillis = utc + 2186))))
            rejected(estimate.copy(curves = listOf(curve.copy(startElapsedNanos = start, startUtcMillis = utc - 151))))
            rejected(estimate.copy(curves = listOf(curve.copy(endUtcMillis = Long.MAX_VALUE))))
        }
    }

    private val body = LeanCalibration("mount-1", 1L, listOf(0.0, 0.0, 9.81), listOf(0.0, 0.0, 0.0))
    private val bars = body.copy(bodyConfirmed = false, steeringAxis = listOf(0.0, 0.6, 0.8))
    private val journey = Journey(id = "trip", transport = Transport.MOTORCYCLE, startedAt = 1L)

    @Test fun handlebarRecordingRequiresOptInAndMatchingMountInTheNormalPackage() {
        val settings = LeanCaptureSettings(true, LeanMount.HANDLEBAR, bars)
        assertTrue(leanCaptureEligible(journey, settings))
        assertFalse(leanCaptureEligible(journey, settings.copy(enabled = false)))
        assertFalse(leanCaptureEligible(journey, settings.copy(mount = LeanMount.BODY)))
        assertFalse(leanCaptureEligible(journey, settings.copy(calibration = body)))
        assertFalse(leanCaptureEligible(journey, settings.copy(calibration = bars.copy(steeringAxis = listOf(0.0, 0.0, 0.0)))))
        assertTrue(leanCaptureEligible(journey, LeanCaptureSettings(true, LeanMount.BODY, body)))
    }

    @Test fun curveTimingDecisionIsExplicitInV2AndAbsentInLegacyOutput() {
        val curve = LeanCurveResult(10L, 20L, 12.0, null, null, null)
        val normal = LeanEstimate(HandlebarLeanEstimator.VERSION, bars.epoch, 12.0, null, 0L, 0L,
            emptySet(), listOf(curve))
        fun encoded(result: LeanEstimate) = JSONObject(LeanCodec.estimateJson(result))
        fun firstCurve(json: JSONObject) = json.getJSONArray("curves").getJSONObject(0)
        val current = encoded(normal)
        assertEquals(false, firstCurve(current).get("timingEstimated"))
        assertEquals(normal, LeanCodec.estimate(current.toString()))
        val estimated = normal.copy(partialReasons = setOf("HANDLEBAR_TIMING_ESTIMATED"),
            curves = listOf(curve.copy(timingEstimated = true)))
        assertEquals(true, firstCurve(encoded(estimated)).get("timingEstimated"))
        assertEquals(estimated, LeanCodec.estimate(encoded(estimated).toString()))
        firstCurve(current).remove("timingEstimated")
        assertThrows(IllegalArgumentException::class.java) { LeanCodec.estimate(current.toString()) }
        assertThrows(IllegalArgumentException::class.java) { encoded(normal.copy(partialReasons = estimated.partialReasons)) }
        assertThrows(IllegalArgumentException::class.java) { encoded(estimated.copy(partialReasons = emptySet())) }

        val legacy = normal.copy(algorithmVersion = HandlebarLeanEstimator.LEGACY_VERSION)
        val old = encoded(legacy)
        assertFalse(firstCurve(old).has("timingEstimated"))
        assertEquals(legacy, LeanCodec.estimate(old.toString()))
    }

    @Test fun legacyBodyAndVerifiedHandlebarBackupsKeepDistinctIdentity() {
        val legacy = """{"version":1,"epoch":"mount-1","createdAt":1,"gravity":[0,0,9.81],"bias":[0,0,0],"body":true}"""
        assertEquals(body, LeanCodec.calibration(legacy))
        assertEquals(1, JSONObject(LeanCodec.calibrationJson(body)).getInt("version"))
        assertEquals(bars, LeanCodec.calibration(LeanCodec.calibrationJson(bars)))
        val input = LeanInputSession(LeanSessionToken("11111111-2222-4333-8444-555555555555", "trip", 1),
            bars, "boot", 10, 20, 30, "", emptySet(), 0)
        val original = input.copy(inputHash = LeanCodec.inputHash(input, emptyList()))
        assertEquals("c0e11589074ae8b3821f71859e5bbd69e8b5d2b0a5db2098f4a542d6e470d755",
            LeanCodec.inputHash(input.copy(calibration = body), emptyList()))
        val pending = LeanBackupSession(original, "SEALED", emptyList())
        assertEquals(listOf(pending), LeanBackupCodec.decode(LeanBackupCodec.encode(listOf(pending))))
        val closedV1 = LeanEstimate("handlebar-gnss-imu-v1", bars.epoch, null, null, 0L, 0L,
            setOf("NO_VALID_COVERAGE"), emptyList())
        val closed = pending.copy(state = "COMPLETE", result = closedV1)
        assertEquals(listOf(closed), LeanBackupCodec.decode(LeanBackupCodec.encode(listOf(closed))))
        assertFalse(body.acceptsAlgorithm(closedV1.algorithmVersion))
        assertFalse(body.acceptsAlgorithm(HandlebarLeanEstimator.VERSION))
        val curve = LeanCurveResult(20L, 30L, null, 12.0, null, null, timingEstimated = true)
        val estimated = closedV1.copy(algorithmVersion = HandlebarLeanEstimator.VERSION,
            rightDegrees = 12.0, partialReasons = setOf("HANDLEBAR_TIMING_ESTIMATED"), curves = listOf(curve))
        val current = closed.copy(result = estimated)
        assertEquals(listOf(current), LeanBackupCodec.decode(LeanBackupCodec.encode(listOf(current))))
        val swapped = bars.copy(steeringAxis = bars.steeringAxis.map { -it })
        assertNotEquals(original.inputHash, LeanCodec.inputHash(input.copy(calibration = swapped), emptyList()))
    }
}
