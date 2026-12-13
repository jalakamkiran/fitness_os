package com.example.fitness_os

import android.companion.AssociationInfo
import android.companion.CompanionDeviceService
import android.companion.DevicePresenceEvent
import android.os.Build
import androidx.annotation.RequiresApi

/**
 * Wakes the same background pass when the associated watch appears.
 * Disappear does nothing, and this service does not post a notification.
 */
@RequiresApi(Build.VERSION_CODES.S)
class WatchPresenceService : CompanionDeviceService() {
    @RequiresApi(36)
    override fun onDevicePresenceEvent(event: DevicePresenceEvent) {
        when (event.event) {
            DevicePresenceEvent.EVENT_BLE_APPEARED,
            DevicePresenceEvent.EVENT_BT_CONNECTED,
            DevicePresenceEvent.EVENT_SELF_MANAGED_APPEARED,
            -> enqueue()
            else -> Unit
        }
    }

    @Deprecated("Deprecated in Java")
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    override fun onDeviceAppeared(associationInfo: AssociationInfo) {
        enqueue()
    }

    @Deprecated("Deprecated in Java")
    override fun onDeviceAppeared(address: String) {
        enqueue()
    }

    @Deprecated("Deprecated in Java")
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    override fun onDeviceDisappeared(associationInfo: AssociationInfo) {
        // Leave a foreground socket alone.
    }

    @Deprecated("Deprecated in Java")
    override fun onDeviceDisappeared(address: String) {
        // Leave a foreground socket alone.
    }

    private fun enqueue() {
        try {
            WatchPresenceWork.enqueue(this)
        } catch (_: Exception) {
            // Presence is best-effort. The hourly pass remains the guarantee.
        }
    }
}
