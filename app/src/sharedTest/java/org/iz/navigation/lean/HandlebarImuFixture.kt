package org.iz.navigation.lean

import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/** Synthetic ride, with a peak at t=3 s inside the [2,4] s GNSS gap. */
internal fun handlebarImuBridgedTurn(): Pair<LeanInputSession, List<LeanRecord>> = handlebarImuTurnFixture()

internal fun handlebarImuTurnFixture(
    direction: Int = 1,
    missing: Set<Int> = setOf(3),
    peakDegreesOverAnchor: Double = 7.0,
    uncertaintyNanos: Double? = null,
    sensorOffsetNanos: Long = 0L,
    pulseSeconds: Double = 2.0,
): Pair<LeanInputSession, List<LeanRecord>> {
    val second = 1_000_000_000L
    val start = 10L * second
    val utc = 1_700_000_000_000L
    val gravity = 9.80665
    val speed = 12.0
    val initialBank = atan(speed * .30 / gravity)
    val bump = Math.toRadians(peakDegreesOverAnchor)
    val calibration = LeanCalibration("synthetic-imu", utc, listOf(0.0, 0.0, gravity),
        listOf(0.0, 0.0, .02), bodyConfirmed = false, steeringAxis = listOf(-.42, 0.0, sqrt(1 - .42 * .42)))
    val session = LeanInputSession(LeanSessionToken("imu-session", "imu-ride", 1L), calibration, "synthetic",
        utc, start, start + 8 * second, "a".repeat(64), emptySet(), 0L)

    val pulse = 2.0..(2.0 + pulseSeconds)
    val angularFrequency = 2 * PI / pulseSeconds
    fun bankAt(t: Double): Double {
        val extra = if (t in pulse) bump * (1 - cos(angularFrequency * (t - 2.0))) / 2 else 0.0
        return direction * (initialBank + extra)
    }
    fun yawAt(t: Double) = gravity * tan(bankAt(t)) / speed

    val records = buildList<LeanRecord> {
        var east = 0.0
        var north = 0.0
        var course = Math.toRadians(350.0)
        for (i in 0..400) {
            val time = start + i * second / 50
            val t = i / 50.0
            val sensorTime = time + sensorOffsetNanos
            if (sensorTime <= start + 8 * second) {
                val sensorT = t + sensorOffsetNanos / 1e9
                val bank = bankAt(sensorT)
                val yaw = yawAt(sensorT)
                val rate = if (sensorT in pulse)
                    direction * bump * angularFrequency / 2 * sin(angularFrequency * (sensorT - 2.0)) else 0.0
                add(LeanImuRecord(LeanSensorKind.ACCELEROMETER, i.toLong(), sensorTime, 0.0, 0.0,
                    hypot(gravity, speed * yaw), 3))
                add(LeanImuRecord(LeanSensorKind.GYROSCOPE, i.toLong(), sensorTime,
                    rate, -yaw * sin(bank), .02 - yaw * cos(bank), 3))
            }
            if (i % 50 == 0 && i / 50 !in missing) {
                add(LeanGnssRecord(time, utc + i * 20L, Math.toDegrees(north / 6_371_000.0),
                    Math.toDegrees(east / 6_371_000.0), 1.0, speed, (Math.toDegrees(course) % 360 + 360) % 360,
                    .20, 1.0, uncertaintyNanos, false, "gps",
                    singleFixReceivedElapsedNanos = time + 50_000_000L))
            }
            val yawMid = yawAt(t + .01)
            val courseMid = course + yawMid * .01
            north += speed * .02 * cos(courseMid)
            east += speed * .02 * sin(courseMid)
            course += yawMid * .02
        }
    }.sortedBy { it.elapsedNanos }
    return session to records
}
