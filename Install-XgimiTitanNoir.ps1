<#
.SYNOPSIS
    Installs XGIMI Dynamic Engine v1.6.0 on XGIMI Titan Noir, removes legacy EBL app
    if present, grants overlay & Android 14 restricted accessibility permissions,
    enables and verifies RemoteHotkeyService, and launches the app.

.EXAMPLE
    .\Install-XgimiTitanNoir.ps1
    .\Install-XgimiTitanNoir.ps1 -ProjectorIp 192.168.7.164
    .\Install-XgimiTitanNoir.ps1 -ProjectorIp 192.168.7.164 -PairPort 37123 -PairCode 123456
#>
param(
    [string]$ProjectorIp = "",
    [int]$AdbPort = 5555,
    [int]$PairPort = 0,
    [string]$PairCode = ""
)

$ErrorActionPreference = "Stop"
$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$EngineApk = Join-Path $ScriptDir "XgimiDynamicEngine-v1.6.0.apk"

function Find-Adb {
    $cmd = Get-Command "adb.exe" -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    $candidates = @(
        (Join-Path $ScriptDir "adb.exe"),
        (Join-Path $ScriptDir "platform-tools\adb.exe"),
        (Join-Path $env:LOCALAPPDATA "Android\Sdk\platform-tools\adb.exe"),
        "C:\platform-tools\adb.exe",
        "C:\adb\adb.exe"
    )
    foreach ($c in $candidates) {
        if ($c -and (Test-Path $c)) { return $c }
    }
    return $null
}

function Invoke-AdbShellIgnoreErr {
    param([string]$DeviceId, [string]$ShellCmd)
    $prev = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    try {
        & $Adb -s $DeviceId shell $ShellCmd 2>$null | Out-Null
    } finally {
        $ErrorActionPreference = $prev
    }
}

function Test-HotkeyBound {
    param([string]$DeviceId)
    $prev = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    try {
        $accDump = (& $Adb -s $DeviceId shell "dumpsys accessibility" 2>$null) -join "`n"
    } finally {
        $ErrorActionPreference = $prev
    }
    return ($accDump -match "Service\[label=XGIMI Dynamic Engine Hotkey" -or
            ($accDump -match "Bound services:.*com\.xgimi\.dynamicengine") -or
            ($accDump -match "Enabled services:.*com\.xgimi\.dynamicengine"))
}

Write-Host "============================================================" -ForegroundColor Cyan
Write-Host "  XGIMI Dynamic Engine v1.6.0 (Titan Noir) - Installer" -ForegroundColor Cyan
Write-Host "============================================================" -ForegroundColor Cyan
Write-Host ""

if (-not (Test-Path $EngineApk)) { throw "Missing file: $EngineApk" }

$Adb = Find-Adb
if (-not $Adb) {
    Write-Host "ERROR: adb.exe was not found on this PC." -ForegroundColor Red
    Write-Host "Download Android Platform-Tools (ADB) from:" -ForegroundColor Yellow
    Write-Host "  https://developer.android.com/tools/releases/platform-tools"
    Write-Host "Extract it so adb.exe is in PATH or placed in this folder, then re-run."
    exit 1
}
Write-Host "[OK] Using ADB: $Adb" -ForegroundColor Green

if (-not $ProjectorIp) {
    $ProjectorIp = Read-Host "Enter your XGIMI Titan Noir IP address (e.g. 192.168.7.164)"
}
$ProjectorIp = $ProjectorIp.Trim()
if (-not $ProjectorIp) { throw "Projector IP address is required." }
$Device = "${ProjectorIp}:${AdbPort}"

if ($PairPort -gt 0 -and $PairCode) {
    Write-Host ""
    Write-Host "[0/5] Pairing with Wireless Debugging (${ProjectorIp}:${PairPort})..." -ForegroundColor Cyan
    & $Adb pair "${ProjectorIp}:${PairPort}" $PairCode
    if ($LASTEXITCODE -ne 0) { throw "ADB wireless pairing failed." }
}

Write-Host ""
Write-Host "[1/5] Connecting to XGIMI Titan Noir at $Device..." -ForegroundColor Cyan
& $Adb connect $Device
$state = (& $Adb -s $Device get-state 2>$null)
if ($state -ne "device") {
    Write-Host ""
    Write-Host "Could not connect to $Device." -ForegroundColor Red
    Write-Host "Check that:" -ForegroundColor Yellow
    Write-Host "  1. The projector is powered ON and on the same network."
    Write-Host "  2. Settings -> System -> Developer options -> USB/Wireless debugging is ON."
    Write-Host "  3. If prompted on the projector screen, click 'Allow' on the ADB authorization popup."
    exit 1
}
Write-Host "[OK] Connected to $Device" -ForegroundColor Green

