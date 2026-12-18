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

    private static final double HYSTERESIS_REL = 0.025; // ±2.5% optical deadband on steady shots
    private static final double CUT_MIN_STEP_REL = 0.06; // Min relative change to trigger fast cut slew

    private static final double TAU_UP_STEADY_MS = 260.0;
    private static final double TAU_DOWN_STEADY_MS = 900.0;
    private static final double TAU_UP_CUT_MS = 140.0;
    private static final double TAU_DOWN_CUT_MS = 260.0;
    private static final long CUT_ACTIVE_WINDOW_MS = 650L;

    // C5 Part 2 Weber JND steady-shot rate limits (log-luminance per second)
    private static final double MAX_LOG_SLEW_DOWN_PER_SEC = 0.22;
    private static final double MAX_LOG_SLEW_UP_PER_SEC = 0.45;

    // Variance-adaptive anti-pump ring (24 frames @ 15 Hz ~= 1.6s)
    private static final int DEMAND_RING_SIZE = 24;

    // Static UI hold detector
    private static final double STATIC_DIFF_THRESH = 0.02;
    private static final long STATIC_HOLD_DELAY_MS = 2000L;

    public static final class StepResult {
        public int targetLaser;
        public double targetOpticalRatio;   // Continuous target ratio L_raw in [floor/ceil, 1]
        public double appliedOpticalRatio;  // Actual quantized calibrated ratio (0..1]
        public double sceneDemandY;         // Computed linear scene demand 0..1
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

    public void reset() {
        smoothedL = -1.0;
        lastTickMs = 0L;
        pendingCut = false;
        pendingCutDir = 0;
        cutModeUntilMs = 0L;
        demandRingPos = 0;
        demandRingCount = 0;
        staticHoldStartMs = -1L;
    }

    public StepResult step(
            FrameMetrics m,
            long nowMs,
            boolean isHdr,
            int ceilingLaser,
            ConfigStore.Settings cfg
    ) {
        int safeCeiling = Math.max(XgimiHardwareBridge.FINE_MIN_LASER,
                Math.min(XgimiHardwareBridge.FINE_MAX_LASER, ceilingLaser));
        int safeFloor = Math.max(XgimiHardwareBridge.FINE_MIN_LASER,
                Math.min(safeCeiling, cfg.dimmingFloor(isHdr)));
        double floorRatio = DynamicLutSolver.laserToOptical(safeFloor, safeCeiling, cfg.laserCurveMode);

        if (m == null || !m.valid) {
            return buildResult(1.0, 1.0, 1.0, false, 0.0, false, safeCeiling, safeFloor, isHdr, cfg);
        }

        // 1. Linearize pre-LUT scene stats (PQ normalized to measuredPeakNits in HDR10, gamma 2.2 in SDR)
        double yApl = clamp01(m.linearAplPct / 100.0);
        double yP90 = pctToLinear(m.p90LumaPct, isHdr, cfg.measuredPeakNits);
        double yP95 = pctToLinear(m.p95LumaPct, isHdr, cfg.measuredPeakNits);
        double yP995 = pctToLinear(m.p995LumaPct, isHdr, cfg.measuredPeakNits);

        // Peak-RGB chroma headroom excess protection (zero change on neutral scenes)
        double yP95Peak = (m.p95PeakRgbPct > 0.0)
                ? pctToLinear(m.p95PeakRgbPct, isHdr, cfg.measuredPeakNits) : yP95;
        double yP995Peak = (m.p995PeakRgbPct > 0.0)
                ? pctToLinear(m.p995PeakRgbPct, isHdr, cfg.measuredPeakNits) : yP995;
        double yP95Eff = yP95 + 0.55 * Math.max(0.0, yP95Peak - yP95);
        double yP995Eff = yP995 + 0.45 * Math.max(0.0, yP995Peak - yP995);

        double yMass = isHdr
                ? (0.55 * yApl + 0.45 * yP90)
                : (0.45 * yApl + 0.55 * yP90);

        double yDemand;
        double yFullScale;
        switch (cfg.dimmingStrength(isHdr)) {
            case ConfigStore.STRENGTH_SUBTLE:
                yDemand = 0.55 * yMass + 0.30 * yP95Eff + 0.15 * yP995Eff;
                yFullScale = 0.30;
                break;
            case ConfigStore.STRENGTH_DEEP:
                yDemand = 0.85 * yMass + 0.15 * yP95Eff;
                if (m.bimodalScore > 0.14 && yP995Eff > 0.40) {
                    yDemand += 0.025 * yP995Eff;
                }
                yFullScale = 0.20;
                break;
            default: // STRENGTH_CINEMA
                yDemand = 0.72 * yMass + 0.28 * yP95Eff;
                if (m.bimodalScore > 0.12 && yP995Eff > 0.35) {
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
        double norm = clamp01(yDemand / yFullScale);
        double lRaw = effectiveFloor + (1.0 - effectiveFloor) * Math.pow(norm, 0.58);
        lRaw = clamp(lRaw, effectiveFloor, 1.0);

        // 2. First frame initialization
        if (smoothedL < 0.0) {
            smoothedL = lRaw;
            lastTickMs = nowMs;
            staticHoldStartMs = (!m.shotCutDetected && m.sceneDiffPct <= STATIC_DIFF_THRESH) ? nowMs : -1L;
            pushDemand(yDemand);
            return buildResult(lRaw, smoothedL, yDemand, false, 0.0, false, safeCeiling, safeFloor, isHdr, cfg);
        }

        double dtMs = (lastTickMs > 0L && nowMs > lastTickMs)
                ? Math.min(250.0, (double) (nowMs - lastTickMs))
                : 66.0;
        lastTickMs = nowMs;

        // 3. Static UI Hold (menus/pause freeze dimming so OSD stays stable while live LUT sliders still work)
        boolean staticHold = false;
        if (!m.shotCutDetected && m.sceneDiffPct <= STATIC_DIFF_THRESH) {
            if (staticHoldStartMs < 0L) staticHoldStartMs = nowMs;
            if ((nowMs - staticHoldStartMs) >= STATIC_HOLD_DELAY_MS) {
                staticHold = true;
            }
        } else {
            staticHoldStartMs = -1L;
        }

        // 4. 2-frame shot-cut confirmation + variance-adaptive anti-pump
        double relDiff = (lRaw - smoothedL) / Math.max(0.01, smoothedL);
        int dir = relDiff > CUT_MIN_STEP_REL ? 1 : (relDiff < -CUT_MIN_STEP_REL ? -1 : 0);

        if (pendingCut) {
            if (dir == pendingCutDir && dir != 0) {
                // Confirmed across 2 consecutive frames -> fast cut window + reset variance memory
                cutModeUntilMs = nowMs + CUT_ACTIVE_WINDOW_MS;
                demandRingCount = 0;
                demandRingPos = 0;
            }
            pendingCut = false;
            pendingCutDir = 0;
        }
        if (m.shotCutDetected && dir != 0) {
            pendingCut = true;
            pendingCutDir = dir;
        }

        pushDemand(yDemand);
        double antiPump = computeVarianceAntiPump();
        boolean inCutWindow = (nowMs <= cutModeUntilMs);

        // Adaptive hysteresis deadband on steady non-cut shots (2.5%..4.5%)
        double effectiveHyst = HYSTERESIS_REL + 0.020 * antiPump;
        double lEffectiveTarget = lRaw;
        if (!inCutWindow && !pendingCut) {
            if (Math.abs(relDiff) < effectiveHyst && lRaw < 0.995 && lRaw > effectiveFloor + 0.002) {
                lEffectiveTarget = smoothedL;
            }
        }

        // 5. Perceptual log-domain temporal slew + Weber JND steady rate limiter
        if (!staticHold && Math.abs(lEffectiveTarget - smoothedL) > 1e-4) {
            boolean goingUp = lEffectiveTarget > smoothedL;
            double tauUp = inCutWindow ? TAU_UP_CUT_MS : (TAU_UP_STEADY_MS + 440.0 * antiPump);
            double tauDown = inCutWindow ? TAU_DOWN_CUT_MS : (TAU_DOWN_STEADY_MS + 1600.0 * antiPump);
            double tau = goingUp ? tauUp : tauDown;
            double alpha = 1.0 - Math.exp(-dtMs / tau);
            double logCur = Math.log(Math.max(0.003, smoothedL));
            double logTgt = Math.log(Math.max(0.003, lEffectiveTarget));
            double deltaLog = alpha * (logTgt - logCur);
            if (!inCutWindow) {
                double dtSec = dtMs / 1000.0;
                deltaLog = clamp(deltaLog,
                        -MAX_LOG_SLEW_DOWN_PER_SEC * dtSec,
                        MAX_LOG_SLEW_UP_PER_SEC * dtSec);
            }
            smoothedL = Math.exp(logCur + deltaLog);
            smoothedL = clamp(smoothedL, effectiveFloor, 1.0);
        }

        return buildResult(lRaw, smoothedL, yDemand, inCutWindow, antiPump, staticHold,
                safeCeiling, safeFloor, isHdr, cfg);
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
        double peak = Math.max(50.0, (double) measuredPeakNits);
        return Math.min(1.0, VssLumaCapture.pqCodeToNits(norm) / peak);
    }

    private static StepResult buildResult(
            double targetL,
            double smoothedL,
            double yDemand,
            boolean fastCutActive,
            double varianceAntiPumpFactor,
            boolean staticUiHold,
            int ceilingLaser,
            int floorLaser,
            boolean isHdr,
            ConfigStore.Settings cfg
    ) {
        int laser = DynamicLutSolver.opticalToLaser(smoothedL, ceilingLaser, floorLaser, cfg.laserCurveMode);
        double appliedL = DynamicLutSolver.laserToOptical(laser, ceilingLaser, cfg.laserCurveMode);

        DynamicLutSolver.Result lutRes = DynamicLutSolver.solve(
                appliedL,
                cfg.lutCompEnabled(isHdr),
                cfg.maxLinearGain(isHdr),
                cfg.highlightKneePct(isHdr) / 100.0,
                cfg.shadowExpansion(isHdr),
                isHdr,
                cfg.lowEndLutLiftPct(isHdr),
                isHdr ? ConfigStore.SDR_LUT_KNEE_COMP : cfg.sdrLutMode
        );

        StepResult out = new StepResult();
        out.targetLaser = laser;
        out.targetOpticalRatio = targetL;
        out.appliedOpticalRatio = appliedL;
        out.sceneDemandY = yDemand;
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
