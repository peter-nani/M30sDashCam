# M30s Dashcam — Project Summary & Tech Stack

## 1. Overview
**M30s Dashcam** (`com.dashcam.m30s`) is a custom Android dashcam application built specifically for the **Samsung Galaxy M30s (`SM_M307F`, Exynos 9611, Android 11 / SDK 30)**.

It is designed to keep recording reliably whenever the phone is powered on, using a ring-buffered storage layout and automatic recovery mechanisms.

---

## 2. Implemented Features
- **Auto-start on boot & unlock:** Starts automatically on `BOOT_COMPLETED`, `QUICKBOOT_POWERON`, `MY_PACKAGE_REPLACED`, and `USER_PRESENT`, plus optional charger connect/disconnect triggers.
- **5-minute self-healing watchdog:** Uses `AlarmManager` (`setExactAndAllowWhileIdle`, `ELAPSED_REALTIME_WAKEUP`) to verify every 5 minutes that `DashcamService` is actively recording and the newest `.mp4` file is fresh; if not, it performs a clean `Stop → 800 ms settle → Start` recovery.
- **500 MB × 3 rotating MP4 ring buffer:** Uses `MediaRecorder.setMaxFileSize` + gapless `setNextOutputFile` (with a 5-second size watchdog fallback) and oldest-first pruning.
- **Rotating JPEG capture:** Captures periodic still JPEGs (`TEMPLATE_VIDEO_SNAPSHOT` on an `ImageReader` inside the same `CameraCaptureSession`, default `30 s` / configurable) and rotates oldest files (up to `100` kept), plus a manual **Snap** button.
- **Stabilization & audio:** Enables `LENS_OPTICAL_STABILIZATION_MODE_ON` on `Cam 0` (and `CONTROL_VIDEO_STABILIZATION_MODE_ON` when advertised), includes an optional experimental Samsung vendor `swVideoStabilization` toggle, and records AAC audio (`44.1 kHz`, `128 kbps`) with safe video-only fallback.
- **Unstoppable multi-tier fallback ladder:** Builds a 15–16 profile fallback queue across session modes (`FULL_WITH_PREVIEW` → `RECORD_AND_JPEG` → `RECORD_AND_PREVIEW` → `RECORD_ONLY`), resolutions (`1080p`, `720p`, `960×720`, `720×480`, `640×480`), audio/stabilization toggles, and auto-switches cameras (`Cam 0` / `Cam 1` / `Cam 2`) if a lens is busy, with an 18-second stall watchdog.
- **Landscape two-column OLED UI:** Locked to `sensorLandscape` with a hideable live preview, clip/photo counters, stabilization readout, and battery `%` / `°C` thermal indicator (`[HOT!]` warning at `≥ 45°C`).
- **Public storage with Gallery indexing:** Writes directly to `/sdcard/Movies/M30sDashcam` and `/sdcard/Pictures/M30sDashcam` (via `MANAGE_EXTERNAL_STORAGE` + `MediaScannerConnection`), falling back to app-external storage if needed.

---

## 3. Tech Stack & Versions
- **Language:** Kotlin `1.8.22`
- **Build System:** Gradle `7.6.3`, Android Gradle Plugin (AGP) `7.4.2`, JDK `11.0.20`
- **Android SDK Targets:** `compileSdk 33`, `targetSdk 30` (Android 11), `minSdk 26` (Android 8.0)
- **Libraries:**
  - `androidx.core:core-ktx:1.10.1`
  - `androidx.appcompat:appcompat:1.6.1`
- **Core Android APIs Used:**
  - `android.hardware.camera2.*` (`CameraManager`, `CameraDevice`, `CameraCaptureSession`, `CaptureRequest`)
  - `android.media.MediaRecorder` (H.264 MP4 + AAC, `setMaxFileSize`, `setNextOutputFile`)
  - `android.media.ImageReader` (`ImageFormat.JPEG`)
  - `android.media.MediaScannerConnection`
  - `android.app.Service` (`foregroundServiceType="camera|microphone"`, `PARTIAL_WAKE_LOCK`)
  - `android.app.AlarmManager` (`setExactAndAllowWhileIdle`)
  - `BroadcastReceiver` (`BootReceiver`, `PowerReceiver`, `WatchdogReceiver`)
  - `SharedPreferences` (`DashcamConfig`)
