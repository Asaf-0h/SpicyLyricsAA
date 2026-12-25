$ErrorActionPreference = "Stop"

$adb = "C:\Users\user\AppData\Local\Android\Sdk\platform-tools\adb.exe"
$apk = Join-Path $PSScriptRoot "app\build\outputs\apk\debug\app-debug.apk"

if (-not (Test-Path $adb)) {
    Write-Host "ERROR: adb.exe not found at $adb" -ForegroundColor Red
    exit 1
}

if (-not (Test-Path $apk)) {
    Write-Host "APK not found. Building debug APK first..." -ForegroundColor Yellow
    $env:JAVA_HOME = "C:\Users\user\.jdks\jbr-21.0.11"
    $env:ANDROID_HOME = "C:\Users\user\AppData\Local\Android\Sdk"
    & (Join-Path $PSScriptRoot "gradlew.bat") assembleDebug --no-daemon
}

Write-Host "Checking connected Android devices..." -ForegroundColor Cyan
& $adb devices

Write-Host "`nInstalling Spicy Lyrics AA with Play Store installer flag (com.android.vending)..." -ForegroundColor Green
& $adb install -r -i com.android.vending $apk

if ($LASTEXITCODE -eq 0) {
    Write-Host "`nSUCCESS! Spicy Lyrics AA installed on your Galaxy S24." -ForegroundColor Green
    Write-Host "Launching app once so Android Auto can bind..." -ForegroundColor Cyan
    & $adb shell monkey -p com.spicylyrics.aa -c android.intent.category.LAUNCHER 1 | Out-Null
}
