package org.iz.navigation.lean

import java.util.PriorityQueue
import org.iz.navigation.lean.LeanGnssIssueCode.*
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.round
import kotlin.math.sin
import kotlin.math.sqrt

/** Experimental post-ride estimator. The parked calibration and the road model must agree. */
internal class HandlebarImuEstimator : LeanEstimator {
    override fun estimate(session: LeanInputSession, records: Sequence<LeanRecord>, checkAllowed: () -> Unit): LeanEstimate {
        checkAllowed()
        val report = Report(session)
        val end = session.endedAtElapsedNanos
        if (end == null || session.startedAtElapsedNanos < 0 || end < session.startedAtElapsedNanos ||
            end - session.startedAtElapsedNanos > DAY_NANOS || session.startedAtUtc <= 0 ||
            session.startedAtUtc > Long.MAX_VALUE - (end - session.startedAtElapsedNanos) / MS)
            return report.discard(Reject.NO_ANCHOR)
        val frame = Frame.from(session.calibration) ?: return report.discard(
            if (session.calibration.bodyConfirmed) Reject.MOTION_UNSUPPORTED else Reject.STEERING_AMBIGUOUS,
        )
        val input = OrderedInput(frame, session, report)
        val pending = PriorityQueue(compareBy<LeanRecord> { it.elapsedNanos }
            .thenBy { if (it is LeanGnssRecord) 1 else 0 })
        fun drain(through: Long) {
            while (pending.peek()?.elapsedNanos?.let { it <= through } == true) {
                val item = pending.remove()
                if (item is LeanGnssRecord && pending.peek()?.elapsedNanos == item.elapsedNanos) {
                    var unsafe = item.mock
                    var count = 1L
                    while (pending.peek()?.elapsedNanos == item.elapsedNanos) {
                        val duplicate = pending.remove() as LeanGnssRecord
                        count++
                        unsafe = unsafe || duplicate.mock || duplicate.provider != item.provider
                    }
                    input.duplicateFix(item, unsafe, count)
                } else input.accept(item)
            }
        }
        var newest = session.startedAtElapsedNanos
        var releasedThrough = newest - 1
        for ((index, item) in records.withIndex()) {
            if (index % 128 == 0) checkAllowed()
            if (index >= MAX_TOTAL_RECORDS) return report.discard(Reject.MOTION_UNSUPPORTED)
            val time = item.elapsedNanos
            if (time !in session.startedAtElapsedNanos..end) continue
            if (time <= releasedThrough) return report.discard(Reject.MOTION_UNSUPPORTED)
            newest = maxOf(newest, time)
            releasedThrough = maxOf(releasedThrough, newest - REORDER_NANOS)
            drain(releasedThrough)
            if (pending.size == MAX_BUFFERED_RECORDS) return report.discard(Reject.MOTION_UNSUPPORTED)
            pending.add(item)
        }
        checkAllowed()
        drain(end)
        input.finish(end)
        checkAllowed()
        return report.finish()
    }

    private enum class Reject {
        GYRO_GAP, ACCEL_GAP, STEERING_AMBIGUOUS, MOUNT_SHIFT, NO_ANCHOR, ANCHORS_DISAGREE, GPS_GAP, MOTION_UNSUPPORTED,
    }

    private data class Frame(val up: LeanVector, val forward: LeanVector, val right: LeanVector,
                             val steerForward: Double, val steerUp: Double, val bias: LeanVector) {
        companion object {
            fun from(reference: LeanCalibration): Frame? {
                if (reference.bodyConfirmed || reference.epoch.isBlank() || reference.createdAt <= 0L) return null
                val gravity = reference.uprightGravity.vector() ?: return null
                val bias = reference.gyroBias.vector() ?: return null
                val axis = reference.steeringAxis.vector() ?: return null
                if (gravity.norm() !in 8.8..10.8 || bias.norm() > .10 || axis.dot(axis) !in .98..1.02) return null
                val up = gravity.unit() ?: return null
                val unitAxis = axis.unit() ?: return null
                val uprightAxis = unitAxis * (if (unitAxis.dot(up) >= 0.0) 1.0 else -1.0)
                val steerUp = uprightAxis.dot(up)
                // An upright steering axis has no observable forward axis. In
                // normal rake geometry its upward direction slants rearward.
                if (steerUp !in cos(Math.toRadians(45.0))..cos(Math.toRadians(12.0))) return null
                val forward = ((up * steerUp) - uprightAxis).unit() ?: return null
                val right = forward.cross(up).unit() ?: return null
                return Frame(up, forward, right, uprightAxis.dot(forward), steerUp, bias)
            }
        }
    }

