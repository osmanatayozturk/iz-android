package org.iz.navigation.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.iz.navigation.data.Journey
import org.iz.navigation.data.Transport
import org.iz.navigation.lean.LeanCurveResult
import org.iz.navigation.lean.LeanImuSource
import org.iz.navigation.lean.LeanJourneyReport
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LeanHandlebarImuReportTest {
    @get:Rule val compose = createComposeRule()

    private val journey = Journey(transport = Transport.MOTORCYCLE, startedAt = 1_000L, endedAt = 20_000L)
    private val emptyReport = LeanJourneyReport(false, null, null, 0, 0, emptySet(), emptyList(), emptySet())
    private val imuReport = emptyReport.copy(algorithmVersions = setOf("handlebar-imu-v3"), observedMillis = 8_250L)
    private val reportTag = "handlebar-lean-report"

    @Test fun showsBothPeaksAndListsTheSensorBridgedPeakWithoutARoutePoint() {
        val corrected = LeanCurveResult(1_000_000_000L, 3_000_000_000L, 24.0, null, 40.0, 30.0,
            imuSource = LeanImuSource.GNSS_CORRECTED, imuIncludesBridge = true)
        val bridged = LeanCurveResult(3_000_000_000L, 5_000_000_000L, null, 18.0, null, null,
            imuSource = LeanImuSource.IMU_BRIDGED)
        val report = emptyReport.copy(handlebar = imuReport.copy(leftDegrees = 24.0, rightDegrees = 18.0,
            validMillis = 4_125L, curves = listOf(corrected, bridged)))
        compose.setContent {
            IzTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    LeanJourneyReportContent(journey, report)
                }
            }
        }

        compose.onNodeWithTag("$reportTag-imu-v3").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("$reportTag-imu-coverage")
            .assertTextEquals("Geçerli kapsam 4,125 sn / gözlenen 8,25 sn")
        compose.onNodeWithText("En büyük geçerli sol tahmin: 24°").assertExists()
        compose.onNodeWithText("En büyük geçerli sağ tahmin: 18°").assertExists()
        compose.onNodeWithText("Gidon virajlarını göster (2)").performScrollTo().performClick()
        val list = compose.onNodeWithTag("$reportTag-curve-list").performScrollTo()
        val gpsRow = hasTestTag("$reportTag-curve-0")
        list.performScrollToNode(gpsRow)
        compose.onNode(hasAnyAncestor(gpsRow) and hasText("GPS ile düzeltilen tahmin")).assertExists()
        val bridgeNote = hasText("Virajın bir bölümü sensörle tamamlandı.")
        compose.onNode(hasAnyAncestor(gpsRow) and bridgeNote).assertExists()
        val routePoint = hasText("Rota noktası", substring = true)
        compose.onNode(hasAnyAncestor(gpsRow) and routePoint).assertExists()

        val imuRow = hasTestTag("$reportTag-curve-1")
        list.performScrollToNode(imuRow)
        compose.onNode(hasAnyAncestor(imuRow) and hasText("Sensörle tamamlanan tepe")).assertExists()
        compose.onNode(hasAnyAncestor(imuRow) and bridgeNote).assertDoesNotExist()
        compose.onNode(hasAnyAncestor(imuRow) and hasText("Sağ 18°", substring = true)).assertExists()
        compose.onNode(hasAnyAncestor(imuRow) and routePoint).assertDoesNotExist()
    }

    @Test fun showsTheLongestRecordedRejectionAndLeavesMissingReasonAndLegacyAlone() {
        var report by mutableStateOf(emptyReport.copy(handlebar = imuReport.copy(
            imuRejectMillis = linkedMapOf("GPS_GAP" to 250L, "GYRO_GAP" to 1_501L),
        )))
        compose.setContent {
            IzTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    LeanJourneyReportContent(journey, report)
                }
            }
        }

        compose.onNodeWithText("Sürüş sonu yatış tahmini üretilemedi.").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("$reportTag-imu-coverage").assertTextEquals("Geçerli kapsam 0 sn / gözlenen 8,25 sn")
        val gyro = compose.onNodeWithTag("$reportTag-imu-reason-GYRO_GAP")
        gyro.assertTextEquals("Elenen bölümlerde baskın neden · Jiroskop ölçümlerinde kesinti · 1,501 sn")
        compose.onNodeWithTag("$reportTag-imu-reason-GPS_GAP").assertDoesNotExist()
        compose.onNodeWithTag("$reportTag-curves").assertDoesNotExist()

        compose.runOnIdle { report = emptyReport.copy(handlebar = imuReport) }
        gyro.assertDoesNotExist()
        compose.onNodeWithText("Elenen bölümlerde baskın neden", substring = true).assertDoesNotExist()

        compose.runOnIdle {
            report = emptyReport.copy(handlebar = imuReport.copy(validMillis = 500L,
                imuRejectMillis = mapOf("MOUNT_SHIFT" to 250L)))
        }
        compose.onNodeWithText("Geçerli kapsamda listelenecek viraj bulunamadı.").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Sürüş sonu yatış tahmini üretilemedi.").assertDoesNotExist()
        compose.onNodeWithTag("$reportTag-imu-coverage").assertTextEquals("Geçerli kapsam 0,5 sn / gözlenen 8,25 sn")
        compose.onNodeWithTag("$reportTag-imu-reason-MOUNT_SHIFT")
            .assertTextEquals("Elenen bölümlerde baskın neden · Telefonun sabit montajıyla uyuşmayan hareket · 0,25 sn")
        compose.onNodeWithTag("$reportTag-curves").assertDoesNotExist()

        compose.runOnIdle { report = emptyReport.copy(handlebar = emptyReport) }
        compose.onNodeWithTag("$reportTag-imu-v3").assertDoesNotExist()
        compose.onNodeWithTag("$reportTag-imu-coverage").assertDoesNotExist()
        compose.onNodeWithText("Kullanılabilir yatış tahmini yok. Önceki yolculuklara sonradan değer eklenmez.").assertExists()
    }
}
