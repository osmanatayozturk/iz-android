package org.iz.navigation.navigation

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import org.iz.navigation.weather.WeatherCoordinate
import kotlin.coroutines.coroutineContext

internal enum class QuickSearchLocationReason { AVAILABLE, NO_PERMISSION, STALE, TIMEOUT, NO_USABLE_FIX }

internal class QuickSearchLocationResult(val coordinate: WeatherCoordinate?, val reason: QuickSearchLocationReason)

internal const val QUICK_LOCATION_MAX_AGE_MILLIS = 60_000L
internal const val QUICK_SEARCH_TIMEOUT_MILLIS = 5_000L
private const val QUICK_CACHE_TIMEOUT_MILLIS = 250L
private const val NANOS_PER_MILLISECOND = 1_000_000L

internal fun quickSearchCacheAge(measuredNanos: Long, nowNanos: Long): QuickSearchLocationReason = when {
    measuredNanos <= 0L || measuredNanos > nowNanos -> QuickSearchLocationReason.NO_USABLE_FIX
    nowNanos - measuredNanos > QUICK_LOCATION_MAX_AGE_MILLIS * NANOS_PER_MILLISECOND -> QuickSearchLocationReason.STALE
    else -> QuickSearchLocationReason.AVAILABLE
}

internal suspend fun findQuickSearchLocation(
    canLocate: () -> Boolean,
    hasFine: () -> Boolean,
    visible: () -> NavigationFix?,
    cached: suspend (precise: Boolean, onStale: () -> Unit) -> NavigationFix?,
    approximate: suspend () -> NavigationFix?,
    now: () -> Long,
): QuickSearchLocationResult {
    coroutineContext.ensureActive()
    fun unavailable(reason: QuickSearchLocationReason) = QuickSearchLocationResult(null, reason)
    if (!canLocate()) return unavailable(QuickSearchLocationReason.NO_PERMISSION)
    var sawStale = false

    fun accept(fix: NavigationFix?, precise: Boolean): QuickSearchLocationResult? {
        if (fix == null || fix.recordedAt <= 0L || !canLocate() || precise && !hasFine()) return null
        val time = now()
        if (usableQuickLocation(fix, time)) return QuickSearchLocationResult(fix.coordinate, QuickSearchLocationReason.AVAILABLE)
        if (time - fix.recordedAt > QUICK_LOCATION_MAX_AGE_MILLIS) sawStale = true
        return null
    }

    suspend fun acceptCached(precise: Boolean): QuickSearchLocationResult? {
        val fix = tryLocation {
            withTimeoutOrNull(QUICK_CACHE_TIMEOUT_MILLIS) {
                cached(precise) { if (canLocate() && (!precise || hasFine())) sawStale = true }
            }
        }
        coroutineContext.ensureActive()
        return accept(fix, precise)
    }

    if (hasFine()) accept(visible(), precise = true)?.let { return it }
    return withTimeoutOrNull(QUICK_SEARCH_TIMEOUT_MILLIS) {
        if (canLocate() && hasFine()) acceptCached(precise = true)?.let { return@withTimeoutOrNull it }
        // The bounded search needs only a rough origin. A fine cache miss (or
        // fine permission downgrade) cannot rule out an eligible coarse fix.
        if (canLocate()) acceptCached(precise = false)?.let { return@withTimeoutOrNull it }
        if (canLocate()) {
            val current = tryLocation { approximate() }
            coroutineContext.ensureActive()
            accept(current, precise = false)?.let { return@withTimeoutOrNull it }
        }
        unavailable(when {
            !canLocate() -> QuickSearchLocationReason.NO_PERMISSION
            sawStale -> QuickSearchLocationReason.STALE
            else -> QuickSearchLocationReason.NO_USABLE_FIX
        })
    } ?: unavailable(if (canLocate()) QuickSearchLocationReason.TIMEOUT else QuickSearchLocationReason.NO_PERMISSION)
}

private suspend fun tryLocation(read: suspend () -> NavigationFix?): NavigationFix? =
    try {
        read()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

internal fun usableQuickLocation(fix: NavigationFix, now: Long): Boolean =
    now - fix.recordedAt in 0..QUICK_LOCATION_MAX_AGE_MILLIS && fix.accuracyMeters.isFinite() && fix.accuracyMeters >= 0