    private data class Anchor(val first: LeanGnssRecord, val last: LeanGnssRecord, val bank: Double,
                              val yaw: Double, val utcTrusted: Boolean)
    private data class Sample(val time: Long, val gyro: LeanVector, val force: LeanVector,
                              val intervalTransverse: Double? = null)
    private data class Motion(val rollRate: Double, val steerRate: Double)
    private data class Failure(val from: Long, val until: Long, val reason: Reject)

    private class OrderedInput(private val frame: Frame, private val session: LeanInputSession, private val report: Report) {
        private val gyro = ArrayDeque<LeanImuRecord>()
        private val accel = ArrayDeque<LeanImuRecord>()
        private val failures = ArrayDeque<Failure>()
        private var lastFix: LeanGnssRecord? = null
        private var left: Anchor? = null
        private var pending: Anchor? = null

        fun accept(item: LeanRecord) {
            val retainFrom = item.elapsedNanos - RETAIN_NANOS
            if (retainFrom > report.cursor) {
                pending?.let(::emitAnchor)
                skip(retainFrom, if (pending == null) Reject.NO_ANCHOR else Reject.GPS_GAP)
            }
            when (item) {
                is LeanImuRecord -> {
                    val stream = if (item.kind == LeanSensorKind.GYROSCOPE) gyro else accel
                    while (stream.isNotEmpty() && stream.first().elapsedNanos < retainFrom - MAX_IMU_STEP) stream.removeFirst()
                    if (stream.size == MAX_BUFFERED_RECORDS) stream.removeFirst()
                    stream.addLast(item)
                }
                is LeanGnssRecord -> {
                    val first = lastFix
                    lastFix = item
                    if (first == null) return
                    if (first.mock || item.mock || first.provider != item.provider) {
                        report.gnss.pair(if (first.mock || item.mock) GNSS_MOCK_FIX else GNSS_SOURCE_CHANGED,
                            item.elapsedNanos - first.elapsedNanos)
                        mark(first.elapsedNanos, item.elapsedNanos, Reject.MOTION_UNSUPPORTED)
                        return
                    }
                    if (item.elapsedNanos - first.elapsedNanos !in MIN_FIX_STEP..MAX_ANCHOR_STEP) {
                        report.gnss.pair(if (item.elapsedNanos - first.elapsedNanos < MIN_FIX_STEP)
                            GNSS_RATE_UNSUITABLE else GNSS_DATA_GAP, item.elapsedNanos - first.elapsedNanos)
                        mark(first.elapsedNanos, item.elapsedNanos, Reject.GPS_GAP)
                        return
                    }
                    try {
                        useAnchor(anchor(first, item))
                    } catch (failure: WindowRejected) {
                        mark(first.elapsedNanos, item.elapsedNanos, failure.reason)
                    }
                }
            }
        }

        fun duplicateFix(fix: LeanGnssRecord, unsafe: Boolean, count: Long) {
            report.gnss.fix(GNSS_DUPLICATE_TIME, count)
            val previous = lastFix
            val veto = unsafe || previous?.mock == true || previous != null && previous.provider != fix.provider
            mark(previous?.elapsedNanos ?: (fix.elapsedNanos - 1), fix.elapsedNanos,
                if (veto) Reject.MOTION_UNSUPPORTED else Reject.GPS_GAP)
            lastFix = null
        }

        fun finish(end: Long) {
            pending?.let(::emitAnchor)
            skip(end, Reject.NO_ANCHOR)
        }

        private fun mark(from: Long, until: Long, reason: Reject) {
            val start = maxOf(report.cursor, from)
            if (until <= start) return
            val previous = failures.lastOrNull()
            if (previous != null && previous.until == start && previous.reason == reason) {
                failures.removeLast()
                failures.addLast(Failure(previous.from, until, reason))
            } else {
                // The time guard bounds a typical queue; this also bounds a malformed high-rate stream.
                if (failures.size == MAX_BUFFERED_RECORDS) skip(failures.first().until, Reject.NO_ANCHOR)
                failures.addLast(Failure(start, until, reason))
            }
        }

