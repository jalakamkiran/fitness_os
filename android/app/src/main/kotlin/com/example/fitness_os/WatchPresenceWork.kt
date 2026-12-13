package com.example.fitness_os

import android.content.Context
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf

/**
 * One presence wake. A second appear while this work is queued does not start another session.
 */
object WatchPresenceWork {
    const val uniqueName = "WatchPresenceSync"

    fun enqueuePolicy(): ExistingWorkPolicy = ExistingWorkPolicy.KEEP

    fun enqueue(context: Context) {
        if (BackgroundSyncPolicy.usesForegroundService) {
            return
        }
        val request = OneTimeWorkRequestBuilder<BackgroundSyncWorker>()
            .setInputData(
                workDataOf(BackgroundSyncPolicy.triggerKey to BackgroundSyncPolicy.presence),
            )
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            uniqueName,
            enqueuePolicy(),
            request,
        )
    }
}
