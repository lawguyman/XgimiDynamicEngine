package com.xgimi.dynamicengine;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Foreground control loop (~15 Hz / 66 ms tick) coordinating:
 *  - Pre-LUT VSSCapture frame metrics (zero LUT feedback)
 *  - FftbEngine (Full-Frame Total Blackout with smoothstep fade & 1.5s failsafe)
 *  - JointLaserGammaEngine (phase-aligned laser write first, then 0.6ms 256-pt 12-bit LUT)
 *
 * Strictly RAM-only; restores baseline laser, identity LUT, and PQ gamma on disable/destroy.
 */
public final class DynamicEngineService extends Service {
    private static final String TAG = "XgimiDynService";
    private static final String CHANNEL_ID = "xgimi_dynamic_engine";
    private static final int NOTIF_ID = 3101;

    public static final String ACTION_START = "com.xgimi.dynamicengine.START";
    public static final String ACTION_STOP = "com.xgimi.dynamicengine.STOP";
    public static final String ACTION_RELOAD = "com.xgimi.dynamicengine.RELOAD";
    public static final String ACTION_TOGGLE_PANEL = "com.xgimi.dynamicengine.TOGGLE_PANEL";
    public static final String ACTION_TOGGLE_HUD = "com.xgimi.dynamicengine.TOGGLE_HUD";
    public static final String ACTION_TOGGLE_BYPASS = "com.xgimi.dynamicengine.TOGGLE_BYPASS";

    private static final long TICK_MS = 66L;
    private static final int HW_MIN_LASER = XgimiHardwareBridge.FINE_MIN_LASER;
    private static final int FFTB_ENTRY_FRAMES = 1;

    public static final class TelemetrySnapshot {
        public boolean serviceRunning;
        public boolean halDisplayReady;
        public boolean halTvReady;
        public boolean halLutReady;
        public boolean vssOpen;
        public String vssBackend = "none";
        public String lastError = "";

        public boolean isHdr;
        public int hdrType;
        public int pictureMode;
        public int hdrDyTone;
        public int nativeDbleType = -1;
        public int dbleSuppressCount = 0;

        public int ceilingLaser = 1000;
        public int appliedLaser = 1000;
        public double targetOpticalRatio = 1.0;
        public int[] hwCurrentRgb;

        public boolean lutCompActive;
        public double linearGain = 1.0;
        public double codeScale = 1.0;
        public int sdrLutMode = ConfigStore.SDR_LUT_KNEE_COMP;
        public int highlightKneePct = 75;
        public int measuredPeakNits = 170;
        public int[] lutSamples = new int[5]; // [0, 16, 64, 128, 255]
        public int[] lutCurve65 = DynamicLutSolver.sampleLutCurve65(null);
        public int[] lutLow16 = DynamicLutSolver.sampleLutLow16(null);
        public int[] baseLutCurve65 = DynamicLutSolver.sampleLutCurve65(null);
        public int[] baseLutLow16 = DynamicLutSolver.sampleLutLow16(null);
        public int lowEndLutLiftPct;
        public int trimBlendPct;
        public int rTrimPct;
        public int gTrimPct;
        public int bTrimPct;

        public String fftbState = "ARM";
        public boolean laserBlanked;
        public int maxRgb;

        public double linearAplPct;
        public double p90Pct;
        public double p95Pct;
        public double p995Pct;
        public double p95PeakRgbPct;
        public double p995PeakRgbPct;
        public double nearBlackDetailFrac;
        public double varianceAntiPumpFactor;
        public boolean fastCutActive;
        public boolean bypassActive;
        public boolean staticUiHold;
        public int[] lumaHist64 = new int[FrameMetrics.HIST_BINS];
        public int[] peakRgbHist64 = new int[FrameMetrics.HIST_BINS];
        public float loopLatencyMs;
        public long timestampMs;
    }

    public static final AtomicReference<TelemetrySnapshot> TELEMETRY =
            new AtomicReference<>(new TelemetrySnapshot());
    public static volatile long CONFIG_REVISION = 0L;

    private static volatile DynamicEngineService sInstance;

    public static DynamicEngineService getActiveInstance() {
        return sInstance;
    }

    public static boolean shouldRunService(ConfigStore.Settings cfg) {
        return cfg != null && (cfg.enabled || cfg.webUiEnabled);
    }

    public static boolean isWebServerRunning() {
        DynamicEngineService inst = sInstance;
        return inst != null && inst.webServer != null && inst.webServer.isRunning();
    }

    public static void invalidateWebSessions() {
        DynamicEngineService inst = sInstance;
        if (inst != null && inst.webServer != null) {
            inst.webServer.invalidateAllSessions();
        }
    }

