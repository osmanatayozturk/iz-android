package org.iz.navigation.ui

import java.net.UnknownHostException
import java.net.ConnectException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.iz.navigation.integration.NearbyCode
import org.iz.navigation.integration.NearbyFailure
import org.iz.navigation.integration.NearbyFailureException
import org.iz.navigation.integration.NearbyStage
import org.iz.navigation.integration.MapPlaceCandidate
import org.iz.navigation.integration.MapOutlineReadResult
import org.iz.navigation.data.OsmRef
import org.iz.navigation.data.OsmType
import org.iz.navigation.data.SelectedOsmPlace
import org.junit.Assert.*
import org.junit.Test

class NearbyDiagnosticsOwnerTest {
    @Test fun discoveryDeadlineClearsBusyWhilePreviousReadStillHoldsTheTransport() = runTest {
        val release = CompletableDeferred<Unit>()
        val place = SelectedOsmPlace("Late", 1.0, 2.0, OsmRef(OsmType.NODE, 1))
        val opened = mutableListOf<SelectedOsmPlace>()
        var calls = 0
        var returned = false
        val owner = PlaceInformationDiscoveryOwner(this, nearby = { _, _ ->
            if (++calls == 1) withContext(NonCancellable) {
                release.await()
                returned = true
                listOf(MapPlaceCandidate(place, "Kafe"))
            } else emptyList()
        }, onSelect = { opened += it }, identity = { "entry" }, nowMillis = { testScheduler.currentTime },
            informationAt = { _, _ -> error("Nominatim requires an explicit tap") })
        try {
            owner.tap(1.0, 2.0, 17.0); runCurrent()
            val oldToken = owner.state.generation
            advanceTimeBy(19_999); runCurrent()
            assertTrue(owner.state.busy)
            advanceTimeBy(1); runCurrent()
            assertFalse(owner.state.busy)
            assertFalse(returned)
            assertEquals(NearbyCode.ND_DISCOVERY_TIMEOUT, owner.state.diagnostic?.code)
            assertTrue(owner.state.canSearchNominatim)
            owner.retry(oldToken); runCurrent()
            assertEquals(1, calls)
            owner.retry(owner.state.generation); runCurrent()
            assertEquals(2, calls)
            val newer = owner.state
            release.complete(Unit); runCurrent()
            assertTrue(returned)
            assertEquals(newer, owner.state)
            assertTrue(opened.isEmpty())
        } finally {
            release.complete(Unit)
        }
    }

    @Test fun outlineDeadlineClearsBusyBeforeTransportCancellationReturns() = runTest {
        val cancellationStarted = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val cancellationFinished = AtomicBoolean(false)
        val building = SelectedOsmPlace("Bina", 1.0, 2.0, OsmRef(OsmType.WAY, 1))
        var outlines = 0
        val owner = PlaceInformationDiscoveryOwner(this, nearby = { _, _ ->
            listOf(MapPlaceCandidate(building, "Bina", requiresConfirmation = true))
        }, onSelect = {}, identity = { "entry" }, outline = {
            if (++outlines == 1) suspendCancellableCoroutine { read ->
                read.invokeOnCancellation {
                    cancellationStarted.complete(Unit)
                    try { release.await(5, TimeUnit.SECONDS) }
                    finally { cancellationFinished.set(true) }
                }
            } else MapOutlineReadResult(null, "Yeni sınır yanıtı")
        }, nowMillis = { testScheduler.currentTime })
        try {
            owner.tap(1.0, 2.0, 17.0); runCurrent()
            owner.choose(building, owner.state.generation); runCurrent()
            assertTrue(owner.state.outlineBusy)
            advanceTimeBy(20_000); runCurrent()
            assertFalse(owner.state.outlineBusy)
            assertTrue(owner.state.outlineRetryable)
            withContext(Dispatchers.Default) { withTimeout(5_000) { cancellationStarted.await() } }
            assertFalse(cancellationFinished.get())
            owner.retryOutline(); runCurrent()
            assertEquals(2, outlines)
            assertEquals("Yeni sınır yanıtı", owner.state.outlineMessage)
        } finally {
            release.countDown()
        }
    }

