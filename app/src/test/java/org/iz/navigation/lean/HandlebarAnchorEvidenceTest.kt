package org.iz.navigation.lean

import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HandlebarAnchorEvidenceTest {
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