        private fun skip(until: Long, fallback: Reject) {
            if (until <= report.cursor) return
            while (failures.isNotEmpty()) {
                val failure = failures.first()
                if (failure.from >= until) break
                report.rejectTo(failure.from, fallback)
                report.rejectTo(minOf(until, failure.until), failure.reason)
                if (failure.until > until) break
                failures.removeFirst()
            }
            report.rejectTo(until, fallback)
        }

        private fun useAnchor(right: Anchor) {
            val middle = pending
            if (middle == null) {
                skip(right.first.elapsedNanos, Reject.NO_ANCHOR)
            } else if (middle.last.elapsedNanos == right.first.elapsedNanos) {
                val before = left
                if (before != null && before.last.elapsedNanos == middle.first.elapsedNanos) {
                    reconstruct(middle.first, middle.last, before.bank, right.bank, middle.yaw, middle.utcTrusted)
                } else emitAnchor(middle)
            } else {
                emitAnchor(middle)
                val first = middle.last
                val last = right.first
                val utcTrusted = middle.utcTrusted && right.utcTrusted && clockAgrees(first, last)
                reconstruct(first, last, middle.bank, right.bank, null, utcTrusted)
            }
            left = middle?.takeIf { it.last.elapsedNanos == right.first.elapsedNanos }
            pending = right
        }

        // An accepted flank already has independent GNSS motion and full IMU
        // backing throughout its own interval. Emit it at the edge of a run.
        private fun emitAnchor(anchor: Anchor) {
            if (anchor.first.elapsedNanos < report.cursor) return
            reconstruct(anchor.first, anchor.last, anchor.bank, anchor.bank, anchor.yaw, anchor.utcTrusted)
        }

        private fun anchor(a: LeanGnssRecord, b: LeanGnssRecord): Anchor {
            val span = b.elapsedNanos - a.elapsedNanos
            val issues = buildSet {
                if (a.provider != "gps" && a.provider != "fused") add(GNSS_SOURCE_UNSUPPORTED)
                addAll(fixIssues(a))
                addAll(fixIssues(b))
                if (abs((b.utcMillis - a.utcMillis) - span / MS) > 80L) add(CLOCK_DISCONTINUITY)
            }
            if (issues.isNotEmpty()) {
                issues.forEach { report.gnss.pair(it, span) }
                reject(Reject.GPS_GAP)
            }
            fun rejectPair(issue: LeanGnssIssueCode, reason: Reject): Nothing {
                report.gnss.pair(issue, span)
                reject(reason)
            }
            val receiptA = a.singleFixReceivedElapsedNanos
            val receiptB = b.singleFixReceivedElapsedNanos
            if ((a.elapsedUncertaintyNanos == null || b.elapsedUncertaintyNanos == null) &&
                receiptA != null && receiptB != null &&
                abs((receiptA - a.elapsedNanos) - (receiptB - b.elapsedNanos)) > 60_000_000L)
                rejectPair(GNSS_RECEIPT_JITTER, Reject.GPS_GAP)
            val va = requireNotNull(a.speedMps)
            val vb = requireNotNull(b.speedMps)
            val dt = seconds(b.elapsedNanos - a.elapsedNanos)
            if (va < 6.0 || vb < 6.0) rejectPair(LOW_SPEED_UNSUPPORTED, Reject.MOTION_UNSUPPORTED)
            if (va > 55.0 || vb > 55.0) rejectPair(GNSS_SPEED_OUT_OF_RANGE, Reject.MOTION_UNSUPPORTED)
            if (abs(vb - va) / dt > 1.25) rejectPair(SPEED_TRANSIENT, Reject.MOTION_UNSUPPORTED)
            val heading = requireNotNull(a.bearingDegrees)
            val change = angleDifference(requireNotNull(b.bearingDegrees), heading)
            val yaw = Math.toRadians(change) / dt
            val speed = (va + vb) * .5
            val bank = atan(speed * yaw / LeanFrameCalibration.GRAVITY)
            val uncertainty = hypot(requireNotNull(a.bearingAccuracyDegrees), requireNotNull(b.bearingAccuracyDegrees))
            if (abs(change) > 52 || abs(bank) > MAX_BANK) rejectPair(MODEL_CHANNEL_UNAVAILABLE, Reject.MOTION_UNSUPPORTED)
            if (abs(bank) >= MIN_CURVE && abs(change) < maxOf(3.0, 1.5 * uncertainty))
                rejectPair(GNSS_COURSE_UNCERTAIN, Reject.MOTION_UNSUPPORTED)
            if (!trackAgrees(a, b, speed * dt, heading, change)) rejectPair(GNSS_MOTION_DISAGREEMENT, Reject.MOTION_UNSUPPORTED)
            var steer = 0.0
            var previousTime: Long? = null
            val samples = samples(a.elapsedNanos, b.elapsedNanos, (vb - va) / dt)
            for (sample in samples) {
                val motion = motion(frame, sample, bank, speed, yaw)
                if (abs(motion.rollRate) > .18) reject(Reject.NO_ANCHOR)
                previousTime?.let { steer += motion.steerRate * seconds(sample.time - it) }
                if (abs(steer) > MAX_STEER_TRAVEL) reject(Reject.STEERING_AMBIGUOUS)
                previousTime = sample.time
            }
            return Anchor(a, b, bank, yaw, clockAgrees(a, b))
        }

