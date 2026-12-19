package com.dashcam.m30s

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.provider.Settings
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var previewContainer: View
    private lateinit var previewView: SurfaceView
    private var lastFixedW = 0
    private var lastFixedH = 0
    private lateinit var statusDot: View
    private lateinit var tvState: TextView
    private lateinit var tvMetrics: TextView
    private lateinit var tvStabilization: TextView
    private lateinit var tvBattery: TextView
    private lateinit var tvStoragePath: TextView

    private lateinit var btnStartStop: Button
    private lateinit var btnSnap: Button
    private lateinit var btnTogglePreview: Button
    private lateinit var btnBatteryOpt: Button
    private lateinit var btnApplySettings: Button

    private lateinit var spLens: Spinner
    private lateinit var spResolution: Spinner
    private lateinit var spOrientation: Spinner
    private lateinit var spPhotoInterval: Spinner
    private lateinit var spClipSize: Spinner
    private lateinit var spClipCount: Spinner
    private lateinit var cbAudio: CheckBox
    private lateinit var cbStabilization: CheckBox
    private lateinit var cbSamsungEis: CheckBox
    private lateinit var cbAutoBoot: CheckBox
    private lateinit var cbAutoPower: CheckBox
    private lateinit var cbStopPower: CheckBox

    private var service: DashcamService? = null
    private var bound = false
    private var previewVisible = true
    private var latestSnapshot = ServiceSnapshot()

    private val lensValues = listOf("0", "50")
    private val lensLabels = listOf("Cam 0 — Main (65° + OIS tag)", "Cam 50 — Ultrawide (105°)")
    private val resValues = listOf("1080p", "720p", "4k")
    private val resLabels = listOf("1080p (7 Mbps)", "720p (4 Mbps, cooler)", "4K (Cam 0 only, 18 Mbps)")
    private val orientValues = listOf(0, 180, 90, 270)
    private val orientLabels = listOf("Landscape (0°)", "Landscape flipped (180°)", "Portrait (90°)", "Portrait flipped (270°)")
    private val photoValues = listOf(0, 5, 10, 30, 60)
    private val photoLabels = listOf("Off", "Every 5 sec", "Every 10 sec", "Every 30 sec", "Every 60 sec")
    private val clipSizeValues = listOf(100, 250, 500, 1000)
    private val clipSizeLabels = listOf("100 MB", "250 MB", "500 MB", "1000 MB")
    private val clipCountValues = listOf(2, 3, 5, 10)
    private val clipCountLabels = listOf("Keep 2 clips", "Keep 3 clips", "Keep 5 clips", "Keep 10 clips")

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val local = binder as? DashcamService.LocalBinder ?: return
            service = local.getService()
            bound = true
            service?.setStatusListener { snap ->
                runOnUiThread { renderSnapshot(snap) }
            }
            if (previewVisible && previewView.holder.surface?.isValid == true) {
                service?.attachPreview(previewView.holder.surface)
            }
            tvStoragePath.text = "Storage: ${service?.getStoragePath() ?: "-"}"
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            bound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)

        bindViews()
        setupSpinners()
        loadConfigIntoUi()
        wireActions()
        requestNeededPermissions()
        handleAutoStartIntent(intent)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null) {
            setIntent(intent)
            handleAutoStartIntent(intent)
        }
    }

    private fun handleAutoStartIntent(intent: Intent?) {
        val forceHeal = intent?.getBooleanExtra(EXTRA_FORCE_HEAL, false) == true
        val autoFromIntent = intent?.getBooleanExtra(EXTRA_AUTO_START, false) == true
        val cfg = DashcamConfig.load(this)
        if (!hasRequiredPermissions()) return

        if (forceHeal) {
            val svcIntent = Intent(this, DashcamService::class.java).apply {
                action = DashcamService.ACTION_FORCE_HEAL
            }
            ContextCompat.startForegroundService(this, svcIntent)
            return
        }

        if ((autoFromIntent || cfg.autoStartOnBoot) &&
            !DashcamService.isServiceActivelyRecording
        ) {
            val svcIntent = Intent(this, DashcamService::class.java).apply {
                action = if (autoFromIntent) DashcamService.ACTION_BOOT_START else DashcamService.ACTION_START
            }
            ContextCompat.startForegroundService(this, svcIntent)
        }
    }

    override fun onStart() {
        super.onStart()
        val intent = Intent(this, DashcamService::class.java)
        bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
    }

    override fun onResume() {
        super.onResume()
        if (bound && previewVisible && previewView.holder.surface?.isValid == true) {
            service?.attachPreview(previewView.holder.surface)
        }
        updateBatteryButtonLabel()
    }

    override fun onPause() {
        // Detach preview when UI goes off-screen so recording continues headlessly.
        service?.attachPreview(null)
        super.onPause()
    }

    override fun onStop() {
        if (bound) {
            service?.setStatusListener(null)
            unbindService(serviceConnection)
            bound = false
            service = null
        }
        super.onStop()
    }

    private fun bindViews() {
        previewContainer = findViewById(R.id.previewContainer)
        previewView = findViewById(R.id.previewView)
        statusDot = findViewById(R.id.statusDot)
        tvState = findViewById(R.id.tvState)
        tvMetrics = findViewById(R.id.tvMetrics)
        tvStabilization = findViewById(R.id.tvStabilization)
        tvBattery = findViewById(R.id.tvBattery)
        tvStoragePath = findViewById(R.id.tvStoragePath)

        btnStartStop = findViewById(R.id.btnStartStop)
        btnSnap = findViewById(R.id.btnSnap)
        btnTogglePreview = findViewById(R.id.btnTogglePreview)
        btnBatteryOpt = findViewById(R.id.btnBatteryOpt)
        btnApplySettings = findViewById(R.id.btnApplySettings)

        spLens = findViewById(R.id.spLens)
        spResolution = findViewById(R.id.spResolution)
        spOrientation = findViewById(R.id.spOrientation)
        spPhotoInterval = findViewById(R.id.spPhotoInterval)
        spClipSize = findViewById(R.id.spClipSize)
        spClipCount = findViewById(R.id.spClipCount)

        cbAudio = findViewById(R.id.cbAudio)
        cbStabilization = findViewById(R.id.cbStabilization)
        cbSamsungEis = findViewById(R.id.cbSamsungEis)
        cbAutoBoot = findViewById(R.id.cbAutoBoot)
        cbAutoPower = findViewById(R.id.cbAutoPower)
        cbStopPower = findViewById(R.id.cbStopPower)

        previewView.holder.setFixedSize(1280, 720)
        lastFixedW = 1280
        lastFixedH = 720
        previewView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                if (previewVisible) service?.attachPreview(holder.surface)
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                if (previewVisible) service?.attachPreview(holder.surface)
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                service?.attachPreview(null)
            }
        })
    }

    private fun setupSpinners() {
        spLens.adapter = makeAdapter(lensLabels)
        spResolution.adapter = makeAdapter(resLabels)
        spOrientation.adapter = makeAdapter(orientLabels)
        spPhotoInterval.adapter = makeAdapter(photoLabels)
        spClipSize.adapter = makeAdapter(clipSizeLabels)
        spClipCount.adapter = makeAdapter(clipCountLabels)
    }

    private fun makeAdapter(items: List<String>): ArrayAdapter<String> {
        return ArrayAdapter(this, android.R.layout.simple_spinner_item, items).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
    }

    private fun loadConfigIntoUi() {
        val cfg = DashcamConfig.load(this)
        spLens.setSelection(lensValues.indexOf(cfg.cameraId).coerceAtLeast(0))
        spResolution.setSelection(resValues.indexOf(cfg.resolution).coerceAtLeast(0))
        spOrientation.setSelection(orientValues.indexOf(cfg.mountOrientationDeg).coerceAtLeast(0))
        spPhotoInterval.setSelection(photoValues.indexOf(cfg.photoIntervalSec).coerceAtLeast(0))
        spClipSize.setSelection(clipSizeValues.indexOf(cfg.maxVideoSizeMb).coerceAtLeast(2))
        spClipCount.setSelection(clipCountValues.indexOf(cfg.maxVideoCount).coerceAtLeast(1))

        cbAudio.isChecked = cfg.recordAudio
        cbStabilization.isChecked = cfg.stabilizationEnabled
        cbSamsungEis.isChecked = cfg.samsungVendorEis
        cbAutoBoot.isChecked = cfg.autoStartOnBoot
        cbAutoPower.isChecked = cfg.autoStartOnPower
        cbStopPower.isChecked = cfg.stopOnPowerDisconnect
        tvStoragePath.text = "Storage: ${getExternalFilesDir(null)?.absolutePath}/Dashcam"
    }

    private fun saveUiConfig(): DashcamConfig {
        val cfg = DashcamConfig(
            cameraId = lensValues[spLens.selectedItemPosition],
            resolution = resValues[spResolution.selectedItemPosition],
            recordAudio = cbAudio.isChecked,
            stabilizationEnabled = cbStabilization.isChecked,
            samsungVendorEis = cbSamsungEis.isChecked,
            maxVideoSizeMb = clipSizeValues[spClipSize.selectedItemPosition],
            maxVideoCount = clipCountValues[spClipCount.selectedItemPosition],
            photoIntervalSec = photoValues[spPhotoInterval.selectedItemPosition],
            maxPhotoCount = 100,
            mountOrientationDeg = orientValues[spOrientation.selectedItemPosition],
            autoStartOnBoot = cbAutoBoot.isChecked,
            autoStartOnPower = cbAutoPower.isChecked,
            stopOnPowerDisconnect = cbStopPower.isChecked
        )
        DashcamConfig.save(this, cfg)
        return cfg
    }

    private fun wireActions() {
        btnStartStop.setOnClickListener {
            if (!hasRequiredPermissions()) {
                requestNeededPermissions()
                return@setOnClickListener
            }
            saveUiConfig()
            val svcIntent = Intent(this, DashcamService::class.java).apply {
                action = if (latestSnapshot.engine.isRecording) {
                    DashcamService.ACTION_STOP
                } else {
                    DashcamService.ACTION_START
                }
            }
            if (latestSnapshot.engine.isRecording) {
                startService(svcIntent)
            } else {
                ContextCompat.startForegroundService(this, svcIntent)
            }
        }

        btnSnap.setOnClickListener {
            if (latestSnapshot.engine.isRecording) {
                service?.triggerManualPhoto()
                Toast.makeText(this, "Photo captured", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Start recording first", Toast.LENGTH_SHORT).show()
            }
        }

        btnTogglePreview.setOnClickListener {
            previewVisible = !previewVisible
            previewContainer.visibility = if (previewVisible) View.VISIBLE else View.GONE
            previewView.visibility = if (previewVisible) View.VISIBLE else View.GONE
            btnTogglePreview.text = if (previewVisible) "Hide Preview" else "Show Preview"
            if (previewVisible) {
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                service?.attachPreview(
                    if (previewView.holder.surface?.isValid == true) previewView.holder.surface else null
                )
            } else {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                service?.attachPreview(null)
            }
        }

        btnApplySettings.setOnClickListener {
            saveUiConfig()
            if (latestSnapshot.engine.isRecording) {
                val svcIntent = Intent(this, DashcamService::class.java).apply {
                    action = DashcamService.ACTION_RESTART
                }
                ContextCompat.startForegroundService(this, svcIntent)
                Toast.makeText(this, "Saved & restarted recording", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Settings saved", Toast.LENGTH_SHORT).show()
            }
        }

        btnBatteryOpt.setOnClickListener {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                try {
                    startActivity(
                        Intent(
                            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:$packageName")
                        )
                    )
                } catch (_: Exception) {
                    startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                }
            } else {
                Toast.makeText(this, "Already whitelisted from Doze", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun updateBatteryButtonLabel() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        btnBatteryOpt.text = if (pm.isIgnoringBatteryOptimizations(packageName)) {
            "Battery: Unrestricted"
        } else {
            "Whitelist Battery"
        }
    }

    private fun renderSnapshot(snap: ServiceSnapshot) {
        latestSnapshot = snap
        val e = snap.engine
        val cfg = DashcamConfig.load(this)

        if (e.videoWidth > 0 && e.videoHeight > 0 &&
            (e.videoWidth != lastFixedW || e.videoHeight != lastFixedH)
        ) {
            previewView.holder.setFixedSize(e.videoWidth, e.videoHeight)
            lastFixedW = e.videoWidth
            lastFixedH = e.videoHeight
        }

        if (e.isRecording) {
            statusDot.setBackgroundResource(R.drawable.dot_recording)
            val fb = if (e.fallbackNote.isNotEmpty()) " [${e.fallbackNote}]" else ""
            tvState.text = "REC • Cam ${e.activeCameraId} (${e.activeResolution})$fb"
            btnStartStop.text = "STOP RECORDING"
            btnStartStop.setBackgroundResource(R.drawable.btn_danger)
        } else {
            statusDot.setBackgroundResource(R.drawable.dot_idle)
            tvState.text = e.message
            btnStartStop.text = "START RECORDING"
            btnStartStop.setBackgroundResource(R.drawable.btn_primary)
        }

        val audioStr = if (e.audioActive) "Audio ON" else "Audio OFF"
        val jpegStr = if (e.jpegActive) "JPG ${cfg.photoIntervalSec}s" else "JPG OFF"
        tvMetrics.text = String.format(
            Locale.US,
            "Clip: %.1f / %d MB  •  Videos: %d / %d  •  Photos: %d  •  %s  •  %s",
            e.currentFileSizeMb,
            cfg.maxVideoSizeMb,
            e.videoCount,
            cfg.maxVideoCount,
            e.photoCount,
            audioStr,
            jpegStr
        )
        tvStabilization.text = "Stabilization: ${e.stabilizationStatus}"

        if (snap.batteryPercent >= 0) {
            val hot = if (snap.batteryTempC >= 45.0) " [HOT!]" else ""
            val chg = if (snap.isCharging) " • Charging" else ""
            tvBattery.text = String.format(
                Locale.US,
                "Battery: %d%% • %.1f°C%s%s",
                snap.batteryPercent,
                snap.batteryTempC,
                chg,
                hot
            )
            tvBattery.setTextColor(
                ContextCompat.getColor(
                    this,
                    if (snap.batteryTempC >= 45.0) R.color.accent_red else R.color.text_muted
                )
            )
        }
    }

    private fun hasRequiredPermissions(): Boolean {
        val cam = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        val mic = if (cbAudio.isChecked) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        } else true
        return cam && mic
    }

    private fun requestNeededPermissions() {
        val perms = mutableListOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) {
            perms.add("android.permission.POST_NOTIFICATIONS")
        }
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), REQ_PERMS)
        }
    }

    companion object {
        private const val REQ_PERMS = 42
        const val EXTRA_AUTO_START = "extra_auto_start"
        const val EXTRA_FORCE_HEAL = "extra_force_heal"
    }
}
