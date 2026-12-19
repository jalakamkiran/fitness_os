package com.example.fitness_os

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Short-lived connectedDevice FGS that owns the RFCOMM/HiChain pass and local
 * persist. Backend upload may finish after foreground detach (R9).
 */
class WatchSyncForegroundService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var passJob: Job? = null

    @Volatile
    private var aborted = false

    @Volatile
    private var foregroundDetached = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_ABORT) {
            aborted = true
            WatchPassRegistry.abortIfRunning()
            // If a pass is running, let it tear down and clear as abort.
            if (passJob?.isActive != true) {
                clearAndStop()
            }
            return START_NOT_STICKY
        }

        val trigger = intent?.getStringExtra(EXTRA_TRIGGER)
            ?: BackgroundSyncPolicy.presence

        if (passJob?.isActive == true) {
            Log.i(TAG, "skip — FGS pass already running")
            return START_NOT_STICKY
        }

        if (!BackgroundSyncPolicy.shouldStartEngine(AppForeground.isResumed)) {
            Log.i(TAG, "skip — app resumed")
            stopSelf()
            return START_NOT_STICKY
        }

        WatchSyncNotifications.ensureChannel(this)
        val syncing = WatchSyncNotifications.syncing(this)
        try {
            ServiceCompat.startForeground(
                this,
                WatchSyncNotifications.NOTIFICATION_ID,
                syncing,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            )
            Log.i(TAG, "startForeground ok trigger=$trigger")
        } catch (e: Exception) {
            Log.w(TAG, "fgs_notification_limited ${e.javaClass.simpleName}")
            try {
                startForeground(WatchSyncNotifications.NOTIFICATION_ID, syncing)
            } catch (inner: Exception) {
                Log.w(TAG, "startForeground failed ${inner.javaClass.simpleName}")
                stopSelf()
                return START_NOT_STICKY
            }
        }

        passJob = scope.launch {
            val runner = WatchPassRunner(
                appContext = applicationContext,
                triggerName = trigger,
                holdWakeLock = false,
                onWatchFinished = { stage, _ -> handleWatchFinished(stage) },
            )
            val result = try {
                runner.run()
            } catch (e: Exception) {
                Log.w(TAG, "pass threw ${e.javaClass.simpleName}")
                WatchPassRunResult(
                    stage = WatchPassStage.CONNECT_FAILED,
                    payload = null,
                    claimed = true,
                )
            }

            if (!foregroundDetached) {
                handleWatchFinished(result.stage)
            }

            val chain = BackgroundSyncPolicy.shouldChainNextTestPass(
                isCancelled = false,
                isAborted = aborted || result.stage == WatchPassStage.ABORTED,
            )
            if (chain && BackgroundSyncWorker.useFastTestSchedule) {
                BackgroundSyncWorker.scheduleNextTestPass(applicationContext)
            }

            stopSelf()
        }

        return START_NOT_STICKY
    }

    private fun handleWatchFinished(stage: WatchPassStage) {
        if (foregroundDetached) return
        foregroundDetached = true
        when (stage) {
            WatchPassStage.SUCCESS, WatchPassStage.SOFT_SKIP -> {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                WatchSyncNotifications.clear(this)
                Log.i(TAG, "foreground detach stage=$stage cleared")
            }
            WatchPassStage.ABORTED -> {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                WatchSyncNotifications.clear(this)
                Log.i(TAG, "foreground detach stage=abort cleared")
            }
            WatchPassStage.CONNECT_FAILED -> {
                val failure = WatchSyncNotifications.connectFailed(this)
                WatchSyncNotifications.postResidual(this, failure)
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_DETACH)
                Log.w(TAG, "foreground detach stage=connect_failed residual=true")
            }
            WatchPassStage.TIMEOUT -> {
                val failure = WatchSyncNotifications.timedOut(this)
                WatchSyncNotifications.postResidual(this, failure)
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_DETACH)
                Log.w(TAG, "foreground detach stage=timeout residual=true")
            }
        }
    }

    private fun clearAndStop() {
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {
        }
        WatchSyncNotifications.clear(this)
        stopSelf()
    }

    override fun onDestroy() {
        passJob?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "FOS_BG"
        const val EXTRA_TRIGGER = "trigger"
        const val ACTION_ABORT = "com.example.fitness_os.WATCH_SYNC_ABORT"

        fun start(context: Context, trigger: String) {
            if (!BackgroundSyncPolicy.presenceStartsForegroundService) {
                Log.i(TAG, "presence FGS disabled by policy")
                return
            }
            if (!BackgroundSyncPolicy.shouldStartEngine(AppForeground.isResumed)) {
                Log.i(TAG, "presence skip — app resumed")
                return
            }
            if (WatchPassRegistry.isInFlight()) {
                Log.i(TAG, "presence skip — pass in flight")
                return
            }
            val intent = Intent(context, WatchSyncForegroundService::class.java).apply {
                putExtra(EXTRA_TRIGGER, trigger)
            }
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (e: Exception) {
                Log.w(TAG, "fgs_denied ${e.javaClass.simpleName}: ${e.message}")
            }
        }

        fun abort(context: Context) {
            val intent = Intent(context, WatchSyncForegroundService::class.java).apply {
                action = ACTION_ABORT
            }
            try {
                context.startService(intent)
            } catch (_: Exception) {
                // Service may already be gone.
            }
            WatchPassRegistry.abortIfRunning()
        }
    }
}
