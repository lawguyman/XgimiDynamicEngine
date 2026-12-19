package com.xgimi.dynamicengine;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Pure-JVM unit tests for DynamicLutSolver, JointLaserGammaEngine, and FftbEngine.
 * Covers mathematical invariants (black/white pins, monotonicity, L*G=1 invariance,
 * C1 shoulder continuity), anti-pump/cut-confirmation, HDR10/SDR behavior, and FFTB safety.
 */
public final class DynamicEngineUnitTests {

    private static int passed = 0;
    private static int failed = 0;

    public static void main(String[] args) {
        testLutIdentity();
        testLutEndpointsAndMonotonicity();
        testLutLuminanceInvarianceAndShoulder();
        testLutShadowExpansion();
        testLutBlendWithIdentity();
        testLutDiodeCurvesAndPqNits();
        testLutLowEndLiftSlider();
        testLutSdrDynamicGammaMode();
        testLutManualInputKneeMode();
        testLutWhitePointRgbTrimAndInverse();

        testEngineBrightScene();
        testEngineDarkAndBimodalScenes();
        testEngineShotCutConfirmationVsFlash();
        testTransitionSpeedModesAndAntiPump();
        testEngineHysteresisAntiPump();
        testEngineHdrDarkScene();
        testEngineChromaFogAntiPumpJndStaticHold();
        testEngineSeparateSdrAndHdrProfiles();
        testEngineOpticalScatterGuardSubtitleCapAndRecovery();

        testFftbFadeAndZeroDebounceWake();
        testFftbGradualFadeDurations();
        testFftbStaticHoldExemption();
        testFftbStaleFailsafe();
        testFftbBriefBlackAndAbort();
        testStaticHoldWaitsForTarget();
        testSubtitleCapEases();
        testSignalState();
        testSeparateSpeeds();
        testAdvanceBetweenFrames();
        testOutputPump();
        testPresetsAndBackup();

        testVssCaptureInterleavedAndSubtitleUnmask();
        testWebControlServerAuthAndApi();

        System.out.printf(Locale.US, "\nSUMMARY: %d passed, %d failed\n", passed, failed);
        if (failed > 0) System.exit(1);
    }

    private static void check(String name, boolean cond) {
        if (cond) {
            passed++;
        } else {
            failed++;
            System.out.println("FAIL: " + name);
        }
    }

    // ------------------------------------------------------------------
    // DynamicLutSolver tests
    // ------------------------------------------------------------------

    private static void testLutIdentity() {
        DynamicLutSolver.Result r1 = DynamicLutSolver.solve(1.0, true, 6.0, 0.75, ConfigStore.SHADOW_OFF, false);
        check("identity L=1.0 flag", r1.isIdentity);
        check("identity L=1.0 endpoints", r1.lut[0] == 0 && r1.lut[255] == 4095);
        for (int i = 0; i < 256; i++) {
            int expected = (int) Math.round(4095.0 * i / 255.0);
            if (Math.abs(r1.lut[i] - expected) > 1) {
                check("identity L=1.0 exact step " + i, false);
                return;
            }
        }
        check("identity L=1.0 exact linear", true);

        DynamicLutSolver.Result rOff = DynamicLutSolver.solve(0.20, false, 6.0, 0.75, ConfigStore.SHADOW_HIGH, true);
        check("compDisabled returns identity", rOff.isIdentity && rOff.lut[128] == r1.lut[128]);
    }

    private static void testLutEndpointsAndMonotonicity() {
        double[] levels = { 0.005, 0.025, 0.10, 0.25, 0.50, 0.85, 1.0 };
        double[] knees = { 0.65, 0.75, 0.85 };
        int[] shadows = { ConfigStore.SHADOW_OFF, ConfigStore.SHADOW_LOW, ConfigStore.SHADOW_MED, ConfigStore.SHADOW_HIGH };
        boolean[] hdrFlags = { false, true };

        boolean allEndpointsOk = true;
        boolean allMonotonicOk = true;
        for (double L : levels) {
            for (double knee : knees) {
                for (int sh : shadows) {
                    for (boolean hdr : hdrFlags) {
                        DynamicLutSolver.Result res = DynamicLutSolver.solve(L, true, 6.0, knee, sh, hdr);
                        if (res.lut[0] != 0 || res.lut[255] != 4095) {
                            allEndpointsOk = false;
                        }
                        for (int i = 1; i < 256; i++) {
                            if (res.lut[i] < res.lut[i - 1]) {
                                allMonotonicOk = false;
                            }
                        }
                    }
                }
            }
        }
        check("lut[0]==0 && lut[255]==4095 across all regimes", allEndpointsOk);
        check("monotonic non-decreasing across all regimes", allMonotonicOk);
    }

    private static void testLutLuminanceInvarianceAndShoulder() {
        // L = 0.25 -> G = 4.0 (below maxGain 6.0), knee = 0.75, no shadow boost
        double L = 0.25;
        DynamicLutSolver.Result res = DynamicLutSolver.solve(L, true, 6.0, 0.75, ConfigStore.SHADOW_OFF, false);
        check("L=0.25 linearGain == 4.0", Math.abs(res.linearGain - 4.0) < 1e-6);

        // At i=64 (x = 64/255 = 0.251): s = 4^(1/2.2) = 1.877 -> u = 0.471 <= 0.75 (linear compensation!)
        double x64 = 64.0 / 255.0;
        double out64 = res.lut[64] / 4095.0;
        double targetLum = Math.pow(x64, 2.2);
        double actualLum = L * Math.pow(out64, 2.2);
        check("luminance invariance below knee (i=64)", Math.abs(actualLum - targetLum) < 0.002);

        // Above knee (i=180..255): smoothly graded up to 4095 without premature 4095 plateau
        check("shoulder graded above knee (no early clip at i=210)", res.lut[210] < 4095 && res.lut[210] > res.lut[180]);
        check("shoulder positive slope near white (lut[254] < 4095 or lut[240] < 4095)", res.lut[240] < 4095);
    }

    private static void testLutShadowExpansion() {
        double L = 0.30;
        DynamicLutSolver.Result base = DynamicLutSolver.solve(L, true, 6.0, 0.75, ConfigStore.SHADOW_OFF, false);
        DynamicLutSolver.Result med = DynamicLutSolver.solve(L, true, 6.0, 0.75, ConfigStore.SHADOW_MED, false);
        check("shadow boost pins lut[0]==0", med.lut[0] == 0);
        check("shadow boost raises toe (i=16)", med.lut[16] > base.lut[16]);

        DynamicLutSolver.Result hdrMed = DynamicLutSolver.solve(L, true, 6.0, 0.75, ConfigStore.SHADOW_MED, true);
        check("HDR shadow boost stays tight at lut[0]==0", hdrMed.lut[0] == 0);
        check("HDR shadow boost gentler at code 2 than SDR", hdrMed.lut[2] <= med.lut[2]);
    }

    private static void testLutBlendWithIdentity() {
        DynamicLutSolver.Result res = DynamicLutSolver.solve(0.20, true, 6.0, 0.75, ConfigStore.SHADOW_OFF, false);
        char[] mid = DynamicLutSolver.blendWithIdentity(res.lut, 0.5);
        char[] id = DynamicLutSolver.buildIdentityLut();
        check("blend(0.5) stays between identity and active", mid[64] > id[64] && mid[64] < res.lut[64]);
        check("blend(0.0) returns identity", DynamicLutSolver.blendWithIdentity(res.lut, 0.0)[64] == id[64]);
    }

    private static void testLutDiodeCurvesAndPqNits() {
        check("PQ 0.0 == 0 nits", VssLumaCapture.pqCodeToNits(0.0) < 1e-6);
        double n100 = VssLumaCapture.pqCodeToNits(0.508);
        double n1000 = VssLumaCapture.pqCodeToNits(0.752);
        double n10k = VssLumaCapture.pqCodeToNits(1.0);
        check("PQ 0.508 ~= 100 nits", Math.abs(n100 - 100.0) < 5.0);
        check("PQ 0.752 ~= 1000 nits", Math.abs(n1000 - 1000.0) < 35.0);
        check("PQ 1.0 == 10000 nits", Math.abs(n10k - 10000.0) < 1.0);

        int[] curves = {
                ConfigStore.LASER_CURVE_LINEAR,
                ConfigStore.LASER_CURVE_SOFT_DIODE,
                ConfigStore.LASER_CURVE_DEEP_DIODE
        };
        for (int c : curves) {
            boolean mono = true;
            double prev = -1.0;
            for (int l = 25; l <= 1000; l += 25) {
                double opt = DynamicLutSolver.laserToOptical(l, 1000, c);
                if (opt <= prev) mono = false;
                prev = opt;
                int rt = DynamicLutSolver.opticalToLaser(opt, 1000, 3, c);
                if (Math.abs(rt - l) > 1) mono = false;
            }
            check("laserToOptical & opticalToLaser monotonic round-trip curve=" + c, mono);
        }
    }

    private static void testLutLowEndLiftSlider() {
        double[] optLevels = { 1.0, 0.25 };
        int[] lifts = { -20, -10, 0, 10, 20 };
        for (double L : optLevels) {
            DynamicLutSolver.Result base = DynamicLutSolver.solve(
                    L, true, 6.0, 0.75, ConfigStore.SHADOW_OFF, false, 0);
            DynamicLutSolver.Result up = DynamicLutSolver.solve(
                    L, true, 6.0, 0.75, ConfigStore.SHADOW_OFF, false, 20);
            DynamicLutSolver.Result dn = DynamicLutSolver.solve(
                    L, true, 6.0, 0.75, ConfigStore.SHADOW_OFF, false, -20);
            check("lowEnd +20 visible at L=" + L + " (lut[13] lifted, lut[0]==0, lut[255]==4095)",
                    !up.isIdentity && up.lut[0] == 0 && up.lut[255] == 4095 && up.lut[13] > base.lut[13] + 25);
            check("lowEnd -20 visible at L=" + L + " (lut[13] lowered, lut[0]==0, lut[255]==4095)",
                    !dn.isIdentity && dn.lut[0] == 0 && dn.lut[255] == 4095 && dn.lut[13] < base.lut[13] - 25);
            check("lowEnd preserves midtones (lut[128] within +-2) at L=" + L,
                    Math.abs(up.lut[128] - base.lut[128]) <= 2 && Math.abs(dn.lut[128] - base.lut[128]) <= 2);

            for (int lift : lifts) {
                DynamicLutSolver.Result r = DynamicLutSolver.solve(
                        L, true, 6.0, 0.75, ConfigStore.SHADOW_LOW, true, lift);
                boolean mono = (r.lut[0] == 0 && r.lut[255] == 4095);
                for (int i = 1; i < 256; i++) {
                    if (r.lut[i] < r.lut[i - 1]) mono = false;
                }
                check("lowEnd=" + lift + " L=" + L + " strictly monotonic", mono);
            }
        }
        DynamicLutSolver.Result midSol = DynamicLutSolver.solve(0.5, true, 6.0, 0.75, ConfigStore.SHADOW_OFF, false, 12);
        int[] curve65 = DynamicLutSolver.sampleLutCurve65(midSol.lut);
        check("sampleLutCurve65 len=65 endpoints", curve65.length == 65 && curve65[0] == 0 && curve65[64] == 4095);
        int[] low16 = DynamicLutSolver.sampleLutLow16(midSol.lut);
        boolean lowExact = (low16.length == 16);
        for (int i = 0; i < 16 && lowExact; i++) {
            if (low16[i] != midSol.lut[i]) lowExact = false;
        }
        check("sampleLutLow16 len=16 exact match", lowExact);
    }