        private fun fixIssues(fix: LeanGnssRecord): Set<LeanGnssIssueCode> = buildSet {
            val expectedUtc = session.startedAtUtc + (fix.elapsedNanos - session.startedAtElapsedNanos) / MS
            val arrival = fix.singleFixReceivedElapsedNanos
            if (fix.utcMillis <= 0 || abs(fix.utcMillis - expectedUtc) > MAX_FIX_UTC_ERROR_MS) add(CLOCK_DISCONTINUITY)
            addAll(LeanGnssQuality.fixIssues(fix, LeanMount.HANDLEBAR))
            if (arrival != null) {
                remove(GNSS_TIME_UNCERTAINTY_MISSING)
                if (arrival < fix.elapsedNanos) add(GNSS_RECEIPT_CLOCK)
                else if (arrival - fix.elapsedNanos > 250_000_000L) add(GNSS_RECEIPT_STALE)
            }
            addAll(LeanGnssQuality.movingHandlebarIssues(fix, 5.0, .75, 5.0))
        }

        private fun reconstruct(first: LeanGnssRecord, last: LeanGnssRecord, beforeBank: Double, afterBank: Double,
                                yaw: Double?, utcTrusted: Boolean) {
            val from = first.elapsedNanos
            val until = last.elapsedNanos
            skip(from, Reject.NO_ANCHOR)
            if (from < report.cursor || until <= from || until - from > MAX_BRIDGE) {
                skip(until, Reject.GPS_GAP)
                return
            }
            val window = try {
                if (first.provider != last.provider) reject(Reject.GPS_GAP)
                if (yaw == null) {
                    failures.firstOrNull { failure -> failure.from < until && failure.until > from &&
                        failure.reason in BRIDGE_VETOES }?.let { reject(it.reason) }
                    if (abs(beforeBank) < MIN_BRIDGE_BANK || abs(afterBank) < MIN_BRIDGE_BANK)
                        reject(Reject.STEERING_AMBIGUOUS)
                }
                val va = requireNotNull(first.speedMps)
                val vb = requireNotNull(last.speedMps)
                if (abs(vb - va) / seconds(until - from) > 1.25) reject(Reject.MOTION_UNSUPPORTED)
                if (abs(beforeBank - afterBank) > MAX_ANCHOR_DELTA ||
                    (yaw == null && beforeBank * afterBank <= 0.0)) reject(Reject.ANCHORS_DISAGREE)
                val samples = samples(from, until, if (yaw == null) null else (vb - va) / seconds(until - from))
                val forward = integrate(samples, frame, from, until, va, vb, beforeBank, yaw, backwards = false)
                val backward = integrate(samples, frame, from, until, va, vb, afterBank, yaw, backwards = true)
                val points = samples.mapIndexed { index, sample ->
                    val a = forward[index]
                    val b = backward[index]
                    if (abs(a - b) > MAX_SOLUTION_DELTA) reject(Reject.ANCHORS_DISAGREE)
                    val weight = (sample.time - from).toDouble() / (until - from)
                    val bank = a * (1.0 - weight) + b * weight
                    if (abs(bank) >= MIN_CURVE && (beforeBank * bank <= 0.0 || afterBank * bank <= 0.0 ||
                            abs(beforeBank) < MIN_CURVE || abs(afterBank) < MIN_CURVE)) reject(Reject.MOTION_UNSUPPORTED)
                    Angle(sample.time, bank)
                }
                points
            } catch (failure: WindowRejected) {
                report.rejectTo(until, failure.reason)
                discardFailures(until)
                return
            }
            val source = if (yaw == null) LeanImuSource.IMU_BRIDGED else LeanImuSource.GNSS_CORRECTED
            report.accept(until, window, source, first, last, utcTrusted)
            discardFailures(until)
        }

