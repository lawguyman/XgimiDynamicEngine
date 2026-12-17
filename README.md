# XGIMI Dynamic Engine (`v1.2.0`) — XGIMI Titan Noir

Real-time **fine RAM-only laser dimming (`3..1000`)**, **256-point 12-bit hardware Dynamic Gamma LUT (`0..4095`)**, and **immediate Fade-to-Black (FFTB) laser blackout** for the **XGIMI Titan Noir** (`H0063` / MediaTek MT9655 / Android 14), supporting both **SDR** and **HDR10**.

- **100% RAM-only hardware writes** — zero flash/NVRAM wear (`bSave=false` laser writes and pure RAM `MI_DISP_SetPictureParam` 256-pt LUT writes). Turning the engine off or uninstalling restores 100% factory laser and neutral identity LUT.
- **No Shizuku or root required** — runs natively as a foreground Android service and survives reboots cleanly.
- **One-click Windows installer & uninstaller included** (`Install.bat` / `Uninstall.bat`).

---

## Key Features

1. **Joint Fine Laser (`3..1000`) + 256-Point 12-Bit Hardware Dynamic Gamma (SDR & HDR10)**
   - **Luminance-Invariant Compensation:** Drops laser output on dark scenes while reshaping the MT9655 hardware 256-point 12-bit LUT in ~0.6 ms so faces and midtones keep full brightness while the black floor drops proportionally.
   - **C1-Continuous Highlight Shoulder:** Smooth rational roll-off above your chosen `Highlight Knee` (`65%`, `75%`, `85%`) up to `4095` — preventing hard clipping and banding on stars, candles, and HDR speculars.
   - **Dark-Toe Shadow Detail (`Off / Low / Med / High`):** Gently separates near-black detail (`< 14%`) while strictly pinning code `0 -> 0` (zero black-floor lift).
   - **Phase-Aligned Commits:** Updates laser first and commits the matching 256-pt LUT immediately so transitions are dip-free and flash-free.
2. **Pre-LUT Anti-Pump Scene Analysis (`VSSCapture`)**
   - Captures pre-LUT decoded video frames (`MON_OUT` with `MAIN` fallback) so LUT changes never feed back into scene detection.
   - Automatic symmetric letterbox cropping, subtitle strip isolation (`14%` bottom mask, never masked from FFTB), 2-frame shot-cut confirmation (rejects single-frame lightning/muzzle flashes), and `±2.5%` hysteresis deadband.
3. **Immediate FFTB (Full-Frame Total Blackout)**
   - Triggers on the **1st detected pure-black frame** (`FFTB_ENTRY_FRAMES = 1`) with smooth perceptual fade-out (`Instant / Fast / Cinema / Slow`) down to `3/1000` before cutting laser output completely OFF (`0` nits).
   - **Zero-debounce wake** at `3/1000` on the first non-black or subtitle pixel + `1.5 s` stale-frame failsafe.
4. **Over-Video Top Telemetry HUD & Quick-Tune Sidebar**
   - Open live controls over Kodi, HDMI, or streaming apps using **`2x Shortcut (Star)`**, **`2x Mute`** (automatically unmuting audio), **`Hold Menu / Gear / Info`**, or **`Hold Back`**.
5. **PIN-Protected Phone / Tablet Web Remote (`http://<PROJECTOR_IP>:8787`)**
   - Log in from any phone or tablet browser on your LAN using the **6-digit random PIN** displayed in the TV app screen.
   - Adjust all engine controls live, monitor real-time telemetry (`SDR/HDR`, laser level, LUT gain, APL / P99.5, FFTB state), toggle the Engine ON/OFF, or rotate the Web PIN from the TV to immediately invalidate all active browser sessions.
   - Built on an embedded zero-dependency Java HTTP server with constant-time PIN verification (`MessageDigest.isEqual`), 5-attempt 60-second IP lockout (`HTTP 429`), and `HttpOnly; SameSite=Strict` session cookies (up to 16 concurrent sessions, 24h TTL).

---

## One-Click Installation (Windows)

### Before You Run the Installer (1 Minute)
1. **On your XGIMI Titan Noir projector:**
   - Go to **Settings -> System -> About** and click **Android TV OS Build** 7 times to unlock Developer Options.
   - Go to **Settings -> System -> Developer options** and turn **ON** **USB debugging** (and **Wireless debugging** if shown).
   - Note your projector's IP address in **Settings -> Network & Internet** (e.g., `192.168.7.164`).