    private static void testLutSdrDynamicGammaMode() {
        DynamicLutSolver.Result res = DynamicLutSolver.solve(
                0.25, true, 6.0, 0.75, ConfigStore.SHADOW_OFF, false, 0, ConfigStore.SDR_LUT_DYNAMIC_GAMMA);
        check("SDR Dynamic Gamma has no knee (effectiveKnee == 1.0 && codeScale == 1.0)",
                !res.isIdentity && Math.abs(res.effectiveKnee - 1.0) < 1e-6 && Math.abs(res.codeScale - 1.0) < 1e-6);
        check("SDR Dynamic Gamma endpoints 0..4095", res.lut[0] == 0 && res.lut[255] == 4095);
        boolean mono = true;
        for (int i = 1; i < 256; i++) {
            if (res.lut[i] < res.lut[i - 1]) mono = false;
        }
        check("SDR Dynamic Gamma monotonic", mono);
        // Smooth power-law: effective gamma at 25% IRE and 75% IRE should match within 0.03
        double x25 = 64.0 / 255.0;
        double x75 = 192.0 / 255.0;
        double g25 = Math.log(Math.pow(res.lut[64] / 4095.0, 2.2)) / Math.log(x25);
        double g75 = Math.log(Math.pow(res.lut[192] / 4095.0, 2.2)) / Math.log(x75);
        check("SDR Dynamic Gamma constant power-law across mid-to-high range (<2.2, uniform exponent)",
                g25 > 1.40 && g25 < 2.15 && Math.abs(g25 - g75) < 0.03);

        // Low-end slider works on top of Dynamic Gamma while preserving midtones
        DynamicLutSolver.Result up = DynamicLutSolver.solve(
                0.25, true, 6.0, 0.75, ConfigStore.SHADOW_OFF, false, 16, ConfigStore.SDR_LUT_DYNAMIC_GAMMA);
        DynamicLutSolver.Result dn = DynamicLutSolver.solve(
                0.25, true, 6.0, 0.75, ConfigStore.SHADOW_OFF, false, -16, ConfigStore.SDR_LUT_DYNAMIC_GAMMA);
        check("SDR Dynamic Gamma lowEnd +16/-16 shifts lut[13] & keeps lut[128] within +-2",
                up.lut[13] > res.lut[13] + 20 && dn.lut[13] < res.lut[13] - 20
                        && Math.abs(up.lut[128] - res.lut[128]) <= 2
                        && Math.abs(dn.lut[128] - res.lut[128]) <= 2);
    }

    // ------------------------------------------------------------------
    // JointLaserGammaEngine tests
    // ------------------------------------------------------------------

    private static FrameMetrics makeMetrics(double apl, double p90, double p95, double p995, double darkFrac, boolean cut) {
        FrameMetrics m = new FrameMetrics();
        m.valid = true;
        m.pixelExact = true;
        m.linearAplPct = apl;
        m.p10LumaPct = Math.min(p90, 2.0);
        m.p90LumaPct = p90;
        m.p95LumaPct = p95;
        m.p99LumaPct = p995;
        m.p995LumaPct = p995;
        m.darkFraction = darkFrac;
        m.bimodalScore = Math.max(0.0, Math.min(1.0, (p995 - m.p10LumaPct) / 100.0)) * darkFrac;
        m.shotCutDetected = cut;
        m.maxRgb = (int) Math.round(p995 * 2.55);
        return m;
    }

    private static ConfigStore.Settings defaultCfg() {
        ConfigStore.Settings s = new ConfigStore.Settings();
        s.enabled = true;
        s.sdrDimmingFloor = 25;
        s.sdrDimmingStrength = ConfigStore.STRENGTH_CINEMA;
        s.sdrLutCompensationEnabled = true;
        s.sdrHighlightKneePct = 75;
        s.sdrShadowExpansion = ConfigStore.SHADOW_OFF;
        s.sdrMaxLinearGain = 6.0f;
        s.hdrDimmingFloor = 25;
        s.hdrDimmingStrength = ConfigStore.STRENGTH_CINEMA;
        s.hdrLutCompensationEnabled = true;
        s.hdrHighlightKneePct = 75;
        s.hdrShadowExpansion = ConfigStore.SHADOW_OFF;
        s.hdrMaxLinearGain = 6.0f;
        s.fftbEnabled = true;
        return s;
    }

    private static void testEngineBrightScene() {
        JointLaserGammaEngine eng = new JointLaserGammaEngine();
        ConfigStore.Settings cfg = defaultCfg();
        FrameMetrics bright = makeMetrics(32.0, 72.0, 84.0, 96.0, 0.05, false);
        JointLaserGammaEngine.StepResult res = eng.step(bright, 1000L, false, 1000, cfg);
        check("bright scene stays at ceiling 1000", res.targetLaser == 1000);
        check("bright scene LUT is identity", res.lutResult.isIdentity);
    }

    private static void testEngineDarkAndBimodalScenes() {
        JointLaserGammaEngine eng = new JointLaserGammaEngine();
        ConfigStore.Settings cfg = defaultCfg();
        FrameMetrics dark = makeMetrics(0.8, 14.0, 20.0, 30.0, 0.92, false);
        JointLaserGammaEngine.StepResult rDark = eng.step(dark, 1000L, false, 1000, cfg);
        check("dark scene dims deeply (<250/1000)", rDark.targetLaser < 250 && rDark.targetLaser >= cfg.sdrDimmingFloor);
        check("dark scene LUT compensates (>2.5x)", rDark.lutResult.linearGain > 2.5);

        JointLaserGammaEngine engBi = new JointLaserGammaEngine();
        FrameMetrics bimodal = makeMetrics(1.2, 8.0, 14.0, 86.0, 0.90, false);
        JointLaserGammaEngine.StepResult rBi = engBi.step(bimodal, 1000L, false, 1000, cfg);
        check("bimodal starfield dims substantially (<450/1000)", rBi.targetLaser < 450);
        check("bimodal starfield applies compensating LUT", !rBi.lutResult.isIdentity && rBi.lutResult.lut[255] == 4095);
    }

    private static void testEngineShotCutConfirmationVsFlash() {
        JointLaserGammaEngine eng = new JointLaserGammaEngine();
        ConfigStore.Settings cfg = defaultCfg();
        FrameMetrics dark = makeMetrics(0.8, 14.0, 20.0, 30.0, 0.92, false);
        JointLaserGammaEngine.StepResult r0 = eng.step(dark, 1000L, false, 1000, cfg);
        int baseLaser = r0.targetLaser;

        // 1-frame flash -> returns to dark on next frame -> must NOT trigger fastCutActive
        FrameMetrics flash = makeMetrics(35.0, 80.0, 90.0, 98.0, 0.05, true);
        JointLaserGammaEngine.StepResult rFlash = eng.step(flash, 1066L, false, 1000, cfg);
        check("1-frame flash does not latch fastCutActive on flash tick", !rFlash.fastCutActive);
        JointLaserGammaEngine.StepResult rBack = eng.step(dark, 1132L, false, 1000, cfg);
        check("after 1-frame flash, fastCutActive stays false", !rBack.fastCutActive);
        check("1-frame flash produces minimal laser drift", rBack.targetLaser - baseLaser < 250);

        // True cut: frame 1 changes and frame 2 stays bright -> fastCutActive triggers with bounded ramp
        JointLaserGammaEngine.StepResult rCut1 = eng.step(flash, 1200L, false, 1000, cfg);
        FrameMetrics brightHold = makeMetrics(35.0, 80.0, 90.0, 98.0, 0.05, false);
        JointLaserGammaEngine.StepResult rCut2 = eng.step(brightHold, 1266L, false, 1000, cfg);
        JointLaserGammaEngine.StepResult rCut3 = eng.step(brightHold, 1332L, false, 1000, cfg);
        check("2-frame confirmed cut activates fastCutActive", !rCut1.fastCutActive && rCut2.fastCutActive);
        check("confirmed bright cut ramps smoothly with bounded per-tick step",
                rCut2.targetLaser > baseLaser + 30
                        && rCut3.targetLaser > rCut2.targetLaser + 30
                        && rCut2.targetLaser < baseLaser + 400);
    }