        private fun discardFailures(through: Long) {
            while (failures.firstOrNull()?.let { it.until <= through } == true) failures.removeFirst()
        }

        // Course change and speed change describe the whole interval between fixes.
        // Compare balance against the IMU mean over that interval. Retain each
        // angular rate for steering separation and bidirectional roll integration.
        private fun equilibriumSamples(rows: List<Sample>, forces: List<LeanImuRecord>, longitudinal: Double): List<Sample> {
            var forceIntegral = LeanVector(0.0, 0.0, 0.0)
            for (i in 1 until forces.size) {
                val a = forces[i - 1]
                val b = forces[i]
                forceIntegral += (a.vector() + b.vector()) * (.5 * seconds(b.elapsedNanos - a.elapsedNanos))
            }
            val mean = forceIntegral * (1.0 / seconds(forces.last().elapsedNanos - forces.first().elapsedNanos))
            for (row in forces) {
                val force = row.vector()
                if (force.norm() !in 8.2..17.0 || (force - mean).norm() > 3.5)
                    reject(Reject.MOTION_UNSUPPORTED)
            }
            var transverseIntegral = 0.0
            for (i in 1 until rows.size) {
                val a = rows[i - 1]
                val b = rows[i]
                val halfStep = seconds(b.time - a.time) * .5
                transverseIntegral += (a.gyro + b.gyro).dot(frame.right) * halfStep
            }
            val duration = seconds(rows.last().time - rows.first().time)
            val transverse = transverseIntegral / duration
            val balanced = mean - frame.forward * longitudinal
            return rows.map { sample ->
                // A large opposing pair of pitch impulses must not pass just
                // because their mean cancels (same gyro excursion veto as v2).
                if (abs(sample.gyro.dot(frame.right) - transverse) > .35)
                    reject(Reject.MOTION_UNSUPPORTED)
                sample.copy(force = balanced, intervalTransverse = transverse)
            }
        }

        private fun samples(from: Long, until: Long, longitudinal: Double?): List<Sample> {
            val rotations = sensorRows(gyro, from, until, Reject.GYRO_GAP, 16.0)
            val forces = sensorRows(accel, from, until, Reject.ACCEL_GAP, 40.0)
            var index = 0
            val rows = rotations.map { row ->
                val time = row.elapsedNanos
                while (index < forces.lastIndex &&
                    abs(forces[index + 1].elapsedNanos - time) < abs(forces[index].elapsedNanos - time)) index++
                val acceleration = forces[index]
                if (abs(acceleration.elapsedNanos - time) > MAX_IMU_STEP) reject(Reject.ACCEL_GAP)
                Sample(time, row.vector() - frame.bias, acceleration.vector())
            }
            return if (longitudinal == null) rows else equilibriumSamples(rows, forces, longitudinal)
        }
    }

    private data class Angle(val time: Long, val bank: Double)
    private data class Peak(val bank: Double, val source: LeanImuSource, val fix: LeanGnssRecord?) {
        fun preferredTo(other: Peak): Boolean {
            if (abs(bank - other.bank) > 1e-7) return bank > other.bank
            if (source != other.source) return source == LeanImuSource.GNSS_CORRECTED
            return fix != null && other.fix == null
        }
    }

    private class Curve(val start: Long, val direction: Int, val startUtc: Long?,
                        var end: Long, var endUtc: Long?, var peak: Peak, var includesBridge: Boolean,
                        var utcTrusted: Boolean)

    private class Report(private val session: LeanInputSession) {
        val gnss = LeanGnssIssueCounter()
        var cursor = session.startedAtElapsedNanos
            private set
        private var validNanos = 0L
        private val rejected = linkedMapOf<Reject, Long>()
        private val results = mutableListOf<LeanCurveResult>()
        private var curve: Curve? = null
        private var limitHit = false

        fun rejectTo(until: Long, reason: Reject) {
            if (until <= cursor) return
            closeCurve()
            rejected[reason] = (rejected[reason] ?: 0L) + until - cursor
            cursor = until
        }

