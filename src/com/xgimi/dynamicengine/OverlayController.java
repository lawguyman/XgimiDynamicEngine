package com.xgimi.dynamicengine;

import android.content.Context;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.view.Display;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.Locale;

/**
 * Clean, minimal WindowManager overlay for XGIMI Dynamic Engine:
 *  1. Compact Top Telemetry HUD over video (non-focusable, non-touchable, excluded from VSS analysis)
 *  2. D-pad navigable Quick-Tune Sidebar for instant A/B testing & tuning over live video
 *
 * Uses Android 14-safe Display/WindowContext for TYPE_APPLICATION_OVERLAY, with seamless
 * fallback to TYPE_ACCESSIBILITY_OVERLAY when RemoteHotkeyService is bound.
 */
public final class OverlayController {
    private static final String TAG = "XgimiDynOverlay";

    public interface Callback {
        void onConfigChanged();
        void onHudToggled(boolean enabled);
    }

    private final Context appOverlayCtx;
    private final ConfigStore config;
    private final Callback callback;
    private final WindowManager wm;
    private WindowManager activeHudWm;
    private WindowManager activePanelWm;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private View hudRoot;
    private TextView hudText;
    private volatile boolean hudVisible;

    private View panelRoot;
    private TextView panelTitle;
    private TextView panelTele;
    private TextView panelWebPin;
    private Button pBtnEngine;
    private Button pBtnBypass;
    private Button pBtnProfile;
    private Button pBtnFloor;
    private Button pBtnStrength;
    private Button pBtnLutComp;
    private Button pBtnSdrCurve;
    private Button pBtnKnee;
    private Button pBtnLowEndLift;
    private Button pBtnLaserCurve;
    private Button pBtnPreset;
    private Button pBtnBrightenSpeed;
    private Button pBtnDimSpeed;
    private Button pBtnScatterGuard;
    private Button pBtnIrisMode;
    private Button pBtnTrimRed;
    private Button pBtnTrimGreen;
    private Button pBtnTrimBlue;
    private Button pBtnFftb;
    private Button pBtnFftbFade;
    private Button pBtnHud;
    private Button pBtnBlockDble;
    private Button pBtnClose;
    private volatile boolean panelVisible;
    private boolean panelTargetHdr = false;

    private volatile String lastOverlayError = "";
    private long lastHudUpdateMs;

