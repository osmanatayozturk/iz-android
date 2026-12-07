package org.iz.navigation.integration

import org.iz.navigation.navigation.QuickSearchLocationReason

internal enum class DirectionsSearchService { NOMINATIM_FIRST, NOMINATIM_CONTINUATION, NOMINATIM_BOUNDED, OVERPASS, PHOTON }

internal enum class DirectionsSearchResult { RESULTS, EMPTY, INCOMPLETE, FAILED }

internal data class DirectionsSearchAttempt(
    val service: DirectionsSearchService,
    val fromCache: Boolean,
    val rawCount: Int?,
    val filteredCount: Int?,
    val failure: NearbyFailure? = null,
)

/** A single submission's counts and decisions. Contains no query, coordinates, endpoint or place identity. */
internal data class DirectionsSearchDiagnostic(
    val hasLocation: Boolean,
    val hasViewbox: Boolean,
    val attempts: List<DirectionsSearchAttempt>,
    val result: DirectionsSearchResult,
    val resultCount: Int,
    val locationReason: QuickSearchLocationReason? = null,
)

internal class DirectionsSearchProbe {
    var hasLocation = false
    var hasViewbox = false
    var partialSearchFailed = false
    private val attempts = mutableListOf<Read>()

    fun start(service: DirectionsSearchService) = Read(service).also { attempts.add(it) }

    fun snapshot(result: DirectionsSearchResult, count: Int): DirectionsSearchDiagnostic {
        val outcome = if (partialSearchFailed && (result == DirectionsSearchResult.RESULTS ||
                result == DirectionsSearchResult.EMPTY)) DirectionsSearchResult.INCOMPLETE else result
        return DirectionsSearchDiagnostic(hasLocation, hasViewbox, attempts.map(Read::snapshot), outcome, count)
    }

    class Read(private val service: DirectionsSearchService) {
        private var failure: NearbyFailure? = null

        fun fail(reason: NearbyFailure) {
            failure = reason
        }
        private var fromCache = false
        private var rawCount: Int? = null
        private var filteredCount: Int? = null

        fun complete(fromCache: Boolean, rawCount: Int, filteredCount: Int) {
            this.fromCache = fromCache
            this.rawCount = rawCount
            this.filteredCount = filteredCount
        }

        fun snapshot() = DirectionsSearchAttempt(service, fromCache, rawCount, filteredCount, failure)
    }
}
