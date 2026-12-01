package org.iz.navigation.lean

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

internal fun LeanCalibration.acceptsAlgorithm(version: String): Boolean {
    val handlebar = version == HandlebarLeanEstimator.LEGACY_VERSION || version == HandlebarLeanEstimator.VERSION ||
        HandlebarImuEstimator.isImuReport(version)
    return handlebar != bodyConfirmed
}

/** Versioned, bounded private telemetry; never forwarded to power diagnostics or sharing. */
internal object LeanCodec {
    const val MAX_CHUNK_BYTES = 256 * 1024
    const val MAX_RECORDS = 2048
    const val MAX_CURVES = 2000
    fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 255) }

    fun inputHash(input: LeanInputSession, chunks: List<LeanChunkManifest>): String {
        val c = input.calibration
        val parts = chunks.sortedBy { it.partIndex }.joinToString("|") {
            it.partIndex.toString() + ":" + it.byteCount + ":" + it.sha256 + ":" +
                it.recordCount + ":" + it.firstElapsedNanos + ":" + it.lastElapsedNanos
        }
        val identity = listOf(input.token.id, input.token.journeyId, input.token.generation,
            c.epoch, c.createdAt, c.bodyConfirmed, c.uprightGravity.map { java.lang.Double.doubleToLongBits(it) },
            c.gyroBias.map { java.lang.Double.doubleToLongBits(it) }, input.bootId,
            input.startedAtUtc, input.startedAtElapsedNanos, input.endedAtElapsedNanos,
            input.partialReasons.sorted(), input.droppedSamples, parts).joinToString("\n")
        val boundIdentity = if (c.bodyConfirmed) identity else
            identity + "\nhandlebar-v1\n" + c.steeringAxis.map { java.lang.Double.doubleToLongBits(it) }
        return sha256(boundIdentity.toByteArray(Charsets.UTF_8))
    }
    private fun obj(vararg fields: Pair<String, Any?>) = JSONObject().apply {
        fields.forEach { (key, value) -> put(key, value ?: JSONObject.NULL) }
    }
    private fun n(value: Double?): Double? { require(value == null || value.isFinite()); return value }
    private fun JSONObject.number(key: String): Double = get(key).let {
        require(it is Number && it.toDouble().isFinite()) { "Invalid telemetry number" }; it.toDouble()
    }
    private fun JSONObject.optional(key: String): Double? = if (isNull(key)) null else number(key)
    private fun JSONObject.long(key: String): Long = get(key).let {
        require(it is Int || it is Long || it is Short || it is Byte) { "Invalid telemetry integer" }; (it as Number).toLong()
    }
    private fun JSONObject.flag(key: String): Boolean =
        if (!has(key)) false else get(key) as? Boolean ?: error("Invalid telemetry flag")
    private fun JSONObject.text(key: String, max: Int = 200): String = get(key).let {
        require(it is String && it.isNotBlank() && it.length <= max && it.none { c -> c.code < 32 }); it
    }
    private fun vector(array: JSONArray): List<Double> {
        require(array.length() == 3)
        return List(3) { (array.get(it) as? Number)?.toDouble()?.also { v -> require(v.isFinite()) } ?: error("Invalid vector") }
    }

    fun calibrationJson(value: LeanCalibration): String {
        require(value.epoch.isNotBlank() && value.epoch.length <= 200 && value.createdAt >= 0)
        require(value.uprightGravity.size == 3 && value.gyroBias.size == 3)
        require((value.uprightGravity + value.gyroBias).all { it.isFinite() })
        require(if (value.bodyConfirmed) value.steeringAxis.isEmpty() else validHandlebarReference(value))
        return obj("version" to if (value.bodyConfirmed) 1 else 2, "epoch" to value.epoch, "createdAt" to value.createdAt,
            "gravity" to JSONArray(value.uprightGravity), "bias" to JSONArray(value.gyroBias),
            "body" to value.bodyConfirmed).apply {
                if (!value.bodyConfirmed) put("steeringAxis", JSONArray(value.steeringAxis))
            }.toString()
    }
    fun calibration(raw: String): LeanCalibration {
        require(raw.length <= 8192)
        val j = JSONObject(raw)
        val body = j.get("body") as Boolean
        require(j.getInt("version") == if (body) 1 else 2)
        return LeanCalibration(j.text("epoch"), j.long("createdAt"), vector(j.getJSONArray("gravity")),
            vector(j.getJSONArray("bias")), body, if (body) emptyList() else vector(j.getJSONArray("steeringAxis")))
            .also { require(body || validHandlebarReference(it)) }
    }
    fun reasonsJson(values: Set<String>): String {
        require(values.size <= 64 && values.all { it.matches(Regex("[A-Za-z0-9_.:-]{1,100}")) })
        return JSONArray(values.sorted()).toString()
    }
    fun reasons(raw: String): Set<String> {
        require(raw.length <= 8192); val a = JSONArray(raw); require(a.length() <= 64)
        return (0 until a.length()).map { a.get(it).also { v -> require(v is String) } as String }.toSet()
            .also { reasonsJson(it) }
    }
    fun liveDecisionsJson(value: LeanLiveDecisionSummary): String = obj("version" to 1,
        "dialOpened" to value.dialOpened, "counts" to JSONObject().apply {
            value.counts.forEach { (code, count) -> put(code.name, count) }
        }).toString()

    fun liveDecisions(raw: String): LeanLiveDecisionSummary {
        require(raw.length <= 16_384)
        val json = JSONObject(org.iz.navigation.offline.OfflineJsonDepth.requireSafe(raw))
        require(json.keys().asSequence().toSet() == setOf("version", "dialOpened", "counts"))
        require(json.long("version") == 1L)
        val counts = json.getJSONObject("counts")
        require(counts.length() <= LeanLiveDecisionSummary.allowedCodes.size)
        return LeanLiveDecisionSummary(json.get("dialOpened") as Boolean,
            counts.keys().asSequence().associate { code -> LeanLiveDecisionCode.valueOf(code) to counts.long(code) })
    }
    fun encodeRecords(records: List<LeanRecord>): ByteArray {
        require(records.size in 1..MAX_RECORDS)
        val rows = JSONArray()
        records.forEach { r ->
            require(r.elapsedNanos >= 0)
            rows.put(when (r) {
                is LeanImuRecord -> {
                    require(r.sequence >= 0)
                    obj("t" to "imu", "ns" to r.elapsedNanos, "kind" to r.kind.name, "seq" to r.sequence,
                        "x" to n(r.x), "y" to n(r.y), "z" to n(r.z), "accuracy" to r.accuracy)
                }
                is LeanGnssRecord -> {
                    require(r.utcMillis >= 0 && r.latitude.isFinite() && r.latitude in -90.0..90.0 &&
                        r.longitude.isFinite() && r.longitude in -180.0..180.0)
                    require(r.provider == null || r.provider.length <= 80 && r.provider.none { it.code < 32 })
                    obj("t" to "gnss", "ns" to r.elapsedNanos, "utc" to r.utcMillis, "lat" to r.latitude,
                        "lon" to r.longitude, "accuracy" to n(r.accuracyMeters), "speed" to n(r.speedMps),
                        "bearing" to n(r.bearingDegrees), "speedAccuracy" to n(r.speedAccuracyMps),
                        "bearingAccuracy" to n(r.bearingAccuracyDegrees), "timeUncertainty" to n(r.elapsedUncertaintyNanos),
                        "mock" to r.mock, "provider" to r.provider).apply {
                        r.singleFixReceivedElapsedNanos?.let { received ->
                            require(received >= r.elapsedNanos && !r.invalidElapsedUncertainty)
                            put("singleFixReceivedNs", received)
                        }
                        if (r.invalidElapsedUncertainty) {
                            require(r.elapsedUncertaintyNanos == null)
                            put("invalidTimeUncertainty", true)
                        }
                    }
                }
            })
        }
        return obj("version" to 1, "records" to rows).toString().toByteArray(Charsets.UTF_8)
            .also { require(it.size <= MAX_CHUNK_BYTES) { "Telemetry batch too large" } }
    }
    fun decodeRecords(bytes: ByteArray): Sequence<LeanRecord> {
        require(bytes.size in 1..MAX_CHUNK_BYTES)
        val j = JSONObject(bytes.toString(Charsets.UTF_8)); require(j.getInt("version") == 1)
        val rows = j.getJSONArray("records"); require(rows.length() in 1..MAX_RECORDS)
        return sequence {
            for (i in 0 until rows.length()) {
                val r = rows.getJSONObject(i)
                val value = when (r.text("t", 8)) {
                    "imu" -> LeanImuRecord(LeanSensorKind.valueOf(r.text("kind", 30)), r.long("seq"),
                        r.long("ns"), r.number("x"), r.number("y"), r.number("z"), r.getInt("accuracy"))
                    "gnss" -> {
                        require(r.get("mock") is Boolean)
                        LeanGnssRecord(r.long("ns"), r.long("utc"), r.number("lat"), r.number("lon"),
                            r.optional("accuracy"), r.optional("speed"), r.optional("bearing"), r.optional("speedAccuracy"),
                            r.optional("bearingAccuracy"), r.optional("timeUncertainty"), r.getBoolean("mock"),
                            if (r.isNull("provider")) null else r.text("provider", 80),
                            if (r.has("singleFixReceivedNs")) r.long("singleFixReceivedNs") else null,
                            r.flag("invalidTimeUncertainty"))
                    }
                    else -> error("Unknown telemetry record")
                }
                encodeRecords(listOf(value))
                yield(value)
            }
        }
    }
    private fun angle(value: Double?): Double? = n(value)?.also { require(it in 0.0..90.0) }
    private fun streamJson(stream: LeanStreamTiming, duration: Long): JSONObject {
        val first = stream.firstOffsetNanos
        val last = stream.lastOffsetNanos
        val gap = stream.longestIntervalNanos
        require(stream.count in 0..(LeanStore.MAX_CHUNKS.toLong() * MAX_RECORDS))
        when (stream.count) {
            0L -> require(first == null && last == null && gap == null)
            1L -> require(first != null && first in 0..duration && last == first && gap == null)
            else -> {
                require(first != null && last != null && first >= 0 && last <= duration && first <= last)
                val span = last - first
                require(gap != null && gap in 0..span)
                if (span > 0) require(gap >= (span - 1) / (stream.count - 1) + 1)
            }
        }
        return obj("count" to stream.count, "first" to first, "last" to last, "longest" to gap)
    }

    private fun readStream(j: JSONObject): LeanStreamTiming {
        fun optionalOffset(key: String): Long? {
            require(j.has(key))
            return if (j.isNull(key)) null else j.long(key)
        }
        return LeanStreamTiming(j.long("count"), optionalOffset("first"), optionalOffset("last"), optionalOffset("longest"))
    }

    private fun issueArray(diagnostics: LeanGnssDiagnostics): JSONArray {
        val issues = diagnostics.issues
        require(issues.size <= 128 && issues.distinctBy { it.code to it.unit }.size == issues.size)
        return JSONArray().apply {
            issues.forEach {
                require(it.code.matches(Regex("[A-Za-z0-9_.:-]{1,100}")) && it.unit in setOf("fix", "pair"))
                require(it.count in 1..(LeanStore.MAX_CHUNKS.toLong() * MAX_RECORDS) && it.durationNanos >= 0)
                put(obj("code" to it.code, "unit" to it.unit, "count" to it.count, "ns" to it.durationNanos))
            }
        }
    }

    fun validateImuCurveTimes(value: LeanEstimate, startUtc: Long, startNanos: Long, endNanos: Long?) {
        if (!HandlebarImuEstimator.isImuReport(value.algorithmVersion) || value.curves.isEmpty()) return
        require(startUtc > 0 && startNanos >= 0 && endNanos != null && endNanos >= startNanos)
        val span = endNanos - startNanos
        require(startUtc <= Long.MAX_VALUE - span / 1_000_000)
        fun checkEndpoint(time: Long, utc: Long?) {
            require(time in startNanos..endNanos)
            if (utc == null) return
            require(utc > 0)
            // UTC comes from a nearby real fix inside the session, not the IMU sample itself.
            val offset = time - startNanos
            val radius = HandlebarImuEstimator.MAX_PEAK_FIX_DELTA
            val firstFixMs = (offset - minOf(offset, radius)) / 1_000_000
            val lastFixMs = (offset + minOf(span - offset, radius)) / 1_000_000
            val tolerance = HandlebarImuEstimator.MAX_FIX_UTC_ERROR_MS
            require(utc - startUtc in (firstFixMs - tolerance)..(lastFixMs + tolerance))
        }
        for (curve in value.curves) {
            checkEndpoint(curve.startElapsedNanos, curve.startUtcMillis)
            checkEndpoint(curve.endElapsedNanos, curve.endUtcMillis)
        }
    }

    fun estimateJson(value: LeanEstimate): String {
        require(value.algorithmVersion.matches(Regex("[A-Za-z0-9_.-]{1,120}")) &&
            value.calibrationEpoch.isNotBlank() && value.calibrationEpoch.length <= 200)
        require(value.validMillis >= 0 && value.observedMillis >= value.validMillis)
        require(value.curves.size <= MAX_CURVES && (value.frameRotation.isEmpty() || value.frameRotation.size == 9) &&
            value.frameRotation.all { it.isFinite() })
        val handlebarV2 = value.algorithmVersion == HandlebarLeanEstimator.VERSION
        val imuReport = HandlebarImuEstimator.isImuReport(value.algorithmVersion)
        if (imuReport) {
            require(value.validMillis > 0 || value.curves.isEmpty())
            require(value.imuRejectMillis.keys.all { it in imuRejectReasons })
            require(value.imuRejectMillis.values.all { it in 0..value.observedMillis })
            require(value.leftDegrees == value.curves.mapNotNull { it.leftDegrees }.maxOrNull() &&
                value.rightDegrees == value.curves.mapNotNull { it.rightDegrees }.maxOrNull())
        } else require(value.imuRejectMillis.isEmpty())
        require(("HANDLEBAR_TIMING_ESTIMATED" in value.partialReasons) == value.curves.any { it.timingEstimated }) {
            "Report and curve timing confidence disagree"
        }
        val curves = JSONArray()
        value.curves.forEach { c ->
            require((c.imuSource != null) == imuReport)
            if (imuReport) require((c.leftDegrees == null) != (c.rightDegrees == null))
            if (imuReport && c.startUtcMillis != null) require(c.endUtcMillis != null && c.endUtcMillis > c.startUtcMillis)
            if (imuReport && c.latitude != null) {
                require(c.startUtcMillis != null && c.endUtcMillis != null && c.endUtcMillis > c.startUtcMillis)
            }
            if (!imuReport) require(!c.imuIncludesBridge)
            if (c.imuSource == LeanImuSource.IMU_BRIDGED) {
                require(c.imuIncludesBridge && c.latitude == null && c.longitude == null)
            }
            require(c.startElapsedNanos >= 0 && c.endElapsedNanos >= c.startElapsedNanos)
            require((c.latitude == null) == (c.longitude == null))
            require(c.latitude == null || c.latitude.isFinite() && c.latitude in -90.0..90.0)
            require(c.longitude == null || c.longitude.isFinite() && c.longitude in -180.0..180.0)
            require((c.startUtcMillis == null) == (c.endUtcMillis == null))
            require(c.startUtcMillis == null || c.startUtcMillis >= 0 && c.endUtcMillis!! >= c.startUtcMillis)
            curves.put(obj("start" to c.startElapsedNanos, "end" to c.endElapsedNanos,
                "left" to angle(c.leftDegrees), "right" to angle(c.rightDegrees), "lat" to c.latitude,
                "lon" to c.longitude, "startUtc" to c.startUtcMillis, "endUtc" to c.endUtcMillis).apply {
                if (handlebarV2) put("timingEstimated", c.timingEstimated)
                else require(!c.timingEstimated) { "Unexpected timing estimate for legacy algorithm" }
                c.imuSource?.let {
                    put("imuSource", it.name)
                    put("imuIncludesBridge", c.imuIncludesBridge)
                }
            })
        }
        return obj("version" to if (imuReport) 2 else 1, "algorithm" to value.algorithmVersion, "calibration" to value.calibrationEpoch,
            "left" to angle(value.leftDegrees), "right" to angle(value.rightDegrees), "valid" to value.validMillis,
            "observed" to value.observedMillis, "reasons" to JSONArray(reasonsJson(value.partialReasons)),
            "curves" to curves, "frame" to JSONArray(value.frameRotation)).apply {
            value.sensorTiming?.let {
                require(it.durationNanos >= 0)
                put("sensorTiming", obj("ns" to it.durationNanos,
                    "accel" to streamJson(it.accelerometer, it.durationNanos),
                    "gyro" to streamJson(it.gyroscope, it.durationNanos)))
            }
            value.gnssDiagnostics?.let { put("gnssIssues", issueArray(it)) }
            if (imuReport) put("imuRejectMillis", JSONObject(value.imuRejectMillis))
        }.toString()
    }
    fun estimate(raw: String): LeanEstimate {
        require(raw.length <= 1024 * 1024)
        val j = JSONObject(raw)
        val a = j.getJSONArray("curves"); require(a.length() <= MAX_CURVES)
        val f = j.getJSONArray("frame"); require(f.length() == 0 || f.length() == 9)
        val algorithm = j.text("algorithm", 120)
        val imuReport = HandlebarImuEstimator.isImuReport(algorithm)
        if (imuReport) require(j.long("version") == 2L)
        else require(j.getInt("version") == 1)
        require(j.has("imuRejectMillis") == imuReport)
        val result = LeanEstimate(algorithm, j.text("calibration"), j.optional("left"), j.optional("right"),
            j.long("valid"), j.long("observed"), reasons(j.getJSONArray("reasons").toString()),
            List(a.length()) { i -> a.getJSONObject(i).let {
                require(it.has("imuIncludesBridge") == imuReport)
                // V1 predates fallback timing. For V2 an omitted decision cannot authorize comparison.
                require(algorithm != HandlebarLeanEstimator.VERSION || it.has("timingEstimated")) {
                    "Missing handlebar curve timing confidence"
                }
                LeanCurveResult(it.long("start"), it.long("end"), it.optional("left"), it.optional("right"),
                    it.optional("lat"), it.optional("lon"),
                    if (it.isNull("startUtc")) null else it.long("startUtc"),
                    if (it.isNull("endUtc")) null else it.long("endUtc"), it.flag("timingEstimated"),
                    if (it.has("imuSource")) LeanImuSource.valueOf(it.text("imuSource", 20)) else null,
                    it.flag("imuIncludesBridge"))
            } }, List(f.length()) { f.getDouble(it) },
            if (j.has("sensorTiming")) j.getJSONObject("sensorTiming").let {
                LeanSensorTiming(it.long("ns"), readStream(it.getJSONObject("accel")), readStream(it.getJSONObject("gyro")))
            } else null,
            if (j.has("gnssIssues")) j.getJSONArray("gnssIssues").let { issues ->
                require(issues.length() <= 128)
                LeanGnssDiagnostics(List(issues.length()) { i -> issues.getJSONObject(i).let {
                    LeanGnssIssue(it.text("code", 100), it.text("unit", 4), it.long("count"), it.long("ns"))
                } })
            } else null,
            if (imuReport) j.getJSONObject("imuRejectMillis").let { counts ->
                require(counts.length() <= imuRejectReasons.size)
                counts.keys().asSequence().associateWith { counts.long(it) }
            } else emptyMap())
        estimateJson(result)
        return result
    }

    private val imuRejectReasons = setOf("GYRO_GAP", "ACCEL_GAP", "STEERING_AMBIGUOUS",
        "MOUNT_SHIFT", "NO_ANCHOR", "ANCHORS_DISAGREE", "GPS_GAP", "MOTION_UNSUPPORTED")
}