    @Test fun mirrorTransportFailureMakesNominatimAvailableOnlyOnExplicitTap() = runTest {
        val cases = listOf(
            NearbyFailure(NearbyCode.ND_CONNECTION, NearbyStage.NETWORK, server = "Overpass") to false,
            NearbyFailure(NearbyCode.ND_SERVICE_WAIT, NearbyStage.HTTP, 429, server = "Dresel") to false,
            NearbyFailure(NearbyCode.ND_LOCAL_LIMIT, NearbyStage.LIMITS, server = "Dresel") to false,
            NearbyFailure(NearbyCode.ND_CONNECTION, NearbyStage.NETWORK, server = "Dresel") to true,
            NearbyFailure(NearbyCode.ND_DNS, NearbyStage.NETWORK, server = "Dresel") to true,
            NearbyFailure(NearbyCode.ND_TLS, NearbyStage.NETWORK, server = "Dresel") to true,
        )
        var attempts = 0
        var reverseCalls = 0
        val owner = PlaceInformationDiscoveryOwner(this, nearby = { _, _ ->
            throw NearbyFailureException(cases[attempts++].first)
        }, onSelect = {}, identity = { "entry" }, informationAt = { _, _ ->
            reverseCalls++
            emptyList()
        })
        for ((_, allowed) in cases) {
            owner.tap(1.0, 2.0, 17.0); runCurrent()
            assertTrue(owner.state.retryable)
            assertEquals(allowed, owner.state.canSearchNominatim)
            assertEquals(0, reverseCalls)
        }
        owner.searchNominatim(owner.state.generation); runCurrent()
        assertEquals(1, reverseCalls)
    }

    @Test fun onlyTheCurrentButtonCanSendOneAlternativeReadAndClosingDiscardsItsReply() = runTest {
        val release = CompletableDeferred<Unit>()
        var calls = 0
        val opened = mutableListOf<SelectedOsmPlace>()
        val owner = PlaceInformationDiscoveryOwner(this, { _, _ -> throw java.net.SocketTimeoutException() },
            { opened += it }, { "entry" }, informationAt = { lat, lon ->
                calls++
                assertEquals(1.1, lat, 0.0)
                assertEquals(2.1, lon, 0.0)
                withContext(NonCancellable) { release.await() }
                listOf(MapPlaceCandidate(SelectedOsmPlace("Place", lat, lon, OsmRef(OsmType.NODE, 1)), "Kafe"))
            })
        owner.tap(1.0, 2.0, 17.0); runCurrent()
        val first = owner.state.generation
        assertTrue(owner.state.canSearchNominatim)
        owner.tap(1.1, 2.1, 17.0); runCurrent()
        owner.searchNominatim(first); runCurrent()
        assertEquals(0, calls)
        val current = owner.state.generation
        owner.searchNominatim(current)
        owner.searchNominatim(current); runCurrent()
        assertEquals(1, calls)
        owner.close(); release.complete(Unit); runCurrent()
        assertFalse(owner.state.open)
        assertTrue(opened.isEmpty())
    }

    @Test fun recoveredSinglePlaceOpensOnlyAfterTheUserConfirmsTheCurrentCandidate() = runTest {
        val place = SelectedOsmPlace("Cafe", 1.0, 2.0, OsmRef(OsmType.NODE, 17))
        val opened = mutableListOf<SelectedOsmPlace>()
        val owner = PlaceInformationDiscoveryOwner(this,
            { _, _ -> listOf(MapPlaceCandidate(place, "Kafe", requiresConfirmation = true)) },
            { opened.add(it) }, { "map" })
        owner.tap(1.0, 2.0, 17.0)
        runCurrent()
        assertTrue(owner.state.open)
        assertNull(owner.state.selectedRef)
        owner.openInformation()
        assertTrue(opened.isEmpty())
        owner.choose(place, owner.state.generation)
        assertTrue(opened.isEmpty())
        owner.openInformation()
        assertEquals(listOf(place), opened)
    }

    @Test fun failedDnsAttemptHasSafeDiagnosticWithoutRetainingRawException() = runTest {
        val secret = "private-account https://secret.invalid/?token=secret 39.12345,32.98765"
        var calls = 0
        val owner = PlaceInformationDiscoveryOwner(this,
            { _, _ -> calls++; throw UnknownHostException(secret) },
            { fail("A failed request must not open information") }, { "entry" })
        owner.tap(0.0, 0.0, 17.0)
        runCurrent()
        assertEquals(1, calls)
        assertTrue(owner.state.retryable)
        assertFalse(owner.state.busy)
        // This assertion can run against the unmodified baseline: RED must be missing
        // diagnosis, rather than an unresolved symbol/compiler failure.
        val getter = owner.state.javaClass.methods.singleOrNull { it.name == "getDiagnostic" }
        assertNotNull("A failed nearby attempt must expose a safe request-scoped diagnostic", getter)
        val diagnostic = requireNotNull(getter).invoke(owner.state)
        assertNotNull(diagnostic)
        assertEquals("ND_DNS", diagnostic.javaClass.getMethod("getCode").invoke(diagnostic).toString())
        assertTrue((diagnostic.javaClass.getMethod("getElapsedMillis").invoke(diagnostic) as Long) >= 0)
        assertFalse(diagnostic.toString().contains(secret))
        assertFalse(diagnostic.javaClass.declaredFields.any { Throwable::class.java.isAssignableFrom(it.type) })
    }

