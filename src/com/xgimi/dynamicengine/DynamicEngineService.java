package com.xgimi.dynamicengine;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Foreground control loop, paced by VSSCapture (~80 ms per frame on MT5877), coordinating:
 *  - Pre-LUT VSSCapture frame metrics (zero LUT feedback)
 *  - FftbEngine (Full-Frame Total Blackout with smoothstep fade & 1.5s failsafe)
 *  - JointLaserGammaEngine (phase-aligned laser write first, then 0.6ms 256-pt 12-bit LUT)
 *
 * Threads: DynEngineLoop captures and decides, DynEngineOutput (OutputPump) does every laser/LUT write
 * and fills in ramp steps between frames, DynEngineStatus polls signal and brightness state.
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

    private static final long TICK_STEADY_MS = 40L; // ~25 Hz cinema-matched cadence
    private static final long TICK_FADE_MS = 25L;   // 40 Hz smooth perceptual FFTB fading
    private static final int MAX_TRANSIENT_CAPTURE_FAILS = 3;
    private static final int HW_MIN_LASER = XgimiHardwareBridge.FINE_MIN_LASER;
    private static final int FFTB_ENTRY_FRAMES = 2; // Live ticks take ~60-140 ms while the laser moves, so 2 is enough to skip a flash
    private static final long SIGNAL_CONFIRM_MS = 120L;
    private static final int MAX_LOOP_FAILURES = 5;
    private static final long LOOP_HEALTHY_MS = 60_000L;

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
        public int hwIrisLevel = -1;
        public int dvTmaxSize = -1;
        public int dvTmaxGain = -1;
        public int dvPicMode = -1;

        public int ceilingLaser = 1000;
        public int appliedLaser = 1000;
        public double targetOpticalRatio = 1.0;
        public double intraSceneScatterNits = 0.0;
        public int[] hwCurrentRgb;

        public boolean lutCompActive;
        public double linearGain = 1.0;
        public double codeScale = 1.0;
        public int sdrLutMode = ConfigStore.SDR_LUT_KNEE_COMP;
        public int highlightKneePct = 75;
        public int kneeMode = ConfigStore.KNEE_MODE_ADAPTIVE;
        public int manualKneeInputPct = 50;
        public double effectiveKneeNorm = 0.75;
        public int measuredPeakNits = 170;
        public int[] lutSamples = new int[5]; // [0, 16, 64, 128, 255]
        public int[] lutCurve65 = DynamicLutSolver.sampleLutCurve65(null);
        public int[] lutLow16 = DynamicLutSolver.sampleLutLow16(null);
        public int[] baseLutCurve65 = DynamicLutSolver.sampleLutCurve65(null);
        public int[] baseLutLow16 = DynamicLutSolver.sampleLutLow16(null);
        public int lowEndLutLiftPct;
        public int toeMode = ConfigStore.TOE_MODE_CONSTANT;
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
        public boolean dissolveActive;
        public boolean bypassActive;
        public boolean staticUiHold;
        public int[] lumaHist64 = new int[FrameMetrics.HIST_BINS];
        public int[] peakRgbHist64 = new int[FrameMetrics.HIST_BINS];
        public final byte[] wfDensity = new byte[FrameMetrics.WF_COLS * FrameMetrics.WF_BINS];
        public final int[] wfPeakRgb64 = new int[FrameMetrics.WF_COLS];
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

    /** Notifies live overlay if RemoteHotkeyService unbinds so no dead A11y Context leaks. */
    public static void onAccessibilityUnbound() {
        DynamicEngineService inst = sInstance;
        if (inst != null && inst.overlay != null) {
            inst.overlay.onAccessibilityUnbound();
        }
    }

    private volatile boolean workerRunning;
    private volatile boolean bypassActive = false;
    private volatile Thread workerThread;

    private ConfigStore configStore;
    private volatile ConfigStore.Settings activeSettings;

    private volatile XgimiHardwareBridge bridge;
    private volatile OutputPump pump;
    private volatile StatusPoller poller;
    private VssLumaCapture vssCapture;
    private OverlayController overlay;
    private WebControlServer webServer;
    private ReleaseUpdater releaseUpdater;
    private NsdManager nsdManager;
    private NsdManager.RegistrationListener nsdListener;
    private volatile int activeSignalProfile = ConfigStore.PROFILE_SDR;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final JointLaserGammaEngine jointEngine = new JointLaserGammaEngine();
    private final FftbEngine fftbEngine = new FftbEngine();
    private final FrameMetrics metrics = new FrameMetrics();
    private final LoopStats stats = new LoopStats();
    private long lastLaserWriteNs = 0L;

    private volatile int baselineCeilingLaser = 1000;
    private int baselineGammaLevel = -1;
    private boolean baselineGammaWasHdr = false;
    private volatile int lastAppliedLaser = -1;
    private volatile int lastEngineLaser = -1; // Last level this engine really wrote; survives lastAppliedLaser resets
    private volatile boolean hasAppliedLut = false;
    private final char[] lastAppliedBaseLut = new char[256];
    private volatile int[] invAppliedLut256 = new int[256]; // Replaced, never modified, after publishing
    private final char[] trimRLut = new char[256];
    private final char[] trimGLut = new char[256];
    private final char[] trimBLut = new char[256];
    private int lastAppliedTrimHash = -1;
    private int lastResumeLaser = 200;
    private boolean laserGateNeedsOpenRetry = false;
    private int dbleSuppressCount = 0;
    private long lastDbleSuppressAttemptMs = -1L;
    private volatile long irisWriteGraceUntilMs = 0L;
    private volatile int lastObservedHwIris = -1;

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
        if (!workerRunning) {
            final boolean stockOn = bypass;
            new Thread(() -> {
                XgimiHardwareBridge b = new XgimiHardwareBridge();
                try {
                    b.connect();
                    if (b.isDisplayReady()) {
                        b.setDynamicBlackType(stockOn
                                ? XgimiHardwareBridge.DBLE_TYPE_ON
                                : XgimiHardwareBridge.DBLE_TYPE_OFF);
                    }
                    if (b.isTvReady()) {
                        boolean wantDtm = stockOn || configStore.load().hdr10UseNativeDtm;
                        b.setHdrDyToneEnabled(wantDtm);
                    }
                    TelemetrySnapshot prev = TELEMETRY.get();
                    TelemetrySnapshot next = new TelemetrySnapshot();
                    if (prev != null) {
                        next.isHdr = prev.isHdr;
                        next.ceilingLaser = prev.ceilingLaser;
                        next.appliedLaser = prev.appliedLaser;
                    }
                    next.serviceRunning = false;
                    next.bypassActive = stockOn;
                    next.fftbState = stockOn ? "STOCK" : "OFF";
                    next.nativeDbleType = b.isDisplayReady() ? b.getDynamicBlackType() : -1;
                    next.hdrDyTone = b.isTvReady() ? b.getHdrDyToneStatus() : -1;
                    next.timestampMs = SystemClock.elapsedRealtime();
                    TELEMETRY.set(next);
                } finally {
                    b.disconnect();
                }
            }, "DynEngineStockToggle").start();
        }
    }

    private void applyHardwareDolbyTmaxAsync(final int screenSizeInches, final int screenGainPct) {
        final int dvSize = ConfigStore.screenSizeToDolbySize(screenSizeInches);
        final int dvGain = ConfigStore.screenGainToDolbyGain(screenGainPct);
        Thread t = new Thread(() -> {
            XgimiHardwareBridge cur = bridge;
            if (cur != null && cur.isTvReady()) {
                cur.setDolbyVisionTmax(dvGain, dvSize);
                return;
            }
            XgimiHardwareBridge tmp = new XgimiHardwareBridge();
            try {
                tmp.connect();
                if (tmp.isTvReady()) {
                    tmp.setDolbyVisionTmax(dvGain, dvSize);
                }
            } finally {
                tmp.disconnect();
            }
        }, "DynEngineDvTmax");
        t.setDaemon(true);
        t.start();
    }

    private void applyHardwareHdrDtmAsync(final boolean enableDtm) {
        if (bypassActive) return;
        Thread t = new Thread(() -> {
            XgimiHardwareBridge cur = bridge;
            if (cur != null && cur.isTvReady()) {
                cur.setHdrDyToneEnabled(enableDtm);
                return;
            }
            XgimiHardwareBridge tmp = new XgimiHardwareBridge();
            try {
                tmp.connect();
                if (tmp.isTvReady()) {
                    tmp.setHdrDyToneEnabled(enableDtm);
                }
            } finally {
                tmp.disconnect();
            }
        }, "DynEngineHdrDtm");
        t.setDaemon(true);
        t.start();
    }

    private boolean setDolbyVisionPicModeAsync(final int mode) {
        if (mode < 0 || mode > 2) return false;
        Thread t = new Thread(() -> {
            XgimiHardwareBridge cur = bridge;
            if (cur != null && cur.isTvReady()) {
                cur.setDolbyVisionPicMode(mode);
                return;
            }
            XgimiHardwareBridge tmp = new XgimiHardwareBridge();
            try {
                tmp.connect();
                if (tmp.isTvReady()) {
                    tmp.setDolbyVisionPicMode(mode);
                }
            } finally {
                tmp.disconnect();
            }
        }, "DynEngineDvMode");
        t.setDaemon(true);
        t.start();
        return true;
    }

    private void applyHardwareIrisAsync(final int irisMode) {
        final int hwLevel = ConfigStore.irisModeToHardwareLevel(irisMode);
        irisWriteGraceUntilMs = SystemClock.elapsedRealtime() + 3000L;
        lastObservedHwIris = hwLevel;
        Thread t = new Thread(() -> {
            XgimiHardwareBridge cur = bridge;
            if (cur != null && cur.isTvReady()) {
                cur.setIrisLevel(hwLevel);
                int actual = cur.getIrisLevel();
                if (actual >= 0) lastObservedHwIris = actual;
                return;
            }
            XgimiHardwareBridge tmp = new XgimiHardwareBridge();
            try {
                tmp.connect();
                if (tmp.isTvReady()) {
                    tmp.setIrisLevel(hwLevel);
                    int actual = tmp.getIrisLevel();
                    if (actual >= 0) lastObservedHwIris = actual;
                    if (!workerRunning) {
                        TelemetrySnapshot prev = TELEMETRY.get();
                        TelemetrySnapshot next = new TelemetrySnapshot();
                        if (prev != null) {
                            next.isHdr = prev.isHdr;
                            next.ceilingLaser = prev.ceilingLaser;
                            next.appliedLaser = prev.appliedLaser;
                            next.bypassActive = prev.bypassActive;
                            next.fftbState = prev.fftbState;
                            next.nativeDbleType = prev.nativeDbleType;
                            next.hdrDyTone = prev.hdrDyTone;
                        }
                        next.serviceRunning = false;
                        next.hwIrisLevel = actual;
                        next.timestampMs = SystemClock.elapsedRealtime();
                        TELEMETRY.set(next);
                    }
                }
            } finally {
                tmp.disconnect();
            }
        }, "DynEngineIrisSet");
        t.setDaemon(true);
        t.start();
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
        public PresetBook getPresets() {
            return configStore.loadPresets();
        }

        @Override
        public void updatePresets(PresetBook book) {
            configStore.savePresets(book);
            CONFIG_REVISION++;
        }

        @Override
        public ProfilePresets getProfilePresets() {
            return configStore.loadProfilePresets();
        }

        @Override
        public void updateProfilePresets(ProfilePresets presets) {
            configStore.saveProfilePresets(presets);
            CONFIG_REVISION++;
        }

        @Override
        public ConfigStore.Settings getSettings() {
            ConfigStore.Settings cur = activeSettings;
            return cur != null ? cur : configStore.load();
        }

        @Override
        public void updateSettings(ConfigStore.Settings next) {
            ConfigStore.Settings prev = activeSettings;
            boolean irisChanged = (prev == null || prev.irisMode != next.irisMode);
            boolean dvScreenChanged = (prev == null
                    || prev.dvScreenSizeInches != next.dvScreenSizeInches
                    || prev.dvScreenGainPct != next.dvScreenGainPct);
            boolean dtmChanged = (prev == null || prev.hdr10UseNativeDtm != next.hdr10UseNativeDtm);
            int curProf = activeSignalProfile;
            if (irisChanged && prev != null
                    && prev.irisModeForProfile(curProf) == next.irisModeForProfile(curProf)) {
                next.setIrisModeForProfile(curProf, next.irisMode);
            }
            configStore.save(next);
            activeSettings = next;
            CONFIG_REVISION++;
            if (irisChanged) {
                applyHardwareIrisAsync(next.irisMode);
            }
            if (dvScreenChanged) {
                applyHardwareDolbyTmaxAsync(next.dvScreenSizeInches, next.dvScreenGainPct);
            }
            if (dtmChanged && !bypassActive) {
                applyHardwareHdrDtmAsync(next.hdr10UseNativeDtm);
            }
            mainHandler.post(() -> applyConfigState(next));
        }

        @Override
        public boolean setDolbyVisionPicMode(int mode) {
            return setDolbyVisionPicModeAsync(mode);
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

        @Override
        public String checkUpdatesJson(boolean forceRefresh) {
            return releaseUpdater != null ? releaseUpdater.checkUpdatesJson(forceRefresh) : ReleaseUpdater.emptyStatusJson("1.11.0");
        }

        @Override
        public String startUpdateActionJson(String action, String tag) {
            return releaseUpdater != null ? releaseUpdater.handleActionJson(action, tag) : "{\"error\":\"Updates unavailable\"}";
        }

        @Override
        public String getUpdateStateJson() {
            return releaseUpdater != null ? releaseUpdater.getStateJson() : ReleaseUpdater.emptyStatusJson("1.11.0");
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
        String verName = "1.11.0";
        try {
            verName = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Throwable ignored) {}
        releaseUpdater = new ReleaseUpdater(this, verName);
        ensureNotificationChannel();
        overlay = new OverlayController(this, configStore, new OverlayController.Callback() {
            @Override
            public void onConfigChanged() {
                ConfigStore.Settings prev = activeSettings;
                ConfigStore.Settings next = configStore.load();
                int curProf = activeSignalProfile;
                if (prev != null && prev.irisMode != next.irisMode
                        && prev.irisModeForProfile(curProf) == next.irisModeForProfile(curProf)) {
                    next.setIrisModeForProfile(curProf, next.irisMode);
                    configStore.save(next);
                }
                CONFIG_REVISION++;
                if (prev != null && prev.irisMode != next.irisMode) {
                    applyHardwareIrisAsync(next.irisMode);
                }
                if (prev != null && (prev.dvScreenSizeInches != next.dvScreenSizeInches
                        || prev.dvScreenGainPct != next.dvScreenGainPct)) {
                    applyHardwareDolbyTmaxAsync(next.dvScreenSizeInches, next.dvScreenGainPct);
                }
                if (prev != null && prev.hdr10UseNativeDtm != next.hdr10UseNativeDtm && !bypassActive) {
                    applyHardwareHdrDtmAsync(next.hdr10UseNativeDtm);
                }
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
                    registerNsdLocked(webServer.getPort());
                    Log.i(TAG, "WebControlServer started on port " + webServer.getPort());
                } catch (Throwable t) {
                    Log.w(TAG, "Failed to start WebControlServer: " + t.getMessage());
                    webServer = null;
                }
            }
        } else if (webServer != null) {
            unregisterNsdLocked();
            webServer.stop();
            webServer = null;
            Log.i(TAG, "WebControlServer stopped");
        }
    }

    private void registerNsdLocked(int port) {
        unregisterNsdLocked();
        try {
            NsdManager mgr = (NsdManager) getSystemService(Context.NSD_SERVICE);
            if (mgr == null) return;
            NsdServiceInfo info = new NsdServiceInfo();
            info.setServiceName("XGIMI Titan Noir Dynamic Engine");
            info.setServiceType("_xgimi-dyn._tcp.");
            info.setPort(port);
            NsdManager.RegistrationListener listener = new NsdManager.RegistrationListener() {
                @Override public void onServiceRegistered(NsdServiceInfo s) {}
                @Override public void onRegistrationFailed(NsdServiceInfo s, int err) {}
                @Override public void onServiceUnregistered(NsdServiceInfo s) {}
                @Override public void onUnregistrationFailed(NsdServiceInfo s, int err) {}
            };
            mgr.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener);
            nsdManager = mgr;
            nsdListener = listener;
        } catch (Throwable ignored) {}
    }

    private void unregisterNsdLocked() {
        NsdManager mgr = nsdManager;
        NsdManager.RegistrationListener l = nsdListener;
        nsdManager = null;
        nsdListener = null;
        if (mgr != null && l != null) {
            try { mgr.unregisterService(l); } catch (Throwable ignored) {}
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = (intent != null) ? intent.getAction() : null;
        ConfigStore.Settings prevStart = activeSettings;
        ConfigStore.Settings loadedStart = configStore.load();
        activeSettings = loadedStart;
        if (prevStart != null && prevStart.irisMode != loadedStart.irisMode) {
            int curProf = activeSignalProfile;
            if (prevStart.irisModeForProfile(curProf) == loadedStart.irisModeForProfile(curProf)) {
                loadedStart.setIrisModeForProfile(curProf, loadedStart.irisMode);
                configStore.save(loadedStart);
            }
            applyHardwareIrisAsync(loadedStart.irisMode);
        }
        if (prevStart != null && prevStart.hdr10UseNativeDtm != loadedStart.hdr10UseNativeDtm && !bypassActive) {
            applyHardwareHdrDtmAsync(loadedStart.hdr10UseNativeDtm);
        }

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
        unregisterNsdLocked();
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

    /** Timing diagnostics only (no PIN or network details). Optional argument: reset. */
    @Override
    protected void dump(java.io.FileDescriptor fd, java.io.PrintWriter writer, String[] args) {
        if (args != null && args.length > 0 && "reset".equals(args[0])) {
            stats.reset();
            writer.println("XgimiDynTiming reset");
            return;
        }
        TelemetrySnapshot t = TELEMETRY.get();
        writer.println("XgimiDynState running=" + t.serviceRunning + " hdr=" + t.isHdr
                + " laser=" + t.appliedLaser + "/" + t.ceilingLaser + " fftb=" + t.fftbState
                + " vss=" + t.vssBackend + " error=" + t.lastError);
        writer.print(stats.format());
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
        stopIoThreads(); // After this nothing else can write, so the restore below is final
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

    private void stopIoThreads() {
        StatusPoller sp = poller;
        if (sp != null) sp.close();
        OutputPump op = pump;
        if (op != null) op.close();
    }

    private void setInverseLut(char[] lut) {
        int[] inv = new int[256];
        DynamicLutSolver.buildInverseLut256(lut, inv);
        invAppliedLut256 = inv;
    }

    /** One round of slow status reads. */
    private static final class Status {
        int hdrState;
        int[] lumens;       // null when skipped or unreadable
        int lumensMode;
        int appliedBefore;  // Engine level just before and after the lumens read, since a ramp may be running
        int appliedAfter;
        int hdrType;
        int pictureMode;
        int hdrDyTone;
        int dbleType;
        int hwIrisLevel = -1;
        int dvTmaxSize = -1;
        int dvTmaxGain = -1;
        int dvPicMode = -1;
        int[] hwRgb;

        int laserDelta() {
            return Math.min(Math.abs(lumens[0] - appliedBefore), Math.abs(lumens[0] - appliedAfter));
        }
    }

    private final class StatusPoller extends Thread {
        final AtomicReference<Status> latest = new AtomicReference<>();
        volatile boolean rampActive;
        private final XgimiHardwareBridge hw;
        private volatile boolean closed;
        private boolean fast;

        StatusPoller(XgimiHardwareBridge hw) {
            super("DynEngineStatus");
            this.hw = hw;
        }

        synchronized void setFast(boolean on) {
            if (fast != on) {
                fast = on;
                notifyAll();
            }
        }

        synchronized void close() {
            closed = true;
            notifyAll();
        }

        @Override
        public void run() {
            long lastLumensMs = 0L;
            while (!closed) {
                long t0 = System.nanoTime();
                long nowMs = SystemClock.elapsedRealtime();
                try {
                    Status s = new Status();
                    s.hdrState = hw.readHdrState();
                    // The lumens read shares a lock with laser writes, so do it less often during ramps
                    if (!rampActive || nowMs - lastLumensMs >= 2000L) {
                        lastLumensMs = nowMs;
                        s.appliedBefore = lastAppliedLaser;
                        s.lumens = hw.refreshDisplayBounds();
                        s.appliedAfter = lastAppliedLaser;
                    }
                    s.lumensMode = hw.getRawDlpLumensMode();
                    s.hdrType = hw.getHdrType();
                    s.pictureMode = hw.getPictureMode();
                    s.hdrDyTone = hw.getHdrDyToneStatus();
                    s.dbleType = hw.getDynamicBlackType();
                    s.hwIrisLevel = hw.getIrisLevel();
                    s.dvTmaxSize = hw.getDolbyVisionTmaxSize();
                    s.dvTmaxGain = hw.getDolbyVisionTmaxGain();
                    s.dvPicMode = hw.getDolbyVisionPicMode();
                    s.hwRgb = hw.getCurHwCurrentRgb();
                    if (!closed) latest.set(s);
                } catch (Throwable t) {
                    Log.w(TAG, "Status poll failed: " + t);
                }
                stats.recordNs(LoopStats.STATUS_POLL, t0, System.nanoTime());
                synchronized (this) {
                    if (closed) return;
                    try {
                        wait(fast ? SIGNAL_CONFIRM_MS : 500L);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            }
        }
    }

    private boolean isCurrentWorker() {
        return workerRunning && Thread.currentThread() == workerThread;
    }

    /** Runs the loop; on an unexpected error, restores laser + LUT first, then retries a few times. */
    private void runControlLoop() {
        int failures = 0;
        while (isCurrentWorker()) {
            long startedMs = SystemClock.elapsedRealtime();
            try {
                try {
                    runControlLoopBody();
                } finally {
                    stopIoThreads();
                }
                return;
            } catch (Throwable t) {
                Log.e(TAG, "Control loop error; restoring laser and LUT", t);
                if (!isCurrentWorker()) return; // stopLoopAndRestore() is already restoring hardware
                restoreHardwareBaseline();
                closeCaptureQuietly();
                TelemetrySnapshot snap = new TelemetrySnapshot();
                snap.lastError = "Engine error: " + t;
                snap.timestampMs = SystemClock.elapsedRealtime();
                TELEMETRY.set(snap);
                if (snap.timestampMs - startedMs >= LOOP_HEALTHY_MS) failures = 0;
                if (++failures >= MAX_LOOP_FAILURES) {
                    Log.e(TAG, "Control loop failed " + failures + " times; leaving factory output until toggled");
                    return;
                }
                try { Thread.sleep(1000L * failures); } catch (InterruptedException ie) { return; }
            }
        }
    }

    private void runControlLoopBody() {
        bridge = new XgimiHardwareBridge();
        bridge.connect();

        int trackedLumensMode = -1;
        int trackedSysLvl = -1;

        if (bridge.isDisplayReady()) {
            // Ensure laser output is awake if recovered from blanked state
            if (bridge.getScreenOnOffState() == 0) {
                ensureLaserGateOpen();
            }
            int[] initInfo = bridge.refreshDisplayBounds();
            trackedLumensMode = bridge.getRawDlpLumensMode();
            trackedSysLvl = (initInfo != null) ? initInfo[2] : -1;
            baselineCeilingLaser = resolveStartupCeilingLaser(initInfo, trackedLumensMode, trackedSysLvl);
            configStore.markHardwareSessionActive(baselineCeilingLaser, trackedLumensMode, trackedSysLvl);
        }

        boolean prevHdr = bridge.isTvReady() && bridge.isPlayingHdr();
        SignalState signal = new SignalState(prevHdr);
        if (bridge.isTvReady()) {
            baselineGammaLevel = bridge.getTvGammaLevel();
            baselineGammaWasHdr = prevHdr;
        } else {
            baselineGammaLevel = -1;
        }

        lastAppliedLaser = -1;
        lastEngineLaser = -1;
        hasAppliedLut = false;
        lastAppliedTrimHash = -1;
        laserGateNeedsOpenRetry = false;
        setInverseLut(null);
        dbleSuppressCount = 0;
        lastDbleSuppressAttemptMs = -1L;
        lastResumeLaser = Math.min(baselineCeilingLaser, Math.max(HW_MIN_LASER, baselineCeilingLaser / 3));
        jointEngine.reset();
        fftbEngine.reset();

        ConfigStore.Settings initCfg = activeSettings;
        boolean prevBypass = bypassActive;
        int hdrDyTone = bridge.isTvReady() ? bridge.getHdrDyToneStatus() : -1;
        int nativeDbleType;
        if (prevBypass) {
            if (bridge.isDisplayReady()) {
                ensureLaserGateOpen();
                bridge.setLaserLevel(baselineCeilingLaser);
                bridge.setDynamicBlackType(XgimiHardwareBridge.DBLE_TYPE_ON);
            }
            if (bridge.isLutReady()) {
                bridge.restoreIdentityLutOnly();
            }
            if (bridge.isTvReady()) {
                bridge.setHdrDyToneEnabled(true);
                hdrDyTone = bridge.getHdrDyToneStatus();
            }
            nativeDbleType = bridge.isDisplayReady() ? bridge.getDynamicBlackType() : -1;
        } else {
            nativeDbleType = checkAndSuppressNativeDble(
                    initCfg == null || initCfg.blockNativeDble,
                    SystemClock.elapsedRealtime());
            boolean wantDtm = initCfg != null && initCfg.hdr10UseNativeDtm;
            if (bridge.isTvReady() && (hdrDyTone > 0) != wantDtm) {
                bridge.setHdrDyToneEnabled(wantDtm);
                hdrDyTone = bridge.getHdrDyToneStatus();
            }
        }

        int hdrType = bridge.isTvReady() ? bridge.getHdrType() : 0;
        int prevProfile = ConfigStore.profileForSignal(prevHdr, hdrType);
        activeSignalProfile = prevProfile;
        int picMode = bridge.isTvReady() ? bridge.getPictureMode() : -1;
        int hwIris = bridge.isTvReady() ? bridge.getIrisLevel() : -1;
        int dvTmaxSize = bridge.isTvReady() ? bridge.getDolbyVisionTmaxSize() : -1;
        int dvTmaxGain = bridge.isTvReady() ? bridge.getDolbyVisionTmaxGain() : -1;
        int dvPicMode = bridge.isTvReady() ? bridge.getDolbyVisionPicMode() : -1;
        if (bridge.isTvReady() && initCfg != null) {
            int targetDvSize = ConfigStore.screenSizeToDolbySize(initCfg.dvScreenSizeInches);
            int targetDvGain = ConfigStore.screenGainToDolbyGain(initCfg.dvScreenGainPct);
            if (dvTmaxSize != targetDvSize || dvTmaxGain != targetDvGain) {
                bridge.setDolbyVisionTmax(targetDvGain, targetDvSize);
                dvTmaxSize = bridge.getDolbyVisionTmaxSize();
                dvTmaxGain = bridge.getDolbyVisionTmaxGain();
            }
        }
        int[] cachedHwRgb = bridge.getCurHwCurrentRgb();
        if (hwIris >= 0) {
            lastObservedHwIris = hwIris;
            int hwMode = ConfigStore.hardwareLevelToIrisMode(hwIris);
            ConfigStore.Settings curStart = activeSettings;
            if (hwMode >= 0 && curStart != null && curStart.irisMode != hwMode
                    && SystemClock.elapsedRealtime() >= irisWriteGraceUntilMs) {
                ConfigStore.Settings synced = curStart.copy();
                synced.applyIrisPreset(hwMode);
                ConfigStore.applyScreenBaselineBoth(synced, false);
                configStore.save(synced);
                activeSettings = synced;
                CONFIG_REVISION++;
            }
        }

        final StatusPoller status = new StatusPoller(bridge);
        final OutputPump output = new OutputPump(this::writeFrame, this::interpolateFrame);
        poller = status;
        pump = output;
        if (!isCurrentWorker()) return;
        status.start();
        output.start();

        long lastReconnectMs = 0L;
        long lastVssRetryMs = 0L;
        int consecutiveCaptureFailures = 0;
        int externalOverrideStreak = 0;
        boolean activeRamp = false;

        long lastSeenConfigRev = CONFIG_REVISION;
        long prevTickStartNs = 0L;
        while (isCurrentWorker()) {
            long tickStartNs = System.nanoTime();
            if (prevTickStartNs != 0L) stats.recordNs(LoopStats.TICK_PERIOD, prevTickStartNs, tickStartNs);
            prevTickStartNs = tickStartNs;
            long nowMs = SystemClock.elapsedRealtime();
            ConfigStore.Settings cfg = activeSettings;
            if (!cfg.enabled) break;
            long curConfigRev = CONFIG_REVISION;
            if (curConfigRev != lastSeenConfigRev) {
                lastSeenConfigRev = curConfigRev;
                jointEngine.releaseStaticHold();
            }

            output.throwIfFailed();

            if ((!bridge.isDisplayReady() || !bridge.isLutReady()) && nowMs - lastReconnectMs >= 500L) {
                lastReconnectMs = nowMs;
                bridge.connect();
            }

            // Results of the status thread (~500 ms, faster while a signal switch is being confirmed)
            final Status st = status.latest.getAndSet(null);
            if (st != null) {
                boolean nowHdr = signal.update(st.hdrState);
                status.setFast(signal.isPending());
                if (nowHdr != prevHdr) {
                    // Signal mode changed (SDR <-> HDR10): pure RAM-only identity LUT reset (never touch NVRAM gamma)
                    final boolean openGate = fftbEngine.isLaserBlanked() || laserGateNeedsOpenRetry;
                    final boolean keepStock = bypassActive;
                    fftbEngine.reset();
                    output.runExclusive(() -> {
                        if (openGate) ensureLaserGateOpen();
                        jointEngine.reset();
                        if (keepStock) {
                            if (bridge.isDisplayReady()) {
                                bridge.setDynamicBlackType(XgimiHardwareBridge.DBLE_TYPE_ON);
                            }
                            if (bridge.isTvReady()) {
                                bridge.setHdrDyToneEnabled(true);
                            }
                        } else {
                            bridge.restoreIdentityLutOnly();
                            boolean wantDtm = cfg.hdr10UseNativeDtm;
                            if (bridge.isTvReady() && (bridge.getHdrDyToneStatus() > 0) != wantDtm) {
                                bridge.setHdrDyToneEnabled(wantDtm);
                            }
                        }
                        lastAppliedLaser = -1;
                        hasAppliedLut = false;
                        lastAppliedTrimHash = -1;
                        setInverseLut(null);
                    });
                    try { Thread.sleep(150L); } catch (InterruptedException ignored) { break; }
                    if (bridge.isDisplayReady()) {
                        int[] hdrInfo = bridge.refreshDisplayBounds();
                        int switchedMode = bridge.getRawDlpLumensMode();
                        if (!keepStock) {
                            baselineCeilingLaser = SignalState.ceilingAfterSwitch(
                                    hdrInfo, bridge.getMaxLaser(), switchedMode,
                                    trackedLumensMode, trackedSysLvl, lastEngineLaser, baselineCeilingLaser);
                        }
                        trackedLumensMode = switchedMode;
                        if (hdrInfo != null) trackedSysLvl = hdrInfo[2];
                        configStore.markHardwareSessionActive(
                                baselineCeilingLaser, trackedLumensMode, trackedSysLvl);
                    }
                    if (bridge.isTvReady()) {
                        baselineGammaLevel = bridge.getTvGammaLevel();
                        baselineGammaWasHdr = nowHdr;
                        hdrDyTone = bridge.getHdrDyToneStatus();
                    }
                    externalOverrideStreak = 0;
                    prevHdr = nowHdr;
                } else if (!bypassActive && st.lumens != null) {
                    // Track user brightness / Eco mode / Eye-Protection changes dynamically
                    if (fftbEngine.isOwningLaser()) {
                        externalOverrideStreak = 0;
                    }
                    if (st.lumens[0] >= 100) {
                        boolean known = st.appliedBefore > 0 && st.appliedAfter > 0;
                        boolean modeOrSliderChanged = (st.lumensMode != trackedLumensMode)
                                || (st.lumens[2] != trackedSysLvl);
                        boolean externalDelta = !fftbEngine.isOwningLaser() && known && st.laserDelta() >= 40;
                        externalOverrideStreak = externalDelta ? externalOverrideStreak + 1 : 0;
                        if (modeOrSliderChanged || externalOverrideStreak >= 2) {
                            trackedLumensMode = st.lumensMode;
                            trackedSysLvl = st.lumens[2];
                            if (modeOrSliderChanged
                                    && st.lumens[2] >= 1 && st.lumens[2] <= 10
                                    && known && st.laserDelta() < 40) {
                                baselineCeilingLaser = Math.min(bridge.getMaxLaser(), st.lumens[2] * 100);
                            } else {
                                baselineCeilingLaser = resolveCleanCeilingLaser(st.lumens);
                            }
                            output.runExclusive(() -> lastAppliedLaser = -1);
                            externalOverrideStreak = 0;
                            configStore.markHardwareSessionActive(
                                    baselineCeilingLaser, trackedLumensMode, trackedSysLvl);
                        }
                    }
                }
                hdrType = st.hdrType;
                picMode = st.pictureMode;
                hdrDyTone = st.hdrDyTone;
                cachedHwRgb = st.hwRgb;
                nativeDbleType = st.dbleType;
                int curProfile = ConfigStore.profileForSignal(prevHdr, hdrType);
                activeSignalProfile = curProfile;
                if (curProfile != prevProfile) {
                    prevProfile = curProfile;
                    if (!bypassActive && cfg.autoIrisPerFormat) {
                        int wantedIris = cfg.irisModeForProfile(curProfile);
                        if (wantedIris != cfg.irisMode) {
                            ConfigStore.Settings synced = cfg.copy();
                            synced.applyIrisPreset(wantedIris);
                            ConfigStore.applyScreenBaselineBoth(synced, false);
                            configStore.save(synced);
                            activeSettings = synced;
                            CONFIG_REVISION++;
                            applyHardwareIrisAsync(wantedIris);
                        }
                    }
                }
                if (st.dvTmaxSize >= 0) dvTmaxSize = st.dvTmaxSize;
                if (st.dvTmaxGain >= 0) dvTmaxGain = st.dvTmaxGain;
                if (st.dvPicMode >= 0) dvPicMode = st.dvPicMode;
                if (st.hwIrisLevel >= 0) {
                    hwIris = st.hwIrisLevel;
                    if (hwIris != lastObservedHwIris && nowMs >= irisWriteGraceUntilMs) {
                        lastObservedHwIris = hwIris;
                        int hwMode = ConfigStore.hardwareLevelToIrisMode(hwIris);
                        if (hwMode >= 0 && hwMode != cfg.irisMode) {
                            ConfigStore.Settings synced = cfg.copy();
                            synced.applyIrisPreset(hwMode);
                            synced.setIrisModeForProfile(curProfile, hwMode);
                            ConfigStore.applyScreenBaselineBoth(synced, false);
                            configStore.save(synced);
                            activeSettings = synced;
                            CONFIG_REVISION++;
                        }
                    }
                }
                if (!bypassActive && cfg.blockNativeDble && isNativeDbleActive(st.dbleType)) {
                    final int[] dble = { st.dbleType };
                    final long dbleNowMs = nowMs;
                    output.runExclusive(() -> dble[0] = checkAndSuppressNativeDble(true, dbleNowMs));
                    nativeDbleType = dble[0];
                }
            }
            // Ensure VSSCapture is open (prefer MON_OUT=1, fallback to MAIN=0)
            if ((vssCapture == null || !vssCapture.isOpen()) && (nowMs - lastVssRetryMs >= 2000L)) {
                lastVssRetryMs = nowMs;
                openVssWithFallback();
            }

            if (laserGateNeedsOpenRetry && !fftbEngine.isLaserBlanked()) {
                ensureLaserGateOpen();
            }

            boolean captured = false;
            boolean bypassNow = bypassActive;
            boolean fftbAllowed = cfg.fftbEnabled && !bypassNow && (overlay == null || !overlay.isPanelVisible());
            if (vssCapture != null && vssCapture.isOpen()) {
                int sens = cfg.fftbSensitivity;
                int hudSkipPx = (overlay != null) ? overlay.getHudExcludePx() : 0;
                int activeProfileForCapture = ConfigStore.profileForSignal(prevHdr, hdrType);
                int effPeakNits = Math.max(ConfigStore.PEAK_NITS_MIN, Math.round(cfg.measuredPeakNits(activeProfileForCapture) * (baselineCeilingLaser / 1000.0f)));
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
                        effPeakNits,
                        vssCapture.isPreLutPoint() ? null : invAppliedLut256
                );
                if (captured) {
                    stats.record(LoopStats.CAPTURE, metrics.captureMs);
                    stats.record(LoopStats.ANALYZE, metrics.analyzeMs);
                    consecutiveCaptureFailures = 0;
                } else {
                    consecutiveCaptureFailures++;
                    if (consecutiveCaptureFailures >= MAX_TRANSIENT_CAPTURE_FAILS) {
                        closeCaptureQuietly();
                    }
                }
            } else {
                metrics.reset();
                consecutiveCaptureFailures = MAX_TRANSIENT_CAPTURE_FAILS;
            }

            // The capture above blocks for several frames, so timing decisions use the time it finished
            nowMs = SystemClock.elapsedRealtime();
            final char[] idLutRef = DynamicLutSolver.sharedIdentityLut();

            // Fail-safe wake if frames went stale while blanked or capture dropped out
            if (fftbAllowed) {
                int failAction = fftbEngine.checkStaleFailsafe(nowMs);
                if (failAction != FftbEngine.ACTION_KEEP
                        || (!captured && consecutiveCaptureFailures >= MAX_TRANSIENT_CAPTURE_FAILS
                                && fftbEngine.isOwningLaser())) {
                    boolean wasBlanked = (failAction == FftbEngine.ACTION_OPEN_LASER)
                            || fftbEngine.isLaserBlanked();
                    fftbEngine.reset();
                    output.runExclusive(() -> {
                        commitLutAndLaserOrdered(idLutRef, baselineCeilingLaser, true, cfg);
                        if (wasBlanked || laserGateNeedsOpenRetry) {
                            ensureLaserGateOpen();
                        }
                        jointEngine.reset();
                    });
                }
            } else if (fftbEngine.isOwningLaser()) {
                if (fftbEngine.isLaserBlanked() || laserGateNeedsOpenRetry) {
                    ensureLaserGateOpen();
                }
                fftbEngine.reset();
            }

            JointLaserGammaEngine.StepResult jointRes = null;
            if (!bypassNow) {
                if (captured) {
                    jointRes = jointEngine.step(metrics, nowMs, prevHdr, hdrType, baselineCeilingLaser, cfg);
                    if (jointRes.targetLaser > HW_MIN_LASER) {
                        lastResumeLaser = jointRes.targetLaser;
                    }
                } else if (consecutiveCaptureFailures >= MAX_TRANSIENT_CAPTURE_FAILS) {
                    // Smoothly recover laser & LUT to 1.0 baseline when VSS is blocked (e.g. DRM/HDCP)
                    jointRes = jointEngine.step(null, nowMs, prevHdr, hdrType, baselineCeilingLaser, cfg);
                }
            }

            // Evaluate FFTB first if enabled (suppressed on bypass or static UI hold)
            boolean fftbTookOwnership = false;
            boolean allowFftbThisTick = fftbAllowed && (fftbEngine.isOwningLaser() || jointRes == null || !jointRes.staticUiHold);
            int outLaser = (lastAppliedLaser > 0) ? lastAppliedLaser : baselineCeilingLaser;
            char[] outLut = hasAppliedLut ? lastAppliedBaseLut : idLutRef;
            double outGain = (jointRes != null) ? jointRes.lutResult.linearGain : 1.0;
            double outRatio = (jointRes != null) ? jointRes.appliedOpticalRatio : 1.0;

            // Transition cleanly between App mode (DBLE+DTM OFF) and Stock mode (DBLE+DTM ON)
            if (bypassNow && !prevBypass) {
                fftbEngine.reset();
                output.runExclusive(() -> {
                    commitLutAndLaserOrdered(idLutRef, baselineCeilingLaser, true, cfg);
                    ensureLaserGateOpen();
                    if (bridge.isDisplayReady()) {
                        bridge.setDynamicBlackType(XgimiHardwareBridge.DBLE_TYPE_ON);
                    }
                    if (bridge.isTvReady()) {
                        bridge.setHdrDyToneEnabled(true);
                    }
                    lastAppliedLaser = -1;
                    hasAppliedLut = false;
                    lastAppliedTrimHash = -1;
                    setInverseLut(null);
                });
                nativeDbleType = bridge.isDisplayReady() ? bridge.getDynamicBlackType() : -1;
                hdrDyTone = bridge.isTvReady() ? bridge.getHdrDyToneStatus() : -1;
                prevBypass = true;
            } else if (!bypassNow && prevBypass) {
                output.runExclusive(() -> {
                    if (bridge.isDisplayReady()) {
                        bridge.setDynamicBlackType(XgimiHardwareBridge.DBLE_TYPE_OFF);
                    }
                    if (bridge.isTvReady()) {
                        bridge.setHdrDyToneEnabled(cfg.hdr10UseNativeDtm);
                    }
                    jointEngine.reset();
                    fftbEngine.reset();
                    lastAppliedLaser = -1;
                    hasAppliedLut = false;
                    lastAppliedTrimHash = -1;
                    setInverseLut(null);
                });
                nativeDbleType = bridge.isDisplayReady() ? bridge.getDynamicBlackType() : -1;
                hdrDyTone = bridge.isTvReady() ? bridge.getHdrDyToneStatus() : -1;
                prevBypass = false;
            }

            if (bypassNow) {
                // Leave laser and LUT untouched so native DBLE + Dynamic Tone Mapping run freely.
                outLaser = baselineCeilingLaser;
                outLut = idLutRef;
                outGain = 1.0;
                outRatio = 1.0;
            } else if (allowFftbThisTick && captured) {
                int curLaserForFade = (lastAppliedLaser > 0) ? lastAppliedLaser : baselineCeilingLaser;
                int resumeTarget = (jointRes != null) ? jointRes.targetLaser : lastResumeLaser;
                FftbEngine.Step fStep = fftbEngine.evaluateWithFade(
                        metrics,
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
                    output.runExclusive(() -> {
                        commitLutAndLaserOrdered(idLutRef, fStep.fadeBacklight, true, cfg);
                        bridge.setLaserOutputEnabled(false);
                    });
                    outLaser = fStep.fadeBacklight;
                    outLut = idLutRef;
                    outGain = 1.0;
                } else if (fStep.action == FftbEngine.ACTION_OPEN_LASER) {
                    fftbTookOwnership = true;
                    if (fStep.handoffToEngine) {
                        // Instant wake: snap JointEngine immediately to new frame so bright titles never clip
                        jointEngine.reset();
                        jointRes = jointEngine.step(metrics, nowMs, prevHdr, hdrType, baselineCeilingLaser, cfg);
                    }
                    final int wakeLaser = (fStep.handoffToEngine && jointRes != null)
                            ? jointRes.targetLaser : fStep.fadeBacklight;
                    char[] baseLut = (jointRes != null) ? jointRes.lutResult.lut : idLutRef;
                    double baseGain = (jointRes != null) ? jointRes.lutResult.linearGain : 1.0;
                    final char[] wakeLut = DynamicLutSolver.blendWithIdentity(baseLut, fStep.fadeCompScale);
                    output.runExclusive(() -> {
                        commitLutAndLaserOrdered(wakeLut, wakeLaser, false, cfg);
                        ensureLaserGateOpen();
                    });
                    outLaser = wakeLaser;
                    outLut = wakeLut;
                    outGain = 1.0 + (baseGain - 1.0) * fStep.fadeCompScale;
                } else if (fStep.action == FftbEngine.ACTION_FADE_STEP) {
                    fftbTookOwnership = true;
                    char[] baseLut = (jointRes != null) ? jointRes.lutResult.lut : idLutRef;
                    double baseGain = (jointRes != null) ? jointRes.lutResult.linearGain : 1.0;
                    char[] fadeLut = DynamicLutSolver.blendWithIdentity(baseLut, fStep.fadeCompScale);
                    output.submit(new OutputPump.Frame(fadeLut, fStep.fadeBacklight, false, cfg, false));
                    outLaser = fStep.fadeBacklight;
                    outLut = fadeLut;
                    outGain = 1.0 + (baseGain - 1.0) * fStep.fadeCompScale;
                } else if (fftbEngine.isLaserBlanked()) {
                    fftbTookOwnership = true;
                    outLaser = HW_MIN_LASER;
                    outGain = 1.0;
                }
            }

            // Normal Joint Engine commit (direction-aware laser/LUT ordering)
            if (!bypassNow && !fftbTookOwnership && jointRes != null) {
                output.submit(new OutputPump.Frame(jointRes.lutResult.lut, jointRes.targetLaser, false, cfg, true));
                outLaser = jointRes.targetLaser;
                outLut = jointRes.lutResult.lut;
                outGain = jointRes.lutResult.linearGain;
                outRatio = jointRes.appliedOpticalRatio;
            }

            long tickElapsedNs = System.nanoTime() - tickStartNs;
            stats.record(LoopStats.TICK_WORK, tickElapsedNs / 1_000_000.0);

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
            snap.hwIrisLevel = hwIris;
            snap.dvTmaxSize = dvTmaxSize;
            snap.dvTmaxGain = dvTmaxGain;
            snap.dvPicMode = dvPicMode;
            snap.ceilingLaser = baselineCeilingLaser;
            snap.appliedLaser = outLaser;
            snap.targetOpticalRatio = outRatio;
            snap.intraSceneScatterNits = (jointRes != null) ? jointRes.intraSceneScatterNits : 0.0;
            snap.hwCurrentRgb = cachedHwRgb;
            int activeProf = ConfigStore.profileForSignal(prevHdr, hdrType);
            snap.lutCompActive = !bypassNow && cfg.lutCompEnabled(activeProf) && !fftbEngine.isLaserBlanked();
            snap.linearGain = outGain;
            snap.codeScale = (!bypassNow && !fftbTookOwnership && !fftbEngine.isLaserBlanked()
                    && jointRes != null) ? jointRes.lutResult.codeScale : 1.0;
            snap.sdrLutMode = cfg.sdrLutMode;
            snap.highlightKneePct = cfg.highlightKneePct(activeProf);
            snap.kneeMode = cfg.kneeMode(activeProf);
            snap.manualKneeInputPct = cfg.manualKneeInputPct(activeProf);
            snap.effectiveKneeNorm = (!bypassNow && !fftbTookOwnership && !fftbEngine.isLaserBlanked()
                    && jointRes != null) ? jointRes.lutResult.effectiveKnee : (cfg.highlightKneePct(activeProf) / 100.0);
            snap.measuredPeakNits = cfg.measuredPeakNits(activeProf);
            snap.lowEndLutLiftPct = bypassNow ? 0 : cfg.lowEndLutLiftPct(activeProf);
            snap.toeMode = cfg.toeMode(activeProf);
            snap.trimBlendPct = bypassNow ? 0 : (int) Math.round(DynamicLutSolver.lowLaserTrimBlend(outLaser) * 100.0);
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
            boolean hasDtmShape = (activeProf == ConfigStore.PROFILE_HDR10 && cfg.hdr10UseNativeDtm
                    && (cfg.hdr10NativeDtmMidtonePct != 0 || cfg.hdr10NativeDtmHighlightPct != 0));
            if (!bypassNow && !fftbTookOwnership && !fftbEngine.isLaserBlanked()
                    && cfg.lutCompEnabled(activeProf)
                    && (cfg.lowEndLutLiftPct(activeProf) != 0 || hasDtmShape)) {
                boolean effDynHdr = XgimiHardwareBridge.isDynamicHdrFormat(hdrType)
                        || (activeProf == ConfigStore.PROFILE_HDR10 && cfg.hdr10UseNativeDtm);
                boolean st2084Track = (activeProf == ConfigStore.PROFILE_HDR10
                        && !cfg.hdr10UseNativeDtm && cfg.hdr10St2084TrackEnabled);
                baseLut = DynamicLutSolver.solve(
                        outRatio,
                        true,
                        cfg.maxLinearGain(activeProf),
                        cfg.highlightKneePct(activeProf) / 100.0,
                        ConfigStore.SHADOW_OFF,
                        prevHdr,
                        0,
                        prevHdr ? ConfigStore.SDR_LUT_KNEE_COMP : cfg.sdrLutMode,
                        cfg.kneeMode(activeProf),
                        cfg.manualKneeInputPct(activeProf) / 100.0,
                        cfg.measuredPeakNits(activeProf),
                        ConfigStore.TOE_MODE_CONSTANT,
                        effDynHdr,
                        st2084Track,
                        0,
                        0
                ).lut;
            }
            snap.baseLutCurve65 = DynamicLutSolver.sampleLutCurve65(baseLut);
            snap.baseLutLow16 = DynamicLutSolver.sampleLutLow16(baseLut);
            snap.fftbState = bypassNow ? "STOCK" : (cfg.fftbEnabled ? fftbEngine.stateLabel() : "OFF");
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
            snap.dissolveActive = jointRes != null && jointRes.dissolveActive;
            snap.bypassActive = bypassNow;
            snap.staticUiHold = jointRes != null && jointRes.staticUiHold;
            if (captured) {
                System.arraycopy(metrics.lumaHist64, 0, snap.lumaHist64, 0, FrameMetrics.HIST_BINS);
                System.arraycopy(metrics.peakRgbHist64, 0, snap.peakRgbHist64, 0, FrameMetrics.HIST_BINS);
                System.arraycopy(metrics.wfDensity, 0, snap.wfDensity, 0, FrameMetrics.WF_COLS * FrameMetrics.WF_BINS);
                System.arraycopy(metrics.wfPeakRgb64, 0, snap.wfPeakRgb64, 0, FrameMetrics.WF_COLS);
            }
            snap.loopLatencyMs = tickElapsedNs / 1_000_000f;
            snap.timestampMs = nowMs;
            TELEMETRY.set(snap);
            if (overlay != null) {
                overlay.updateTelemetry(snap);
            }

            int fState = fftbEngine.getState();
            activeRamp = (!bypassNow && !fftbEngine.isLaserBlanked() && jointRes != null
                    && (jointRes.fastCutActive
                            || Math.abs(jointRes.targetOpticalRatio - jointRes.appliedOpticalRatio) > 0.04));
            status.rampActive = activeRamp;
            long targetTickMs = (fState == FftbEngine.STATE_FADING_OUT || fState == FftbEngine.STATE_FADING_IN)
                    ? TICK_FADE_MS : TICK_STEADY_MS;
            long elapsedMs = tickElapsedNs / 1_000_000L;
            long sleepMs = Math.max(4L, targetTickMs - elapsedMs);
            try {
                Thread.sleep(sleepMs);
            } catch (InterruptedException ignored) {
                break;
            }
        }
    }

    private static boolean isNativeDbleActive(int type) {
        return type == XgimiHardwareBridge.DBLE_TYPE_ON || type == XgimiHardwareBridge.DBLE_TYPE_PAUSE;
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

    private int resolveStartupCeilingLaser(int[] info, int curMode, int curSysLvl) {
        int cleanRead = resolveCleanCeilingLaser(info);
        if (configStore.isHardwareSessionDirty()
                && curMode == configStore.getSavedLumensMode()
                && curSysLvl == configStore.getSavedSysLevel()) {
            return Math.min(bridge.getMaxLaser(),
                    Math.max(cleanRead, configStore.getSavedCeilingLaser(cleanRead)));
        }
        return cleanRead;
    }

    private int resolveCleanCeilingLaser(int[] info) {
        int maxL = bridge.getMaxLaser();
        if (info != null) {
            if (info[1] >= 100) {
                maxL = Math.min(XgimiHardwareBridge.FINE_MAX_LASER, info[1]);
            }
            if (info[0] >= 100) {
                return Math.min(maxL, info[0]);
            }
        }
        return maxL;
    }

    /** OutputPump sink; runs on the output thread. */
    private void writeFrame(OutputPump.Frame f) {
        commitLutAndLaserOrdered(f.lut, f.laser, f.skipTrim, f.cfg);
    }

    private OutputPump.Frame interpolateFrame(OutputPump.Frame last) {
        JointLaserGammaEngine.StepResult r = jointEngine.advance(SystemClock.elapsedRealtime());
        return r == null ? null : new OutputPump.Frame(r.lutResult.lut, r.targetLaser, false, last.cfg, true);
    }

    private void commitLutAndLaserOrdered(char[] lut, int targetLaser, boolean skipTrim, ConfigStore.Settings cfg) {
        // Live MT5877 measurement: setLaserLevel (TX 116) blocks synchronously ~48.8 ms until HW settles,
        // while setGammaLut256 (TX 13) takes ~7.8 ms. Always write laser FIRST, then LUT SECOND in BOTH
        // directions so dark->bright transitions never stall 3 frames at (old dim laser * low-gain LUT).
        commitLaserIfChanged(targetLaser);
        commitLutIfChanged(lut, targetLaser, skipTrim, cfg);
    }

    private void commitLaserIfChanged(int targetLaser) {
        if (targetLaser < HW_MIN_LASER) return;
        if (targetLaser != lastAppliedLaser) {
            long t0 = System.nanoTime();
            boolean sent = bridge.setLaserLevel(targetLaser);
            long t1 = System.nanoTime();
            stats.recordNs(LoopStats.LASER_WRITE, t0, t1);
            if (lastLaserWriteNs != 0L && t1 - lastLaserWriteNs < 1_000_000_000L) {
                stats.recordNs(LoopStats.OUTPUT_PERIOD, lastLaserWriteNs, t1);
            }
            lastLaserWriteNs = t1;
            if (sent) {
                lastAppliedLaser = targetLaser;
                lastEngineLaser = targetLaser;
            }
        }
    }

    private void commitLutIfChanged(char[] lut, int targetLaser, boolean skipTrim, ConfigStore.Settings cfg) {
        if (lut == null || lut.length != 256) return;
        int trimHash = skipTrim ? 0 : DynamicLutSolver.computeRgbTrimHash(
                cfg.lowLaserRedTrimPct, cfg.lowLaserGreenTrimPct, cfg.lowLaserBlueTrimPct,
                cfg.rgbTrimMode, targetLaser);

        if (!hasAppliedLut || !Arrays.equals(lastAppliedBaseLut, lut) || trimHash != lastAppliedTrimHash) {
            boolean asymmetric = !skipTrim && DynamicLutSolver.applyRgbTrim(
                    lut,
                    cfg.lowLaserRedTrimPct,
                    cfg.lowLaserGreenTrimPct,
                    cfg.lowLaserBlueTrimPct,
                    cfg.rgbTrimMode,
                    targetLaser,
                    trimRLut,
                    trimGLut,
                    trimBLut
            );
            long t0 = System.nanoTime();
            boolean sent = asymmetric
                    ? bridge.setGammaLut256Rgb(trimRLut, trimGLut, trimBLut)
                    : bridge.setGammaLut256(lut);
            stats.recordNs(LoopStats.LUT_WRITE, t0, System.nanoTime());
            if (sent) {
                System.arraycopy(lut, 0, lastAppliedBaseLut, 0, 256);
                setInverseLut(lut);
                hasAppliedLut = true;
                lastAppliedTrimHash = trimHash;
            }
        }
    }

    private boolean ensureLaserGateOpen() {
        if (bridge.setLaserOutputEnabled(true)) {
            laserGateNeedsOpenRetry = false;
            return true;
        }
        Log.w(TAG, "setLaserOutputEnabled(true) failed; reconnecting HAL and retrying");
        bridge.connect();
        if (bridge.setLaserOutputEnabled(true)) {
            laserGateNeedsOpenRetry = false;
            return true;
        }
        laserGateNeedsOpenRetry = true;
        return false;
    }

    private void restoreHardwareBaseline() {
        try {
            if (bridge == null) {
                bridge = new XgimiHardwareBridge();
                bridge.connect();
            }
            if (bridge.isDisplayReady()) {
                ensureLaserGateOpen();
                bridge.setLaserLevel(baselineCeilingLaser);
            }
            if (bridge.isLutReady() || bridge.isTvReady()) {
                bridge.restoreIdentityLutAndGamma(baselineGammaLevel, baselineGammaWasHdr);
            }
            configStore.markHardwareSessionClean();
        } catch (Throwable t) {
            Log.w(TAG, "restoreHardwareBaseline err: " + t.getMessage());
        }
        lastAppliedLaser = -1;
        hasAppliedLut = false;
        lastAppliedTrimHash = -1;
        setInverseLut(null);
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
