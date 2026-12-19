package com.example.fitness_os

import android.content.Intent
import android.os.Bundle
import com.example.fitness_os.huawei.HuaweiBtPlugin
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine

class MainActivity : FlutterActivity() {
    private var huaweiPlugin: HuaweiBtPlugin? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // KEEP-schedule only — do not abort here. Aborting/REPLACE onCreate
        // races WorkManager and tears down an in-flight watch pass before
        // Dart can stamp SharedPreferences / merge vitals for Home.
        BackgroundSyncWorker.schedule(applicationContext)
    }

    override fun onResume() {
        super.onResume()
        AppForeground.isResumed = true
        // UI owns the RFCOMM socket while visible; stop Worker + FGS pass.
        WatchSyncForegroundService.abort(applicationContext)
        BackgroundSyncWorker.abortIfRunning()
    }

    override fun onPause() {
        AppForeground.isResumed = false
        super.onPause()
    }

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        val plugin = HuaweiBtPlugin(applicationContext) { this }
        plugin.register(flutterEngine)
        huaweiPlugin = plugin
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        val handled = huaweiPlugin?.onActivityResult(requestCode, resultCode) == true
        if (!handled) {
            super.onActivityResult(requestCode, resultCode, data)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        val handled = huaweiPlugin?.onRequestPermissionsResult(requestCode, grantResults) == true
        if (!handled) {
            super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        }
    }

    override fun onDestroy() {
        huaweiPlugin?.dispose()
        huaweiPlugin = null
        super.onDestroy()
    }
}