    private static void testTransitionSpeedModesAndAntiPump() {
        check("ConfigStore.transitionSpeedLabel returns expected labels",
                "Low (Smooth)".equals(ConfigStore.transitionSpeedLabel(ConfigStore.TRANSITION_LOW))
                        && "Medium".equals(ConfigStore.transitionSpeedLabel(ConfigStore.TRANSITION_MEDIUM))
                        && "High (Fast)".equals(ConfigStore.transitionSpeedLabel(ConfigStore.TRANSITION_HIGH)));

        FrameMetrics dark = makeMetrics(0.8, 14.0, 20.0, 30.0, 0.92, false);
        FrameMetrics brightCut = makeMetrics(35.0, 80.0, 90.0, 98.0, 0.05, true);
        FrameMetrics brightHold = makeMetrics(35.0, 80.0, 90.0, 98.0, 0.05, false);
        FrameMetrics darkCut = makeMetrics(0.8, 14.0, 20.0, 30.0, 0.92, true);

        int[] modes = { ConfigStore.TRANSITION_LOW, ConfigStore.TRANSITION_MEDIUM, ConfigStore.TRANSITION_HIGH };
        double[] upCaps = { 1.60, 3.00, 5.20 };
        double[] dnCaps = { 1.10, 2.00, 3.40 };
        int[] upAfter200 = new int[3];
        int[] dnAfter200 = new int[3];
        boolean capsRespected = true;

        for (int i = 0; i < 3; i++) {
            ConfigStore.Settings cfg = defaultCfg();
            cfg.brightenSpeed = cfg.dimSpeed = modes[i];
            JointLaserGammaEngine eng = new JointLaserGammaEngine();
            double prevOpt = eng.step(dark, 1000L, false, 1000, cfg).appliedOpticalRatio;
            long t = 1040L;
            prevOpt = eng.step(brightCut, t, false, 1000, cfg).appliedOpticalRatio;
            // 5 ticks * 40ms = 200ms after cut confirms
            int lastLaser = 0;
            for (int k = 0; k < 5; k++) {
                t += 40L;
                JointLaserGammaEngine.StepResult r = eng.step(brightHold, t, false, 1000, cfg);
                double stepLog = Math.log(Math.max(0.003, r.appliedOpticalRatio) / Math.max(0.003, prevOpt));
                if (stepLog > upCaps[i] * 0.040 + 0.025) capsRespected = false;
                prevOpt = r.appliedOpticalRatio;
                lastLaser = r.targetLaser;
            }
            upAfter200[i] = lastLaser;

            // Bright -> Dark confirmed cut
            JointLaserGammaEngine engDn = new JointLaserGammaEngine();
            prevOpt = engDn.step(brightHold, 1000L, false, 1000, cfg).appliedOpticalRatio;
            t = 1040L;
            prevOpt = engDn.step(darkCut, t, false, 1000, cfg).appliedOpticalRatio;
            for (int k = 0; k < 5; k++) {
                t += 40L;
                JointLaserGammaEngine.StepResult r = engDn.step(dark, t, false, 1000, cfg);
                double stepLog = Math.log(Math.max(0.003, prevOpt) / Math.max(0.003, r.appliedOpticalRatio));
                if (stepLog > dnCaps[i] * 0.040 + 0.025) capsRespected = false;
                prevOpt = r.appliedOpticalRatio;
                lastLaser = r.targetLaser;
            }
            dnAfter200[i] = lastLaser;
        }
        check("Transition Speed Low < Medium < High on dark->bright cut",
                upAfter200[0] < upAfter200[1] && upAfter200[1] < upAfter200[2]);
        check("Transition Speed Low > Medium > High (slower drop) on bright->dark cut",
                dnAfter200[0] > dnAfter200[1] && dnAfter200[1] > dnAfter200[2]);
        check("All Transition Speed modes respect bounded per-tick log-slew caps", capsRespected);

        // 3-frame median pre-filter suppresses a 1-frame non-cut spike on steady shot
        ConfigStore.Settings medCfg = defaultCfg();
        medCfg.brightenSpeed = medCfg.dimSpeed = ConfigStore.TRANSITION_MEDIUM;
        JointLaserGammaEngine filtEng = new JointLaserGammaEngine();
        FrameMetrics steady = makeMetrics(3.5, 28.0, 36.0, 48.0, 0.60, false);
        int baseL = filtEng.step(steady, 1000L, false, 1000, medCfg).targetLaser;
        filtEng.step(steady, 1040L, false, 1000, medCfg);
        FrameMetrics spike = makeMetrics(22.0, 62.0, 74.0, 88.0, 0.15, false);
        int afterSpike = filtEng.step(spike, 1080L, false, 1000, medCfg).targetLaser;
        check("3-frame median pre-filter suppresses 1-frame non-cut bright spike", afterSpike == baseL);

        // Direction-reversal hold suppresses brief reversal micro-pumping
        JointLaserGammaEngine revEng = new JointLaserGammaEngine();
        int r0 = revEng.step(steady, 1000L, false, 1000, medCfg).targetLaser;
        FrameMetrics slightlyBrighter = makeMetrics(6.5, 36.0, 44.0, 56.0, 0.45, false);
        revEng.step(slightlyBrighter, 1040L, false, 1000, medCfg);
        revEng.step(slightlyBrighter, 1080L, false, 1000, medCfg);
        int rUp = revEng.step(slightlyBrighter, 1120L, false, 1000, medCfg).targetLaser;
        FrameMetrics slightDip = makeMetrics(3.0, 26.0, 34.0, 46.0, 0.62, false);
        revEng.step(slightDip, 1160L, false, 1000, medCfg);
        int rHold = revEng.step(slightDip, 1200L, false, 1000, medCfg).targetLaser;
        check("direction-reversal hold suppresses brief reversal within hold window",
                rUp > r0 && rHold >= rUp);
    }

    private static void testEngineHysteresisAntiPump() {
        JointLaserGammaEngine eng = new JointLaserGammaEngine();
        ConfigStore.Settings cfg = defaultCfg();
        FrameMetrics m1 = makeMetrics(3.5, 28.0, 36.0, 48.0, 0.60, false);
        int l0 = eng.step(m1, 1000L, false, 1000, cfg).targetLaser;

        // Tiny ±0.4% flicker -> held rock-steady inside 2.5% deadband
        FrameMetrics mTiny = makeMetrics(3.6, 28.4, 36.3, 48.2, 0.60, false);
        int l1 = eng.step(mTiny, 1066L, false, 1000, cfg).targetLaser;
        check("steady-shot hysteresis deadband holds laser rock solid", l1 == l0);
    }

    private static void testEngineHdrDarkScene() {
        JointLaserGammaEngine eng = new JointLaserGammaEngine();
        ConfigStore.Settings cfg = defaultCfg();
        FrameMetrics hdrDark = makeMetrics(0.9, 15.0, 22.0, 40.0, 0.88, false);
        JointLaserGammaEngine.StepResult res = eng.step(hdrDark, 1000L, true, 650, cfg);
        check("HDR10 dark scene respects custom ceiling 650 and dims deeply", res.targetLaser < 220 && res.targetLaser >= 25);
        check("HDR10 dark scene drives compensating LUT gain > 2.5x", res.lutResult.linearGain > 2.5);
    }

    private static void testEngineChromaFogAntiPumpJndStaticHold() {
        // 1. Chroma Peak-RGB headroom protection keeps saturated neon higher than neutral same-luma
        ConfigStore.Settings cfg = defaultCfg();
        FrameMetrics neutral = makeMetrics(1.2, 10.0, 14.0, 22.0, 0.85, false);
        neutral.p95PeakRgbPct = 14.0;
        neutral.p995PeakRgbPct = 22.0;
        FrameMetrics neon = neutral.copy();
        neon.p95PeakRgbPct = 68.0;
        neon.p995PeakRgbPct = 92.0;
        JointLaserGammaEngine eNeut = new JointLaserGammaEngine();
        JointLaserGammaEngine eNeon = new JointLaserGammaEngine();
        int lNeut = eNeut.step(neutral, 1000L, false, 1000, cfg).targetLaser;
        int lNeon = eNeon.step(neon, 1000L, false, 1000, cfg).targetLaser;
        check("peak-RGB chroma protection raises laser on saturated neon", lNeon > lNeut);

        // 2. Shadow-density fog guard lifts floor gently on dense foggy shadows
        FrameMetrics fog = makeMetrics(0.4, 8.0, 12.0, 18.0, 0.96, false);
        fog.nearBlackDetailFrac = 0.70;
        fog.bimodalScore = 0.08;
        FrameMetrics clear = fog.copy();
        clear.nearBlackDetailFrac = 0.05;
        int lFog = new JointLaserGammaEngine().step(fog, 1000L, false, 1000, cfg).targetLaser;
        int lClear = new JointLaserGammaEngine().step(clear, 1000L, false, 1000, cfg).targetLaser;
        check("shadow-density fog guard lifts foggy floor above clean dark floor", lFog > lClear);

        // 3. Variance-adaptive anti-pump activates on oscillating firelight & resets on confirmed cut
        JointLaserGammaEngine apEng = new JointLaserGammaEngine();
        long ts = 1000L;
        JointLaserGammaEngine.StepResult apRes = null;
        for (int i = 0; i < 16; i++) {
            FrameMetrics flick = (i % 2 == 0)
                    ? makeMetrics(1.0, 14.0, 22.0, 35.0, 0.85, false)
                    : makeMetrics(12.0, 48.0, 62.0, 80.0, 0.25, false);
            apRes = apEng.step(flick, ts, false, 1000, cfg);
            ts += 66L;
        }
        check("oscillating firelight engages varianceAntiPumpFactor > 0.3",
                apRes != null && apRes.varianceAntiPumpFactor > 0.3);
        FrameMetrics cutBright = makeMetrics(40.0, 85.0, 92.0, 98.0, 0.02, true);
        apEng.step(cutBright, ts, false, 1000, cfg);
        cutBright.shotCutDetected = false;
        JointLaserGammaEngine.StepResult postCut = apEng.step(cutBright, ts + 66L, false, 1000, cfg);
        check("confirmed cut resets anti-pump ring cleanly",
                postCut.fastCutActive && postCut.varianceAntiPumpFactor == 0.0);

        // 4. Weber JND steady-shot rate limiter caps single-tick bright jump without a cut
        JointLaserGammaEngine jndEng = new JointLaserGammaEngine();
        FrameMetrics steadyDark = makeMetrics(1.0, 12.0, 18.0, 25.0, 0.90, false);
        int j0 = jndEng.step(steadyDark, 1000L, false, 1000, cfg).targetLaser;
        FrameMetrics noCutJump = makeMetrics(35.0, 80.0, 90.0, 98.0, 0.05, false);
        int j1 = jndEng.step(noCutJump, 1066L, false, 1000, cfg).targetLaser;
        // Upward cap 0.45/s * 0.066s = +3% log gain max in 1 steady tick without cut
        check("Weber JND steady slew limits 1-tick jump (< +8% optical) without cut",
                j1 <= (int) Math.ceil(j0 * 1.12) + 4);

        // 5. Static UI hold after >2000ms of sceneDiffPct <= 0.02 freezes dimming while live LUT slider works
        JointLaserGammaEngine holdEng = new JointLaserGammaEngine();
        FrameMetrics menu = makeMetrics(4.0, 26.0, 35.0, 50.0, 0.60, false);
        menu.sceneDiffPct = 0.01;
        JointLaserGammaEngine.StepResult h0 = holdEng.step(menu, 1000L, false, 1000, cfg);
        holdEng.step(menu, 2200L, false, 1000, cfg);
        JointLaserGammaEngine.StepResult h2 = holdEng.step(menu, 3100L, false, 1000, cfg);
        check("Static UI Hold engages after 2000ms still screen", h2.staticUiHold);
        menu.linearAplPct = 20.0;
        menu.p90LumaPct = 65.0;
        JointLaserGammaEngine.StepResult hFrozen = holdEng.step(menu, 3200L, false, 1000, cfg);
        check("Static UI Hold freezes laser during still UI", hFrozen.staticUiHold && hFrozen.targetLaser == h0.targetLaser);
    }