2. **On your Windows PC:**
   - Make sure your PC is on the same network as the projector.
   - Make sure **ADB** (`adb.exe`) is installed (download [Android Platform-Tools](https://developer.android.com/tools/releases/platform-tools) and add to `PATH` or drop `adb.exe` + its DLLs into the unzipped installer folder).

### Install Steps
1. Download and **unzip** `XgimiDynamicEngine-v1.2.0-InstallPackage.zip`.
2. Double-click **`Install.bat`** (or run `.\Install-XgimiTitanNoir.ps1` in PowerShell).
3. Enter your Titan Noir's **IP address** when prompted (and accept the **"Allow USB debugging?"** prompt on the projector screen).
4. The script automatically:
   - Removes any legacy `com.xgimi.eblcontrol` app if present (so it doesn't compete for `VSSCapture` or laser control)
   - Installs **`XgimiDynamicEngine-v1.2.0.apk`**
   - Grants **Overlay (`SYSTEM_ALERT_WINDOW`)** and Android 14 package + UID **Restricted Settings (`ACCESS_RESTRICTED_SETTINGS`)**
   - Enables and verifies the **`RemoteHotkeyService`** accessibility service cleanly
   - Launches the app so you can toggle **Engine: ON** and view your **Web Remote URL + 6-digit PIN**

### Manual ADB Install (Optional)
```powershell
adb connect <PROJECTOR_IP>:5555
adb -s <PROJECTOR_IP>:5555 uninstall com.xgimi.eblcontrol
adb -s <PROJECTOR_IP>:5555 install -r XgimiDynamicEngine-v1.2.0.apk
adb -s <PROJECTOR_IP>:5555 shell appops set com.xgimi.dynamicengine SYSTEM_ALERT_WINDOW allow
adb -s <PROJECTOR_IP>:5555 shell appops set --uid com.xgimi.dynamicengine SYSTEM_ALERT_WINDOW allow
adb -s <PROJECTOR_IP>:5555 shell appops set com.xgimi.dynamicengine ACCESS_RESTRICTED_SETTINGS allow
adb -s <PROJECTOR_IP>:5555 shell appops set --uid com.xgimi.dynamicengine ACCESS_RESTRICTED_SETTINGS allow
adb -s <PROJECTOR_IP>:5555 shell settings put secure enabled_accessibility_services com.xgimi.dynamicengine/com.xgimi.dynamicengine.RemoteHotkeyService
adb -s <PROJECTOR_IP>:5555 shell settings put secure accessibility_enabled 1
adb -s <PROJECTOR_IP>:5555 shell am start -n com.xgimi.dynamicengine/.MainActivity
```

---

## Controls & Uses

Open the Quick-Tune Sidebar over video with **`2x Shortcut (Star)`**, **`2x Mute`**, **`Hold Menu / Settings / Info`**, or **`Hold Back`**.

| Control | Options | Default | What It Does & When to Use It |
| :--- | :--- | :---: | :--- |
| **Engine** | `ON` / `OFF` | `OFF` | Master switch and instant before/after A/B bypass (restores factory laser & flat LUT when `OFF`). |
| **Dimming Floor** | `3, 15, 25, 45, 75, 120, 200 / 1000` | `25` | Minimum active laser floor before FFTB blackout. Lower = deeper dark-scene blacks. |
| **Strength** | `Subtle (4x)`, `Cinema (6x)`, `Deep (8x)` | `Cinema (6x)` | Controls how aggressively the laser dims and the max compensating LUT gain cap. |
| **256-pt LUT Comp** | `ON` / `OFF` | `ON` | Real-time 256-point 12-bit hardware dynamic gamma compensation (toggle for instant A/B). |
| **Highlight Knee** | `65%`, `75%`, `85%` | `75%` | Point where the C1 highlight shoulder begins rolling off into `4095`. Lower = more highlight headroom; higher = punchier midtones. |
| **Shadow Detail** | `Off`, `Low`, `Med`, `High` | `Low` | Gentle dark-toe separation below `14%` while keeping black `0` strictly pinned at `0`. |
| **FFTB Blackout** | `ON` / `OFF` | `ON` | Cuts laser completely OFF (`0` nits) on pure-black frames. |
| **FFTB Sensitivity** | `Strict`, `Balanced`, `Video Black`, `Aggressive` | `Video Black` | Black threshold & non-black pixel tolerance (`Video Black` handles slight movie noise cleanly). |
| **FFTB Fade** | `Instant`, `Fast`, `Cinema`, `Slow` | `Cinema` | Laser fade-out / wake speed (`0 ms`, `300 ms`, `650 ms`, `1200 ms`). |
| **Top HUD Overlay** | `ON` / `OFF` | `ON` | Single-line live telemetry bar (`Signal | APL / P99.5 | Laser | LUT Gain | FFTB`), excluded from capture analysis. |
| **Phone/Tablet Web UI** | `ON` / `OFF` | `ON` | Runs the LAN remote server on port `8787` (`http://<PROJECTOR_IP>:8787`), even while the main PQ engine is `OFF`. |
| **Rotate Web PIN** | Action button | Random 6-digit | Generates a fresh 6-digit `SecureRandom` PIN and immediately logs out all active phone/tablet browser sessions. |

---

## Clean Uninstall (100% Factory Restore)

Double-click **`Uninstall.bat`** (or run `.\Uninstall-XgimiTitanNoir.ps1`), enter your projector's IP address, and the script will stop the engine (restoring factory laser + flat LUT), remove the accessibility hook, and uninstall `com.xgimi.dynamicengine`.
