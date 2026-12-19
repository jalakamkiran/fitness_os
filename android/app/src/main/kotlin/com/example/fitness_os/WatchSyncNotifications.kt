package com.example.fitness_os

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat

/**
 * Dedicated watch-sync channel (not meal reminders).
 * Syncing is ongoing; residual failure notifications are dismissible.
 */
object WatchSyncNotifications {
    const val CHANNEL_ID = "watch_sync"
    const val NOTIFICATION_ID = 41021
    const val ACTION_DISMISS = "com.example.fitness_os.WATCH_SYNC_DISMISS"

    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val existing = manager.getNotificationChannel(CHANNEL_ID)
        if (existing != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.watch_sync_channel_name),
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = context.getString(R.string.watch_sync_channel_description)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    fun syncing(context: Context): Notification {
        ensureChannel(context)
        return baseBuilder(context)
            .setContentTitle(context.getString(R.string.watch_sync_notif_syncing))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    fun connectFailed(context: Context): Notification {
        ensureChannel(context)
        return residualBuilder(context)
            .setContentTitle(context.getString(R.string.watch_sync_notif_connect_failed))
            .build()
    }

    fun timedOut(context: Context): Notification {
        ensureChannel(context)
        return residualBuilder(context)
            .setContentTitle(context.getString(R.string.watch_sync_notif_timed_out))
            .build()
    }

    fun clear(context: Context) {
        NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID)
    }

    fun postResidual(context: Context, notification: Notification) {
        ensureChannel(context)
        try {
            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification)
        } catch (_: SecurityException) {
            // POST_NOTIFICATIONS denied — FGS may still run with limited shade visibility.
        }
    }

    private fun residualBuilder(context: Context): NotificationCompat.Builder {
        return baseBuilder(context)
            .setOngoing(false)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .addAction(
                0,
                context.getString(R.string.watch_sync_notif_dismiss),
                dismissPendingIntent(context),
            )
            .addAction(
                0,
                context.getString(R.string.watch_sync_notif_open),
                openAppPendingIntent(context),
            )
    }

    private fun baseBuilder(context: Context): NotificationCompat.Builder {
        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setContentIntent(openAppPendingIntent(context))
    }

    private fun openAppPendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            context,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun dismissPendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, WatchSyncDismissReceiver::class.java).apply {
            action = ACTION_DISMISS
        }
        return PendingIntent.getBroadcast(
            context,
            1,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}
