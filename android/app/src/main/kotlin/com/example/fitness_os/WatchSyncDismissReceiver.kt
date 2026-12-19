package com.example.fitness_os

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Clears a residual watch-sync failure notification. */
class WatchSyncDismissReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != WatchSyncNotifications.ACTION_DISMISS) return
        WatchSyncNotifications.clear(context)
    }
}
