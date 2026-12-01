package org.iz.navigation.lean

import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HandlebarAnchorEvidenceTest {
    @Test fun aShockBetweenGyroSamplesIsNotLostWhenAveragingTheAccelerometer() {
        val (session, raw) = handlebarImuTurnFixture(missing = emptySet(), peakDegreesOverAnchor = 0.0)
        val doubled = raw.flatMap { row ->
            if (row is LeanImuRecord && row.kind == LeanSensorKind.ACCELEROMETER) {
                val extraLoad = if (row.sequence % 50 == 20L) 4.5 else 0.0
                listOf(row.copy(sequence = row.sequence * 2), row.copy(sequence = row.sequence * 2 + 1,
                    elapsedNanos = row.elapsedNanos + 10_000_000, z = row.z + extraLoad))
            } else listOf(row)
        }.sortedBy { it.elapsedNanos }
        assertEquals(0L, HandlebarImuEstimator().estimate(session, doubled.asSequence()) {}.validMillis)
    }

    @Test fun largeOpposingTransverseImpulsesVetoTheIntervalDespiteZeroMean() {
        val (session, raw) = handlebarImuTurnFixture(missing = emptySet(), peakDegreesOverAnchor = 0.0)
        val disturbed = raw.asSequence().map { row ->
            if (row is LeanImuRecord && row.kind == LeanSensorKind.GYROSCOPE) {
                val t = (row.elapsedNanos - session.startedAtElapsedNanos) / 1e9
                row.copy(y = row.y + 1.0 * sin(2 * PI * 10 * t))
            } else row
        }
        assertTrue(HandlebarImuEstimator().estimate(session, disturbed) {}.curves.isEmpty())
    }

    @Test fun wheelFrequencyLoadDoesNotEraseASteadyTurnButSustainedLoadDisagreementDoes() {
        val (session, raw) = handlebarImuTurnFixture(missing = emptySet(), peakDegreesOverAnchor = 0.0,
            uncertaintyNanos = 1_000_000.0)
        fun estimate(load: (Double) -> Double): LeanEstimate {
            val rows = raw.asSequence().map { row ->
                if (row is LeanImuRecord && row.kind == LeanSensorKind.ACCELEROMETER) {
                    val t = (row.elapsedNanos - session.startedAtElapsedNanos) / 1e9
                    row.copy(z = row.z + load(t))
                } else row
            }
            return HandlebarImuEstimator().estimate(session, rows) {}
        }
        val reference = requireNotNull(estimate { 0.0 }.rightDegrees)
        val oscillating = estimate { t -> 1.5 * sin(2 * PI * 10 * t) }
        assertEquals(reference, requireNotNull(oscillating.rightDegrees), 0.1)
        assertTrue(estimate { 1.5 }.curves.isEmpty())
    }
}
