package com.xgimi.dynamicengine;

/**
 * Unified SDR + HDR10 Joint Laser Dimming & 256-Point Dynamic LUT Engine.
 *
 * Computes the target optical laser level (3..ceilingLaser) from pre-LUT FrameMetrics with
 * 2-frame shot-cut confirmation, hysteresis deadband, and asymmetric perceptual slew, then
 * solves the exact matching 12-bit gamma LUT from the quantized applied laser level so
 * (Laser * LUT_Gain = 1.0) holds at every intermediate frame.
 */
public final class JointLaserGammaEngine {

    private static final double HYSTERESIS_DYN_IRIS = 0.038;
    private static final double HYSTERESIS_FALLBACK = 0.045;

    private static final double TAU_UP_STEADY_MS = 300.0;
    private static final double TAU_DOWN_DYN_IRIS_MS = 1150.0;
    private static final long CUT_ACTIVE_WINDOW_MS = 650L;
    private static final long CUT_EXIT_TAPER_MS = 200L;

    // Optional ANSI optical scatter guard constants
    private static final double SCOTOPIC_TARGET_NITS = 0.00070;
    private static final double OPTICAL_DRIFT_TOLERANCE = 0.12;

    // Variance-adaptive anti-pump ring (40 frames @ 25 Hz ~= 1.6s)
    private static final int DEMAND_RING_SIZE = 40;

    // Static UI hold detector
    private static final double STATIC_DIFF_THRESH = 0.02;
    private static final long STATIC_HOLD_DELAY_MS = 2000L;
    private static final double STATIC_SETTLED_REL = 0.08; // Only freeze once the laser is this close to target

    // Subtitle-only gain cap easing (never steps the LUT in one frame)
    private static final double SUBTITLE_MAX_GAIN = 1.85;
    private static final double SUBTITLE_CAP_IN_MS = 400.0;
    private static final double SUBTITLE_CAP_OUT_MS = 1500.0; // Longer than the gap between most lines

    private static final class SpeedProfile {
        final double steadyTauUp;
        final double steadyTauDown;
        final double cutTauUp;
        final double cutTauDown;
        final double steadyCapUp;
        final double steadyCapDown;
        final double cutCapUp;
        final double cutCapDown;
        final double baseHyst;
        final double cutHyst;
        final long reversalHoldMs;
        final double cutMinStepRel;

        SpeedProfile(double steadyTauUp, double steadyTauDown, double cutTauUp, double cutTauDown,
                     double steadyCapUp, double steadyCapDown, double cutCapUp, double cutCapDown,
                     double baseHyst, double cutHyst, long reversalHoldMs, double cutMinStepRel) {
            this.steadyTauUp = steadyTauUp;
            this.steadyTauDown = steadyTauDown;
            this.cutTauUp = cutTauUp;
            this.cutTauDown = cutTauDown;
            this.steadyCapUp = steadyCapUp;
            this.steadyCapDown = steadyCapDown;
            this.cutCapUp = cutCapUp;
            this.cutCapDown = cutCapDown;
            this.baseHyst = baseHyst;
            this.cutHyst = cutHyst;
            this.reversalHoldMs = reversalHoldMs;
            this.cutMinStepRel = cutMinStepRel;
        }
    }

    private static final SpeedProfile PROFILE_LOW = new SpeedProfile(
            450.0, 1350.0, 360.0, 540.0,
            0.30, 0.15, 1.60, 1.10,
            0.035, 0.015, 450L, 0.12);
    private static final SpeedProfile PROFILE_MEDIUM = new SpeedProfile(
            300.0, 950.0, 240.0, 380.0,
            0.45, 0.22, 3.00, 2.00,
            0.028, 0.012, 300L, 0.08);
    private static final SpeedProfile PROFILE_HIGH = new SpeedProfile(
            210.0, 700.0, 150.0, 250.0,
            0.65, 0.32, 5.20, 3.40,
            0.020, 0.008, 180L, 0.06);

