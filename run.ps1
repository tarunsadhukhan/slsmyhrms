# Build release APK -> unit tests -> on-device smoke test -> install -> launch. Needs a phone on adb.
# Usage: .\run.ps1                       (add -SkipDeviceTests to skip the on-device tests)
#        $env:ANDROID_SERIAL="R9ZYC0ARX9K"; .\run.ps1     # pick a device when several are attached
#
# The phone keeps its data: the tests target the release variant (same key as the
# installed app) and the APKs are left installed instead of being uninstalled after.
param([switch]$SkipDeviceTests)
$ErrorActionPreference = "Stop"
if (Test-Path "C:\Program Files\Java\jdk-17") { $env:JAVA_HOME = "C:\Program Files\Java\jdk-17" }  # AGP needs JDK 17
Set-Location $PSScriptRoot
$pkg = "com.example.slsHrms"

function Test-Unlocked {
    # Explicit 'false' + 'Awake': a hiccup in dumpsys must read as "still locked", not "unlocked".
    ((adb shell dumpsys window | Out-String) -match "isKeyguardShowing=false|mIsShowing=false") -and  # Android 10 prints mIsShowing=
    ((adb shell dumpsys power  | Out-String) -match "mWakefulness=Awake")
}

# One Gradle call so version.properties is bumped exactly once for this build.
$tasks = @("assembleRelease", "testReleaseUnitTest")
if (-not $SkipDeviceTests) { $tasks += "assembleReleaseAndroidTest" }
& .\gradlew.bat @tasks --console=plain
if ($LASTEXITCODE -ne 0) { throw "build/unit tests failed ($LASTEXITCODE) - report: app\build\reports" }

if (-not $SkipDeviceTests) {
    # Activities stop behind the lock screen, so the smoke test needs the phone awake and unlocked.
    # Hold the screen on over USB for the run so a 30 s timeout cannot re-lock it mid-test.
    adb shell svc power stayon usb; adb shell input keyevent KEYCODE_WAKEUP; adb shell wm dismiss-keyguard | Out-Null
    try {
        for ($i = 0; -not (Test-Unlocked); $i++) {
            if ($i -eq 0) { Write-Host ">> Unlock the phone to continue (waiting up to 2 min)..." }
            if ($i -ge 60) { throw "phone still locked - unlock it and re-run, or use -SkipDeviceTests" }
            if ($i % 10 -eq 0) { adb shell input keyevent KEYCODE_WAKEUP | Out-Null }
            Start-Sleep 2
        }
        & .\gradlew.bat connectedReleaseAndroidTest "-Pandroid.injected.androidTest.leaveApksInstalledAfterRun=true" --console=plain
        if ($LASTEXITCODE -ne 0) { throw "on-device tests failed ($LASTEXITCODE) - report: app\build\reports\androidTests" }
    } finally {
        adb shell svc power stayon false
    }
}

& .\gradlew.bat installRelease --console=plain
if ($LASTEXITCODE -ne 0) { throw "install failed ($LASTEXITCODE)" }
$apk = Get-ChildItem app\build\outputs\apk\release\*.apk | Sort-Object LastWriteTime | Select-Object -Last 1

adb logcat -c
adb shell pm grant $pkg android.permission.CAMERA   # skip the permission dialog on first launch
adb shell input keyevent KEYCODE_WAKEUP
adb shell am start -S -W --activity-clear-task -n "$pkg/.LoginActivity" | Out-Null
Start-Sleep 3
if (-not (adb shell pidof $pkg)) { throw "app is not running after launch" }
adb logcat -d -s AndroidRuntime:E | Select-String $pkg | ForEach-Object { throw "crash in logcat: $_" }
Write-Host "`nOK - $($apk.Name) built, tested$(if ($SkipDeviceTests) {' (unit only)'}), installed and running on device."
