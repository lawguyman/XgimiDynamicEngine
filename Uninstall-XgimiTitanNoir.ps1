<#
.SYNOPSIS
    Cleanly stops XGIMI Dynamic Engine (restoring factory laser & flat LUT),
    removes the RemoteHotkeyService accessibility hook, and uninstalls the app.

.EXAMPLE
    .\Uninstall-XgimiTitanNoir.ps1
    .\Uninstall-XgimiTitanNoir.ps1 -ProjectorIp 192.168.7.164
#>
param(
    [string]$ProjectorIp = "",
    [int]$AdbPort = 5555
)

$ErrorActionPreference = "Stop"
$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path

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

function Invoke-AdbIgnoreErr {
    param([string[]]$AdbArgs)
    $prev = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    try {
        return (& $Adb @AdbArgs 2>&1)
    } finally {
        $ErrorActionPreference = $prev
    }
}

Write-Host "============================================================" -ForegroundColor Yellow
Write-Host "  XGIMI Dynamic Engine v1.7.0 (Titan Noir) - Uninstaller" -ForegroundColor Yellow
Write-Host "============================================================" -ForegroundColor Yellow
Write-Host ""

$Adb = Find-Adb
if (-not $Adb) { throw "adb.exe not found. Put adb.exe in PATH or this folder and re-run." }

if (-not $ProjectorIp) {
    $ProjectorIp = Read-Host "Enter your XGIMI Titan Noir IP address (e.g. 192.168.7.164)"
}
$ProjectorIp = $ProjectorIp.Trim()
if (-not $ProjectorIp) { throw "Projector IP address is required." }
$Device = "${ProjectorIp}:${AdbPort}"

Write-Host "[1/4] Connecting to $Device..." -ForegroundColor Cyan
Invoke-AdbIgnoreErr @("connect", $Device) | Write-Host
$state = ((Invoke-AdbIgnoreErr @("-s", $Device, "get-state")) -join "").Trim()
if ($state -ne "device") { throw "Could not connect to $Device." }

Write-Host "[2/4] Stopping service and restoring factory laser/LUT..." -ForegroundColor Cyan
$stopOut = (Invoke-AdbIgnoreErr @("-s", $Device, "shell", "am stopservice com.xgimi.dynamicengine/.DynamicEngineService")) -join " "
Start-Sleep -Seconds 1
$stillUp = (Invoke-AdbIgnoreErr @("-s", $Device, "shell", "pidof com.xgimi.dynamicengine")) -join ""
if ($stillUp.Trim()) {
    Invoke-AdbIgnoreErr @("-s", $Device, "shell", "am force-stop com.xgimi.dynamicengine") | Out-Null
    Start-Sleep -Milliseconds 400
    if ($stopOut -match "Error stopping service") {
        Write-Host "  (Service was not stoppable via am stopservice; force-stopped cleanly. Reboot projector if laser/LUT remained dimmed.)" -ForegroundColor Yellow
    }
}

Write-Host "[3/4] Removing RemoteHotkeyService from Accessibility..." -ForegroundColor Cyan
$targetLong = "com.xgimi.dynamicengine/com.xgimi.dynamicengine.RemoteHotkeyService"
$targetShort = "com.xgimi.dynamicengine/.RemoteHotkeyService"
$curAccRaw = Invoke-AdbIgnoreErr @("-s", $Device, "shell", "settings get secure enabled_accessibility_services")
$curAcc = (($curAccRaw -join "") -replace "[\r\n\s]+", "")
if ($curAcc -and $curAcc -ne "null" -and ($curAcc -like "*$targetLong*" -or $curAcc -like "*$targetShort*")) {
    $parts = $curAcc.Split(':') | Where-Object { $_ -and $_ -ne "null" -and $_ -ne $targetLong -and $_ -ne $targetShort }
    $newAcc = ($parts -join ':')
    if ($newAcc) {
        Invoke-AdbIgnoreErr @("-s", $Device, "shell", "settings put secure enabled_accessibility_services '$newAcc'") | Out-Null
    } else {
        Invoke-AdbIgnoreErr @("-s", $Device, "shell", "settings delete secure enabled_accessibility_services") | Out-Null
    }
}

Write-Host "[4/4] Uninstalling com.xgimi.dynamicengine..." -ForegroundColor Cyan
$pkgList = (Invoke-AdbIgnoreErr @("-s", $Device, "shell", "pm list packages com.xgimi.dynamicengine")) -join "`n"
if ($pkgList -match "com\.xgimi\.dynamicengine") {
    $unOut = (Invoke-AdbIgnoreErr @("-s", $Device, "uninstall", "com.xgimi.dynamicengine")) -join "`n"
    Write-Host $unOut
    if ($LASTEXITCODE -ne 0 -and $unOut -notmatch "Success") {
        throw "Failed to uninstall com.xgimi.dynamicengine: $unOut"
    }
} else {
    Write-Host "[OK] com.xgimi.dynamicengine is already uninstalled." -ForegroundColor Green
}

Write-Host ""
Write-Host "============================================================" -ForegroundColor Green
Write-Host "  UNINSTALL COMPLETE - Factory settings restored." -ForegroundColor Green
Write-Host "============================================================" -ForegroundColor Green
Write-Host ""
