# XGIMI Dynamic Engine (`v1.5.1`) — XGIMI Titan Noir

Real-time **fine RAM-only laser dimming (`3..1000`)**, **256-point 12-bit hardware Dynamic Gamma LUT (`0..4095`)**, **immediate Fade-to-Black (FFTB) laser blackout**, **independent SDR & HDR10 profiles**, and a **LAN Web Remote with Live Histogram Video & Interactive EOTF/Gamma Graph** for the **XGIMI Titan Noir** (`H0063` / MediaTek MT9655 / Android 14).

- **100% RAM-only hardware writes** — zero flash/NVRAM wear (`bSave=false` laser writes and pure RAM `disp_set_gamma_curve` 256-pt LUT writes). Disabling, bypassing, or uninstalling restores 100% factory laser and neutral identity LUT.
- **No Shizuku or root required** — runs natively as a foreground Android service and survives reboots cleanly.
- **One-click Windows installer & uninstaller included** (`Install.bat` / `Uninstall.bat`).

---

## Key Features (`v1.5.1`)

1. **Independent SDR & HDR10 Profiles (`Auto-Follow` by Live Signal)**
   - **SDR Profile (Gamma `2.2`):** Switch between **`Gain + Knee`** (luminance-invariant `2.2` below the C1 rational highlight shoulder) and **`Dynamic Gamma`** (conventional pure power-law $x^{\gamma_{\text{dyn}}}$ with no highlight knee).
   - **HDR10 Profile (SMPTE ST.2084 PQ):** Linearizes scenes using true **ST.2084 PQ nits** normalized to your calibrated **`Measured Peak Nits`** (`50..500`, default `170`) with an automatic `0%–2%` near-black protection guard.
   - Separate per-signal presets for **Dimming Floor**, **Dimming Strength / Max Gain**, **256-pt LUT Comp**, **Highlight Knee**, **Shadow Detail**, and **Low-End LUT Brightness**.
2. **Low-End LUT Brightness Slider (`-20..+20`) & Live EOTF/Gamma Graph**
   - Shapes very low input codes (`1%–15%` IRE) directly inside the 256-pt LUT while strictly pinning code `0 -> 0` (zero black-floor lift) and leaving midtones and highlights untouched.
   - Works smoothly with both `Gain + Knee` and `Dynamic Gamma`, and at any laser level (including `L = 1.0`).
3. **Laser Diode Roll-Off & Low-Laser Per-Channel RGB Tint Trim**
   - **Laser Curve Compensation (`Linear`, `Diode Soft`, `Diode Deep`):** Binary-search inversion corrects laser diode efficiency droop at low current levels so commanded light matches LUT gain.
   - **Per-Channel RGB Trim (`-10%..+10%`, `Uniform` / `Shadow-Bias`):** White-point normalized independent R/G/B 256-pt LUTs (zero early `4095` clipping) faded smoothly below `250/1000` laser to neutralize low-current laser color shift.
4. **Perceptual Anti-Pump Scene Analysis (`VSSCapture` Pre-LUT & Direction-Aware Commits)**
   - Pre-LUT capture (`MON_OUT` with `MAIN` fallback, post-LUT inverse 256-pt de-compensation fallback, and vendor-first native library staging including Android 14 `libdl_android.so`/`ld-android.so` deps) prevents LUT feedback loops, paired with Peak-RGB `max(R,G,B)` chroma headroom protection, BT.2020 HDR10 luma, Weber JND steady-shot rate limits (`0.22/s` down, `0.45/s` up), 2-frame shot-cut confirmation, variance-adaptive firelight anti-pump, shadow-density fog guard, smart 16:9 bottom-band unmasking, subtitle-only black `<=3.0x` LUT gain cap, and **Static UI Hold** (freezes dimming after `2 s` on non-black still menus while exempting pure/near-black frames so FFTB fades and blackouts are never interrupted).
   - **Direction-Aware Hardware Commits & Crash-Safe Ceiling Recovery:** Runs at `40 ms` steady / `25 ms` (40 Hz) fade cadence — drops laser first when dimming and raises LUT first when brightening to eliminate overshoot flashes. Isolates SDR ↔ HDR10 NVRAM gamma switches with RAM-only LUT reset, tracks live user brightness/Eco changes (2-poll `externalLaserOverride` hardening), smoothly recovers on DRM/HDCP capture loss, and restores saved laser ceiling after abnormal termination.
5. **Immediate FFTB (Full-Frame Total Blackout) + 40 Hz Fade Times + Instant A/B Bypass**
   - Blanks laser to `0` nits with **4 selectable fade profiles**: **`Instant (0s)`**, **`Fast (0.5s)`**, **`Cinema (1.0s)`**, and **`Slow (2.0s)`** (smoothly ramping down on pure-black frames at 40 Hz), 4-phase interleaved `2x2` full-frame scan, instant wake on the 1st non-blank or subtitle pixel at `3/1000`, and a `1.5 s` stale-frame failsafe.
   - **Instant A/B Bypass (`2x Mute`):** Instantly compares raw factory laser + flat LUT against processed output without tearing down `VSSCapture`.
