package com.dashcam.m30s

import android.content.Context

data class DashcamConfig(
    val cameraId: String = "0",
    val resolution: String = "1080p",
    val recordAudio: Boolean = true,
    val stabilizationEnabled: Boolean = true,
    val samsungVendorEis: Boolean = false,
    val maxVideoSizeMb: Int = 500,
    val maxVideoCount: Int = 3,
    val photoIntervalSec: Int = 30,
    val maxPhotoCount: Int = 100,
    val mountOrientationDeg: Int = 0,
    val autoStartOnBoot: Boolean = true,
    val autoStartOnPower: Boolean = false,
    val stopOnPowerDisconnect: Boolean = false,
    val userStoppedExplicitly: Boolean = false
) {
    val maxVideoSizeBytes: Long
        get() = maxVideoSizeMb.coerceIn(10, 4000).toLong() * 1_000_000L

    val targetVideoSize: Pair<Int, Int>
        get() = when (resolution) {
            "720p" -> 1280 to 720
            "4k" -> 3840 to 2160
            else -> 1920 to 1080
        }

    val targetBitrateBps: Int
        get() = when (resolution) {
            "720p" -> 4_000_000
            "4k" -> 18_000_000
            else -> 7_000_000
        }

    companion object {
        private const val PREFS_NAME = "m30s_dashcam_prefs"

        private const val KEY_CAMERA_ID = "camera_id"
        private const val KEY_RESOLUTION = "resolution"
        private const val KEY_AUDIO = "record_audio"
        private const val KEY_STABILIZATION = "stabilization_enabled"
        private const val KEY_SAMSUNG_EIS = "samsung_vendor_eis"
        private const val KEY_MAX_VIDEO_MB = "max_video_mb"
        private const val KEY_MAX_VIDEO_COUNT = "max_video_count"
        private const val KEY_PHOTO_INTERVAL = "photo_interval_sec"
        private const val KEY_MAX_PHOTO_COUNT = "max_photo_count"
        private const val KEY_MOUNT_ORIENTATION = "mount_orientation_deg"
        private const val KEY_AUTO_BOOT = "auto_start_boot"
        private const val KEY_AUTO_POWER = "auto_start_power"
        private const val KEY_STOP_POWER = "stop_on_power_disconnect"
        private const val KEY_USER_STOPPED = "user_stopped_explicitly"

        fun load(context: Context): DashcamConfig {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return DashcamConfig(
                cameraId = prefs.getString(KEY_CAMERA_ID, "0") ?: "0",
                resolution = prefs.getString(KEY_RESOLUTION, "1080p") ?: "1080p",
                recordAudio = prefs.getBoolean(KEY_AUDIO, true),
                stabilizationEnabled = prefs.getBoolean(KEY_STABILIZATION, true),
                samsungVendorEis = prefs.getBoolean(KEY_SAMSUNG_EIS, false),
                maxVideoSizeMb = prefs.getInt(KEY_MAX_VIDEO_MB, 500),
                maxVideoCount = prefs.getInt(KEY_MAX_VIDEO_COUNT, 3),
                photoIntervalSec = prefs.getInt(KEY_PHOTO_INTERVAL, 30),
                maxPhotoCount = prefs.getInt(KEY_MAX_PHOTO_COUNT, 100),
                mountOrientationDeg = prefs.getInt(KEY_MOUNT_ORIENTATION, 0),
                autoStartOnBoot = prefs.getBoolean(KEY_AUTO_BOOT, true),
                autoStartOnPower = prefs.getBoolean(KEY_AUTO_POWER, false),
                stopOnPowerDisconnect = prefs.getBoolean(KEY_STOP_POWER, false),
                userStoppedExplicitly = prefs.getBoolean(KEY_USER_STOPPED, false)
            )
        }

        fun setUserStopped(context: Context, stopped: Boolean) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_USER_STOPPED, stopped)
                .apply()
        }

        fun save(context: Context, config: DashcamConfig) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putString(KEY_CAMERA_ID, config.cameraId)
                .putString(KEY_RESOLUTION, config.resolution)
                .putBoolean(KEY_AUDIO, config.recordAudio)
                .putBoolean(KEY_STABILIZATION, config.stabilizationEnabled)
                .putBoolean(KEY_SAMSUNG_EIS, config.samsungVendorEis)
                .putInt(KEY_MAX_VIDEO_MB, config.maxVideoSizeMb.coerceIn(10, 4000))
                .putInt(KEY_MAX_VIDEO_COUNT, config.maxVideoCount.coerceIn(1, 50))
                .putInt(KEY_PHOTO_INTERVAL, config.photoIntervalSec.coerceIn(0, 3600))
                .putInt(KEY_MAX_PHOTO_COUNT, config.maxPhotoCount.coerceIn(5, 1000))
                .putInt(KEY_MOUNT_ORIENTATION, config.mountOrientationDeg)
                .putBoolean(KEY_AUTO_BOOT, config.autoStartOnBoot)
                .putBoolean(KEY_AUTO_POWER, config.autoStartOnPower)
                .putBoolean(KEY_STOP_POWER, config.stopOnPowerDisconnect)
                .putBoolean(KEY_USER_STOPPED, config.userStoppedExplicitly)
                .apply()
        }
    }
}
