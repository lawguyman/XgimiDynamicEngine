package com.xgimi.dynamicengine;

import java.util.Arrays;

/**
 * Pure, stateless solver for the 256-point, 12-bit (0..4095) MediaTek gamma LUT.
 *
 * Given a normalized optical laser+iris level L in (0, 1], produces a strictly monotonic
 * compensating LUT that:
 *  1. Keeps luminance invariant below the highlight knee: (out/4095)^gamma * L == (in/255)^gamma
 *  2. Uses a C1-continuous rational shoulder above the knee so highlights smoothly compress up to
 *     4095 without hard clipping or gradient creases
 *  3. Optionally applies dark-toe shadow expansion (<14% code range) weighted by dimming depth
 *     while pinning code 0 strictly to 0 (and protecting HDR10 near-black codes)
 */
public final class DynamicLutSolver {

    public static final int LUT_SIZE = 256;
    public static final int MAX_LUT_VAL = 4095;
    public static final double PANEL_GAMMA = 2.2;

    private static final double SHADOW_WIDTH = 0.06;
    private static final double SHADOW_END_NORM = 1.0 * Math.exp(-1.0 / SHADOW_WIDTH);

    private static final char[] IDENTITY_LUT = buildIdentityLutInternal();

    private DynamicLutSolver() {}

    public static final class Result {
        public final char[] lut;
        public final double opticalLevel;
        public final double linearGain;
        public final double codeScale;
        public final double effectiveKnee;
        public final boolean isIdentity;

        public Result(char[] lut, double opticalLevel, double linearGain,
                      double codeScale, double effectiveKnee, boolean isIdentity) {
            this.lut = lut;
            this.opticalLevel = opticalLevel;
            this.linearGain = linearGain;
            this.codeScale = codeScale;
            this.effectiveKnee = effectiveKnee;
            this.isIdentity = isIdentity;
        }
    }

    public static char[] buildIdentityLut() {
        return Arrays.copyOf(IDENTITY_LUT, LUT_SIZE);
    }

    static char[] sharedIdentityLut() {
        return IDENTITY_LUT;
    }

    private static char[] buildIdentityLutInternal() {
        char[] out = new char[LUT_SIZE];
        for (int i = 0; i < LUT_SIZE; i++) {
            out[i] = (char) Math.round((MAX_LUT_VAL * i) / 255.0);
        }
        out[0] = 0;
        out[255] = MAX_LUT_VAL;
        return out;
    }

    /**
     * Exact H0063 (Titan Noir Max) normalized optical output at FINE_MIN_LASER=3 relative to 1000,
     * derived from /mnt/vendor/xgimiconfig/H0063/whitebalance/tempcoeff.json and live RGB DAC sweep
     * ([712,426,561] at 1000 -> [344,164,229] at 3, true lasing threshold [179,58,79]).
     */
    public static final double TITAN_NOIR_OPTICAL_FLOOR = 0.334;

    public static double opticalFloorForCurve(int curveMode) {
        switch (curveMode) {
            case ConfigStore.LASER_CURVE_LINEAR: return 0.380;
            case ConfigStore.LASER_CURVE_DEEP_DIODE: return 0.280;
            default: return TITAN_NOIR_OPTICAL_FLOOR;
        }
    }

    /** Maps a hardware laser command [3..ceilingLaser] to true normalized optical output. */
    public static double laserToOptical(int laser, int ceilingLaser, int curveMode) {
        int safeCeiling = Math.max(XgimiHardwareBridge.FINE_MIN_LASER,
                Math.min(XgimiHardwareBridge.FINE_MAX_LASER, ceilingLaser));
        int safeLaser = Math.max(0, Math.min(safeCeiling, laser));
        double lMin = opticalFloorForCurve(curveMode);
        double absLaser = lMin + (1.0 - lMin) * ((double) safeLaser / (double) XgimiHardwareBridge.FINE_MAX_LASER);
        double absCeil = lMin + (1.0 - lMin) * ((double) safeCeiling / (double) XgimiHardwareBridge.FINE_MAX_LASER);
        return clamp(absLaser / Math.max(1e-6, absCeil), 0.003, 1.0);
    }