    private static SpeedProfile profileFor(int speed) {
        switch (speed) {
            case ConfigStore.TRANSITION_LOW: return PROFILE_LOW;
            case ConfigStore.TRANSITION_HIGH: return PROFILE_HIGH;
            default: return PROFILE_MEDIUM;
        }
    }

    public static final class StepResult {
        public int targetLaser;
        public double targetOpticalRatio;   // Continuous target ratio L_raw in [floor/ceil, 1]
        public double appliedOpticalRatio;  // Actual quantized calibrated ratio (0..1]
        public double sceneDemandY;         // Computed linear scene demand 0..1
        public double intraSceneScatterNits;
        public boolean fastCutActive;
        public double varianceAntiPumpFactor;
        public boolean staticUiHold;
        public DynamicLutSolver.Result lutResult;
    }

    private double smoothedL = -1.0;
    private long lastTickMs = 0L;

    // 2-frame shot cut confirmation (rejects 1-frame lightning/muzzle flashes)
    private boolean pendingCut = false;
    private int pendingCutDir = 0; // +1 brighten, -1 darken
    private long cutModeUntilMs = 0L;

    private final double[] demandRing = new double[DEMAND_RING_SIZE];
    private int demandRingPos = 0;
    private int demandRingCount = 0;
    private long staticHoldStartMs = -1L;
    private boolean staticHoldLatched = false;
    private boolean configJustChanged = false;
    private double subtitleCapBlend = 0.0; // 0 = normal max gain, 1 = fully capped

    // 3-frame median demand pre-filter & direction-reversal damping
    private final double[] rawLRing = new double[3];
    private int rawLPos = 0;
    private int rawLCount = 0;
    private int lastMoveDir = 0;
    private long lastMoveMs = 0L;

    // Last ramp, so advance() can continue it between captured frames
    private boolean rampActive = false;
    private double rampTarget;
    private double rampFloor;
    private double rampAntiPump;
    private double rampRawL;
    private double rampDemandY;
    private double rampScatterNits;
    private boolean rampSubtitleOnly;
    private boolean rampStaticHold;
    private boolean rampDynIris;
    private boolean rampHdr;
    private int rampHdrType;
    private int rampCeiling;
    private int rampFloorLaser;
    private ConfigStore.Settings rampCfg;

    public synchronized void reset() {
        rampActive = false;
        rampCfg = null;
        smoothedL = -1.0;
        lastTickMs = 0L;
        pendingCut = false;
        pendingCutDir = 0;
        cutModeUntilMs = 0L;
        demandRingPos = 0;
        demandRingCount = 0;
        staticHoldStartMs = -1L;
        staticHoldLatched = false;
        configJustChanged = false;
        subtitleCapBlend = 0.0;
        rawLPos = 0;
        rawLCount = 0;
        lastMoveDir = 0;
        lastMoveMs = 0L;
    }

    /** Releases static UI hold and bypasses deadband/median lag for the next step after a user setting change. */
    public synchronized void releaseStaticHold() {
        staticHoldLatched = false;
        staticHoldStartMs = -1L;
        lastMoveDir = 0;
        lastMoveMs = 0L;
        rawLCount = 0;
        rawLPos = 0;
        configJustChanged = true;
    }

    /** Derives intra-frame optical scatter fraction k_scatter from ANSI and Native On/Off contrast. */
    public static double computeIntraFrameScatterCoeff(int nativeCr, int ansiCr) {
        double safeCr = clamp(nativeCr * (1.0 - OPTICAL_DRIFT_TOLERANCE), 900.0, 20000.0);
        double safeAnsi = clamp(ansiCr * (1.0 - 0.5 * OPTICAL_DRIFT_TOLERANCE),
                135.0, Math.min(1500.0, safeCr - 50.0));
        return Math.max(0.00015, 2.0 * ((1.0 / safeAnsi) - (1.0 / safeCr)));
    }

    public synchronized StepResult step(
            FrameMetrics m,
            long nowMs,
            boolean isHdr,
            int ceilingLaser,
            ConfigStore.Settings cfg
    ) {
        return step(m, nowMs, isHdr,
                isHdr ? XgimiHardwareBridge.HDR_TYPE_HDR10 : XgimiHardwareBridge.HDR_TYPE_SDR,
                ceilingLaser, cfg);
    }

