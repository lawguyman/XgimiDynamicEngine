<#
.SYNOPSIS
    Guided one-click installer for XGIMI Dynamic Engine v1.11.0 on XGIMI Titan Noir Max.
    - Auto-downloads Android Platform-Tools (ADB) if missing
    - If Network ADB (port 5555) is not yet enabled, downloads SystemUI Tuner,
      renames it to SystemUITuner.apk1 (XGIMI's file manager won't open .apk),
      copies it to a FAT32/exFAT USB stick, and guides turning on USB/Network ADB
    - Removes legacy com.xgimi.eblcontrol if present
    - Installs XgimiDynamicEngine-v1.11.0.apk, grants Overlay, Install & Android 14 restricted
      settings permissions, enables & verifies RemoteHotkeyService, and launches the app.

.EXAMPLE
    .\Install-XgimiTitanNoir.ps1
    .\Install-XgimiTitanNoir.ps1 -ProjectorIp 192.168.7.164
    .\Install-XgimiTitanNoir.ps1 -ProjectorIp 192.168.7.164 -SkipUsbSetup
    .\Install-XgimiTitanNoir.ps1 -ProjectorIp 192.168.7.164 -PairPort 37123 -PairCode 123456
#>
param(
    [string]$ProjectorIp = "",
    [int]$AdbPort = 5555,
    [int]$PairPort = 0,
    [string]$PairCode = "",
    [switch]$SkipUsbSetup
)

$ErrorActionPreference = "Stop"
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12 -bor [Net.ServicePointManager]::SecurityProtocol

$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$EngineApk = Join-Path $ScriptDir "XgimiDynamicEngine-v1.11.0.apk"
$SysUiApk1 = Join-Path $ScriptDir "SystemUITuner.apk1"
$SysUiUrl = "https://github.com/zacharee/Tweaker/releases/download/362/SystemUITuner_362-release.apk"
$PlatformToolsUrl = "https://dl.google.com/android/repository/platform-tools-latest-windows.zip"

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

function Test-ValidZipFile {
    param([string]$Path, [long]$MinBytes = 1024)
    if (-not (Test-Path $Path)) { return $false }
    $info = Get-Item $Path
    if ($info.Length -lt $MinBytes) { return $false }
    $fs = [System.IO.File]::OpenRead($Path)
    try {
        $b0 = $fs.ReadByte()
        $b1 = $fs.ReadByte()
        return ($b0 -eq 0x50 -and $b1 -eq 0x4B) # "PK"
    } finally {
        $fs.Dispose()
    }
}

function Download-FileVerified {
    param(
        [string]$Url,
        [string]$DestPath,
        [long]$MinBytes,
        [switch]$RequireZipMagic
    )
    $tmpPath = "$DestPath.download"
    if (Test-Path $tmpPath) { Remove-Item -Force $tmpPath }
    $prevProg = $ProgressPreference
    $ProgressPreference = "SilentlyContinue"
    try {
        Invoke-WebRequest -Uri $Url -OutFile $tmpPath -UseBasicParsing -MaximumRedirection 10 -Headers @{ "User-Agent" = "XgimiDynamicEngine-Installer/1.7.0" }
    } finally {
        $ProgressPreference = $prevProg
    }
    if (-not (Test-Path $tmpPath)) { throw "Download did not produce a file: $Url" }
    $len = (Get-Item $tmpPath).Length
    if ($len -lt $MinBytes) {
        Remove-Item -Force $tmpPath -ErrorAction SilentlyContinue
        throw "Downloaded file was unexpectedly small ($len bytes) from $Url"
    }
    if ($RequireZipMagic -and -not (Test-ValidZipFile -Path $tmpPath -MinBytes $MinBytes)) {
        Remove-Item -Force $tmpPath -ErrorAction SilentlyContinue
        throw "Downloaded file is not a valid APK/ZIP archive from $Url"
    }
    if (Test-Path $DestPath) { Remove-Item -Force $DestPath }
    Move-Item -Path $tmpPath -Destination $DestPath
    return $len
}