        fun accept(until: Long, points: List<Angle>, source: LeanImuSource,
                   first: LeanGnssRecord, last: LeanGnssRecord, utcTrusted: Boolean) {
            validNanos += points.last().time - points.first().time
            cursor = until
            if (curve?.let { existing -> points.first().time - existing.end > MAX_IMU_STEP } == true) closeCurve()
            val bridge = source == LeanImuSource.IMU_BRIDGED
            for (point in points) {
                val magnitude = abs(point.bank)
                if (magnitude < MIN_CURVE) {
                    closeCurve()
                    continue
                }
                val direction = if (point.bank < 0.0) -1 else 1
                // Match real endpoint fixes from this window only. UTC is the
                // recorded time of that nearby fix, with no synthetic samples.
                val fix = if (utcTrusted) nearbyFix(point.time, first, last) else null
                val utc = fix?.utcMillis
                val peakFix = fix?.takeIf { !bridge && requireNotNull(it.accuracyMeters) <= MAX_PEAK_ACCURACY_METERS }
                val peak = Peak(magnitude, source, peakFix)
                val current = curve
                if (current == null || current.direction != direction) {
                    closeCurve()
                    curve = Curve(point.time, direction, utc, point.time, utc, peak, bridge, utcTrusted)
                } else {
                    if (point.time != current.end || utc != null) current.endUtc = utc
                    current.end = point.time
                    current.includesBridge = current.includesBridge || bridge
                    current.utcTrusted = current.utcTrusted && utcTrusted
                    if (peak.preferredTo(current.peak)) current.peak = peak
                }
            }
        }

        private fun nearbyFix(time: Long, first: LeanGnssRecord, last: LeanGnssRecord): LeanGnssRecord? {
            val fix = if (time - first.elapsedNanos <= last.elapsedNanos - time) first else last
            val delta = abs(time - fix.elapsedNanos)
            val uncertainty = fix.elapsedUncertaintyNanos ?: return null
            val peakTimeRadius = delta + uncertainty
            val speedLimit = requireNotNull(fix.speedMps) + requireNotNull(fix.speedAccuracyMps)
            return fix.takeIf {
                delta <= MAX_PEAK_FIX_DELTA && peakTimeRadius / 1e9 * speedLimit <= MAX_FIX_MOVEMENT_METERS
            }
        }

        private fun closeCurve() {
            val current = curve ?: return
            curve = null
            if (current.end - current.start < MIN_CURVE_NANOS) return
            if (results.size >= MAX_CURVES) {
                limitHit = true
                return
            }
            val peak = round(Math.toDegrees(current.peak.bank))
            val endUtc = current.endUtc
            val trusted = current.utcTrusted && current.startUtc != null && endUtc != null && current.startUtc < endUtc
            val fix = current.peak.fix.takeIf { trusted }
            results.add(LeanCurveResult(current.start, current.end,
                peak.takeIf { current.direction < 0 }, peak.takeIf { current.direction > 0 },
                fix?.latitude, fix?.longitude, current.startUtc.takeIf { trusted }, endUtc.takeIf { trusted },
                imuSource = current.peak.source, imuIncludesBridge = current.includesBridge))
        }

        fun discard(reason: Reject): LeanEstimate {
            val duration = duration()
            return LeanEstimate(VERSION, session.calibration.epoch, null, null, 0L, duration, setOf(reason.name),
                emptyList(), imuRejectMillis = if (duration > 0) mapOf(reason.name to duration) else emptyMap())
        }

        fun finish(): LeanEstimate {
            closeCurve()
            if (limitHit) return discard(Reject.MOTION_UNSUPPORTED)
            val rejects = rejected.mapValues { (_, time) -> time / MS }.filterValues { it > 0 }.mapKeys { it.key.name }
            return LeanEstimate(VERSION, session.calibration.epoch, results.mapNotNull { it.leftDegrees }.maxOrNull(),
                results.mapNotNull { it.rightDegrees }.maxOrNull(), validNanos / MS, duration(),
                rejects.keys.toSet(), results.toList(), gnssDiagnostics = gnss.finish(), imuRejectMillis = rejects)
        }

        private fun duration(): Long {
            val end = session.endedAtElapsedNanos ?: return 0
            val start = session.startedAtElapsedNanos
            return if (start >= 0 && end >= start && end - start <= DAY_NANOS) (end - start) / MS else 0
        }
    }

