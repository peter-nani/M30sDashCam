package com.dashcam.m30s

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.BatteryManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.view.Surface
import androidx.core.app.NotificationCompat
import java.util.Locale

data class ServiceSnapshot(
    val engine: EngineStatus = EngineStatus(),
    val batteryPercent: Int = -1,
    val batteryTempC: Double = 0.0,
    val isCharging: Boolean = false
)

class DashcamService : Service() {

    inner class LocalBinder : Binder() {
        fun getService(): DashcamService = this@DashcamService
    }

    private val binder = LocalBinder()
    private lateinit var ringBuffer: RingBufferManager
    private lateinit var engine: Camera2DashcamEngine
    private var wakeLock: PowerManager.WakeLock? = null

    private var lastEngineStatus = EngineStatus()
    private var batteryPercent = -1
    private var batteryTempC = 0.0
    private var isCharging = false
    private var statusListener: ((ServiceSnapshot) -> Unit)? = null

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            intent ?: return
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            batteryPercent = if (level >= 0 && scale > 0) (level * 100 / scale) else -1
            batteryTempC = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10.0
            val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL
            notifyListener()
        }
    }

    override fun onCreate() {
        super.onCreate()
        ringBuffer = RingBufferManager(this)
        engine = Camera2DashcamEngine(this, ringBuffer) { status ->
            lastEngineStatus = status
            isServiceActivelyRecording = status.isRecording
            updateNotification(status)
            notifyListener()
        }
        registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopDashcam()
                return START_NOT_STICKY
            }
            ACTION_RESTART, ACTION_FORCE_HEAL -> {
                DashcamConfig.setUserStopped(this, false)
                promoteToForeground(lastEngineStatus)
                acquireWakeLock()
                WatchdogReceiver.scheduleNext(this)
                engine.restart(DashcamConfig.load(this), settleMs = 800L)
                return START_STICKY
            }
            ACTION_BOOT_START -> {
                DashcamConfig.setUserStopped(this, false)
                promoteToForeground(lastEngineStatus)
                acquireWakeLock()
                WatchdogReceiver.scheduleNext(this)
                // Let boot/HAL/SurfaceView settle for 3s so first attempt succeeds cleanly.
                engine.startIfNeeded(DashcamConfig.load(this), initialDelayMs = 3_000L)
                return START_STICKY
            }
            ACTION_TAKE_PHOTO -> {
                engine.triggerManualPhoto()
                return START_STICKY
            }
            else -> {
                DashcamConfig.setUserStopped(this, false)
                promoteToForeground(lastEngineStatus)
                acquireWakeLock()
                WatchdogReceiver.scheduleNext(this)
                engine.startIfNeeded(DashcamConfig.load(this))
                return START_STICKY
            }
        }
    }

    override fun onDestroy() {
        isServiceActivelyRecording = false
        try {
            unregisterReceiver(batteryReceiver)
        } catch (_: Exception) {
        }
        engine.stop()
        releaseWakeLock()
        super.onDestroy()
    }

    fun setStatusListener(listener: ((ServiceSnapshot) -> Unit)?) {
        statusListener = listener
        notifyListener()
    }

    fun attachPreview(surface: Surface?) {
        engine.attachPreview(surface)
    }

    fun triggerManualPhoto() {
        engine.triggerManualPhoto()
    }

    fun getStoragePath(): String = ringBuffer.getStorageSummary()

    fun getSnapshot(): ServiceSnapshot = ServiceSnapshot(
        engine = lastEngineStatus,
        batteryPercent = batteryPercent,
        batteryTempC = batteryTempC,
        isCharging = isCharging
    )

    private fun stopDashcam() {
        isServiceActivelyRecording = false
        engine.stop()
        releaseWakeLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun promoteToForeground(status: EngineStatus) {
        val notification = buildNotification(status)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val hasMicPerm = androidx.core.content.ContextCompat.checkSelfPermission(
                this,
                android.Manifest.permission.RECORD_AUDIO
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
            val type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or
                if (DashcamConfig.load(this).recordAudio && hasMicPerm) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                } else 0
            startForeground(NOTIF_ID, notification, type)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun updateNotification(status: EngineStatus) {
        val nm = getSystemService(android.app.NotificationManager::class.java)
        nm?.notify(NOTIF_ID, buildNotification(status))
    }

    private fun buildNotification(status: EngineStatus): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val openPi = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = Intent(this, DashcamService::class.java).apply { action = ACTION_STOP }
        val stopPi = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val cfg = DashcamConfig.load(this)
        val text = if (status.isRecording) {
            val fb = if (status.fallbackNote.isNotEmpty()) " • ${status.fallbackNote}" else ""
            String.format(
                Locale.US,
                "REC Cam %s (%s) • %.1f/%d MB • %d/%d clips • %d jpg%s",
                status.activeCameraId,
                status.activeResolution,
                status.currentFileSizeMb,
                cfg.maxVideoSizeMb,
                status.videoCount,
                cfg.maxVideoCount,
                status.photoCount,
                fb
            )
        } else {
            status.message
        }

        return NotificationCompat.Builder(this, DashcamApp.CHANNEL_RECORDING)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(openPi)
            .setOngoing(true)
            .setSilent(true)
            .addAction(android.R.drawable.ic_media_pause, "Stop", stopPi)
            .build()
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "M30sDashcam::RecordingWakeLock").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
        wakeLock = null
    }

    private fun notifyListener() {
        val snap = getSnapshot()
        statusListener?.invoke(snap)
    }

    companion object {
        const val ACTION_START = "com.dashcam.m30s.ACTION_START"
        const val ACTION_BOOT_START = "com.dashcam.m30s.ACTION_BOOT_START"
        const val ACTION_STOP = "com.dashcam.m30s.ACTION_STOP"
        const val ACTION_RESTART = "com.dashcam.m30s.ACTION_RESTART"
        const val ACTION_FORCE_HEAL = "com.dashcam.m30s.ACTION_FORCE_HEAL"
        const val ACTION_TAKE_PHOTO = "com.dashcam.m30s.ACTION_TAKE_PHOTO"
        private const val NOTIF_ID = 1001

        @Volatile
        var isServiceActivelyRecording: Boolean = false
    }
}