    private static void testEngineSeparateSdrAndHdrProfiles() {
        ConfigStore.Settings cfg = defaultCfg();
        // Configure diverging SDR vs HDR10 profiles
        cfg.sdrDimmingFloor = 200;
        cfg.sdrDimmingStrength = ConfigStore.STRENGTH_SUBTLE;
        cfg.sdrMaxLinearGain = 4.0f;
        cfg.sdrLutCompensationEnabled = true;
        cfg.sdrLowEndLutLiftPct = 16;

        cfg.hdrDimmingFloor = 15;
        cfg.hdrDimmingStrength = ConfigStore.STRENGTH_DEEP;
        cfg.hdrMaxLinearGain = 8.0f;
        cfg.hdrLutCompensationEnabled = false;
        cfg.hdrLowEndLutLiftPct = -16;

        FrameMetrics dark = makeMetrics(0.6, 10.0, 16.0, 28.0, 0.92, false);
        JointLaserGammaEngine.StepResult rSdr = new JointLaserGammaEngine().step(dark, 1000L, false, 1000, cfg);
        JointLaserGammaEngine.StepResult rHdr = new JointLaserGammaEngine().step(dark, 1000L, true, 1000, cfg);

        check("SDR profile uses sdrDimmingFloor=200 while HDR dims below 200",
                rSdr.targetLaser >= 200 && rHdr.targetLaser < 180 && rHdr.targetLaser >= 15);
        check("SDR profile enables LUT compensation while HDR profile disables LUT comp cleanly",
                !rSdr.lutResult.isIdentity && rHdr.lutResult.isIdentity);

        // Now turn HDR LUT comp back ON and verify HDR lowEndLutLiftPct (-16) differs from SDR (+16)
        cfg.hdrLutCompensationEnabled = true;
        JointLaserGammaEngine.StepResult rHdrLut = new JointLaserGammaEngine().step(dark, 1000L, true, 1000, cfg);
        check("HDR low-end lift (-16) differs from SDR (+16) independently",
                rSdr.lutResult.lut[13] != rHdrLut.lutResult.lut[13] && !rHdrLut.lutResult.isIdentity);
    }

    // ------------------------------------------------------------------
    // FftbEngine tests
    // ------------------------------------------------------------------

    private static void testFftbFadeAndZeroDebounceWake() {
        FftbEngine fftb = new FftbEngine();
        FrameMetrics blank = new FrameMetrics();
        blank.valid = true;
        blank.pixelExact = true;
        blank.maxRgb = 2;
        blank.pixelsAboveThreshold = 0;

        // Frame 1 with requiredEntryFrames=1 kicks in immediately and reduces laser on tick 1
        FftbEngine.Step s1 = fftb.evaluateWithFade(blank, 1000L, ConfigStore.FFTB_VIDEO_BLACK, 1,
                ConfigStore.FFTB_FADE_FAST, 150, 3, 150);
        check("FFTB enters FADING_OUT on 1st black frame with immediate drop",
                s1.state == FftbEngine.STATE_FADING_OUT && s1.action == FftbEngine.ACTION_FADE_STEP && s1.fadeBacklight < 150);

        // Instant abort if 2nd frame has content/subtitle
        FrameMetrics wake = new FrameMetrics();
        wake.valid = true;
        wake.pixelExact = true;
        wake.maxRgb = 45;
        wake.pixelsAboveThreshold = 300;
        wake.fastVetoTriggered = true;
        FftbEngine.Step abortStep = fftb.evaluateWithFade(wake, 1066L, ConfigStore.FFTB_VIDEO_BLACK, 1,
                ConfigStore.FFTB_FADE_FAST, s1.fadeBacklight, 3, 150);
        check("FFTB aborts FADING_OUT immediately on content", abortStep.state == FftbEngine.STATE_FADING_IN);

        // Instant mode cuts laser on frame 1
        FftbEngine fftbInst = new FftbEngine();
        FftbEngine.Step sInst = fftbInst.evaluateWithFade(blank, 1000L, ConfigStore.FFTB_VIDEO_BLACK, 1,
                ConfigStore.FFTB_FADE_INSTANT, 150, 3, 150);
        check("FFTB Instant mode closes laser on 1st black frame",
                fftbInst.isLaserBlanked() && sInst.action == FftbEngine.ACTION_CLOSE_LASER);

        // Full fade-out to BLANKED + zero-debounce wake at hwMin=3
        FftbEngine fftbFull = new FftbEngine();
        long t = 1000L;
        FftbEngine.Step s = null;
        for (int i = 0; i < 20 && !fftbFull.isLaserBlanked(); i++) {
            s = fftbFull.evaluateWithFade(blank, t, ConfigStore.FFTB_VIDEO_BLACK, 1,
                    ConfigStore.FFTB_FADE_FAST, 150, 3, 150);
            t += 40L;
        }
        check("FFTB completes fade-out to BLANKED", fftbFull.isLaserBlanked() && s.action == FftbEngine.ACTION_CLOSE_LASER);

        FftbEngine.Step w = fftbFull.evaluateWithFade(wake, t, ConfigStore.FFTB_VIDEO_BLACK, 1,
                ConfigStore.FFTB_FADE_FAST, 3, 3, 150);
        check("FFTB wakes on 1st non-blank frame at hwMin=3",
                w.action == FftbEngine.ACTION_OPEN_LASER && w.fadeBacklight == 3);
    }

    private static void testLutManualInputKneeMode() {
        // 1. SDR L=0.50 (s = 2^(1/2.2) ~= 1.370), manual input knee 0.50 -> effKnee ~= s * 0.50
        DynamicLutSolver.Result sdr = DynamicLutSolver.solve(
                0.50, true, 6.0, 0.75, ConfigStore.SHADOW_OFF, false,
                0, ConfigStore.SDR_LUT_KNEE_COMP, ConfigStore.KNEE_MODE_MANUAL_INPUT, 0.50, 170);
        double expectedS = Math.pow(2.0, 1.0 / DynamicLutSolver.PANEL_GAMMA);
        check("Manual knee SDR sets effectiveKnee ~= s * xIn",
                Math.abs(sdr.effectiveKnee - expectedS * 0.50) < 0.015
                        && sdr.lut[0] == 0 && sdr.lut[255] == 4095);
        boolean sdrMono = true;
        for (int i = 1; i < 256; i++) if (sdr.lut[i] < sdr.lut[i - 1]) sdrMono = false;
        check("Manual knee SDR LUT strictly monotonic", sdrMono);

        // 2. Deep dim safety clamp: L=0.125 (G=6x), manual input 0.80 -> clamped <= 0.92
        DynamicLutSolver.Result deep = DynamicLutSolver.solve(
                0.125, true, 6.0, 0.75, ConfigStore.SHADOW_OFF, false,
                0, ConfigStore.SDR_LUT_KNEE_COMP, ConfigStore.KNEE_MODE_MANUAL_INPUT, 0.80, 170);
        check("Manual knee deep dim clamps effectiveKnee <= 0.92",
                deep.effectiveKnee <= 0.9201 && deep.lut[0] == 0 && deep.lut[255] == 4095);

        // 3. HDR10 PQ manual input knee 0.40 at 170 nits, L=0.25
        DynamicLutSolver.Result hdr = DynamicLutSolver.solve(
                0.25, true, 6.0, 0.75, ConfigStore.SHADOW_OFF, true,
                0, ConfigStore.SDR_LUT_KNEE_COMP, ConfigStore.KNEE_MODE_MANUAL_INPUT, 0.40, 170);
        double nits40 = Math.min(170.0, VssLumaCapture.pqCodeToNits(0.40));
        double d40 = Math.pow(nits40 / 170.0, 1.0 / DynamicLutSolver.PANEL_GAMMA);
        double expectedHdrK = Math.max(0.20, Math.min(0.92, hdr.codeScale * d40));
        boolean hdrMono = true;
        for (int i = 1; i < 256; i++) if (hdr.lut[i] < hdr.lut[i - 1]) hdrMono = false;
        check("Manual knee HDR10 PQ matches s * dKnee (clamped) & monotonic",
                Math.abs(hdr.effectiveKnee - expectedHdrK) < 0.015
                        && hdrMono && hdr.lut[0] == 0 && hdr.lut[255] == 4095);
    }

    private static void testLutWhitePointRgbTrimAndInverse() {
        char[] id = DynamicLutSolver.buildIdentityLut();
        char[] outR = new char[256];
        char[] outG = new char[256];
        char[] outB = new char[256];

        // Disabled at laser >= 250
        check("RGB trim inactive at laser=250",
                !DynamicLutSolver.applyRgbTrim(id, 6, 0, -4, ConfigStore.TRIM_MODE_UNIFORM, 250, outR, outG, outB));

        // White-point normalized positive trim never clips early at 4095 and preserves monotonicity + exact R:B ratio
        boolean active = DynamicLutSolver.applyRgbTrim(
                id, 10, 0, -10, ConfigStore.TRIM_MODE_UNIFORM, 25, outR, outG, outB);
        boolean mono = true;
        for (int i = 1; i < 256; i++) {
            if (outR[i] < outR[i - 1] || outG[i] < outG[i - 1] || outB[i] < outB[i - 1]) mono = false;
        }
        double ratio128 = (double) outR[128] / Math.max(1, outB[128]);
        check("RGB trim white-point normalized (endpoints, no early clip, monotonic, exact ratio)",
                active && mono && outR[0] == 0 && outR[255] == 4095 && outG[255] < 4095
                        && outB[255] < outG[255] && Math.abs(ratio128 - (1.10 / 0.90)) < 0.02);

        // Inverse LUT round-trip on active 4x LUT
        DynamicLutSolver.Result res = DynamicLutSolver.solve(0.25, true, 6.0, 0.75, ConfigStore.SHADOW_OFF, false);
        int[] inv = new int[256];
        DynamicLutSolver.buildInverseLut256(res.lut, inv);
        int roundTrip = inv[Math.round(res.lut[64] * 255f / 4095f)];
        check("buildInverseLut256 accurate round-trip and pinned endpoints",
                inv[0] == 0 && inv[255] == 255 && Math.abs(roundTrip - 64) <= 1);
    }

    private static void testFftbGradualFadeDurations() {
        check("FFTB fade durations match Instant/0.5s/1.0s/2.0s",
                FftbEngine.fadeOutDurationMs(ConfigStore.FFTB_FADE_INSTANT) == 0L
                        && FftbEngine.fadeOutDurationMs(ConfigStore.FFTB_FADE_FAST) == 500L
                        && FftbEngine.fadeOutDurationMs(ConfigStore.FFTB_FADE_CINEMA) == 1000L
                        && FftbEngine.fadeOutDurationMs(ConfigStore.FFTB_FADE_SLOW) == 2000L);
        check("FFTB fade labels show explicit times",
                ConfigStore.fftbFadeLabel(ConfigStore.FFTB_FADE_INSTANT).contains("0s")
                        && ConfigStore.fftbFadeLabel(ConfigStore.FFTB_FADE_FAST).contains("0.5s")
                        && ConfigStore.fftbFadeLabel(ConfigStore.FFTB_FADE_CINEMA).contains("1.0s")
                        && ConfigStore.fftbFadeLabel(ConfigStore.FFTB_FADE_SLOW).contains("2.0s"));

        FrameMetrics blank = new FrameMetrics();
        blank.valid = true;
        blank.pixelExact = true;
        blank.maxRgb = 0;

        int[] modes = { ConfigStore.FFTB_FADE_FAST, ConfigStore.FFTB_FADE_CINEMA, ConfigStore.FFTB_FADE_SLOW };
        long[] expectedMs = { 500L, 1000L, 2000L };
        for (int idx = 0; idx < modes.length; idx++) {
            FftbEngine e = new FftbEngine();
            long t = 0L;
            int prevBl = 200;
            boolean monoDown = true;
            FftbEngine.Step last = null;
            for (int step = 0; step < 100 && !e.isLaserBlanked(); step++) {
                last = e.evaluateWithFade(blank, t, ConfigStore.FFTB_VIDEO_BLACK, 1,
                        modes[idx], 200, 3, 200);
                if (last.fadeBacklight > prevBl) monoDown = false;
                prevBl = last.fadeBacklight;
                t += 25L;
            }
            long totalMs = t - 25L;
            check("FFTB mode " + modes[idx] + " gradually dims monotonically over ~" + expectedMs[idx] + "ms",
                    e.isLaserBlanked() && monoDown && totalMs >= expectedMs[idx] && totalMs <= expectedMs[idx] + 50L);
        }
    }

