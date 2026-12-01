package org.iz.navigation.lean

import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HandlebarTransverseIntervalAcceptanceTest {
    @Test
    fun asynchronousTransverseOscillationPreservesEachTurnButPersistentErrorStillRejectsIt() {
        for (direction in listOf(-1, 1)) {
            val (session, raw) = handlebarImuTurnFixture(direction = direction, missing = emptySet(),
                peakDegreesOverAnchor = 0.0, uncertaintyNanos = 1_000_000.0, sensorOffsetNanos = 7_000_000L)
            fun withTransverseDisturbance(delta: (Double) -> Double): LeanEstimate {
                val samples = raw.asSequence().map { row ->
                    if (row is LeanImuRecord && row.kind == LeanSensorKind.GYROSCOPE) {
                        val seconds = (row.elapsedNanos - session.startedAtElapsedNanos) / 1e9
                        row.copy(y = row.y + delta(seconds))
                    } else row
                }
                return HandlebarImuEstimator().estimate(session, samples) {}
            }

            val supported = withTransverseDisturbance { 0.10 * sin(2 * PI * 7 * it) }
            val curve = supported.curves.single()
            val peak = if (direction < 0) curve.leftDegrees else curve.rightDegrees
            val opposite = if (direction < 0) curve.rightDegrees else curve.leftDegrees
            assertEquals(20.0, requireNotNull(peak), 0.1)
            assertNull(opposite)
            assertEquals(LeanImuSource.GNSS_CORRECTED, curve.imuSource)
            assertFalse(curve.imuIncludesBridge)
            assertTrue(supported.validMillis >= 7_000L)

            val rejected = withTransverseDisturbance { 0.10 }
            assertEquals(0L, rejected.validMillis)
            assertTrue(rejected.curves.isEmpty())
        }
    }
}