    public synchronized StepResult step(
            FrameMetrics m,
            long nowMs,
            boolean isHdr,
            int hdrType,
            int ceilingLaser,
            ConfigStore.Settings cfg
    ) {
        int safeCeiling = Math.max(XgimiHardwareBridge.FINE_MIN_LASER,
                Math.min(XgimiHardwareBridge.FINE_MAX_LASER, ceilingLaser));
        boolean scatterGuardOn = cfg.opticalScatterGuardEnabled;
        boolean dynIris = scatterGuardOn && (cfg.irisMode == ConfigStore.IRIS_DYNAMIC);

        int profile = ConfigStore.profileForSignal(isHdr, hdrType);
        int safeFloor = Math.max(XgimiHardwareBridge.FINE_MIN_LASER,
                Math.min(safeCeiling, cfg.dimmingFloor(profile)));
        if (dynIris) {
            safeFloor = Math.min(safeCeiling, Math.max(safeFloor, 45));
        }
        double floorRatio = DynamicLutSolver.laserToOptical(safeFloor, safeCeiling, cfg.laserCurveMode);

        rampActive = false;
        if (m == null || !m.valid) {
            // Smoothly recover toward safe 1.0 ceiling + identity LUT when capture is unavailable
            // (e.g. DRM/HDCP stream or HDMI mode switch) so dark laser/high-gain LUT never gets stranded.
            if (smoothedL < 0.0) {
                smoothedL = 1.0;
            } else if (smoothedL < 0.999) {
                double dtMs = (lastTickMs > 0L && nowMs > lastTickMs)
                        ? Math.min(250.0, (double) (nowMs - lastTickMs)) : 40.0;
                double alpha = 1.0 - Math.exp(-dtMs / TAU_UP_STEADY_MS);
                smoothedL = clamp(smoothedL + alpha * (1.0 - smoothedL), floorRatio, 1.0);
                if (smoothedL > 0.995) smoothedL = 1.0;
            }
            staticHoldStartMs = -1L;
            staticHoldLatched = false;
            advanceSubtitleCap(false, (lastTickMs > 0L && nowMs > lastTickMs)
                    ? Math.min(250.0, (double) (nowMs - lastTickMs)) : 40.0);
            lastTickMs = nowMs;
            return buildResult(1.0, smoothedL, 1.0, 0.0, false, 0.0, subtitleCapBlend, false, dynIris,
                    safeCeiling, safeFloor, isHdr, hdrType, cfg);
        }

        // 1. Linearize pre-LUT scene stats (PQ normalized to measuredPeakNits in HDR10, gamma 2.2 in SDR)
        double yApl = clamp01(m.linearAplPct / 100.0);
        double yP90 = pctToLinear(m.p90LumaPct, isHdr, cfg.measuredPeakNits);
        double yP95 = pctToLinear(m.p95LumaPct, isHdr, cfg.measuredPeakNits);
        double yP995 = pctToLinear(m.p995LumaPct, isHdr, cfg.measuredPeakNits);

        // Peak-RGB chroma headroom excess protection (stronger in HDR10 to protect bright speculars;
        // gentler in SDR so small saturated accents never drag dark-scene floors up)
        double yP95Peak = (m.p95PeakRgbPct > 0.0)
                ? pctToLinear(m.p95PeakRgbPct, isHdr, cfg.measuredPeakNits) : yP95;
        double yP995Peak = (m.p995PeakRgbPct > 0.0)
                ? pctToLinear(m.p995PeakRgbPct, isHdr, cfg.measuredPeakNits) : yP995;
        double p95ChromaW = isHdr ? 0.55 : 0.18;
        double p995ChromaW = isHdr ? 0.45 : 0.20;
        double yP95Eff = yP95 + p95ChromaW * Math.max(0.0, yP95Peak - yP95);
        double yP995Eff = yP995 + p995ChromaW * Math.max(0.0, yP995Peak - yP995);

        double yMass = isHdr
                ? (0.55 * yApl + 0.45 * yP90)
                : (0.45 * yApl + 0.55 * yP90);

        double yDemand;
        double yFullScale;
        switch (cfg.dimmingStrength(profile)) {
            case ConfigStore.STRENGTH_SUBTLE:
                yDemand = 0.55 * yMass + 0.30 * yP95Eff + 0.15 * yP995Eff;
                yFullScale = 0.30;
                break;
            case ConfigStore.STRENGTH_DEEP:
                yDemand = 0.85 * yMass + 0.15 * yP95Eff;
                if (isHdr && yP995Eff > 0.30) {
                    yDemand += 0.10 * (yP995Eff - 0.30);
                } else if (m.bimodalScore > 0.14 && yP995Eff > 0.40) {
                    yDemand += 0.025 * yP995Eff;
                }
                yFullScale = 0.20;
                break;
            default: // STRENGTH_CINEMA
                yDemand = 0.72 * yMass + 0.28 * yP95Eff;
                if (isHdr && yP995Eff > 0.30) {
                    yDemand += 0.14 * (yP995Eff - 0.30);
                } else if (m.bimodalScore > 0.12 && yP995Eff > 0.35) {
                    yDemand += 0.05 * yP995Eff;
                }
                yFullScale = 0.24;
                break;
        }
        yDemand = clamp01(yDemand);

        // Shadow-density fog guard: dense hazy dark scenes lift floor gently to prevent detail crush
        double effectiveFloor = floorRatio;
        if (m.nearBlackDetailFrac > 0.30 && m.bimodalScore < 0.25) {
            double fogFactor = clamp01((m.nearBlackDetailFrac - 0.30) / 0.25)
                    * clamp01((0.25 - m.bimodalScore) / 0.15);
            effectiveFloor = Math.min(1.0, floorRatio + fogFactor * 0.045);
        }

        // Map linear demand -> normalized optical ratio L_raw in [effectiveFloor, 1.0]
        // Continuous screen/look aggressiveness modulation from calibrated maxLinearGain:
        // smaller/higher-gain/Dark -> higher exponent (0.67, deeper dimming);
        // larger/lower-gain/f7/Bright -> lower exponent (0.44, gentler/brighter laser);
        // neutral at legacy default maxLinearGain=6.0 (~0.58).
        double aggr = clamp01((cfg.maxLinearGain(profile) - 2.8) / 5.2);
        double powExp = isHdr ? (0.44 + 0.23 * aggr) : (0.62 + 0.30 * aggr);
        double norm = clamp01(yDemand / yFullScale);
        double lRaw = effectiveFloor + (1.0 - effectiveFloor) * Math.pow(norm, powExp);
        lRaw = clamp(lRaw, effectiveFloor, 1.0);

        // Optional ANSI intra-frame optical scatter guard (computed every frame for telemetry;
        // clamps lRaw ONLY when cfg.opticalScatterGuardEnabled == true).
        double wEff = Math.max(15.0, cfg.measuredPeakNits) * (safeCeiling / 1000.0);
        double kScatter = computeIntraFrameScatterCoeff(cfg.nativeContrastRatio, cfg.ansiContrastRatio);
        double bScatterNits = kScatter * (yApl * wEff);
        if (scatterGuardOn) {
            double safeCr = clamp(cfg.nativeContrastRatio * (1.0 - OPTICAL_DRIFT_TOLERANCE), 900.0, 20000.0);
            double b0 = (wEff * (1.0 - 0.5 * OPTICAL_DRIFT_TOLERANCE)) / safeCr;
            double lAnsi = clamp((SCOTOPIC_TARGET_NITS + 0.26 * bScatterNits) / Math.max(1e-6, b0),
                    effectiveFloor, 1.0);
            lRaw = Math.max(lRaw, lAnsi);
        }

        boolean subtitleOnlyBlack = (m.linearAplPct < 0.08) && (m.p995LumaPct < 8.0) && (m.maxRgb > 110);

        boolean nonBlackFrame = (m.maxRgb > 32) || (m.linearAplPct > 0.2);

        // 2. First frame initialization
        if (smoothedL < 0.0) {
            smoothedL = lRaw;
            lastTickMs = nowMs;
            rawLRing[0] = lRaw;
            rawLPos = 1;
            rawLCount = 1;
            lastMoveDir = 0;
            lastMoveMs = 0L;
            staticHoldStartMs = (nonBlackFrame && !m.shotCutDetected && m.sceneDiffPct <= STATIC_DIFF_THRESH) ? nowMs : -1L;
            pushDemand(yDemand);
            staticHoldLatched = false;
            subtitleCapBlend = subtitleOnlyBlack ? 1.0 : 0.0;
            return buildResult(lRaw, smoothedL, yDemand, bScatterNits, false, 0.0,
                    subtitleCapBlend, false, dynIris, safeCeiling, safeFloor, isHdr, hdrType, cfg);
        }

        double dtMs = (lastTickMs > 0L)
                ? Math.max(0.0, Math.min(250.0, (double) (nowMs - lastTickMs)))
                : 40.0;
        lastTickMs = Math.max(lastTickMs, nowMs);
        advanceSubtitleCap(subtitleOnlyBlack, dtMs);

        // 3. Static UI Hold (menus/pause freeze dimming so OSD stays stable while live LUT sliders still work;
        // pure-black / near-black frames never trigger hold so FFTB fade-outs and blackouts are uninterrupted)
        boolean staticHold = false;
        if (nonBlackFrame && !m.shotCutDetected && m.sceneDiffPct <= STATIC_DIFF_THRESH) {
            if (staticHoldStartMs < 0L) staticHoldStartMs = nowMs;
            // Never freeze part-way through a ramp: a still image right after a cut must finish dimming first.
            if (!staticHoldLatched && (nowMs - staticHoldStartMs) >= STATIC_HOLD_DELAY_MS
                    && Math.abs(lRaw - smoothedL) <= STATIC_SETTLED_REL * Math.max(0.01, smoothedL)) {
                staticHoldLatched = true;
            }
            staticHold = staticHoldLatched;
        } else {
            staticHoldStartMs = -1L;
            staticHoldLatched = false;
        }

        // 4. Transition Speed profile + 3-frame median demand pre-filter + 2-frame shot-cut confirmation
        boolean cfgBypass = configJustChanged;
        configJustChanged = false;
        SpeedProfile spUp = profileFor(cfg.brightenSpeed);
        SpeedProfile spDown = profileFor(cfg.dimSpeed);
        pushRawL(lRaw);
        double lFiltered = computeFilteredRawL(lRaw, m.shotCutDetected || pendingCut || (nowMs < cutModeUntilMs) || cfgBypass);

        double relDiffRaw = (lRaw - smoothedL) / Math.max(0.01, smoothedL);
        int dirRaw = relDiffRaw > spUp.cutMinStepRel ? 1 : (relDiffRaw < -spDown.cutMinStepRel ? -1 : 0);

        if (pendingCut) {
            if (dirRaw == pendingCutDir && dirRaw != 0) {
                // Confirmed across 2 consecutive frames -> bounded fast cut window + reset variance/reversal state
                cutModeUntilMs = nowMs + CUT_ACTIVE_WINDOW_MS;
                demandRingCount = 0;
                demandRingPos = 0;
                lastMoveDir = 0;
                lastMoveMs = 0L;
                seedRawLRing(lRaw);
            }
            pendingCut = false;
            pendingCutDir = 0;
        }
        if (m.shotCutDetected && dirRaw != 0) {
            pendingCut = true;
            pendingCutDir = dirRaw;
        }

        pushDemand(yDemand);
        double antiPump = computeVarianceAntiPump();
        double cutBlend = cutBlendAt(nowMs);
        double lTargetEval = (cutBlend > 0.0 || pendingCut) ? lRaw : lFiltered;
        SpeedProfile sp = (lTargetEval >= smoothedL) ? spUp : spDown;
        // Adaptive hysteresis deadband (kept active with smaller cutHyst even inside cut window)
        double baseHyst = sp.baseHyst;
        if (dynIris) baseHyst = Math.max(baseHyst, HYSTERESIS_DYN_IRIS);
        if (!m.preLutCapture) baseHyst = Math.max(baseHyst, HYSTERESIS_FALLBACK);
        double steadyHyst = baseHyst + 0.020 * antiPump;
        double effectiveHyst = steadyHyst + cutBlend * (sp.cutHyst - steadyHyst);

        double relDiff = (lTargetEval - smoothedL) / Math.max(0.01, smoothedL);
        double lEffectiveTarget = lTargetEval;
        if (cfgBypass) {
            lEffectiveTarget = lRaw;
        } else if (!pendingCut && Math.abs(relDiff) < effectiveHyst
                && lTargetEval < 0.995 && lTargetEval > effectiveFloor + 0.002) {
            lEffectiveTarget = smoothedL;
        } else if (cutBlend <= 0.0 && !pendingCut && lastMoveDir != 0) {
            int reqDir = (lTargetEval > smoothedL) ? 1 : (lTargetEval < smoothedL ? -1 : 0);
            if (reqDir == -lastMoveDir
                    && (nowMs - lastMoveMs) < sp.reversalHoldMs
                    && Math.abs(relDiff) < effectiveHyst * 2.0
                    && lTargetEval < 0.995 && lTargetEval > effectiveFloor + 0.002) {
                lEffectiveTarget = smoothedL;
            }
        }

        // 5. Perceptual log-domain temporal slew (ALWAYS bounded, smoothly tapered out of cut window)
        rampTarget = lEffectiveTarget;
        rampFloor = effectiveFloor;
        rampAntiPump = antiPump;
        rampRawL = lRaw;
        rampDemandY = yDemand;
        rampScatterNits = bScatterNits;
        rampSubtitleOnly = subtitleOnlyBlack;
        rampStaticHold = staticHold;
        rampDynIris = dynIris;
        rampHdr = isHdr;
        rampHdrType = hdrType;
        rampCeiling = safeCeiling;
        rampFloorLaser = safeFloor;
        rampCfg = cfg;
        rampActive = true;
        slew(nowMs, dtMs);
        return rampResult(nowMs);
    }