    private static void testFftbStaticHoldExemption() {
        ConfigStore.Settings cfg = defaultCfg();
        JointLaserGammaEngine jEng = new JointLaserGammaEngine();
        FftbEngine fEng = new FftbEngine();

        FrameMetrics pureBlack = new FrameMetrics();
        pureBlack.valid = true;
        pureBlack.pixelExact = true;
        pureBlack.maxRgb = 0;
        pureBlack.linearAplPct = 0.0;
        pureBlack.sceneDiffPct = 0.0;

        boolean sawHoldOnBlack = false;
        boolean reachedBlanked = false;
        boolean stayedBlankedPast3500 = true;
        for (long t = 0L; t <= 4000L; t += 40L) {
            pureBlack.timestampMs = t;
            JointLaserGammaEngine.StepResult jr = jEng.step(pureBlack, t, false, 1000, cfg);
            if (jr.staticUiHold) {
                sawHoldOnBlack = true;
            }
            // Mirrors DynamicEngineService allowFftbThisTick gate
            boolean allowFftb = fEng.isOwningLaser() || !jr.staticUiHold;
            if (allowFftb) {
                fEng.evaluateWithFade(pureBlack, t, ConfigStore.FFTB_VIDEO_BLACK, 1,
                        ConfigStore.FFTB_FADE_SLOW, jr.targetLaser, 3, jr.targetLaser);
            }
            int failAct = fEng.checkStaleFailsafe(t);
            if (failAct != FftbEngine.ACTION_KEEP) {
                stayedBlankedPast3500 = false;
            }
            if (fEng.isLaserBlanked()) {
                reachedBlanked = true;
            } else if (t >= 2500L) {
                stayedBlankedPast3500 = false;
            }
        }
        check("Pure-black frames held 4000ms never trigger Static UI Hold", !sawHoldOnBlack);
        check("Slow (2.0s) FFTB reaches BLANKED and stays blanked past 3500ms",
                reachedBlanked && stayedBlankedPast3500 && fEng.isLaserBlanked());

        JointLaserGammaEngine uiEng = new JointLaserGammaEngine();
        FrameMetrics staticUi = new FrameMetrics();
        staticUi.valid = true;
        staticUi.pixelExact = true;
        staticUi.maxRgb = 120;
        staticUi.linearAplPct = 15.0;
        staticUi.sceneDiffPct = 0.0;
        staticUi.p90LumaPct = 40.0;
        staticUi.p95LumaPct = 50.0;
        staticUi.p995LumaPct = 60.0;
        uiEng.step(staticUi, 0L, false, 1000, cfg);
        uiEng.step(staticUi, 1200L, false, 1000, cfg);
        JointLaserGammaEngine.StepResult uiHeld = uiEng.step(staticUi, 2500L, false, 1000, cfg);
        check("Non-black static UI frame held 2500ms still engages Static UI Hold", uiHeld.staticUiHold);
    }

    private static void testEngineOpticalScatterGuardSubtitleCapAndRecovery() {
        ConfigStore.Settings cfgOff = new ConfigStore.Settings();
        cfgOff.opticalScatterGuardEnabled = false;
        cfgOff.sdrDimmingFloor = 15;
        cfgOff.sdrDimmingStrength = ConfigStore.STRENGTH_DEEP;
        cfgOff.sdrMaxLinearGain = 8.0f;

        ConfigStore.Settings cfgOn = cfgOff.copy();
        cfgOn.opticalScatterGuardEnabled = true;
        cfgOn.nativeContrastRatio = 6000;
        cfgOn.ansiContrastRatio = 500; // High intra-frame scatter relative to 6000:1 native CR

        FrameMetrics hazy = new FrameMetrics();
        hazy.valid = true;
        hazy.preLutCapture = true;
        hazy.linearAplPct = 10.0;
        hazy.p90LumaPct = 10.0;
        hazy.p95LumaPct = 12.0;
        hazy.p995LumaPct = 14.0;

        JointLaserGammaEngine eOff = new JointLaserGammaEngine();
        JointLaserGammaEngine eOn = new JointLaserGammaEngine();
        JointLaserGammaEngine.StepResult rOff = eOff.step(hazy, 1000L, false, 1000, cfgOff);
        JointLaserGammaEngine.StepResult rOn = eOn.step(hazy, 1000L, false, 1000, cfgOn);
        check("Optical Scatter Guard raises floor on high-scatter scene only when enabled",
                rOn.targetLaser > rOff.targetLaser && rOn.intraSceneScatterNits > 0.0);

        ConfigStore.Settings cfgDyn = cfgOff.copy();
        cfgDyn.opticalScatterGuardEnabled = true;
        cfgDyn.applyIrisPreset(ConfigStore.IRIS_DYNAMIC);
        FrameMetrics pitchDark = new FrameMetrics();
        pitchDark.valid = true;
        pitchDark.preLutCapture = true;
        pitchDark.linearAplPct = 0.02;
        pitchDark.p90LumaPct = 2.0;
        pitchDark.p95LumaPct = 3.0;
        pitchDark.p995LumaPct = 4.0;
        JointLaserGammaEngine eDyn = new JointLaserGammaEngine();
        JointLaserGammaEngine.StepResult rDyn = eDyn.step(pitchDark, 1000L, false, 1000, cfgDyn);
        check("Dynamic Iris preset enforces >=45/1000 floor and <=4.5x maxGain",
                rDyn.targetLaser >= 45 && rDyn.lutResult.linearGain <= 4.501);

        // Subtitle-only black frame caps LUT gain at 3.0x
        FrameMetrics subBlack = new FrameMetrics();
        subBlack.valid = true;
        subBlack.preLutCapture = true;
        subBlack.linearAplPct = 0.02;
        subBlack.p90LumaPct = 2.0;
        subBlack.p95LumaPct = 3.0;
        subBlack.p995LumaPct = 4.0;
        subBlack.maxRgb = 220;
        JointLaserGammaEngine eSub = new JointLaserGammaEngine();
        JointLaserGammaEngine.StepResult rSub = eSub.step(subBlack, 1000L, false, 1000, cfgOff);
        check("Subtitle-only black caps LUT linearGain <= 3.0x",
                rSub.lutResult.linearGain <= 3.001);

        // DRM/HDCP capture loss smoothly recovers smoothedL upward toward 1.0
        JointLaserGammaEngine.StepResult rRec1 = eSub.step(null, 1100L, false, 1000, cfgOff);
        JointLaserGammaEngine.StepResult rRec2 = eSub.step(null, 1200L, false, 1000, cfgOff);
        check("Capture loss smoothly ramps laser upward toward baseline ceiling",
                rRec1.targetLaser > rSub.targetLaser && rRec2.targetLaser > rRec1.targetLaser);
    }

    private static void testVssCaptureInterleavedAndSubtitleUnmask() {
        byte[] buf = new byte[1920 * 1080 * 4];
        VssLumaCapture vss = new VssLumaCapture();
        FrameMetrics m = new FrameMetrics();

        // Fill bottom 15% with bright 16:9 imagery (luma 120) -> should auto-unmask bottom band
        for (int y = 920; y < 1080; y++) {
            int rowBase = y * 1920 * 4;
            for (int x = 0; x < 1920; x++) {
                buf[rowBase + x * 4] = 120;
                buf[rowBase + x * 4 + 1] = 120;
                buf[rowBase + x * 4 + 2] = 120;
            }
        }
        vss.analyzeFrameForTest(buf, m, true, 14, true, 16, 2000, 26, 0, false, 170);
        check("VSS auto-unmasks bright 16:9 bottom imagery (meanLumaPct > 5%)",
                m.meanLumaPct > 5.0 && m.maxRgb >= 120);

        // Clear frame & place a small bright pixel outside the grid (1, 1) -> caught by 4-phase scan on phase 3
        Arrays.fill(buf, (byte) 0);
        int off = (1 * 1920 + 1) * 4;
        buf[off] = (byte) 210;
        buf[off + 1] = (byte) 210;
        buf[off + 2] = (byte) 210;
        boolean caught = false;
        VssLumaCapture vss2 = new VssLumaCapture();
        for (int p = 0; p < 4; p++) {
            vss2.analyzeFrameForTest(buf, m, true, 14, true, 16, 2000, 26, 0, false, 170);
            if (m.fastVetoTriggered && m.maxRgb >= 210) caught = true;
        }
        check("VSS 4-phase interleaved 2x2 scan catches off-grid bright pixel across 4 ticks", caught);

        // Post-LUT inverse de-comp reduces boosted midtone back down toward pre-LUT luma
        Arrays.fill(buf, (byte) 180);
        DynamicLutSolver.Result lut4x = DynamicLutSolver.solve(0.25, true, 6.0, 0.75, ConfigStore.SHADOW_OFF, false);
        int[] inv = new int[256];
        DynamicLutSolver.buildInverseLut256(lut4x.lut, inv);
        vss2.analyzePostLutFrameForTest(buf, m, inv, false, 170);
        check("VSS post-LUT inverse de-comp lowers boosted luma cleanly",
                !m.preLutCapture && m.meanLumaPct < 60.0);

        // Split-screen waveform check: left half black (0), right half bright (220)
        Arrays.fill(buf, (byte) 0);
        for (int y = 0; y < 1080; y++) {
            int rowBase = y * 1920 * 4;
            for (int x = 960; x < 1920; x++) {
                buf[rowBase + x * 4] = (byte) 220;
                buf[rowBase + x * 4 + 1] = (byte) 220;
                buf[rowBase + x * 4 + 2] = (byte) 220;
            }
        }
        vss2.analyzeFrameForTest(buf, m, true, 14, true, 16, 2000, 26, 0, false, 170);
        check("VSS 64x32 waveform maps left black & right bright columns accurately",
                m.wfPeakRgb64[8] == 0
                        && m.wfPeakRgb64[56] >= 200
                        && m.wfDensity[8 * FrameMetrics.WF_BINS] > 0
                        && m.wfDensity[56 * FrameMetrics.WF_BINS + (220 >> 3)] > 0);
    }

