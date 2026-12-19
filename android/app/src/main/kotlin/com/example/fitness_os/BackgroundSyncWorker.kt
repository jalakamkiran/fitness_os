package com.example.fitness_os

import android.content.Context
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkRequest
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import java.util.concurrent.TimeUnit

/**
 * WorkManager schedule/backup path. Runs the shared watch pass under a wake
 * lock and never cold-promotes to FGS.
 */
class BackgroundSyncWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    private val triggerName: String =
        inputData.getString(BackgroundSyncPolicy.triggerKey)
            ?: BackgroundSyncPolicy.periodic

    override suspend fun doWork(): Result {
        // Hardcoded: never promote this worker to FGS from a cold start.
        check(!BackgroundSyncPolicy.workerPromotesToForegroundService) {
            "WM must not promote to FGS"
        }

        val result = try {
            if (!BackgroundSyncPolicy.shouldStartEngine(AppForeground.isResumed)) {
                Log.i(TAG, "skip — app resumed")
                Result.success()
            } else {
                runWatchPass()
            }
        } catch (e: CancellationException) {
            Log.w(TAG, "cancel trigger=$triggerName")
            throw e
        } catch (_: Exception) {
            Result.retry()
        }

        if (useFastTestSchedule &&
            BackgroundSyncPolicy.shouldChainNextTestPass(isCancelled = false)
        ) {
            scheduleNextTestPass(applicationContext)
            return Result.success()
        }
        return result
    }

    private suspend fun runWatchPass(): Result {
        val runner = WatchPassRunner(
            appContext = applicationContext,
            triggerName = triggerName,
            holdWakeLock = true,
        )
        val pass = runner.run()
        if (!pass.claimed) {
            return Result.success()
        }
        return if (BackgroundSyncPolicy.workerResult(pass.payload) == "retry") {
            Result.retry()
        } else {
            Result.success()
        }
    }

    companion object {
        private const val TAG = "FOS_BG"
        private const val WORK_NAME = "BackendSyncWork"
        private const val SYNC_INTERVAL_HOURS = 1L

        /**
         * TEMP for device testing. WorkManager will not honor a 2-minute
         * [PeriodicWorkRequest], so we chain one-shots instead.
         * Set false before shipping (restores hourly periodic).
         */
        const val useFastTestSchedule = true
        private const val TEST_INTERVAL_MINUTES = 2L

        fun abortIfRunning() {
            WatchPassRegistry.abortIfRunning()
        }

        fun schedule(context: Context) {
            val constraints = testConstraints()
            val wm = WorkManager.getInstance(context)
            if (useFastTestSchedule) {
                val syncWork = oneShotTestRequest(constraints)
                wm.enqueueUniqueWork(
                    WORK_NAME,
                    BackgroundSyncPolicy.ensureTestPassEnqueuePolicy(),
                    syncWork,
                )
                Log.i(TAG, "ensure one-shot in ${TEST_INTERVAL_MINUTES}m (test, keep)")
                return
            }

            val syncWork = PeriodicWorkRequestBuilder<BackgroundSyncWorker>(
                SYNC_INTERVAL_HOURS,
                TimeUnit.HOURS,
                15,
                TimeUnit.MINUTES,
            )
                .setConstraints(constraints)
                .setBackoffCriteria(
                    BackoffPolicy.EXPONENTIAL,
                    WorkRequest.MIN_BACKOFF_MILLIS,
                    TimeUnit.MILLISECONDS,
                )
                .build()

            wm.enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                syncWork,
            )
        }

        /** After a test pass settles — enqueue the next delayed one-shot. */
        fun scheduleNextTestPass(context: Context) {
            if (!useFastTestSchedule) {
                schedule(context)
                return
            }
            val constraints = testConstraints()
            val syncWork = oneShotTestRequest(constraints)
            WorkManager.getInstance(context).enqueueUniqueWork(
                WORK_NAME,
                BackgroundSyncPolicy.nextTestPassEnqueuePolicy(),
                syncWork,
            )
            Log.i(TAG, "scheduled next one-shot in ${TEST_INTERVAL_MINUTES}m (test)")
        }

        private fun testConstraints(): Constraints {
            return if (BackgroundSyncPolicy.requiresNetwork) {
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
            } else {
                Constraints.Builder().build()
            }
        }

        private fun oneShotTestRequest(constraints: Constraints) =
            OneTimeWorkRequestBuilder<BackgroundSyncWorker>()
                .setInitialDelay(TEST_INTERVAL_MINUTES, TimeUnit.MINUTES)
                .setConstraints(constraints)
                .setBackoffCriteria(
                    BackoffPolicy.EXPONENTIAL,
                    WorkRequest.MIN_BACKOFF_MILLIS,
                    TimeUnit.MILLISECONDS,
                )
                .build()

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
        }
    }
}
