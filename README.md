# XGIMI Dynamic Engine (`v1.15.14`) — XGIMI Titan Noir

Real-time **fine RAM-only laser dimming (`3..1000`)**, **256-point 12-bit hardware Dynamic Gamma LUT (`0..4095`)**, **immediate Fade-to-Black (FFTB) laser blackout**, **4 independent picture profiles (`SDR`, `HDR10`, `HDR10+`, `Dolby Vision`)**, **native Dolby Vision DM4 screen-size/gain sync**, **hardware Variable Refresh Rate (VRR) control with automatic HDR10/DV recovery**, **auto color space & 3D switching**, and a **LAN Web Remote with Live Histogram & Luma Waveform Video and Interactive EOTF/Gamma Graph** for the **XGIMI Titan Noir** (`H0063` / MediaTek MT9655 / Android 14).

- **100% RAM-only hardware writes** — zero flash/NVRAM wear (`bSave=false` laser writes and pure RAM `disp_set_gamma_curve` 256-pt LUT writes). Disabling, bypassing, or uninstalling restores 100% factory laser and neutral identity LUT.
- **No Shizuku or root required** — runs natively as a foreground Android service and survives reboots cleanly.
- **One-click Windows installer & uninstaller included** (`Install.bat` / `Uninstall.bat`).

---

## What's New (`v1.15.14`)

- **Ultra-Dark Only Custom Dynamic Iris Mode (New Default):** Added **`Ultra-Dark Only (APL ≤ 0.8%)`** vs **`All Dark Cuts`** under **Step 2 → Custom Dynamic Iris → When Iris Engages** (persisted across reboots & JSON backups).
  - Keeps the iris parked at **Max Open** across ~95% of a movie so the silent RAM-only laser (`33.4%` floor) + 256-pt LUT handles normal and medium-dark scenes invisibly with zero mechanical movement.
  - Engages the physical iris strictly on confirmed cuts into true ultra-dark scenes (starfields, caves, *1917* staircase — **`APL ≤ 0.8%`** with the laser already at its floor), then opens back to **Max Open** when cutting back out to normal scenes.
- **Tests:** `309/309` desktop unit tests passing; APK signature verified; live-verified on XGIMI Titan Noir.

## What's New (`v1.15.13`)

- **Custom Dynamic Iris — Measured Blade-Travel Sync, Strict Cut-Only Lock & Max Stops per Cut:**
  - **User-Selectable `Max Stops per Cut`:** New **`1 Stop (240ms)`** (default), **`2 Stops (350ms)`**, and **`Full Range`** buttons right under **Min Close** (persisted across reboots & JSON backups), capping mechanical iris travel per cut to eliminate slow `740 ms` 3–4 stop swings.
  - **Measured Physical Blade-Travel Ramp (`240 / 350 / 740 ms`):** Syncs the raised-cosine `T_iris` laser + LUT handoff to Titan Noir's actual measured motor travel times (`1 stop = 240 ms`, `2 stops = 350 ms`, `3–4 stops = 740 ms`), eliminating the dark dip / bright flash during mechanical travel.
  - **Strict Cut-Only + Bright-Scene Escape + Pure-Black Fade Guard:** Snaps strictly **once per confirmed hard scene cut** using the new shot's `rampTarget` (zero double-bounces, zero mid-shot iris moves on dark/medium shots `APL < 6%`), skips closing on pure-black fade-outs (`APL < 0.05%`, `P99.5 < 15%`), and opens cleanly via **Bright-Scene Escape** if a continuous shot enters a genuinely bright scene (`APL >= 6%` & `>= 1.5×` for `>= 1.0 s`).
- **Tests:** `308/308` desktop unit tests passing; APK signature verified; live-verified on XGIMI Titan Noir.

## What's New (`v1.15.7`)

- **madVR-Style Shot-Locked Custom Dynamic Iris:** Eliminates visible intra-scene iris stepping by snapping the iris cleanly on **confirmed hard scene cuts** (`nowMs < cutModeUntilMs`) and locking it rock-steady within a continuous shot while the silent RAM-only laser + 256-pt LUT handles all fine intra-scene dimming:
  - **Mid-shot closing guard:** Requires a deep fade (`<= 65%` of the narrower stop — 35% deadband) held continuously for `>= 4.5 s`.
  - **Mid-shot opening guard:** Only opens mid-shot if the laser actually pegs at `99–100%` ceiling for `>= 450 ms` (or immediately on a `>= 115%` highlight surge).
  - **Dialogue ping-pong lock:** Similar-APL dialogue cuts stay locked on one F-stop.
- **Tests:** `307/307` desktop unit tests passing; APK signature verified; live-verified on XGIMI Titan Noir.

## What's New (`v1.15.6`)

- **Seamless 120 ms Raised-Cosine Iris-to-Laser Handoff:** Smoothly ramps `T_iris` along a `120 ms` raised-cosine S-curve (`0.5 - 0.5·cos(πu)`) at ~60 Hz via `advance()` while dispatching `IGmFactoryManager.setLensIrisLevel` asynchronously on a dedicated background thread (`DynEngineIrisStep`), eliminating the brief blink during mechanical iris blade travel.
- **Flash-Proof Iris Cut Gating:** Gates immediate iris cuts strictly on confirmed 2-frame cuts (`nowMs < cutModeUntilMs`) so 1-frame lightning/muzzle flashes never trip the mechanical iris.
- **Tests:** `306/306` desktop unit tests passing; APK signature verified; live-verified on XGIMI Titan Noir.

## What's New (`v1.15.5`)

- **Live Current Iris Position Meter:** Added a real-time **Current Iris Position** meter bar inside **Status & Tools**, backed directly by `IGmFactoryManager.getLensIrisLevel()` hardware readback (`f/7.0 → f/5.5 → f/4.0 → f/3.0 → f/2.0`), showing the live physical F-stop, relative light `%`, active mode (`Custom`, `Native Dynamic`, or `Fixed`), and a shaded band for your Custom Dynamic Iris `[Min Close .. Max Open]` range.
- **Tests:** `305/305` desktop unit tests passing; APK signature verified; live-installed on XGIMI Titan Noir.

## What's New (`v1.15.4`)

- **Fixed Custom Dynamic Iris Toggle Button:** Wired `btnCustomDynIris` into the Web Remote toggle click-handler array so tapping **Custom Dynamic Iris** toggles ON/OFF and reveals the **Max Open** / **Min Close** F-stop selectors cleanly.
- **Tests:** `305/305` desktop unit tests passing; APK signature verified; live-installed on XGIMI Titan Noir.

## What's New (`v1.15.3`)