    private static void testFftbStaleFailsafe() {
        FftbEngine fftb = new FftbEngine();
        FrameMetrics blank = new FrameMetrics();
        blank.valid = true;
        blank.pixelExact = true;
        blank.maxRgb = 0;
        blank.timestampMs = 1000L;

        fftb.evaluateWithFade(blank, 1000L, ConfigStore.FFTB_VIDEO_BLACK, 1,
                ConfigStore.FFTB_FADE_INSTANT, 50, 3, 50);
        check("FFTB instant blanked", fftb.isLaserBlanked());
        int fail = fftb.checkStaleFailsafe(2600L);
        check("FFTB stale frame >1.5s forces laser OPEN", fail == FftbEngine.ACTION_OPEN_LASER && !fftb.isLaserBlanked());
    }

    private static FftbEngine.Step fftbTick(FftbEngine e, FrameMetrics m, long t, int cur) {
        return e.evaluateWithFade(m, t, ConfigStore.FFTB_VIDEO_BLACK, 3, ConfigStore.FFTB_FADE_CINEMA, cur, 3, 500);
    }

    private static void testFftbBriefBlackAndAbort() {
        FrameMetrics blank = new FrameMetrics();
        blank.valid = true;
        blank.pixelExact = true;
        FrameMetrics scene = blank.copy();
        scene.maxRgb = 200;
        scene.pixelsAboveThreshold = 5000;
        scene.fastVetoTriggered = true;

        FftbEngine e = new FftbEngine();
        fftbTick(e, scene, 0L, 500);
        check("FFTB ignores a 2-frame black flash",
                fftbTick(e, blank, 40L, 500).action == FftbEngine.ACTION_KEEP
                        && fftbTick(e, blank, 80L, 500).action == FftbEngine.ACTION_KEEP
                        && fftbTick(e, scene, 120L, 500).action == FftbEngine.ACTION_KEEP);

        long t = 160L;
        int cur = 500;
        FftbEngine.Step s = null;
        for (int i = 0; i < 8; i++, t += 40L) {
            s = fftbTick(e, blank, t, cur);
            if (s.action != FftbEngine.ACTION_KEEP) cur = s.fadeBacklight;
        }
        check("FFTB fades out on sustained black", s.state == FftbEngine.STATE_FADING_OUT && cur < 500);
        double prevScale = s.fadeCompScale;
        int prevBl = cur;
        boolean neverDrops = true;
        for (int i = 0; i < 20 && e.isOwningLaser(); i++, t += 40L) {
            // One more black frame mid fade-in must not disturb the fade either
            s = fftbTick(e, i == 4 ? blank : scene, t, prevBl);
            if (s.fadeCompScale < prevScale - 1e-9 || s.fadeBacklight < prevBl) neverDrops = false;
            prevScale = s.fadeCompScale;
            prevBl = s.fadeBacklight;
        }
        check("Aborted FFTB fade only ever brightens back to target",
                neverDrops && !e.isOwningLaser() && prevBl == 500 && prevScale == 1.0);
    }

    private static void testStaticHoldWaitsForTarget() {
        JointLaserGammaEngine eng = new JointLaserGammaEngine();
        ConfigStore.Settings cfg = defaultCfg();
        eng.step(makeMetrics(32.0, 72.0, 84.0, 96.0, 0.05, false), 1000L, false, 1000, cfg);
        FrameMetrics still = makeMetrics(0.8, 14.0, 20.0, 30.0, 0.92, true);
        JointLaserGammaEngine.StepResult r = eng.step(still, 1040L, false, 1000, cfg);
        still.shotCutDetected = false;
        for (long t = 1080L; t <= 31_000L; t += 40L) r = eng.step(still, t, false, 1000, cfg);
        check("Still image after a cut reaches its target before Static UI Hold freezes it",
                r.staticUiHold && Math.abs(r.appliedOpticalRatio / r.targetOpticalRatio - 1.0) < 0.10);
    }

    private static void testSubtitleCapEases() {
        JointLaserGammaEngine eng = new JointLaserGammaEngine();
        ConfigStore.Settings cfg = defaultCfg();
        FrameMetrics none = makeMetrics(0.05, 3.0, 3.5, 4.0, 1.0, false);
        none.sceneDiffPct = 0.5;
        none.maxRgb = 60;
        FrameMetrics sub = none.copy();
        sub.maxRgb = 235;
        long t = 1000L;
        double prev = eng.step(none, t, false, 1000, cfg).lutResult.linearGain;
        check("Near-black scene starts at full 6x gain", prev > 5.9);
        boolean smooth = true;
        double afterSub = 0.0;
        for (int i = 0; i < 100; i++) {
            t += 40L;
            double g = eng.step(i < 25 ? sub : none, t, false, 1000, cfg).lutResult.linearGain;
            if (Math.abs(Math.log(g / prev)) > 0.08) smooth = false;
            if (i == 24) afterSub = g;
            prev = g;
        }
        check("Subtitle gain cap eases in and out (< 8% per frame)", smooth);
        check("Subtitle gain cap still reaches 3x and fully releases", afterSub < 3.01 && prev > 5.9);
    }

    private static void testSignalState() {
        SignalState s = new SignalState(true);
        check("One wrong or failed HDR read does not switch profiles",
                s.update(SignalState.SDR) && s.isPending() && s.update(SignalState.HDR) && !s.isPending()
                        && s.update(SignalState.UNKNOWN) && s.update(SignalState.UNKNOWN));
        s.update(SignalState.SDR);
        check("Two matching reads switch profiles", !s.update(SignalState.SDR));
        SignalState lost = new SignalState(true);
        boolean hdr = true;
        for (int i = 0; i < 10; i++) hdr = lost.update(SignalState.UNKNOWN);
        check("Persistent read failure falls back to SDR", !hdr);

        check("Engine's own dimmed level never becomes the ceiling",
                SignalState.ceilingAfterSwitch(new int[] {300, 1000, 10}, 1000, 2, 2, 10, 300, 1000) == 1000);
        check("A level set by the firmware is used as the ceiling",
                SignalState.ceilingAfterSwitch(new int[] {700, 1000, 7}, 1000, 2, 2, 10, 300, 1000) == 700);
        check("Changed brightness step is used when the level is only ours",
                SignalState.ceilingAfterSwitch(new int[] {300, 1000, 6}, 1000, 2, 2, 10, 300, 1000) == 600);
        check("Unreadable level keeps the previous ceiling",
                SignalState.ceilingAfterSwitch(null, 1000, 2, 2, 10, 300, 800) == 800);
    }

    /** Ticks (40 ms each) until the laser is within 5% of its target, without a detected cut. */
    private static int settleTicks(FrameMetrics from, FrameMetrics to, int brighten, int dim) {
        ConfigStore.Settings cfg = defaultCfg();
        cfg.brightenSpeed = brighten;
        cfg.dimSpeed = dim;
        JointLaserGammaEngine eng = new JointLaserGammaEngine();
        long t = 1000L;
        eng.step(from, t, false, 1000, cfg);
        for (int i = 1; i < 1000; i++) {
            t += 40L;
            JointLaserGammaEngine.StepResult r = eng.step(to, t, false, 1000, cfg);
            if (Math.abs(r.appliedOpticalRatio / r.targetOpticalRatio - 1.0) < 0.05) return i;
        }
        return 1000;
    }

    private static void testSeparateSpeeds() {
        FrameMetrics dark = makeMetrics(0.8, 14.0, 20.0, 30.0, 0.92, false);
        FrameMetrics bright = makeMetrics(35.0, 80.0, 90.0, 98.0, 0.05, false);
        dark.sceneDiffPct = bright.sceneDiffPct = 0.5;
        int lo = ConfigStore.TRANSITION_LOW, hi = ConfigStore.TRANSITION_HIGH;
        int upFast = settleTicks(dark, bright, hi, lo);
        int downSlow = settleTicks(bright, dark, hi, lo);
        check("Brighten speed only affects brightening",
                upFast == settleTicks(dark, bright, hi, hi) && upFast < settleTicks(dark, bright, lo, lo));
        check("Dim speed only affects dimming",
                downSlow == settleTicks(bright, dark, lo, lo) && downSlow > settleTicks(bright, dark, hi, hi));
    }

    private static void testAdvanceBetweenFrames() {
        ConfigStore.Settings cfg = defaultCfg();
        FrameMetrics dark = makeMetrics(0.8, 14.0, 20.0, 30.0, 0.92, false);
        FrameMetrics bright = makeMetrics(35.0, 80.0, 90.0, 98.0, 0.05, false);
        dark.sceneDiffPct = bright.sceneDiffPct = 0.5;

        // 80 ms frames with and without an in-between step must follow the same ramp
        JointLaserGammaEngine plain = new JointLaserGammaEngine();
        JointLaserGammaEngine filled = new JointLaserGammaEngine();
        plain.step(dark, 1000L, false, 1000, cfg);
        filled.step(dark, 1000L, false, 1000, cfg);
        boolean close = true;
        boolean monotonic = true;
        int biggestPlain = 0, biggestFilled = 0, prevP = -1, prevF = -1;
        for (long t = 1080L; t <= 5000L; t += 80L) {
            int p = plain.step(bright, t, false, 1000, cfg).targetLaser;
            int f = filled.step(bright, t, false, 1000, cfg).targetLaser;
            JointLaserGammaEngine.StepResult mid = filled.advance(t + 40L);
            int m = (mid != null) ? mid.targetLaser : f;
            if (prevP >= 0) {
                biggestPlain = Math.max(biggestPlain, p - prevP);
                biggestFilled = Math.max(biggestFilled, Math.max(f - prevF, m - f));
                if (f < prevF || m < f) monotonic = false;
            }
            if (Math.abs(f - p) > 0.05 * p + 2) close = false;
            prevP = p;
            prevF = m;
        }
        check("In-between steps follow the same ramp", close && monotonic);
        check("In-between steps roughly halve the largest laser step", biggestFilled <= 0.65 * biggestPlain);
        int extra = 0;
        while (extra < 200 && filled.advance(5100L + extra * 40L) != null) extra++;
        check("In-between work stops once settled", extra < 200 && filled.advance(60_000L) == null);

        // A one-frame flash is still ignored: an unconfirmed cut never advances
        JointLaserGammaEngine flash = new JointLaserGammaEngine();
        flash.step(dark, 1000L, false, 1000, cfg);
        FrameMetrics cut = makeMetrics(35.0, 80.0, 90.0, 98.0, 0.05, true);
        flash.step(cut, 1080L, false, 1000, cfg);
        check("Unconfirmed cut waits for the next real frame", flash.advance(1120L) == null);
        // Out-of-order timestamps must not add movement
        int before = filled.step(bright, 70_000L, false, 1000, cfg).targetLaser;
        check("Older timestamp causes no jump",
                Math.abs(filled.step(dark, 69_990L, false, 1000, cfg).targetLaser - before) <= 1);
    }

