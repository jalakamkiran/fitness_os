package com.example.fitness_os

import android.content.Context
import androidx.work.ExistingWorkPolicy

/**
 * Legacy presence→WM enqueue path. Presence now starts
 * [WatchSyncForegroundService] directly; this remains for tests / diagnostics
 * and is not the product primary path.
 */
object WatchPresenceWork {
    const val uniqueName = "WatchPresenceSync"

    fun enqueuePolicy(): ExistingWorkPolicy = ExistingWorkPolicy.KEEP

    @Deprecated(
        message = "Presence starts WatchSyncForegroundService directly",
        replaceWith = ReplaceWith("WatchSyncForegroundService.start(context, BackgroundSyncPolicy.presence)"),
    )
    fun enqueue(context: Context) {
        WatchSyncForegroundService.start(context, BackgroundSyncPolicy.presence)
    }
}
