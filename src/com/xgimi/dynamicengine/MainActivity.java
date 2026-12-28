package com.xgimi.dynamicengine;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.Locale;

/**
 * Clean, TV-remote (D-pad) navigable control panel & live 4 Hz telemetry monitor
 * for XGIMI Dynamic Engine (Fine Laser + 256-pt 12-bit Dynamic LUT + FFTB).
 */
public final class MainActivity extends Activity {

    private ConfigStore store;
    private ConfigStore.Settings settings;
    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private XgimiHardwareBridge idleProbeBridge;

    private Button btnMaster;
    private Button btnBypass;
    private TextView tvHdrSection;
    private Button btnHdrFloor;
    private Button btnHdrStrength;
    private Button btnHdrLutComp;
    private Button btnHdrKnee;
    private Button btnHdrLowEndLift;
    private Button btnPeakNits;
    private TextView tvSdrSection;
    private Button btnSdrFloor;
    private Button btnSdrStrength;
    private Button btnSdrLutComp;
    private Button btnSdrLutMode;
    private Button btnSdrKnee;
    private Button btnSdrLowEndLift;
    private Button btnLaserCurve;
    private Button btnPreset;
    private Button btnBrightenSpeed;
    private Button btnDimSpeed;
    private Button btnScatterGuard;
    private Button btnIrisMode;
    private Button btnTrimMode;
    private Button btnTrimRed;
    private Button btnTrimGreen;
    private Button btnTrimBlue;
    private Button btnTrimReset;
    private Button btnFftbToggle;
    private Button btnFftbSens;
    private Button btnFftbFade;
    private Button btnHudToggle;
    private Button btnBlockDble;
    private Button btnOpenOverlay;
    private Button btnWebRemoteToggle;
    private Button btnRotatePin;

    private TextView tvTopBadge;
    private TextView tvTelemetry;
    private TextView tvWebRemoteInfo;
    private long lastConfigRev = -1L;
    private boolean lastWebRunning = false;
    private boolean lastHdrActive = false;
    private int lastHdrType = 0;

