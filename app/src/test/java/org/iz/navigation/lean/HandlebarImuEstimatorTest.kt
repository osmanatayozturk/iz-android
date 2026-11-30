package org.iz.navigation.lean

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt

class HandlebarImuEstimatorTest {
    @Test fun correctedBridgeCorrectedMakesOneCurveWithASignedSensorPeak() {
        for (direction in listOf(-1, 1)) {
            val (session, raw) = if (direction == 1) handlebarImuBridgedTurn()
                else handlebarImuTurnFixture(direction = direction)
            val result = estimate(session, raw)
            val curve = result.curves.single()
            assertEquals(HandlebarImuEstimator.VERSION, result.algorithmVersion)
            assertEquals(LeanImuSource.IMU_BRIDGED, curve.imuSource)
            assertTrue(curve.imuIncludesBridge)
            assertEquals(27.0, requireNotNull(if (direction > 0) curve.rightDegrees else curve.leftDegrees), 1.0)
            assertEquals(session.startedAtElapsedNanos, curve.startElapsedNanos)
            assertEquals(requireNotNull(session.endedAtElapsedNanos), curve.endElapsedNanos)
            assertNull(curve.latitude)
            assertNull(curve.longitude)
            assertNull(curve.startUtcMillis)
            assertNull(curve.endUtcMillis)
            assertMeasuredTimesAndDurationBounds(session, raw, result)
        }
    }

    @Test fun asynchronousGyroCanUseNearbyMeasuredGpsWhenBothTimesAreReliable() {
        val (session, raw) = handlebarImuTurnFixture(missing = emptySet(), peakDegreesOverAnchor = 0.0,
            uncertaintyNanos = 1_000_000.0, sensorOffsetNanos = 8_000_000L)
        val result = estimate(session, raw)
        val curve = result.curves.single()
        val fixes = raw.filterIsInstance<LeanGnssRecord>()
        assertTrue(fixes.none { it.elapsedNanos == curve.startElapsedNanos || it.elapsedNanos == curve.endElapsedNanos })
        val actual = fixes.first()
        assertEquals(LeanImuSource.GNSS_CORRECTED, curve.imuSource)
        assertFalse(curve.imuIncludesBridge)
        assertEquals(20.0, requireNotNull(curve.rightDegrees), 0.0)
        assertEquals(actual.latitude, requireNotNull(curve.latitude), 0.0)
        assertEquals(actual.longitude, requireNotNull(curve.longitude), 0.0)
        assertEquals(actual.utcMillis, requireNotNull(curve.startUtcMillis))
        assertEquals(fixes.last().utcMillis, requireNotNull(curve.endUtcMillis))
        assertMeasuredTimesAndDurationBounds(session, raw, result)

        val uncertain = raw.map { if (it is LeanGnssRecord) it.copy(elapsedUncertaintyNanos = 60_000_000.0) else it }
        val unlocated = estimate(session, uncertain).curves.single()
        assertEquals(LeanImuSource.GNSS_CORRECTED, unlocated.imuSource)
        assertEquals(curve.rightDegrees, unlocated.rightDegrees)
        assertNull(unlocated.startUtcMillis)
        assertNull(unlocated.endUtcMillis)
        assertNull(unlocated.latitude)
        assertNull(unlocated.longitude)

        val imprecise = raw.map { if (it is LeanGnssRecord) it.copy(accuracyMeters = 4.0) else it }
        val noPeakPosition = estimate(session, imprecise).curves.single()
        assertNotNull(noPeakPosition.startUtcMillis)
        assertNotNull(noPeakPosition.endUtcMillis)
        assertNull(noPeakPosition.latitude)
        assertNull(noPeakPosition.longitude)

        val (_, interiorPulse) = handlebarImuTurnFixture(missing = emptySet(), peakDegreesOverAnchor = 2.0,
            uncertaintyNanos = 1_000_000.0, sensorOffsetNanos = 8_000_000L, pulseSeconds = 1.0)
        val interiorPeak = estimate(session, interiorPulse).curves.single()
        assertTrue(requireNotNull(interiorPeak.rightDegrees) > requireNotNull(curve.rightDegrees))
        assertNotNull(interiorPeak.startUtcMillis)
        assertNotNull(interiorPeak.endUtcMillis)
        assertNull(interiorPeak.latitude)
        assertNull(interiorPeak.longitude)
    }

    @Test fun aCorrectedPeakCanBelongToASingleMixedCurve() {
        val (session, raw) = handlebarImuTurnFixture(peakDegreesOverAnchor = 0.0, uncertaintyNanos = 1_000_000.0)
        val curve = estimate(session, raw).curves.single()
        assertEquals(LeanImuSource.GNSS_CORRECTED, curve.imuSource)
        assertTrue(curve.imuIncludesBridge)
        assertNotNull(curve.startUtcMillis)
        assertNotNull(curve.endUtcMillis)
        assertNotNull(curve.latitude)
    }

    @Test fun aWiderGapOrMissingRightAnchorDoesNotCreateABridge() {
        val (session, raw) = handlebarImuBridgedTurn()
        val start = session.startedAtElapsedNanos
        val tooLong = estimate(session, raw.filterNot { it is LeanGnssRecord && it.elapsedNanos == start + 4 * SECOND })
        assertNoBridge(tooLong, "GPS_GAP")
        assertFalse(tooLong.curves.any { it.startElapsedNanos < start + 2 * SECOND && it.endElapsedNanos > start + 5 * SECOND })
        val noRight = estimate(session, raw.filterNot { it is LeanGnssRecord && it.elapsedNanos > start + 2 * SECOND })
        assertNoBridge(noRight, "NO_ANCHOR")
        assertTrue(noRight.curves.all { it.endElapsedNanos <= start + 2 * SECOND })
    }