    /** Inverts laserToOptical via binary search so commanded laser matches desired optical light. */
    public static int opticalToLaser(double targetOptical, int ceilingLaser, int floorLaser, int curveMode) {
        int safeCeiling = Math.max(XgimiHardwareBridge.FINE_MIN_LASER,
                Math.min(XgimiHardwareBridge.FINE_MAX_LASER, ceilingLaser));
        int safeFloor = Math.max(XgimiHardwareBridge.FINE_MIN_LASER, Math.min(safeCeiling, floorLaser));
        double tgt = clamp(targetOptical, laserToOptical(safeFloor, safeCeiling, curveMode), 1.0);
        int lo = safeFloor;
        int hi = safeCeiling;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (laserToOptical(mid, safeCeiling, curveMode) < tgt) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        if (lo > safeFloor) {
            double dHi = Math.abs(laserToOptical(lo, safeCeiling, curveMode) - tgt);
            double dLo = Math.abs(laserToOptical(lo - 1, safeCeiling, curveMode) - tgt);
            if (dLo < dHi) return lo - 1;
        }
        return lo;
    }

    public static double shadowStrengthFactor(int shadowExpansion) {
        switch (shadowExpansion) {
            case ConfigStore.SHADOW_LOW: return 0.10;
            case ConfigStore.SHADOW_MED: return 0.20;
            case ConfigStore.SHADOW_HIGH: return 0.32;
            default: return 0.0;
        }
    }

    /**
     * Solves the exact 256-point 12-bit LUT for the given optical dimming state.
     *
     * @param opticalLevelL  Normalized active laser output in (0, 1] (appliedLaser / ceilingLaser)
     * @param compEnabled    Whether inverse-gamma compensation is active (if false -> identity LUT)
     * @param maxLinearGain  Max allowed digital linear gain (e.g. 4.0..8.0) to limit shadow noise
     * @param kneeNorm       Normalized highlight shoulder knee (e.g. 0.65, 0.75, 0.85)
     * @param shadowExpand   ConfigStore.SHADOW_OFF..HIGH
     * @param isHdr          True during HDR10/HLG playback (protects 1..2 IRE floor from lifting)
     */
    public static Result solve(
            double opticalLevelL,
            boolean compEnabled,
            double maxLinearGain,
            double kneeNorm,
            int shadowExpand,
            boolean isHdr
    ) {
        return solve(opticalLevelL, compEnabled, maxLinearGain, kneeNorm, shadowExpand, isHdr, 0);
    }

    /**
     * Solves the exact 256-point 12-bit LUT for the given optical dimming state plus
     * an independent low-percentage toe brightness trim [-20..+20].
     */
    public static Result solve(
            double opticalLevelL,
            boolean compEnabled,
            double maxLinearGain,
            double kneeNorm,
            int shadowExpand,
            boolean isHdr,
            int lowEndLutLiftPct
    ) {
        return solve(opticalLevelL, compEnabled, maxLinearGain, kneeNorm, shadowExpand,
                isHdr, lowEndLutLiftPct, ConfigStore.SDR_LUT_KNEE_COMP);
    }

    /**
     * Solves the exact 256-point 12-bit LUT for the given optical dimming state,
     * optional SDR Conventional Dynamic Gamma (pure power-law without highlight knee),
     * and independent low-percentage toe brightness trim [-20..+20].
     */
    public static Result solve(
            double opticalLevelL,
            boolean compEnabled,
            double maxLinearGain,
            double kneeNorm,
            int shadowExpand,
            boolean isHdr,
            int lowEndLutLiftPct,
            int sdrLutMode
    ) {
        return solve(opticalLevelL, compEnabled, maxLinearGain, kneeNorm, shadowExpand,
                isHdr, lowEndLutLiftPct, sdrLutMode, ConfigStore.KNEE_MODE_ADAPTIVE, 0.50, 170);
    }