    public OverlayController(Context context, ConfigStore config, Callback callback) {
        Context appCtx = context.getApplicationContext();
        Context resolvedCtx = appCtx;
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                DisplayManager dm = (DisplayManager) appCtx.getSystemService(Context.DISPLAY_SERVICE);
                Display defDisp = (dm != null) ? dm.getDisplay(Display.DEFAULT_DISPLAY) : null;
                if (defDisp != null) {
                    Context dispCtx = appCtx.createDisplayContext(defDisp);
                    resolvedCtx = dispCtx.createWindowContext(
                            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null);
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "createWindowContext fallback: " + t.getMessage());
            resolvedCtx = appCtx;
        }
        this.appOverlayCtx = resolvedCtx;
        this.config = config;
        this.callback = callback;
        this.wm = (WindowManager) this.appOverlayCtx.getSystemService(Context.WINDOW_SERVICE);
    }

    public static boolean hasSystemOverlayPermission(Context ctx) {
        try {
            return Settings.canDrawOverlays(ctx);
        } catch (Throwable t) {
            return false;
        }
    }

    public boolean canDrawOverlays() {
        return hasSystemOverlayPermission(appOverlayCtx) || RemoteHotkeyService.isConnected();
    }

    public boolean isHudVisible() { return hudVisible; }
    public boolean isPanelVisible() { return panelVisible; }
    public String getLastOverlayError() { return lastOverlayError; }

    /** Top scan rows to exclude in VSSCapture so our own HUD bar never triggers bright-peak or FFTB veto. */
    public int getHudExcludePx() {
        return hudVisible ? 64 : 0;
    }

    private Context resolveOverlayUiContext() {
        RemoteHotkeyService a11y = RemoteHotkeyService.getInstance();
        if (a11y != null) {
            return a11y;
        }
        return appOverlayCtx;
    }

    private WindowManager addOverlayView(View view, WindowManager.LayoutParams lp) throws Exception {
        RemoteHotkeyService a11y = RemoteHotkeyService.getInstance();
        if (a11y != null && view.getContext() == a11y) {
            try {
                WindowManager a11yWm = (WindowManager) a11y.getSystemService(Context.WINDOW_SERVICE);
                if (a11yWm != null) {
                    lp.type = WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY;
                    a11yWm.addView(view, lp);
                    return a11yWm;
                }
            } catch (Throwable t) {
                lastOverlayError = "A11yOverlay:" + t.getClass().getSimpleName() + ":" + t.getMessage();
                Log.w(TAG, "TYPE_ACCESSIBILITY_OVERLAY failed, trying TYPE_APPLICATION_OVERLAY: " + lastOverlayError);
            }
        }
        if (wm == null) throw new IllegalStateException("WindowManager unavailable");
        lp.type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY;
        wm.addView(view, lp);
        return wm;
    }

    public void setHudVisible(final boolean show) {
        mainHandler.post(() -> {
            if (show) showHudInternal();
            else hideHudInternal();
        });
    }

    public void showPanel() {
        mainHandler.post(this::showPanelInternal);
    }

    public void hidePanel() {
        mainHandler.post(this::hidePanelInternal);
    }

    public void togglePanel() {
        mainHandler.post(() -> {
            if (panelVisible) hidePanelInternal();
            else showPanelInternal();
        });
    }

    /** Detaches any overlay windows bound to a dead AccessibilityService context. */
    public void onAccessibilityUnbound() {
        mainHandler.post(() -> {
            if (hudRoot != null && activeHudWm != null && activeHudWm != wm) {
                hideHudInternal();
            }
            if (panelRoot != null && activePanelWm != null && activePanelWm != wm) {
                hidePanelInternal();
            }
        });
    }

    public void updateTelemetry(final DynamicEngineService.TelemetrySnapshot snap) {
        if (snap == null) return;
        if (!hudVisible && !panelVisible) return;
        long now = android.os.SystemClock.uptimeMillis();
        if (now - lastHudUpdateMs < 220L) return;
        lastHudUpdateMs = now;

        mainHandler.post(() -> {
            if (hudVisible && hudText != null) {
                if (snap.serviceRunning) {
                    String dbleLbl = snap.nativeDbleType == XgimiHardwareBridge.DBLE_TYPE_ON ? "ON"
                            : (snap.nativeDbleType == XgimiHardwareBridge.DBLE_TYPE_PAUSE ? "PAUSE"
                            : ((snap.nativeDbleType == XgimiHardwareBridge.DBLE_TYPE_OFF
                                    || snap.nativeDbleType == XgimiHardwareBridge.DBLE_TYPE_INSTANT_OFF) ? "OFF" : "--"));
                    String dtmLbl = !snap.isHdr ? "SDR"
                            : (snap.hdrDyTone == 1 ? "ON" : (snap.hdrDyTone == 0 ? "OFF" : "--"));
                    if (snap.bypassActive) {
                        hudText.setText(String.format(Locale.US,
                                "%s | STOCK A/B | APL %.1f%% P99.5 %.0f%% | Laser: Native DBLE (Base %d) | DBLE %s | DTM %s",
                                XgimiHardwareBridge.hdrTypeLabel(snap.hdrType, snap.isHdr),
                                snap.linearAplPct, snap.p995Pct,
                                snap.ceilingLaser, dbleLbl, dtmLbl));
                    } else {
                        StringBuilder flags = new StringBuilder();
                        if (snap.staticUiHold) flags.append(" [HOLD]");
                        if (snap.varianceAntiPumpFactor > 0.35) flags.append(" [AP]");
                        if (snap.fastCutActive) flags.append(" [CUT]");
                        if (snap.dissolveActive) flags.append(" [DIS]");
                        if (snap.nativeDbleType == XgimiHardwareBridge.DBLE_TYPE_ON) flags.append(" [DBLE ON]");
                        String toeStr = snap.lowEndLutLiftPct != 0
                                ? (" Toe " + ConfigStore.lowEndLutLabel(snap.lowEndLutLiftPct)) : "";
                        hudText.setText(String.format(Locale.US,
                                "%s | APL %.1f%% P99.5 %.0f%% | Laser %d/%d (L=%.2f) | LUT %.2fx%s | FFTB %s%s",
                                XgimiHardwareBridge.hdrTypeLabel(snap.hdrType, snap.isHdr),
                                snap.linearAplPct, snap.p995Pct,
                                snap.appliedLaser, snap.ceilingLaser, snap.targetOpticalRatio,
                                snap.linearGain, toeStr, snap.fftbState, flags.toString()));
                    }
                } else {
                    hudText.setText("DYN ENGINE: STOPPED (ENGINE OFF)");
                }
            }
            if (panelVisible && panelTele != null) {
                if (snap.serviceRunning) {
                    if (snap.bypassActive) {
                        String dbleLbl = snap.nativeDbleType == XgimiHardwareBridge.DBLE_TYPE_ON ? "ON"
                                : (snap.nativeDbleType == XgimiHardwareBridge.DBLE_TYPE_PAUSE ? "PAUSE"
                                : ((snap.nativeDbleType == XgimiHardwareBridge.DBLE_TYPE_OFF
                                        || snap.nativeDbleType == XgimiHardwareBridge.DBLE_TYPE_INSTANT_OFF) ? "OFF" : "--"));
                        String dtmLbl = !snap.isHdr ? "SDR"
                                : (snap.hdrDyTone == 1 ? "ON" : (snap.hdrDyTone == 0 ? "OFF" : "--"));
                        panelTele.setText(String.format(Locale.US,
                                "%s  APL=%.1f%%  P99.5=%.0f%%  PkRGB=%.0f%%  Max=%d\nSTOCK A/B  |  Laser: Native DBLE (Base %d)  |  DBLE=%s  DTM=%s",
                                XgimiHardwareBridge.hdrTypeLabel(snap.hdrType, snap.isHdr),
                                snap.linearAplPct, snap.p995Pct, snap.p995PeakRgbPct, snap.maxRgb,
                                snap.ceilingLaser, dbleLbl, dtmLbl));
                    } else {
                        panelTele.setText(String.format(Locale.US,
                                "%s  APL=%.1f%%  P99.5=%.0f%%  PkRGB=%.0f%%  Max=%d\nLaser=%d/%d  LUT=%.2fx  Toe=%s  FFTB=%s%s%s%s",
                                XgimiHardwareBridge.hdrTypeLabel(snap.hdrType, snap.isHdr),
                                snap.linearAplPct, snap.p995Pct, snap.p995PeakRgbPct, snap.maxRgb,
                                snap.appliedLaser, snap.ceilingLaser, snap.linearGain,
                                ConfigStore.lowEndLutLabel(snap.lowEndLutLiftPct),
                                snap.fftbState,
                                snap.staticUiHold ? " [HOLD]" : "",
                                snap.fastCutActive ? " [CUT]" : "",
                                snap.dissolveActive ? " [DIS]" : ""));
                    }
                } else {
                    panelTele.setText("Engine OFF — press [Engine: ON/OFF] to activate");
                }
            }
        });
    }

    private void showHudInternal() {
        if (hudVisible || !canDrawOverlays()) return;
        try {
            Context uiCtx = resolveOverlayUiContext();
            LinearLayout box = new LinearLayout(uiCtx);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(Color.parseColor("#C80A0E14"));
            bg.setCornerRadius(dp(uiCtx, 10));
            bg.setStroke(dp(uiCtx, 1), Color.parseColor("#38BDF8"));
            box.setBackground(bg);
            box.setPadding(dp(uiCtx, 14), dp(uiCtx, 5), dp(uiCtx, 14), dp(uiCtx, 5));

            hudText = new TextView(uiCtx);
            hudText.setTextColor(Color.parseColor("#E2E8F0"));
            hudText.setTextSize(12f);
            hudText.setTypeface(Typeface.MONOSPACE);
            hudText.setSingleLine(true);
            hudText.setText("XGIMI Dynamic Engine — Initializing...");
            box.addView(hudText);

            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
            lp.y = dp(uiCtx, 10);

            activeHudWm = addOverlayView(box, lp);
            hudRoot = box;
            hudVisible = true;
            lastOverlayError = "";
        } catch (Throwable t) {
            lastOverlayError = t.getClass().getSimpleName() + ": " + t.getMessage();
            Log.w(TAG, "showHud failed: " + lastOverlayError);
            hudVisible = false;
            hudRoot = null;
            activeHudWm = null;
        }
    }

    private void hideHudInternal() {
        if (hudRoot != null) {
            WindowManager targetWm = (activeHudWm != null) ? activeHudWm : wm;
            try {
                if (targetWm != null) targetWm.removeView(hudRoot);
            } catch (Throwable ignored) {}
        }
        hudRoot = null;
        hudText = null;
        activeHudWm = null;
        hudVisible = false;
    }

    private void showPanelInternal() {
        if (panelVisible) {
            refreshPanelLabels();
            return;
        }
        if (!canDrawOverlays()) {
            lastOverlayError = "Overlay permission & Accessibility not granted";
            return;
        }
        try {
            Context uiCtx = resolveOverlayUiContext();
            LinearLayout card = new LinearLayout(uiCtx) {
                @Override
                public boolean dispatchKeyEvent(KeyEvent event) {
                    if (event.getKeyCode() == KeyEvent.KEYCODE_BACK
                            && event.getAction() == KeyEvent.ACTION_UP) {
                        hidePanelInternal();
                        return true;
                    }
                    return super.dispatchKeyEvent(event);
                }
            };
            card.setOrientation(LinearLayout.VERTICAL);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(Color.parseColor("#EC0D131F"));
            bg.setCornerRadius(dp(uiCtx, 12));
            bg.setStroke(dp(uiCtx, 2), Color.parseColor("#38BDF8"));
            card.setBackground(bg);
            int pad = dp(uiCtx, 14);
            card.setPadding(pad, pad, pad, pad);

            panelTitle = new TextView(uiCtx);
            panelTitle.setTextColor(Color.parseColor("#38BDF8"));
            panelTitle.setTextSize(14f);
            panelTitle.setTypeface(Typeface.DEFAULT_BOLD);
            card.addView(panelTitle);

            panelTargetHdr = DynamicEngineService.TELEMETRY.get().isHdr;

            panelTele = new TextView(uiCtx);
            panelTele.setTextColor(Color.parseColor("#CBD5E1"));
            panelTele.setTextSize(11.5f);
            panelTele.setTypeface(Typeface.MONOSPACE);
            panelTele.setPadding(0, dp(uiCtx, 4), 0, dp(uiCtx, 3));
            card.addView(panelTele);

            panelWebPin = new TextView(uiCtx);
            panelWebPin.setTextColor(Color.parseColor("#38BDF8"));
            panelWebPin.setTextSize(11.5f);
            panelWebPin.setTypeface(Typeface.MONOSPACE);
            panelWebPin.setPadding(0, 0, 0, dp(uiCtx, 7));
            card.addView(panelWebPin);

            ScrollView scroll = new ScrollView(uiCtx);
            LinearLayout list = new LinearLayout(uiCtx);
            list.setOrientation(LinearLayout.VERTICAL);

            pBtnEngine = makePanelBtn(uiCtx, v -> {
                ConfigStore.Settings cfg = config.load();
                cfg.enabled = !cfg.enabled;
                config.save(cfg);
                callback.onConfigChanged();
                refreshPanelLabels();
            });
            pBtnBypass = makePanelBtn(uiCtx, v -> {
                DynamicEngineService.toggleBypass(uiCtx);
                refreshPanelLabels();
            });
            pBtnProfile = makePanelBtn(uiCtx, v -> {
                panelTargetHdr = !panelTargetHdr;
                refreshPanelLabels();
            });
            pBtnFloor = makePanelBtn(uiCtx, v -> {
                ConfigStore.Settings cfg = config.load();
                int[] stops = { 3, 15, 25, 45, 75, 120, 200 };
                if (panelTargetHdr) cfg.hdrDimmingFloor = nextInCycle(cfg.hdrDimmingFloor, stops);
                else cfg.sdrDimmingFloor = nextInCycle(cfg.sdrDimmingFloor, stops);
                config.save(cfg);
                callback.onConfigChanged();
                refreshPanelLabels();
            });
            pBtnStrength = makePanelBtn(uiCtx, v -> {
                ConfigStore.Settings cfg = config.load();
                if (panelTargetHdr) {
                    cfg.hdrDimmingStrength = (cfg.hdrDimmingStrength + 1) % 3;
                    cfg.hdrMaxLinearGain = (float) ConfigStore.defaultMaxGainForStrength(cfg.hdrDimmingStrength);
                } else {
                    cfg.sdrDimmingStrength = (cfg.sdrDimmingStrength + 1) % 3;
                    cfg.sdrMaxLinearGain = (float) ConfigStore.defaultMaxGainForStrength(cfg.sdrDimmingStrength);
                }
                config.save(cfg);
                callback.onConfigChanged();
                refreshPanelLabels();
            });
            pBtnLutComp = makePanelBtn(uiCtx, v -> {
                ConfigStore.Settings cfg = config.load();
                if (panelTargetHdr) cfg.hdrLutCompensationEnabled = !cfg.hdrLutCompensationEnabled;
                else cfg.sdrLutCompensationEnabled = !cfg.sdrLutCompensationEnabled;
                config.save(cfg);
                callback.onConfigChanged();
                refreshPanelLabels();
            });
            pBtnSdrCurve = makePanelBtn(uiCtx, v -> {
                ConfigStore.Settings cfg = config.load();
                cfg.sdrLutMode = (cfg.sdrLutMode + 1) % 2;
                config.save(cfg);
                callback.onConfigChanged();
                refreshPanelLabels();
            });
            pBtnKnee = makePanelBtn(uiCtx, v -> {
                ConfigStore.Settings cfg = config.load();
                int[] knees = { 55, 60, 65, 70, 75, 80, 85, 90 };
                if (panelTargetHdr) cfg.hdrHighlightKneePct = nextInCycle(cfg.hdrHighlightKneePct, knees);
                else cfg.sdrHighlightKneePct = nextInCycle(cfg.sdrHighlightKneePct, knees);
                config.save(cfg);
                callback.onConfigChanged();
                refreshPanelLabels();
            });
            pBtnLowEndLift = makePanelBtn(uiCtx, v -> {
                ConfigStore.Settings cfg = config.load();
                int[] stops = { -16, -12, -8, -4, 0, 4, 8, 12, 16 };
                if (panelTargetHdr) cfg.hdrLowEndLutLiftPct = nextInCycle(cfg.hdrLowEndLutLiftPct, stops);
                else cfg.sdrLowEndLutLiftPct = nextInCycle(cfg.sdrLowEndLutLiftPct, stops);
                config.save(cfg);
                callback.onConfigChanged();
                refreshPanelLabels();
            });
            pBtnLaserCurve = makePanelBtn(uiCtx, v -> {
                ConfigStore.Settings cfg = config.load();
                cfg.laserCurveMode = (cfg.laserCurveMode + 1) % 3;
                config.save(cfg);
                callback.onConfigChanged();
                refreshPanelLabels();
            });
            pBtnPreset = makePanelBtn(uiCtx, v -> {
                if (config.applyNextProfilePreset(activeProfile()) != null) callback.onConfigChanged();
                refreshPanelLabels();
            });
            pBtnBrightenSpeed = makePanelBtn(uiCtx, v -> {
                ConfigStore.Settings cfg = config.load();
                cfg.brightenSpeed = (cfg.brightenSpeed + 1) % 3;
                config.save(cfg);
                callback.onConfigChanged();
                refreshPanelLabels();
            });
            pBtnDimSpeed = makePanelBtn(uiCtx, v -> {
                ConfigStore.Settings cfg = config.load();
                cfg.dimSpeed = (cfg.dimSpeed + 1) % 3;
                config.save(cfg);
                callback.onConfigChanged();
                refreshPanelLabels();
            });
            pBtnScatterGuard = makePanelBtn(uiCtx, v -> {
                ConfigStore.Settings cfg = config.load();
                cfg.opticalScatterGuardEnabled = !cfg.opticalScatterGuardEnabled;
                config.save(cfg);
                callback.onConfigChanged();
                refreshPanelLabels();
            });
            pBtnIrisMode = makePanelBtn(uiCtx, v -> {
                ConfigStore.Settings cfg = config.load();
                cfg.applyIrisPreset((cfg.irisMode + 1) % ConfigStore.IRIS_COUNT);
                config.save(cfg);
                callback.onConfigChanged();
                refreshPanelLabels();
            });
            pBtnTrimRed = makePanelBtn(uiCtx, v -> {
                ConfigStore.Settings cfg = config.load();
                int[] stops = { -10, -8, -6, -4, -2, 0, 2, 4, 6, 8, 10 };
                cfg.lowLaserRedTrimPct = nextInCycle(cfg.lowLaserRedTrimPct, stops);
                config.save(cfg);
                callback.onConfigChanged();
                refreshPanelLabels();
            });
            pBtnTrimGreen = makePanelBtn(uiCtx, v -> {
                ConfigStore.Settings cfg = config.load();
                int[] stops = { -10, -8, -6, -4, -2, 0, 2, 4, 6, 8, 10 };
                cfg.lowLaserGreenTrimPct = nextInCycle(cfg.lowLaserGreenTrimPct, stops);
                config.save(cfg);
                callback.onConfigChanged();
                refreshPanelLabels();
            });
            pBtnTrimBlue = makePanelBtn(uiCtx, v -> {
                ConfigStore.Settings cfg = config.load();
                int[] stops = { -10, -8, -6, -4, -2, 0, 2, 4, 6, 8, 10 };
                cfg.lowLaserBlueTrimPct = nextInCycle(cfg.lowLaserBlueTrimPct, stops);
                config.save(cfg);
                callback.onConfigChanged();
                refreshPanelLabels();
            });
            pBtnFftb = makePanelBtn(uiCtx, v -> {
                ConfigStore.Settings cfg = config.load();
                cfg.fftbEnabled = !cfg.fftbEnabled;
                config.save(cfg);
                callback.onConfigChanged();
                refreshPanelLabels();
            });
            pBtnFftbFade = makePanelBtn(uiCtx, v -> {
                ConfigStore.Settings cfg = config.load();
                cfg.fftbFadeMode = (cfg.fftbFadeMode + 1) % 4;
                config.save(cfg);
                callback.onConfigChanged();
                refreshPanelLabels();
            });
            pBtnHud = makePanelBtn(uiCtx, v -> {
                ConfigStore.Settings cfg = config.load();
                cfg.hudEnabled = !cfg.hudEnabled;
                config.save(cfg);
                callback.onHudToggled(cfg.hudEnabled);
                refreshPanelLabels();
            });
            pBtnBlockDble = makePanelBtn(uiCtx, v -> {
                ConfigStore.Settings cfg = config.load();
                cfg.blockNativeDble = !cfg.blockNativeDble;
                config.save(cfg);
                callback.onConfigChanged();
                refreshPanelLabels();
            });
            pBtnClose = makePanelBtn(uiCtx, v -> hidePanelInternal());

            Button[] btns = {
                    pBtnEngine, pBtnBypass, pBtnPreset, pBtnProfile,
                    pBtnFloor, pBtnStrength, pBtnLutComp, pBtnSdrCurve, pBtnKnee, pBtnLowEndLift,
                    pBtnLaserCurve, pBtnBrightenSpeed, pBtnDimSpeed, pBtnScatterGuard, pBtnIrisMode, pBtnTrimRed, pBtnTrimGreen, pBtnTrimBlue,
                    pBtnFftb, pBtnFftbFade, pBtnHud, pBtnBlockDble, pBtnClose
            };
            for (Button b : btns) {
                LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, dp(uiCtx, 35));
                blp.bottomMargin = dp(uiCtx, 4);
                list.addView(b, blp);
            }
            scroll.addView(list);
            card.addView(scroll, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    dp(uiCtx, 320),
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.END | Gravity.CENTER_VERTICAL;
            lp.x = dp(uiCtx, 20);

            activePanelWm = addOverlayView(card, lp);
            panelRoot = card;
            panelVisible = true;
            lastOverlayError = "";
            refreshPanelLabels();
            pBtnEngine.requestFocus();
        } catch (Throwable t) {
            lastOverlayError = t.getClass().getSimpleName() + ": " + t.getMessage();
            Log.w(TAG, "showPanel failed: " + lastOverlayError);
            panelVisible = false;
            panelRoot = null;
            activePanelWm = null;
        }
    }

    private void hidePanelInternal() {
        if (panelRoot != null) {
            WindowManager targetWm = (activePanelWm != null) ? activePanelWm : wm;
            try {
                if (targetWm != null) targetWm.removeView(panelRoot);
            } catch (Throwable ignored) {}
        }
        panelRoot = null;
        panelTitle = null;
        panelTele = null;
        panelWebPin = null;
        activePanelWm = null;
        panelVisible = false;
    }

    private void refreshPanelLabels() {
        if (!panelVisible) return;
        ConfigStore.Settings cfg = config.load();
        boolean bypass = DynamicEngineService.isBypassActive();
        boolean liveHdr = DynamicEngineService.TELEMETRY.get().isHdr;
        String tag = panelTargetHdr ? "HDR" : "SDR";
        if (panelTitle != null) {
            panelTitle.setText("QUICK TUNE — " + (panelTargetHdr ? "HDR10" : "SDR") + " PROFILE"
                    + (panelTargetHdr == liveHdr ? " (LIVE)" : ""));
        }
        if (panelWebPin != null) {
            if (cfg.webUiEnabled) {
                boolean webLive = DynamicEngineService.isWebServerRunning();
                panelWebPin.setText(String.format(Locale.US, "Web: http://%s:%d  |  PIN: %s",
                        WebControlServer.getLocalLanIpv4(), cfg.webUiPort,
                        cfg.isWebPinActive() ? cfg.webUiPin : "OFF"));
                panelWebPin.setTextColor(Color.parseColor(webLive ? "#4ADE80" : "#38BDF8"));
            } else {
                panelWebPin.setText("Web Remote: OFF");
                panelWebPin.setTextColor(Color.parseColor("#94A3B8"));
            }
        }
        pBtnEngine.setText("Engine: " + (cfg.enabled ? "ON" : "OFF"));
        pBtnEngine.setTextColor(Color.parseColor(cfg.enabled ? "#4ADE80" : "#F87171"));
        pBtnBypass.setText(bypass ? "A/B: STOCK (DBLE+DTM ON)" : "A/B: APP (DBLE+DTM OFF)");
        pBtnBypass.setTextColor(Color.parseColor(bypass ? "#FBBF24" : "#F1F5F9"));
        pBtnProfile.setText(String.format(Locale.US, "Editing Profile: %s (TV: %s)",
                panelTargetHdr ? "HDR10" : "SDR", liveHdr ? "HDR10" : "SDR"));
        pBtnProfile.setTextColor(Color.parseColor("#38BDF8"));
        pBtnFloor.setText(String.format(Locale.US, "%s Dimming Floor: %d / 1000",
                tag, cfg.dimmingFloor(panelTargetHdr)));
        pBtnStrength.setText(String.format(Locale.US, "%s Strength: %s (Max %.0fx)",
                tag, ConfigStore.strengthLabel(cfg.dimmingStrength(panelTargetHdr)),
                cfg.maxLinearGain(panelTargetHdr)));
        pBtnLutComp.setText(tag + " 256-pt LUT Comp: "
                + (cfg.lutCompEnabled(panelTargetHdr) ? "ON" : "OFF"));
        pBtnSdrCurve.setText("SDR Curve: " + ConfigStore.sdrLutModeLabel(cfg.sdrLutMode));
        pBtnSdrCurve.setVisibility(panelTargetHdr ? View.GONE : View.VISIBLE);
        pBtnKnee.setText(String.format(Locale.US, "%s Highlight Knee: %d%%",
                tag, cfg.highlightKneePct(panelTargetHdr)));
        pBtnLowEndLift.setText(tag + " Low-End LUT Lift: "
                + ConfigStore.lowEndLutLabel(cfg.lowEndLutLiftPct(panelTargetHdr)));
        pBtnLaserCurve.setText("Global Laser Curve: " + ConfigStore.laserCurveLabel(cfg.laserCurveMode));
        int actProf = activeProfile();
        pBtnPreset.setText(ConfigStore.profileLabel(actProf) + " Preset: " + config.profilePresetLabel(actProf, cfg));
        pBtnBrightenSpeed.setText("Brighten Speed: " + ConfigStore.transitionSpeedLabel(cfg.brightenSpeed));
        pBtnDimSpeed.setText("Dim Speed: " + ConfigStore.transitionSpeedLabel(cfg.dimSpeed));
        pBtnScatterGuard.setText("ANSI Scatter Guard: " + (cfg.opticalScatterGuardEnabled ? "ON" : "OFF"));
        pBtnScatterGuard.setTextColor(Color.parseColor(cfg.opticalScatterGuardEnabled ? "#4ADE80" : "#F1F5F9"));
        pBtnIrisMode.setText(String.format(Locale.US, "Iris Profile: %s (%d:%d)",
                ConfigStore.irisModeLabel(cfg.irisMode), cfg.nativeContrastRatio, cfg.ansiContrastRatio));
        pBtnIrisMode.setVisibility(cfg.opticalScatterGuardEnabled ? View.VISIBLE : View.GONE);
        pBtnTrimRed.setText(String.format(Locale.US, "Low-Laser Red Trim: %+d%%", cfg.lowLaserRedTrimPct));
        pBtnTrimGreen.setText(String.format(Locale.US, "Low-Laser Green Trim: %+d%%", cfg.lowLaserGreenTrimPct));
        pBtnTrimBlue.setText(String.format(Locale.US, "Low-Laser Blue Trim: %+d%%", cfg.lowLaserBlueTrimPct));
        pBtnFftb.setText("FFTB Blackout: " + (cfg.fftbEnabled ? "ON" : "OFF"));
        pBtnFftbFade.setText("FFTB Fade: " + ConfigStore.fftbFadeLabel(cfg.fftbFadeMode));
        pBtnHud.setText("Top HUD Overlay: " + (cfg.hudEnabled ? "ON" : "OFF"));
        pBtnBlockDble.setText("Block Native DBLE: " + (cfg.blockNativeDble ? "ON" : "OFF"));
        pBtnBlockDble.setTextColor(Color.parseColor(cfg.blockNativeDble ? "#4ADE80" : "#F1F5F9"));
        pBtnClose.setText("Close Overlay [Back]");
    }

    private int activeProfile() {
        DynamicEngineService.TelemetrySnapshot t = DynamicEngineService.TELEMETRY.get();
        return ConfigStore.profileForSignal(t != null && t.isHdr, t != null ? t.hdrType : 0);
    }

    private Button makePanelBtn(Context ctx, View.OnClickListener onClick) {
        Button b = new Button(ctx);
        b.setAllCaps(false);
        b.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        b.setPadding(dp(ctx, 12), dp(ctx, 4), dp(ctx, 12), dp(ctx, 4));
        b.setTextSize(13f);
        b.setTextColor(Color.parseColor("#F1F5F9"));
        b.setBackgroundResource(R.drawable.focus_btn_bg);
        b.setFocusable(true);
        b.setFocusableInTouchMode(false);
        b.setOnClickListener(onClick);
        return b;
    }

    private static int nextInCycle(int cur, int[] vals) {
        for (int i = 0; i < vals.length; i++) {
            if (cur <= vals[i]) return vals[(i + 1) % vals.length];
        }
        return vals[0];
    }

    private static int dp(Context ctx, int v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }
}