    companion object {
        const val VERSION = "handlebar-imu-v4"
        fun isImuReport(version: String) = version == VERSION || version == "handlebar-imu-v3"
        private const val MS = 1_000_000L
        private const val DAY_NANOS = 86_400_000_000_000L
        private const val REORDER_NANOS = 2_000_000_000L
        private const val RETAIN_NANOS = 6_000_000_000L
        private const val MAX_BRIDGE = 2_000_000_000L
        private const val MIN_FIX_STEP = 500_000_000L
        private const val MAX_ANCHOR_STEP = 1_500_000_000L
        private const val MAX_IMU_STEP = 50_000_000L
        internal const val MAX_PEAK_FIX_DELTA = 35_000_000L
        internal const val MAX_FIX_UTC_ERROR_MS = 150L
        private const val MAX_PEAK_FIX_UNCERTAINTY = 30_000_000.0
        private const val MAX_PEAK_ACCURACY_METERS = 3.0
        private const val MAX_FIX_MOVEMENT_METERS = 1.25
        private const val MAX_BUFFERED_RECORDS = 4096
        private const val MAX_TOTAL_RECORDS = 8_000_000
        private const val MAX_CURVES = 2000
        private const val MIN_CURVE_NANOS = 250_000_000L
        private val MIN_CURVE = Math.toRadians(4.0)
        private val MIN_BRIDGE_BANK = Math.toRadians(10.0)
        private val MAX_BANK = Math.toRadians(47.0)
        private val MAX_ANCHOR_DELTA = Math.toRadians(10.0)
        private val MAX_SOLUTION_DELTA = Math.toRadians(4.0)
        private val MAX_STEER_TRAVEL = Math.toRadians(5.0)
        private val MOUNT_UP_MIN = cos(Math.toRadians(13.0))
        private val BRIDGE_VETOES = setOf(Reject.MOUNT_SHIFT, Reject.STEERING_AMBIGUOUS, Reject.MOTION_UNSUPPORTED)

        private class WindowRejected(val reason: Reject) : Exception(null, null, false, false)
        private fun reject(reason: Reject): Nothing = throw WindowRejected(reason)
        private fun seconds(nanos: Long) = nanos / 1e9
        private fun LeanImuRecord.vector() = LeanVector(x, y, z)
        private fun List<Double>.vector() =
            if (size == 3 && all { it.isFinite() }) LeanVector(this[0], this[1], this[2]) else null

        private fun sensorRows(stream: List<LeanImuRecord>, from: Long, until: Long,
                               reason: Reject, axisLimit: Double): List<LeanImuRecord> {
            val rows = stream.filter { it.elapsedNanos in from..until }
            if (rows.size < 2 || rows.first().elapsedNanos - from > MAX_IMU_STEP ||
                until - rows.last().elapsedNanos > MAX_IMU_STEP ||
                10 * (rows.last().elapsedNanos - rows.first().elapsedNanos) < 9 * (until - from)) reject(reason)
            var previous = stream.lastOrNull { it.elapsedNanos < from && from - it.elapsedNanos <= MAX_IMU_STEP }
            for (row in rows) {
                if (row.sequence < 0 || row.accuracy !in 1..3 || row.x !in -axisLimit..axisLimit ||
                    row.y !in -axisLimit..axisLimit || row.z !in -axisLimit..axisLimit) reject(reason)
                previous?.let { prior ->
                    if (row.elapsedNanos - prior.elapsedNanos !in 1L..MAX_IMU_STEP || row.sequence - prior.sequence != 1L)
                        reject(reason)
                }
                previous = row
            }
            return rows
        }

        /** Known yaw over a fix interval gives a redundant third component. In a
         * bridge, the lateral projection only identifies yaw while bank is observable. */
        private fun motion(frame: Frame, sample: Sample, bank: Double, speed: Double, knownYaw: Double?): Motion {
            if (!bank.isFinite() || abs(bank) > MAX_BANK) reject(Reject.MOTION_UNSUPPORTED)
            val sine = sin(bank)
            if (knownYaw == null && abs(bank) < MIN_BRIDGE_BANK) reject(Reject.STEERING_AMBIGUOUS)
            val transverse = sample.gyro.dot(frame.right)
            val yaw = knownYaw ?: (transverse / sine)
            if (abs(yaw) > 1.0 || knownYaw == null && yaw * bank <= 0) reject(Reject.MOTION_UNSUPPORTED)
            if (knownYaw != null && abs((sample.intervalTransverse ?: transverse) - yaw * sine) > .075)
                reject(Reject.MOTION_UNSUPPORTED)
            val steer = (sample.gyro.dot(frame.up) + yaw * cos(bank)) / frame.steerUp
            val roll = sample.gyro.dot(frame.forward) - steer * frame.steerForward
            if (abs(steer) > .13) reject(Reject.STEERING_AMBIGUOUS)
            val force = sample.force.norm()
            if (force !in 8.2..17.0 || abs(roll) > .70) reject(Reject.MOTION_UNSUPPORTED)
            if (sample.force.dot(frame.up) / force < MOUNT_UP_MIN) reject(Reject.MOUNT_SHIFT)
            val gravity = LeanFrameCalibration.GRAVITY
            if (abs(force - hypot(gravity, speed * yaw)) > .85 ||
                abs(bank - atan(speed * yaw / gravity)) > MAX_ANCHOR_DELTA) reject(Reject.MOTION_UNSUPPORTED)
            return Motion(roll, steer)
        }

        private fun integrate(samples: List<Sample>, frame: Frame, from: Long, until: Long,
                              va: Double, vb: Double, anchor: Double, yaw: Double?, backwards: Boolean): DoubleArray {
            val angles = DoubleArray(samples.size)
            val indices = if (backwards) samples.indices.reversed() else samples.indices
            var bank = anchor
            var steer = 0.0
            var previous: Sample? = null
            var previousMotion: Motion? = null
            for (i in indices) {
                val sample = samples[i]
                val speed = va + (vb - va) * ((sample.time - from).toDouble() / (until - from))
                val old = previous
                if (old != null) {
                    val oldMotion = requireNotNull(previousMotion)
                    val dt = seconds(sample.time - old.time)
                    val predicted = motion(frame, sample, bank + oldMotion.rollRate * dt, speed, yaw)
                    bank += (oldMotion.rollRate + predicted.rollRate) * .5 * dt
                    steer += (oldMotion.steerRate + predicted.steerRate) * .5 * dt
                    if (abs(steer) > MAX_STEER_TRAVEL) reject(Reject.STEERING_AMBIGUOUS)
                }
                previousMotion = motion(frame, sample, bank, speed, yaw)
                angles[i] = bank
                previous = sample
            }
            return angles
        }

        private fun angleDifference(next: Double, previous: Double) = (next - previous + 540.0) % 360.0 - 180.0

        private fun clockAgrees(first: LeanGnssRecord, last: LeanGnssRecord): Boolean =
            first.elapsedUncertaintyNanos?.let { it <= MAX_PEAK_FIX_UNCERTAINTY } == true &&
                last.elapsedUncertaintyNanos?.let { it <= MAX_PEAK_FIX_UNCERTAINTY } == true &&
                abs((last.utcMillis - first.utcMillis) - (last.elapsedNanos - first.elapsedNanos) / MS) <= 40L

        private fun trackAgrees(a: LeanGnssRecord, b: LeanGnssRecord, distance: Double, heading: Double, change: Double): Boolean {
            val latA = Math.toRadians(a.latitude)
            val latB = Math.toRadians(b.latitude)
            val longitude = Math.toRadians(angleDifference(b.longitude, a.longitude))
            val half = Math.toRadians(change) * .5
            val chord = distance * if (abs(half) < 1e-6) 1.0 else sin(half) / half
            val haversine = sin((latB - latA) / 2).let { it * it } +
                cos(latA) * cos(latB) * sin(longitude / 2).let { it * it }
            val measured = 2 * 6_371_000.0 * asin(sqrt(haversine.coerceIn(0.0, 1.0)))
            val positionNoise = hypot(requireNotNull(a.accuracyMeters), requireNotNull(b.accuracyMeters))
            if (measured !in maxOf(.70 * chord, 2.0 * positionNoise)..(1.30 * chord)) return false
            val north = cos(latA) * sin(latB) - sin(latA) * cos(latB) * cos(longitude)
            val east = sin(longitude) * cos(latB)
            val course = (Math.toDegrees(atan2(east, north)) + 360) % 360
            return abs(angleDifference(course, heading + change / 2.0)) <= 15.0
        }
    }
}