    /**
     * Solves the exact 256-point 12-bit LUT supporting both Adaptive (LUT-headroom) knee
     * and Manual (input-space X-axis %) knee with automatic deep-dim safety clamping.
     */
    public static Result solve(
            double opticalLevelL,
            boolean compEnabled,
            double maxLinearGain,
            double kneeNorm,
            int shadowExpand,
            boolean isHdr,
            int lowEndLutLiftPct,
            int sdrLutMode,
            int kneeMode,
            double manualKneeInputNorm,
            int measuredPeakNits
    ) {
        return solve(opticalLevelL, compEnabled, maxLinearGain, kneeNorm, shadowExpand,
                isHdr, lowEndLutLiftPct, sdrLutMode, kneeMode, manualKneeInputNorm,
                measuredPeakNits, ConfigStore.TOE_MODE_CONSTANT);
    }

    /**
     * Solves the exact 256-point 12-bit LUT supporting Adaptive/Manual knee and
     * Constant (all scenes) vs. Dynamic (dark scenes only) shadow toe shaping.
     */
    public static Result solve(
            double opticalLevelL,
            boolean compEnabled,
            double maxLinearGain,
            double kneeNorm,
            int shadowExpand,
            boolean isHdr,
            int lowEndLutLiftPct,
            int sdrLutMode,
            int kneeMode,
            double manualKneeInputNorm,
            int measuredPeakNits,
            int toeMode
    ) {
        return solve(opticalLevelL, compEnabled, maxLinearGain, kneeNorm, shadowExpand,
                isHdr, lowEndLutLiftPct, sdrLutMode, kneeMode, manualKneeInputNorm,
                measuredPeakNits, toeMode, false);
    }

