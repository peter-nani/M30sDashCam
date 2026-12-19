# M30s Dashcam — Build & Deployment Guide

## 1. Project & Output Locations
- **Project Root:** `C:\Users\Prabhas\.gemini\antigravity\scratch\M30sDashcam`
- **Built Debug APK:** `C:\Users\Prabhas\.gemini\antigravity\scratch\M30sDashcam\app\build\outputs\apk\debug\app-debug.apk`
- **ADB Helper Script:** `C:\Users\Prabhas\.gemini\antigravity\scratch\M30sDashcam\setup_m30s_adb.ps1`

### Installed Toolchain Paths (This PC)
- **Java (JDK 11):** `java` / `javac` (`11.0.20`)
- **Android SDK:** `C:\Users\Prabhas\AppData\Local\Android\Sdk` (`platforms;android-33`, `build-tools;33.0.2`, `platform-tools`)
- **Gradle:** `C:\Users\Prabhas\AppData\Local\Gradle\gradle-7.6.3\bin\gradle.bat`
- **ADB:** `C:\Program Files (x86)\Minimal ADB and Fastboot\adb.exe`

---

## 2. How to Build the APK

### Option A: Local Command Line (PowerShell)
```powershell
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
$env:ANDROID_SDK_ROOT = $env:ANDROID_HOME
cd "C:\Users\Prabhas\.gemini\antigravity\scratch\M30sDashcam"
& "$env:LOCALAPPDATA\Gradle\gradle-7.6.3\bin\gradle.bat" assembleDebug --no-daemon
```
Output APK: `app\build\outputs\apk\debug\app-debug.apk`

### Option B: Android Studio
1. Open `C:\Users\Prabhas\.gemini\antigravity\scratch\M30sDashcam` in Android Studio.
2. Wait for Gradle sync to complete.
3. Click **Build → Build Bundle(s) / APK(s) → Build APK(s)**.

### Option C: GitHub Actions
1. Push this project to a GitHub repository (`main` or `master` branch).
2. Open the **Actions** tab → **Build M30sDashcam APK**.
3. Download the **`M30sDashcam-debug-apk`** artifact.

---

## 3. How to Deploy to the Android Device via ADB

### Step 1: Prepare the Phone
1. Enable **Developer options** and **USB debugging** on the phone.
2. Connect the phone via USB and accept the **Allow USB debugging** prompt.
3. Verify connection:
   ```powershell
   & "C:\Program Files (x86)\Minimal ADB and Fastboot\adb.exe" devices -l
   ```

### Step 2: One-Command Deploy & Configure (Recommended)
Run the included PowerShell script from the project folder:
```powershell
cd "C:\Users\Prabhas\.gemini\antigravity\scratch\M30sDashcam"
.\setup_m30s_adb.ps1 -ApkPath "app\build\outputs\apk\debug\app-debug.apk"
```

### Step 3: Manual ADB Commands (If Needed)
```powershell
$adb = "C:\Program Files (x86)\Minimal ADB and Fastboot\adb.exe"
$pkg = "com.dashcam.m30s"

# 1. Install / update APK (keeps app settings)
& $adb install -r "app\build\outputs\apk\debug\app-debug.apk"

# 2. Grant unattended runtime & special permissions (needed for boot auto-start & public folders)
& $adb shell "pm grant $pkg android.permission.CAMERA"
& $adb shell "pm grant $pkg android.permission.RECORD_AUDIO"
& $adb shell "pm grant $pkg android.permission.READ_EXTERNAL_STORAGE"
& $adb shell "appops set $pkg SYSTEM_ALERT_WINDOW allow"
& $adb shell "appops set $pkg MANAGE_EXTERNAL_STORAGE allow"

# 3. Whitelist from Android Doze & App Standby
& $adb shell "dumpsys deviceidle whitelist +$pkg"
& $adb shell "am set-standby-bucket $pkg active"

# 4. Launch the app
& $adb shell "am start -n $pkg/.MainActivity"
```

---

## 4. Manual APK Sideload (Without ADB)
1. Copy `app\build\outputs\apk\debug\app-debug.apk` to the phone's `Download` folder.
2. Open **My Files** on the phone and tap `app-debug.apk` to install (allow **Install unknown apps** if prompted).
3. Open **M30s Dashcam**, grant **Camera** and **Microphone** permissions, and tap **Whitelist Battery**.
4. In Android **Settings → Apps → Special access**:
   - **Appear on top** (`SYSTEM_ALERT_WINDOW`) → Enable for **M30s Dashcam** (required for Android 11 boot auto-start).
   - **All files access** (`MANAGE_EXTERNAL_STORAGE`) → Enable for **M30s Dashcam** (so videos/photos save to `/sdcard/Movies/M30sDashcam` and `/sdcard/Pictures/M30sDashcam`).

---

## 5. Recommended Samsung One UI 3.1 Device Settings (For M30s Dashcam)
1. **Never sleeping apps:**
   `Settings → Battery and device care → Battery → Background usage limits → Never sleeping apps` → Add **M30s Dashcam**.
2. **Prevent Samsung background camera polling & sensor heat (ADB):**
   ```powershell
   $adb = "C:\Program Files (x86)\Minimal ADB and Fastboot\adb.exe"
   & $adb shell "settings put system screen_brightness_mode 0; settings put system screen_brightness 75; settings put system screen_off_pocket 0"
   ```

---

## 6. Useful ADB Maintenance & Verification Commands
- **Check recordings on phone:**
  ```powershell
  & "C:\Program Files (x86)\Minimal ADB and Fastboot\adb.exe" shell "ls -lh /sdcard/Movies/M30sDashcam /sdcard/Pictures/M30sDashcam"
  ```
- **Pull all videos & photos to PC:**
  ```powershell
  & "C:\Program Files (x86)\Minimal ADB and Fastboot\adb.exe" pull /sdcard/Movies/M30sDashcam .\DashcamVideos
  & "C:\Program Files (x86)\Minimal ADB and Fastboot\adb.exe" pull /sdcard/Pictures/M30sDashcam .\DashcamPhotos
  ```
- **Check active camera & 5-minute watchdog alarm:**
  ```powershell
  $adb = "C:\Program Files (x86)\Minimal ADB and Fastboot\adb.exe"
  & $adb shell "dumpsys media.camera | grep -E 'Active Camera Clients|Client package|Device .* is open'"
  & $adb shell "dumpsys alarm | grep -B 1 -A 4 'ACTION_WATCHDOG'"
  ```
- **View live app logs:**
  ```powershell
  & "C:\Program Files (x86)\Minimal ADB and Fastboot\adb.exe" logcat -s Camera2DashcamEngine:V RingBufferManager:V DashcamService:V BootReceiver:V WatchdogReceiver:V
  ```