function Ensure-Adb {
    $found = Find-Adb
    if ($found) { return $found }

    Write-Host "ADB (adb.exe) was not found on this PC." -ForegroundColor Yellow
    $ans = (Read-Host "Download Google Android Platform-Tools (~8 MB) into this folder now? [Y/n]").Trim()
    if ($ans -and $ans -notmatch "^(y|yes)$") {
        Write-Host "Download Android Platform-Tools manually from:" -ForegroundColor Yellow
        Write-Host "  https://developer.android.com/tools/releases/platform-tools"
        Write-Host "Extract platform-tools into this folder, then re-run Install.bat."
        exit 1
    }

    $zipPath = Join-Path $ScriptDir "platform-tools-tmp.zip"
    try {
        Write-Host "Downloading Android Platform-Tools..." -ForegroundColor Cyan
        $bytes = Download-FileVerified -Url $PlatformToolsUrl -DestPath $zipPath -MinBytes 2000000 -RequireZipMagic
        Write-Host ("[OK] Downloaded {0:N1} MB. Extracting..." -f ($bytes / 1MB)) -ForegroundColor Green
        Expand-Archive -Path $zipPath -DestinationPath $ScriptDir -Force
    } finally {
        if (Test-Path $zipPath) { Remove-Item -Force $zipPath -ErrorAction SilentlyContinue }
    }

    $found = Find-Adb
    if (-not $found) { throw "Platform-Tools extracted, but adb.exe was not found." }
    return $found
}

