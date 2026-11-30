package org.iz.navigation.lean

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.tan

/** Fixed analytic motion. This fixture contains no Vincke rows or values fitted to that lap. */
class HandlebarReplayAcceptanceTest {
    @Test
    fun identicalCompleteTurnsPreserveDirectionAndBoundTheSyntheticPeakError() {
        val comparison = replay("complete", Scenario())
        for ((name, report) in comparison) {
            assertEquals("$name observed session", DURATION * 1_000L, report.observedMillis)
            assertTrue("$name must produce coverage", report.validMillis > 0)
            assertEquals("$name must keep the two supported turns", 2, report.curves.size)
            assertEquals("$name left peak", 19.0, requireNotNull(report.leftDegrees), 5.0)
            assertEquals("$name right peak", 23.0, requireNotNull(report.rightDegrees), 5.0)
        }
    }

    @Test
    fun missingTimeAndGpsOrImuGapsCannotCreateUnsupportedCoverage() {
        val missingTime = replay("no-android-time-or-callback", Scenario(withTimeUncertainty = false))
        for ((name, report) in missingTime) {
            assertEquals("$name missing time with no receipt", 0L, report.validMillis)
            assertNull(report.leftDegrees)
            assertNull(report.rightDegrees)
        }

        val short = replay("gps-fix-gap-2s", Scenario(gpsSkip = 9..9))
        assertTrue(short.getValue("v2").gnssDiagnostics?.issues.orEmpty().any {
            it.code == LeanGnssIssueCode.GNSS_DATA_GAP.name && it.durationNanos == 2 * SECOND
        })
        val bridge = short.getValue("v3").curves.single {
            it.imuIncludesBridge || it.imuSource == LeanImuSource.IMU_BRIDGED
        }
        assertTrue("The reconstructed turn covers the entire two-second gap",
            bridge.startElapsedNanos <= START + 8 * SECOND && bridge.endElapsedNanos >= START + 10 * SECOND)
        assertEquals(19.0, requireNotNull(bridge.leftDegrees), 5.0)
        assertNull(bridge.rightDegrees)

        val long = replay("gps-fix-gap-7s", Scenario(gpsSkip = 7..12))
        for ((name, report) in long) {
            assertFalse("$name bridged the entire long GPS outage", report.spans(7.0, 12.0))
        }

        val imu = replay("imu-both-streams-gap", Scenario(imuSkip = 850..999))
        for ((name, report) in imu) {
            assertFalse("$name bridged the entire IMU outage", report.spans(8.5, 10.0))
        }
    }

    @Test
    fun straightAndSteeringDisturbanceDoNotProduceFalseTurns() {
        for ((label, scenario) in listOf(
            "straight" to Scenario(straight = true),
            "straight-with-steering-disturbance" to Scenario(straight = true, steeringDisturbance = true),
        )) {
            for ((name, report) in replay(label, scenario)) {
                assertTrue("$name $label has no supported curve", report.curves.isEmpty())
                assertNull(report.leftDegrees)
                assertNull(report.rightDegrees)
            }
        }
    }

    private fun replay(label: String, scenario: Scenario): Map<String, LeanEstimate> {
        val rows = scenario.rows()
        val input = LeanInputSession(
            LeanSessionToken("qa-synthetic-ride", "qa-journey", 1),
            LeanCalibration("qa-synthetic-calibration", UTC, listOf(0.0, 0.0, GRAVITY),
                listOf(0.0, 0.0, 0.02), bodyConfirmed = false,
                steeringAxis = listOf(-0.4, 0.0, 0.916515138991168)),
            "qa-synthetic-boot", UTC, START, START + DURATION * SECOND, "0".repeat(64), emptySet(), 0,
        )
        return linkedMapOf("v2" to HandlebarLeanEstimator(), "v3" to HandlebarImuEstimator()).mapValues { (name, estimator) ->
            estimator.estimate(input, rows.asSequence()) {}.also { report ->
                println("HANDLEBAR_REPLAY $label $name curves=${report.curves.size} " +
                    "valid_ms=${report.validMillis} observed_ms=${report.observedMillis} " +
                    "left=${report.leftDegrees} right=${report.rightDegrees} " +
                    "sources=${report.curves.groupingBy { it.imuSource }.eachCount()} " +
                    "intervals=${report.curves.map { (it.startElapsedNanos - START) / 1_000_000L to (it.endElapsedNanos - START) / 1_000_000L }} " +
                    "reasons=${report.partialReasons.sorted()}")
            }
        }
    }

    private fun LeanEstimate.spans(startSeconds: Double, endSeconds: Double): Boolean = curves.any {
        it.startElapsedNanos < START + (startSeconds * SECOND).toLong() &&
            it.endElapsedNanos > START + (endSeconds * SECOND).toLong()
    }

    private data class Scenario(
        val withTimeUncertainty: Boolean = true,
        val gpsSkip: IntRange = IntRange.EMPTY,
        val imuSkip: IntRange = IntRange.EMPTY,
        val straight: Boolean = false,
        val steeringDisturbance: Boolean = false,
    ) {
        fun rows(): List<LeanRecord> = buildList {
            var north = 0.0
            var east = 0.0
            var heading = 0.0
            for (tick in 0..DURATION * HZ) {
                val t = tick.toDouble() / HZ
                val bank = bankAt(t)
                val yaw = GRAVITY * tan(bank) / SPEED
                val measured = START + tick * (SECOND / HZ)
                if (tick % HZ == 0 && tick / HZ !in gpsSkip) {
                    add(LeanGnssRecord(measured, UTC + tick * 1_000L / HZ,
                        Math.toDegrees(north / RADIUS), Math.toDegrees(east / RADIUS), 1.0,
                        SPEED, (Math.toDegrees(heading) % 360.0 + 360.0) % 360.0, 0.2, 1.0,
                        if (withTimeUncertainty) 1_000_000.0 else null, false, "gps"))
                }
                if (tick !in imuSkip) {
                    val rollRate = (bankAt(t + 0.005) - bankAt(t - 0.005)) / 0.01
                    val steeringRate = if (steeringDisturbance && t in 5.0..15.0) 0.5 * sin(t * PI) else 0.0
                    add(LeanImuRecord(LeanSensorKind.ACCELEROMETER, tick.toLong(), measured,
                        0.0, 0.0, hypot(GRAVITY, SPEED * yaw), 3))
                    add(LeanImuRecord(LeanSensorKind.GYROSCOPE, tick.toLong(), measured,
                        rollRate - 0.4 * steeringRate, -yaw * sin(bank),
                        0.02 - yaw * cos(bank) + 0.916515138991168 * steeringRate, 3))
                }
                north += SPEED / HZ * cos(heading + yaw / HZ / 2)
                east += SPEED / HZ * sin(heading + yaw / HZ / 2)
                heading += yaw / HZ
            }
        }

        private fun bankAt(t: Double): Double {
            if (straight) return 0.0
            fun envelope(window: Double): Double = when {
                window < 0.0 || window > 10.0 -> 0.0
                window < 2.0 -> (1.0 - cos(window * PI / 2)) / 2
                window > 8.0 -> (1.0 - cos((10.0 - window) * PI / 2)) / 2
                else -> 1.0
            }
            return Math.toRadians(-19 * envelope(t - 4) + 23 * envelope(t - 20))
        }
    }

    private companion object {
        const val SECOND = 1_000_000_000L
        const val HZ = 100
        const val DURATION = 36
        const val START = 20 * SECOND
        const val UTC = 1_740_000_000_000L
        const val GRAVITY = 9.80665
        const val SPEED = 12.0
        const val RADIUS = 6_371_000.0
    }
}