    private volatile boolean workerRunning;
    private volatile boolean bypassActive = false;
    private Thread workerThread;

    private ConfigStore configStore;
    private volatile ConfigStore.Settings activeSettings;

    private XgimiHardwareBridge bridge;
    private VssLumaCapture vssCapture;
    private OverlayController overlay;
    private WebControlServer webServer;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final JointLaserGammaEngine jointEngine = new JointLaserGammaEngine();
    private final FftbEngine fftbEngine = new FftbEngine();
    private final FrameMetrics metrics = new FrameMetrics();

    private int baselineCeilingLaser = 1000;
    private int baselineGammaLevel = -1;
    private int lastAppliedLaser = -1;
    private char[] lastAppliedLut = null;
    private int lastAppliedTrimHash = -1;
    private int lastResumeLaser = 200;
    private int dbleSuppressCount = 0;
    private long lastDbleSuppressAttemptMs = -1L;

    public static boolean isBypassActive() {
        DynamicEngineService inst = sInstance;
        return inst != null && inst.bypassActive;
    }

    public static void toggleBypass(Context ctx) {
        DynamicEngineService inst = sInstance;
        if (inst != null) {
            inst.toggleBypassDirect();
            return;
        }
        Intent i = new Intent(ctx, DynamicEngineService.class);
        i.setAction(ACTION_TOGGLE_BYPASS);
        if (Build.VERSION.SDK_INT >= 26) {
            ctx.startForegroundService(i);
        } else {
            ctx.startService(i);
        }
    }

    public void toggleBypassDirect() {
        setBypassDirect(!bypassActive);
    }

    public void setBypassDirect(boolean bypass) {
        bypassActive = bypass;
        CONFIG_REVISION++;
    }

    public static void toggleHud(Context ctx) {
        DynamicEngineService inst = sInstance;
        if (inst != null) {
            inst.toggleHudDirect();
            return;
        }
        ConfigStore store = new ConfigStore(ctx);
        ConfigStore.Settings cfg = store.load();
        cfg.hudEnabled = !cfg.hudEnabled;
        store.save(cfg);
        CONFIG_REVISION++;
        if (cfg.enabled) {
            Intent i = new Intent(ctx, DynamicEngineService.class);
            i.setAction(ACTION_TOGGLE_HUD);
            if (Build.VERSION.SDK_INT >= 26) {
                ctx.startForegroundService(i);
            } else {
                ctx.startService(i);
            }
        }
    }

    public void toggleHudDirect() {
        ConfigStore.Settings cfg = configStore.load();
        cfg.hudEnabled = !cfg.hudEnabled;
        configStore.save(cfg);
        activeSettings = cfg;
        CONFIG_REVISION++;
        if (overlay != null) {
            overlay.setHudVisible(cfg.enabled && cfg.hudEnabled);
        }
    }

    private final WebControlServer.Backend webBackend = new WebControlServer.Backend() {
        @Override
        public ConfigStore.Settings getSettings() {
            ConfigStore.Settings cur = activeSettings;
            return cur != null ? cur : configStore.load();
        }

        @Override
        public void updateSettings(ConfigStore.Settings next) {
            configStore.save(next);
            activeSettings = next;
            CONFIG_REVISION++;
            mainHandler.post(() -> applyConfigState(next));
        }

        @Override
        public TelemetrySnapshot getTelemetry() {
            return TELEMETRY.get();
        }

        @Override
        public boolean isBypassActive() {
            return bypassActive;
        }

        @Override
        public void setBypassActive(boolean bypass) {
            setBypassDirect(bypass);
        }
    };

    public static void syncFromConfig(Context ctx) {
        ConfigStore store = new ConfigStore(ctx);
        ConfigStore.Settings cfg = store.load();
        boolean run = shouldRunService(cfg);
        Intent i = new Intent(ctx, DynamicEngineService.class);
        i.setAction(run ? ACTION_START : ACTION_STOP);
        if (run) {
            if (Build.VERSION.SDK_INT >= 26) {
                ctx.startForegroundService(i);
            } else {
                ctx.startService(i);
            }
        } else {
            ctx.startService(i);
        }
    }

    public static void toggleOverlayPanel(Context ctx) {
        DynamicEngineService inst = sInstance;
        if (inst != null) {
            inst.toggleOverlayPanelDirect();
            return;
        }
        Intent i = new Intent(ctx, DynamicEngineService.class);
        i.setAction(ACTION_TOGGLE_PANEL);
        if (Build.VERSION.SDK_INT >= 26) {
            ctx.startForegroundService(i);
        } else {
            ctx.startService(i);
        }
    }

