package com.example.fitness_os

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import com.example.fitness_os.huawei.HuaweiBtPlugin
import io.flutter.FlutterInjector
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.embedding.engine.dart.DartExecutor
import io.flutter.plugin.common.MethodChannel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * One headless Flutter watch pass shared by [WatchSyncForegroundService] and
 * [BackgroundSyncWorker]. Process-wide registry prevents dual RFCOMM engines.
 */
class WatchPassRunner(
    private val appContext: Context,
    private val triggerName: String,
    private val holdWakeLock: Boolean,
    private val onWatchFinished: ((WatchPassStage, Map<String, Any?>) -> Unit)? = null,
) {
    @Volatile
    private var syncChannel: MethodChannel? = null

    @Volatile
    private var huaweiPlugin: HuaweiBtPlugin? = null

    @Volatile
    private var aborted = false

    fun abort() {
        aborted = true
        mainHandler.post {
            huaweiPlugin?.forceDisconnect()
            syncChannel?.invokeMethod("abort", null)
        }
    }

    suspend fun run(): WatchPassRunResult {
        if (!WatchPassRegistry.tryBegin(this)) {
            Log.i(TAG, "skip — pass already in flight trigger=$triggerName")
            return WatchPassRunResult(
                stage = WatchPassStage.SOFT_SKIP,
                payload = mapOf(
                    "ok" to true,
                    "watchSynced" to false,
                    "pushed" to 0,
                    "skip" to "syncBusy",
                    "aborted" to false,
                    "hardFailure" to false,
                ),
                claimed = false,
            )
        }

        var engine: FlutterEngine? = null
        val doneDeferred = CompletableDeferred<Map<String, Any?>>()
        val wakeLock = if (holdWakeLock) {
            (
                appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
                ).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "fitness_os:bg_watch").apply {
                setReferenceCounted(false)
            }
        } else {
            null
        }

        try {
            wakeLock?.acquire(SYNC_TIMEOUT_MS)
            Log.i(TAG, "start trigger=$triggerName wakeLock=${holdWakeLock}")

            withContext(Dispatchers.Main) {
                val loader = FlutterInjector.instance().flutterLoader()
                loader.startInitialization(appContext)
                loader.ensureInitializationComplete(appContext, null)

                engine = FlutterEngine(appContext)
                val huawei = HuaweiBtPlugin(appContext) { null }
                huawei.register(engine!!)
                huaweiPlugin = huawei

                val channel = MethodChannel(
                    engine!!.dartExecutor.binaryMessenger,
                    CHANNEL,
                )
                syncChannel = channel
                channel.setMethodCallHandler { call, result ->
                    when (call.method) {
                        "done" -> {
                            @Suppress("UNCHECKED_CAST")
                            val payload =
                                (call.arguments as? Map<String, Any?>) ?: emptyMap()
                            if (!doneDeferred.isCompleted) {
                                doneDeferred.complete(payload)
                            }
                            result.success(null)
                        }
                        "watchPassFinished" -> {
                            @Suppress("UNCHECKED_CAST")
                            val payload =
                                (call.arguments as? Map<String, Any?>) ?: emptyMap()
                            val stage = BackgroundSyncPolicy.classifyWatchOutcome(payload)
                            Log.i(TAG, "watchPassFinished stage=$stage")
                            onWatchFinished?.invoke(stage, payload)
                            result.success(null)
                        }
                        "trigger" -> result.success(triggerName)
                        "appResumed" -> result.success(AppForeground.isResumed)
                        else -> result.notImplemented()
                    }
                }

                val entrypoint = DartExecutor.DartEntrypoint(
                    loader.findAppBundlePath(),
                    DART_ENTRYPOINT,
                )
                engine!!.dartExecutor.executeDartEntrypoint(entrypoint)
            }

            val payload = withTimeoutOrNull(SYNC_TIMEOUT_MS) {
                doneDeferred.await()
            }
            val stage = when {
                aborted -> WatchPassStage.ABORTED
                else -> BackgroundSyncPolicy.classifyWatchOutcome(payload)
            }
            when (stage) {
                WatchPassStage.TIMEOUT ->
                    Log.w(TAG, "done FAIL stage=timeout trigger=$triggerName")
                WatchPassStage.CONNECT_FAILED ->
                    Log.w(TAG, "done stage=connect_failed payload=$payload")
                WatchPassStage.ABORTED ->
                    Log.i(TAG, "done stage=abort trigger=$triggerName")
                else ->
                    Log.i(TAG, "done stage=$stage payload=$payload")
            }
            return WatchPassRunResult(stage = stage, payload = payload, claimed = true)
        } finally {
            syncChannel = null
            huaweiPlugin = null
            withContext(Dispatchers.Main) {
                engine?.destroy()
            }
            if (wakeLock?.isHeld == true) {
                wakeLock.release()
            }
            WatchPassRegistry.end(this)
        }
    }

    companion object {
        private const val TAG = "FOS_BG"
        private const val CHANNEL = "fathom/background_sync"
        private const val DART_ENTRYPOINT = "backgroundSyncMain"
        const val SYNC_TIMEOUT_MS = 8 * 60 * 1000L

        private val mainHandler = Handler(Looper.getMainLooper())
    }
}

data class WatchPassRunResult(
    val stage: WatchPassStage,
    val payload: Map<String, Any?>?,
    val claimed: Boolean,
)

/**
 * Process-wide gate so CDS, Worker, and UI abort share one RFCOMM pass.
 */
object WatchPassRegistry {
    @Volatile
    private var active: WatchPassRunner? = null

    fun isInFlight(): Boolean = active != null

    @Synchronized
    fun tryBegin(runner: WatchPassRunner): Boolean {
        if (active != null) return false
        active = runner
        return true
    }

    @Synchronized
    fun end(runner: WatchPassRunner) {
        if (active === runner) {
            active = null
        }
    }

    fun abortIfRunning() {
        active?.abort()
    }
}
