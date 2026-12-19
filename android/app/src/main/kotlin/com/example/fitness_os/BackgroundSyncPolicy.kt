package com.example.fitness_os

import androidx.work.ExistingWorkPolicy

/**
 * Shared decisions for presence FGS and WorkManager backup.
 *
 * Hybrid posture: Companion Device presence may start a short-lived
 * [WatchSyncForegroundService]; WorkManager keeps scheduling and never
 * cold-promotes to FGS.
 */
object BackgroundSyncPolicy {
    const val triggerKey = "trigger"
    const val periodic = "periodic"
    const val presence = "presence"
    const val requiresNetwork = false

    /** CDS may start the short-lived connectedDevice sync FGS. */
    const val presenceStartsForegroundService = true

    /** WorkManager must never call setForeground / startForegroundService. */
    const val workerPromotesToForegroundService = false

    fun shouldStartEngine(appResumed: Boolean): Boolean = !appResumed

    /**
     * A missing payload means the entry never called done.
     * A finished entry is success even when the backend push was not ok.
     */
    fun workerResult(donePayload: Map<String, Any?>?): String {
        return if (donePayload == null) "retry" else "success"
    }

    /**
     * MainActivity / onCreate must not cancel an in-flight pass.
     */
    fun ensureTestPassEnqueuePolicy(): ExistingWorkPolicy = ExistingWorkPolicy.KEEP

    /**
     * Chain the next fast-test one-shot from inside a settling worker.
     * REPLACE cancels the running unique work (self-cancel → no dart done).
     * APPEND waits for the current attempt to finish, then applies the delay.
     */
    fun nextTestPassEnqueuePolicy(): ExistingWorkPolicy = ExistingWorkPolicy.APPEND

    /**
     * Chain after orderly done / timeout teardown.
     * Do not chain on CancellationException, UI abort, or fgs_denied.
     */
    fun shouldChainNextTestPass(
        isCancelled: Boolean,
        isAborted: Boolean = false,
        fgsDenied: Boolean = false,
    ): Boolean = !isCancelled && !isAborted && !fgsDenied

    /**
     * Classify a Dart watch-pass / done payload for notification lifecycle.
     */
    fun classifyWatchOutcome(payload: Map<String, Any?>?): WatchPassStage {
        if (payload == null) return WatchPassStage.TIMEOUT
        if (payload["aborted"] == true) return WatchPassStage.ABORTED
        val connectFailed = payload["connectFailed"] == true
        val skip = payload["skip"] as? String
        val watchSynced = payload["watchSynced"] == true
        if (connectFailed || skip == "sessionNotReady") {
            return WatchPassStage.CONNECT_FAILED
        }
        if (skip != null && !watchSynced) {
            return WatchPassStage.SOFT_SKIP
        }
        // Pipe hardFailure without connectFailed: treat as soft completion for
        // tray UX (no residual "couldn't connect"); local data may be partial.
        return WatchPassStage.SUCCESS
    }
}

enum class WatchPassStage {
    SUCCESS,
    SOFT_SKIP,
    CONNECT_FAILED,
    ABORTED,
    TIMEOUT,
}
