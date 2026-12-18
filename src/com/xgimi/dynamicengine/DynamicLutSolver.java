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

    private static char[] buildIdentityLutInternal() {
        char[] out = new char[LUT_SIZE];
        for (int i = 0; i < LUT_SIZE; i++) {
            out[i] = (char) Math.round((MAX_LUT_VAL * i) / 255.0);
        }
        out[0] = 0;
        out[255] = MAX_LUT_VAL;
        return out;
    }

    /** Maps a hardware laser command [3..ceilingLaser] to true normalized optical output. */
    public static double laserToOptical(int laser, int ceilingLaser, int curveMode) {
        int safeCeiling = Math.max(XgimiHardwareBridge.FINE_MIN_LASER, ceilingLaser);
        double c = clamp((double) laser / (double) safeCeiling, 0.001, 1.0);
        if (curveMode == ConfigStore.LASER_CURVE_LINEAR) {
            return c;
        }
        double knee = (curveMode == ConfigStore.LASER_CURVE_DEEP_DIODE) ? 0.18 : 0.14;
        double alpha = (curveMode == ConfigStore.LASER_CURVE_DEEP_DIODE) ? 0.38 : 0.22;
        if (c >= knee) {
            return c;
        }
        double roll = 1.0 - alpha * (1.0 - c / knee);
        return clamp(c * roll, 0.0015, 1.0);
    }

    /** Inverts laserToOptical via binary search so commanded laser matches desired optical light. */
    public static int opticalToLaser(double targetOptical, int ceilingLaser, int floorLaser, int curveMode) {
        int safeCeiling = Math.max(XgimiHardwareBridge.FINE_MIN_LASER, ceilingLaser);
        int safeFloor = Math.max(XgimiHardwareBridge.FINE_MIN_LASER, Math.min(safeCeiling, floorLaser));
        if (curveMode == ConfigStore.LASER_CURVE_LINEAR) {
            int l = (int) Math.round(clamp(targetOptical, 0.0, 1.0) * safeCeiling);
            return Math.max(safeFloor, Math.min(safeCeiling, l));
        }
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
        double safeL = clamp(opticalLevelL, 0.003, 1.0);
        double safeMaxGain = clamp(maxLinearGain, 1.0, 12.0);
        double knee = clamp(kneeNorm, 0.50, 0.92);
        int safeLowLift = ConfigStore.clamp(lowEndLutLiftPct,
                ConfigStore.LOW_END_LUT_MIN, ConfigStore.LOW_END_LUT_MAX);

        if (!compEnabled) {
            return new Result(buildIdentityLut(), safeL, 1.0, 1.0, 1.0, true);
        }

        double linearGain = Math.min(safeMaxGain, 1.0 / safeL);
        if (linearGain < 1.001 && shadowExpand == ConfigStore.SHADOW_OFF && safeLowLift == 0) {
            return new Result(buildIdentityLut(), safeL, 1.0, 1.0, 1.0, true);
        }

        boolean useDynGamma = !isHdr && sdrLutMode == ConfigStore.SDR_LUT_DYNAMIC_GAMMA;
        double s = useDynGamma ? 1.0 : Math.pow(linearGain, 1.0 / PANEL_GAMMA);
        double dynGamma = useDynGamma
                ? clamp(PANEL_GAMMA - Math.log(linearGain) / Math.log(1.0 / 0.18), 1.45, PANEL_GAMMA)
                : PANEL_GAMMA;
        double gammaExp = dynGamma / PANEL_GAMMA;

        double shadowCoeff = shadowStrengthFactor(shadowExpand) * clamp((1.0 - safeL) * 2.0, 0.0, 1.0);
        double lowLiftCoeff = (safeLowLift / 20.0) * 0.65;
        if ((!useDynGamma && s < 1.001 || useDynGamma && gammaExp >= 0.999)
                && shadowCoeff < 1e-4 && safeLowLift == 0) {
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
            if (safeLowLift != 0) {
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

    private static double smoothstep(double e0, double e1, double x) {
        double t = clamp((x - e0) / (e1 - e0), 0.0, 1.0);
        return t * t * (3.0 - 2.0 * t);
    }

    private static double clamp(double v, double lo, double hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }
}
