package com.example.fitness_os

/**
 * Decisions the hourly worker and the presence wake share.
 * The watch pull is Bluetooth, so the periodic job does not require a network.
 */
object BackgroundSyncPolicy {
    const val triggerKey = "trigger"
    const val periodic = "periodic"
    const val presence = "presence"
    const val requiresNetwork = false
    const val usesForegroundService = false

    fun shouldStartEngine(appResumed: Boolean): Boolean = !appResumed

    /**
     * A missing payload means the entry never called done.
     * A finished entry is success even when the backend push was not ok.
     */
    fun workerResult(donePayload: Map<String, Any?>?): String {
        return if (donePayload == null) "retry" else "success"
    }
}