    /**
     * Continues the current ramp between captured frames. Never confirms cuts or re-reads the scene.
     * Returns null when nothing is left to do until the next captured frame.
     */
    public synchronized StepResult advance(long nowMs) {
        // While a cut is unconfirmed, wait for the next real frame so a one-frame flash is still ignored
        if (!rampActive || pendingCut || nowMs <= lastTickMs) return null;
        boolean laserSettled = rampStaticHold || Math.abs(rampTarget - smoothedL) <= 1e-4;
        boolean capSettled = subtitleCapBlend == (rampSubtitleOnly ? 1.0 : 0.0);
        if (laserSettled && capSettled) return null;
        double dtMs = Math.min(250.0, (double) (nowMs - lastTickMs));
        lastTickMs = nowMs;
        advanceSubtitleCap(rampSubtitleOnly, dtMs);
        slew(nowMs, dtMs);
        return rampResult(nowMs);
    }

    private double cutBlendAt(long nowMs) {
        long remMs = cutModeUntilMs - nowMs;
        if (remMs <= 0L) return 0.0;
        return (remMs >= CUT_EXIT_TAPER_MS) ? 1.0 : ((double) remMs / (double) CUT_EXIT_TAPER_MS);
    }

    private void slew(long nowMs, double dtMs) {
        if (rampStaticHold || Math.abs(rampTarget - smoothedL) <= 1e-4) return;
        double cutBlend = cutBlendAt(nowMs);
        double prevSmoothed = smoothedL;
        boolean goingUp = rampTarget > smoothedL;
        SpeedProfile sp = profileFor(goingUp ? rampCfg.brightenSpeed : rampCfg.dimSpeed);
        double steadyTauDown = rampDynIris ? Math.max(sp.steadyTauDown, TAU_DOWN_DYN_IRIS_MS) : sp.steadyTauDown;
        double tauUp = (sp.steadyTauUp + 440.0 * rampAntiPump * (1.0 - cutBlend)) * (1.0 - cutBlend)
                + sp.cutTauUp * cutBlend;
        double tauDown = (steadyTauDown + 1600.0 * rampAntiPump * (1.0 - cutBlend)) * (1.0 - cutBlend)
                + sp.cutTauDown * cutBlend;
        double tau = goingUp ? tauUp : tauDown;
        double alpha = 1.0 - Math.exp(-dtMs / tau);
        double logCur = Math.log(Math.max(0.003, smoothedL));
        double logTgt = Math.log(Math.max(0.003, rampTarget));
        double deltaLog = alpha * (logTgt - logCur);
        double maxLogUp = sp.steadyCapUp + cutBlend * (sp.cutCapUp - sp.steadyCapUp);
        double maxLogDown = sp.steadyCapDown + cutBlend * (sp.cutCapDown - sp.steadyCapDown);
        double dtSec = dtMs / 1000.0;
        deltaLog = clamp(deltaLog, -maxLogDown * dtSec, maxLogUp * dtSec);
        smoothedL = clamp(Math.exp(logCur + deltaLog), rampFloor, 1.0);
        if (Math.abs((smoothedL - prevSmoothed) / Math.max(0.01, prevSmoothed)) > 0.002) {
            lastMoveDir = (smoothedL > prevSmoothed) ? 1 : -1;
            lastMoveMs = nowMs;
        }
    }

