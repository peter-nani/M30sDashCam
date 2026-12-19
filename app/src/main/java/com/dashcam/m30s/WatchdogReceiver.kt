package com.dashcam.m30s

import android.Manifest
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat

class WatchdogReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val config = DashcamConfig.load(context)
        if (!config.autoStartOnBoot) {
            Log.i(TAG, "Watchdog skipped (autoStartOnBoot=false)")
            cancel(context)
            return
        }

        // Always schedule the next 5-minute check first.
        scheduleNext(context)

        val hasCamera = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasCamera) {
            Log.w(TAG, "Camera permission missing; watchdog skipping")
            return
        }

        val ringBuffer = RingBufferManager(context)
        val latestClip = ringBuffer.listVideoFiles().lastOrNull()
        val now = System.currentTimeMillis()
        val fileRecent = latestClip != null && (now - latestClip.lastModified()) < STALE_THRESHOLD_MS
        val serviceActive = DashcamService.isServiceActivelyRecording

        if (serviceActive && fileRecent) {
            Log.d(TAG, "Watchdog OK: recording active (${latestClip?.name})")
            return
        }

        Log.w(
            TAG,
            "Watchdog detected inactive/stalled recording (serviceActive=$serviceActive, fileRecent=$fileRecent) -> healing!"
        )

        // Bring MainActivity to foreground if overlay permission is granted (Android 11 FGS camera rule)
        if (Settings.canDrawOverlays(context)) {
            val activityIntent = Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra(MainActivity.EXTRA_FORCE_HEAL, true)
            }
            try {
                context.startActivity(activityIntent)
            } catch (e: Exception) {
                Log.w(TAG, "Watchdog activity launch failed: ${e.message}")
            }
        }

        val svcIntent = Intent(context, DashcamService::class.java).apply {
            action = DashcamService.ACTION_FORCE_HEAL
        }
        try {
            ContextCompat.startForegroundService(context, svcIntent)
        } catch (e: Exception) {
            Log.e(TAG, "Watchdog service heal failed: ${e.message}", e)
        }
    }

    companion object {
        private const val TAG = "WatchdogReceiver"
        private const val ACTION_WATCHDOG = "com.dashcam.m30s.ACTION_WATCHDOG"
        private const val REQUEST_CODE = 5001
        private const val INTERVAL_MS = 5 * 60 * 1000L
        private const val STALE_THRESHOLD_MS = 90 * 1000L

        fun scheduleNext(context: Context, delayMs: Long = INTERVAL_MS) {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val pi = buildPendingIntent(context)
            val triggerAt = SystemClock.elapsedRealtime() + delayMs
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                try {
                    am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
                } catch (_: SecurityException) {
                    am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
                }
            } else {
                am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            }
            Log.i(TAG, "Scheduled next watchdog check in ${delayMs / 1000}s")
        }

        fun cancel(context: Context) {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            am.cancel(buildPendingIntent(context))
        }

        private fun buildPendingIntent(context: Context): PendingIntent {
            val intent = Intent(context, WatchdogReceiver::class.java).apply {
                action = ACTION_WATCHDOG
            }
            return PendingIntent.getBroadcast(
                context,
                REQUEST_CODE,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
    }
}
