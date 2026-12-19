package com.dashcam.m30s

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.content.ContextCompat

class PowerReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val config = DashcamConfig.load(context)
        when (intent.action) {
            Intent.ACTION_POWER_CONNECTED -> {
                if (!config.autoStartOnPower) return
                val hasCamera = ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.CAMERA
                ) == PackageManager.PERMISSION_GRANTED
                if (!hasCamera) return
                Log.i(TAG, "Power connected -> starting DashcamService")
                val svc = Intent(context, DashcamService::class.java).apply {
                    action = DashcamService.ACTION_START
                }
                try {
                    ContextCompat.startForegroundService(context, svc)
                } catch (e: Exception) {
                    Log.e(TAG, "Power start failed: ${e.message}", e)
                }
            }
            Intent.ACTION_POWER_DISCONNECTED -> {
                if (!config.stopOnPowerDisconnect) return
                Log.i(TAG, "Power disconnected -> stopping DashcamService")
                val svc = Intent(context, DashcamService::class.java).apply {
                    action = DashcamService.ACTION_STOP
                }
                context.startService(svc)
            }
        }
    }

    companion object {
        private const val TAG = "PowerReceiver"
    }
}
