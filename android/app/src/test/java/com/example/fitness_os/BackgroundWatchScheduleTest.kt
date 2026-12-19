package com.example.fitness_os

import androidx.work.ExistingWorkPolicy
import com.example.fitness_os.huawei.OpenRfcommSockets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BackgroundWatchScheduleTest {

    @Test
    fun resumed_doesNotStartEngine() {
        assertFalse(BackgroundSyncPolicy.shouldStartEngine(appResumed = true))
        assertTrue(BackgroundSyncPolicy.shouldStartEngine(appResumed = false))
    }

    @Test
    fun missingDone_retries_andBackendFailureDoesNot() {
        assertEquals("retry", BackgroundSyncPolicy.workerResult(null))
        assertEquals(
            "success",
            BackgroundSyncPolicy.workerResult(mapOf("ok" to false, "watchSynced" to true)),
        )
    }

    @Test
    fun hybridPolicy_allowsWmWhilePresenceMayStartFgs() {
        assertFalse(BackgroundSyncPolicy.requiresNetwork)
        assertTrue(BackgroundSyncPolicy.presenceStartsForegroundService)
        assertFalse(BackgroundSyncPolicy.workerPromotesToForegroundService)
    }

    @Test
    fun twoRapidAppears_keepASingleUniqueWork() {
        assertEquals(ExistingWorkPolicy.KEEP, WatchPresenceWork.enqueuePolicy())
    }

    @Test
    fun ensureTestPass_keepsInFlightWork() {
        assertEquals(
            ExistingWorkPolicy.KEEP,
            BackgroundSyncPolicy.ensureTestPassEnqueuePolicy(),
        )
    }

    @Test
    fun nextTestPass_appendsInsteadOfReplaceSoRunningWorkerIsNotCancelled() {
        assertEquals(
            ExistingWorkPolicy.APPEND,
            BackgroundSyncPolicy.nextTestPassEnqueuePolicy(),
        )
        assertNotEquals(
            ExistingWorkPolicy.REPLACE,
            BackgroundSyncPolicy.nextTestPassEnqueuePolicy(),
        )
    }

    @Test
    fun cancelledPass_doesNotChainNextTestShot() {
        assertFalse(BackgroundSyncPolicy.shouldChainNextTestPass(isCancelled = true))
        assertTrue(BackgroundSyncPolicy.shouldChainNextTestPass(isCancelled = false))
    }

    @Test
    fun abortAndFgsDenied_doNotChainNextTestShot() {
        assertFalse(
            BackgroundSyncPolicy.shouldChainNextTestPass(
                isCancelled = false,
                isAborted = true,
            ),
        )
        assertFalse(
            BackgroundSyncPolicy.shouldChainNextTestPass(
                isCancelled = false,
                fgsDenied = true,
            ),
        )
    }

    @Test
    fun classifyWatchOutcome_mapsPayloadToStages() {
        assertEquals(WatchPassStage.TIMEOUT, BackgroundSyncPolicy.classifyWatchOutcome(null))
        assertEquals(
            WatchPassStage.ABORTED,
            BackgroundSyncPolicy.classifyWatchOutcome(mapOf("aborted" to true)),
        )
        assertEquals(
            WatchPassStage.CONNECT_FAILED,
            BackgroundSyncPolicy.classifyWatchOutcome(
                mapOf("watchSynced" to false, "connectFailed" to true),
            ),
        )
        assertEquals(
            WatchPassStage.CONNECT_FAILED,
            BackgroundSyncPolicy.classifyWatchOutcome(
                mapOf("watchSynced" to false, "skip" to "sessionNotReady"),
            ),
        )
        assertEquals(
            WatchPassStage.SUCCESS,
            BackgroundSyncPolicy.classifyWatchOutcome(
                mapOf("watchSynced" to false, "hardFailure" to true),
            ),
        )
        assertEquals(
            WatchPassStage.SOFT_SKIP,
            BackgroundSyncPolicy.classifyWatchOutcome(
                mapOf("watchSynced" to false, "skip" to "nightGap"),
            ),
        )
        assertEquals(
            WatchPassStage.SUCCESS,
            BackgroundSyncPolicy.classifyWatchOutcome(
                mapOf("watchSynced" to true, "hardFailure" to false),
            ),
        )
    }

    @Test
    fun socketFlag_tracksOpenAndCloseWithoutGoingNegative() {
        OpenRfcommSockets.resetForTest()
        assertFalse(OpenRfcommSockets.anyOpen())
        OpenRfcommSockets.markOpen()
        assertTrue(OpenRfcommSockets.anyOpen())
        OpenRfcommSockets.markClosed()
        assertFalse(OpenRfcommSockets.anyOpen())
        OpenRfcommSockets.markClosed()
        assertFalse(OpenRfcommSockets.anyOpen())
    }
}
