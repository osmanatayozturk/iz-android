package org.iz.navigation.integration

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import okhttp3.FormBody
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.SocketTimeoutException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

/** All callers hold the process Overpass mutex; reservations include failed and cancelled reads. */
internal class OverpassRead(
    private val readBudget: () -> OsmReadBudget,
    private val writeBudget: (OsmReadBudget) -> Boolean,
    private val execute: (Request) -> Response,
    private val now: () -> Long = System::currentTimeMillis,
    private val mirrorEnabled: () -> Boolean = { false },
    private val executeWithin: (suspend (Request, Long, (Response) -> String) -> String)? = null,
    private val isCurrent: (String) -> Boolean = { true },
    private val monotonicMillis: () -> Long = { TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) },
) {
    suspend fun query(query: String, endpoint: String, probe: NearbyProbe? = null, maxAttempts: Int = 2): String {
        val context = coroutineContext
        context.ensureActive()
        val allowance = context[DirectionsRequestBudget]
        val attempts = minOf(maxAttempts.coerceIn(0, 2), allowance?.remaining ?: 2)
        val deadline = monotonicMillis() + TOTAL_MILLIS
        val primary = endpoint == PRIMARY
        val mirrorSetting = primary && mirrorEnabled()
        val allowMirror = mirrorSetting && DresdenOverpassCoverage.supports(query)

        fun checkCurrent() {
            context.ensureActive()
            if (!isCurrent(endpoint) || primary && mirrorSetting != mirrorEnabled())
                throw CancellationException("Harita servisi değişti; eski sorgu iptal edildi.")
        }

        fun remainingMillis(): Long {
            val remaining = deadline - monotonicMillis()
            if (remaining <= 0L) throw SocketTimeoutException("Harita sorgusu süre sınırını aştı.")
            return remaining
        }

        suspend fun attempt(forceMirror: Boolean): String {
            val observed = NearbyProbe().apply {
                stage = NearbyStage.LIMITS
                server = when {
                    forceMirror -> "Dresel"
                    primary -> "Overpass"
                    else -> "Özel Overpass"
                }
            }
            try {
                checkCurrent()
                val started = now()
                var budget = readBudget()
                // Persist the repair even when a limit below prevents any network reservation.
                val latestPrimaryRetry = saturatedAdd(started, MAX_PRIMARY_WAIT_MILLIS)
                if (budget.primaryUntil > latestPrimaryRetry) {
                    budget = budget.copy(primaryUntil = latestPrimaryRetry)
                    saveBudget(budget, observed)
                }
                checkLimits(budget, started, attempts > 0 && (allowance?.remaining ?: 1) > 0, observed)
                val primaryCooling = primary && started < budget.primaryUntil
                if (primaryCooling && !allowMirror) {
                    observed.fail(NearbyCode.ND_SERVICE_WAIT, NearbyStage.LIMITS, budget.primaryUntil,
                        listOf(NearbyLimit.SERVICE_WAIT))
                    throw OsmServiceException("Harita servisi beklememizi istiyor.")
                }
                val mirror = forceMirror || primaryCooling
                val target = if (mirror) MIRROR else endpoint
                if (mirror) observed.server = "Dresel"
                val mayRetry = allowMirror && !mirror && attempts == 2
                val budgetHasTwoRequests = budget.currentQueries(started) < 89
                observed.stage = NearbyStage.PREPARATION
                val requestBuilder = Request.Builder().url(target).header("User-Agent", osmUserAgent)
                    .header("Accept", "application/json").header("Accept-Language", "tr")
                    .post(FormBody.Builder().add("data", query).build())
                remainingMillis()

                val maxResponseBytes = minOf(512_000, 9_000_000 - budget.currentBytes(started))
                budget = budget.startRequest(started, reservedBytes = maxResponseBytes)
                saveBudget(budget, observed)
                var downloaded = 0L
                val json = try {
                    checkCurrent()
                    observed.stage = NearbyStage.NETWORK
                    val remaining = remainingMillis()
                    val splitHeaders = mayRetry && budgetHasTwoRequests && executeWithin != null &&
                        remaining > HEADER_MILLIS
                    if (splitHeaders) requestBuilder.tag(OverpassHeaderWindow::class.java, OverpassHeaderWindow(HEADER_MILLIS))
                    val request = requestBuilder.build()
                    allowance?.reserve()
                    val consume: (Response) -> String = { response ->
                        checkCurrent()
                        remainingMillis()
                        observed.httpStatus = response.code
                        if (response.code == 429 || response.code == 406) {
                            budget = budget.withCooldown(now(), retryAfterMillis(response) / 1_000)
                            observed.fail(NearbyCode.ND_SERVICE_WAIT, NearbyStage.HTTP, budget.cooldownUntil,
                                listOf(NearbyLimit.SERVICE_WAIT))
                            throw OsmServiceException("Harita servisi beklememizi istiyor.")
                        }
                        if (!response.isSuccessful) {
                            observed.fail(NearbyCode.ND_HTTP_REJECTED, NearbyStage.HTTP)
                            if (primary && !mirror && response.code == 502) {
                                val waitUntil = primaryRetryDeadline(now(), response.header("Retry-After"))
                                budget = budget.copy(primaryUntil = maxOf(budget.primaryUntil, waitUntil))
                                if (mayRetry) throw RetryAtMirror()
                            }
                            throw OsmServiceException("Harita verisi alınamadı (${response.code}).")
                        }
                        observed.stage = NearbyStage.RESPONSE
                        observed.responseLimit = if (maxResponseBytes < 512_000) NearbyLimit.DAILY_BYTES else NearbyLimit.RESPONSE_BYTES
                        readLimitedWithProbe(response, maxResponseBytes, observed) {
                            downloaded += it
                            checkCurrent()
                            remainingMillis()
                        }
                    }
                    val body = try {
                        executeWithin?.invoke(request, remaining, consume) ?: execute(request).use(consume)
                    } catch (failure: OverpassHeadersTimedOut) {
                        checkCurrent()
                        remainingMillis()
                        if (splitHeaders && observed.httpStatus == null) throw RetryAtMirror()
                        throw failure
                    }
                    checkCurrent()
                    remainingMillis()
                    body
                } finally {
                    saveBudget(budget.finishResponse(maxResponseBytes, downloaded), observed)
                }
                checkCurrent()
                remainingMillis()
                probe?.receive(observed)
                if (json.isBlank()) probe?.fail(NearbyCode.ND_MISSING_RESPONSE, NearbyStage.RESPONSE)
                return json
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (retry: RetryAtMirror) {
                throw retry
            } catch (failure: Exception) {
                checkCurrent()
                probe?.receive(observed, observed.failure(failure))
                throw failure
            }
        }

        return try {
            attempt(forceMirror = false)
        } catch (_: RetryAtMirror) {
            attempt(forceMirror = true)
        }
    }

    private fun checkLimits(budget: OsmReadBudget, started: Long, mayDispatch: Boolean, probe: NearbyProbe) {
        if (mayDispatch && budget.canRequest(started)) return
        val limits = buildList {
            if (!mayDispatch || budget.currentQueries(started) >= 90) add(NearbyLimit.QUERY_COUNT)
            if (budget.currentBytes(started) >= 9_000_000) add(NearbyLimit.DAILY_BYTES)
            if (started < budget.cooldownUntil) add(NearbyLimit.SERVICE_WAIT)
        }
        val code = if (limits == listOf(NearbyLimit.SERVICE_WAIT)) NearbyCode.ND_SERVICE_WAIT else NearbyCode.ND_LOCAL_LIMIT
        probe.fail(code, NearbyStage.LIMITS, budget.cooldownUntil.takeIf { started < it }, limits)
        throw OsmServiceException("Harita sorgu sınırı veya servis bekleme süresi dolmadı.")
    }

    private fun saveBudget(budget: OsmReadBudget, probe: NearbyProbe) {
        val saved = try {
            writeBudget(budget)
        } catch (error: Exception) {
            probe.fail(NearbyCode.ND_LOCAL_STATE, NearbyStage.LIMITS)
            throw error
        }
        if (!saved) probe.fail(NearbyCode.ND_LOCAL_STATE, NearbyStage.LIMITS)
        check(saved) { "Harita sorgu sınırı kaydedilemedi." }
    }

    private fun NearbyProbe.receive(attempt: NearbyProbe, failure: NearbyFailure? = null) {
        stage = failure?.stage ?: attempt.stage
        httpStatus = failure?.httpStatus ?: attempt.httpStatus
        responseLimit = attempt.responseLimit
        server = attempt.server
        if (failure != null) fail(failure.code, stage, failure.waitUntilMillis, failure.limits)
    }

    private fun primaryRetryDeadline(now: Long, value: String?): Long {
        val minimum = saturatedAdd(now, PRIMARY_WAIT_MILLIS)
        val header = value?.trim()?.takeIf(String::isNotEmpty) ?: return minimum
        val deadline = if (header.all { it in '0'..'9' }) {
            val seconds = header.trimStart('0').ifEmpty { "0" }.toLongOrNull() ?: Long.MAX_VALUE
            saturatedAdd(now, seconds.coerceAtMost(MAX_PRIMARY_WAIT_MILLIS / 1_000L) * 1_000L)
        } else {
            runCatching { ZonedDateTime.parse(header, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() }
                .getOrNull() ?: return minimum
        }
        return deadline.coerceIn(minimum, saturatedAdd(now, MAX_PRIMARY_WAIT_MILLIS))
    }

    private fun saturatedAdd(now: Long, delay: Long): Long =
        if (now > Long.MAX_VALUE - delay) Long.MAX_VALUE else now + delay

    private class RetryAtMirror : IOException()

    private companion object {
        const val PRIMARY = "https://overpass-api.de/api/interpreter"
        const val MIRROR = "https://ovp.dresel.systems/api/interpreter"
        const val TOTAL_MILLIS = 20_000L
        const val HEADER_MILLIS = 7_000L
        const val PRIMARY_WAIT_MILLIS = 60_000L
        const val MAX_PRIMARY_WAIT_MILLIS = 86_400_000L
    }
}