Write-Host ""
Write-Host "[2/5] Checking for legacy com.xgimi.eblcontrol..." -ForegroundColor Cyan
$hasLegacy = (& $Adb -s $Device shell "pm list packages com.xgimi.eblcontrol" 2>$null)
if ($hasLegacy -match "com\.xgimi\.eblcontrol") {
    Write-Host "Removing legacy com.xgimi.eblcontrol so it does not compete for VSSCapture/laser..." -ForegroundColor Yellow
    & $Adb -s $Device uninstall com.xgimi.eblcontrol | Out-Null
} else {
    Write-Host "[OK] No conflicting legacy EBL package found." -ForegroundColor Green
}

Write-Host ""
Write-Host "[3/5] Installing XGIMI Dynamic Engine v1.6.0..." -ForegroundColor Cyan
& $Adb -s $Device install -r $EngineApk
if ($LASTEXITCODE -ne 0) { throw "Failed to install XGIMI Dynamic Engine APK." }
Write-Host "[OK] Installed v1.6.0." -ForegroundColor Green

Write-Host ""
Write-Host "[4/5] Granting Overlay, Restricted Settings & Remote Hotkey permissions..." -ForegroundColor Cyan
Invoke-AdbShellIgnoreErr $Device "appops set com.xgimi.dynamicengine SYSTEM_ALERT_WINDOW allow"
Invoke-AdbShellIgnoreErr $Device "appops set --uid com.xgimi.dynamicengine SYSTEM_ALERT_WINDOW allow"
Invoke-AdbShellIgnoreErr $Device "appops set com.xgimi.dynamicengine ACCESS_RESTRICTED_SETTINGS allow"
Invoke-AdbShellIgnoreErr $Device "appops set --uid com.xgimi.dynamicengine ACCESS_RESTRICTED_SETTINGS allow"

$targetLong = "com.xgimi.dynamicengine/com.xgimi.dynamicengine.RemoteHotkeyService"
$targetShort = "com.xgimi.dynamicengine/.RemoteHotkeyService"
$curAccRaw = (& $Adb -s $Device shell "settings get secure enabled_accessibility_services" 2>$null)
$curAcc = (($curAccRaw -join "") -replace "[\r\n\s]+", "")
$services = @()
if ($curAcc -and $curAcc -ne "null") {
    foreach ($entry in ($curAcc -split ":")) {
        $e = $entry.Trim()
        if ($e -and $e -ne "null" -and $e -ne $targetLong -and $e -ne $targetShort) {
            $services += $e
        }
    }
}
$services += $targetLong
$newAcc = ($services -join ":")

& $Adb -s $Device shell "settings put secure enabled_accessibility_services '$newAcc'"
& $Adb -s $Device shell "settings put secure accessibility_enabled 1"
Start-Sleep -Seconds 1

$bound = Test-HotkeyBound $Device
if (-not $bound) {
    Write-Host "Retrying AccessibilityService bind toggle..." -ForegroundColor Yellow
    & $Adb -s $Device shell "settings put secure accessibility_enabled 0"
    Start-Sleep -Milliseconds 300
    & $Adb -s $Device shell "settings put secure enabled_accessibility_services '$newAcc'; settings put secure accessibility_enabled 1"
    Start-Sleep -Seconds 1
    $bound = Test-HotkeyBound $Device
}

if ($bound) {
    Write-Host "[OK] Permissions granted and RemoteHotkeyService is BOUND and active." -ForegroundColor Green
} else {
    Write-Host "[WARN] RemoteHotkeyService did not confirm binding automatically." -ForegroundColor Yellow
    Write-Host "       On Android 14, if restricted settings were blocked, open:" -ForegroundColor Yellow
    Write-Host "       Settings -> Apps -> XGIMI Dynamic Engine -> Allow restricted settings (top-right menu)" -ForegroundColor Yellow
    Write-Host "       Then Settings -> Accessibility -> XGIMI Dynamic Engine Hotkey -> ON." -ForegroundColor Yellow
}

Write-Host ""
Write-Host "[5/5] Launching XGIMI Dynamic Engine..." -ForegroundColor Cyan
& $Adb -s $Device shell "am start -n com.xgimi.dynamicengine/.MainActivity" | Out-Null

Write-Host ""
Write-Host "============================================================" -ForegroundColor Green
Write-Host "  INSTALL COMPLETE!" -ForegroundColor Green
Write-Host "============================================================" -ForegroundColor Green
Write-Host "Toggle 'Engine: ON' in the app on your Titan Noir."
Write-Host "Phone/Tablet Web Remote is available on http://${ProjectorIp}:8787"
Write-Host "using the 6-digit PIN shown on the app screen."
Write-Host "During playback: 2x Shortcut (Star) or Hold Menu/Settings opens the Quick-Tune Sidebar,"
Write-Host "2x Mute toggles A/B Bypass, and Hold Back toggles the top HUD."
Write-Host ""
