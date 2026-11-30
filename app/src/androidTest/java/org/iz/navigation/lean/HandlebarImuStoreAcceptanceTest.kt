package org.iz.navigation.lean

import android.content.Context
import androidx.core.content.FileProvider
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.iz.navigation.BuildConfig
import org.iz.navigation.data.DiaryBackup
import org.iz.navigation.data.DiaryDatabase
import org.iz.navigation.data.DiaryRepository
import org.iz.navigation.data.Journey
import org.iz.navigation.data.Transport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HandlebarImuStoreAcceptanceTest {
    @Test fun recordedSensorPeakSurvivesAnalysisAndZipWithoutLocation() = runBlocking(Dispatchers.IO) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(BuildConfig.HANDLEBAR_IMU_REPORT && context.packageName == "org.iz.navigation.qagidonimu20261201")
        val source = Room.inMemoryDatabaseBuilder(context, DiaryDatabase::class.java).build()
        val restored = Room.inMemoryDatabaseBuilder(context, DiaryDatabase::class.java).build()
        try {
            val (fixture, records) = handlebarImuBridgedTurn()
            val end = requireNotNull(fixture.endedAtElapsedNanos)
            val trip = Journey(transport = Transport.MOTORCYCLE, startedAt = fixture.startedAtUtc)
            source.diaryDao().save(trip)
            val store = LeanStore(context, source)
            val token = requireNotNull(store.begin(trip.id, fixture.calibration, fixture.bootId,
                fixture.startedAtUtc, fixture.startedAtElapsedNanos))
            records.chunked(300).forEach { assertTrue(store.append(token, it)) }
            store.seal(token, end)
            source.diaryDao().save(trip.copy(endedAt = trip.startedAt + (end - fixture.startedAtElapsedNanos) / 1_000_000))
            // The same entry point used by PostJourneyAnalysis selects the report algorithm.
            store.processPending(LeanEstimatorV1()) {}
            val report = requireNotNull(store.observeReport(trip.id).first().handlebar)
            assertFalse(report.pending)
            assertEquals(setOf(HandlebarImuEstimator.VERSION), report.algorithmVersions)
            assertTrue(report.validMillis in 1..report.observedMillis)
            assertTrue(report.leftDegrees != null || report.rightDegrees != null)
            val bridge = report.curves.first { it.imuSource == LeanImuSource.IMU_BRIDGED }
            assertNull(bridge.latitude)
            assertNull(bridge.longitude)
            assertTrue(source.leanDao().chunkInfos(token.id).isEmpty())
            roundTrip(context, source, restored)
            assertEquals(report, LeanStore(context, restored).observeReport(trip.id).first().handlebar)
        } finally {
            restored.close()
            source.close()
        }
    }

    private suspend fun roundTrip(context: Context, source: DiaryDatabase, restored: DiaryDatabase) {
        val directory = File(context.cacheDir, "camera")
        check(directory.mkdirs() || directory.isDirectory)
        val archive = File.createTempFile("imu-qa-", ".zip", directory)
        try {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", archive)
            DiaryBackup(context, DiaryRepository(context, source)).exportTo(uri)
            DiaryBackup(context, DiaryRepository(context, restored)).importFrom(uri)
        } finally {
            archive.delete()
        }
    }
}