    private static void testOutputPump() {
        try {
            final List<Integer> written = java.util.Collections.synchronizedList(new java.util.ArrayList<Integer>());
            final java.util.concurrent.Semaphore started = new java.util.concurrent.Semaphore(0);
            final java.util.concurrent.Semaphore release = new java.util.concurrent.Semaphore(0);
            OutputPump pump = new OutputPump(f -> {
                started.release();
                release.acquireUninterruptibly();
                written.add(f.laser);
            }, last -> null);
            pump.start();
            pump.submit(new OutputPump.Frame(null, 1, false, null, false));
            started.acquire();
            for (int i = 2; i <= 5; i++) pump.submit(new OutputPump.Frame(null, i, false, null, false));
            release.release();
            started.acquire();
            check("Output skips stale frames and writes the newest", written.equals(Arrays.asList(1)));
            pump.submit(new OutputPump.Frame(null, 6, false, null, false)); // queued behind the write of 5
            Thread ex = new Thread(() -> pump.runExclusive(() -> written.add(100)));
            ex.start();
            while (ex.getState() != Thread.State.BLOCKED) Thread.sleep(1L);
            release.release();
            ex.join(3000L);
            check("Exclusive action waits for the write in progress and drops queued frames",
                    written.equals(Arrays.asList(1, 5, 100)));
            release.release(100);
            pump.close();
            pump.submit(new OutputPump.Frame(null, 7, false, null, false));
            pump.runExclusive(() -> written.add(200));
            check("Nothing is written after close", written.equals(Arrays.asList(1, 5, 100)));

            final java.util.concurrent.CountDownLatch steps = new java.util.concurrent.CountDownLatch(4);
            final int[] left = { 3 };
            OutputPump ramp = new OutputPump(f -> steps.countDown(),
                    last -> left[0]-- > 0 ? new OutputPump.Frame(null, 1, false, null, true) : null);
            ramp.start();
            ramp.submit(new OutputPump.Frame(null, 1, false, null, true));
            check("Ramp continues between frames", steps.await(3, java.util.concurrent.TimeUnit.SECONDS));
            ramp.close();

            final java.util.concurrent.CountDownLatch hit = new java.util.concurrent.CountDownLatch(1);
            OutputPump bad = new OutputPump(f -> { hit.countDown(); throw new IllegalStateException("boom"); }, last -> null);
            bad.start();
            bad.submit(new OutputPump.Frame(null, 1, false, null, false));
            hit.await();
            boolean surfaced = false;
            for (int i = 0; i < 3000 && !surfaced; i++) {
                try { bad.throwIfFailed(); Thread.sleep(1L); } catch (IllegalStateException e) { surfaced = true; }
            }
            check("Output failure reaches the control loop", surfaced);
            bad.close();
        } catch (InterruptedException e) {
            check("Output pump test interrupted", false);
        }
    }

    private static void testPresetsAndBackup() {
        ConfigStore.Settings mine = new ConfigStore.Settings();
        mine.hdrLowEndLutLiftPct = -17;
        mine.hdrDimmingStrength = ConfigStore.STRENGTH_DEEP;
        mine.hdrMaxLinearGain = 8.0f;
        PresetBook book = PresetBook.starter(mine);
        check("Starter presets include the current tuning", "My Settings".equals(book.activeName(mine)));

        ConfigStore.Settings tweaked = mine.copy();
        tweaked.sdrLowEndLutLiftPct = -6;
        ConfigStore.Settings sports = book.apply("Sports", tweaked);
        ConfigStore.Settings back = book.apply(PresetBook.UNSAVED, sports);
        check("Applying a preset keeps unsaved changes recoverable",
                "Sports".equals(book.activeName(sports)) && back.sdrLowEndLutLiftPct == -6
                        && back.hdrLowEndLutLiftPct == -17 && back.hdrMaxLinearGain == 8.0f);

        ConfigStore.Settings cur = mine;
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (int i = 0; i < book.names().size(); i++) {
            String n = book.nextName(cur);
            seen.add(n);
            cur = book.apply(n, cur);
        }
        check("Next-preset button reaches every preset", seen.size() == book.names().size());

        check("Preset names are validated", book.save("  ", mine) != null && book.save("a\nb", mine) != null
                && book.save("1234567890123456789012345", mine) != null && book.save("movie", mine) == null);
        String limit = null;
        for (int i = 0; i < 20 && limit == null; i++) limit = book.save("p" + i, mine);
        check("Preset count is limited but replacing still works", limit != null && book.save("Movie", mine) == null
                && book.names().contains("Movie") && !book.names().contains("movie"));

        SettingsCodec.Backup b = SettingsCodec.importBackup(
                SettingsCodec.exportBackup(tweaked, book), new ConfigStore.Settings());
        check("Backup round trip keeps every setting and preset",
                SettingsCodec.exportBackup(b.settings, b.presets).equals(SettingsCodec.exportBackup(tweaked, book)));
    }

    private static final class HttpResp {
        int code;
        String body;
        String setCookie;
        String xContentType;
        String xFrame;
        String cacheControl;
    }