    @Test fun explicitRetryClearsOldDiagnosisAndMakesExactlyOneNewRead() = runTest {
        var calls = 0
        var clock = 1_000L
        val next = CompletableDeferred<Unit>()
        val owner = PlaceInformationDiscoveryOwner(this, { _, _ ->
            calls++
            if (calls == 2) next.await()
            clock += 125
            throw UnknownHostException("private")
        }, {}, { "same" }, nowMillis = { clock })
        owner.tap(0.0, 0.0, 17.0); runCurrent()
        assertEquals(125L, owner.state.diagnostic!!.elapsedMillis)
        advanceTimeBy(60_000); runCurrent()
        assertEquals(1, calls)
        owner.retry()
        assertNull(owner.state.diagnostic)
        assertTrue(owner.state.busy)
        runCurrent(); assertEquals(2, calls)
        owner.retry(); runCurrent(); assertEquals(2, calls)
        next.complete(Unit); runCurrent()
        assertEquals(NearbyCode.ND_DNS, owner.state.diagnostic!!.code)
        owner.close()
        assertNull(owner.state.diagnostic)
        assertFalse(owner.state.open)
    }

    @Test fun staleNonCancellableFailureCannotReplaceLatestDiagnosis() = runTest {
        val late = CompletableDeferred<Unit>()
        var reads = 0
        val owner = PlaceInformationDiscoveryOwner(this, { _, _ ->
            if (++reads == 1) withContext(NonCancellable) { late.await(); throw UnknownHostException("old private error") }
            throw ConnectException("new private error")
        }, {}, { "same" })
        owner.tap(0.0, 0.0, 17.0); runCurrent()
        owner.tap(1.0, 1.0, 17.0); runCurrent()
        val newest = owner.state
        assertEquals(NearbyCode.ND_CONNECTION, newest.diagnostic!!.code)
        late.complete(Unit); runCurrent()
        assertEquals(newest, owner.state)
    }

    @Test fun cancellationAndIdentityChangeDoNotBecomeDiagnosticErrors() = runTest {
        var identity = "first"
        val late = CompletableDeferred<Unit>()
        val owner = PlaceInformationDiscoveryOwner(this, { _, _ ->
            withContext(NonCancellable) { late.await(); throw UnknownHostException("private") }
        }, {}, { identity })
        owner.tap(0.0, 0.0, 17.0); runCurrent()
        identity = "second"
        late.complete(Unit); runCurrent()
        assertNull(owner.state.diagnostic)
        assertNull(owner.state.message)
        assertFalse(owner.state.retryable)
        val cancelled = PlaceInformationDiscoveryOwner(this, { _, _ -> throw CancellationException("private") }, {}, { null })
        cancelled.tap(0.0, 0.0, 17.0); runCurrent()
        assertNull(cancelled.state.diagnostic)
        assertFalse(cancelled.state.retryable)
        val pending = PlaceInformationDiscoveryOwner(this, { _, _ -> awaitCancellation() }, {}, { null })
        pending.tap(0.0, 0.0, 17.0); runCurrent(); pending.close(); runCurrent()
        assertNull(pending.state.diagnostic)
        assertFalse(pending.state.open)
    }

    @Test fun existingTwentySecondDeadlineGetsSafeCodeWithoutAutomaticRetry() = runTest {
        var calls = 0
        val owner = PlaceInformationDiscoveryOwner(this, { _, _ -> calls++; awaitCancellation() }, {}, { null },
            nowMillis = { testScheduler.currentTime })
        owner.tap(0.0, 0.0, 17.0); runCurrent()
        advanceTimeBy(19_999); runCurrent(); assertTrue(owner.state.busy)
        advanceTimeBy(1); runCurrent()
        assertEquals(NearbyCode.ND_DISCOVERY_TIMEOUT, owner.state.diagnostic!!.code)
        assertEquals(20_000L, owner.state.diagnostic!!.elapsedMillis)
        assertTrue(owner.state.retryable)
        advanceTimeBy(60_000); runCurrent(); assertEquals(1, calls)
    }
}