- **Custom Dynamic Iris (`Max Open` / `Min Close`) — 100% RAM-Only:**
  - Added a **Custom Dynamic Iris** mode inside Step 2 (**Projector Iris**) letting you pick both **Max Open** (`f/2.0, f/3.0, f/4.0, f/5.5`) and **Min Close** (`f/3.0, f/4.0, f/5.5, f/7.0`, automatically constrained narrower than Max Open) across all 10 valid permutations.
  - Drives Titan Noir's motorized iris via RAM-only `IGmFactoryManager.setLensIrisLevel(level, 0)` (`TX 111`) — **zero NVRAM/flash wear** and automatic restoration on disable, bypass, or exit.
  - **Full Joint Optical Calibration (`Laser × Iris × LUT = 1.0`):** Anchors peak nits, HDR dimming baseline, `ST.2084 Track` EOTF, and Anti-Clip to your chosen **Max Open** F-stop, splits dimming across the laser (`33.4%` floor) and your calibrated 150" lux iris transmission curve (`1.000, 0.769, 0.598, 0.398, 0.202` — up to **`14.8×`** physical dimming on `f/2.0 → f/7.0` before FFTB), and uses `900 ms` dark-hold dwell + instant bright-cut opening so the motor never hunts and highlights never clip.
- **Unlocked Native Dynamic Iris:** Removed all prior Dynamic Iris caps (`floor >= 45`, `maxGain <= 4.5×`, forced `Mild / 18% / Low / +6 Toe` auto-overrides, wider hysteresis, and slower ramp) so Dynamic Iris has full user control just like fixed stops.
- **Tests:** `305/305` desktop unit tests passing; APK signature verified; live-installed on XGIMI Titan Noir; includes `XgimiDynamicEngine-v1.15.3-Installer.zip` and `XgimiDynamicEngine-v1.15.3-Source.zip`.

## What's New (`v1.15.2`)

- **Calibrated 150" Lux-Meter Iris Lumens:** Replaced ISO-chart lumen estimates with direct 100% white lux meter measurements across all 6 Titan Noir iris stops on a 150" 16:9 screen (`6.2027 m²`):
  - **`f/2.0`:** `455 lux` → **`2,822 lm`** (`1.000`)
  - **`f/3.0`:** `350 lux` → **`2,171 lm`** (`0.769`)
  - **`Dynamic`:** `335 lux` → **`2,078 lm`** (`0.736`)
  - **`f/4.0`:** `272 lux` → **`1,687 lm`** (`0.598`)
  - **`f/5.5`:** `181 lux` → **`1,123 lm`** (`0.398`)
  - **`f/7.0`:** `92 lux` → **`571 lm`** (`0.202` — `4.95×` optical iris range)