    private StepResult rampResult(long nowMs) {
        return buildResult(rampRawL, smoothedL, rampDemandY, rampScatterNits, nowMs < cutModeUntilMs, rampAntiPump,
                subtitleCapBlend, rampStaticHold, rampDynIris, rampCeiling, rampFloorLaser, rampHdr, rampHdrType, rampCfg);
    }
    private void advanceSubtitleCap(boolean subtitleOnlyBlack, double dtMs) {
        subtitleCapBlend = clamp01(subtitleCapBlend
                + (subtitleOnlyBlack ? dtMs / SUBTITLE_CAP_IN_MS : -dtMs / SUBTITLE_CAP_OUT_MS));
    }

    private void pushRawL(double lRaw) {
        rawLRing[rawLPos] = lRaw;
        rawLPos = (rawLPos + 1) % 3;
        if (rawLCount < 3) {
            rawLCount++;
        }
    }

    private void seedRawLRing(double lRaw) {
        rawLRing[0] = lRaw;
        rawLRing[1] = lRaw;
        rawLRing[2] = lRaw;
        rawLPos = 0;
        rawLCount = 3;
    }

    private double computeFilteredRawL(double lRaw, boolean bypassMedian) {
        if (bypassMedian || rawLCount <= 1) return lRaw;
        if (rawLCount == 2) return 0.5 * (rawLRing[0] + rawLRing[1]);
        double a = rawLRing[0], b = rawLRing[1], c = rawLRing[2];
        if (a > b) { double t = a; a = b; b = t; }
        if (b > c) { double t = b; b = c; c = t; }
        if (a > b) { b = a; }
        return b;
    }