    /**
     * Solves the exact 256-point 12-bit LUT with optional Dolby Vision / HDR10+ upstream
     * dynamic tone-mapping highlight protection (gentler/higher adaptive knee).
     */
    public static Result solve(
            double opticalLevelL,
            boolean compEnabled,
            double maxLinearGain,
            double kneeNorm,
            int shadowExpand,
            boolean isHdr,
            int lowEndLutLiftPct,
            int sdrLutMode,
            int kneeMode,
            double manualKneeInputNorm,
            int measuredPeakNits,
            int toeMode,
            boolean isDynamicHdr
    ) {
        double safeL = clamp(opticalLevelL, 0.003, 1.0);
        double safeMaxGain = clamp(maxLinearGain, 1.0, 12.0);
        double knee = clamp(kneeNorm, 0.50, 0.92);
        int safeLowLift = ConfigStore.clamp(lowEndLutLiftPct,
                ConfigStore.LOW_END_LUT_MIN, ConfigStore.LOW_END_LUT_MAX);

        if (!compEnabled) {
            return new Result(buildIdentityLut(), safeL, 1.0, 1.0, 1.0, true);
        }

        double toeScale = (toeMode == ConfigStore.TOE_MODE_DYNAMIC)
                ? clamp((1.0 - safeL) * 2.0, 0.0, 1.0)
                : 1.0;
        double lowLiftCoeff = (safeLowLift / 20.0) * 0.65 * toeScale;

        double linearGain = Math.min(safeMaxGain, 1.0 / safeL);
        if (linearGain < 1.001 && shadowExpand == ConfigStore.SHADOW_OFF && Math.abs(lowLiftCoeff) < 1e-4) {
            return new Result(buildIdentityLut(), safeL, 1.0, 1.0, 1.0, true);
        }

        boolean useDynGamma = !isHdr && sdrLutMode == ConfigStore.SDR_LUT_DYNAMIC_GAMMA;
        double s = useDynGamma ? 1.0 : Math.pow(linearGain, 1.0 / PANEL_GAMMA);
        if (!useDynGamma && s > 1.0005 && kneeMode == ConfigStore.KNEE_MODE_MANUAL_INPUT) {
            double xIn = clamp(manualKneeInputNorm, 0.25, 0.85);
            double dKnee;
            if (!isHdr) {
                dKnee = xIn;
            } else {
                double peak = Math.max(15.0, (double) measuredPeakNits);
                double nitsAtX = Math.min(peak, VssLumaCapture.pqCodeToNits(xIn));
                dKnee = Math.pow(clamp(nitsAtX / peak, 0.0, 1.0), 1.0 / PANEL_GAMMA);
            }
            knee = clamp(s * dKnee, 0.20, 0.92);
        } else if (isHdr && !useDynGamma && kneeMode == ConfigStore.KNEE_MODE_ADAPTIVE) {
            if (isDynamicHdr) {
                // Dolby Vision / HDR10+ already tone-map per-scene upstream; keep knee higher
                // so our compensating LUT never double-compresses highlights.
                knee = clamp(knee + 0.08, knee, 0.90);
            } else if (s > 1.35) {
                double deepFrac = clamp((s - 1.35) / 1.15, 0.0, 1.0);
                knee = clamp(knee - 0.16 * deepFrac, 0.45, knee);
            }
        }
        double dynGamma = useDynGamma
                ? clamp(PANEL_GAMMA - Math.log(linearGain) / Math.log(1.0 / 0.18), 1.45, PANEL_GAMMA)
                : PANEL_GAMMA;
        double gammaExp = dynGamma / PANEL_GAMMA;

        double shadowCoeff = shadowStrengthFactor(shadowExpand) * clamp((1.0 - safeL) * 2.0, 0.0, 1.0);
        if ((!useDynGamma && s < 1.001 || useDynGamma && gammaExp >= 0.999)
                && shadowCoeff < 1e-4 && Math.abs(lowLiftCoeff) < 1e-4) {
            return new Result(buildIdentityLut(), safeL, 1.0, 1.0, 1.0, true);
        }

        char[] lut = new char[LUT_SIZE];
        lut[0] = 0;

        for (int i = 1; i < LUT_SIZE - 1; i++) {
            double x = i / 255.0;

            // Optional monotonic dark-toe shadow expansion that vanishes at x=0 and x=1
            double xShaped = x;
            if (shadowCoeff > 1e-5) {
                double rawBump = x * Math.exp(-x / SHADOW_WIDTH) - x * SHADOW_END_NORM;
                if (rawBump > 0.0) {
                    // In HDR, softly fade expansion over 0..2% code range so black floor stays inky
                    double hdrGuard = isHdr ? smoothstep(0.0, 0.02, x) : 1.0;
                    xShaped = x + shadowCoeff * hdrGuard * rawBump;
                }
            }
            if (Math.abs(lowLiftCoeff) > 1e-5) {
                double toeEnv = x * Math.exp(-Math.pow(x / 0.09, 1.35));
                xShaped += lowLiftCoeff * toeEnv;
            }
            xShaped = clamp(xShaped, 0.0, 1.0);

            double y;
            if (useDynGamma) {
                y = clamp(Math.pow(xShaped, gammaExp), 0.0, 1.0);
            } else {
                double u = s * xShaped;
                if (s <= 1.0005 || u <= knee) {
                    y = clamp(u, 0.0, 1.0);
                } else {
                    // Rational C1-continuous shoulder mapping [knee, s] -> [knee, 1.0]
                    // Guarantees y(knee)=knee, dy/du|_{knee}=1.0, y(s)=1.0, and dy/du > 0 everywhere.
                    double spanIn = s - knee;
                    double spanOut = 1.0 - knee;
                    double t = clamp((u - knee) / spanIn, 0.0, 1.0);
                    double m = spanIn / spanOut;
                    y = knee + spanOut * ((m * t) / (1.0 + (m - 1.0) * t));
                }
            }

            int q = (int) Math.round(clamp(y, 0.0, 1.0) * MAX_LUT_VAL);
            if (q < lut[i - 1]) q = lut[i - 1];
            if (q > MAX_LUT_VAL) q = MAX_LUT_VAL;
            lut[i] = (char) q;
        }

        lut[LUT_SIZE - 1] = MAX_LUT_VAL;
        for (int i = LUT_SIZE - 2; i >= 1; i--) {
            if (lut[i] > lut[i + 1]) lut[i] = lut[i + 1];
        }

        return new Result(lut, safeL, linearGain, s, useDynGamma ? 1.0 : knee, false);
    }

