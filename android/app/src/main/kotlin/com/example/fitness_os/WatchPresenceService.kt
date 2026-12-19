package com.example.fitness_os

import android.companion.AssociationInfo
import android.companion.CompanionDeviceService
import android.companion.DevicePresenceEvent
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi

/**
 * Thin Companion Device presence bridge (Gadgetbridge-shaped).
 * Starts the short-lived sync FGS synchronously; does not run RFCOMM here.
 */
@RequiresApi(Build.VERSION_CODES.S)
class WatchPresenceService : CompanionDeviceService() {
    @RequiresApi(36)
    override fun onDevicePresenceEvent(event: DevicePresenceEvent) {
        when (event.event) {
            DevicePresenceEvent.EVENT_BLE_APPEARED,
            DevicePresenceEvent.EVENT_BT_CONNECTED,
            DevicePresenceEvent.EVENT_SELF_MANAGED_APPEARED,
            -> startSyncFgs()
            else -> Unit
        }
    }

    @Deprecated("Deprecated in Java")
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    override fun onDeviceAppeared(associationInfo: AssociationInfo) {
        startSyncFgs()
    }

    @Deprecated("Deprecated in Java")
    override fun onDeviceAppeared(address: String) {
        startSyncFgs()
    }

    @Deprecated("Deprecated in Java")
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    override fun onDeviceDisappeared(associationInfo: AssociationInfo) {
        // Leave a foreground UI socket / in-flight FGS alone.
    }

    @Deprecated("Deprecated in Java")
    override fun onDeviceDisappeared(address: String) {
        // Leave a foreground UI socket / in-flight FGS alone.
    }

    private fun startSyncFgs() {
        try {
            WatchSyncForegroundService.start(
                this,
                BackgroundSyncPolicy.presence,
            )
        } catch (e: Exception) {
            Log.w(TAG, "fgs_denied ${e.javaClass.simpleName}")
        }
    }

    companion object {
        private const val TAG = "FOS_BG"
    }
}