    private final Runnable uiRefreshTask = new Runnable() {
        @Override
        public void run() {
            refreshTelemetry();
            uiHandler.postDelayed(this, 250L);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        store = new ConfigStore(this);
        settings = store.load();
        idleProbeBridge = new XgimiHardwareBridge();
        idleProbeBridge.connect();

        setContentView(buildRootView());
        syncButtonLabels();
        if (DynamicEngineService.shouldRunService(settings)) {
            DynamicEngineService.syncFromConfig(this);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        settings = store.load();
        lastConfigRev = DynamicEngineService.CONFIG_REVISION;
        syncButtonLabels();
        uiHandler.removeCallbacks(uiRefreshTask);
        uiHandler.post(uiRefreshTask);
    }

    @Override
    protected void onPause() {
        uiHandler.removeCallbacks(uiRefreshTask);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (idleProbeBridge != null) {
            idleProbeBridge.disconnect();
            idleProbeBridge = null;
        }
        super.onDestroy();
    }

    private View buildRootView() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#0A0E14"));
        int pad = dp(20);
        root.setPadding(pad, dp(16), pad, dp(16));

        // Header bar
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(0, 0, 0, dp(12));

        LinearLayout titleBox = new LinearLayout(this);
        titleBox.setOrientation(LinearLayout.VERTICAL);
        TextView tvTitle = new TextView(this);
        tvTitle.setText("XGIMI Dynamic Engine v1.11.0");
        tvTitle.setTextColor(Color.parseColor("#F1F5F9"));
        tvTitle.setTextSize(20f);
        tvTitle.setTypeface(Typeface.DEFAULT_BOLD);
        tvTopBadge = new TextView(this);
        tvTopBadge.setTextColor(Color.parseColor("#94A3B8"));
        tvTopBadge.setTextSize(13f);
        titleBox.addView(tvTitle);
        titleBox.addView(tvTopBadge);
        header.addView(titleBox, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        btnMaster = makeButton(v -> {
            settings.enabled = !settings.enabled;
            store.save(settings);
            DynamicEngineService.syncFromConfig(this);
            syncButtonLabels();
        });
        btnMaster.setMinWidth(dp(190));
        header.addView(btnMaster, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        root.addView(header);

        // Two-column body: Controls (left) + Live Telemetry (right)
        LinearLayout columns = new LinearLayout(this);
        columns.setOrientation(LinearLayout.HORIZONTAL);

        ScrollView leftScroll = new ScrollView(this);
        LinearLayout leftCol = new LinearLayout(this);
        leftCol.setOrientation(LinearLayout.VERTICAL);
        leftCol.setPadding(0, 0, dp(12), 0);

        leftCol.addView(makeSectionTitle("PRESET (CYCLES SAVED SLOTS + IRIS FOR ACTIVE SIGNAL)"));
        btnPreset = makeButton(v -> {
            int prof = ConfigStore.profileForSignal(lastHdrActive, lastHdrType);
            ConfigStore.Settings next = store.applyNextProfilePreset(prof);
            if (next != null) {
                settings = next;
                commitConfig();
            }
        });
        leftCol.addView(btnPreset, btnLp());

        // Section 1: Independent HDR10 Profile (ST.2084 PQ)
        tvHdrSection = makeSectionTitle("HDR10 PROFILE (PQ)");
        leftCol.addView(tvHdrSection);
        btnHdrFloor = makeButton(v -> {
            int[] stops = { 3, 15, 25, 45, 75, 120, 200 };
            settings.hdrDimmingFloor = nextInCycle(settings.hdrDimmingFloor, stops);
            commitConfig();
        });
        btnHdrStrength = makeButton(v -> {
            settings.hdrDimmingStrength = (settings.hdrDimmingStrength + 1) % 3;
            settings.hdrMaxLinearGain = (float) ConfigStore.defaultMaxGainForStrength(settings.hdrDimmingStrength);
            commitConfig();
        });
        btnHdrLutComp = makeButton(v -> {
            settings.hdrLutCompensationEnabled = !settings.hdrLutCompensationEnabled;
            commitConfig();
        });
        btnHdrKnee = makeButton(v -> {
            int[] knees = { 55, 60, 65, 70, 75, 80, 85, 90 };
            settings.hdrHighlightKneePct = nextInCycle(settings.hdrHighlightKneePct, knees);
            commitConfig();
        });
        btnHdrLowEndLift = makeButton(v -> {
            int[] stops = { -16, -12, -8, -4, 0, 4, 8, 12, 16 };
            settings.hdrLowEndLutLiftPct = nextInCycle(settings.hdrLowEndLutLiftPct, stops);
            commitConfig();
        });
        btnPeakNits = makeButton(v -> {
            int[] stops = { 100, 140, 170, 200, 250, 300, 400 };
            settings.measuredPeakNits = nextInCycle(settings.measuredPeakNits, stops);
            commitConfig();
        });
        leftCol.addView(btnHdrFloor, btnLp());
        leftCol.addView(btnHdrStrength, btnLp());
        leftCol.addView(btnHdrLutComp, btnLp());
        leftCol.addView(btnHdrKnee, btnLp());
        leftCol.addView(btnHdrLowEndLift, btnLp());
        leftCol.addView(btnPeakNits, btnLp());

        // Section 2: Independent SDR Profile (Gamma 2.2)
        tvSdrSection = makeSectionTitle("SDR PROFILE (GAMMA 2.2)");
        leftCol.addView(tvSdrSection);
        btnSdrFloor = makeButton(v -> {
            int[] stops = { 3, 15, 25, 45, 75, 120, 200 };
            settings.sdrDimmingFloor = nextInCycle(settings.sdrDimmingFloor, stops);
            commitConfig();
        });
        btnSdrStrength = makeButton(v -> {
            settings.sdrDimmingStrength = (settings.sdrDimmingStrength + 1) % 3;
            settings.sdrMaxLinearGain = (float) ConfigStore.defaultMaxGainForStrength(settings.sdrDimmingStrength);
            commitConfig();
        });
        btnSdrLutComp = makeButton(v -> {
            settings.sdrLutCompensationEnabled = !settings.sdrLutCompensationEnabled;
            commitConfig();
        });
        btnSdrLutMode = makeButton(v -> {
            settings.sdrLutMode = (settings.sdrLutMode + 1) % 2;
            commitConfig();
        });
        btnSdrKnee = makeButton(v -> {
            int[] knees = { 55, 60, 65, 70, 75, 80, 85, 90 };
            settings.sdrHighlightKneePct = nextInCycle(settings.sdrHighlightKneePct, knees);
            commitConfig();
        });
        btnSdrLowEndLift = makeButton(v -> {
            int[] stops = { -16, -12, -8, -4, 0, 4, 8, 12, 16 };
            settings.sdrLowEndLutLiftPct = nextInCycle(settings.sdrLowEndLutLiftPct, stops);
            commitConfig();
        });
        leftCol.addView(btnSdrFloor, btnLp());
        leftCol.addView(btnSdrStrength, btnLp());
        leftCol.addView(btnSdrLutComp, btnLp());
        leftCol.addView(btnSdrLutMode, btnLp());
        leftCol.addView(btnSdrKnee, btnLp());
        leftCol.addView(btnSdrLowEndLift, btnLp());

        // Section 3: Global Laser Diode & Low-Laser RGB Tint Trim
        leftCol.addView(makeSectionTitle("GLOBAL HARDWARE (LASER CURVE & LOW-LASER RGB TRIM)"));
        btnLaserCurve = makeButton(v -> {
            settings.laserCurveMode = (settings.laserCurveMode + 1) % 3;
            commitConfig();
        });
        btnBrightenSpeed = makeButton(v -> {
            settings.brightenSpeed = (settings.brightenSpeed + 1) % 3;
            commitConfig();
        });
        btnDimSpeed = makeButton(v -> {
            settings.dimSpeed = (settings.dimSpeed + 1) % 3;
            commitConfig();
        });
        btnScatterGuard = makeButton(v -> {
            settings.opticalScatterGuardEnabled = !settings.opticalScatterGuardEnabled;
            commitConfig();
        });
        btnIrisMode = makeButton(v -> {
            settings.applyIrisPreset((settings.irisMode + 1) % ConfigStore.IRIS_COUNT);
            commitConfig();
        });
        btnTrimMode = makeButton(v -> {
            settings.rgbTrimMode = (settings.rgbTrimMode + 1) % 2;
            commitConfig();
        });
        btnTrimRed = makeButton(v -> {
            int[] stops = { -10, -8, -6, -4, -2, 0, 2, 4, 6, 8, 10 };
            settings.lowLaserRedTrimPct = nextInCycle(settings.lowLaserRedTrimPct, stops);
            commitConfig();
        });
        btnTrimGreen = makeButton(v -> {
            int[] stops = { -10, -8, -6, -4, -2, 0, 2, 4, 6, 8, 10 };
            settings.lowLaserGreenTrimPct = nextInCycle(settings.lowLaserGreenTrimPct, stops);
            commitConfig();
        });
        btnTrimBlue = makeButton(v -> {
            int[] stops = { -10, -8, -6, -4, -2, 0, 2, 4, 6, 8, 10 };
            settings.lowLaserBlueTrimPct = nextInCycle(settings.lowLaserBlueTrimPct, stops);
            commitConfig();
        });
        btnTrimReset = makeButton(v -> {
            settings.lowLaserRedTrimPct = 0;
            settings.lowLaserGreenTrimPct = 0;
            settings.lowLaserBlueTrimPct = 0;
            commitConfig();
        });
        leftCol.addView(btnLaserCurve, btnLp());
        leftCol.addView(btnBrightenSpeed, btnLp());
        leftCol.addView(btnDimSpeed, btnLp());
        leftCol.addView(btnScatterGuard, btnLp());
        leftCol.addView(btnIrisMode, btnLp());
        leftCol.addView(btnTrimMode, btnLp());
        leftCol.addView(btnTrimRed, btnLp());
        leftCol.addView(btnTrimGreen, btnLp());
        leftCol.addView(btnTrimBlue, btnLp());
        leftCol.addView(btnTrimReset, btnLp());

        // Section 3: FFTB
        leftCol.addView(makeSectionTitle("FFTB TOTAL BLACKOUT"));
        btnFftbToggle = makeButton(v -> {
            settings.fftbEnabled = !settings.fftbEnabled;
            commitConfig();
        });
        btnFftbSens = makeButton(v -> {
            settings.fftbSensitivity = (settings.fftbSensitivity + 1) % 4;
            commitConfig();
        });
        btnFftbFade = makeButton(v -> {
            settings.fftbFadeMode = (settings.fftbFadeMode + 1) % 4;
            commitConfig();
        });
        leftCol.addView(btnFftbToggle, btnLp());
        leftCol.addView(btnFftbSens, btnLp());
        leftCol.addView(btnFftbFade, btnLp());

        // Section 4: Overlay & Hotkey
        leftCol.addView(makeSectionTitle("HOTKEYS (2x STAR/MENU: PANEL • 2x MUTE: BYPASS • HOLD BACK: HUD)"));
        btnBypass = makeButton(v -> {
            DynamicEngineService.toggleBypass(this);
            syncButtonLabels();
        });
        btnHudToggle = makeButton(v -> {
            settings.hudEnabled = !settings.hudEnabled;
            store.save(settings);
            if (settings.enabled) {
                android.content.Intent i = new android.content.Intent(this, DynamicEngineService.class);
                i.setAction(DynamicEngineService.ACTION_TOGGLE_HUD);
                startService(i);
            }
            syncButtonLabels();
        });
        btnOpenOverlay = makeButton(v -> DynamicEngineService.toggleOverlayPanel(this));
        btnBlockDble = makeButton(v -> {
            settings.blockNativeDble = !settings.blockNativeDble;
            commitConfig();
        });
        leftCol.addView(btnBypass, btnLp());
        leftCol.addView(btnHudToggle, btnLp());
        leftCol.addView(btnBlockDble, btnLp());
        leftCol.addView(btnOpenOverlay, btnLp());

        // Section 5: Web Remote (Phone / Tablet)
        leftCol.addView(makeSectionTitle("WEB REMOTE (PHONE / TABLET)"));
        btnWebRemoteToggle = makeButton(v -> {
            settings.webUiEnabled = !settings.webUiEnabled;
            commitConfig();
        });
        btnRotatePin = makeButton(v -> {
            if (settings.isWebPinActive()) {
                store.clearWebUiPin();
                settings.webUiPinEnabled = false;
                settings.webUiPin = "";
            } else {
                settings.webUiPin = store.rotateWebUiPin();
                settings.webUiPinEnabled = true;
            }
            DynamicEngineService.invalidateWebSessions();
            commitConfig();
        });
        tvWebRemoteInfo = new TextView(this);
        tvWebRemoteInfo.setTextColor(Color.parseColor("#38BDF8"));
        tvWebRemoteInfo.setTextSize(12.5f);
        tvWebRemoteInfo.setTypeface(Typeface.MONOSPACE);
        tvWebRemoteInfo.setPadding(dp(4), dp(2), dp(4), dp(8));
        leftCol.addView(btnWebRemoteToggle, btnLp());
        leftCol.addView(btnRotatePin, btnLp());
        leftCol.addView(tvWebRemoteInfo);

        leftScroll.addView(leftCol);
        columns.addView(leftScroll, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.MATCH_PARENT, 1.05f));

        // Right Telemetry Card
        LinearLayout rightCard = new LinearLayout(this);
        rightCard.setOrientation(LinearLayout.VERTICAL);
        rightCard.setBackgroundResource(R.drawable.panel_bg);
        rightCard.setPadding(dp(16), dp(14), dp(16), dp(14));

        TextView cardTitle = new TextView(this);
        cardTitle.setText("LIVE ENGINE TELEMETRY");
        cardTitle.setTextColor(Color.parseColor("#38BDF8"));
        cardTitle.setTextSize(13f);
        cardTitle.setTypeface(Typeface.DEFAULT_BOLD);
        cardTitle.setPadding(0, 0, 0, dp(8));
        rightCard.addView(cardTitle);

        tvTelemetry = new TextView(this);
        tvTelemetry.setTextColor(Color.parseColor("#E2E8F0"));
        tvTelemetry.setTextSize(13.5f);
        tvTelemetry.setTypeface(Typeface.MONOSPACE);
        tvTelemetry.setLineSpacing(dp(4), 1.0f);
        rightCard.addView(tvTelemetry);

        columns.addView(rightCard, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.MATCH_PARENT, 0.95f));

        root.addView(columns, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        return root;
    }

    private void commitConfig() {
        store.save(settings);
        if (DynamicEngineService.shouldRunService(settings)
                || DynamicEngineService.getActiveInstance() != null) {
            DynamicEngineService.syncFromConfig(this);
        }
        syncButtonLabels();
    }

    private void syncButtonLabels() {
        btnMaster.setText(settings.enabled ? "ENGINE: ON" : "ENGINE: OFF");
        btnMaster.setTextColor(Color.parseColor(settings.enabled ? "#4ADE80" : "#F87171"));
        boolean bypass = DynamicEngineService.isBypassActive();
        btnBypass.setText(bypass ? "A/B: STOCK (DBLE+DTM ON)" : "A/B: APP (DBLE+DTM OFF)");
        btnBypass.setTextColor(Color.parseColor(bypass ? "#FBBF24" : "#F1F5F9"));

        boolean hdrLive = lastHdrActive;
        tvHdrSection.setText(hdrLive ? "HDR10 PROFILE (PQ)  [ACTIVE]" : "HDR10 PROFILE (PQ)");
        tvHdrSection.setTextColor(Color.parseColor(hdrLive ? "#FBBF24" : "#38BDF8"));
        tvSdrSection.setText(!hdrLive ? "SDR PROFILE (GAMMA 2.2)  [ACTIVE]" : "SDR PROFILE (GAMMA 2.2)");
        tvSdrSection.setTextColor(Color.parseColor(!hdrLive ? "#4ADE80" : "#38BDF8"));

        btnHdrFloor.setText(String.format(Locale.US, "HDR Dimming Floor: %d / 1000", settings.hdrDimmingFloor));
        btnHdrStrength.setText(String.format(Locale.US, "HDR Strength: %s (Max %.0fx)",
                ConfigStore.strengthLabel(settings.hdrDimmingStrength), settings.hdrMaxLinearGain));
        btnHdrLutComp.setText("HDR 256-pt LUT Comp: " + (settings.hdrLutCompensationEnabled ? "ON" : "OFF"));
        btnHdrKnee.setText(String.format(Locale.US, "HDR Highlight Knee: %d%%", settings.hdrHighlightKneePct));
        btnHdrLowEndLift.setText("HDR Low-End LUT Lift: " + ConfigStore.lowEndLutLabel(settings.hdrLowEndLutLiftPct));
        btnPeakNits.setText(String.format(Locale.US, "HDR Peak Nits Ref: %d nits", settings.measuredPeakNits));

        btnSdrFloor.setText(String.format(Locale.US, "SDR Dimming Floor: %d / 1000", settings.sdrDimmingFloor));
        btnSdrStrength.setText(String.format(Locale.US, "SDR Strength: %s (Max %.0fx)",
                ConfigStore.strengthLabel(settings.sdrDimmingStrength), settings.sdrMaxLinearGain));
        btnSdrLutComp.setText("SDR 256-pt LUT Comp: " + (settings.sdrLutCompensationEnabled ? "ON" : "OFF"));
        btnSdrLutMode.setText("SDR Curve Mode: " + ConfigStore.sdrLutModeLabel(settings.sdrLutMode));
        btnSdrKnee.setText(String.format(Locale.US, "SDR Highlight Knee: %d%%", settings.sdrHighlightKneePct));
        btnSdrKnee.setVisibility(settings.sdrLutMode == ConfigStore.SDR_LUT_DYNAMIC_GAMMA
                ? View.GONE : View.VISIBLE);
        btnSdrLowEndLift.setText("SDR Low-End LUT Lift: " + ConfigStore.lowEndLutLabel(settings.sdrLowEndLutLiftPct));

        btnLaserCurve.setText("Global Laser Curve: " + ConfigStore.laserCurveLabel(settings.laserCurveMode));
        int actProf = ConfigStore.profileForSignal(lastHdrActive, lastHdrType);
        btnPreset.setText(ConfigStore.profileLabel(actProf) + " Preset: "
                + store.profilePresetLabel(actProf, settings) + "  (press for next)");
        btnBrightenSpeed.setText("Brighten Speed: " + ConfigStore.transitionSpeedLabel(settings.brightenSpeed));
        btnDimSpeed.setText("Dim Speed: " + ConfigStore.transitionSpeedLabel(settings.dimSpeed));
        btnScatterGuard.setText("ANSI Scatter Guard (Opt): " + (settings.opticalScatterGuardEnabled ? "ON" : "OFF"));
        btnScatterGuard.setTextColor(Color.parseColor(settings.opticalScatterGuardEnabled ? "#4ADE80" : "#F1F5F9"));
        btnIrisMode.setText(String.format(Locale.US, "Iris: %s (%d lm) | %d\" %.2fG",
                ConfigStore.irisModeLabel(settings.irisMode),
                ConfigStore.irisMeasuredLumens(settings.irisMode),
                settings.screenSizeInches, settings.screenGainPct / 100.0));
        btnIrisMode.setVisibility(settings.opticalScatterGuardEnabled ? View.VISIBLE : View.GONE);
        btnTrimMode.setText("RGB Trim Weighting: " + ConfigStore.rgbTrimModeLabel(settings.rgbTrimMode));
        btnTrimRed.setText(String.format(Locale.US, "Low-Laser Red Trim: %+d%%", settings.lowLaserRedTrimPct));
        btnTrimGreen.setText(String.format(Locale.US, "Low-Laser Green Trim: %+d%%", settings.lowLaserGreenTrimPct));
        btnTrimBlue.setText(String.format(Locale.US, "Low-Laser Blue Trim: %+d%%", settings.lowLaserBlueTrimPct));
        btnTrimReset.setText("Reset RGB Trim (0/0/0)");
        btnFftbToggle.setText("FFTB Blackout: " + (settings.fftbEnabled ? "ON" : "OFF"));
        btnFftbSens.setText("FFTB Sensitivity: " + ConfigStore.fftbSensLabel(settings.fftbSensitivity));
        btnFftbFade.setText("FFTB Fade: " + ConfigStore.fftbFadeLabel(settings.fftbFadeMode));
        btnHudToggle.setText("Top HUD Overlay: " + (settings.hudEnabled ? "ON" : "OFF"));
        btnBlockDble.setText("Block Native DBLE: " + (settings.blockNativeDble ? "ON" : "OFF"));
        btnBlockDble.setTextColor(Color.parseColor(settings.blockNativeDble ? "#4ADE80" : "#F1F5F9"));
        btnOpenOverlay.setText("Open Quick-Tune Overlay");
        btnWebRemoteToggle.setText("Phone/Tablet Web UI: " + (settings.webUiEnabled ? "ON" : "OFF"));
        boolean pinActive = settings.isWebPinActive();
        btnRotatePin.setText(pinActive ? "Remove Web PIN" : "Enable Random Web PIN");
        boolean webLive = DynamicEngineService.isWebServerRunning();
        lastWebRunning = webLive;
        if (settings.webUiEnabled) {
            String ip = WebControlServer.getLocalLanIpv4();
            tvWebRemoteInfo.setText(String.format(Locale.US,
                    "URL: http://%s:%d\nPIN: %s   [%s]",
                    ip, settings.webUiPort,
                    pinActive ? settings.webUiPin : "OFF (optional in Web Remote)",
                    webLive ? "LIVE" : "STARTING..."));
            tvWebRemoteInfo.setTextColor(Color.parseColor(webLive ? "#4ADE80" : "#38BDF8"));
        } else {
            tvWebRemoteInfo.setText("Web UI disabled (toggle ON for phone control)");
            tvWebRemoteInfo.setTextColor(Color.parseColor("#94A3B8"));
        }
    }

    private void refreshTelemetry() {
        long rev = DynamicEngineService.CONFIG_REVISION;
        boolean webNow = DynamicEngineService.isWebServerRunning();
        DynamicEngineService.TelemetrySnapshot s = DynamicEngineService.TELEMETRY.get();
        boolean hdrNow = s.serviceRunning
                ? s.isHdr
                : (idleProbeBridge != null && idleProbeBridge.isTvReady() && idleProbeBridge.isPlayingHdr());
        int hdrTypeNow = s.serviceRunning
                ? s.hdrType
                : (idleProbeBridge != null && idleProbeBridge.isTvReady() ? idleProbeBridge.getHdrType() : 0);
        if (rev != lastConfigRev || webNow != lastWebRunning || hdrNow != lastHdrActive || hdrTypeNow != lastHdrType) {
            lastConfigRev = rev;
            lastHdrActive = hdrNow;
            lastHdrType = hdrTypeNow;
            settings = store.load();
            syncButtonLabels();
        }
        if (!s.serviceRunning) {
            boolean hdr = idleProbeBridge != null && idleProbeBridge.isTvReady() && idleProbeBridge.isPlayingHdr();
            int curLaser = (idleProbeBridge != null && idleProbeBridge.isDisplayReady())
                    ? idleProbeBridge.getLaserLevel() : -1;
            int[] hw = (idleProbeBridge != null) ? idleProbeBridge.getCurHwCurrentRgb() : null;
            boolean dmOk = idleProbeBridge != null && idleProbeBridge.isDisplayReady();
            boolean lutOk = idleProbeBridge != null && idleProbeBridge.isLutReady();
            boolean ovOk = OverlayController.hasSystemOverlayPermission(this) || RemoteHotkeyService.isConnected();
            boolean hkOk = RemoteHotkeyService.isConnected();
            int dble = (idleProbeBridge != null && idleProbeBridge.isDisplayReady())
                    ? idleProbeBridge.getDynamicBlackType() : -1;

            tvTopBadge.setText(String.format(Locale.US,
                    "IDLE  |  %s  |  HAL DM:%s  LUT:%s  |  OV:%s  HK:%s",
                    hdr ? "HDR10" : "SDR", dmOk ? "OK" : "--", lutOk ? "OK" : "--",
                    ovOk ? "OK" : "NO", hkOk ? "OK" : "OFF"));
            tvTelemetry.setText(String.format(Locale.US,
                    "Status:       STOPPED (Master OFF)\n"
                    + "Signal:       %s\n"
                    + "Native DBLE:  %s\n"
                    + "Laser Level:  %d / 1000\n"
                    + "HW Current:   %s\n\n"
                    + "Press [ENGINE: OFF] to start.\n"
                    + "If XgimiEblControl is running,\n"
                    + "disable it first to avoid\n"
                    + "VSS / laser contention.",
                    hdr ? "HDR10" : "SDR",
                    formatDbleType(dble),
                    curLaser,
                    hw != null ? String.format(Locale.US, "R=%d G=%d B=%d", hw[0], hw[1], hw[2]) : "--"));
            return;
        }

        boolean ovOk = OverlayController.hasSystemOverlayPermission(this) || RemoteHotkeyService.isConnected();
        boolean hkOk = RemoteHotkeyService.isConnected();
        tvTopBadge.setText(String.format(Locale.US,
                "ACTIVE  |  %s  |  HAL DM:%s LUT:%s  |  %s  |  OV:%s HK:%s",
                XgimiHardwareBridge.hdrTypeLabel(s.hdrType, s.isHdr),
                s.halDisplayReady ? "OK" : "ERR",
                s.halLutReady ? "OK" : "ERR",
                s.vssOpen ? s.vssBackend : "VSS WAIT",
                ovOk ? "OK" : "NO", hkOk ? "OK" : "OFF"));

        String hwStr = (s.hwCurrentRgb != null && s.hwCurrentRgb.length >= 3)
                ? String.format(Locale.US, "R=%d G=%d B=%d", s.hwCurrentRgb[0], s.hwCurrentRgb[1], s.hwCurrentRgb[2])
                : "--";
        String errLine = (s.lastError != null && !s.lastError.isEmpty())
                ? ("\nNote:         " + s.lastError) : "";
        String scatterLine = settings.opticalScatterGuardEnabled
                ? String.format(Locale.US, "ANSI Scatter: %.4f nits (%s)\n",
                        s.intraSceneScatterNits, ConfigStore.irisModeLabel(settings.irisMode))
                : "";
        String flagsStr = (s.bypassActive ? " [STOCK A/B]" : "")
                + (s.staticUiHold ? " [STATIC HOLD]" : "")
                + (s.varianceAntiPumpFactor > 0.35 ? String.format(Locale.US, " [ANTI-PUMP %.0f%%]", s.varianceAntiPumpFactor * 100.0) : "")
                + (s.fastCutActive ? " [CUT]" : "")
                + (s.dissolveActive ? " [DIS]" : "");
        String dtmStr = !s.isHdr ? "SDR" : (s.hdrDyTone == 1 ? "ON" : (s.hdrDyTone == 0 ? "OFF" : "--"));
        String laserLine = s.bypassActive
                ? String.format(Locale.US, "Native DBLE (Base %d / %d — live FPGA unexposed)",
                        s.ceilingLaser, s.ceilingLaser)
                : String.format(Locale.US, "%d / %d  (L=%.3f)",
                        s.appliedLaser, s.ceilingLaser, s.targetOpticalRatio);
        String lutLine = s.bypassActive
                ? String.format(Locale.US, "STOCK (Native DBLE=%s, DTM=%s)",
                        formatDbleType(s.nativeDbleType), dtmStr)
                : String.format(Locale.US, "%s  Gain=%.2fx  Toe=%s",
                        s.lutCompActive ? "COMP" : "IDENTITY", s.linearGain,
                        ConfigStore.lowEndLutLabel(s.lowEndLutLiftPct));

        tvTelemetry.setText(String.format(Locale.US,
                "Signal:       %s (hdr=%d, pm=%d, dtmo=%d)\n"
                + "Native DBLE:  %s (suppressed=%d)\n"
                + "Scene APL:    %.2f%%  P90=%.1f%%  P99.5=%.1f%%\n"
                + "Peak RGB:     P95=%.1f%%  P99.5=%.1f%%  Max=%d%s\n"
                + "Laser:        %s\n"
                + "HW Current:   %s\n"
                + "256-pt LUT:   %s\n"
                + "LUT Samples:  [0]=%d [16]=%d [64]=%d [128]=%d\n"
                + "RGB Trim:     R%+d%% G%+d%% B%+d%% (Blend %d%%)\n"
                + "FFTB State:   %s (blanked=%s)\n"
                + "%s"
                + "Loop Time:    %.1f ms%s",
                XgimiHardwareBridge.hdrTypeLabel(s.hdrType, s.isHdr), s.hdrType, s.pictureMode, s.hdrDyTone,
                formatDbleType(s.nativeDbleType), s.dbleSuppressCount,
                s.linearAplPct, s.p90Pct, s.p995Pct,
                s.p95PeakRgbPct, s.p995PeakRgbPct, s.maxRgb, flagsStr,
                laserLine,
                hwStr,
                lutLine,
                s.lutSamples[0], s.lutSamples[1], s.lutSamples[2], s.lutSamples[3],
                s.rTrimPct, s.gTrimPct, s.bTrimPct, s.trimBlendPct,
                s.fftbState, s.laserBlanked ? "YES" : "NO",
                scatterLine,
                s.loopLatencyMs,
                errLine));
    }

    private TextView makeSectionTitle(String label) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextColor(Color.parseColor("#38BDF8"));
        tv.setTextSize(12f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(dp(2), dp(10), 0, dp(4));
        return tv;
    }

    private Button makeButton(View.OnClickListener onClick) {
        Button b = new Button(this);
        b.setAllCaps(false);
        b.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        b.setPadding(dp(14), dp(8), dp(14), dp(8));
        b.setTextSize(14f);
        b.setTextColor(Color.parseColor("#F1F5F9"));
        b.setBackgroundResource(R.drawable.focus_btn_bg);
        b.setFocusable(true);
        b.setFocusableInTouchMode(false);
        b.setOnClickListener(onClick);
        return b;
    }

    private LinearLayout.LayoutParams btnLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(42));
        lp.bottomMargin = dp(6);
        return lp;
    }

    private static int nextInCycle(int cur, int[] vals) {
        for (int i = 0; i < vals.length; i++) {
            if (cur <= vals[i]) {
                return vals[(i + 1) % vals.length];
            }
        }
        return vals[0];
    }

    private static String formatDbleType(int type) {
        switch (type) {
            case XgimiHardwareBridge.DBLE_TYPE_ON: return "ON";
            case XgimiHardwareBridge.DBLE_TYPE_OFF:
            case XgimiHardwareBridge.DBLE_TYPE_INSTANT_OFF: return "OFF";
            case XgimiHardwareBridge.DBLE_TYPE_PAUSE: return "PAUSE";
            default: return "--";
        }
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