- **CI / Tooling:** GitHub Actions ([build.yml](file:///C:/Users/Prabhas/.gemini/antigravity/scratch/M30sDashcam/.github/workflows/build.yml)), PowerShell ADB automation ([setup_m30s_adb.ps1](file:///C:/Users/Prabhas/.gemini/antigravity/scratch/M30sDashcam/setup_m30s_adb.ps1))

---

## 4. Key Files in the Project
- [AndroidManifest.xml](file:///C:/Users/Prabhas/.gemini/antigravity/scratch/M30sDashcam/app/src/main/AndroidManifest.xml) — Permissions, `sensorLandscape` `MainActivity`, foreground service, and receivers.
- [DashcamApp.kt](file:///C:/Users/Prabhas/.gemini/antigravity/scratch/M30sDashcam/app/src/main/java/com/dashcam/m30s/DashcamApp.kt) — Notification channel setup.
- [DashcamConfig.kt](file:///C:/Users/Prabhas/.gemini/antigravity/scratch/M30sDashcam/app/src/main/java/com/dashcam/m30s/DashcamConfig.kt) — Persistent settings (`SharedPreferences`).
- [RingBufferManager.kt](file:///C:/Users/Prabhas/.gemini/antigravity/scratch/M30sDashcam/app/src/main/java/com/dashcam/m30s/RingBufferManager.kt) — Public/fallback storage, FIFO video & JPEG rotation, `MediaScannerConnection`.
- [Camera2DashcamEngine.kt](file:///C:/Users/Prabhas/.gemini/antigravity/scratch/M30sDashcam/app/src/main/java/com/dashcam/m30s/Camera2DashcamEngine.kt) — Camera2 pipeline, fallback ladder, stall watchdog, startup race guard, stabilization, and `MediaRecorder` / `ImageReader`.
- [DashcamService.kt](file:///C:/Users/Prabhas/.gemini/antigravity/scratch/M30sDashcam/app/src/main/java/com/dashcam/m30s/DashcamService.kt) — Foreground service, wake lock, battery/thermal monitor, notification.
- [BootReceiver.kt](file:///C:/Users/Prabhas/.gemini/antigravity/scratch/M30sDashcam/app/src/main/java/com/dashcam/m30s/BootReceiver.kt) — Auto-start on boot/update/unlock.
- [WatchdogReceiver.kt](file:///C:/Users/Prabhas/.gemini/antigravity/scratch/M30sDashcam/app/src/main/java/com/dashcam/m30s/WatchdogReceiver.kt) — 5-minute `AlarmManager` self-healing check.
- [PowerReceiver.kt](file:///C:/Users/Prabhas/.gemini/antigravity/scratch/M30sDashcam/app/src/main/java/com/dashcam/m30s/PowerReceiver.kt) — Optional charger connect/disconnect automation.
- [MainActivity.kt](file:///C:/Users/Prabhas/.gemini/antigravity/scratch/M30sDashcam/app/src/main/java/com/dashcam/m30s/MainActivity.kt) & [activity_main.xml](file:///C:/Users/Prabhas/.gemini/antigravity/scratch/M30sDashcam/app/src/main/res/layout/activity_main.xml) — Landscape OLED dashboard & settings UI.

---

## 5. Key Issues Diagnosed & Solved on the Galaxy M30s
1. **No preview on screen:** `SurfaceView` originally had `android:background="#000000"` directly on the view (painting opaque black over the video surface) and lacked `holder.setFixedSize(...)`. Moving the background to a parent `FrameLayout` and calling `setFixedSize` fixed it.
2. **Recordings hidden from Gallery/My Files:** Scoped Storage on Android 11 hid `Android/data/com.dashcam.m30s/...` from file managers. Adding `MANAGE_EXTERNAL_STORAGE` + `MediaScannerConnection` moved output to `/sdcard/Movies/M30sDashcam` and `/sdcard/Pictures/M30sDashcam`.
3. **Device heating:** `logcat` / `top` revealed Samsung's `PocketModeLiteSensor` was spamming `65,708` errors every 2 seconds (`106%` sensors HAL + `50%` `logd` CPU) and `com.samsung.adaptivebrightnessgo` was opening the front camera every `5.7 s`. Disabling Adaptive Brightness and Pocket Mode via ADB dropped sensor/logd CPU to `0%`, and lowering default encoding bitrates + clearing `FLAG_KEEP_SCREEN_ON` when preview is hidden reduced heat further.
4. **Boot auto-start blocked / startup race:** Android 11 restricts camera/mic access for foreground services started purely from background `BOOT_COMPLETED`, and early `SurfaceView` attach/pause callbacks raced with `MediaRecorder` initialization. Launching `MainActivity` from `BootReceiver` (using `SYSTEM_ALERT_WINDOW`), adding a 4-second preview re-attach guard, sequentializing restarts with `sessionEpoch`, and adding the 5-minute `WatchdogReceiver` solved both issues.