6. **LAN Web App: Live Histogram Video + Interactive EOTF/Gamma Curve (`http://<PROJECTOR_IP>:8787`)**
   - Log in from any phone, tablet, or laptop browser on your LAN with the **6-digit PIN** shown on the TV screen (`MessageDigest.isEqual` constant-time verify, 5-strike 60 s lockout, `HttpOnly; SameSite=Strict` cookies).
   - Streams `~8 Hz` `<canvas>` **Live Histogram Video** (64-bin teal **Luma `Y`**, amber **Peak-RGB**, `APL/P90/P95/P99.5`, live 65-pt LUT overlay, 15 s rolling timeline, **Pause / Frame Scrub / Record WebM**) alongside a dedicated interactive **EOTF / Gamma Canvas** (`EOTF/Gamma`, `0–20% Toe` zoom, `Eff Gamma` / PQ tracking, dynamic input-space `KNEE` marker, and shaded slider delta).
7. **Native DBLE Auto-Suppression Guard + Optional ANSI Optical Scatter Guard + Web PIN in Overlay**
   - Monitors `xgimi.hardware.gmpf.IDisplayManager` `getDynamicBlackType` (`TX 174`) on engine startup, immediately after SDR ↔ HDR10 signal switches, and every 500 ms poll (`Block Native DBLE`, ON by default), automatically disabling native DBLE (`TX 172` with `0`, zero toast, zero steady-state writes) whenever projector firmware re-enables it across picture modes, HDMI inputs, or lumens resets.
   - **Optional ANSI Optical Scatter Guard (`OFF` by default):** Models intra-scene optical scatter from your Iris preset (`f/2.0..f/7.0` or `Dynamic Iris` coordination) and native/ANSI contrast ratios to raise the laser floor and cap LUT gain on high-scatter scenes, reporting live `ANSI Scatter` nits telemetry when enabled.
   - Pins the live Web Remote URL and 6-digit PIN at the top of the **Quick-Tune Sidebar** overlay over live video for instant phone/tablet login without leaving playback.

---

## One-Click Installation (Windows)

### Before You Run the Installer (1 Minute)
1. **On your XGIMI Titan Noir projector:**
   - Go to **Settings -> System -> About** and click **Android TV OS Build** 7 times to unlock Developer Options.
   - Go to **Settings -> System -> Developer options** and turn **ON** **USB debugging** (and **Wireless debugging** if shown).
   - Note your projector's IP address in **Settings -> Network & Internet**.
2. **On your Windows PC:**
   - Ensure your PC is on the same LAN as the projector and **ADB** (`adb.exe`) is available on `PATH` (or placed in the unzipped installer folder).

### Install Steps
1. Download and **unzip** `XgimiDynamicEngine-v1.5.1-InstallPackage.zip`.
2. Double-click **`Install.bat`** (or run `.\Install-XgimiTitanNoir.ps1` in PowerShell).
3. Enter your Titan Noir's **IP address** when prompted (and accept **"Allow USB debugging?"** on the projector).
4. The script automatically removes any legacy `com.xgimi.eblcontrol`, installs **`XgimiDynamicEngine-v1.5.1.apk`**, grants **`SYSTEM_ALERT_WINDOW`** + Android 14 package/UID **`ACCESS_RESTRICTED_SETTINGS`**, enables **`RemoteHotkeyService`**, and launches the app.

### Manual ADB Install (Optional)
```powershell
adb connect <PROJECTOR_IP>:5555
adb -s <PROJECTOR_IP>:5555 uninstall com.xgimi.eblcontrol
adb -s <PROJECTOR_IP>:5555 install -r XgimiDynamicEngine-v1.5.1.apk
adb -s <PROJECTOR_IP>:5555 shell appops set com.xgimi.dynamicengine SYSTEM_ALERT_WINDOW allow
adb -s <PROJECTOR_IP>:5555 shell appops set com.xgimi.dynamicengine ACCESS_RESTRICTED_SETTINGS allow
adb -s <PROJECTOR_IP>:5555 shell settings put secure enabled_accessibility_services com.xgimi.dynamicengine/com.xgimi.dynamicengine.RemoteHotkeyService
adb -s <PROJECTOR_IP>:5555 shell settings put secure accessibility_enabled 1
adb -s <PROJECTOR_IP>:5555 shell am start -n com.xgimi.dynamicengine/.MainActivity
```
*(On Android 14, if `RemoteHotkeyService` is marked Restricted in Accessibility settings, also grant `ACCESS_RESTRICTED_SETTINGS` via `--uid <pkgUid>` using `Install-XgimiTitanNoir.ps1`.)*

---

## Remote Hotkeys & Controls