    /** Samples 65 evenly spaced points [0, 4, 8, ..., 252, 255] of the active 256-pt LUT for Web UI curve rendering. */
    public static int[] sampleLutCurve65(char[] lut) {
        int[] pts = new int[65];
        char[] src = (lut != null && lut.length == LUT_SIZE) ? lut : IDENTITY_LUT;
        for (int i = 0; i < 64; i++) {
            pts[i] = src[i << 2];
        }
        pts[64] = src[LUT_SIZE - 1];
        return pts;
    }

    /** Samples exact codes [0..15] for high-precision 0..20% toe zoom rendering in the Web App. */
    public static int[] sampleLutLow16(char[] lut) {
        int[] pts = new int[16];
        char[] src = (lut != null && lut.length == LUT_SIZE) ? lut : IDENTITY_LUT;
        for (int i = 0; i < 16; i++) {
            pts[i] = src[i];
        }
        return pts;
    }

    /**
     * Blends an active compensation LUT toward linear identity by scale in [0, 1]
     * (used during FFTB fade-out/fade-in so wake from hwMin=3 never flashes highlights).
     */
    public static char[] blendWithIdentity(char[] activeLut, double scale) {
        if (activeLut == null || activeLut.length != LUT_SIZE) return buildIdentityLut();
        double w = clamp(scale, 0.0, 1.0);
        if (w >= 0.999) return activeLut;
        if (w <= 0.001) return buildIdentityLut();

        char[] out = new char[LUT_SIZE];
        out[0] = 0;
        for (int i = 1; i < LUT_SIZE - 1; i++) {
            double v = IDENTITY_LUT[i] + w * (activeLut[i] - IDENTITY_LUT[i]);
            int q = (int) Math.round(v);
            if (q < out[i - 1]) q = out[i - 1];
            if (q > MAX_LUT_VAL) q = MAX_LUT_VAL;
            out[i] = (char) q;
        }
        out[LUT_SIZE - 1] = MAX_LUT_VAL;
        return out;
    }

    /**
     * Builds a 256-entry 8-bit inverse LUT (post-LUT 0..255 -> pre-LUT 0..255) in O(256) time.
     * Prevents closed-loop brightness pumping if VSSCapture ever falls back to post-LUT MAIN.
     */
    public static void buildInverseLut256(char[] forwardLut, int[] outInv256) {
        if (outInv256 == null || outInv256.length < LUT_SIZE) return;
        if (forwardLut == null || forwardLut.length != LUT_SIZE) {
            for (int v = 0; v < LUT_SIZE; v++) outInv256[v] = v;
            return;
        }
        int idx = 0;
        for (int v = 0; v < LUT_SIZE; v++) {
            int target12 = (v * MAX_LUT_VAL + 127) / 255;
            while (idx < LUT_SIZE - 1 && forwardLut[idx + 1] < target12) {
                idx++;
            }
            if (idx < LUT_SIZE - 1) {
                int d0 = Math.abs(target12 - forwardLut[idx]);
                int d1 = Math.abs(forwardLut[idx + 1] - target12);
                outInv256[v] = (d1 < d0) ? (idx + 1) : idx;
            } else {
                outInv256[v] = LUT_SIZE - 1;
            }
        }
        outInv256[0] = 0;
        outInv256[LUT_SIZE - 1] = LUT_SIZE - 1;
    }

