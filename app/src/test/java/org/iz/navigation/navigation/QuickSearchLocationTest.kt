package org.iz.navigation.navigation

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.iz.navigation.weather.WeatherCoordinate
import org.junit.Assert.*
import org.junit.Test

class QuickSearchLocationTest {
    private val now = 100_000L
    private val fine = NavigationFix(WeatherCoordinate(41.012345, 29.012345), now - 60_000, 8f)
    private val coarse = NavigationFix(WeatherCoordinate(41.1, 29.1), now, 1_000f)

    @Test fun freshVisibleFixUsesFinePermissionAndNeedsNoProviderCall() = runTest {
        val result = findQuickSearchLocation({ true }, { true }, { fine },
            { _, _ -> error("cache") }, { error("provider") }, { now })
        assertEquals(fine.coordinate, result.coordinate)
        assertEquals(QuickSearchLocationReason.AVAILABLE, result.reason)
    }

    @Test fun coarsePermissionUsesOnlyACoarseCacheAndMissingPermissionDoesNothing() = runTest {
        val result = findQuickSearchLocation({ true }, { false }, { fine }, { precise, _ ->
            assertFalse(precise)
            coarse
        }, { error("provider") }, { now })
        assertEquals(coarse.coordinate, result.coordinate)
        assertEquals(QuickSearchLocationReason.AVAILABLE, result.reason)
        val denied = findQuickSearchLocation({ false }, { false }, { error("visible") },
            { _, _ -> error("cache") }, { error("provider") }, { now })
        assertUnavailable(QuickSearchLocationReason.NO_PERMISSION, denied)
    }

    @Test fun fineCacheMissOrPermissionDowngradeCanUseAFreshCoarseCache() = runTest {
        for (downgrade in listOf(false, true)) {
            var finePermission = true
            val granularities = mutableListOf<Boolean>()
            val result = findQuickSearchLocation({ true }, { finePermission }, { null }, { precise, _ ->
                granularities.add(precise)
                if (!precise) coarse else if (downgrade) {
                    finePermission = false
                    fine.copy(recordedAt = now)
                } else null
            }, { error("coarse cache should finish before live lookup") }, { now })
            assertEquals(listOf(true, false), granularities)
            assertEquals(coarse.coordinate, result.coordinate)
            assertEquals(QuickSearchLocationReason.AVAILABLE, result.reason)
        }
    }

    @Test fun observedStaleCacheAndInvalidOrMissingMeasurementAreDifferent() = runTest {
        val stale = findQuickSearchLocation({ true }, { false }, { null }, { _, onStale ->
            onStale()
            null
        }, { null }, { now })
        assertUnavailable(QuickSearchLocationReason.STALE, stale)
        val staleByRecordedTime = findQuickSearchLocation({ true }, { true }, { fine.copy(recordedAt = now - 60_001) },
            { _, _ -> null }, { null }, { now })
        assertUnavailable(QuickSearchLocationReason.STALE, staleByRecordedTime)

        val unusable = findQuickSearchLocation({ true }, { false }, { null }, { _, _ -> coarse.copy(recordedAt = now + 1) },
            { coarse.copy(accuracyMeters = Float.POSITIVE_INFINITY) }, { now })
        assertUnavailable(QuickSearchLocationReason.NO_USABLE_FIX, unusable)
    }

    @Test fun androidCacheAgeKeepsTheExactSixtySecondBoundary() {
        val nowNanos = 100_000_000_000L
        assertEquals(QuickSearchLocationReason.AVAILABLE, quickSearchCacheAge(40_000_000_000L, nowNanos))
        assertEquals(QuickSearchLocationReason.STALE, quickSearchCacheAge(39_999_999_999L, nowNanos))
        assertEquals(QuickSearchLocationReason.NO_USABLE_FIX, quickSearchCacheAge(0L, nowNanos))
        assertEquals(QuickSearchLocationReason.NO_USABLE_FIX, quickSearchCacheAge(nowNanos + 1L, nowNanos))
    }

    @Test fun staleAndFutureFixesFallBackToAtMostFiveSecondsOfApproximation() = runTest {
        val result = findQuickSearchLocation({ true }, { true },
            { fine.copy(recordedAt = now - 60_001) }, { _, _ -> delay(300); coarse.copy(recordedAt = now + 1) },
            { delay(5_001); coarse }, { now + testScheduler.currentTime })
        assertUnavailable(QuickSearchLocationReason.TIMEOUT, result)
        assertEquals(5_000L, testScheduler.currentTime)
    }

    @Test fun approximateFixSucceedsOnlyWhilePermissionIsStillPresent() = runTest {
        var allowed = true
        assertEquals(coarse.coordinate, findQuickSearchLocation({ allowed }, { false }, { null },
            { _, _ -> null }, { coarse }, { now }).coordinate)
        val revoked = findQuickSearchLocation({ allowed }, { false }, { null }, { _, _ -> null },
            { allowed = false; coarse }, { now })
        assertUnavailable(QuickSearchLocationReason.NO_PERMISSION, revoked)
    }

    @Test fun cancellingTheSubmissionCancelsLocationWithoutReturningFallback() = runTest {
        var cancelled = false
        val job = launch {
            findQuickSearchLocation({ true }, { false }, { null }, { _, _ -> null }, {
                try { awaitCancellation() } finally { cancelled = true }
            }, { now })
            fail("cancelled location must not return a fallback")
        }
        testScheduler.runCurrent()
        job.cancelAndJoin()
        assertTrue(cancelled)
    }

    private fun assertUnavailable(reason: QuickSearchLocationReason, result: QuickSearchLocationResult) {
        assertEquals(reason, result.reason)
        assertNull(result.coordinate)
    }
}