    @Test fun sensorBreaksSteeringAndMountShiftVetoAnOtherwiseGoodBridge() {
        val (session, raw) = handlebarImuBridgedTurn()
        val center = session.startedAtElapsedNanos + 3 * SECOND
        for ((sensor, reason) in listOf(
            LeanSensorKind.GYROSCOPE to "GYRO_GAP",
            LeanSensorKind.ACCELEROMETER to "ACCEL_GAP",
        )) {
            val broken = raw.filterNot { it is LeanImuRecord && it.kind == sensor && it.elapsedNanos == center }
            assertNoBridge(estimate(session, broken), reason)
        }
        val shifted = raw.map { row ->
            if (row is LeanImuRecord && row.kind == LeanSensorKind.ACCELEROMETER && row.elapsedNanos == center)
                row.copy(x = .40 * row.z, z = sqrt(.84) * row.z) else row
        }
        assertNoBridge(estimate(session, shifted), "MOUNT_SHIFT")
        val steering = raw.map { row ->
            if (row is LeanImuRecord && row.kind == LeanSensorKind.GYROSCOPE && row.elapsedNanos == center)
                row.copy(x = row.x - .42 * .30, z = row.z + sqrt(1 - .42 * .42) * .30) else row
        }
        assertNoBridge(estimate(session, steering), "STEERING_AMBIGUOUS")
    }

    @Test fun missingWitnessCannotAnchorAndMockOrChangedSourceCannotBeBridged() {
        val (session, raw) = handlebarImuBridgedTurn()
        val withoutWitness = raw.map { if (it is LeanGnssRecord) it.copy(singleFixReceivedElapsedNanos = null) else it }
        val missingWitness = estimate(session, withoutWitness)
        assertNoBridge(missingWitness, "GPS_GAP")
        assertTrue(missingWitness.curves.isEmpty())

        val (_, continuousGps) = handlebarImuTurnFixture(missing = emptySet())
        val middle = continuousGps.filterIsInstance<LeanGnssRecord>().single {
            it.elapsedNanos == session.startedAtElapsedNanos + 3 * SECOND
        }
        for (veto in listOf(listOf(middle.copy(mock = true)), listOf(middle.copy(provider = "fused")),
            listOf(middle, middle.copy(mock = true)))) {
            val records = (raw + veto).sortedBy { it.elapsedNanos }
            val result = estimate(session, records)
            assertNoBridge(result, "MOTION_UNSUPPORTED")
            assertTrue(result.imuRejectMillis.getValue("MOTION_UNSUPPORTED") >= 2_000)
        }
    }

    @Test fun incompatibleAnchorsAndAnUnobservableCalibrationDoNotProduceABridgedPeak() {
        val (session, raw) = handlebarImuBridgedTurn()
        val (_, opposite) = handlebarImuTurnFixture(direction = -1)
        val boundary = session.startedAtElapsedNanos + 4 * SECOND
        val mismatched = raw.filter { it.elapsedNanos < boundary } + opposite.filter { it.elapsedNanos >= boundary }
        assertNoBridge(estimate(session, mismatched), "ANCHORS_DISAGREE")
        val calibration = session.calibration.copy(steeringAxis = listOf(0.0, 0.0, 1.0))
        val unresolved = estimate(session.copy(calibration = calibration), raw)
        assertNoBridge(unresolved, "STEERING_AMBIGUOUS")
        assertTrue(unresolved.curves.isEmpty())
        assertNull(unresolved.leftDegrees)
        assertNull(unresolved.rightDegrees)
    }

    @Test fun straightMotionAndBodyCalibrationDoNotProduceTurnPeaks() {
        val (session, straight) = handlebarImuTurnFixture(direction = 0, missing = emptySet())
        val result = estimate(session, straight)
        assertTrue(result.validMillis > 0L)
        assertTrue(result.curves.isEmpty())
        val body = estimate(session.copy(calibration = session.calibration.copy(bodyConfirmed = true)), straight)
        assertEquals(0L, body.validMillis)
        assertTrue(body.curves.isEmpty())
    }

    private fun estimate(session: LeanInputSession, records: List<LeanRecord>) =
        HandlebarImuEstimator().estimate(session, records.asSequence()) {}

    private fun assertNoBridge(result: LeanEstimate, reason: String) {
        assertFalse(result.curves.any { it.imuIncludesBridge })
        assertTrue("$reason in ${result.imuRejectMillis}", (result.imuRejectMillis[reason] ?: 0L) > 0L)
    }

    private fun assertMeasuredTimesAndDurationBounds(session: LeanInputSession, raw: List<LeanRecord>, result: LeanEstimate) {
        val gyroTimes = raw.filterIsInstance<LeanImuRecord>().filter { it.kind == LeanSensorKind.GYROSCOPE }
            .map { it.elapsedNanos }.toSet()
        assertTrue(result.curves.all { it.startElapsedNanos in gyroTimes && it.endElapsedNanos in gyroTimes })
        assertEquals((requireNotNull(session.endedAtElapsedNanos) - session.startedAtElapsedNanos) / 1_000_000L,
            result.observedMillis)
        assertTrue(result.validMillis + result.imuRejectMillis.values.sum() <= result.observedMillis)
        assertEquals(result.curves.mapNotNull { it.leftDegrees }.maxOrNull(), result.leftDegrees)
        assertEquals(result.curves.mapNotNull { it.rightDegrees }.maxOrNull(), result.rightDegrees)
    }

    private companion object { const val SECOND = 1_000_000_000L }
}