    private static HttpResp httpCall(String baseUrl, String method, String path, String body, String cookie) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(baseUrl + path).openConnection();
        conn.setRequestMethod(method);
        conn.setConnectTimeout(3000);
        conn.setReadTimeout(3000);
        if (cookie != null && !cookie.isEmpty()) {
            conn.setRequestProperty("Cookie", cookie);
        }
        if (body != null) {
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(bytes);
            }
        }
        HttpResp r = new HttpResp();
        r.code = conn.getResponseCode();
        r.xContentType = conn.getHeaderField("X-Content-Type-Options");
        r.xFrame = conn.getHeaderField("X-Frame-Options");
        r.cacheControl = conn.getHeaderField("Cache-Control");
        List<String> cookies = conn.getHeaderFields().get("Set-Cookie");
        if (cookies != null && !cookies.isEmpty()) {
            r.setCookie = cookies.get(0);
        }
        InputStream is = (r.code >= 400) ? conn.getErrorStream() : conn.getInputStream();
        if (is != null) {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = is.read(buf)) >= 0) baos.write(buf, 0, n);
            r.body = new String(baos.toByteArray(), StandardCharsets.UTF_8);
            is.close();
        } else {
            r.body = "";
        }
        conn.disconnect();
        return r;
    }

    private static void testWebControlServerAuthAndApi() {
        try {
            ConfigStore.Settings s0 = new ConfigStore.Settings();
            s0.webUiPin = "482915";
            ConfigStore.Settings sCopy = s0.copy();
            check("Settings blockNativeDble default true & copy() preserves",
                    s0.blockNativeDble && sCopy.blockNativeDble);
            s0.blockNativeDble = false;
            check("Settings copy() preserves blockNativeDble=false",
                    !s0.copy().blockNativeDble);
            s0.blockNativeDble = true;

            final AtomicReference<ConfigStore.Settings> storeRef = new AtomicReference<>(s0);
            final DynamicEngineService.TelemetrySnapshot snap = new DynamicEngineService.TelemetrySnapshot();
            snap.serviceRunning = true;
            snap.isHdr = true;
            snap.hdrType = 2;
            snap.ceilingLaser = 1000;
            snap.appliedLaser = 310;
            snap.linearGain = 2.40f;
            snap.vssBackend = "MON_OUT";
            snap.nativeDbleType = 0;
            snap.dbleSuppressCount = 2;
            snap.lumaHist64[2] = 420;
            snap.peakRgbHist64[10] = 180;
            Arrays.fill(snap.lutCurve65, 2048);
            snap.lutCurve65[0] = 0;
            snap.lutCurve65[64] = 4095;
            final AtomicBoolean bypassRef = new AtomicBoolean(false);
            final AtomicReference<PresetBook> bookRef = new AtomicReference<>(PresetBook.starter(s0));

            WebControlServer server = new WebControlServer(0, new WebControlServer.Backend() {
                @Override
                public ConfigStore.Settings getSettings() {
                    return storeRef.get();
                }

                @Override
                public void updateSettings(ConfigStore.Settings next) {
                    storeRef.set(next.copy());
                }

                @Override
                public DynamicEngineService.TelemetrySnapshot getTelemetry() {
                    return snap;
                }

                @Override
                public boolean isBypassActive() {
                    return bypassRef.get();
                }

                @Override
                public void setBypassActive(boolean bypass) {
                    bypassRef.set(bypass);
                    snap.bypassActive = bypass;
                }

                @Override
                public PresetBook getPresets() {
                    return PresetBook.parse(bookRef.get().toJson());
                }

                @Override
                public void updatePresets(PresetBook book) {
                    bookRef.set(book);
                }
            });
            server.start();
            try {
                String baseUrl = "http://127.0.0.1:" + server.getPort();

                HttpResp html = httpCall(baseUrl, "GET", "/", null, null);
                check("Web UI GET / returns 200 HTML with 3 tabs (HDR10/SDR/Global), security headers & controls",
                        html.code == 200
                                && html.body.contains("XGIMI Dynamic Engine")
                                && html.body.contains("eotfCanvas")
                                && html.body.contains("tabHdr")
                                && html.body.contains("tabSdr")
                                && html.body.contains("tabGlobal")
                                && html.body.contains("profilePane")
                                && html.body.contains("globalPane")
                                && html.body.contains("brightenSpeed")
                                && html.body.contains("dimSpeed")
                                && html.body.contains("presetRow")
                                && html.body.contains("opticalScatterGuardEnabled")
                                && html.body.contains("fftbFadeMode")
                                && html.body.contains("blockNativeDble")
                                && !html.body.contains("ShadowExpansion")
                                && !html.body.contains("profTag6")
                                && html.body.contains("i<=5")
                                && html.body.contains("eotfModeBar")
                                && html.body.contains("sm_hist")
                                && html.body.contains("sm_wave")
                                && html.body.contains("setScopeMode('wave')")
                                && html.body.contains("data-pset=\"KneeMode\"")
                                && html.body.contains("kneeSlider")
                                && html.body.contains("lblKnee")
                                && html.body.contains("lblKneeInfo")
                                && html.body.contains("resetKnee()")
                                && !html.body.contains("nudgeProf('LowEndLutLiftPct'")
                                && !html.body.contains("nudgeProf('HighlightKneePct'")
                                && !html.body.contains("data-pset=\"HighlightKneePct\"")
                                && "nosniff".equals(html.xContentType)
                                && "DENY".equals(html.xFrame)
                                && "no-store".equals(html.cacheControl));

                HttpResp unauth = httpCall(baseUrl, "GET", "/api/status", null, null);
                check("Web UI unauth /api/status returns 401", unauth.code == 401);

                HttpResp authPre = httpCall(baseUrl, "GET", "/api/auth", null, null);
                check("Web UI /api/auth unauthenticated=false v1.6.0",
                        authPre.code == 200
                                && authPre.body.contains("\"authenticated\":false")
                                && authPre.body.contains("\"version\":\"1.6.0\""));

                HttpResp loginOk = httpCall(baseUrl, "POST", "/api/login", "{\"pin\":\"482915\"}", null);
                check("Web UI valid PIN login returns 200 + HttpOnly SameSite cookie",
                        loginOk.code == 200
                                && loginOk.setCookie != null
                                && loginOk.setCookie.contains("XGIMI_SID=")
                                && loginOk.setCookie.contains("HttpOnly")
                                && loginOk.setCookie.contains("SameSite=Strict"));
                String cookiePair = loginOk.setCookie.split(";")[0].trim();

                HttpResp statusOk = httpCall(baseUrl, "GET", "/api/status", null, cookiePair);
                check("Web UI authenticated /api/status returns telemetry, blockNativeDble, opticalScatterGuard & split settings",
                        statusOk.code == 200
                                && statusOk.body.contains("\"laser\":310")
                                && statusOk.body.contains("\"blockNativeDble\":true")
                                && statusOk.body.contains("\"brightenSpeed\":1,\"dimSpeed\":1")
                                && statusOk.body.contains("\"opticalScatterGuardEnabled\":false")
                                && statusOk.body.contains("\"irisMode\":4")
                                && statusOk.body.contains("\"sdrDimmingFloor\":25")
                                && statusOk.body.contains("\"hdrDimmingFloor\":25")
                                && statusOk.body.contains("\"sdrKneeMode\":0")
                                && statusOk.body.contains("\"hdrKneeMode\":0"));

                HttpResp teleOk = httpCall(baseUrl, "GET", "/api/telemetry", null, cookiePair);
                check("Web UI /api/telemetry returns histograms, lutLow16, nativeDble, scatterNits & EOTF params",
                        teleOk.code == 200
                                && teleOk.body.contains("\"lumaHist\":[0,0,420")
                                && teleOk.body.contains("\"peakHist\":")
                                && teleOk.body.contains("\"wf\":\"")
                                && teleOk.body.contains("\"wfPeak\":[")
                                && teleOk.body.contains("\"lutCurve\":[0,2048")
                                && teleOk.body.contains("\"lutLow16\":")
                                && teleOk.body.contains("\"baseCurve\":")
                                && teleOk.body.contains("\"baseLow16\":")
                                && teleOk.body.contains("\"codeScale\":")
                                && teleOk.body.contains("\"sdrLutMode\":")
                                && teleOk.body.contains("\"knee\":75")
                                && teleOk.body.contains("\"kneeMode\":0")
                                && teleOk.body.contains("\"manualKnee\":50")
                                && teleOk.body.contains("\"effKnee\":")
                                && teleOk.body.contains("\"peakNits\":170")
                                && teleOk.body.contains("\"nativeDble\":0")
                                && teleOk.body.contains("\"dbleSuppressed\":2")
                                && teleOk.body.contains("\"scatterNits\":"));

                check("ConfigStore.snapKnee preserves continuous 55..90 values and clamps bounds",
                        ConfigStore.snapKnee(72) == 72
                                && ConfigStore.snapKnee(40) == 55
                                && ConfigStore.snapKnee(99) == 90);

                HttpResp cfgPatch = httpCall(baseUrl, "POST", "/api/config",
                        "{\"enabled\":true,\"sdrDimmingFloor\":45,\"sdrDimmingStrength\":0,\"sdrHighlightKneePct\":68,"
                                + "\"sdrKneeMode\":1,\"sdrManualKneeInputPct\":55,"
                                + "\"sdrLowEndLutLiftPct\":12,\"sdrLutMode\":1,\"hdrDimmingFloor\":15,\"hdrDimmingStrength\":2,"
                                + "\"hdrHighlightKneePct\":72,\"hdrKneeMode\":1,\"hdrManualKneeInputPct\":48,\"hdrLowEndLutLiftPct\":-8,"
                                + "\"laserCurveMode\":2,\"measuredPeakNits\":220,"
                                + "\"lowLaserRedTrimPct\":-4,\"bypass\":true,\"blockNativeDble\":false,"
                                + "\"transitionSpeed\":0,"
                                + "\"opticalScatterGuardEnabled\":true,\"irisMode\":5}",
                        cookiePair);
                check("Web UI POST /api/config updates SDR/HDR10, transitionSpeed, blockNativeDble & optional Iris scatter guard",
                        cfgPatch.code == 200
                                && storeRef.get().enabled
                                && storeRef.get().brightenSpeed == ConfigStore.TRANSITION_LOW
                                && storeRef.get().dimSpeed == ConfigStore.TRANSITION_LOW
                                && !storeRef.get().blockNativeDble
                                && storeRef.get().opticalScatterGuardEnabled
                                && storeRef.get().irisMode == ConfigStore.IRIS_DYNAMIC
                                && storeRef.get().ansiContrastRatio == 750
                                && storeRef.get().sdrDimmingFloor == 45
                                && storeRef.get().sdrDimmingStrength == 0
                                && storeRef.get().sdrHighlightKneePct == 68
                                && storeRef.get().sdrKneeMode == ConfigStore.KNEE_MODE_MANUAL_INPUT
                                && storeRef.get().sdrManualKneeInputPct == 55
                                && storeRef.get().sdrLowEndLutLiftPct == 12
                                && storeRef.get().sdrLutMode == ConfigStore.SDR_LUT_DYNAMIC_GAMMA
                                && Math.abs(storeRef.get().sdrMaxLinearGain - 4.0f) < 0.01f
                                && storeRef.get().hdrDimmingFloor == 15
                                && storeRef.get().hdrDimmingStrength == 2
                                && storeRef.get().hdrHighlightKneePct == 72
                                && storeRef.get().hdrKneeMode == ConfigStore.KNEE_MODE_MANUAL_INPUT
                                && storeRef.get().hdrManualKneeInputPct == 48
                                && storeRef.get().hdrLowEndLutLiftPct == -8
                                && Math.abs(storeRef.get().hdrMaxLinearGain - 8.0f) < 0.01f
                                && storeRef.get().laserCurveMode == 2
                                && storeRef.get().measuredPeakNits == 220
                                && storeRef.get().lowLaserRedTrimPct == -4
                                && bypassRef.get());

                HttpResp cfgReenableDble = httpCall(baseUrl, "POST", "/api/config",
                        "{\"blockNativeDble\":true}", cookiePair);
                check("Web UI POST /api/config re-enables blockNativeDble=true",
                        cfgReenableDble.code == 200 && storeRef.get().blockNativeDble);

                // Presets and backup
                check("Web UI presets and backup need a login",
                        httpCall(baseUrl, "GET", "/api/presets", null, null).code == 401
                                && httpCall(baseUrl, "POST", "/api/presets", "{}", null).code == 401
                                && httpCall(baseUrl, "GET", "/api/backup", null, null).code == 401
                                && httpCall(baseUrl, "POST", "/api/backup", "{}", null).code == 401);
                HttpResp saved = httpCall(baseUrl, "POST", "/api/presets",
                        "{\"action\":\"save\",\"name\":\"Movie \\\"Night\\\"\"}", cookiePair);
                HttpResp backup = httpCall(baseUrl, "GET", "/api/backup", null, cookiePair);
                HttpResp sports = httpCall(baseUrl, "POST", "/api/presets",
                        "{\"action\":\"apply\",\"name\":\"Sports\"}", cookiePair);
                check("Web UI saves and applies presets without touching calibration or engine state",
                        saved.code == 200 && saved.body.contains("\"active\":\"Movie \\\"Night\\\"\"")
                                && sports.code == 200 && sports.body.contains("\"active\":\"Sports\"")
                                && storeRef.get().brightenSpeed == ConfigStore.TRANSITION_HIGH
                                && storeRef.get().enabled
                                && storeRef.get().measuredPeakNits == 220
                                && storeRef.get().lowLaserRedTrimPct == -4);
                check("Backup never contains the PIN",
                        backup.code == 200 && !backup.body.contains("482915") && !backup.body.toLowerCase().contains("pin"));
                httpCall(baseUrl, "POST", "/api/presets", "{\"action\":\"delete\",\"name\":\"Daytime\"}", cookiePair);
                boolean deleted = !bookRef.get().contains("Daytime");
                HttpResp junk = httpCall(baseUrl, "POST", "/api/backup", "{\"sdrDimmingFloor\":99}", cookiePair);
                boolean untouched = storeRef.get().sdrDimmingFloor != 99;
                HttpResp restored = httpCall(baseUrl, "POST", "/api/backup", backup.body, cookiePair);
                check("Backup restores settings and presets; other files are rejected unchanged",
                        deleted && junk.code == 400 && untouched && restored.code == 200
                                && storeRef.get().sdrDimmingFloor == 45
                                && storeRef.get().brightenSpeed == ConfigStore.TRANSITION_LOW
                                && "482915".equals(storeRef.get().webUiPin)
                                && bookRef.get().contains("Daytime") && bookRef.get().contains("Movie \"Night\""));

                // PIN rotation invalidates active sessions immediately
                storeRef.get().webUiPin = "990011";
                server.invalidateAllSessions();
                HttpResp postInvalidate = httpCall(baseUrl, "GET", "/api/status", null, cookiePair);
                check("Web UI PIN rotation invalidates existing cookie (401)", postInvalidate.code == 401);

                // Fresh login + logout invalidates cookie
                HttpResp login2 = httpCall(baseUrl, "POST", "/api/login", "{\"pin\":\"990011\"}", null);
                String cookie2 = login2.setCookie.split(";")[0].trim();
                HttpResp logout = httpCall(baseUrl, "POST", "/api/logout", "{}", cookie2);
                HttpResp afterLogout = httpCall(baseUrl, "GET", "/api/status", null, cookie2);
                check("Web UI logout clears session (401 afterwards)",
                        logout.code == 200 && afterLogout.code == 401);

                // 5-strike rate limiting locks out IP (401 x4 -> 429 on 5th & subsequent valid PIN)
                for (int i = 0; i < 4; i++) {
                    HttpResp bad = httpCall(baseUrl, "POST", "/api/login", "{\"pin\":\"000000\"}", null);
                    check("Web UI bad PIN attempt " + (i + 1) + " returns 401", bad.code == 401);
                }
                HttpResp fifthBad = httpCall(baseUrl, "POST", "/api/login", "{\"pin\":\"000000\"}", null);
                HttpResp blockedValid = httpCall(baseUrl, "POST", "/api/login", "{\"pin\":\"990011\"}", null);
                check("Web UI 5th bad PIN triggers 429 lockout blocking even valid PIN",
                        fifthBad.code == 429 && blockedValid.code == 429);
            } finally {
                server.stop();
            }
        } catch (Exception e) {
            failed++;
            System.out.println("FAIL: WebControlServer exception: " + e);
            e.printStackTrace(System.out);
        }
    }
}