- **`2x Shortcut (Star)`** or **`2x / Hold Menu / Info`**: Open / close the Quick-Tune Sidebar over live video
- **`2x Mute`**: Toggle **Instant A/B Bypass** (passes the 2nd Mute through so audio stays unmuted)
- **`Hold Back` (750 ms)**: Toggle the Top Telemetry HUD

| Control | Scope | Options | Default | What It Does |
| :--- | :---: | :--- | :---: | :--- |
| **Engine** | Global | `ON` / `OFF` | `OFF` | Master switch; `OFF` restores factory laser & neutral LUT while keeping Web Remote standby available. |
| **Instant A/B Bypass** | Global | `OFF` / `BYPASSED` | `OFF` | Instant raw vs. processed comparison (`2x Mute` or UI button). |
| **Dimming Floor** | SDR / HDR | `3, 15, 25, 45, 75, 120, 200` | `25` | Minimum active laser before FFTB blackout. |
| **Strength / Max Gain** | SDR / HDR | `Subtle (4x)`, `Cinema (6x)`, `Deep (8x)` | `Cinema (6x)` | Laser dimming aggressiveness & LUT gain cap. |
| **256-pt LUT Comp** | SDR / HDR | `ON` / `OFF` | `ON` | Enables/disables dynamic 256-pt LUT shaping for that profile. |
| **SDR Curve Mode** | SDR Only | `Gain + Knee` / `Dynamic Gamma` | `Gain + Knee` | Choose luminance-invariant `2.2` + shoulder vs. pure power-law dynamic gamma. |
| **Highlight Knee** | SDR / HDR | `65%`, `75%`, `85%` | `75%` | Rational C1 highlight roll-off threshold (hidden in `Dynamic Gamma`). |
| **Shadow Detail** | SDR / HDR | `Off`, `Low`, `Med`, `High` | `Low` | Gentle dark-toe separation (`<14%`), with automatic `0%–2%` HDR PQ guard. |
| **Low-End LUT Lift** | SDR / HDR | `-20 .. +20` | `0` | Precision `1%–15%` toe brightness slider pinning code `0 -> 0` and leaving midtones untouched. |
| **Measured Peak Nits** | HDR Only | `50 .. 500` (`170`) | `170` | Calibrates ST.2084 PQ HDR10 luminance scaling to your screen/throw. |
| **Laser Diode Curve** | Global | `Linear`, `Diode Soft`, `Diode Deep` | `Diode Soft` | Compensates low-current laser efficiency droop. |
| **Low-Laser RGB Trim** | Global | `-10% .. +10%` (`R/G/B`), `Uniform` / `Shadow-Bias` | `0% / Shadow-Bias` | Neutralizes tint shift when laser dims below `250/1000`. |
| **FFTB Blackout** | Global | `ON` / `OFF`, Sensitivity, Fade (`Instant (0s)`, `Fast (0.5s)`, `Cinema (1.0s)`, `Slow (2.0s)`) | `ON / Video Black / Cinema (1.0s)` | Blanks laser on pure-black frames (40 Hz timed fade or instant) and wakes cleanly on content/subtitles. |
| **ANSI Scatter Guard** | Global | `OFF` / `ON`, Iris (`f/2.0..f/7.0`, `Dynamic Iris`) | `OFF` (`f/7.0`) | Optional intra-scene optical scatter floor guard & Dynamic Iris coordination with live scatter-nit telemetry. |
| **Block Native DBLE** | Global | `ON` / `OFF` | `ON` | Auto-disables projector native DBLE (`TX 174/172`, zero toast) if firmware turns it back on across modes/inputs. |
| **Web Remote** | Global | `ON` / `OFF`, Rotate PIN | `ON` | LAN Web App (`http://<PROJECTOR_IP>:8787`, URL + PIN shown in TV app & Quick-Tune Overlay) with Live Histogram, EOTF/Gamma Graph, and full controls. |

---

## Building & Testing from Source

- Run JDK 17 desktop unit tests (`DynamicEngineUnitTests`: **112 checks** covering LUT math, Dynamic Gamma, Low-End LUT Lift, white-point normalized RGB trim, inverse LUT builder, PQ EOTF, perceptual anti-pump/JND/chroma/fog/static-hold logic, pure-black FFTB hold exemption, 4-phase FFTB & all 4 timed fades including `Slow (2.0s)` blackout retention, optional ANSI scatter guard & Dynamic Iris, 16:9 unmasking, subtitle gain cap, capture-loss recovery, native DBLE config/telemetry, and Web HTTP API).
- Build signed APK cleanly with `.\build_apk.ps1` (uses `aapt2`, `javac`, `d8`, `zipalign`, `apksigner`).

---

## Clean Uninstall (100% Factory Restore)

Double-click **`Uninstall.bat`** (or run `.\Uninstall-XgimiTitanNoir.ps1`), enter your projector's IP address, and the script will stop the engine (restoring factory laser + flat LUT), remove the accessibility service hook, and uninstall `com.xgimi.dynamicengine`.
