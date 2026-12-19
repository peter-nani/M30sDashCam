param(
    [string]$ApkPath = "app\build\outputs\apk\debug\app-debug.apk",
    [string]$AdbPath = "C:\Program Files (x86)\Minimal ADB and Fastboot\adb.exe"
)

$ErrorActionPreference = "Stop"
$pkg = "com.dashcam.m30s"

if (-not (Test-Path $AdbPath)) {
    throw "adb.exe not found at $AdbPath"
}

Write-Host "Checking connected devices..." -ForegroundColor Cyan
& $AdbPath devices -l

if (Test-Path $ApkPath) {
    Write-Host "Installing $ApkPath ..." -ForegroundColor Cyan
    & $AdbPath install -r $ApkPath
} else {
    Write-Warning "APK not found at $ApkPath. Skipping install (build first, or pass -ApkPath)."
}

Write-Host "Granting runtime permissions for unattended boot start and public storage..." -ForegroundColor Cyan
& $AdbPath shell "pm grant $pkg android.permission.CAMERA"
& $AdbPath shell "pm grant $pkg android.permission.RECORD_AUDIO"
& $AdbPath shell "pm grant $pkg android.permission.READ_EXTERNAL_STORAGE" 2>$null
& $AdbPath shell "appops set $pkg SYSTEM_ALERT_WINDOW allow"
& $AdbPath shell "appops set $pkg MANAGE_EXTERNAL_STORAGE allow"

Write-Host "Whitelisting from Android Doze / battery optimization..." -ForegroundColor Cyan
& $AdbPath shell "dumpsys deviceidle whitelist +$pkg"

Write-Host "Optional: disable standby bucket throttling..." -ForegroundColor Cyan
& $AdbPath shell "am set-standby-bucket $pkg active"

Write-Host "Launching M30s Dashcam..." -ForegroundColor Green
& $AdbPath shell "am start -n $pkg/.MainActivity"

Write-Host "`nRecordings path on phone (visible in Gallery / My Files):" -ForegroundColor Yellow
Write-Host "  /sdcard/Movies/M30sDashcam"
Write-Host "  /sdcard/Pictures/M30sDashcam"
Write-Host "`nTip: On Samsung One UI 3.1, also add 'M30s Dashcam' to:" -ForegroundColor Yellow
Write-Host "  Settings -> Battery and device care -> Battery -> Background usage limits -> Never sleeping apps"
