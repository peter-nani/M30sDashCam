# M30s Dashcam (`com.dashcam.m30s`)

Custom Kotlin + Camera2 foreground-service dashcam APK built specifically for the **Samsung Galaxy M30s (`SM_M307F`, Android 11 / SDK 30)**.

## Features
- **Auto-start on boot** (`BootReceiver` for `BOOT_COMPLETED`, `QUICKBOOT_POWERON`, `MY_PACKAGE_REPLACED`) + optional **auto-start/stop on charger connect/disconnect** (`PowerReceiver`)
- **Exact `500 MB × 3` rotating MP4 ring buffer** (`MediaRecorder.setMaxFileSize` + gapless `setNextOutputFile` on API 26+ + watchdog safety net + oldest-first pruning)
- **Periodic rotating JPEGs** in the *same* Camera2 session (`ImageReader` + `TEMPLATE_VIDEO_SNAPSHOT`, default every `30 s`, max `100` files kept FIFO) + manual **Snap** button
- **Camera lens selector tailored to M30s:**
  - **Cam `0`** — Rear main (`65°` FOV, exposes `LENS_OPTICAL_STABILIZATION_MODE = [0, 1]`, supports `720p` / `1080p` / `4K`)
  - **Cam `50`** — Rear ultrawide (`105°` FOV, supports `720p` / `1080p`, auto-falls back from `4K`)
- **Stabilization:** Enables `LENS_OPTICAL_STABILIZATION_MODE_ON` (Cam `0`) and `CONTROL_VIDEO_STABILIZATION_MODE_ON` when advertised; includes an experimental **Samsung vendor SW EIS** toggle (`samsung.android.control.swVideoStabilization` via reflection, safe fallback)
- **Audio:** AAC (`44.1 kHz`, `128 kbps`) with H.264 MP4 video; toggleable and safe video-only fallback
- **Dark OLED dashboard** with hideable preview (keeps recording headlessly with screen off), live clip size/count, stabilization status, and battery `%` / `°C` thermal indicator (`[HOT!]` warning at `≥ 45°C`)
- **LIMITED Camera2 HAL fallback chain:** Automatically steps down from `PREVIEW + RECORD + JPEG` → `RECORD + JPEG` → `RECORD + PREVIEW` → `RECORD` if Exynos 9611 rejects a stream combination

## Storage Paths on Phone
- Videos: `/sdcard/Android/data/com.dashcam.m30s/files/Dashcam/videos/vid_YYYYMMDD_HHmmss.mp4`
- Photos: `/sdcard/Android/data/com.dashcam.m30s/files/Dashcam/photos/img_YYYYMMDD_HHmmss_SSS.jpg`

Pull recordings via ADB:
```powershell
& "C:\Program Files (x86)\Minimal ADB and Fastboot\adb.exe" pull /sdcard/Android/data/com.dashcam.m30s/files/Dashcam .\DashcamBackup
```

## Build Options (Uses JDK 11)
This project uses **AGP 7.4.2 / Gradle 7.6.3 / Kotlin 1.8.22 / compileSdk 33 / targetSdk 30**, matching the **Java 11** already installed on this PC.

### Option 1: GitHub Actions (no local Android SDK needed)
1. Push this folder to a GitHub repository.
2. Open the **Actions** tab → run **Build M30sDashcam APK** (runs automatically on push to `main`).
3. Download the **`M30sDashcam-debug-apk`** artifact.

### Option 2: Android Studio
1. Open `C:\Users\Prabhas\.gemini\antigravity\scratch\M30sDashcam` in Android Studio.
2. Let Gradle sync (download SDK 33 if prompted).
3. Run **Build → Build Bundle(s) / APK(s) → Build APK(s)**.

### Option 3: Local Command-Line Build (Android SDK `cmdline-tools`)
Install Android SDK command-line tools (`platforms;android-33`, `build-tools;33.0.2`), set `ANDROID_HOME`, then run Gradle 7.6.3:
```powershell
gradle assembleDebug --no-daemon
```
Output APK: `app\build\outputs\apk\debug\app-debug.apk`

## Install & Configure on the M30s via ADB
After building (or passing `-ApkPath` to a downloaded APK):
```powershell
.\setup_m30s_adb.ps1 -ApkPath "path\to\app-debug.apk"
```
This installs the APK, grants `CAMERA`, `RECORD_AUDIO`, and `SYSTEM_ALERT_WINDOW`, whitelists the app from Doze battery optimization, sets its standby bucket to `active`, and launches it.

### Samsung One UI 3.1 Tip
Also add **M30s Dashcam** under:
`Settings → Battery and device care → Battery → Background usage limits → Never sleeping apps`

### Heat & Battery Safety
The M30s uses a Li-ion battery. For long drives in direct sunlight:
- Use `720p` or `1080p` (avoid `4K` unless testing)
- Tap **Hide Preview** and lower screen brightness / turn screen off
- Enable **Airplane mode** (GPS still works if ever needed)
- Watch the battery temperature readout (`45°C+` shows `[HOT!]`)
