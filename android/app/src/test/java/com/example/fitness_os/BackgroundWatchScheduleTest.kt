package com.example.fitness_os

import androidx.work.ExistingWorkPolicy
import com.example.fitness_os.huawei.OpenRfcommSockets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    fun periodicWork_doesNotRequireNetworkOrAForegroundService() {
        assertFalse(BackgroundSyncPolicy.requiresNetwork)
        assertFalse(BackgroundSyncPolicy.usesForegroundService)
    }

    @Test
    fun twoRapidAppears_keepASingleUniqueWork() {
        assertEquals(ExistingWorkPolicy.KEEP, WatchPresenceWork.enqueuePolicy())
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