- **More Accurate HDR Dimming & Anti-Clip:** HDR dimming triggers, baseline floors/knees, and Anti-Clip thresholds now track true screen brightness (`Peak Nits = Lux / π` at 150" 1.0G, scaled by your screen size & gain) instead of overestimating brightness by `1.3×–1.6×` on `f/4.0` / `f/5.5`.
- **Tests:** `301/301` desktop unit tests passing; APK signature verified; includes `XgimiDynamicEngine-v1.15.2-Installer.zip` and `XgimiDynamicEngine-v1.15.2-Source.zip`.

## What's New (`v1.15.1`)

- **Automatic VRR Recovery on HDR10 & Dolby Vision Format Switches (`VrrWatchdog`):**
  - Fixes a Titan Noir firmware quirk where starting HDR10 or Dolby Vision playback (e.g., from an Oppo 203 or the Titan Noir file manager) with VRR ON causes the projector firmware to auto-disable VRR and leave the picture blank/black.
  - When **VRR: ON** is enabled, the engine now detects firmware VRR drops, waits `900 ms` after the HDR10 / Dolby Vision format switch settles (extending the settle window if a format switch confirms mid-transition), and automatically re-applies `setVrrModeEnable(true)` to restore video cleanly.
  - Retries up to 3 times (`3.5 s` cooldown) for slow HDMI/DV handshakes, and immediately cancels recovery when you tap **VRR: OFF**.
- **FFTB Handshake Protection:** Suppresses FFTB and ensures the laser gate is open during the VRR settle & HDMI handshake window so black transition frames never trigger FFTB on top of the handshake.
- **Tests:** `301/301` desktop unit tests passing; APK signature verified; includes `XgimiDynamicEngine-v1.15.1-Installer.zip` and `XgimiDynamicEngine-v1.15.1-Source.zip`.

## What's New (`v1.15.0`)

- **Hardware Variable Refresh Rate (VRR) Toggle:** Added a movable, customizable **Variable Refresh Rate (VRR)** card (`#vrrCard`) to the Web Remote (`POST /api/vrr` → `IGmTvManager` `setVRRModeEnable(state, source)` / `getVRREnableState(source)`) with **`VRR: ON`** / **`VRR: OFF`** buttons and live **`HW: ON` / `HW: OFF`** telemetry readout.
- **Tests:** `293/293` desktop unit tests passing; APK signature verified.

## What's New (`v1.14.2`)

- **Movable & Customizable 3D Menu:** Moved the **3D** card inside the customizable Web UI layout root so it can be reordered, moved into custom categories, and resized alongside all other control cards.
- **Tests:** `292/292` desktop unit tests passing; APK signature verified.

## What's New (`v1.14.1`)

- **3D Box Cleanup:** Removed the unsupported **`2D → 3D`** button from the Web UI 3D box (Titan Noir's MT9655 scaler firmware only supports `2D (Off)`, `Side-by-Side`, `Top-Bottom`, and `Frame-Packed`).
- **Tests:** `292/292` desktop unit tests passing; APK signature verified; includes `XgimiDynamicEngine-v1.14.1-InstallPackage.zip`.

## What's New (`v1.14.0`)

- **Auto Color Space per Source:** Added a dedicated **Auto Color Space** box in the Web Remote (using Titan Noir's `IDisplayManager.switchDispColorSpace` / `getDispColorSpace` HAL) that automatically switches the projector's hardware color space whenever the input signal format changes. Defaults to **SDR → Rec.709** and **HDR10 / HDR10+ / Dolby Vision → BT.2020**, with per-format customization buttons (**`Rec.709`**, **`DCI-P3`**, **`BT.2020`**, **`Native`**, **`Auto`**) that also switch hardware immediately, live `HW` color space readout, and full JSON backup/restore persistence.
- **Tests:** `292/292` desktop unit tests passing; APK signature verified; includes `XgimiDynamicEngine-v1.14.0-InstallPackage.zip`.

## What's New (`v1.13.5`)

- **Fixed 3D SBS / TAB 6-Second Dropout Loop:** On Titan Noir, `VSSCapture` (`MON_OUT`) captures the unpacked single-eye frame once `enable3D(SBS)` or `enable3D(TAB)` turns on, which previously caused the visual 3D detector to think the signal returned to 2D and drop back out of 3D every ~6 seconds. Visual SBS/TAB 3D now **stays locked in 3D** once triggered and only exits when HDMI resolution changes (e.g., player returns to 4K UI or switches input) or you manually switch back to **2D (Off)** from the Web UI **3D** box or projector remote (with a 15-second cooldown so Auto-Detect won't immediately re-enter 3D). Frame-Packed 3D continues to auto-enter and auto-exit immediately from HDMI timing.
- **Tests:** `290/290` desktop unit tests passing; APK signature verified; includes `XgimiDynamicEngine-v1.13.5-InstallPackage.zip`.

## What's New (`v1.13.4`)

- **Dedicated 3D Box with Manual 3D Mode Switcher:** Upgraded the Web UI **3D** box with direct hardware switcher buttons for every 3D mode (**`2D (Off)`**, **`Side-by-Side`**, **`Top-Bottom`**, **`Frame-Packed`**, and **`2D → 3D`** via `POST /api/3d-mode` → `IDisplayManager.enable3D()`), live active-mode highlighting, Auto-Detect 3D toggle, Anti-Magenta 3D Mode toggle, and 0%–15% LUT compression controls all in one box. Manual mode selections are respected by Auto-Detect.
- **Anti-Aliased Smoothed + Coarse RGB Stereo 3D Detection:** Added seam-preserving `3×3` Gaussian smoothing within each eye half plus coarse `32×18` block-averaged RGB color correlation to eliminate sub-15px point-sampling aliasing on real 1080p Half-SBS / Half-TAB video, and exposed live **`SBS 0.xx / TAB 0.xx`** match scores in the 3D box header.
- **Tests:** `290/290` desktop unit tests passing; APK signature verified; includes `XgimiDynamicEngine-v1.13.4-InstallPackage.zip`.

## What's New (`v1.13.3`)

- **Much More Reliable SBS & TAB 3D Auto-Detection:** Rebuilt the visual Side-by-Side and Top-and-Bottom 3D detector with **per-patch local horizontal disparity matching** (`6×3` patches with `dx ∈ [-4..+4]` for SBS; `4×4` patches with `dx ∈ [-6..+6]` for TAB) so simultaneous foreground/background 3D parallax matches independently, automatic skipping of 2.39:1 letterbox bars inside each eye, parallax-invariant row-profile correlation, and a **leaky confidence counter** (`+2` match, `-1` clear 2D, `0` hold on dark/flat inconclusive frames) so dark scenes and high-motion cuts never reset detection or drop out of 3D.
- **Optional Step 1 Toggles — Smart Perceptual Dimming & Center-Weighted Metering:** Kept the original **Classic Hybrid + Full-Frame** mode as the default (`OFF`) and added two per-mode toggles (with plain-English **Benefits** and **Costs** bullets, saved in presets and backups):
  - **Smart Perceptual:** Combines perceptual Log-Key luminance, Peak-RGB Highlight-Area Knee Budget (`1%`/`2%`/`3%` for Mild/Standard/Aggressive), and Shadow-Benefit gating to protect bright subjects while deepening night scenes and avoiding pointless dimming on flat gray frames.
  - **Center-Weighted Metering:** Prioritizes the central 60% of the screen (`4×` core, `2×` mid-ring, `1×` outer edges) to focus on main subjects and ignore corner logos/edge lamps.
- **Tests:** `290/290` desktop unit tests passing; APK signature verified; includes `XgimiDynamicEngine-v1.13.3-InstallPackage.zip`.

## What's New (`v1.13.2`)

- **Auto-Detect 3D for All Modes (Frame-Packed, Side-by-Side & Top-Bottom):** Extended the **Auto-Detect 3D** toggle (`Auto-Detect 3D (FP/SBS/TAB)`) in the standalone **3D Mode** card to automatically detect **Side-by-Side (SBS)** and **Top-and-Bottom (TAB)** 3D video in addition to **Frame-Packed (FP)** HDMI timing:
  - **Frame-Packed 3D:** Detected via HDMI timing (`1920×2205` / `1280×1470`, 2-poll / ~1 s confirm) → switches via `enable3D(4)`.
  - **Side-by-Side & Top-Bottom 3D:** Detected visually from the live `128×72` luma grid using disparity-tolerant (`dx ∈ [-2..+2]`) normalized cross-correlation, brightness/contrast floors, cross-axis rejection, and center-seam discontinuity gating (5-poll / ~2.5 s confirm) → switches via `enable3D(2)` (SBS) or `enable3D(3)` (TAB).
  - Automatically enables **3D Mode** anti-magenta LUT compression on 3D entry and cleanly reverts to **2D** (`enable3D(1)`) + restores your prior **3D Mode** state when the 3D signal ends. Live status readout shows the active detected format (`[Frame-Packed 3D]`, `[Side-by-Side 3D]`, or `[Top-Bottom 3D]`).
- **Tests:** `285/285` desktop unit tests passing; APK signature verified; includes `XgimiDynamicEngine-v1.13.2-InstallPackage.zip`.

## What's New (`v1.13.1`)

- **Auto-Detect Frame-Packed 3D & Hardware Switching:** Added an **ON / OFF** toggle (`Auto-Detect Frame-Packed 3D`) inside the standalone **3D Mode** card. Polls HDMI timing (`IGmTvManager.getHdmiInfo()`, detecting standard `1920×2205` 1080p and `1280×1470` 720p Frame-Packed 3D signals with 2-poll debounce) and automatically switches the projector into Frame-Packed 3D (`IDisplayManager.enable3D(4)`) + enables 3D Mode anti-magenta LUT compression, then cleanly reverts back to 2D (`enable3D(1)`) and restores your prior 3D Mode state when the signal returns to 2D. Includes live `HW 3D` and HDMI resolution status on the card.
- **Tests:** `284/284` desktop unit tests passing; APK signature verified; includes `XgimiDynamicEngine-v1.13.1-InstallPackage.zip`.

## What's New (`v1.13.0`)

- **3D Mode (Anti-Magenta Whole-Signal LUT Compression):** Added a dedicated, standalone **3D Mode** card in the Web Remote (separate from dynamic dimming, toe, knee, and DTM) with an **ON / OFF** toggle and **0%–15% compression in 1% increments**. Uniformly compresses the entire 256-point 12-bit LUT output (gamma-preserving, black pinned to `0`, active even at 100% laser) to help prevent bright 3D whites from clipping green and shifting toward magenta.
- **Auto-Detecting `Install.bat` Package Included:** Updated `Install-XgimiTitanNoir.ps1` to automatically pick the newest `XgimiDynamicEngine-v*.apk` in the folder and bundled `XgimiDynamicEngine-v1.13.0-InstallPackage.zip` alongside the standalone APK.
- **Tests:** `283/283` desktop unit tests passing; APK signature verified.

## What's New (`v1.12.3`)

- **Critical Anti-Pumping Fix (Laser Ceiling Collapse & Staircase Bug):** Fixed a hardware readback bug in `DynamicEngineService` and `SignalState` where the Titan Noir firmware's `~1.15×` scaled `getUserLumens1000()` readback falsely tripped `externalOverrideStreak`, collapsing `baselineCeilingLaser` downward mid-scene (e.g. `1000 → 458`) and then stair-stepping it back up every ~1 second (`548 → 614 → 705 → 808 → 923 → 1000`). The ceiling now updates **only** when the projector's actual lumens mode or system brightness slider (`1–10`) changes, and startup recovery respects the system slider level.
- **Tests:** `280/280` desktop unit tests passing; live-verified on XGIMI Titan Noir (`192.168.7.212`).

## What's New (`v1.12.2`)

- **Enhanced Scene-Change Detection (SDR, HDR10, HDR10+ & Dolby Vision):**
  - **4-Quadrant Spread Gate:** Requires hard cuts to show change across ≥ 3 of the 4 screen quadrants, rejecting localized bright lights (flashlights, headlights, explosions) in dark scenes as mid-scene action instead of false cuts.
  - **2-Shot Dialogue Ping-Pong Memory (`A → B → A`):** Remembers the last 2 distinct shots for ~12 seconds and uses a calm dissolve-pace transition when dialogue cuts back to a camera angle just seen, eliminating back-and-forth pumping during conversations.
  - **Sustained Action / Whip-Pan Motion Guard:** Raises the cut threshold proportionally during consecutive high-motion frames so handheld action, tilts, and zooms stay smooth.
  - **Dark-Scene Perceptual Spatial Sensitivity:** Applies a `sqrt(Y)` perceptual lift when both frames are very dark (`mean < 26`) so genuine dark-to-dark scene cuts register cleanly.
- **Tests:** `279/279` desktop unit tests passing; APK signature verified.

## What's New (`v1.12.1`)

- **Unified Status & Tools Box (with User-Defined Presets):** Replaced the redundant read-only Brightness Baseline box and empty General tab with a single **Status & Tools** box before the steps — combining live status, Engine ON/OFF, A/B Compare, quick + user-defined preset Save/Rename, TV Top HUD, Customize Layout, Glossary, Reset Defaults, and PIN Lock. Moved **Auto-Iris per Format** directly into Step 2 beneath the Iris buttons.
- **Bolder, Clearly Segregated 3-Step Boxes:** Added a top step-order banner (`Follow Steps 1 → 3 in order`) and gave each step a distinct accented box with a prominent **`STEP 1` / `STEP 2` / `STEP 3`** badge, larger bold title, and larger bold instructions.
- **Fully Customizable & Resizable Web UI Layout:** Tap **`Customize Layout`** in Status & Tools to create custom categories (`+ New Category`), rename/reorder/delete categories, move any control block between categories (dropdown, `▲`/`▼`, or drag-and-drop), and resize every control (`Full / Half` width, `SM / MD / LG` scale, or drag the bottom-right corner grip). Saved automatically on your device with 1-tap `Reset Default Layout`.
- **Tests:** `275/275` desktop unit tests passing; APK signature verified.

## What's New (`v1.12.0`)

- **Guided 3-Step Picture Profile Layout:** Reorganized SDR, HDR10, HDR10+, and Dolby Vision tabs into **Step 1: Dimming Trigger (When)** with a per-mode `12%–45%` trigger slider, live nits/IRE readout, and live scene demand bar; **Step 2: Dimming Amount (How Much)** with Iris + per-mode Screen Size & Gain; and **Step 3: Fine Tuning (LUT)** with EOTF/Gamma graph, Shadow Toe, Highlight Knee, and Anti-Clip.
- **Dynamic Iris Auto-Settings & Prior-State Revert:** Selecting **Dynamic Iris** automatically saves your prior settings and applies safe defaults (`Mild`, `18%` trigger, `Low` dim speed, `+6` Dynamic Toe across all 4 modes). Switching back to any fixed iris (`f/2.0–f/7.0`) automatically restores your prior settings.
- **Full-Variable Saved Presets (Including Iris):** All 12 preset slots (3 × 4 modes) now save, match, recall, and back up all profile variables: Iris F-stop, Dimming & Trigger, Screen Size & Gain, LUT Comp, Shadow Toe, Highlight Knee, Anti-Clip, per-mode Transition Speeds, and HDR10 Tone Mapping.
- **Per-Mode Transition Speeds & Dolby Vision Anti-Pump Guard:** `Brighten Speed` and `Dim Speed` are now independent per mode, with Dolby Vision defaulting to `Low` dim speed and a wider hysteresis guard (`0.048`) to reduce DV pumping.
- **Web Remote UX Polish:** Added live scene demand bar on Step 1, active-signal **LIVE** tab badge + mismatch switch banner, sticky **Hold: Stock** quick A/B preview button, and a 1-tap **Copy Diagnostic Snapshot** button in Advanced.
- **Streamlined Engine:** Fixed `yFullScale` dimming threshold ordering (`Mild: 20%`, `Standard: 24%`, `Aggressive: 30%`) and removed legacy bloat (ANSI Optical Scatter Guard, Low-Laser RGB Trim, Laser Diode Curve selector, Manual Peak Nits override buttons, FFTB Sensitivity selector, and SDR Dynamic Gamma mode).
- **Tests:** `275/275` desktop unit tests passing; APK signature verified.

## What's New (`v1.11.0`)

- **Independent Screen Size & Gain per Mode (`SDR`, `HDR10`, `HDR10+`, `Dolby Vision`):** Each picture mode now stores its own independent Screen Size (`100"`–`200"`) and Screen Gain (`0.60`–`1.50`), recalculating only that mode's dimming baseline and peak nits without touching the other 3 modes (existing installs automatically migrate their current values into all 4 modes). Dolby Vision's Screen Size & Gain syncs exclusively to native DM4 `Tmax`, and **Screen Size & Gain Calibration** under **Advanced & Diagnostics** now includes a 4-mode quick switcher synced to the Picture Profile tabs.
- **Tests:** `280/280` desktop unit tests passing; APK signature verified.

## What's New (`v1.10.0`)

- **HDR Anti-Clip Toggle (`HDR10`, `HDR10+`, `Dolby Vision`):** Added a clean-room Anti-Clip toggle (`hdrAntiClipEnabled`, default `OFF`) beneath Highlight Knee on HDR tabs (hidden on `SDR`). Uses a top-1% CDF geometric elbow (`0.3%–0.5%` area gate, `5×–10×` context ratio gate, `4,000-nit` cap) to detect tiny un-tonemappable specular outliers, pairs it with FALL-scaled dynamic target peak + `noComprLimit` protection, and applies automatic highlight roll-off assist in both `XGIMI Native DTM` and `Engine DTM` / `ST.2084 Track`.
- **Tests:** `275/275` desktop unit tests passing; live-verified on XGIMI Titan Noir (`192.168.7.212`).

## What's New (`v1.9.0`)

- **Smarter Scene Detection & Mid-Scene Stability:** Added APL-warped luma histogram distance (`min(raw, warped)`), motion-baseline impulse gating, and low-spatial veto to prevent uniform exposure/brightness shifts from triggering false hard cuts; mid-scene darkening hold delay (`Low: 2.2 s`, `Medium: 1.8 s`, `High: 1.0 s`, bypassed immediately on confirmed dark cuts); APL-similarity cut suppression for shot-reverse-shot dialogue; fade-in upward-only ratchet when emerging from near-black; and `flickerRisk` mid-scene brightening throttle (with real-time decay in frame-interpolated `advance()`).
- **Dynamic Contrast Upgrades:** Subtitle-resistant 2.39:1 letterbox detection (centered subtitles inside bottom bars no longer drop the crop), symmetric 4:3 pillarbox exclusion, aspect-ratio crop-change false-cut guard, and FALL-weighted `avgHighlights` specular capping (prevents tiny 1% bright glints from dragging dark-scene laser up while preserving Peak-RGB chroma headroom).
- **Tests:** `266/266` desktop unit tests passing; live-verified on XGIMI Titan Noir (`192.168.7.212`).

## What's New (`v1.8.0`)

- **Smoother, More Gradual Transitions:** Calmer `Low` / `Medium` / `High` speed profiles (e.g., Medium `cutCapUp: 3.00 → 1.65`, `steadyTauUp: 300 → 500 ms`, `steadyTauDown: 950 → 1550 ms`), C1 velocity-smoothed slew with raised-cosine cut ease-in/taper-out, 900 ms inter-cut cooldown, C1 ceiling shoulder above `norm = 0.78`, 5-frame demand pre-filter (3-frame median normally, 5-frame trimmed mean during high flicker), and wider steady reversal damping.
- **Smarter Scene-Change Detection:** Ported `DissolveDetector` (`0.5–2.6 s` linear cross-fades & fades), added shift-tolerant spatial correlation (`dx ∈ [-2..2], dy ∈ [-1..1]`) to reject camera pans/tilts, stricter combined spatial + chroma + block-area hard-cut gating, multi-frame flash return-to-scene rejection, stable-frame cut confirmation, and a live **`[DIS]`** indicator alongside **`[CUT]`** in the TV HUD, Quick-Tune Overlay, TV App, and Web Remote scopes/timeline.
- **In-App GitHub Updates & Version Manager:** Added under **Advanced & Diagnostics** — checks GitHub Releases directly from the projector, verifies APK package name & signing certificate SHA-256, supports 1-tap `PackageInstaller` upgrades/reinstalls, and lets you browse any published version (with guided **Save `.apk1` to Projector Downloads** + **Uninstall Current** for downgrades). `Install-XgimiTitanNoir.ps1` now pre-grants `REQUEST_INSTALL_PACKAGES` on fresh installs.
- **Usability & Automation Upgrades:**
  - **HDR10 Tone Mapping in HDR10 Presets:** Saves, recalls, matches, and backs up `Engine DTM vs XGIMI Native DTM`, `ST.2084 Track`, `Midtone Anchor`, and `Highlight Roll-off` inside HDR10 preset slots.
  - **Auto-Iris per Format (optional):** Remembers a preferred iris F-stop per signal format (`SDR`, `HDR10`, `HDR10+`, `Dolby Vision`) and automatically moves the motorized iris when the input signal switches.
  - **Unified TV App & Overlay Presets:** The TV app and remote-hotkey overlay now cycle your saved Web Remote `ProfilePresets` (including iris & HDR10 DTM) for the active format.
  - **Decluttered Web Remote + Sticky Bar:** Moved Screen Size & Gain into **Advanced & Diagnostics**, removed the duplicate Iris F-stop grid, compacted the PIN Lock row when OFF, added a fixed bottom `Signal • Laser • A/B` bar, and fixed Stock A/B HUD labels for Dolby Vision and HDR10+.
  - **PWA & Companion Phone App API:** Added `/manifest.webmanifest` + `/icon.svg` for standalone Home Screen launching, plus CORS + `OPTIONS` preflight, Bearer token auth (`POST /api/login`), unauthenticated `/api/discover`, and `_xgimi-dyn._tcp.` mDNS (`NsdManager`) registration.

## What's New (`v1.7.0`)

- **HDR10 Tone Mapping Choice (`Engine DTM` vs `XGIMI Native DTM`), Exact H0063 `ST.2084 Track (0–717n)`, & 2× Native DTM Highlight/Midtone Sliders:** On the `HDR10` tab, choose between **Engine DTM (Our Shoulder)** (with **Stock H0063 Curve** or **ST.2084 Track (`0–717n`)**, inverting H0063's exact 256-entry `HDR.ini` TMO table with live EOTF graph) and **XGIMI Native DTM** (`HW DTM ON/OFF`), which uses a gentler adaptive knee (`+0.08`, capped `<= 0.90`) and exposes doubled `2×` range **Midtone Anchor** and strictly monotonic Möbius **Highlight Roll-off (`51%–100%`)** sliders (`-20..+20`) to tame high-nit clipping without distorting shadows or midtones.
- **4 Independent Picture Profiles (`SDR` / `HDR10` / `HDR10+` / `Dolby Vision`) + Native Dolby Vision DM4 Sync:** Dedicated tabs keep Look, Constant/Dynamic Toe, Adaptive/Manual Knee, LUT Compensation, and 3 Iris-aware Presets completely independent per signal format. Automatically syncs **Screen Size & Gain** straight into Dolby Vision's DM4 `Tmax` tone mapper (`IGmTvManager` TX 73–77), adds a **Dolby Vision Picture Mode** switcher (`Bright` / `Dark (Soft)` / `Custom`), and uses a gentler adaptive knee for dynamic HDR (`HDR10+` / `Dolby Vision`) so highlights aren't double-compressed.
- **Photometric Screen Size + Gain + Iris Baseline:** Configure **Screen Size (`100"`–`200"`)**, **Screen Gain (`0.60`–`1.50`)**, and **Projector Iris** using measured Titan Noir ISO lumens (`f/2.0: 3,481 lm`, `f/3.0: 3,008 lm`, `Dynamic Iris: 2,900 lm`, `f/4.0: 2,620 lm`, `f/5.5: 1,830 lm`, `f/7.0: 811 lm`) in the **General** tab. Physical motorized iris control (`IGmTvManager` TX 199/200) moves the projector's iris ring directly and two-way syncs with projector Settings.
- **H0063 Calibrated Optical Curve (`33.4%..100%`):** Matched `DynamicLutSolver.laserToOptical()` directly to the Titan Noir Max's real optical dimming range from `H0063/whitebalance/tempcoeff.json` + live RGB DAC sweep, keeping `L × G = 1.00` physically invariant in dark SDR/HDR10 scenes instead of over-boosting with `8×` gain.
- **Dedicated Presets (3 Slots per Profile, 12 Total) + Constant/Dynamic Toe + Reordered Web Remote & Optional PIN:** Save/rename 3 presets each for `SDR`, `HDR10`, `HDR10+`, and `Dolby Vision` (each storing Iris F-stop, Look, Toe Mode & Level, and Highlight Knee), toggle **Shadow Toe** between **Constant** and **Dynamic (Dark Scenes)**, and enjoy **no PIN by default** with an optional **4–8 digit custom PIN Lock** card at the top of the page. Web Remote order: **Engine ON/OFF + A/B + Display & Reset** → **Web Remote PIN Lock** → **Setup & Tools** (defaults to `General` Screen Size/Gain/Iris) → **Picture Profiles** (with `Auto-Follow`) → **Fade-to-Black (FFTB) & Subtitles** → collapsed **Advanced & Diagnostics**.
- **Guided First-Time Titan Noir Installer (`SystemUITuner.apk1`):** `Install.bat` now auto-downloads Android Platform-Tools (ADB) if missing, downloads `SystemUITuner_362-release.apk` renamed to **`SystemUITuner.apk1`** (since XGIMI's file manager won't open `.apk`), copies it to your FAT32/exFAT USB stick, guides enabling Network ADB on port `5555`, then installs the app and grants all overlay/Android 14 Accessibility permissions automatically.

## What's New (`v1.6.2`)

- **Progressive-disclosure Web Remote UI:** Starts with plain-English general status, **Engine ON/OFF**, **A/B App vs Stock**, and quick presets at the top; specific curve/FFTB/display options and advanced hardware calibration, EOTF/gamma graph, and live Histogram/Waveform scopes expand cleanly inside collapsible drawers.
- **Glossary tab:** Added a searchable, plain-English **Glossary** tab explaining what every control does to the picture and when to adjust it.
- **True App vs Stock A/B compare:** Switching to **Stock** restores factory laser/LUT and enables native **DBLE + HDR Dynamic Tone Mapping** (`IGmTvManager` TX 174) while pausing DBLE suppression and engine writes; switching back to **App** turns both **DBLE** and **Dynamic Tone Mapping** off and resumes dynamic control.

## What's New (`v1.6.1`)

- **Uninstaller PowerShell 5.1 fix:** Wrapped `am stopservice` and ADB shell probes in `Invoke-AdbIgnoreErr` in `Uninstall-XgimiTitanNoir.ps1` (and `Install-XgimiTitanNoir.ps1`) so stderr from an already-stopped or unexported service never aborts uninstall on Windows PowerShell 5.1.
- **Dynamic ELF `VSSCapture` dependency staging:** Replaced the hardcoded 13-library list in `VssLumaCapture` with a pure-Java ELF32/ELF64 `DT_NEEDED` transitive walker across `/vendor`, `/odm`, `/system_ext`, `/system`, `/apex/com.android.vndk.*`, and `/apex/com.android.runtime/*/bionic` (skipping public NDK/system libraries), plus real `<clinit>` `dlopen` error capture and `ClassLoader` reset on `UnsatisfiedLinkError` so different Titan Noir firmware builds never fail silently with `No implementation found for nativeVssInit()`.

## What's New (`v1.6.0`)

- **Presets and backup:** save named presets in the Web Remote and switch them from the TV app or Quick-Tune panel. Download or restore a backup of all settings and presets (the PIN is never included).
- **Separate Brighten and Dim speeds** replace the single Transition Speed. Existing installs keep their old speed for both.
- **Smoother ramps:** laser/LUT writes and status polling run on their own threads, and ramps continue between captured frames. Timing: `adb shell dumpsys activity service com.xgimi.dynamicengine/.DynamicEngineService`

## What's New (`v1.5.3`)

- Brief black frames no longer cause a brightness dip: FFTB waits for 2 consecutive black captures, and aborted fades continue from their current level.
- Static UI Hold waits until the laser has settled, so a still image after a cut finishes dimming.
- The subtitle-only LUT gain cap eases in (0.4 s) and out (1.5 s) instead of switching in one frame.
- SDR/HDR switches need a confirming read, and the engine's own dimmed level can no longer become the laser ceiling.
- Unexpected engine errors restore laser and LUT before retrying, and boot recovery reopens the laser even if the TV/LUT services are late.

---

## Key Features (`v1.5.2`)

1. **Independent SDR & HDR10 Profiles (`Auto-Follow` by Live Signal)**
   - **SDR Profile (Gamma `2.2`):** Switch between **`Gain + Knee`** (luminance-invariant `2.2` below the C1 rational highlight shoulder) and **`Dynamic Gamma`** (conventional pure power-law $x^{\gamma_{\text{dyn}}}$ with no highlight knee).
   - **HDR10 Profile (SMPTE ST.2084 PQ):** Linearizes scenes using true **ST.2084 PQ nits** normalized to your calibrated **`Measured Peak Nits`** (`50..500`, default `170`).
   - Separate per-signal presets for **Dimming Floor**, **Dimming Strength / Max Gain**, **256-pt LUT Comp**, **Highlight Knee (`Adaptive` / `Manual Input %`)**, and **Low-End LUT Brightness** (single transparent shadow-toe control — redundant `Shadow Detail Expansion` removed in `v1.5.2`).
2. **Low-End LUT Brightness (`-20..+20`) & Adaptive / Manual Highlight Knee Sliders**
   - **Shadow Toe (`-20..+20`):** Shapes very low input codes (`1%–15%` IRE) directly inside the 256-pt LUT while strictly pinning code `0 -> 0` (zero black-floor lift) and leaving midtones and highlights untouched.
   - **Highlight Knee (`Adaptive` `55%–90%` / `Manual Input %` `25%–85%`):** Placed directly beneath the EOTF graph — **`Adaptive`** scales smoothly with laser headroom (displaying live `roll-off @ XX% input`), while **`Manual`** sets the X-axis roll-off % directly with automatic deep-dim safety clamping (`<= 0.92`). Dragging either slider bends the live EOTF curve at 60 fps; tap the numeric readout to reset.
3. **Laser Diode Roll-Off & Low-Laser Per-Channel RGB Tint Trim**
   - **Laser Curve Compensation (`Linear`, `Diode Soft`, `Diode Deep`):** Binary-search inversion corrects laser diode efficiency droop at low current levels so commanded light matches LUT gain.
   - **Per-Channel RGB Trim (`-10%..+10%`, `Uniform` / `Shadow-Bias`):** White-point normalized independent R/G/B 256-pt LUTs (zero early `4095` clipping) faded smoothly below `250/1000` laser to neutralize low-current laser color shift.
4. **Laser-First Anti-Flicker Commits, Brighten/Dim Speeds & Perceptual Scene Analysis (`VSSCapture` Pre-LUT)**
   - **Laser-First Phase Alignment (`v1.5.2`):** Based on live MT5877 hardware timing (`setLaserLevel` blocks synchronously `~49 ms` while `setGammaLut256` takes `~7.8 ms`), always commits **laser first, LUT second** in both directions and defers the `~22 ms` brightness poll during active ramps to eliminate bright↔dark strobe flicker.
   - **Brighten Speed and Dim Speed (each `Low (Smooth)` / `Medium` / `High (Fast)`):** Pairs bounded cut-window log-slew caps with a `200 ms` exit taper, a **3-frame median demand pre-filter**, and a **direction-reversal hold** to eliminate breathing/pumping on dissolves, pans, and rapid cuts.
   - Pre-LUT capture (`MON_OUT` with `MAIN` fallback, post-LUT inverse 256-pt de-compensation fallback, and vendor-first native library staging including Android 14 `libdl_android.so`/`ld-android.so` deps) prevents LUT feedback loops, paired with Peak-RGB `max(R,G,B)` chroma headroom protection, BT.2020 HDR10 luma, 2-frame shot-cut confirmation, variance-adaptive firelight anti-pump, shadow-density fog guard, smart 16:9 bottom-band unmasking, subtitle-only black `<=3.0x` LUT gain cap, **Static UI Hold** (exempting pure/near-black frames so FFTB is uninterrupted), SDR ↔ HDR10 NVRAM gamma isolation, DRM/HDCP recovery, and crash-safe ceiling recovery.
5. **Immediate FFTB (Full-Frame Total Blackout) + 40 Hz Fade Times + Instant A/B Bypass**
   - Blanks laser to `0` nits with **4 selectable fade profiles**: **`Instant (0s)`**, **`Fast (0.5s)`**, **`Cinema (1.0s)`**, and **`Slow (2.0s)`** (smoothly ramping down on pure-black frames at 40 Hz), 4-phase interleaved `2x2` full-frame scan, instant wake on the 1st non-blank or subtitle pixel at `3/1000`, and a `1.5 s` stale-frame failsafe.
   - **Instant A/B Bypass (`2x Mute`):** Instantly compares raw factory laser + flat LUT against processed output without tearing down `VSSCapture`.
6. **3-Tab LAN Web App: Live Histogram / Waveform Video + Interactive EOTF/Gamma (`http://<PROJECTOR_IP>:8787`)**
   - Organized into **`HDR10`**, **`SDR`**, and **`Global`** tabs (plus **`Auto-Follow`**) with 6-digit PIN auth (`MessageDigest.isEqual` constant-time verify, 5-strike 60 s lockout, `HttpOnly; SameSite=Strict` cookies).
   - Toggle the live `~8 Hz` `<canvas>` scope between **`Histogram`** (64-bin teal Luma `Y`, amber Peak-RGB, live 65-pt LUT overlay, `APL/P90/P95/P99.5`) and DaVinci-style **`Waveform`** (`64×32` phosphor luma density, amber Peak-RGB max trace, horizontal `KNEE`/`APL`/`P99.5` lines) — both with **15 s timeline, Pause, Frame Scrub, and Record WebM**.
   - **EOTF / Gamma Canvas:** Full `0%–100%` curve on HDR10 (3 views `EOTF/Gamma`, `0–20% Toe`, `Eff Gamma` on SDR) with live-bending Toe and Knee sliders and shaded delta.
7. **Native DBLE Auto-Suppression Guard + Optional ANSI Optical Scatter Guard + Web PIN in Overlay**
   - Monitors `xgimi.hardware.gmpf.IDisplayManager` `getDynamicBlackType` (`TX 174`) on engine startup, immediately after SDR ↔ HDR10 signal switches, and every 500 ms poll (`Block Native DBLE`, ON by default), automatically disabling native DBLE (`TX 172` with `0`, zero toast, zero steady-state writes) whenever projector firmware re-enables it across picture modes, HDMI inputs, or lumens resets.
   - **Optional ANSI Optical Scatter Guard (`OFF` by default):** Models intra-scene optical scatter from your Iris preset (`f/2.0..f/7.0` or `Dynamic Iris` coordination) and native/ANSI contrast ratios to raise the laser floor and cap LUT gain on high-scatter scenes, reporting live `ANSI Scatter` nits telemetry when enabled.
   - Pins the live Web Remote URL and 6-digit PIN at the top of the **Quick-Tune Sidebar** overlay over live video for instant phone/tablet login without leaving playback.

---

## One-Click Installation (Windows)

Stock XGIMI Titan Noir Max firmware hides Developer Options and its file manager **won't open `.apk` files** (they must be renamed to **`.apk1`**). **`Install.bat` handles everything automatically**, including first-time Network ADB setup via SystemUI Tuner.

### Install Steps
1. Download and **unzip** `XgimiDynamicEngine-v1.13.1-InstallPackage.zip` (or download `XgimiDynamicEngine-v1.13.1.apk` directly from Releases).
2. Double-click **`Install.bat`** (or run `.\Install-XgimiTitanNoir.ps1` in PowerShell).
3. If `adb.exe` isn't installed on your PC, the script offers to download **Google Android Platform-Tools** (~8 MB) automatically.
4. Enter your Titan Noir's IP address (found in **Settings → Network & Internet**).
5. **If Network ADB (port `5555`) is not yet enabled**, the script automatically:
   - Downloads **SystemUI Tuner (`v362`)** from [zacharee/Tweaker](https://github.com/zacharee/Tweaker/releases/download/362/SystemUITuner_362-release.apk) and saves it as **`SystemUITuner.apk1`**.
   - Detects your removable **FAT32 or exFAT USB stick** and copies `SystemUITuner.apk1` to it.
   - Walks you through opening **`SystemUITuner.apk1`** in the projector's **File Manager → Package installer** (allow Unknown sources if asked), then opening **SystemUI Tuner** and tapping **OK** to enable USB debugging (which turns on Network ADB on port `5555` and persists across reboots).
   - Retries connecting to `<PROJECTOR_IP>:5555` once you press **Enter**.
6. Once connected, the script automatically removes any legacy `com.xgimi.eblcontrol`, installs **`XgimiDynamicEngine-v1.13.1.apk`**, grants **`SYSTEM_ALERT_WINDOW`** + **`REQUEST_INSTALL_PACKAGES`** + Android 14 package/UID **`ACCESS_RESTRICTED_SETTINGS`**, enables and verifies **`RemoteHotkeyService`** (Accessibility hotkeys), and launches the app.
7. Toggle **Engine: ON** on the projector, or open **`http://<PROJECTOR_IP>:8787`** on your phone/tablet (**no PIN required by default**; add an optional custom 4–8 digit PIN anytime under **Web Remote PIN Lock** at the top of the page).

> **Security heads-up:** Stock Titan Noir firmware does not check ADB keys on port `5555`, so anyone on your local network can get a shell with no prompt. **Never port-forward TCP port `5555` on your router.** Credit for the `.apk1` + SystemUI Tuner Network ADB method goes to the **Lumen OS** project (Play 6 install guide).

### Manual First-Time ADB & Install (Optional)
1. Download `https://github.com/zacharee/Tweaker/releases/download/362/SystemUITuner_362-release.apk`, rename it to **`SystemUITuner.apk1`**, copy it to a **FAT32 or exFAT USB stick**, install it via **File Manager → Package installer**, open **SystemUI Tuner**, and tap **OK** to turn on USB debugging (enables Network ADB on port `5555`).
2. Run:
```powershell
adb connect <PROJECTOR_IP>:5555
adb -s <PROJECTOR_IP>:5555 uninstall com.xgimi.eblcontrol
adb -s <PROJECTOR_IP>:5555 install -r XgimiDynamicEngine-v1.11.0.apk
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
| **Highlight Knee** | SDR / HDR | `Adaptive (55%–90%)` / `Manual Input (25%–85%)` | `Adaptive 75%` | Live-bending C1 highlight roll-off slider under the EOTF graph (hidden in SDR `Dynamic Gamma`; tap value to reset). |
| **Low-End LUT Lift** | SDR / HDR | `-20 .. +20` | `0` | Precision `1%–15%` shadow-toe slider pinning code `0 -> 0` and leaving midtones untouched (tap value to reset). |
| **Measured Peak Nits** | HDR Only | `50 .. 500` (`170`) | `170` | Calibrates ST.2084 PQ HDR10 luminance scaling to your screen/throw. |
| **Brighten Speed / Dim Speed** | Global | `Low (Smooth)`, `Medium`, `High (Fast)` | `Medium` | Bounded slew caps, exit taper & reversal hold to prevent bright↔dark flicker and pumping. |
| **Laser Diode Curve** | Global | `Linear`, `Diode Soft`, `Diode Deep` | `Diode Soft` | Compensates low-current laser efficiency droop. |
| **Low-Laser RGB Trim** | Global | `-10% .. +10%` (`R/G/B`), `Uniform` / `Shadow-Bias` | `0% / Shadow-Bias` | Neutralizes tint shift when laser dims below `250/1000`. |
| **FFTB Blackout** | Global | `ON` / `OFF`, Sensitivity, Fade (`Instant (0s)`, `Fast (0.5s)`, `Cinema (1.0s)`, `Slow (2.0s)`) | `ON / Video Black / Cinema (1.0s)` | Blanks laser on pure-black frames (40 Hz timed fade or instant) and wakes cleanly on content/subtitles. |
| **ANSI Scatter Guard** | Global | `OFF` / `ON`, Iris (`f/2.0..f/7.0`, `Dynamic Iris`) | `OFF` (`f/7.0`) | Optional intra-scene optical scatter floor guard & Dynamic Iris coordination with live scatter-nit telemetry. |
| **Block Native DBLE** | Global | `ON` / `OFF` | `ON` | Auto-disables projector native DBLE (`TX 174/172`, zero toast) if firmware turns it back on across modes/inputs. |
| **Web Remote** | Global | `ON` / `OFF`, Optional 4–8 digit PIN | `ON` (no PIN) | LAN Web App (`General` / `HDR10` / `SDR` / `Presets` / `Glossary` at `http://<PROJECTOR_IP>:8787`) with Live **Histogram / Waveform**, EOTF/Gamma Graph, **TV Top HUD**, **Reset to Default**, and optional custom PIN lock. |

---

## Building & Testing from Source

- Run JDK 17 desktop unit tests (`DynamicEngineUnitTests`: **280 checks** covering independent per-mode Screen Size & Gain calibration, HDR Anti-Clip top-1% CDF elbow & FALL-adaptive roll-off, madVR-inspired scene stability, subtitle-resistant letterbox & symmetric pillarbox cropping, FALL-weighted `avgHighlights` specular capping, smarter scene-change detection, pan/flash/dissolve rejection, C1 smoothness & dissolve pacing, HDR10 DTM presets, Auto-Iris per format, PWA/CORS/Bearer/`/api/discover`, GitHub `ReleaseUpdater` parsing/URL allowlist/`/api/updates`, H0063 optical curve calibration, physical iris mapping, Dynamic Toe & Iris presets, optional custom PIN lock & `/api/reset`, presets and backup, output thread, separate Brighten/Dim speeds, LUT math, Dynamic Gamma, Manual Input Knee, Low-End LUT Lift, white-point normalized RGB trim, inverse LUT builder, PQ EOTF, anti-pump/reversal-hold/median-filter logic, pure-black FFTB hold exemption, 4-phase FFTB & all 4 timed fades, optional ANSI scatter guard & Dynamic Iris, 16:9 unmasking, subtitle gain cap, capture-loss recovery, `64×32` Luma Waveform, native DBLE config/telemetry, and Web HTTP API).
- Build signed APK cleanly with `.\build_apk.ps1` (uses `aapt2`, `javac`, `d8`, `zipalign`, `apksigner`).

---

## Clean Uninstall (100% Factory Restore)

Double-click **`Uninstall.bat`** (or run `.\Uninstall-XgimiTitanNoir.ps1`), enter your projector's IP address, and the script will stop the engine (restoring factory laser + flat LUT), remove the accessibility service hook, and uninstall `com.xgimi.dynamicengine`.