    private void pushDemand(double yDemand) {
        demandRing[demandRingPos] = yDemand;
        demandRingPos = (demandRingPos + 1) % DEMAND_RING_SIZE;
        if (demandRingCount < DEMAND_RING_SIZE) {
            demandRingCount++;
        }
    }

    private double computeVarianceAntiPump() {
        if (demandRingCount < 8) return 0.0;
        double sum = 0.0;
        for (int i = 0; i < demandRingCount; i++) {
            sum += demandRing[i];
        }
        double mean = sum / demandRingCount;
        double var = 0.0;
        for (int i = 0; i < demandRingCount; i++) {
            double d = demandRing[i] - mean;
            var += d * d;
        }
        double stdDev = Math.sqrt(var / demandRingCount);
        return clamp01((stdDev - 0.015) / 0.045);
    }

    private static double pctToLinear(double pct, boolean isHdr, int measuredPeakNits) {
        double norm = clamp01(pct / 100.0);
        if (!isHdr) {
            return Math.pow(norm, 2.2);
        }
        double peak = Math.max(15.0, (double) measuredPeakNits);
        return Math.min(1.0, VssLumaCapture.pqCodeToNits(norm) / peak);
    }

    private static StepResult buildResult(
            double targetL,
            double smoothedL,
            double yDemand,
            double bScatterNits,
            boolean fastCutActive,
            double varianceAntiPumpFactor,
            double subtitleCapBlend,
            boolean staticUiHold,
            boolean dynIris,
            int ceilingLaser,
            int floorLaser,
            boolean isHdr,
            int hdrType,
            ConfigStore.Settings cfg
    ) {
        int laser = DynamicLutSolver.opticalToLaser(smoothedL, ceilingLaser, floorLaser, cfg.laserCurveMode);
        double appliedL = DynamicLutSolver.laserToOptical(laser, ceilingLaser, cfg.laserCurveMode);

        int profile = ConfigStore.profileForSignal(isHdr, hdrType);
        double maxGain = cfg.maxLinearGain(profile);
        if (dynIris) {
            maxGain = Math.min(maxGain, 4.5);
        }
        if (subtitleCapBlend > 0.0 && maxGain > SUBTITLE_MAX_GAIN) {
            double effectiveMax = Math.min(maxGain, 1.0 / Math.max(0.003, appliedL));
            if (effectiveMax > SUBTITLE_MAX_GAIN) {
                maxGain = effectiveMax * Math.pow(SUBTITLE_MAX_GAIN / effectiveMax, subtitleCapBlend);
            }
        }

        boolean effectiveDynHdr = XgimiHardwareBridge.isDynamicHdrFormat(hdrType)
                || (profile == ConfigStore.PROFILE_HDR10 && cfg.hdr10UseNativeDtm);
        boolean st2084Track = (profile == ConfigStore.PROFILE_HDR10
                && !cfg.hdr10UseNativeDtm && cfg.hdr10St2084TrackEnabled);
        int dtmMid = (profile == ConfigStore.PROFILE_HDR10 && cfg.hdr10UseNativeDtm)
                ? cfg.hdr10NativeDtmMidtonePct : 0;
        int dtmHi = (profile == ConfigStore.PROFILE_HDR10 && cfg.hdr10UseNativeDtm)
                ? cfg.hdr10NativeDtmHighlightPct : 0;

        DynamicLutSolver.Result lutRes = DynamicLutSolver.solve(
                appliedL,
                cfg.lutCompEnabled(profile),
                maxGain,
                cfg.highlightKneePct(profile) / 100.0,
                ConfigStore.SHADOW_OFF,
                isHdr,
                cfg.lowEndLutLiftPct(profile),
                isHdr ? ConfigStore.SDR_LUT_KNEE_COMP : cfg.sdrLutMode,
                cfg.kneeMode(profile),
                cfg.manualKneeInputPct(profile) / 100.0,
                cfg.measuredPeakNits,
                cfg.toeMode(profile),
                effectiveDynHdr,
                st2084Track,
                dtmMid,
                dtmHi
        );

        StepResult out = new StepResult();
        out.targetLaser = laser;
        out.targetOpticalRatio = targetL;
        out.appliedOpticalRatio = appliedL;
        out.sceneDemandY = yDemand;
        out.intraSceneScatterNits = bScatterNits;
        out.fastCutActive = fastCutActive;
        out.varianceAntiPumpFactor = varianceAntiPumpFactor;
        out.staticUiHold = staticUiHold;
        out.lutResult = lutRes;
        return out;
    }

    private static double clamp01(double v) {
        return v < 0.0 ? 0.0 : (v > 1.0 ? 1.0 : v);
    }

    private static double clamp(double v, double lo, double hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }
}
