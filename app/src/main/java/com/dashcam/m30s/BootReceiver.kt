package com.dashcam.m30s

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat

class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != "android.intent.action.QUICKBOOT_POWERON" &&
            action != "com.htc.intent.action.QUICKBOOT_POWERON" &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED &&
            action != Intent.ACTION_USER_PRESENT
        ) {
            return
        }

        val config = DashcamConfig.load(context)
        if (!config.autoStartOnBoot) {
            Log.i(TAG, "Boot auto-start disabled by user config")
            return
        }

        // Ensure 5-minute watchdog is always scheduled while autoStartOnBoot is enabled.
        DashcamConfig.setUserStopped(context, false)
        WatchdogReceiver.scheduleNext(context)

        val hasCamera = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasCamera) {
            Log.w(TAG, "Camera permission not granted; skipping boot auto-start")
            return
        }

        if (DashcamService.isServiceActivelyRecording) {
            Log.d(TAG, "DashcamService already actively recording on $action")
            return
        }

        // Launch MainActivity (if overlay granted) so Android 11 considers the app in foreground.
        if (Settings.canDrawOverlays(context)) {
            Log.i(TAG, "Launching MainActivity from $action (overlay granted)")
            val activityIntent = Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra(MainActivity.EXTRA_AUTO_START, true)
            }
            try {
                context.startActivity(activityIntent)
                return
            } catch (e: Exception) {
                Log.w(TAG, "Activity launch from $action failed: ${e.message}")
            }
        }

        Log.i(TAG, "Starting DashcamService on $action")
        val serviceIntent = Intent(context, DashcamService::class.java).apply {
            this.action = DashcamService.ACTION_BOOT_START
        }
        try {
            ContextCompat.startForegroundService(context, serviceIntent)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start DashcamService on $action: ${e.message}", e)
        }
    }

    companion object {
        private const val TAG = "BootReceiver"
    }
}