    public void toggleOverlayPanelDirect() {
        if (overlay != null) {
            overlay.togglePanel();
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        sInstance = this;
        configStore = new ConfigStore(this);
        activeSettings = configStore.load();
        ensureNotificationChannel();
        overlay = new OverlayController(this, configStore, new OverlayController.Callback() {
            @Override
            public void onConfigChanged() {
                ConfigStore.Settings next = configStore.load();
                CONFIG_REVISION++;
                applyConfigState(next);
            }

            @Override
            public void onHudToggled(boolean enabled) {
                ConfigStore.Settings next = configStore.load();
                activeSettings = next;
                CONFIG_REVISION++;
                overlay.setHudVisible(next.enabled && enabled);
            }
        });
    }

    private void applyConfigState(ConfigStore.Settings next) {
        activeSettings = next;
        syncWebServerLocked(next);
        if (next.enabled) {
            startForeground(NOTIF_ID, buildNotification("Active — Laser + 256-pt LUT + FFTB"));
            if (!workerRunning) startLoop();
            overlay.setHudVisible(next.hudEnabled);
        } else {
            overlay.setHudVisible(false);
            if (workerRunning) stopLoopAndRestore(false);
            if (next.webUiEnabled) {
                startForeground(NOTIF_ID, buildNotification(
                        "Web Remote Active — port " + next.webUiPort));
            } else {
                stopForeground(true);
                stopSelf();
            }
        }
    }

    private synchronized void syncWebServerLocked(ConfigStore.Settings cfg) {
        if (cfg != null && cfg.webUiEnabled) {
            if (webServer == null || !webServer.isRunning() || webServer.getPort() != cfg.webUiPort) {
                if (webServer != null) {
                    webServer.stop();
                    webServer = null;
                }
                try {
                    webServer = new WebControlServer(cfg.webUiPort, webBackend);
                    webServer.start();
                    Log.i(TAG, "WebControlServer started on port " + webServer.getPort());
                } catch (Throwable t) {
                    Log.w(TAG, "Failed to start WebControlServer: " + t.getMessage());
                    webServer = null;
                }
            }
        } else if (webServer != null) {
            webServer.stop();
            webServer = null;
            Log.i(TAG, "WebControlServer stopped");
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = (intent != null) ? intent.getAction() : null;
        activeSettings = configStore.load();

        if (ACTION_TOGGLE_PANEL.equals(action)) {
            syncWebServerLocked(activeSettings);
            if (!activeSettings.enabled && Build.VERSION.SDK_INT >= 26) {
                startForeground(NOTIF_ID, buildNotification(
                        activeSettings.webUiEnabled
                                ? ("Web Remote Active — port " + activeSettings.webUiPort)
                                : "Quick-Tune Overlay"));
            }
            overlay.togglePanel();
            if (activeSettings.enabled) {
                startForeground(NOTIF_ID, buildNotification("Active — Laser + 256-pt LUT + FFTB"));
                if (!workerRunning) startLoop();
                overlay.setHudVisible(activeSettings.hudEnabled);
            }
            return shouldRunService(activeSettings) ? START_STICKY : START_NOT_STICKY;
        }

        if (ACTION_TOGGLE_HUD.equals(action)) {
            overlay.setHudVisible(activeSettings.enabled && activeSettings.hudEnabled);
            return shouldRunService(activeSettings) ? START_STICKY : START_NOT_STICKY;
        }

        if (ACTION_TOGGLE_BYPASS.equals(action)) {
            toggleBypassDirect();
            return shouldRunService(activeSettings) ? START_STICKY : START_NOT_STICKY;
        }

        if (ACTION_STOP.equals(action) || !shouldRunService(activeSettings)) {
            overlay.setHudVisible(false);
            overlay.hidePanel();
            if (webServer != null) {
                webServer.stop();
                webServer = null;
            }
            stopLoopAndRestore(true);
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }

        syncWebServerLocked(activeSettings);
        if (activeSettings.enabled) {
            startForeground(NOTIF_ID, buildNotification("Active — Laser + 256-pt LUT + FFTB"));
            if (!workerRunning) {
                startLoop();
            }
            overlay.setHudVisible(activeSettings.hudEnabled);
        } else {
            overlay.setHudVisible(false);
            if (workerRunning) {
                stopLoopAndRestore(false);
            }
            startForeground(NOTIF_ID, buildNotification(
                    "Web Remote Active — port " + activeSettings.webUiPort));
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        sInstance = null;
        if (webServer != null) {
            webServer.stop();
            webServer = null;
        }
        if (overlay != null) {
            overlay.hidePanel();
            overlay.setHudVisible(false);
        }
        stopLoopAndRestore(true);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private synchronized void startLoop() {
        if (workerRunning) return;
        workerRunning = true;
        workerThread = new Thread(this::runControlLoop, "DynEngineLoop");
        workerThread.start();
    }

    private synchronized void stopLoopAndRestore(boolean hidePanelToo) {
        workerRunning = false;
        Thread t = workerThread;
        workerThread = null;
        if (t != null) {
            t.interrupt();
            try { t.join(1200L); } catch (InterruptedException ignored) {}
        }
        if (overlay != null) {
            overlay.setHudVisible(false);
            if (hidePanelToo) overlay.hidePanel();
        }
        restoreHardwareBaseline();
        closeCaptureQuietly();
        if (bridge != null) {
            bridge.disconnect();
            bridge = null;
        }
        TelemetrySnapshot snap = new TelemetrySnapshot();
        snap.serviceRunning = false;
        snap.timestampMs = SystemClock.elapsedRealtime();
        TELEMETRY.set(snap);
        if (overlay != null && overlay.isPanelVisible()) {
            overlay.updateTelemetry(snap);
        }
    }

    private void runControlLoop() {
        bridge = new XgimiHardwareBridge();
        bridge.connect();

        if (bridge.isDisplayReady()) {
            // Ensure laser output is awake if recovered from blanked state
            if (bridge.getScreenOnOffState() == 0) {
                bridge.setLaserOutputEnabled(true);
            }
            baselineCeilingLaser = readUserCeilingLaser();
        }
        if (bridge.isTvReady()) {
            baselineGammaLevel = bridge.getTvGammaLevel();
        }

        lastAppliedLaser = -1;
        lastAppliedLut = null;
        lastAppliedTrimHash = -1;
        dbleSuppressCount = 0;
        lastDbleSuppressAttemptMs = -1L;
        lastResumeLaser = Math.min(baselineCeilingLaser, Math.max(HW_MIN_LASER, baselineCeilingLaser / 3));
        jointEngine.reset();
        fftbEngine.reset();

        ConfigStore.Settings initCfg = activeSettings;
        int nativeDbleType = checkAndSuppressNativeDble(
                initCfg == null || initCfg.blockNativeDble,
                SystemClock.elapsedRealtime());

        boolean prevHdr = bridge.isTvReady() && bridge.isPlayingHdr();
        int hdrType = bridge.isTvReady() ? bridge.getHdrType() : 0;
        int picMode = bridge.isTvReady() ? bridge.getPictureMode() : -1;
        int hdrDyTone = bridge.isTvReady() ? bridge.getHdrDyToneStatus() : -1;
        int[] cachedHwRgb = bridge.getCurHwCurrentRgb();

        long lastStatusPollMs = 0L;
        long lastVssRetryMs = 0L;
        int tickCount = 0;

        while (workerRunning) {
            long tickStartNs = System.nanoTime();
            long nowMs = SystemClock.elapsedRealtime();
            ConfigStore.Settings cfg = activeSettings;
            if (!cfg.enabled) break;

            // Periodic Binder reconnect / signal poll (~500 ms)
            if (nowMs - lastStatusPollMs >= 500L) {
                lastStatusPollMs = nowMs;
                if (!bridge.isDisplayReady() || !bridge.isLutReady()) {
                    bridge.connect();
                }
                boolean nowHdr = bridge.isTvReady() && bridge.isPlayingHdr();
                if (nowHdr != prevHdr) {
                    // Signal mode changed (SDR <-> HDR10): restore baseline briefly & re-latch ceiling/gamma
                    if (fftbEngine.isLaserBlanked()) {
                        bridge.setLaserOutputEnabled(true);
                    }
                    fftbEngine.reset();
                    jointEngine.reset();
                    bridge.restoreIdentityLutAndGamma(baselineGammaLevel);
                    try { Thread.sleep(150L); } catch (InterruptedException ignored) {}
                    if (bridge.isDisplayReady()) {
                        baselineCeilingLaser = readUserCeilingLaser();
                    }
                    if (bridge.isTvReady()) {
                        baselineGammaLevel = bridge.getTvGammaLevel();
                    }
                    lastAppliedLaser = -1;
                    lastAppliedLut = null;
                    lastAppliedTrimHash = -1;
                    prevHdr = nowHdr;
                }
                if (bridge.isTvReady()) {
                    hdrType = bridge.getHdrType();
                    picMode = bridge.getPictureMode();
                    hdrDyTone = bridge.getHdrDyToneStatus();
                }
                nativeDbleType = checkAndSuppressNativeDble(cfg.blockNativeDble, nowMs);
                cachedHwRgb = bridge.getCurHwCurrentRgb();
            }

            // Ensure VSSCapture is open (prefer MON_OUT=1, fallback to MAIN=0)
            if ((vssCapture == null || !vssCapture.isOpen()) && (nowMs - lastVssRetryMs >= 2000L)) {
                lastVssRetryMs = nowMs;
                openVssWithFallback();
            }

            boolean captured = false;
            boolean bypassNow = bypassActive;
            boolean fftbAllowed = cfg.fftbEnabled && !bypassNow && (overlay == null || !overlay.isPanelVisible());
            if (vssCapture != null && vssCapture.isOpen()) {
                int sens = cfg.fftbSensitivity;
                int hudSkipPx = (overlay != null) ? overlay.getHudExcludePx() : 0;
                captured = vssCapture.capture(
                        metrics,
                        true,
                        cfg.subtitleMaskPct,
                        fftbAllowed,
                        FftbEngine.blackThresholdFor(sens),
                        FftbEngine.pixelLimitFor(sens),
                        FftbEngine.wakeThresholdFor(sens),
                        hudSkipPx,
                        prevHdr,
                        cfg.measuredPeakNits
                );
                if (!captured) {
                    closeCaptureQuietly();
                }
            } else {
                metrics.reset();
            }

            // Fail-safe wake if frames went stale while blanked
            if (fftbAllowed) {
                int failAction = fftbEngine.checkStaleFailsafe(nowMs);
                if (failAction == FftbEngine.ACTION_OPEN_LASER) {
                    commitLutIfChanged(DynamicLutSolver.buildIdentityLut(), lastResumeLaser, true, cfg);
                    bridge.setLaserLevel(lastResumeLaser);
                    bridge.setLaserOutputEnabled(true);
                    lastAppliedLaser = lastResumeLaser;
                    jointEngine.reset();
                }
            } else if (fftbEngine.isOwningLaser()) {
                if (fftbEngine.isLaserBlanked()) {
                    bridge.setLaserOutputEnabled(true);
                }
                fftbEngine.reset();
            }

            JointLaserGammaEngine.StepResult jointRes = null;
            if (captured && !bypassNow) {
                jointRes = jointEngine.step(metrics, nowMs, prevHdr, baselineCeilingLaser, cfg);
                if (jointRes.targetLaser > HW_MIN_LASER) {
                    lastResumeLaser = jointRes.targetLaser;
                }
            }

            // Evaluate FFTB first if enabled (suppressed on bypass or static UI hold)
            boolean fftbTookOwnership = false;
            boolean allowFftbThisTick = fftbAllowed && (jointRes == null || !jointRes.staticUiHold);
            int outLaser = (lastAppliedLaser > 0) ? lastAppliedLaser : baselineCeilingLaser;
            char[] outLut = (lastAppliedLut != null) ? lastAppliedLut : DynamicLutSolver.buildIdentityLut();
            double outGain = (jointRes != null) ? jointRes.lutResult.linearGain : 1.0;
            double outRatio = (jointRes != null) ? jointRes.appliedOpticalRatio : 1.0;

            if (bypassNow) {
                char[] idLut = DynamicLutSolver.buildIdentityLut();
                commitLaserIfChanged(baselineCeilingLaser);
                commitLutIfChanged(idLut, baselineCeilingLaser, true, cfg);
                outLaser = baselineCeilingLaser;
                outLut = idLut;
                outGain = 1.0;
                outRatio = 1.0;
            } else if (allowFftbThisTick) {
                int curLaserForFade = (lastAppliedLaser > 0) ? lastAppliedLaser : baselineCeilingLaser;
                int resumeTarget = (jointRes != null) ? jointRes.targetLaser : lastResumeLaser;
                FftbEngine.Step fStep = fftbEngine.evaluateWithFade(
                        captured ? metrics : null,
                        nowMs,
                        cfg.fftbSensitivity,
                        FFTB_ENTRY_FRAMES,
                        cfg.fftbFadeMode,
                        curLaserForFade,
                        HW_MIN_LASER,
                        resumeTarget
                );

                if (fStep.action == FftbEngine.ACTION_CLOSE_LASER) {
                    fftbTookOwnership = true;
                    char[] idLut = DynamicLutSolver.buildIdentityLut();
                    commitLutIfChanged(idLut, fStep.fadeBacklight, true, cfg);
                    commitLaserIfChanged(fStep.fadeBacklight);
                    bridge.setLaserOutputEnabled(false);
                    outLaser = fStep.fadeBacklight;
                    outLut = idLut;
                    outGain = 1.0;
                } else if (fStep.action == FftbEngine.ACTION_OPEN_LASER) {
                    fftbTookOwnership = true;
                    char[] baseLut = (jointRes != null) ? jointRes.lutResult.lut : DynamicLutSolver.buildIdentityLut();
                    char[] wakeLut = DynamicLutSolver.blendWithIdentity(baseLut, fStep.fadeCompScale);
                    commitLaserIfChanged(fStep.fadeBacklight);
                    commitLutIfChanged(wakeLut, fStep.fadeBacklight, false, cfg);
                    bridge.setLaserOutputEnabled(true);
                    outLaser = fStep.fadeBacklight;
                    outLut = wakeLut;
                } else if (fStep.action == FftbEngine.ACTION_FADE_STEP) {
                    fftbTookOwnership = true;
                    char[] baseLut = (jointRes != null) ? jointRes.lutResult.lut : DynamicLutSolver.buildIdentityLut();
                    char[] fadeLut = DynamicLutSolver.blendWithIdentity(baseLut, fStep.fadeCompScale);
                    // Phase-aligned: laser first, LUT second
                    commitLaserIfChanged(fStep.fadeBacklight);
                    commitLutIfChanged(fadeLut, fStep.fadeBacklight, false, cfg);
                    outLaser = fStep.fadeBacklight;
                    outLut = fadeLut;
                } else if (fftbEngine.isLaserBlanked()) {
                    fftbTookOwnership = true;
                    outLaser = HW_MIN_LASER;
                    outGain = 1.0;
                }
            }

            // Normal Joint Engine commit (when neither Bypass nor FFTB owns the laser)
            if (!bypassNow && !fftbTookOwnership && jointRes != null) {
                // Critical Phase Alignment: write laser FIRST (~46ms FPGA), then LUT (~0.6ms)
                commitLaserIfChanged(jointRes.targetLaser);
                commitLutIfChanged(jointRes.lutResult.lut, jointRes.targetLaser, false, cfg);
                outLaser = jointRes.targetLaser;
                outLut = jointRes.lutResult.lut;
                outGain = jointRes.lutResult.linearGain;
                outRatio = jointRes.appliedOpticalRatio;
            }

            long tickElapsedNs = System.nanoTime() - tickStartNs;

            // Publish telemetry snapshot
            TelemetrySnapshot snap = new TelemetrySnapshot();
            snap.serviceRunning = true;
            snap.halDisplayReady = bridge.isDisplayReady();
            snap.halTvReady = bridge.isTvReady();
            snap.halLutReady = bridge.isLutReady();
            snap.vssOpen = (vssCapture != null && vssCapture.isOpen());
            snap.vssBackend = (vssCapture != null) ? vssCapture.getBackendLabel() : "none";
            snap.lastError = (vssCapture != null && !snap.vssOpen)
                    ? vssCapture.getLastError()
                    : ((overlay != null && !overlay.getLastOverlayError().isEmpty())
                        ? overlay.getLastOverlayError()
                        : bridge.getLastError());
            snap.isHdr = prevHdr;
            snap.hdrType = hdrType;
            snap.pictureMode = picMode;
            snap.hdrDyTone = hdrDyTone;
            snap.nativeDbleType = nativeDbleType;
            snap.dbleSuppressCount = dbleSuppressCount;
            snap.ceilingLaser = baselineCeilingLaser;
            snap.appliedLaser = outLaser;
            snap.targetOpticalRatio = outRatio;
            snap.hwCurrentRgb = cachedHwRgb;
            snap.lutCompActive = !bypassNow && cfg.lutCompEnabled(prevHdr) && !fftbEngine.isLaserBlanked();
            snap.linearGain = outGain;
            snap.codeScale = (!bypassNow && !fftbTookOwnership && !fftbEngine.isLaserBlanked()
                    && jointRes != null) ? jointRes.lutResult.codeScale : 1.0;
            snap.sdrLutMode = cfg.sdrLutMode;
            snap.highlightKneePct = cfg.highlightKneePct(prevHdr);
            snap.measuredPeakNits = cfg.measuredPeakNits;
            snap.lowEndLutLiftPct = bypassNow ? 0 : cfg.lowEndLutLiftPct(prevHdr);
            snap.trimBlendPct = bypassNow ? 0 : (int) Math.round(computeTrimBlend(outLaser) * 100.0);
            snap.rTrimPct = cfg.lowLaserRedTrimPct;
            snap.gTrimPct = cfg.lowLaserGreenTrimPct;
            snap.bTrimPct = cfg.lowLaserBlueTrimPct;
            char[] activeLutForSnap = (outLut != null && outLut.length == 256)
                    ? outLut : DynamicLutSolver.buildIdentityLut();
            snap.lutSamples = new int[] {
                    activeLutForSnap[0], activeLutForSnap[16], activeLutForSnap[64],
                    activeLutForSnap[128], activeLutForSnap[255]
            };
            snap.lutCurve65 = DynamicLutSolver.sampleLutCurve65(activeLutForSnap);
            snap.lutLow16 = DynamicLutSolver.sampleLutLow16(activeLutForSnap);
            char[] baseLut = activeLutForSnap;
            if (!bypassNow && !fftbTookOwnership && !fftbEngine.isLaserBlanked()
                    && cfg.lutCompEnabled(prevHdr) && cfg.lowEndLutLiftPct(prevHdr) != 0) {
                baseLut = DynamicLutSolver.solve(
                        outRatio,
                        true,
                        cfg.maxLinearGain(prevHdr),
                        cfg.highlightKneePct(prevHdr) / 100.0,
                        cfg.shadowExpansion(prevHdr),
                        prevHdr,
                        0,
                        prevHdr ? ConfigStore.SDR_LUT_KNEE_COMP : cfg.sdrLutMode
                ).lut;
            }
            snap.baseLutCurve65 = DynamicLutSolver.sampleLutCurve65(baseLut);
            snap.baseLutLow16 = DynamicLutSolver.sampleLutLow16(baseLut);
            snap.fftbState = bypassNow ? "BYPASS" : (cfg.fftbEnabled ? fftbEngine.stateLabel() : "OFF");
            snap.laserBlanked = !bypassNow && fftbEngine.isLaserBlanked();
            snap.maxRgb = captured ? metrics.maxRgb : 0;
            snap.linearAplPct = captured ? metrics.linearAplPct : 0.0;
            snap.p90Pct = captured ? metrics.p90LumaPct : 0.0;
            snap.p95Pct = captured ? metrics.p95LumaPct : 0.0;
            snap.p995Pct = captured ? metrics.p995LumaPct : 0.0;
            snap.p95PeakRgbPct = captured ? metrics.p95PeakRgbPct : 0.0;
            snap.p995PeakRgbPct = captured ? metrics.p995PeakRgbPct : 0.0;
            snap.nearBlackDetailFrac = captured ? metrics.nearBlackDetailFrac : 0.0;
            snap.varianceAntiPumpFactor = jointRes != null ? jointRes.varianceAntiPumpFactor : 0.0;
            snap.fastCutActive = jointRes != null && jointRes.fastCutActive;
            snap.bypassActive = bypassNow;
            snap.staticUiHold = jointRes != null && jointRes.staticUiHold;
            if (captured) {
                System.arraycopy(metrics.lumaHist64, 0, snap.lumaHist64, 0, FrameMetrics.HIST_BINS);
                System.arraycopy(metrics.peakRgbHist64, 0, snap.peakRgbHist64, 0, FrameMetrics.HIST_BINS);
            }
            snap.loopLatencyMs = tickElapsedNs / 1_000_000f;
            snap.timestampMs = nowMs;
            TELEMETRY.set(snap);
            if (overlay != null) {
                overlay.updateTelemetry(snap);
            }

            tickCount++;
            long elapsedMs = tickElapsedNs / 1_000_000L;
            long sleepMs = Math.max(8L, TICK_MS - elapsedMs);
            try {
                Thread.sleep(sleepMs);
            } catch (InterruptedException ignored) {
                break;
            }
        }
    }

    private int checkAndSuppressNativeDble(boolean shouldBlock, long nowMs) {
        if (!bridge.isDisplayReady()) return -1;
        int curType = bridge.getDynamicBlackType();
        if (shouldBlock && (curType == XgimiHardwareBridge.DBLE_TYPE_ON
                || curType == XgimiHardwareBridge.DBLE_TYPE_PAUSE)) {
            if (lastDbleSuppressAttemptMs < 0L || (nowMs - lastDbleSuppressAttemptMs) >= 1000L) {
                lastDbleSuppressAttemptMs = nowMs;
                if (bridge.setDynamicBlackType(XgimiHardwareBridge.DBLE_TYPE_OFF)) {
                    dbleSuppressCount++;
                    curType = bridge.getDynamicBlackType();
                    // Re-assert exact engine laser level on next commit in case DBLE-off touched DAC
                    lastAppliedLaser = -1;
                }
            }
        }
        return curType;
    }

    private int readUserCeilingLaser() {
        int maxL = bridge.getMaxLaser();
        int[] info = bridge.readUserLumens1000();
        if (info != null && info[2] >= 1 && info[2] <= 10) {
            int ceiling = info[2] * 100;
            return Math.min(info[1] >= 100 ? info[1] : maxL, ceiling);
        }
        return maxL;
    }

    private void commitLaserIfChanged(int targetLaser) {
        if (targetLaser < HW_MIN_LASER) return;
        if (targetLaser != lastAppliedLaser) {
            if (bridge.setLaserLevel(targetLaser)) {
                lastAppliedLaser = targetLaser;
            }
        }
    }

    private static double computeTrimBlend(int laserLevel) {
        if (laserLevel <= 0 || laserLevel >= 250) return 0.0;
        if (laserLevel <= 30) return 1.0;
        if (laserLevel <= 100) return 1.0 - 0.35 * ((laserLevel - 30.0) / 70.0);
        return 0.65 * ((250.0 - laserLevel) / 150.0);
    }

    private void commitLutIfChanged(char[] lut, int targetLaser, boolean skipTrim, ConfigStore.Settings cfg) {
        if (lut == null || lut.length != 256) return;
        double blend = skipTrim ? 0.0 : computeTrimBlend(targetLaser);
        int blendQ = (int) Math.round(blend * 100.0);
        int trimHash = skipTrim ? 0 : (cfg.lowLaserRedTrimPct * 31000
                + cfg.lowLaserGreenTrimPct * 1000
                + cfg.lowLaserBlueTrimPct * 31
                + cfg.rgbTrimMode * 7
                + blendQ);

        if (lastAppliedLut == null || !Arrays.equals(lastAppliedLut, lut) || trimHash != lastAppliedTrimHash) {
            boolean sent;
            if (skipTrim || blend < 0.005 || (cfg.lowLaserRedTrimPct == 0
                    && cfg.lowLaserGreenTrimPct == 0 && cfg.lowLaserBlueTrimPct == 0)) {
                sent = bridge.setGammaLut256(lut);
            } else {
                char[] rLut = applyChannelTrim(lut, cfg.lowLaserRedTrimPct * blend / 100.0, cfg.rgbTrimMode);
                char[] gLut = applyChannelTrim(lut, cfg.lowLaserGreenTrimPct * blend / 100.0, cfg.rgbTrimMode);
                char[] bLut = applyChannelTrim(lut, cfg.lowLaserBlueTrimPct * blend / 100.0, cfg.rgbTrimMode);
                sent = bridge.setGammaLut256Rgb(rLut, gLut, bLut);
            }
            if (sent) {
                lastAppliedLut = Arrays.copyOf(lut, 256);
                lastAppliedTrimHash = trimHash;
            }
        }
    }

    private static char[] applyChannelTrim(char[] src, double adj, int trimMode) {
        if (Math.abs(adj) < 0.0005) return src;
        char[] out = new char[256];
        out[0] = 0;
        boolean shadowBias = (trimMode == ConfigStore.TRIM_MODE_SHADOW_BIAS);
        for (int i = 1; i < 256; i++) {
            double w = shadowBias ? (0.35 + 0.65 * (1.0 - (i / 255.0))) : 1.0;
            double scale = 1.0 + adj * w;
            int q = (int) Math.round(src[i] * scale);
            if (q < out[i - 1]) q = out[i - 1];
            if (q > 4095) q = 4095;
            out[i] = (char) q;
        }
        return out;
    }

    private void restoreHardwareBaseline() {
        try {
            if (bridge == null) {
                bridge = new XgimiHardwareBridge();
                bridge.connect();
            }
            if (bridge.isDisplayReady()) {
                bridge.setLaserOutputEnabled(true);
                bridge.setLaserLevel(baselineCeilingLaser);
            }
            if (bridge.isLutReady() || bridge.isTvReady()) {
                bridge.restoreIdentityLutAndGamma(baselineGammaLevel);
            }
        } catch (Throwable t) {
            Log.w(TAG, "restoreHardwareBaseline err: " + t.getMessage());
        }
        lastAppliedLaser = -1;
        lastAppliedLut = null;
        lastAppliedTrimHash = -1;
    }

    private void openVssWithFallback() {
        closeCaptureQuietly();
        int[] points = { ConfigStore.CAPTURE_POINT_MON_OUT, ConfigStore.CAPTURE_POINT_MAIN };
        for (int pt : points) {
            VssLumaCapture cap = new VssLumaCapture(this, pt);
            try {
                cap.open();
                vssCapture = cap;
                return;
            } catch (Throwable t) {
                Log.w(TAG, "VSS open point " + pt + " failed: " + t.getMessage());
                vssCapture = cap; // keep error string visible
            }
        }
    }

    private void closeCaptureQuietly() {
        VssLumaCapture cap = vssCapture;
        if (cap != null) {
            cap.closeQuietly();
            if (!cap.isOpen()) {
                vssCapture = null;
            }
        }
    }

    private void ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "XGIMI Dynamic Engine", NotificationManager.IMPORTANCE_LOW);
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.createNotificationChannel(ch);
        }
    }

    private Notification buildNotification(String text) {
        Intent openIntent = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(
                this, 0, openIntent, PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = (Build.VERSION.SDK_INT >= 26)
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        return b.setContentTitle("XGIMI Dynamic Engine")
                .setContentText(text)
                .setSmallIcon(R.drawable.ic_launcher)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
    }
}