function Get-RemovableDrives {
    $drives = @()
    try {
        $raw = Get-CimInstance -ClassName Win32_LogicalDisk -Filter "DriveType=2" -ErrorAction Stop
        if ($raw) { $drives = @($raw) }
    } catch {
        try {
            $raw = Get-WmiObject -Class Win32_LogicalDisk -Filter "DriveType=2" -ErrorAction Stop
            if ($raw) { $drives = @($raw) }
        } catch {
            $drives = @()
        }
    }
    return $drives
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

function Invoke-AdbShellIgnoreErr {
    param([string]$DeviceId, [string]$ShellCmd)
    Invoke-AdbIgnoreErr @("-s", $DeviceId, "shell", $ShellCmd) | Out-Null
}

function Test-AdbConnected {
    param([string]$DeviceId)
    Invoke-AdbIgnoreErr @("disconnect", $DeviceId) | Out-Null
    $connOut = (Invoke-AdbIgnoreErr @("connect", $DeviceId)) -join " "
    if ($connOut) { Write-Host $connOut }
    $state = ((Invoke-AdbIgnoreErr @("-s", $DeviceId, "get-state")) -join "").Trim()
    return ($state -eq "device")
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

function Invoke-SystemUiTunerBootstrap {
    Write-Host ""
    Write-Host "============================================================" -ForegroundColor Yellow
    Write-Host "  First-Time Setup: Enable Network ADB via SystemUI Tuner" -ForegroundColor Yellow
    Write-Host "============================================================" -ForegroundColor Yellow
    Write-Host "XGIMI Titan Noir's file manager does NOT open .apk files." -ForegroundColor Yellow
    Write-Host "This script downloads SystemUI Tuner and renames it to .apk1" -ForegroundColor Yellow
    Write-Host "so you can install it from a FAT32 or exFAT USB stick." -ForegroundColor Yellow
    Write-Host ""
    Write-Host "Security heads-up: Titan Noir firmware does not check ADB keys," -ForegroundColor DarkYellow
    Write-Host "so anyone on your LAN gets shell access on port 5555." -ForegroundColor DarkYellow
    Write-Host "NEVER port-forward 5555 on your router. (Credit: Lumen OS project)" -ForegroundColor DarkYellow
    Write-Host ""

    if (Test-ValidZipFile -Path $SysUiApk1 -MinBytes 500000) {
        $existingMb = (Get-Item $SysUiApk1).Length / 1MB
        Write-Host ("[OK] Using existing SystemUITuner.apk1 ({0:N1} MB)." -f $existingMb) -ForegroundColor Green
    } else {
        Write-Host "Downloading SystemUI Tuner (v362) as SystemUITuner.apk1..." -ForegroundColor Cyan
        $bytes = Download-FileVerified -Url $SysUiUrl -DestPath $SysUiApk1 -MinBytes 500000 -RequireZipMagic
        Write-Host ("[OK] Saved SystemUITuner.apk1 ({0:N1} MB) to:" -f ($bytes / 1MB)) -ForegroundColor Green
        Write-Host "     $SysUiApk1"
    }

    Write-Host ""
    $copied = $false
    while (-not $copied) {
        $drives = Get-RemovableDrives
        if ($drives.Count -gt 0) {
            Write-Host "Detected removable USB drive(s):" -ForegroundColor Cyan
            for ($i = 0; $i -lt $drives.Count; $i++) {
                $d = $drives[$i]
                $fs = if ($d.FileSystem) { $d.FileSystem } else { "Unknown" }
                $lbl = if ($d.VolumeName) { $d.VolumeName } else { "No label" }
                $warn = ""
                if ($fs -and $fs -notin @("FAT32", "exFAT", "FAT")) {
                    $warn = "  [WARNING: format as FAT32 or exFAT if projector can't read NTFS]"
                }
                Write-Host ("  [{0}] {1}\  ({2}, {3}){4}" -f ($i + 1), $d.DeviceID, $lbl, $fs, $warn)
            }
            Write-Host "  [R] Refresh USB drives"
            Write-Host "  [S] Skip automatic copy (I will copy SystemUITuner.apk1 myself)"
            $pick = (Read-Host "Choose a USB drive number to copy SystemUITuner.apk1").Trim()
            if ($pick -match "^(r|R)$") { continue }
            if ($pick -match "^(s|S)$") { break }
            $idx = 0
            if ([int]::TryParse($pick, [ref]$idx) -and $idx -ge 1 -and $idx -le $drives.Count) {
                $targetRoot = "$($drives[$idx - 1].DeviceID)\"
                $destFile = Join-Path $targetRoot "SystemUITuner.apk1"
                Copy-Item -Path $SysUiApk1 -Destination $destFile -Force
                $srcLen = (Get-Item $SysUiApk1).Length
                $dstLen = (Get-Item $destFile).Length
                if ($dstLen -ne $srcLen) {
                    throw "USB copy size mismatch ($dstLen vs $srcLen bytes)."
                }
                Write-Host "[OK] Copied SystemUITuner.apk1 to $destFile" -ForegroundColor Green
                $copied = $true
            } else {
                Write-Host "Invalid selection. Enter 1..$($drives.Count), R, or S." -ForegroundColor Yellow
            }
        } else {
            Write-Host "No removable USB drive detected." -ForegroundColor Yellow
            Write-Host "Insert a FAT32 or exFAT USB stick, then press [R] to refresh,"
            Write-Host "or press [S] to copy $SysUiApk1 manually."
            $pick = (Read-Host "Choice [R/S]").Trim()
            if ($pick -match "^(s|S)$") { break }
        }
    }

    Write-Host ""
    Write-Host "Now follow these steps on your XGIMI Titan Noir:" -ForegroundColor Cyan
    Write-Host "  1. Plug the FAT32/exFAT USB stick containing SystemUITuner.apk1 into the projector."
    Write-Host "  2. Open the projector's File Manager, open SystemUITuner.apk1, and choose"
    Write-Host "     'Package installer'. Allow 'Unknown sources' if it asks."
    Write-Host "  3. Open SystemUI Tuner and tap OK when it offers to turn on USB debugging."
    Write-Host "     (Network ADB is now ON on port $AdbPort and stays ON after reboots.)"
    Write-Host ""
}

Write-Host "============================================================" -ForegroundColor Cyan
Write-Host "  XGIMI Dynamic Engine v1.7.0 (Titan Noir) - Installer" -ForegroundColor Cyan
Write-Host "============================================================" -ForegroundColor Cyan
Write-Host ""

if (-not (Test-Path $EngineApk)) { throw "Missing file: $EngineApk" }

$Adb = Ensure-Adb
Write-Host "[OK] Using ADB: $Adb" -ForegroundColor Green

if (-not $ProjectorIp) {
    Write-Host ""
    Write-Host "Tip: Find your projector's IP in Settings -> Network & Internet." -ForegroundColor DarkGray
    $ProjectorIp = Read-Host "Enter your XGIMI Titan Noir IP address (e.g. 192.168.7.212)"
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
$connected = Test-AdbConnected $Device
if (-not $connected -and -not $SkipUsbSetup) {
    Invoke-SystemUiTunerBootstrap
    while (-not $connected) {
        $ans = (Read-Host "Press ENTER to retry connecting to $Device, type a new IP, or Q to quit").Trim()
        if ($ans -match "^(q|Q)$") {
            Write-Host "Cancelled. Re-run Install.bat once Network ADB is enabled." -ForegroundColor Yellow
            exit 1
        }
        if ($ans -match "^\d{1,3}(\.\d{1,3}){3}$") {
            $ProjectorIp = $ans
            $Device = "${ProjectorIp}:${AdbPort}"
        }
        Write-Host "Retrying connection to $Device..." -ForegroundColor Cyan
        $connected = Test-AdbConnected $Device
        if (-not $connected) {
            Write-Host "Still not connected to $Device. Make sure SystemUI Tuner enabled USB debugging and the IP matches." -ForegroundColor Yellow
        }
    }
} elseif (-not $connected) {
    Write-Host ""
    Write-Host "Could not connect to $Device." -ForegroundColor Red
    Write-Host "Re-run without -SkipUsbSetup to launch the guided SystemUITuner.apk1 setup." -ForegroundColor Yellow
    exit 1
}
Write-Host "[OK] Connected to $Device" -ForegroundColor Green

Write-Host ""
Write-Host "[2/5] Checking for legacy com.xgimi.eblcontrol..." -ForegroundColor Cyan
$hasLegacy = (Invoke-AdbIgnoreErr @("-s", $Device, "shell", "pm list packages com.xgimi.eblcontrol")) -join "`n"
if ($hasLegacy -match "com\.xgimi\.eblcontrol") {
    Write-Host "Removing legacy com.xgimi.eblcontrol so it does not compete for VSSCapture/laser..." -ForegroundColor Yellow
    Invoke-AdbIgnoreErr @("-s", $Device, "uninstall", "com.xgimi.eblcontrol") | Out-Null
} else {
    Write-Host "[OK] No conflicting legacy EBL package found." -ForegroundColor Green
}

Write-Host ""
Write-Host "[3/5] Installing XGIMI Dynamic Engine v1.8.0..." -ForegroundColor Cyan
& $Adb -s $Device install -r $EngineApk
if ($LASTEXITCODE -ne 0) { throw "Failed to install XGIMI Dynamic Engine APK." }
Write-Host "[OK] Installed v1.8.0." -ForegroundColor Green

Write-Host ""
Write-Host "[4/5] Granting Overlay, Restricted Settings & Remote Hotkey permissions..." -ForegroundColor Cyan
Invoke-AdbShellIgnoreErr $Device "appops set com.xgimi.dynamicengine SYSTEM_ALERT_WINDOW allow"
Invoke-AdbShellIgnoreErr $Device "appops set --uid com.xgimi.dynamicengine SYSTEM_ALERT_WINDOW allow"
Invoke-AdbShellIgnoreErr $Device "appops set com.xgimi.dynamicengine ACCESS_RESTRICTED_SETTINGS allow"
Invoke-AdbShellIgnoreErr $Device "appops set --uid com.xgimi.dynamicengine ACCESS_RESTRICTED_SETTINGS allow"
Invoke-AdbShellIgnoreErr $Device "appops set com.xgimi.dynamicengine REQUEST_INSTALL_PACKAGES allow"
Invoke-AdbShellIgnoreErr $Device "appops set --uid com.xgimi.dynamicengine REQUEST_INSTALL_PACKAGES allow"

$targetLong = "com.xgimi.dynamicengine/com.xgimi.dynamicengine.RemoteHotkeyService"
$targetShort = "com.xgimi.dynamicengine/.RemoteHotkeyService"
$curAccRaw = Invoke-AdbIgnoreErr @("-s", $Device, "shell", "settings get secure enabled_accessibility_services")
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
Write-Host "Phone/Tablet Web Remote: http://${ProjectorIp}:8787"
Write-Host "  (No PIN required by default; add a custom 4-8 digit PIN in General if desired.)"
Write-Host "During playback: 2x Shortcut (Star) or Hold Menu/Settings opens Quick-Tune,"
Write-Host "2x Mute toggles A/B Bypass, and Hold Back toggles the top HUD."
Write-Host "Reminder: NEVER port-forward TCP port 5555 on your router." -ForegroundColor DarkYellow
Write-Host ""
