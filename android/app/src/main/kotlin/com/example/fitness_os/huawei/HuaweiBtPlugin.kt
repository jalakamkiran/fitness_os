package com.example.fitness_os.huawei

import android.Manifest
import android.app.Activity
import android.companion.AssociationRequest
import android.companion.BluetoothDeviceFilter
import android.companion.CompanionDeviceManager
import android.companion.ObservingDevicePresenceRequest
import android.content.Context
import android.content.IntentSender
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import java.util.concurrent.Executors

class HuaweiBtPlugin(
    private val appContext: Context,
    private val activityProvider: () -> Activity?,
) : MethodChannel.MethodCallHandler, EventChannel.StreamHandler {

    companion object {
        const val METHOD_CHANNEL = "fitness_os/huawei_bt"
        const val EVENT_CHANNEL = "fitness_os/huawei_bt_events"
        private const val PERMISSION_REQUEST = 4811
        private const val ASSOCIATION_REQUEST = 4812
        private val mainHandler = Handler(Looper.getMainLooper())
        private val processSyncLock = HuaweiSyncLock()
    }

    private var eventSink: EventChannel.EventSink? = null
    private var transport: RfcommTransport? = null
    private var secrets: HuaweiSecretStore? = null
    private var session: HuaweiSession? = null
    private var permissionResult: MethodChannel.Result? = null
    private val sessionIo = Executors.newSingleThreadExecutor()
    private val syncLock: HuaweiSyncLock
        get() = processSyncLock
    private var pendingAssociation: MethodChannel.Result? = null
    private var pendingAssociationMac: String? = null

    fun register(engine: FlutterEngine) {
        MethodChannel(engine.dartExecutor.binaryMessenger, METHOD_CHANNEL)
            .setMethodCallHandler(this)
        EventChannel(engine.dartExecutor.binaryMessenger, EVENT_CHANNEL)
            .setStreamHandler(this)

        secrets = HuaweiSecretStore(appContext)
        transport = RfcommTransport(appContext) { event ->
            forwardEvent(event)
        }
        session = HuaweiSession(
            transport = transport!!,
            secrets = secrets!!,
            emit = { event -> emitOnUi(event) },
            appFilesDir = { appContext.filesDir },
        )
    }

    fun dispose() {
        transport?.dispose()
        transport = null
        session = null
        secrets = null
        eventSink = null
        sessionIo.shutdownNow()
    }

    override fun onListen(arguments: Any?, events: EventChannel.EventSink?) {
        eventSink = events
        events?.success(
            mapOf(
                "type" to "adapter_state",
                "state" to (transport?.adapterState() ?: "unavailable"),
            ),
        )
    }

    override fun onCancel(arguments: Any?) {
        eventSink = null
    }

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        try {
            when (call.method) {
                "getAdapterState" -> result.success(transport?.adapterState() ?: "unavailable")
                "checkPermissions" -> result.success(hasAllPermissions())
                "requestPermissions" -> requestPermissions(result)
                "startBleDiscovery" -> {
                    ensurePermissions()
                    transport?.startBleDiscovery()
                    result.success(null)
                }
                "stopBleDiscovery" -> {
                    val emitDisconnected =
                        call.argument<Boolean>("emitDisconnected") ?: true
                    transport?.stopBleDiscovery(emitDisconnected = emitDisconnected)
                    result.success(null)
                }
                "connect" -> {
                    ensurePermissions()
                    val mac = call.argument<String>("mac")
                        ?: throw IllegalArgumentException("mac required")
                    val sdpUuid = call.argument<String>("sdpUuid")
                    transport?.connect(mac, sdpUuid)
                    result.success(null)
                }
                "authenticate" -> {
                    // Serialize on sessionIo — reject pile-up by checking transport.
                    sessionIo.execute {
                        val outcome = try {
                            if (transport?.isConnected() != true) {
                                android.util.Log.w(
                                    "FOS_HUAWEI",
                                    "authenticate skipped — not connected",
                                )
                                HuaweiSession.SessionOutcome.AuthFailed
                            } else {
                                session?.authenticate()
                            }
                        } catch (e: Exception) {
                            android.util.Log.e("FOS_HUAWEI", "authenticate error", e)
                            HuaweiSession.SessionOutcome.AuthFailed
                        }
                        mainHandler.post {
                            result.success(outcome?.name ?: "AuthFailed")
                        }
                    }
                }
                "syncWorkouts" -> {
                    val startUnix = (call.argument<Number>("startUnix")?.toLong())
                        ?: HuaweiWorkoutSync.FALLBACK_START_UNIX
                    val endUnix = (call.argument<Number>("endUnix")?.toLong())
                        ?: (System.currentTimeMillis() / 1000L)
                    val enrichStartUnix = (call.argument<Number>("enrichStartUnix")?.toLong())
                        ?: startUnix
                    if (!syncLock.tryAcquire()) {
                        result.success(
                            mapOf(
                                "status" to "busy",
                                "message" to "Another Sync is already in progress",
                                "workouts" to emptyList<Map<String, Any?>>(),
                            ),
                        )
                        return
                    }
                    sessionIo.execute {
                        val payload = try {
                            if (transport?.isConnected() != true) {
                                mapOf(
                                    "status" to "not_ready",
                                    "message" to "Not connected",
                                    "workouts" to emptyList<Map<String, Any?>>(),
                                )
                            } else {
                                session?.syncWorkouts(startUnix, endUnix, enrichStartUnix)
                                    ?: mapOf(
                                        "status" to "error",
                                        "message" to "No session",
                                        "workouts" to emptyList<Map<String, Any?>>(),
                                    )
                            }
                        } catch (e: Exception) {
                            android.util.Log.e("FOS_HUAWEI", "syncWorkouts error", e)
                            mapOf(
                                "status" to "error",
                                "message" to (e.message ?: "sync failed"),
                                "workouts" to emptyList<Map<String, Any?>>(),
                            )
                        } finally {
                            syncLock.release()
                        }
                        mainHandler.post { result.success(payload) }
                    }
                }
                "syncActivity" -> {
                    val startUnix = (call.argument<Number>("startUnix")?.toLong())
                        ?: (System.currentTimeMillis() / 1000L - 14L * 86400L)
                    val endUnix = (call.argument<Number>("endUnix")?.toLong())
                        ?: (System.currentTimeMillis() / 1000L)
                    val skipTruSleepSoft = call.argument<Boolean>("skipTruSleepSoft") ?: false
                    val skipAutoHrSoft = call.argument<Boolean>("skipAutoHrSoft") ?: false
                    if (!syncLock.tryAcquire()) {
                        result.success(
                            mapOf(
                                "status" to "busy",
                                "message" to "Another Sync is already in progress",
                                "sleepSessions" to emptyList<Map<String, Any?>>(),
                                "dailyHrSamples" to emptyList<Map<String, Any?>>(),
                                "completedContainers" to emptyList<String>(),
                                "enableSkipped" to false,
                            ),
                        )
                        return
                    }
                    sessionIo.execute {
                        val payload = try {
                            if (transport?.isConnected() != true) {
                                mapOf(
                                    "status" to "not_ready",
                                    "message" to "Not connected",
                                    "sleepSessions" to emptyList<Map<String, Any?>>(),
                                    "dailyHrSamples" to emptyList<Map<String, Any?>>(),
                                    "completedContainers" to emptyList<String>(),
                                    "enableSkipped" to false,
                                )
                            } else {
                                session?.syncActivity(
                                    startUnix,
                                    endUnix,
                                    skipTruSleepSoft = skipTruSleepSoft,
                                    skipAutoHrSoft = skipAutoHrSoft,
                                )
                                    ?: mapOf(
                                        "status" to "error",
                                        "message" to "No session",
                                        "sleepSessions" to emptyList<Map<String, Any?>>(),
                                        "dailyHrSamples" to emptyList<Map<String, Any?>>(),
                                        "completedContainers" to emptyList<String>(),
                                        "enableSkipped" to false,
                                    )
                            }
                        } catch (e: Exception) {
                            android.util.Log.e("FOS_HUAWEI", "syncActivity error", e)
                            mapOf(
                                "status" to "error",
                                "message" to (e.message ?: "sync failed"),
                                "sleepSessions" to emptyList<Map<String, Any?>>(),
                                "dailyHrSamples" to emptyList<Map<String, Any?>>(),
                                "completedContainers" to emptyList<String>(),
                                "enableSkipped" to false,
                            )
                        } finally {
                            syncLock.release()
                        }
                        mainHandler.post { result.success(payload) }
                    }
                }
                "enableAutoTracking" -> {
                    if (!syncLock.tryAcquire()) {
                        result.success(
                            mapOf(
                                "status" to "busy",
                                "message" to "Another Sync is already in progress",
                                "overall" to "none_armed",
                                "features" to emptyList<Map<String, Any?>>(),
                            ),
                        )
                        return
                    }
                    sessionIo.execute {
                        val payload = try {
                            if (transport?.isConnected() != true) {
                                mapOf(
                                    "status" to "not_ready",
                                    "message" to "Not connected",
                                    "overall" to "none_armed",
                                    "features" to emptyList<Map<String, Any?>>(),
                                )
                            } else {
                                session?.enableAutoTracking()
                                    ?: mapOf(
                                        "status" to "error",
                                        "message" to "No session",
                                        "overall" to "none_armed",
                                        "features" to emptyList<Map<String, Any?>>(),
                                    )
                            }
                        } catch (e: Exception) {
                            android.util.Log.e("FOS_HUAWEI", "enableAutoTracking error", e)
                            mapOf(
                                "status" to "error",
                                "message" to (e.message ?: "enable failed"),
                                "overall" to "none_armed",
                                "features" to emptyList<Map<String, Any?>>(),
                            )
                        } finally {
                            syncLock.release()
                        }
                        mainHandler.post { result.success(payload) }
                    }
                }
                "probePhysioCapture" -> {
                    if (!isDebuggable()) {
                        result.error(
                            "debug_only",
                            "probePhysioCapture is debug-only",
                            null,
                        )
                        return
                    }
                    val includeDict = call.argument<Boolean>("includeDict") ?: true
                    val includeSleepData = call.argument<Boolean>("includeSleepData") ?: true
                    val includePath2Intervals =
                        call.argument<Boolean>("includePath2Intervals") ?: false
                    val startUnix = (call.argument<Number>("startUnix")?.toLong())
                        ?: (System.currentTimeMillis() / 1000L - 14L * 86400L)
                    val endUnix = (call.argument<Number>("endUnix")?.toLong())
                        ?: (System.currentTimeMillis() / 1000L)
                    if (!syncLock.tryAcquire()) {
                        result.success(
                            mapOf(
                                "status" to "busy",
                                "message" to "Another Sync is already in progress",
                                "feedsProductSleepSot" to false,
                            ),
                        )
                        return
                    }
                    sessionIo.execute {
                        val payload = try {
                            if (transport?.isConnected() != true) {
                                mapOf(
                                    "status" to "not_ready",
                                    "message" to "Not connected",
                                    "feedsProductSleepSot" to false,
                                )
                            } else {
                                session?.probePhysioCapture(
                                    includeDict = includeDict,
                                    includeSleepData = includeSleepData,
                                    includePath2Intervals = includePath2Intervals,
                                    startUnix = startUnix,
                                    endUnix = endUnix,
                                ) ?: mapOf(
                                    "status" to "error",
                                    "message" to "No session",
                                    "feedsProductSleepSot" to false,
                                )
                            }
                        } catch (e: Exception) {
                            android.util.Log.e("FOS_HUAWEI", "probePhysioCapture error", e)
                            mapOf(
                                "status" to "error",
                                "message" to (e.message ?: "probe failed"),
                                "feedsProductSleepSot" to false,
                            )
                        } finally {
                            syncLock.release()
                        }
                        mainHandler.post { result.success(payload) }
                    }
                }
                "persistSleepDataCapture" -> {
                    if (!isDebuggable()) {
                        result.error(
                            "debug_only",
                            "persistSleepDataCapture is debug-only",
                            null,
                        )
                        return
                    }
                    val startUnix = (call.argument<Number>("startUnix")?.toLong())
                        ?: (System.currentTimeMillis() / 1000L - 14L * 86400L)
                    val endUnix = (call.argument<Number>("endUnix")?.toLong())
                        ?: (System.currentTimeMillis() / 1000L)
                    if (!syncLock.tryAcquire()) {
                        result.success(
                            mapOf(
                                "status" to "busy",
                                "message" to "Another Sync is already in progress",
                                "feedsProductSleepSot" to false,
                                "persisted" to false,
                            ),
                        )
                        return
                    }
                    sessionIo.execute {
                        val payload = try {
                            if (transport?.isConnected() != true) {
                                mapOf(
                                    "status" to "not_ready",
                                    "message" to "Not connected",
                                    "feedsProductSleepSot" to false,
                                    "persisted" to false,
                                )
                            } else {
                                session?.persistSleepDataCapture(
                                    startUnix = startUnix,
                                    endUnix = endUnix,
                                ) ?: mapOf(
                                    "status" to "error",
                                    "message" to "No session",
                                    "feedsProductSleepSot" to false,
                                    "persisted" to false,
                                )
                            }
                        } catch (e: Exception) {
                            android.util.Log.e("FOS_HUAWEI", "persistSleepDataCapture error", e)
                            mapOf(
                                "status" to "error",
                                "message" to (e.message ?: "persist failed"),
                                "feedsProductSleepSot" to false,
                                "persisted" to false,
                            )
                        } finally {
                            syncLock.release()
                        }
                        mainHandler.post { result.success(payload) }
                    }
                }
                "persistSleepDetailsSequenceCapture" -> {
                    if (!isDebuggable()) {
                        result.error(
                            "debug_only",
                            "persistSleepDetailsSequenceCapture is debug-only",
                            null,
                        )
                        return
                    }
                    val startUnix = (call.argument<Number>("startUnix")?.toLong())
                        ?: (System.currentTimeMillis() / 1000L - 14L * 86400L)
                    val endUnix = (call.argument<Number>("endUnix")?.toLong())
                        ?: (System.currentTimeMillis() / 1000L)
                    if (!syncLock.tryAcquire()) {
                        result.success(
                            mapOf(
                                "status" to "busy",
                                "message" to "Another Sync is already in progress",
                                "feedsProductSleepSot" to false,
                                "persisted" to false,
                            ),
                        )
                        return
                    }
                    sessionIo.execute {
                        val payload = try {
                            if (transport?.isConnected() != true) {
                                mapOf(
                                    "status" to "not_ready",
                                    "message" to "Not connected",
                                    "feedsProductSleepSot" to false,
                                    "persisted" to false,
                                )
                            } else {
                                session?.persistSleepDetailsSequenceCapture(
                                    startUnix = startUnix,
                                    endUnix = endUnix,
                                ) ?: mapOf(
                                    "status" to "error",
                                    "message" to "No session",
                                    "feedsProductSleepSot" to false,
                                    "persisted" to false,
                                )
                            }
                        } catch (e: Exception) {
                            android.util.Log.e(
                                "FOS_HUAWEI",
                                "persistSleepDetailsSequenceCapture error",
                                e,
                            )
                            mapOf(
                                "status" to "error",
                                "message" to (e.message ?: "persist failed"),
                                "feedsProductSleepSot" to false,
                                "persisted" to false,
                            )
                        } finally {
                            syncLock.release()
                        }
                        mainHandler.post { result.success(payload) }
                    }
                }
                "setAuthKey" -> {
                    val key = call.argument<String>("userId")?.trim().orEmpty()
                    when {
                        key.isEmpty() -> {
                            secrets?.setUserId(null)
                            secrets?.setPhoneMac(null)
                        }
                        HuaweiSecretStore.looksLikeMac(key) -> {
                            secrets?.setPhoneMac(key)
                            android.util.Log.i(
                                "FOS_HUAWEI",
                                "stored phone MAC override (privacy-MAC workaround)",
                            )
                        }
                        else -> secrets?.setUserId(key)
                    }
                    result.success(null)
                }
                "hasSecrets" -> result.success(secrets?.hasSecrets() == true)
                "clearSecrets" -> {
                    secrets?.clearSecrets()
                    result.success(null)
                }
                "write" -> {
                    if (!isDebuggable()) {
                        result.error("debug_only", "write(bytes) is debug-only", null)
                        return
                    }
                    val bytes = call.argument<ByteArray>("bytes")
                        ?: throw IllegalArgumentException("bytes required")
                    transport?.write(bytes)
                    result.success(null)
                }
                "disconnect" -> {
                    transport?.disconnect()
                    result.success(null)
                }
                "lastSocketSecure" -> result.success(transport?.lastSocketSecure())
                "isProcessSocketOpen" -> result.success(OpenRfcommSockets.anyOpen())
                "isProcessSyncBusy" -> result.success(syncLock.isHeld)
                "requestCompanionAssociation" -> {
                    val mac = call.argument<String>("mac")
                    if (mac.isNullOrBlank()) {
                        result.success("unavailable")
                    } else {
                        requestCompanionAssociation(mac, result)
                    }
                }
                "disassociateCompanion" -> {
                    disassociateCompanion()
                    result.success(null)
                }
                else -> result.notImplemented()
            }
        } catch (e: SecurityException) {
            result.error("permission_denied", e.message, null)
        } catch (e: IllegalStateException) {
            result.error("illegal_state", e.message, null)
        } catch (e: Exception) {
            result.error("error", e.message, null)
        }
    }

    fun onRequestPermissionsResult(
        requestCode: Int,
        grantResults: IntArray,
    ): Boolean {
        if (requestCode != PERMISSION_REQUEST) return false
        val ok = grantResults.isNotEmpty() &&
            grantResults.all { it == PackageManager.PERMISSION_GRANTED }
        permissionResult?.success(ok)
        permissionResult = null
        return true
    }

    private fun forwardEvent(event: Map<String, Any?>) {
        val type = event["type"] as? String
        if (type == "data") {
            val bytes = event["bytes"] as? ByteArray
            if (bytes != null) {
                session?.onRawBytes(bytes)
            }
        }
        emitOnUi(event)
    }

    private fun emitOnUi(event: Map<String, Any?>) {
        mainHandler.post {
            eventSink?.success(event)
        }
    }

    private fun requestPermissions(result: MethodChannel.Result) {
        if (hasAllPermissions()) {
            result.success(true)
            return
        }
        val activity = activityProvider()
            ?: run {
                result.error("no_activity", "No activity available for permission request", null)
                return
            }
        permissionResult = result
        ActivityCompat.requestPermissions(activity, requiredPermissions(), PERMISSION_REQUEST)
    }

    private fun ensurePermissions() {
        if (!hasAllPermissions()) {
            throw SecurityException("Bluetooth permissions required")
        }
    }

    private fun hasAllPermissions(): Boolean {
        return requiredPermissions().all {
            ContextCompat.checkSelfPermission(appContext, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun requiredPermissions(): Array<String> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT,
            )
        } else {
            arrayOf(
                Manifest.permission.BLUETOOTH,
                Manifest.permission.BLUETOOTH_ADMIN,
                Manifest.permission.ACCESS_FINE_LOCATION,
            )
        }
    }

    private fun isDebuggable(): Boolean {
        return (appContext.applicationInfo.flags and
            android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
    }

    fun onActivityResult(requestCode: Int, resultCode: Int): Boolean {
        if (requestCode != ASSOCIATION_REQUEST) return false
        val mac = pendingAssociationMac
        pendingAssociationMac = null
        if (resultCode == Activity.RESULT_OK) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && mac != null) {
                val manager = appContext.getSystemService(CompanionDeviceManager::class.java)
                if (manager != null) observePresence(manager, mac)
            }
            completeAssociation("accepted")
        } else {
            completeAssociation("declined")
        }
        return true
    }

    private fun requestCompanionAssociation(mac: String, result: MethodChannel.Result) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            result.success("unavailable")
            return
        }
        val activity = activityProvider()
        if (activity == null) {
            result.success("unavailable")
            return
        }
        val manager = activity.getSystemService(CompanionDeviceManager::class.java)
        if (manager == null) {
            result.success("unavailable")
            return
        }
        if (alreadyAssociated(manager, mac)) {
            observePresence(manager, mac)
            result.success("already")
            return
        }
        if (pendingAssociation != null) {
            result.success("unavailable")
            return
        }
        pendingAssociation = result
        pendingAssociationMac = mac
        val request = AssociationRequest.Builder()
            .addDeviceFilter(BluetoothDeviceFilter.Builder().setAddress(mac).build())
            .setSingleDevice(true)
            .build()
        val callback = object : CompanionDeviceManager.Callback() {
            override fun onDeviceFound(chooserLauncher: IntentSender) {
                try {
                    activity.startIntentSenderForResult(
                        chooserLauncher,
                        ASSOCIATION_REQUEST,
                        null,
                        0,
                        0,
                        0,
                    )
                } catch (_: Exception) {
                    completeAssociation("declined")
                }
            }

            override fun onFailure(error: CharSequence?) {
                completeAssociation("declined")
            }
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                manager.associate(request, activity.mainExecutor, callback)
            } else {
                @Suppress("DEPRECATION")
                manager.associate(request, callback, null)
            }
        } catch (_: Exception) {
            completeAssociation("declined")
        }
    }

    private fun completeAssociation(outcome: String) {
        mainHandler.post {
            val pending = pendingAssociation ?: return@post
            pendingAssociation = null
            pending.success(outcome)
        }
    }

    private fun alreadyAssociated(manager: CompanionDeviceManager, mac: String): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                manager.myAssociations.any { info ->
                    info.deviceMacAddress?.toString()?.equals(mac, ignoreCase = true) == true
                }
            } else {
                @Suppress("DEPRECATION")
                manager.associations.any { it.equals(mac, ignoreCase = true) }
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun observePresence(manager: CompanionDeviceManager, mac: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        try {
            if (Build.VERSION.SDK_INT >= 36) {
                val id = manager.myAssociations.firstOrNull { info ->
                    info.deviceMacAddress?.toString()?.equals(mac, ignoreCase = true) == true
                }?.id
                if (id != null) {
                    val request = ObservingDevicePresenceRequest.Builder()
                        .setAssociationId(id)
                        .build()
                    manager.startObservingDevicePresence(request)
                    return
                }
            }
            @Suppress("DEPRECATION")
            manager.startObservingDevicePresence(mac)
        } catch (_: Exception) {
            // Presence is best-effort. The hourly pass remains the guarantee.
        }
    }

    private fun disassociateCompanion() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = appContext.getSystemService(CompanionDeviceManager::class.java) ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                for (info in manager.myAssociations) {
                    manager.disassociate(info.id)
                }
            } else {
                @Suppress("DEPRECATION")
                val addresses = manager.associations.toList()
                for (address in addresses) {
                    @Suppress("DEPRECATION")
                    manager.disassociate(address)
                }
            }
        } catch (_: Exception) {
            // Forget still clears the Dart request flag.
        }
    }
}