    /** Computes low-laser RGB trim blend weight [0..1] (active below 250/1000). */
    public static double lowLaserTrimBlend(int targetLaser) {
        if (targetLaser <= 0 || targetLaser >= 250) return 0.0;
        if (targetLaser <= 30) return 1.0;
        if (targetLaser <= 100) return 1.0 - 0.35 * ((targetLaser - 30.0) / 70.0);
        return 0.65 * ((250.0 - targetLaser) / 150.0);
    }

    /** Collision-free bit-packed hash for low-laser RGB white-point trim state. */
    public static int computeRgbTrimHash(int trimRPct, int trimGPct, int trimBPct, int trimMode, int targetLaser) {
        if (trimRPct == 0 && trimGPct == 0 && trimBPct == 0) return 0;
        int blendQ = (int) Math.round(lowLaserTrimBlend(targetLaser) * 100.0);
        if (blendQ <= 0) return 0;
        return (1 << 25)
                | ((trimMode & 1) << 24)
                | (((trimRPct + 16) & 0x1F) << 17)
                | (((trimGPct + 16) & 0x1F) << 12)
                | (((trimBPct + 16) & 0x1F) << 7)
                | (blendQ & 0x7F);
    }

    /**
     * Applies white-point normalized per-channel RGB balance trim into pre-allocated buffers.
     * Normalizing by max(1.0, gR, gG, gB) ensures all scales <= 1.0 so channels never clip early
     * at 4095 or violate monotonicity, while preserving exact R:G:B ratios and Shadow-Bias weighting.
     */
    public static boolean applyRgbTrim(
            char[] src,
            int trimRPct,
            int trimGPct,
            int trimBPct,
            int trimMode,
            int targetLaser,
            char[] outR,
            char[] outG,
            char[] outB
    ) {
        if (trimRPct == 0 && trimGPct == 0 && trimBPct == 0) return false;
        double blend = lowLaserTrimBlend(targetLaser);
        if (blend < 0.005) return false;

        boolean shadowBias = (trimMode == ConfigStore.TRIM_MODE_SHADOW_BIAS);
        double adjR = (trimRPct / 100.0) * blend;
        double adjG = (trimGPct / 100.0) * blend;
        double adjB = (trimBPct / 100.0) * blend;
        if (Math.abs(adjR) < 0.0005 && Math.abs(adjG) < 0.0005 && Math.abs(adjB) < 0.0005) {
            return false;
        }

        outR[0] = 0;
        outG[0] = 0;
        outB[0] = 0;
        for (int i = 1; i < LUT_SIZE; i++) {
            double w = shadowBias ? (0.35 + 0.65 * (1.0 - (i / 255.0))) : 1.0;
            double gR = Math.max(0.5, 1.0 + adjR * w);
            double gG = Math.max(0.5, 1.0 + adjG * w);
            double gB = Math.max(0.5, 1.0 + adjB * w);
            double maxG = Math.max(1.0, Math.max(gR, Math.max(gG, gB)));
            double sR = gR / maxG;
            double sG = gG / maxG;
            double sB = gB / maxG;
            int base = src[i];
            int qr = (int) Math.round(base * sR);
            int qg = (int) Math.round(base * sG);
            int qb = (int) Math.round(base * sB);
            if (qr < outR[i - 1]) qr = outR[i - 1];
            if (qg < outG[i - 1]) qg = outG[i - 1];
            if (qb < outB[i - 1]) qb = outB[i - 1];
            outR[i] = (char) Math.min(MAX_LUT_VAL, qr);
            outG[i] = (char) Math.min(MAX_LUT_VAL, qg);
            outB[i] = (char) Math.min(MAX_LUT_VAL, qb);
        }
        return true;
    }

    private static double smoothstep(double e0, double e1, double x) {
        double t = clamp((x - e0) / (e1 - e0), 0.0, 1.0);
        return t * t * (3.0 - 2.0 * t);
    }

    private static double clamp(double v, double lo, double hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }
}
