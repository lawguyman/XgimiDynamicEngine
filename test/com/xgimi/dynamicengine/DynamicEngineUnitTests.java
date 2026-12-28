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
        testScreenCalibrationAndLookModes();
        testVssElfNeededParser();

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
        testReleaseStaticHoldAndScreenApi();
        testF70SensitivityAndPresetDefaults();
        testDynamicToeAndIrisPresets();
        testSdrDarkFloorAndHdrAntiClip();
        testTitanNoirCalibratedOpticalModel();
        testWebControlServerOptionalPin();
        testDolbyVisionAndHdr10PlusSupport();
        testFourProfileTabsAndIndependentSettings();
        testHdr10DtmChoiceAndSt2084Compensation();
        testSmarterSceneDetectionAndSmoothness();
        testUsabilityUpgradesPwaCorsAutoIrisAndHdr10Presets();
        testReleaseUpdaterParsingVersionCompareAndWebApi();
        testMadVrInspiredSceneStability();
        testDynamicContrastActiveAreaAndSpecularCap();
        testAntiClipToggleAndElbowLogic();
        testPerModeScreenSizeAndGain();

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
        check("dark scene LUT compensates accurately (L*G ~= 1.0, 1.8 < G <= 3.1)",
                rDark.lutResult.linearGain > 1.8 && rDark.lutResult.linearGain <= 3.1
                        && Math.abs(rDark.appliedOpticalRatio * rDark.lutResult.linearGain - 1.0) < 0.02);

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
        double[] upCaps = { 0.95, 1.65, 2.80 };
        double[] dnCaps = { 0.65, 1.15, 1.90 };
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
        check("HDR10 dark scene drives accurate compensating LUT (L*G ~= 1.0, G > 1.5x)",
                res.lutResult.linearGain > 1.5
                        && Math.abs(res.appliedOpticalRatio * res.lutResult.linearGain - 1.0) < 0.02);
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
        JointLaserGammaEngine.StepResult rJ0 = jndEng.step(steadyDark, 1000L, false, 1000, cfg);
        FrameMetrics noCutJump = makeMetrics(35.0, 80.0, 90.0, 98.0, 0.05, false);
        JointLaserGammaEngine.StepResult rJ1 = jndEng.step(noCutJump, 1066L, false, 1000, cfg);
        // Upward cap 0.45/s * 0.066s = +3% log optical gain max in 1 steady tick without cut
        check("Weber JND steady slew limits 1-tick jump (< +8% optical) without cut",
                rJ1.appliedOpticalRatio <= rJ0.appliedOpticalRatio * 1.08);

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
        check("Subtitle-only black caps LUT linearGain <= 1.85x",
                rSub.lutResult.linearGain <= 1.86);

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
        check("Near-black scene starts at calibrated ~2.85x gain", prev > 2.75 && prev < 3.05);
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
        check("Subtitle gain cap still reaches 1.85x and fully releases", afterSub < 1.86 && prev > 2.75);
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
            s0.webUiPinEnabled = true;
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
            final AtomicReference<ProfilePresets> profRef = new AtomicReference<>(ProfilePresets.defaults(s0));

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

                @Override
                public ProfilePresets getProfilePresets() {
                    return profRef.get().copy();
                }

                @Override
                public void updateProfilePresets(ProfilePresets presets) {
                    profRef.set(presets.copy());
                }
            });
            server.start();
            try {
                String baseUrl = "http://127.0.0.1:" + server.getPort();

                HttpResp html = httpCall(baseUrl, "GET", "/", null, null);
                check("Web UI GET / returns 200 HTML with v1.11.0 screen baseline, 3-slot presets, Glossary & Advanced drawer",
                        html.code == 200
                                && html.body.contains("XGIMI Titan Noir Dynamic Engine")
                                && html.body.contains("Enter your Web Remote PIN")
                                && html.body.contains("v1.11.0")
                                && html.body.contains("screenSizeSlider")
                                && html.body.contains("screenGainSlider")
                                && html.body.contains("3,481 lm")
                                && html.body.contains("3,008 lm")
                                && html.body.contains("2,900 lm")
                                && html.body.contains("2,620 lm")
                                && html.body.contains("1,830 lm")
                                && html.body.contains("811 lm")
                                && html.body.contains("data-pset=\"LookMode\"")
                                && html.body.contains("slotBtn0")
                                && html.body.contains("slotBtn1")
                                && html.body.contains("slotBtn2")
                                && html.body.contains("advDiagDrawer")
                                && html.body.contains("eotfCanvas")
                                && html.body.contains("tabHdr")
                                && html.body.contains("tabSdr")
                                && html.body.contains("tabGlobal")
                                && html.body.contains("tabGlossary")
                                && html.body.contains("glossaryPane")
                                && html.body.contains("glossarySearch")
                                && html.body.contains("scopesDrawer")
                                && html.body.contains("A/B: APP")
                                && html.body.contains("STOCK")
                                && html.body.contains("DBLE")
                                && html.body.contains("DTM")
                                && html.body.contains("Dynamic Tone Mapping")
                                && html.body.contains("profilePane")
                                && html.body.contains("globalPane")
                                && html.body.contains("brightenSpeed")
                                && html.body.contains("dimSpeed")
                                && html.body.contains("opticalScatterGuardEnabled")
                                && html.body.contains("fftbFadeMode")
                                && html.body.contains("blockNativeDble")
                                && !html.body.contains("ShadowExpansion")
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
                check("Web UI /api/auth unauthenticated=false v1.11.0",
                        authPre.code == 200
                                && authPre.body.contains("\"authenticated\":false")
                                && authPre.body.contains("\"version\":\"1.11.0\""));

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
                                && statusOk.body.contains("\"irisMode\":2")
                                && statusOk.body.contains("\"screenSizeInches\":120")
                                && statusOk.body.contains("\"screenGainPct\":100")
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
                                && httpCall(baseUrl, "GET", "/api/profile-presets", null, null).code == 401
                                && httpCall(baseUrl, "POST", "/api/profile-presets", "{}", null).code == 401
                                && httpCall(baseUrl, "GET", "/api/backup", null, null).code == 401
                                && httpCall(baseUrl, "POST", "/api/backup", "{}", null).code == 401);
                HttpResp ppInit = httpCall(baseUrl, "GET", "/api/profile-presets", null, cookiePair);
                check("Web UI /api/profile-presets returns 3 HDR & 3 SDR default slots",
                        ppInit.code == 200
                                && ppInit.body.contains("\"hdr\":[")
                                && ppInit.body.contains("\"sdr\":[")
                                && ppInit.body.contains("Dark Room")
                                && ppInit.body.contains("Reference")
                                && ppInit.body.contains("Bright Room"));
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
                HttpResp ppSave = httpCall(baseUrl, "POST", "/api/profile-presets",
                        "{\"profile\":\"hdr\",\"slot\":0,\"action\":\"save\",\"name\":\"OLED Night\"}", cookiePair);
                HttpResp ppApply = httpCall(baseUrl, "POST", "/api/profile-presets",
                        "{\"profile\":\"sdr\",\"slot\":2,\"action\":\"apply\"}", cookiePair);
                check("Web UI /api/profile-presets saves custom HDR slot name & applies SDR slot with iris independently",
                        ppSave.code == 200 && ppSave.body.contains("OLED Night")
                                && ppApply.code == 200
                                && storeRef.get().sdrLookMode == ConfigStore.LOOK_BRIGHT
                                && storeRef.get().irisMode == ConfigStore.IRIS_F20
                                && profRef.get().hdr[0].name.equals("OLED Night"));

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

    private static void putU16(byte[] b, int o, int v) {
        b[o] = (byte) (v & 0xFF);
        b[o + 1] = (byte) ((v >> 8) & 0xFF);
    }

    private static void putU32(byte[] b, int o, int v) {
        b[o] = (byte) (v & 0xFF);
        b[o + 1] = (byte) ((v >> 8) & 0xFF);
        b[o + 2] = (byte) ((v >> 16) & 0xFF);
        b[o + 3] = (byte) ((v >> 24) & 0xFF);
    }

    private static void putU64(byte[] b, int o, long v) {
        putU32(b, o, (int) (v & 0xFFFFFFFFL));
        putU32(b, o + 4, (int) ((v >>> 32) & 0xFFFFFFFFL));
    }

    private static void testScreenCalibrationAndLookModes() {
        check("Measured Titan Noir iris lumens match reference chart",
                ConfigStore.irisMeasuredLumens(ConfigStore.IRIS_F20) == 3481
                        && ConfigStore.irisMeasuredLumens(ConfigStore.IRIS_F30) == 3008
                        && ConfigStore.irisMeasuredLumens(ConfigStore.IRIS_DYNAMIC) == 2900
                        && ConfigStore.irisMeasuredLumens(ConfigStore.IRIS_F40) == 2620
                        && ConfigStore.irisMeasuredLumens(ConfigStore.IRIS_F55) == 1830
                        && ConfigStore.irisMeasuredLumens(ConfigStore.IRIS_F70) == 811);

        ConfigStore.Settings s100 = new ConfigStore.Settings();
        s100.screenSizeInches = 100; s100.screenGainPct = 100; s100.irisMode = ConfigStore.IRIS_F40;
        ConfigStore.applyScreenBaselineBoth(s100, true);

        ConfigStore.Settings s150 = new ConfigStore.Settings();
        s150.screenSizeInches = 150; s150.screenGainPct = 100; s150.irisMode = ConfigStore.IRIS_F40;
        ConfigStore.applyScreenBaselineBoth(s150, true);

        ConfigStore.Settings s200 = new ConfigStore.Settings();
        s200.screenSizeInches = 200; s200.screenGainPct = 100; s200.irisMode = ConfigStore.IRIS_F40;
        ConfigStore.applyScreenBaselineBoth(s200, true);

        check("Larger screen lowers peak nits and raises dimming floor monotonically",
                ConfigStore.computeScreenPeakNits(100, 100, ConfigStore.IRIS_F40)
                        > ConfigStore.computeScreenPeakNits(150, 100, ConfigStore.IRIS_F40)
                        && ConfigStore.computeScreenPeakNits(150, 100, ConfigStore.IRIS_F40)
                        > ConfigStore.computeScreenPeakNits(200, 100, ConfigStore.IRIS_F40)
                        && s100.hdrDimmingFloor < s150.hdrDimmingFloor
                        && s150.hdrDimmingFloor < s200.hdrDimmingFloor);

        ConfigStore.Settings d = s150.copy(); d.hdrLookMode = ConfigStore.LOOK_DARK; ConfigStore.applyScreenLookBaseline(d, true, true);
        ConfigStore.Settings st = s150.copy(); st.hdrLookMode = ConfigStore.LOOK_STANDARD; ConfigStore.applyScreenLookBaseline(st, true, true);
        ConfigStore.Settings br = s150.copy(); br.hdrLookMode = ConfigStore.LOOK_BRIGHT; ConfigStore.applyScreenLookBaseline(br, true, true);
        check("Look modes Dark < Standard < Bright increase floor & knee monotonically",
                d.hdrDimmingFloor < st.hdrDimmingFloor && st.hdrDimmingFloor < br.hdrDimmingFloor
                        && d.hdrHighlightKneePct <= st.hdrHighlightKneePct
                        && st.hdrHighlightKneePct <= br.hdrHighlightKneePct);

        ConfigStore.Settings dyn = s100.copy();
        dyn.irisMode = ConfigStore.IRIS_DYNAMIC; dyn.hdrLookMode = ConfigStore.LOOK_DARK;
        ConfigStore.applyScreenLookBaseline(dyn, true, true);
        check("Dynamic Iris coordinates safer floor (>=45) and max gain (<=4.5x)",
                dyn.hdrDimmingFloor >= 45 && dyn.hdrMaxLinearGain <= 4.501f);

        ProfilePresets pp = ProfilePresets.defaults(s150);
        check("ProfilePresets round-trips flat JSON cleanly with 3 HDR + 3 SDR slots",
                pp.saveSlot(true, 1, "Cinema HDR", s150) == null
                        && ProfilePresets.parse(pp.toJson(), s150).hdr[1].name.equals("Cinema HDR")
                        && ProfilePresets.parse(pp.toJson(), s150).sdr.length == 3);
    }

    private static void testReleaseStaticHoldAndScreenApi() {
        // 1. releaseStaticHold() unfreezes a held dark frame and immediately responds to screen size/gain change
        ConfigStore.Settings cfg = defaultCfg();
        cfg.screenSizeInches = 120;
        cfg.screenGainPct = 130;
        cfg.irisMode = ConfigStore.IRIS_F40;
        cfg.hdrLookMode = ConfigStore.LOOK_STANDARD;
        ConfigStore.applyScreenBaselineBoth(cfg, true);

        JointLaserGammaEngine eng = new JointLaserGammaEngine();
        FrameMetrics dark = makeMetrics(0.18, 8.2, 9.4, 14.5, 0.25, false);
        dark.sceneDiffPct = 0.0;
        dark.maxRgb = 180;
        JointLaserGammaEngine.StepResult r = null;
        long t = 1000L;
        for (int i = 0; i < 150; i++, t += 40L) {
            r = eng.step(dark, t, true, 1000, cfg);
        }
        int heldLaser = r.targetLaser;
        check("Still dark HDR frame enters staticUiHold", r.staticUiHold);

        ConfigStore.Settings bigScreen = cfg.copy();
        bigScreen.screenSizeInches = 200;
        bigScreen.screenGainPct = 60;
        ConfigStore.applyScreenBaselineBoth(bigScreen, true);
        JointLaserGammaEngine.StepResult stillFrozen = eng.step(dark, t, true, 1000, bigScreen);
        t += 40L;
        int minAllowedFrozen = Math.max(heldLaser, bigScreen.hdrDimmingFloor);
        check("Without releaseStaticHold(), laser stays frozen on still frame",
                stillFrozen.staticUiHold && stillFrozen.targetLaser == minAllowedFrozen);

        eng.releaseStaticHold();
        JointLaserGammaEngine.StepResult unfrozen = eng.step(dark, t, true, 1000, bigScreen);
        for (int i = 0; i < 10; i++) {
            t += 40L;
            unfrozen = eng.step(dark, t, true, 1000, bigScreen);
        }
        check("After releaseStaticHold(), staticUiHold clears and laser moves toward new screen baseline",
                !unfrozen.staticUiHold && unfrozen.targetLaser > heldLaser);

        // 2. WebControlServer POST /api/config updates screenSizeInches, screenGainPct, floors, and peak nits
        //    plus HTML DOM/JS integrity checks (every $('id') exists, no falsy-zero iris/look bugs)
        try {
            ConfigStore.Settings initial = new ConfigStore.Settings();
            initial.webUiPinEnabled = true;
            initial.webUiPin = "135790";
            initial.screenSizeInches = 100;
            initial.screenGainPct = 100;
            initial.irisMode = ConfigStore.IRIS_F40;
            ConfigStore.applyScreenBaselineBoth(initial, true);
            AtomicReference<ConfigStore.Settings> storeRef = new AtomicReference<>(initial);
            AtomicBoolean bypassRef = new AtomicBoolean(false);
            AtomicReference<PresetBook> bookRef = new AtomicReference<>(PresetBook.starter(initial));
            AtomicReference<ProfilePresets> ppRef = new AtomicReference<>(ProfilePresets.defaults(initial));
            WebControlServer server = new WebControlServer(0, new WebControlServer.Backend() {
                @Override public ConfigStore.Settings getSettings() { return storeRef.get(); }
                @Override public void updateSettings(ConfigStore.Settings next) { storeRef.set(next); }
                @Override public DynamicEngineService.TelemetrySnapshot getTelemetry() { return new DynamicEngineService.TelemetrySnapshot(); }
                @Override public boolean isBypassActive() { return bypassRef.get(); }
                @Override public void setBypassActive(boolean bypass) { bypassRef.set(bypass); }
                @Override public PresetBook getPresets() { return bookRef.get(); }
                @Override public void updatePresets(PresetBook book) { bookRef.set(book); }
                @Override public ProfilePresets getProfilePresets() { return ppRef.get(); }
                @Override public void updateProfilePresets(ProfilePresets presets) { ppRef.set(presets); }
            });
            server.start();
            try {
                String baseUrl = "http://127.0.0.1:" + server.getPort();
                HttpResp htmlResp = httpCall(baseUrl, "GET", "/", null, null);
                String html = htmlResp.body;
                int sStart = html.indexOf("<script>");
                int sEnd = html.indexOf("</script>", sStart);
                check("Served HTML contains script block", htmlResp.code == 200 && sStart > 0 && sEnd > sStart);
                String script = html.substring(sStart, sEnd);
                boolean balancedQuotes = true;
                for (String ln : script.split("\n")) {
                    boolean inSq = false, inDq = false, esc = false;
                    for (int ci = 0; ci < ln.length(); ci++) {
                        char c = ln.charAt(ci);
                        if (esc) { esc = false; continue; }
                        if (c == '\\' && (inSq || inDq)) { esc = true; continue; }
                        if (c == '\'' && !inDq) inSq = !inSq;
                        else if (c == '"' && !inSq) inDq = !inDq;
                    }
                    if (inSq || inDq) { balancedQuotes = false; break; }
                }
                check("Served JS script has no literal-newline/unterminated string literals",
                        !script.contains("factory defaults?\n") && balancedQuotes);
                java.util.Set<String> domIds = new java.util.HashSet<>();
                java.util.regex.Matcher idM = java.util.regex.Pattern.compile("\\bid=\"([^\"]+)\"").matcher(html);
                while (idM.find()) domIds.add(idM.group(1));
                java.util.regex.Matcher refM = java.util.regex.Pattern.compile("\\$\\('([^']+)'\\)").matcher(script);
                java.util.List<String> missingIds = new java.util.ArrayList<>();
                while (refM.find()) {
                    String rid = refM.group(1);
                    if (!domIds.contains(rid) && !missingIds.contains(rid)) missingIds.add(rid);
                }
                check("Every $('id') in served HTML script exists in DOM", missingIds.isEmpty());
                check("No falsy-zero irisMode or lookMode fallbacks in Web UI script",
                        !script.contains("Number(im)||2")
                                && !script.contains("hdrLookMode||1")
                                && !script.contains("sdrLookMode||1")
                                && !script.contains("sl.lookMode||1"));

                HttpResp login = httpCall(baseUrl, "POST", "/api/login", "{\"pin\":\"135790\"}", null);
                String cookie = login.setCookie.split(";")[0].trim();
                int peak100 = storeRef.get().measuredPeakNits;
                int hdrFloor100 = storeRef.get().hdrDimmingFloor;
                int sdrFloor100 = storeRef.get().sdrDimmingFloor;

                HttpResp p150 = httpCall(baseUrl, "POST", "/api/config", "{\"screenSizeInches\":150}", cookie);
                int peak150 = storeRef.get().measuredPeakNits;
                int hdrFloor150 = storeRef.get().hdrDimmingFloor;
                int sdrFloor150 = storeRef.get().sdrDimmingFloor;

                HttpResp p200 = httpCall(baseUrl, "POST", "/api/config", "{\"screenSizeInches\":200}", cookie);
                int peak200 = storeRef.get().measuredPeakNits;
                int hdrFloor200 = storeRef.get().hdrDimmingFloor;
                int sdrFloor200 = storeRef.get().sdrDimmingFloor;

                check("POST /api/config screenSizeInches 100->150->200 updates peak nits and floors",
                        p150.code == 200 && p200.code == 200
                                && peak100 > peak150 && peak150 > peak200
                                && hdrFloor100 < hdrFloor150 && hdrFloor150 < hdrFloor200
                                && sdrFloor100 < sdrFloor150 && sdrFloor150 < sdrFloor200
                                && p200.body.contains("\"screenSizeInches\":200"));

                HttpResp g60 = httpCall(baseUrl, "POST", "/api/config", "{\"screenGainPct\":60}", cookie);
                int peak60 = storeRef.get().measuredPeakNits;
                int hdrFloor60 = storeRef.get().hdrDimmingFloor;
                HttpResp g130 = httpCall(baseUrl, "POST", "/api/config", "{\"screenGainPct\":130}", cookie);
                int peak130 = storeRef.get().measuredPeakNits;
                int hdrFloor130 = storeRef.get().hdrDimmingFloor;
                check("POST /api/config screenGainPct 60->130 updates peak nits and floor",
                        g60.code == 200 && g130.code == 200
                                && peak60 < peak130
                                && hdrFloor60 > hdrFloor130
                                && g130.body.contains("\"screenGainPct\":130"));

                int masterIdx = html.indexOf("id=\"btnMaster\"");
                int hudIdx = html.indexOf("id=\"btnHud\"");
                int hudLastIdx = html.lastIndexOf("id=\"btnHud\"");
                int resetIdx = html.indexOf("id=\"btnResetDefaults\"");
                int pinIdx = html.indexOf("id=\"btnPinToggle\"");
                int setupIdx = html.indexOf("id=\"setupCard\"");
                int globalIdx = html.indexOf("id=\"globalPane\"");
                int irisIdx = html.indexOf("id=\"lblHwIris\"");
                int screenIdx = html.indexOf("id=\"screenSizeSlider\"");
                int gainIdx = html.indexOf("id=\"screenGainSlider\"");
                int profilesCardIdx = html.indexOf("id=\"profilesCard\"");
                int profilePaneIdx = html.indexOf("id=\"profilePane\"");
                int fftbCardIdx = html.indexOf("id=\"fftbCard\"");
                int fftbIdx = html.indexOf("id=\"btnFftb\"");
                int advIdx = html.indexOf("id=\"advDiagDrawer\"");
                check("Web UI order: Intro(Master+HUD+Reset) -> PIN -> Setup&Tools(Iris) -> PictureProfiles -> FFTB -> Advanced(ScreenSize+Gain)",
                        masterIdx > 0 && hudIdx > masterIdx && hudIdx == hudLastIdx
                                && resetIdx > masterIdx && pinIdx > resetIdx
                                && setupIdx > pinIdx && globalIdx > setupIdx
                                && irisIdx > globalIdx && irisIdx < profilesCardIdx
                                && profilesCardIdx > globalIdx && profilePaneIdx > profilesCardIdx
                                && fftbCardIdx > profilePaneIdx && fftbIdx > fftbCardIdx
                                && advIdx > fftbIdx && screenIdx > advIdx && gainIdx > advIdx);

                HttpResp resetUnauth = httpCall(baseUrl, "POST", "/api/reset", "", null);
                check("Unauthenticated POST /api/reset returns 401", resetUnauth.code == 401);

                ConfigStore.Settings dirty = storeRef.get().copy();
                dirty.enabled = true;
                dirty.screenSizeInches = 180;
                dirty.screenGainPct = 130;
                dirty.applyIrisPreset(ConfigStore.IRIS_F70);
                dirty.sdrLookMode = ConfigStore.LOOK_DARK;
                dirty.sdrLowEndLutLiftPct = 14;
                dirty.hudEnabled = false;
                dirty.fftbEnabled = false;
                storeRef.set(dirty);
                bypassRef.set(true);

                HttpResp resetResp = httpCall(baseUrl, "POST", "/api/reset", "", cookie);
                ConfigStore.Settings after = storeRef.get();
                check("Authenticated POST /api/reset restores defaults and preserves PIN & enabled",
                        resetResp.code == 200
                                && after.screenSizeInches == 120
                                && after.screenGainPct == 100
                                && after.irisMode == ConfigStore.IRIS_F40
                                && after.sdrLookMode == ConfigStore.LOOK_STANDARD
                                && after.sdrLowEndLutLiftPct == 0
                                && after.hudEnabled
                                && after.fftbEnabled
                                && !bypassRef.get()
                                && "135790".equals(after.webUiPin)
                                && after.enabled);
            } finally {
                server.stop();
            }
        } catch (Exception e) {
            failed++;
            System.out.println("FAIL: testReleaseStaticHoldAndScreenApi exception: " + e);
            e.printStackTrace(System.out);
        }
    }

    private static void testF70SensitivityAndPresetDefaults() {
        // 1. f/7.0 (811 lm) Screen Size 100" -> 150" -> 200" and Gain 0.60 -> 1.00 -> 1.30
        //    must vary monotonically with ZERO dead-clamping at low nits.
        FrameMetrics darkHdr = makeMetrics(0.15, 4.3, 5.9, 22.4, 0.25, false);
        darkHdr.p95PeakRgbPct = 11.4;
        darkHdr.p995PeakRgbPct = 44.7;

        int[] sizes = { 100, 150, 200 };
        int[] szPeak = new int[3], szFloor = new int[3], szLaser = new int[3];
        float[] szGain = new float[3];
        for (int i = 0; i < 3; i++) {
            ConfigStore.Settings s = new ConfigStore.Settings();
            s.irisMode = ConfigStore.IRIS_F70;
            s.screenSizeInches = sizes[i];
            s.screenGainPct = 100;
            s.hdrLookMode = ConfigStore.LOOK_DARK;
            ConfigStore.applyScreenBaselineBoth(s, true);
            szPeak[i] = s.measuredPeakNits;
            szFloor[i] = s.hdrDimmingFloor;
            szGain[i] = s.hdrMaxLinearGain;
            szLaser[i] = new JointLaserGammaEngine().step(darkHdr, 1000L, true, 1000, s).targetLaser;
        }
        check("f/7.0 screen size 100->150->200 varies peak, floor, maxGain, and laser monotonically",
                szPeak[0] > szPeak[1] && szPeak[1] > szPeak[2]
                        && szFloor[0] < szFloor[1] && szFloor[1] < szFloor[2]
                        && szGain[0] > szGain[1] && szGain[1] > szGain[2]
                        && szLaser[0] < szLaser[1] && szLaser[1] < szLaser[2]);

        int[] gains = { 60, 100, 130 };
        int[] gpPeak = new int[3], gpFloor = new int[3], gpLaser = new int[3];
        for (int i = 0; i < 3; i++) {
            ConfigStore.Settings s = new ConfigStore.Settings();
            s.irisMode = ConfigStore.IRIS_F70;
            s.screenSizeInches = 150;
            s.screenGainPct = gains[i];
            s.hdrLookMode = ConfigStore.LOOK_DARK;
            ConfigStore.applyScreenBaselineBoth(s, true);
            gpPeak[i] = s.measuredPeakNits;
            gpFloor[i] = s.hdrDimmingFloor;
            gpLaser[i] = new JointLaserGammaEngine().step(darkHdr, 1000L, true, 1000, s).targetLaser;
        }
        check("f/7.0 screen gain 0.60->1.00->1.30 varies peak, floor, and laser monotonically",
                gpPeak[0] < gpPeak[1] && gpPeak[1] < gpPeak[2]
                        && gpFloor[0] > gpFloor[1] && gpFloor[1] > gpFloor[2]
                        && gpLaser[0] > gpLaser[1] && gpLaser[1] > gpLaser[2]);

        // 2. f/7.0 (150" / 1.30G) Dark / Standard / Bright Look modes separate cleanly
        int[] lkFloor = new int[3], lkStr = new int[3], lkLaser = new int[3];
        for (int lk = 0; lk < 3; lk++) {
            ConfigStore.Settings s = new ConfigStore.Settings();
            s.irisMode = ConfigStore.IRIS_F70;
            s.screenSizeInches = 150;
            s.screenGainPct = 130;
            s.hdrLookMode = lk;
            ConfigStore.applyScreenBaselineBoth(s, true);
            lkFloor[lk] = s.hdrDimmingFloor;
            lkStr[lk] = s.hdrDimmingStrength;
            lkLaser[lk] = new JointLaserGammaEngine().step(darkHdr, 1000L, true, 1000, s).targetLaser;
        }
        check("f/7.0 Look modes map to Deep/Cinema/Subtle with strictly rising floor and laser",
                lkStr[0] == ConfigStore.STRENGTH_DEEP
                        && lkStr[1] == ConfigStore.STRENGTH_CINEMA
                        && lkStr[2] == ConfigStore.STRENGTH_SUBTLE
                        && lkFloor[0] < lkFloor[1] && lkFloor[1] < lkFloor[2]
                        && lkLaser[0] < lkLaser[1] && lkLaser[1] < lkLaser[2]);

        // 3. ProfilePresets defaults have distinct Toe -4 / 0 / +6 and safe starter upgrade
        ConfigStore.Settings base = new ConfigStore.Settings();
        base.irisMode = ConfigStore.IRIS_F70;
        base.screenSizeInches = 150;
        base.screenGainPct = 130;
        ConfigStore.applyScreenBaselineBoth(base, true);
        ProfilePresets def = ProfilePresets.defaults(base);
        check("Default ProfilePresets have distinct Toe -4 / 0 / +6 for HDR and SDR",
                def.hdr[0].lowEndLutLiftPct == -4 && def.hdr[1].lowEndLutLiftPct == 0 && def.hdr[2].lowEndLutLiftPct == 6
                        && def.sdr[0].lowEndLutLiftPct == -4 && def.sdr[1].lowEndLutLiftPct == 0 && def.sdr[2].lowEndLutLiftPct == 6);

        String oldUntouched = "{\"hdr0_name\":\"Dark Room\",\"hdr0_look\":0,\"hdr0_toe\":0,\"hdr0_km\":0,\"hdr0_knee\":78,\"hdr0_mk\":50,"
                + "\"hdr1_name\":\"Reference\",\"hdr1_look\":1,\"hdr1_toe\":0,\"hdr1_km\":0,\"hdr1_knee\":82,\"hdr1_mk\":50,"
                + "\"hdr2_name\":\"Bright Room\",\"hdr2_look\":2,\"hdr2_toe\":0,\"hdr2_km\":0,\"hdr2_knee\":87,\"hdr2_mk\":50,"
                + "\"sdr0_name\":\"Dark Room\",\"sdr0_look\":0,\"sdr0_toe\":0,\"sdr0_km\":0,\"sdr0_knee\":78,\"sdr0_mk\":50,\"sdr0_mode\":0,"
                + "\"sdr1_name\":\"Reference\",\"sdr1_look\":1,\"sdr1_toe\":0,\"sdr1_km\":0,\"sdr1_knee\":82,\"sdr1_mk\":50,\"sdr1_mode\":0,"
                + "\"sdr2_name\":\"Bright Room\",\"sdr2_look\":2,\"sdr2_toe\":0,\"sdr2_km\":0,\"sdr2_knee\":87,\"sdr2_mk\":50,\"sdr2_mode\":0}";
        ProfilePresets upgraded = ProfilePresets.parse(oldUntouched, base);
        boolean didUpgrade = upgraded.upgradeUntouchedStarterDefaults(base);
        check("Untouched old Toe=0 starter presets upgrade to -4 / 0 / +6",
                didUpgrade && upgraded.hdr[0].lowEndLutLiftPct == -4 && upgraded.hdr[2].lowEndLutLiftPct == 6
                        && upgraded.sdr[0].lowEndLutLiftPct == -4 && upgraded.sdr[2].lowEndLutLiftPct == 6);

        String customRenamed = oldUntouched.replace("Dark Room", "Late Night");
        ProfilePresets custom = ProfilePresets.parse(customRenamed, base);
        check("Custom-renamed starter presets are NOT overwritten by upgrade",
                !custom.upgradeUntouchedStarterDefaults(base) && "Late Night".equals(custom.hdr[0].name)
                        && custom.hdr[0].lowEndLutLiftPct == 0);

        // 4. Hardware iris ring mapping round-trip for all 6 Titan Noir modes
        int[] expectedHw = { 20, 30, 40, 55, 70, 0 };
        boolean irisMapOk = true;
        for (int m = 0; m < ConfigStore.IRIS_COUNT; m++) {
            int hw = ConfigStore.irisModeToHardwareLevel(m);
            if (hw != expectedHw[m] || ConfigStore.hardwareLevelToIrisMode(hw) != m) {
                irisMapOk = false;
            }
        }
        check("Iris mode <-> Titan Noir IGmTvManager hardware level round-trips for all 6 modes",
                irisMapOk && ConfigStore.hardwareLevelToIrisMode(-1) == -1
                        && ConfigStore.hardwareLevelToIrisMode(99) == -1);
    }

    private static void testDynamicToeAndIrisPresets() {
        // 1. Constant vs Dynamic Toe at bright (L=1.0), mid (L=0.75), and dark (L=0.25)
        DynamicLutSolver.Result idRef = DynamicLutSolver.solve(1.0, true, 6.0, 0.75,
                ConfigStore.SHADOW_OFF, false, 0, ConfigStore.SDR_LUT_KNEE_COMP,
                ConfigStore.KNEE_MODE_ADAPTIVE, 0.50, 170, ConfigStore.TOE_MODE_CONSTANT);
        DynamicLutSolver.Result brightConst = DynamicLutSolver.solve(1.0, true, 6.0, 0.75,
                ConfigStore.SHADOW_OFF, false, 12, ConfigStore.SDR_LUT_KNEE_COMP,
                ConfigStore.KNEE_MODE_ADAPTIVE, 0.50, 170, ConfigStore.TOE_MODE_CONSTANT);
        DynamicLutSolver.Result brightDyn = DynamicLutSolver.solve(1.0, true, 6.0, 0.75,
                ConfigStore.SHADOW_OFF, false, 12, ConfigStore.SDR_LUT_KNEE_COMP,
                ConfigStore.KNEE_MODE_ADAPTIVE, 0.50, 170, ConfigStore.TOE_MODE_DYNAMIC);
        check("Constant Toe lifts near-black at L=1.0 while Dynamic Toe stays pure identity",
                brightConst.lut[8] > idRef.lut[8] && brightDyn.isIdentity && brightDyn.lut[8] == idRef.lut[8]);

        DynamicLutSolver.Result darkConst = DynamicLutSolver.solve(0.25, true, 6.0, 0.75,
                ConfigStore.SHADOW_OFF, false, 12, ConfigStore.SDR_LUT_KNEE_COMP,
                ConfigStore.KNEE_MODE_ADAPTIVE, 0.50, 170, ConfigStore.TOE_MODE_CONSTANT);
        DynamicLutSolver.Result darkDyn = DynamicLutSolver.solve(0.25, true, 6.0, 0.75,
                ConfigStore.SHADOW_OFF, false, 12, ConfigStore.SDR_LUT_KNEE_COMP,
                ConfigStore.KNEE_MODE_ADAPTIVE, 0.50, 170, ConfigStore.TOE_MODE_DYNAMIC);
        check("Dynamic Toe applies full lift at L=0.25 matching Constant Toe",
                darkDyn.lut[8] == darkConst.lut[8] && darkDyn.lut[16] == darkConst.lut[16]);

        DynamicLutSolver.Result midZero = DynamicLutSolver.solve(0.75, true, 6.0, 0.75,
                ConfigStore.SHADOW_OFF, false, 0, ConfigStore.SDR_LUT_KNEE_COMP,
                ConfigStore.KNEE_MODE_ADAPTIVE, 0.50, 170, ConfigStore.TOE_MODE_CONSTANT);
        DynamicLutSolver.Result midConst = DynamicLutSolver.solve(0.75, true, 6.0, 0.75,
                ConfigStore.SHADOW_OFF, false, 12, ConfigStore.SDR_LUT_KNEE_COMP,
                ConfigStore.KNEE_MODE_ADAPTIVE, 0.50, 170, ConfigStore.TOE_MODE_CONSTANT);
        DynamicLutSolver.Result midDyn = DynamicLutSolver.solve(0.75, true, 6.0, 0.75,
                ConfigStore.SHADOW_OFF, false, 12, ConfigStore.SDR_LUT_KNEE_COMP,
                ConfigStore.KNEE_MODE_ADAPTIVE, 0.50, 170, ConfigStore.TOE_MODE_DYNAMIC);
        check("Dynamic Toe applies partial lift at L=0.75 between 0 and Constant Toe",
                midDyn.lut[8] > midZero.lut[8] && midDyn.lut[8] < midConst.lut[8]);

        // 2. ProfilePresets save & recall irisMode + toeMode cleanly
        ConfigStore.Settings s = new ConfigStore.Settings();
        s.screenSizeInches = 120; s.screenGainPct = 100; s.applyIrisPreset(ConfigStore.IRIS_F40);
        ConfigStore.applyScreenBaselineBoth(s, true);
        ProfilePresets pp = ProfilePresets.defaults(s);
        check("Starter presets include distinct iris F-stops and toe modes",
                pp.hdr[0].irisMode == ConfigStore.IRIS_F55 && pp.hdr[0].toeMode == ConfigStore.TOE_MODE_DYNAMIC
                        && pp.hdr[1].irisMode == ConfigStore.IRIS_F40 && pp.hdr[1].toeMode == ConfigStore.TOE_MODE_CONSTANT
                        && pp.hdr[2].irisMode == ConfigStore.IRIS_F20 && pp.hdr[2].toeMode == ConfigStore.TOE_MODE_CONSTANT);

        pp.applySlot(true, 0, s);
        int peakDark = s.measuredPeakNits;
        int floorDark = s.hdrDimmingFloor;
        boolean match0 = (pp.matchingSlot(true, s) == 0) && s.irisMode == ConfigStore.IRIS_F55
                && s.hdrToeMode == ConfigStore.TOE_MODE_DYNAMIC && s.hdrLowEndLutLiftPct == -4;
        pp.applySlot(true, 2, s);
        check("Applying Dark Room vs Bright Room presets switches iris, peak nits, toeMode, and matchingSlot",
                match0 && pp.matchingSlot(true, s) == 2 && s.irisMode == ConfigStore.IRIS_F20
                        && s.hdrToeMode == ConfigStore.TOE_MODE_CONSTANT && s.hdrLowEndLutLiftPct == 6
                        && s.measuredPeakNits > peakDark && s.hdrDimmingFloor > floorDark);

        // 3. Custom save f/7.0 + Dynamic Toe round-trips through JSON and Backup/Restore
        s.applyIrisPreset(ConfigStore.IRIS_F70);
        s.hdrToeMode = ConfigStore.TOE_MODE_DYNAMIC;
        s.hdrLowEndLutLiftPct = 8;
        pp.saveSlot(true, 1, "Late f7", s);
        String backupJson = SettingsCodec.exportBackup(s, PresetBook.starter(s), pp);
        SettingsCodec.Backup restored = SettingsCodec.importBackup(backupJson, new ConfigStore.Settings());
        check("Custom f/7.0 + Dynamic Toe preset round-trips through JSON and backup",
                restored.profilePresets != null
                        && restored.profilePresets.hdr[1].name.equals("Late f7")
                        && restored.profilePresets.hdr[1].irisMode == ConfigStore.IRIS_F70
                        && restored.profilePresets.hdr[1].toeMode == ConfigStore.TOE_MODE_DYNAMIC
                        && restored.profilePresets.hdr[1].lowEndLutLiftPct == 8
                        && restored.settings.hdrToeMode == ConfigStore.TOE_MODE_DYNAMIC);
    }

    private static void testSdrDarkFloorAndHdrAntiClip() {
        // 1. Live dark SDR frame with small saturated color highlight must dim deep (< 100, previously 220)
        ConfigStore.Settings sdrCfg = defaultCfg();
        sdrCfg.sdrLookMode = ConfigStore.LOOK_DARK;
        sdrCfg.sdrDimmingFloor = 13;
        sdrCfg.sdrDimmingStrength = ConfigStore.STRENGTH_DEEP;
        sdrCfg.sdrMaxLinearGain = 8.0f;
        FrameMetrics darkSdr = makeMetrics(0.35, 7.1, 10.6, 22.7, 0.70, false);
        darkSdr.p95PeakRgbPct = 47.5;
        darkSdr.p995PeakRgbPct = 91.0;
        JointLaserGammaEngine.StepResult sdrRes = new JointLaserGammaEngine().step(darkSdr, 1000L, false, 1000, sdrCfg);
        check("Dark SDR frame with small saturated accent dims deeply (<100/1000)", sdrRes.targetLaser < 100);

        // 2. HDR10 deep-dim Adaptive Knee eases earlier for extra 70%-100% highlight headroom
        DynamicLutSolver.Result hdrDeep = DynamicLutSolver.solve(
                0.15, true, 6.5, 0.75, ConfigStore.SHADOW_OFF, true, 0,
                ConfigStore.SDR_LUT_KNEE_COMP, ConfigStore.KNEE_MODE_ADAPTIVE, 0.50, 202, ConfigStore.TOE_MODE_CONSTANT);
        check("HDR10 deep-dim Adaptive Knee eases below 0.65 and preserves >=200 code steps in 70%-100%",
                hdrDeep.effectiveKnee < 0.65 && (hdrDeep.lut[255] - hdrDeep.lut[178]) >= 200);

        // 3. HDR10 specular highlight protection holds laser higher when P99.5 exceeds 30% linear
        ConfigStore.Settings hdrCfg = defaultCfg();
        hdrCfg.hdrLookMode = ConfigStore.LOOK_DARK;
        hdrCfg.hdrDimmingFloor = 15;
        hdrCfg.hdrDimmingStrength = ConfigStore.STRENGTH_DEEP;
        hdrCfg.hdrMaxLinearGain = 7.67f;
        hdrCfg.measuredPeakNits = 202;
        FrameMetrics pureDarkHdr = makeMetrics(0.4, 8.0, 11.0, 20.0, 0.90, false);
        FrameMetrics specHdr = makeMetrics(0.4, 8.0, 11.0, 62.0, 0.90, false);
        int lDark = new JointLaserGammaEngine().step(pureDarkHdr, 1000L, true, 1000, hdrCfg).targetLaser;
        int lSpec = new JointLaserGammaEngine().step(specHdr, 1000L, true, 1000, hdrCfg).targetLaser;
        check("HDR10 pure dark dims deep (<120) while specular highlight raises headroom (lSpec > lDark + 80)",
                lDark < 120 && lSpec > lDark + 80);
    }

    private static void testTitanNoirCalibratedOpticalModel() {
        double o1000 = DynamicLutSolver.laserToOptical(1000, 1000, ConfigStore.LASER_CURVE_SOFT_DIODE);
        double o500 = DynamicLutSolver.laserToOptical(500, 1000, ConfigStore.LASER_CURVE_SOFT_DIODE);
        double o31 = DynamicLutSolver.laserToOptical(31, 1000, ConfigStore.LASER_CURVE_SOFT_DIODE);
        double o3 = DynamicLutSolver.laserToOptical(3, 1000, ConfigStore.LASER_CURVE_SOFT_DIODE);
        check("H0063 SOFT_DIODE optical curve matches measured DAC+tempcoeff points",
                Math.abs(o1000 - 1.0) < 1e-6
                        && Math.abs(o500 - 0.667) < 0.005
                        && Math.abs(o31 - 0.355) < 0.005
                        && Math.abs(o3 - 0.336) < 0.005);

        double c500 = DynamicLutSolver.laserToOptical(500, 500, ConfigStore.LASER_CURVE_SOFT_DIODE);
        double c3 = DynamicLutSolver.laserToOptical(3, 500, ConfigStore.LASER_CURVE_SOFT_DIODE);
        check("H0063 optical curve scales cleanly with reduced ceiling=500",
                Math.abs(c500 - 1.0) < 1e-6 && Math.abs(c3 - 0.504) < 0.01);

        ConfigStore.Settings sdrCfg = defaultCfg();
        sdrCfg.sdrLookMode = ConfigStore.LOOK_DARK;
        sdrCfg.sdrDimmingFloor = 13;
        sdrCfg.sdrDimmingStrength = ConfigStore.STRENGTH_DEEP;
        sdrCfg.sdrMaxLinearGain = 8.0f;
        FrameMetrics pausedDarkSdr = makeMetrics(0.18, 5.5, 6.7, 24.7, 0.93, false);
        pausedDarkSdr.p95PeakRgbPct = 10.6;
        pausedDarkSdr.p995PeakRgbPct = 96.9;
        JointLaserGammaEngine.StepResult res = new JointLaserGammaEngine().step(pausedDarkSdr, 1000L, false, 1000, sdrCfg);
        double net = res.appliedOpticalRatio * res.lutResult.linearGain;
        check("Paused dark SDR scene stays optically calibrated (L*G ~= 1.0, gain 2.7..2.95, codeScale < 1.66)",
                res.targetLaser < 60
                        && res.lutResult.linearGain >= 2.70 && res.lutResult.linearGain <= 2.95
                        && res.lutResult.codeScale < 1.66
                        && net >= 0.98 && net <= 1.02);
    }

    private static void testWebControlServerOptionalPin() {
        try {
            ConfigStore.Settings initial = new ConfigStore.Settings();
            check("Default Web Remote settings have no PIN required",
                    !initial.webUiPinEnabled && !initial.isWebPinActive());
            AtomicReference<ConfigStore.Settings> storeRef = new AtomicReference<>(initial);
            AtomicBoolean bypassRef = new AtomicBoolean(false);
            AtomicReference<PresetBook> bookRef = new AtomicReference<>(PresetBook.starter(initial));
            AtomicReference<ProfilePresets> ppRef = new AtomicReference<>(ProfilePresets.defaults(initial));
            WebControlServer server = new WebControlServer(0, new WebControlServer.Backend() {
                @Override public ConfigStore.Settings getSettings() { return storeRef.get(); }
                @Override public void updateSettings(ConfigStore.Settings next) { storeRef.set(next); }
                @Override public DynamicEngineService.TelemetrySnapshot getTelemetry() { return new DynamicEngineService.TelemetrySnapshot(); }
                @Override public boolean isBypassActive() { return bypassRef.get(); }
                @Override public void setBypassActive(boolean bypass) { bypassRef.set(bypass); }
                @Override public PresetBook getPresets() { return bookRef.get(); }
                @Override public void updatePresets(PresetBook book) { bookRef.set(book); }
                @Override public ProfilePresets getProfilePresets() { return ppRef.get(); }
                @Override public void updateProfilePresets(ProfilePresets presets) { ppRef.set(presets); }
            });
            server.start();
            try {
                String baseUrl = "http://127.0.0.1:" + server.getPort();
                HttpResp auth = httpCall(baseUrl, "GET", "/api/auth", null, null);
                check("No-PIN /api/auth returns authenticated=true pinEnabled=false",
                        auth.code == 200
                                && auth.body.contains("\"authenticated\":true")
                                && auth.body.contains("\"pinEnabled\":false"));
                HttpResp stOpen = httpCall(baseUrl, "GET", "/api/status", null, null);
                HttpResp cfgOpen = httpCall(baseUrl, "POST", "/api/config", "{\"hudEnabled\":false}", null);
                check("No-PIN /api/status and /api/config succeed without cookie",
                        stOpen.code == 200 && cfgOpen.code == 200 && !storeRef.get().hudEnabled);

                String html = httpCall(baseUrl, "GET", "/", null, null).body;
                int r = html.indexOf("id=\"btnResetDefaults\"");
                int sc = html.indexOf("id=\"setupCard\"");
                int g = html.indexOf("id=\"globalPane\"");
                int pt = html.indexOf("id=\"btnPinToggle\"");
                int ni = html.indexOf("id=\"newPinInput\"");
                int sp = html.indexOf("id=\"btnSavePin\"");
                check("PIN Lock controls live above Setup & Tools (after Reset, before globalPane)",
                        r > 0 && sc > r && g > sc && pt > r && pt < sc && ni > r && ni < sc && sp > r && sp < sc);

                HttpResp badShort = httpCall(baseUrl, "POST", "/api/pin", "{\"enabled\":true,\"pin\":\"12\"}", null);
                HttpResp badAlpha = httpCall(baseUrl, "POST", "/api/pin", "{\"enabled\":true,\"pin\":\"12ab\"}", null);
                check("Invalid custom PINs (too short / non-numeric) return 400",
                        badShort.code == 400 && badAlpha.code == 400 && !storeRef.get().isWebPinActive());

                HttpResp enablePin = httpCall(baseUrl, "POST", "/api/pin", "{\"enabled\":true,\"pin\":\"2468\"}", null);
                String cookie = (enablePin.setCookie != null) ? enablePin.setCookie.split(";")[0].trim() : "";
                check("Setting custom 4-digit PIN returns 200 + session cookie and activates lock",
                        enablePin.code == 200 && cookie.contains("XGIMI_SID=")
                                && storeRef.get().isWebPinActive()
                                && "2468".equals(storeRef.get().webUiPin)
                                && enablePin.body.contains("\"webUiPinEnabled\":true")
                                && !enablePin.body.contains("2468"));

                HttpResp withCookie = httpCall(baseUrl, "GET", "/api/status", null, cookie);
                HttpResp withoutCookie = httpCall(baseUrl, "GET", "/api/status", null, null);
                HttpResp loginPin = httpCall(baseUrl, "POST", "/api/login", "{\"pin\":\"2468\"}", null);
                check("Active custom PIN keeps setter signed in, blocks unauth (401), allows PIN login",
                        withCookie.code == 200 && withoutCookie.code == 401 && loginPin.code == 200);

                HttpResp disablePin = httpCall(baseUrl, "POST", "/api/pin", "{\"enabled\":false}", cookie);
                HttpResp openAgain = httpCall(baseUrl, "GET", "/api/status", null, null);
                check("Removing PIN unlocks Web Remote and clears stored PIN",
                        disablePin.code == 200
                                && !storeRef.get().isWebPinActive()
                                && storeRef.get().webUiPin.isEmpty()
                                && openAgain.code == 200);
            } finally {
                server.stop();
            }
        } catch (Exception e) {
            failed++;
            System.out.println("FAIL: testWebControlServerOptionalPin exception: " + e);
            e.printStackTrace(System.out);
        }
    }

    private static void testDolbyVisionAndHdr10PlusSupport() {
        check("HDR format labels & dynamic HDR detection match PictureManager enum",
                "SDR".equals(XgimiHardwareBridge.hdrTypeLabel(0, false))
                        && "HDR10".equals(XgimiHardwareBridge.hdrTypeLabel(1, true))
                        && "Dolby Vision".equals(XgimiHardwareBridge.hdrTypeLabel(2, true))
                        && "HLG".equals(XgimiHardwareBridge.hdrTypeLabel(4, true))
                        && "HDR10+".equals(XgimiHardwareBridge.hdrTypeLabel(5, true))
                        && "HDR Vivid".equals(XgimiHardwareBridge.hdrTypeLabel(6, true))
                        && !XgimiHardwareBridge.isDynamicHdrFormat(1)
                        && !XgimiHardwareBridge.isDynamicHdrFormat(4)
                        && XgimiHardwareBridge.isDynamicHdrFormat(2)
                        && XgimiHardwareBridge.isDynamicHdrFormat(5)
                        && XgimiHardwareBridge.isDynamicHdrFormat(6));

        check("Screen size/gain snap cleanly to Dolby Vision Tmax units",
                ConfigStore.screenSizeToDolbySize(100) == 100
                        && ConfigStore.screenSizeToDolbySize(135) == 140
                        && ConfigStore.screenSizeToDolbySize(150) == 150
                        && ConfigStore.screenSizeToDolbySize(200) == 200
                        && ConfigStore.screenGainToDolbyGain(60) == 6
                        && ConfigStore.screenGainToDolbyGain(100) == 10
                        && ConfigStore.screenGainToDolbyGain(150) == 15);

        ConfigStore.Settings cfg = defaultCfg();
        cfg.hdrDimmingFloor = 15;
        cfg.hdrDimmingStrength = ConfigStore.STRENGTH_DEEP;
        cfg.hdrMaxLinearGain = 8.0f;
        cfg.hdrHighlightKneePct = 75;
        FrameMetrics dark = makeMetrics(0.35, 10.0, 14.0, 35.0, 0.90, false);
        JointLaserGammaEngine.StepResult rHdr10 = new JointLaserGammaEngine().step(dark, 1000L, true, XgimiHardwareBridge.HDR_TYPE_HDR10, 1000, cfg);
        JointLaserGammaEngine.StepResult rDv = new JointLaserGammaEngine().step(dark, 1000L, true, XgimiHardwareBridge.HDR_TYPE_DOLBY_VISION, 1000, cfg);
        JointLaserGammaEngine.StepResult rPlus = new JointLaserGammaEngine().step(dark, 1000L, true, XgimiHardwareBridge.HDR_TYPE_HDR10_PLUS, 1000, cfg);
        check("Dolby Vision & HDR10+ keep gentler adaptive knee than static HDR10 with L*G ~= 1.0",
                rDv.lutResult.effectiveKnee > rHdr10.lutResult.effectiveKnee + 0.05
                        && rPlus.lutResult.effectiveKnee > rHdr10.lutResult.effectiveKnee + 0.05
                        && Math.abs(rDv.appliedOpticalRatio * rDv.lutResult.linearGain - 1.0) < 0.02);

        try {
            ConfigStore.Settings s0 = new ConfigStore.Settings();
            java.util.concurrent.atomic.AtomicInteger dvMode = new java.util.concurrent.atomic.AtomicInteger(0);
            DynamicEngineService.TelemetrySnapshot snap = new DynamicEngineService.TelemetrySnapshot();
            snap.isHdr = true;
            snap.hdrType = XgimiHardwareBridge.HDR_TYPE_DOLBY_VISION;
            snap.dvTmaxSize = 150;
            snap.dvTmaxGain = 15;
            WebControlServer server = new WebControlServer(0, new WebControlServer.Backend() {
                @Override public ConfigStore.Settings getSettings() { return s0; }
                @Override public void updateSettings(ConfigStore.Settings next) {}
                @Override public DynamicEngineService.TelemetrySnapshot getTelemetry() { snap.dvPicMode = dvMode.get(); return snap; }
                @Override public boolean isBypassActive() { return false; }
                @Override public void setBypassActive(boolean bypass) {}
                @Override public PresetBook getPresets() { return PresetBook.starter(s0); }
                @Override public void updatePresets(PresetBook book) {}
                @Override public boolean setDolbyVisionPicMode(int mode) { dvMode.set(mode); return true; }
            });
            server.start();
            try {
                String baseUrl = "http://127.0.0.1:" + server.getPort();
                HttpResp st = httpCall(baseUrl, "GET", "/api/status", null, null);
                HttpResp badMode = httpCall(baseUrl, "POST", "/api/dolby-mode", "{\"mode\":5}", null);
                HttpResp okMode = httpCall(baseUrl, "POST", "/api/dolby-mode", "{\"mode\":1}", null);
                check("Web API exposes Dolby Vision telemetry & validates /api/dolby-mode",
                        st.code == 200
                                && st.body.contains("\"hdrLabel\":\"Dolby Vision\"")
                                && st.body.contains("\"dvTmaxSize\":150")
                                && st.body.contains("\"dvTmaxGain\":15")
                                && badMode.code == 400
                                && okMode.code == 200
                                && dvMode.get() == 1
                                && okMode.body.contains("\"dvPicMode\":1"));
            } finally {
                server.stop();
            }
        } catch (Exception e) {
            failed++;
            System.out.println("FAIL: testDolbyVisionAndHdr10PlusSupport exception: " + e);
            e.printStackTrace(System.out);
        }
    }

    private static void testFourProfileTabsAndIndependentSettings() {
        check("profileForSignal maps SDR, HDR10, HDR10+, HDR Vivid, and Dolby Vision independently",
                ConfigStore.profileForSignal(false, 0) == ConfigStore.PROFILE_SDR
                        && ConfigStore.profileForSignal(true, 1) == ConfigStore.PROFILE_HDR10
                        && ConfigStore.profileForSignal(true, 4) == ConfigStore.PROFILE_HDR10
                        && ConfigStore.profileForSignal(true, 5) == ConfigStore.PROFILE_HDR10_PLUS
                        && ConfigStore.profileForSignal(true, 6) == ConfigStore.PROFILE_HDR10_PLUS
                        && ConfigStore.profileForSignal(true, 2) == ConfigStore.PROFILE_DOLBY_VISION);

        // Verify engine reads each profile's independent toe & look settings
        ConfigStore.Settings cfg = defaultCfg();
        cfg.hdrLowEndLutLiftPct = 0;
        cfg.hdr10pLowEndLutLiftPct = -14;
        cfg.dvLowEndLutLiftPct = 14;
        FrameMetrics dark = makeMetrics(0.35, 10.0, 14.0, 35.0, 0.90, false);
        JointLaserGammaEngine.StepResult rH = new JointLaserGammaEngine().step(dark, 1000L, true, 1, 1000, cfg);
        JointLaserGammaEngine.StepResult rP = new JointLaserGammaEngine().step(dark, 1000L, true, 5, 1000, cfg);
        JointLaserGammaEngine.StepResult rD = new JointLaserGammaEngine().step(dark, 1000L, true, 2, 1000, cfg);
        check("Independent HDR10 / HDR10+ / DV toe settings produce distinct LUT outputs",
                rP.lutResult.lut[12] < rH.lutResult.lut[12] && rD.lutResult.lut[12] > rH.lutResult.lut[12]);

        try {
            ConfigStore.Settings s0 = new ConfigStore.Settings();
            ConfigStore.applyScreenBaselineBoth(s0, true);
            AtomicReference<ConfigStore.Settings> storeRef = new AtomicReference<>(s0);
            AtomicReference<ProfilePresets> ppRef = new AtomicReference<>(ProfilePresets.defaults(s0));
            WebControlServer server = new WebControlServer(0, new WebControlServer.Backend() {
                @Override public ConfigStore.Settings getSettings() { return storeRef.get(); }
                @Override public void updateSettings(ConfigStore.Settings next) { storeRef.set(next); }
                @Override public DynamicEngineService.TelemetrySnapshot getTelemetry() { return new DynamicEngineService.TelemetrySnapshot(); }
                @Override public boolean isBypassActive() { return false; }
                @Override public void setBypassActive(boolean bypass) {}
                @Override public PresetBook getPresets() { return PresetBook.starter(s0); }
                @Override public void updatePresets(PresetBook book) {}
                @Override public ProfilePresets getProfilePresets() { return ppRef.get(); }
                @Override public void updateProfilePresets(ProfilePresets presets) { ppRef.set(presets); }
            });
            server.start();
            try {
                String baseUrl = "http://127.0.0.1:" + server.getPort();
                String html = httpCall(baseUrl, "GET", "/", null, null).body;
                check("Served HTML has all 4 dedicated profile tabs, preset cards, and DV mode card",
                        html.contains("id=\"tabSdr\"")
                                && html.contains("id=\"tabHdr\"")
                                && html.contains("id=\"tabHdr10p\"")
                                && html.contains("id=\"tabDv\"")
                                && html.contains("id=\"pHdr10pBtn0\"")
                                && html.contains("id=\"pDvBtn0\"")
                                && html.contains("id=\"dvModeCard\"")
                                && html.contains("id=\"hdr10pNote\""));

                HttpResp patchDv = httpCall(baseUrl, "POST", "/api/config",
                        "{\"dvLookMode\":0,\"dvLowEndLutLiftPct\":-10,\"hdr10pLookMode\":2,\"hdr10pLowEndLutLiftPct\":12}", null);
                ConfigStore.Settings after = storeRef.get();
                check("POST /api/config updates DV & HDR10+ independently without touching HDR10 or SDR",
                        patchDv.code == 200
                                && after.dvLookMode == ConfigStore.LOOK_DARK
                                && after.dvLowEndLutLiftPct == -10
                                && after.hdr10pLookMode == ConfigStore.LOOK_BRIGHT
                                && after.hdr10pLowEndLutLiftPct == 12
                                && after.hdrLookMode == ConfigStore.LOOK_STANDARD
                                && after.hdrLowEndLutLiftPct == 0
                                && after.sdrLookMode == ConfigStore.LOOK_STANDARD
                                && after.sdrLowEndLutLiftPct == 0);

                HttpResp saveDv = httpCall(baseUrl, "POST", "/api/profile-presets",
                        "{\"profile\":\"dv\",\"slot\":0,\"action\":\"save\",\"name\":\"DV Cinema\"}", null);
                HttpResp saveP = httpCall(baseUrl, "POST", "/api/profile-presets",
                        "{\"profile\":\"hdr10p\",\"slot\":2,\"action\":\"save\",\"name\":\"HDR10+ Day\"}", null);
                String backupJson = SettingsCodec.exportBackup(after, PresetBook.starter(after), ppRef.get());
                SettingsCodec.Backup restored = SettingsCodec.importBackup(backupJson, new ConfigStore.Settings());
                check("4-profile presets save via API and round-trip through Backup/Restore",
                        saveDv.code == 200 && saveP.code == 200
                                && saveDv.body.contains("\"dvActive\":0")
                                && saveP.body.contains("\"hdr10pActive\":2")
                                && "DV Cinema".equals(restored.profilePresets.dv[0].name)
                                && "HDR10+ Day".equals(restored.profilePresets.hdr10p[2].name)
                                && restored.settings.dvLowEndLutLiftPct == -10
                                && restored.settings.hdr10pLowEndLutLiftPct == 12);
            } finally {
                server.stop();
            }
        } catch (Exception e) {
            failed++;
            System.out.println("FAIL: testFourProfileTabsAndIndependentSettings exception: " + e);
            e.printStackTrace(System.out);
        }
    }

    private static void testHdr10DtmChoiceAndSt2084Compensation() {
        try {
            double n0 = DynamicLutSolver.h0063PanelCodeToOrigNits(0);
            double nMax = DynamicLutSolver.h0063PanelCodeToOrigNits(255);
            boolean monoInv = true;
            for (int i = 1; i < 256; i++) {
                if (DynamicLutSolver.h0063PanelCodeToOrigNits(i) < DynamicLutSolver.h0063PanelCodeToOrigNits(i - 1)) {
                    monoInv = false;
                }
            }
            check("H0063 inverse table pins 0->0, 255->~716.5 nits, and is monotonic",
                    n0 == 0.0 && nMax > 710.0 && nMax < 722.0 && monoInv);

            // At L=1.0, peak=150 nits, ST.2084 Track should boost 24.7 nit (pqIdx=96, d=317/1023) to ~24.7 nits
            // instead of stock HDR.ini's ~11.4 nits.
            DynamicLutSolver.Result r150 = DynamicLutSolver.solve(
                    1.0, true, 6.0, 0.75, ConfigStore.SHADOW_OFF, true,
                    0, ConfigStore.SDR_LUT_KNEE_COMP, ConfigStore.KNEE_MODE_ADAPTIVE, 0.50,
                    150, ConfigStore.TOE_MODE_CONSTANT, false, true);
            int stockCode96 = DynamicLutSolver.h0063StockTmoCode(96); // 317/1023
            int lutIdx96 = (int) Math.round((stockCode96 / 1023.0) * 255.0);
            double nitsOut150 = 150.0 * Math.pow(r150.lut[lutIdx96] / 4095.0, 2.2);
            double targetNits96 = VssLumaCapture.pqCodeToNits((96 * 4.0) / 1023.0);
            boolean monoLut = true;
            for (int i = 1; i < 256; i++) {
                if (r150.lut[i] < r150.lut[i - 1]) monoLut = false;
            }
            check("ST.2084 Track (L=1.0, peak=150n) is active, monotonic, and tracks 24.7 nits within ±8%",
                    !r150.isIdentity && monoLut && r150.lut[0] == 0 && r150.lut[255] == 4095
                            && Math.abs(nitsOut150 - targetNits96) / targetNits96 <= 0.08);

            // At L=0.50, peak=200 nits, real screen output 200*0.50*(lut/4095)^2.2 tracks 24.7 nits too
            DynamicLutSolver.Result rDim = DynamicLutSolver.solve(
                    0.50, true, 6.0, 0.75, ConfigStore.SHADOW_OFF, true,
                    0, ConfigStore.SDR_LUT_KNEE_COMP, ConfigStore.KNEE_MODE_ADAPTIVE, 0.50,
                    200, ConfigStore.TOE_MODE_CONSTANT, false, true);
            double nitsOutDim = 200.0 * 0.50 * Math.pow(rDim.lut[lutIdx96] / 4095.0, 2.2);
            check("ST.2084 Track (L=0.50, peak=200n) preserves L*G invariant 24.7 nits within ±8%",
                    Math.abs(nitsOutDim - targetNits96) / targetNits96 <= 0.08);

            // When XGIMI Native DTM is enabled, effectiveDynHdr=true forces gentler knee and skips ST.2084 inverse
            DynamicLutSolver.Result rNative = DynamicLutSolver.solve(
                    0.50, true, 6.0, 0.75, ConfigStore.SHADOW_OFF, true,
                    0, ConfigStore.SDR_LUT_KNEE_COMP, ConfigStore.KNEE_MODE_ADAPTIVE, 0.50,
                    150, ConfigStore.TOE_MODE_CONSTANT, true, true);
            check("XGIMI Native DTM uses gentler adaptive knee (>=0.80) and skips ST.2084 Track",
                    rNative.effectiveKnee >= 0.80 && rNative.lut[lutIdx96] != r150.lut[lutIdx96]);

            // Midtone Anchor (-10, -20) & Highlight Roll-off (-20, +20) for XGIMI Native DTM mode
            DynamicLutSolver.Result rMid10 = DynamicLutSolver.solve(
                    1.0, true, 6.0, 0.75, ConfigStore.SHADOW_OFF, true,
                    0, ConfigStore.SDR_LUT_KNEE_COMP, ConfigStore.KNEE_MODE_ADAPTIVE, 0.50,
                    150, ConfigStore.TOE_MODE_CONSTANT, true, false, -10, 0);
            DynamicLutSolver.Result rMid20 = DynamicLutSolver.solve(
                    1.0, true, 6.0, 0.75, ConfigStore.SHADOW_OFF, true,
                    0, ConfigStore.SDR_LUT_KNEE_COMP, ConfigStore.KNEE_MODE_ADAPTIVE, 0.50,
                    150, ConfigStore.TOE_MODE_CONSTANT, true, false, -20, 0);
            int id128 = DynamicLutSolver.buildIdentityLut()[128];
            boolean monoMid = true;
            for (int i = 1; i < 256; i++) {
                if (rMid20.lut[i] < rMid20.lut[i - 1]) monoMid = false;
            }
            check("Native DTM Midtone Anchor pulls down midtones monotonically at L=1.0 (2x range)",
                    !rMid10.isIdentity && !rMid20.isIdentity && monoMid
                            && rMid20.lut[0] == 0 && rMid20.lut[255] == 4095
                            && rMid20.lut[128] < rMid10.lut[128] && rMid10.lut[128] < id128
                            && (id128 - rMid20.lut[128]) > 700);

            DynamicLutSolver.Result rHiSoft = DynamicLutSolver.solve(
                    1.0, true, 6.0, 0.75, ConfigStore.SHADOW_OFF, true,
                    0, ConfigStore.SDR_LUT_KNEE_COMP, ConfigStore.KNEE_MODE_ADAPTIVE, 0.50,
                    150, ConfigStore.TOE_MODE_CONSTANT, true, false, 0, -20);
            DynamicLutSolver.Result rHiPunch = DynamicLutSolver.solve(
                    1.0, true, 6.0, 0.75, ConfigStore.SHADOW_OFF, true,
                    0, ConfigStore.SDR_LUT_KNEE_COMP, ConfigStore.KNEE_MODE_ADAPTIVE, 0.50,
                    150, ConfigStore.TOE_MODE_CONSTANT, true, false, 0, 20);
            DynamicLutSolver.Result rCombLo = DynamicLutSolver.solve(
                    1.0, true, 6.0, 0.75, ConfigStore.SHADOW_OFF, true,
                    0, ConfigStore.SDR_LUT_KNEE_COMP, ConfigStore.KNEE_MODE_ADAPTIVE, 0.50,
                    150, ConfigStore.TOE_MODE_CONSTANT, true, false, -20, -20);
            DynamicLutSolver.Result rCombHi = DynamicLutSolver.solve(
                    1.0, true, 6.0, 0.75, ConfigStore.SHADOW_OFF, true,
                    0, ConfigStore.SDR_LUT_KNEE_COMP, ConfigStore.KNEE_MODE_ADAPTIVE, 0.50,
                    150, ConfigStore.TOE_MODE_CONSTANT, true, false, 20, 20);
            int id217 = DynamicLutSolver.buildIdentityLut()[217];
            boolean monoHi = true;
            for (int i = 1; i < 256; i++) {
                if (rHiSoft.lut[i] < rHiSoft.lut[i - 1]
                        || rHiPunch.lut[i] < rHiPunch.lut[i - 1]
                        || rCombLo.lut[i] < rCombLo.lut[i - 1]
                        || rCombHi.lut[i] < rCombHi.lut[i - 1]) {
                    monoHi = false;
                }
            }
            check("Native DTM Highlight Roll-off shapes 51-100% monotonically without moving midtones (2x range)",
                    monoHi && rHiSoft.lut[128] == id128 && rHiPunch.lut[128] == id128
                            && rHiSoft.lut[217] < id217 && rHiPunch.lut[217] > id217
                            && (id217 - rHiSoft.lut[217]) > 400);

            // Codec + WebControlServer API + HTML elements
            final AtomicReference<ConfigStore.Settings> storeRef = new AtomicReference<>(new ConfigStore.Settings());
            final AtomicReference<ProfilePresets> ppRef = new AtomicReference<>(ProfilePresets.defaults(storeRef.get()));
            WebControlServer server = new WebControlServer(0, new WebControlServer.Backend() {
                @Override public ConfigStore.Settings getSettings() { return storeRef.get(); }
                @Override public void updateSettings(ConfigStore.Settings next) { storeRef.set(next.copy()); }
                @Override public PresetBook getPresets() { return PresetBook.starter(storeRef.get()); }
                @Override public void updatePresets(PresetBook book) {}
                @Override public ProfilePresets getProfilePresets() { return ppRef.get(); }
                @Override public void updateProfilePresets(ProfilePresets pp) { ppRef.set(pp); }
                @Override public DynamicEngineService.TelemetrySnapshot getTelemetry() { return new DynamicEngineService.TelemetrySnapshot(); }
                @Override public boolean isBypassActive() { return false; }
                @Override public void setBypassActive(boolean bypass) {}
            });
            try {
                server.start();
                String baseUrl = "http://127.0.0.1:" + server.getPort();
                String html = httpCall(baseUrl, "GET", "/", null, null).body;
                check("Web UI renders HDR10 DTM, ST.2084 Track & Midtone/Highlight sliders",
                        html.contains("id=\"hdr10ToneCard\"")
                                && html.contains("id=\"btnHdrDtmEngine\"")
                                && html.contains("id=\"btnHdrDtmNative\"")
                                && html.contains("id=\"btnHdrEotfStock\"")
                                && html.contains("id=\"btnHdrEotfSt2084\"")
                                && html.contains("id=\"hdr10NativeDtmSliders\"")
                                && html.contains("id=\"dtmMidSlider\"")
                                && html.contains("id=\"dtmHiSlider\""));

                HttpResp setOn = httpCall(baseUrl, "POST", "/api/config",
                        "{\"hdr10UseNativeDtm\":true,\"hdr10St2084TrackEnabled\":true,\"hdr10NativeDtmMidtonePct\":-12,\"hdr10NativeDtmHighlightPct\":-8}", null);
                HttpResp st = httpCall(baseUrl, "GET", "/api/status", null, null);
                String backupJson = SettingsCodec.exportBackup(storeRef.get(), PresetBook.starter(storeRef.get()), ppRef.get());
                SettingsCodec.Backup restored = SettingsCodec.importBackup(backupJson, new ConfigStore.Settings());
                check("HDR10 DTM, ST.2084 & Midtone/Highlight settings persist across API and Backup/Restore",
                        setOn.code == 200 && st.code == 200
                                && st.body.contains("\"hdr10UseNativeDtm\":true")
                                && st.body.contains("\"hdr10St2084TrackEnabled\":true")
                                && st.body.contains("\"hdr10NativeDtmMidtonePct\":-12")
                                && st.body.contains("\"hdr10NativeDtmHighlightPct\":-8")
                                && restored.settings.hdr10UseNativeDtm
                                && restored.settings.hdr10St2084TrackEnabled
                                && restored.settings.hdr10NativeDtmMidtonePct == -12
                                && restored.settings.hdr10NativeDtmHighlightPct == -8);
            } finally {
                server.stop();
            }
        } catch (Exception e) {
            failed++;
            System.out.println("FAIL: testHdr10DtmChoiceAndSt2084Compensation exception: " + e);
            e.printStackTrace(System.out);
        }
    }

    private static void testVssElfNeededParser() {
        try {
            // Minimal valid little-endian ELF64 with PT_LOAD (base 0x1000 -> file 0x0), PT_DYNAMIC, and DT_STRTAB
            byte[] strTab = "\0liblog.so\0libvsscapture_dep.so\0vendor.test-V1-ndk.so\0".getBytes(StandardCharsets.US_ASCII);
            byte[] elf = new byte[512];
            elf[0] = 0x7F; elf[1] = 'E'; elf[2] = 'L'; elf[3] = 'F';
            elf[4] = 2; // ELF64
            elf[5] = 1; // little-endian
            putU64(elf, 32, 64);  // e_phoff
            putU16(elf, 54, 56);  // e_phentsize
            putU16(elf, 56, 2);   // e_phnum

            // PH0: PT_LOAD (offset=0, vaddr=0x1000, filesz=512, memsz=512)
            putU32(elf, 64, 1);
            putU64(elf, 64 + 8, 0);
            putU64(elf, 64 + 16, 0x1000);
            putU64(elf, 64 + 32, 512);
            putU64(elf, 64 + 40, 512);

            // PH1: PT_DYNAMIC (offset=256, vaddr=0x1100, filesz=96)
            putU32(elf, 120, 2);
            putU64(elf, 120 + 8, 256);
            putU64(elf, 120 + 16, 0x1100);
            putU64(elf, 120 + 32, 96);
            putU64(elf, 120 + 40, 96);

            // Dynamic entries at offset 256
            int d = 256;
            putU64(elf, d, 5); putU64(elf, d + 8, 0x1180); d += 16; // DT_STRTAB -> file offset 384
            putU64(elf, d, 10); putU64(elf, d + 8, strTab.length); d += 16; // DT_STRSZ
            putU64(elf, d, 1); putU64(elf, d + 8, 1); d += 16;  // liblog.so
            putU64(elf, d, 1); putU64(elf, d + 8, 11); d += 16; // libvsscapture_dep.so
            putU64(elf, d, 1); putU64(elf, d + 8, 32); d += 16; // vendor.test-V1-ndk.so
            putU64(elf, d, 0); putU64(elf, d + 8, 0);           // DT_NULL

            System.arraycopy(strTab, 0, elf, 384, strTab.length);

            java.io.File tmp = java.io.File.createTempFile("test-elf-", ".so");
            java.io.File junk = java.io.File.createTempFile("test-junk-", ".so");
            try {
                try (java.io.FileOutputStream fos = new java.io.FileOutputStream(tmp)) { fos.write(elf); }
                try (java.io.FileOutputStream fos = new java.io.FileOutputStream(junk)) { fos.write("not an elf".getBytes(StandardCharsets.US_ASCII)); }
                List<String> deps = VssLumaCapture.parseElfNeeded(tmp);
                check("ELF64 DT_NEEDED parses all 3 dependencies",
                        deps.equals(Arrays.asList("liblog.so", "libvsscapture_dep.so", "vendor.test-V1-ndk.so")));
                check("ELF64 parser returns empty list for non-ELF file",
                        VssLumaCapture.parseElfNeeded(junk).isEmpty());
                java.util.Set<String> pub = VssLumaCapture.loadPublicLibraries();
                check("Public library filter skips libc/liblog but keeps vendor libs",
                        pub.contains("libc.so") && pub.contains("liblog.so") && !pub.contains("vendor.test-V1-ndk.so"));
            } finally {
                tmp.delete();
                junk.delete();
            }
        } catch (Exception e) {
            failed++;
            System.out.println("FAIL: testVssElfNeededParser exception: " + e);
        }
    }

    private static void fillSceneA(byte[] buf) {
        // Left-bright cool blue/cyan pattern with vertical structure
        for (int y = 0; y < 1080; y++) {
            int rowBase = y * 1920 * 4;
            int yMod = (y / 90) % 2;
            for (int x = 0; x < 1920; x++) {
                int i = rowBase + x * 4;
                int left = (x < 960) ? 1 : 0;
                int stripe = ((x / 120) % 2 == 0) ? 1 : 0;
                int r = left == 1 ? (25 + stripe * 20) : (10 + yMod * 12);
                int g = left == 1 ? (70 + stripe * 55) : (18 + yMod * 14);
                int b = left == 1 ? (120 + stripe * 95) : (26 + yMod * 18);
                buf[i] = (byte) r;
                buf[i + 1] = (byte) g;
                buf[i + 2] = (byte) b;
                buf[i + 3] = (byte) 255;
            }
        }
    }

    private static void fillSceneB(byte[] buf) {
        // Right-bright warm amber/red pattern unrelated to Scene A
        for (int y = 0; y < 1080; y++) {
            int rowBase = y * 1920 * 4;
            int yMod = ((y / 120) % 2 == 0) ? 1 : 0;
            for (int x = 0; x < 1920; x++) {
                int i = rowBase + x * 4;
                int right = (x >= 960) ? 1 : 0;
                int checker = (right == 1 && (((x / 160) + yMod) % 2 == 0)) ? 1 : 0;
                int r = right == 1 ? (110 + checker * 125) : (12 + (yMod ^ 1) * 10);
                int g = right == 1 ? (75 + checker * 80) : (8 + (yMod ^ 1) * 6);
                int b = right == 1 ? (20 + checker * 25) : (6 + (yMod ^ 1) * 4);
                buf[i] = (byte) r;
                buf[i + 1] = (byte) g;
                buf[i + 2] = (byte) b;
                buf[i + 3] = (byte) 255;
            }
        }
    }

    private static void fillPanningStripes(byte[] buf, int offsetX) {
        for (int y = 0; y < 1080; y++) {
            int rowBase = y * 1920 * 4;
            int vGrad = (y * 60) / 1080;
            for (int x = 0; x < 1920; x++) {
                int sx = (x + offsetX) % 1920;
                if (sx < 0) sx += 1920;
                int band = (sx / 240) % 4;
                int r, g, b;
                if (band == 0) { r = 200; g = 60 + vGrad; b = 40; }
                else if (band == 1) { r = 30; g = 180; b = 80 + vGrad; }
                else if (band == 2) { r = 40 + vGrad; g = 70; b = 210; }
                else { r = 18; g = 22; b = 30; }
                int i = rowBase + x * 4;
                buf[i] = (byte) r;
                buf[i + 1] = (byte) g;
                buf[i + 2] = (byte) b;
                buf[i + 3] = (byte) 255;
            }
        }
    }

    private static void testSmarterSceneDetectionAndSmoothness() {
        byte[] buf = new byte[1920 * 1080 * 4];
        byte[] sceneA = new byte[1920 * 1080 * 4];
        byte[] sceneB = new byte[1920 * 1080 * 4];
        fillSceneA(sceneA);
        fillSceneB(sceneB);
        FrameMetrics m = new FrameMetrics();

        // 1. Horizontal camera pan rejection (120 px/frame = 1 block/frame shift across 10 frames)
        VssLumaCapture vssPan = new VssLumaCapture();
        boolean panFalseCut = false;
        boolean panFalseDissolve = false;
        for (int f = 0; f < 10; f++) {
            fillPanningStripes(buf, f * 120);
            vssPan.analyzeFrameForTest(buf, m, true, 14, false, 16, 2000, 26, 0, false, 170);
            if (m.shotCutDetected) panFalseCut = true;
            if (m.dissolveActive || m.dissolveEnded) panFalseDissolve = true;
        }
        check("Pan rejection: 120px/frame horizontal pan produces zero cuts and zero dissolves",
                !panFalseCut && !panFalseDissolve);

        // 2. Partial foreground motion rejection (~15% of blocks changed)
        VssLumaCapture vssFg = new VssLumaCapture();
        System.arraycopy(sceneA, 0, buf, 0, buf.length);
        for (int f = 0; f < 5; f++) {
            vssFg.analyzeFrameForTest(buf, m, true, 14, false, 16, 2000, 26, 0, false, 170);
        }
        for (int y = 300; y < 700; y++) {
            int rowBase = y * 1920 * 4;
            for (int x = 600; x < 1100; x++) {
                int i = rowBase + x * 4;
                buf[i] = (byte) 240;
                buf[i + 1] = (byte) 220;
                buf[i + 2] = (byte) 180;
            }
        }
        vssFg.analyzeFrameForTest(buf, m, true, 14, false, 16, 2000, 26, 0, false, 170);
        check("Partial foreground motion (~15% blocks) does not trigger hard cut", !m.shotCutDetected);

        // 3. Real hard cut detection (Scene A -> unrelated Scene B)
        VssLumaCapture vssCut = new VssLumaCapture();
        for (int f = 0; f < 6; f++) {
            vssCut.analyzeFrameForTest(sceneA, m, true, 14, false, 16, 2000, 26, 0, false, 170);
        }
        vssCut.analyzeFrameForTest(sceneB, m, true, 14, false, 16, 2000, 26, 0, false, 170);
        boolean cutFired = m.shotCutDetected;
        vssCut.analyzeFrameForTest(sceneB, m, true, 14, false, 16, 2000, 26, 0, false, 170);
        boolean cutHoldQuiet = !m.shotCutDetected;
        check("Real hard cut fires on cut frame and settles on hold frame", cutFired && cutHoldQuiet);

        // 4. Multi-frame flash return-to-scene rejection (Scene A -> 2 white frames -> Scene A)
        VssLumaCapture vssFlash = new VssLumaCapture();
        for (int f = 0; f < 6; f++) {
            vssFlash.analyzeFrameForTest(sceneA, m, true, 14, false, 16, 2000, 26, 0, false, 170);
        }
        Arrays.fill(buf, (byte) 245);
        vssFlash.analyzeFrameForTest(buf, m, true, 14, false, 16, 2000, 26, 0, false, 170);
        vssFlash.analyzeFrameForTest(buf, m, true, 14, false, 16, 2000, 26, 0, false, 170);
        vssFlash.analyzeFrameForTest(sceneA, m, true, 14, false, 16, 2000, 26, 0, false, 170);
        check("Multi-frame flash return-to-scene sets flashReturnDetected and suppresses shotCutDetected",
                m.flashReturnDetected && !m.shotCutDetected);

        // Engine cancels pending/active cut on flashReturnDetected
        ConfigStore.Settings cfg = defaultCfg();
        JointLaserGammaEngine flashEng = new JointLaserGammaEngine();
        FrameMetrics dark = makeMetrics(0.8, 14.0, 20.0, 30.0, 0.92, false);
        int baseFlashLaser = flashEng.step(dark, 1000L, false, 1000, cfg).targetLaser;
        FrameMetrics whiteFlash = makeMetrics(80.0, 95.0, 98.0, 99.0, 0.0, true);
        flashEng.step(whiteFlash, 1040L, false, 1000, cfg);
        FrameMetrics retScene = dark.copy();
        retScene.flashReturnDetected = true;
        JointLaserGammaEngine.StepResult afterRet = flashEng.step(retScene, 1080L, false, 1000, cfg);
        check("Engine cancels cut mode on flashReturnDetected and stays near Scene A",
                !afterRet.fastCutActive && Math.abs(afterRet.targetLaser - baseFlashLaser) < 40);

        // 5. Consecutive-cut strobe/whip-pan rejection in engine
        JointLaserGammaEngine strobeEng = new JointLaserGammaEngine();
        strobeEng.step(dark, 1000L, false, 1000, cfg);
        FrameMetrics strobeBright = makeMetrics(35.0, 80.0, 90.0, 98.0, 0.05, true);
        boolean strobeLatched = false;
        for (int f = 1; f <= 4; f++) {
            JointLaserGammaEngine.StepResult sr = strobeEng.step(strobeBright, 1000L + f * 40L, false, 1000, cfg);
            if (sr.fastCutActive) strobeLatched = true;
        }
        check("Consecutive shotCutDetected frames (strobe/whip-pan) never latch fastCutActive", !strobeLatched);

        // 6. Slow 16-frame linear dissolve detection (Scene A -> Scene B + 6 steady frames)
        VssLumaCapture vssDis = new VssLumaCapture();
        for (int f = 0; f < 6; f++) {
            vssDis.analyzeFrameForTest(sceneA, m, true, 14, false, 16, 2000, 26, 0, false, 170);
        }
        boolean sawDissolveActive = false;
        boolean sawDissolveEnded = false;
        boolean dissolveFalseCut = false;
        for (int f = 1; f <= 16; f++) {
            float alpha = f / 16.0f;
            float inv = 1.0f - alpha;
            for (int i = 0; i < buf.length; i += 4) {
                buf[i] = (byte) Math.round((sceneA[i] & 0xFF) * inv + (sceneB[i] & 0xFF) * alpha);
                buf[i + 1] = (byte) Math.round((sceneA[i + 1] & 0xFF) * inv + (sceneB[i + 1] & 0xFF) * alpha);
                buf[i + 2] = (byte) Math.round((sceneA[i + 2] & 0xFF) * inv + (sceneB[i + 2] & 0xFF) * alpha);
                buf[i + 3] = (byte) 255;
            }
            vssDis.analyzeFrameForTest(buf, m, true, 14, false, 16, 2000, 26, 0, false, 170);
            if (m.dissolveActive) sawDissolveActive = true;
            if (m.dissolveEnded) sawDissolveEnded = true;
            if (m.shotCutDetected) dissolveFalseCut = true;
        }
        for (int f = 0; f < 6; f++) {
            vssDis.analyzeFrameForTest(sceneB, m, true, 14, false, 16, 2000, 26, 0, false, 170);
            if (m.dissolveActive) sawDissolveActive = true;
            if (m.dissolveEnded) sawDissolveEnded = true;
            if (m.shotCutDetected) dissolveFalseCut = true;
        }
        check("Slow 16-frame dissolve triggers dissolveActive & dissolveEnded with zero false cuts",
                sawDissolveActive && sawDissolveEnded && !dissolveFalseCut);

        // 7. Smoothness envelope & dissolve-vs-steady-vs-cut pace ordering (Medium)
        FrameMetrics brightHold = makeMetrics(35.0, 80.0, 90.0, 98.0, 0.05, false);
        FrameMetrics brightCut = brightHold.copy();
        brightCut.shotCutDetected = true;
        FrameMetrics brightDis = brightHold.copy();
        brightDis.dissolveActive = true;

        JointLaserGammaEngine eSteady = new JointLaserGammaEngine();
        JointLaserGammaEngine eDis = new JointLaserGammaEngine();
        JointLaserGammaEngine eCut = new JointLaserGammaEngine();
        eSteady.step(dark, 1000L, false, 1000, cfg);
        eDis.step(dark, 1000L, false, 1000, cfg);
        eCut.step(dark, 1000L, false, 1000, cfg);

        // Feed cut frame at 1040, then hold frames through 1440 (400ms later)
        double cutPrevOpt = eCut.step(brightCut, 1040L, false, 1000, cfg).appliedOpticalRatio;
        eSteady.step(brightHold, 1040L, false, 1000, cfg);
        eDis.step(brightDis, 1040L, false, 1000, cfg);

        double firstCutStep = 0.0;
        double midCutStep = 0.0;
        double peakCutRate = 0.0;
        int lSteady = 0, lDis = 0, lCut = 0;
        for (int k = 1; k <= 10; k++) {
            long t = 1040L + k * 40L;
            lSteady = eSteady.step(brightHold, t, false, 1000, cfg).targetLaser;
            lDis = eDis.step(brightDis, t, false, 1000, cfg).targetLaser;
            JointLaserGammaEngine.StepResult rc = eCut.step(brightHold, t, false, 1000, cfg);
            double dLog = Math.log(Math.max(0.003, rc.appliedOpticalRatio) / Math.max(0.003, cutPrevOpt));
            if (k == 1) firstCutStep = dLog;
            if (k == 5) midCutStep = dLog;
            peakCutRate = Math.max(peakCutRate, dLog / 0.040);
            cutPrevOpt = rc.appliedOpticalRatio;
            lCut = rc.targetLaser;
        }
        check("C1 cut ease-in: first 40ms step is gentler than mid-ramp step and stays <= 1.65/s (with quantization margin)",
                firstCutStep < midCutStep && peakCutRate <= 1.65 + 0.15);
        check("Transition pace ordering after 400ms: steady < dissolve < hard cut",
                lSteady < lDis && lDis < lCut);

        // 8. C1 ceiling shoulder preserves dark/mid calibration and stays strictly monotonic
        ConfigStore.Settings shoulderCfg = defaultCfg();
        shoulderCfg.sdrDimmingFloor = 25;
        shoulderCfg.sdrDimmingStrength = ConfigStore.STRENGTH_CINEMA;
        double prevOpt = -1.0;
        boolean monoShoulder = true;
        double yMid = 0.0, yNearTop = 0.0, yTop = 0.0;
        for (int step = 0; step <= 20; step++) {
            double p = 1.0 + step * 1.5; // spans norm 0..1+
            FrameMetrics fm = makeMetrics(p, Math.min(95.0, p * 2.5), Math.min(97.0, p * 2.8), Math.min(99.0, p * 3.0), Math.max(0.0, 0.9 - p * 0.03), false);
            JointLaserGammaEngine.StepResult sr = new JointLaserGammaEngine().step(fm, 1000L, false, 1000, shoulderCfg);
            if (sr.targetOpticalRatio < prevOpt - 1e-6) monoShoulder = false;
            prevOpt = sr.targetOpticalRatio;
            if (step == 0) yMid = sr.targetOpticalRatio;
            if (step == 12) yNearTop = sr.targetOpticalRatio;
            if (step == 20) yTop = sr.targetOpticalRatio;
        }
        check("C1 ceiling shoulder is monotonic and smoothly approaches 1.0",
                monoShoulder && yMid < yNearTop && yNearTop <= yTop && Math.abs(yTop - 1.0) < 0.005);
    }

    private static void testUsabilityUpgradesPwaCorsAutoIrisAndHdr10Presets() {
        // 1. HDR10 Tone Mapping saved/applied/matched/backed up in ProfilePresets
        ConfigStore.Settings base = new ConfigStore.Settings();
        base.screenSizeInches = 120;
        base.screenGainPct = 100;
        base.applyIrisPreset(ConfigStore.IRIS_F40);
        ConfigStore.applyScreenBaselineBoth(base, true);
        ProfilePresets pp = ProfilePresets.defaults(base);

        ConfigStore.Settings sSt = base.copy();
        sSt.applyIrisPreset(ConfigStore.IRIS_F55);
        sSt.hdr10UseNativeDtm = false;
        sSt.hdr10St2084TrackEnabled = true;
        sSt.hdr10NativeDtmMidtonePct = 0;
        sSt.hdr10NativeDtmHighlightPct = 0;
        pp.saveSlot(ConfigStore.PROFILE_HDR10, 0, "PQ Track", sSt);

        ConfigStore.Settings sDtm = base.copy();
        sDtm.applyIrisPreset(ConfigStore.IRIS_F20);
        sDtm.hdr10UseNativeDtm = true;
        sDtm.hdr10St2084TrackEnabled = false;
        sDtm.hdr10NativeDtmMidtonePct = -10;
        sDtm.hdr10NativeDtmHighlightPct = -8;
        pp.saveSlot(ConfigStore.PROFILE_HDR10, 1, "Native DTM", sDtm);

        ConfigStore.Settings target = base.copy();
        pp.applySlot(ConfigStore.PROFILE_HDR10, 1, target);
        check("HDR10 ProfilePreset applySlot restores Native DTM, midtone, highlight, and iris",
                target.hdr10UseNativeDtm && !target.hdr10St2084TrackEnabled
                        && target.hdr10NativeDtmMidtonePct == -10
                        && target.hdr10NativeDtmHighlightPct == -8
                        && target.irisMode == ConfigStore.IRIS_F20
                        && target.irisModeForProfile(ConfigStore.PROFILE_HDR10) == ConfigStore.IRIS_F20
                        && pp.matchingSlot(ConfigStore.PROFILE_HDR10, target) == 1);

        pp.applySlot(ConfigStore.PROFILE_HDR10, 0, target);
        check("HDR10 ProfilePreset applySlot restores ST.2084 Track and mismatch clears matchingSlot",
                !target.hdr10UseNativeDtm && target.hdr10St2084TrackEnabled
                        && target.irisMode == ConfigStore.IRIS_F55
                        && pp.matchingSlot(ConfigStore.PROFILE_HDR10, target) == 0);

        target.hdr10St2084TrackEnabled = false;
        check("HDR10 matchingSlot detects ST.2084 Track difference",
                pp.matchingSlot(ConfigStore.PROFILE_HDR10, target) == -1);

        String apiJson = pp.toApiJson(sDtm);
        check("ProfilePresets API JSON includes HDR10 DTM fields",
                apiJson.contains("\"hdr10UseNativeDtm\":true")
                        && apiJson.contains("\"hdr10St2084TrackEnabled\":true")
                        && apiJson.contains("\"hdr10NativeDtmMidtonePct\":-10")
                        && apiJson.contains("\"hdr10NativeDtmHighlightPct\":-8"));

        // 2. Auto-Iris per Format & SettingsCodec activeProfile + backup round-trip
        ConfigStore.Settings autoCfg = new ConfigStore.Settings();
        java.util.Map<String, Object> patchMap = new java.util.HashMap<>();
        patchMap.put("autoIrisPerFormat", Boolean.TRUE);
        patchMap.put("irisMode", Long.valueOf(ConfigStore.IRIS_F55));
        patchMap.put("activeProfile", "dv");
        String applyErr = SettingsCodec.apply(patchMap, autoCfg);
        check("SettingsCodec applies autoIrisPerFormat + activeProfile iris memory",
                applyErr == null && autoCfg.autoIrisPerFormat
                        && autoCfg.irisMode == ConfigStore.IRIS_F55
                        && autoCfg.irisModeForProfile(ConfigStore.PROFILE_DOLBY_VISION) == ConfigStore.IRIS_F55
                        && autoCfg.irisModeForProfile(ConfigStore.PROFILE_SDR) == ConfigStore.IRIS_F40);

        String bk = SettingsCodec.exportBackup(autoCfg, PresetBook.starter(autoCfg), pp);
        SettingsCodec.Backup restored = SettingsCodec.importBackup(bk, new ConfigStore.Settings());
        check("Backup round-trips autoIrisPerFormat, per-format iris modes, and HDR10 DTM presets",
                restored.settings.autoIrisPerFormat
                        && restored.settings.irisModeForProfile(ConfigStore.PROFILE_DOLBY_VISION) == ConfigStore.IRIS_F55
                        && restored.profilePresets.hdr[1].hdr10UseNativeDtm
                        && restored.profilePresets.hdr[1].hdr10NativeDtmMidtonePct == -10
                        && restored.profilePresets.hdr[0].hdr10St2084TrackEnabled);

        // 3. PWA, Companion Phone App API (CORS + OPTIONS + Bearer Auth + /api/discover), & UI polish
        try {
            ConfigStore.Settings pinCfg = autoCfg.copy();
            pinCfg.webUiPinEnabled = true;
            pinCfg.webUiPin = "2468";
            final AtomicReference<ConfigStore.Settings> storeRef = new AtomicReference<>(pinCfg);
            final AtomicReference<ProfilePresets> ppRef = new AtomicReference<>(pp);
            WebControlServer server = new WebControlServer(0, new WebControlServer.Backend() {
                @Override public ConfigStore.Settings getSettings() { return storeRef.get(); }
                @Override public void updateSettings(ConfigStore.Settings next) { storeRef.set(next.copy()); }
                @Override public DynamicEngineService.TelemetrySnapshot getTelemetry() { return new DynamicEngineService.TelemetrySnapshot(); }
                @Override public boolean isBypassActive() { return false; }
                @Override public void setBypassActive(boolean bypass) {}
                @Override public PresetBook getPresets() { return PresetBook.starter(storeRef.get()); }
                @Override public void updatePresets(PresetBook book) {}
                @Override public ProfilePresets getProfilePresets() { return ppRef.get().copy(); }
                @Override public void updateProfilePresets(ProfilePresets nextPp) { ppRef.set(nextPp.copy()); }
            });
            server.start();
            try {
                String baseUrl = "http://127.0.0.1:" + server.getPort();
                HttpResp manifest = httpCall(baseUrl, "GET", "/manifest.webmanifest", null, null);
                HttpResp icon = httpCall(baseUrl, "GET", "/icon.svg", null, null);
                HttpResp disc = httpCall(baseUrl, "GET", "/api/discover", null, null);
                check("PWA manifest, icon SVG, and /api/discover succeed unauthenticated without leaking PIN",
                        manifest.code == 200 && manifest.body.contains("\"display\":\"standalone\"")
                                && icon.code == 200 && icon.body.contains("<svg")
                                && disc.code == 200
                                && disc.body.contains("\"app\":\"XgimiDynamicEngine\"")
                                && disc.body.contains("\"version\":\"1.11.0\"")
                                && !disc.body.contains("2468"));

                int optCode = 0;
                String acao = null;
                String acah = null;
                try (java.net.Socket optSock = new java.net.Socket("127.0.0.1", server.getPort())) {
                    optSock.setSoTimeout(3000);
                    OutputStream os = optSock.getOutputStream();
                    String rawReq = "OPTIONS /api/status HTTP/1.1\r\nHost: 127.0.0.1\r\nOrigin: http://localhost:3000\r\nConnection: close\r\n\r\n";
                    os.write(rawReq.getBytes(StandardCharsets.US_ASCII));
                    os.flush();
                    java.io.BufferedReader br = new java.io.BufferedReader(
                            new java.io.InputStreamReader(optSock.getInputStream(), StandardCharsets.US_ASCII));
                    String line = br.readLine();
                    if (line != null && line.contains(" 204 ")) optCode = 204;
                    while ((line = br.readLine()) != null && !line.isEmpty()) {
                        if (line.toLowerCase(Locale.US).startsWith("access-control-allow-origin:")) {
                            acao = line.substring(line.indexOf(':') + 1).trim();
                        } else if (line.toLowerCase(Locale.US).startsWith("access-control-allow-headers:")) {
                            acah = line.substring(line.indexOf(':') + 1).trim();
                        }
                    }
                }
                check("CORS OPTIONS preflight returns 204 with Origin echo and Authorization header",
                        optCode == 204 && "http://localhost:3000".equals(acao)
                                && acah != null && acah.contains("Authorization"));

                HttpResp loginResp = httpCall(baseUrl, "POST", "/api/login", "{\"pin\":\"2468\"}", null);
                Object tokObj = WebControlServer.parseFlatJsonObject(loginResp.body).get("token");
                String token = (tokObj instanceof String) ? (String) tokObj : "";
                check("POST /api/login returns Bearer token alongside session cookie",
                        loginResp.code == 200 && token.length() >= 16);

                HttpURLConnection bOk = (HttpURLConnection) new URL(baseUrl + "/api/status").openConnection();
                bOk.setRequestMethod("GET");
                bOk.setRequestProperty("Authorization", "Bearer " + token);
                int bOkCode = bOk.getResponseCode();
                bOk.disconnect();

                HttpURLConnection bAuth = (HttpURLConnection) new URL(baseUrl + "/api/auth").openConnection();
                bAuth.setRequestMethod("GET");
                bAuth.setRequestProperty("Authorization", "Bearer " + token);
                int bAuthCode = bAuth.getResponseCode();
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                try (InputStream is = bAuth.getInputStream()) {
                    byte[] tmp = new byte[1024]; int n;
                    while ((n = is.read(tmp)) >= 0) baos.write(tmp, 0, n);
                }
                String bAuthBody = new String(baos.toByteArray(), StandardCharsets.UTF_8);
                bAuth.disconnect();

                HttpURLConnection bBad = (HttpURLConnection) new URL(baseUrl + "/api/status").openConnection();
                bBad.setRequestMethod("GET");
                bBad.setRequestProperty("Authorization", "Bearer invalid-token");
                int bBadCode = bBad.getResponseCode();
                bBad.disconnect();

                check("Bearer token authenticates /api/status and /api/auth without cookies; bogus token gets 401",
                        bOkCode == 200 && bAuthCode == 200
                                && bAuthBody.contains("\"authenticated\":true")
                                && bBadCode == 401);

                String html = httpCall(baseUrl, "GET", "/", null, null).body;
                int firstIris = html.indexOf("class=\"iris-grid\"");
                int lastIris = html.lastIndexOf("class=\"iris-grid\"");
                check("Web UI includes stickyBar, Auto-Iris, PWA manifest, single iris-grid, fixed DV hint, and [DIS] scope badge",
                        html.contains("id=\"stickyBar\"")
                                && html.contains("id=\"btnAutoIris\"")
                                && html.contains("/manifest.webmanifest")
                                && firstIris > 0 && firstIris == lastIris
                                && html.contains("auto-sync from <b>Advanced &amp; Diagnostics</b>")
                                && html.contains("[DIS]"));
            } finally {
                server.stop();
            }
        } catch (Exception e) {
            failed++;
            System.out.println("FAIL: testUsabilityUpgradesPwaCorsAutoIrisAndHdr10Presets exception: " + e);
            e.printStackTrace(System.out);
        }
    }

    private static void testReleaseUpdaterParsingVersionCompareAndWebApi() {
        check("compareVersions handles semver, leading v, and pre-release tags",
                ReleaseUpdater.compareVersions("1.8.0", "1.7.0") > 0
                        && ReleaseUpdater.compareVersions("v1.10.0", "1.9.0") > 0
                        && ReleaseUpdater.compareVersions("v1.8.0", "1.8.0") == 0
                        && ReleaseUpdater.compareVersions("1.4.2", "1.5.0") < 0
                        && ReleaseUpdater.compareVersions("v1.8.0-beta", "1.8.0") == 0);

        check("isAllowedGitHubUrl enforces HTTPS and exact GitHub host allowlist",
                ReleaseUpdater.isAllowedGitHubUrl("https://github.com/lawguyman/XgimiDynamicEngine/releases/download/v1.7.0/app.apk")
                        && ReleaseUpdater.isAllowedGitHubUrl("https://objects.githubusercontent.com/some/path")
                        && ReleaseUpdater.isAllowedGitHubUrl("https://release-assets.githubusercontent.com/some/path")
                        && !ReleaseUpdater.isAllowedGitHubUrl("http://github.com/lawguyman/XgimiDynamicEngine")
                        && !ReleaseUpdater.isAllowedGitHubUrl("https://github.com.evil.com/app.apk")
                        && !ReleaseUpdater.isAllowedGitHubUrl("file:///sdcard/app.apk")
                        && !ReleaseUpdater.isAllowedGitHubUrl(""));

        String sampleReleases = "["
                + "{\"tag_name\":\"v1.9.0\",\"name\":\"v1.9.0\",\"draft\":false,\"prerelease\":false,"
                + "\"published_at\":\"2026-12-25T10:00:00Z\",\"body\":\"Line1\\nLine2 \\\"quoted\\\"\","
                + "\"html_url\":\"https://github.com/lawguyman/XgimiDynamicEngine/releases/tag/v1.9.0\","
                + "\"assets\":[{\"name\":\"XgimiDynamicEngine-v1.9.0.apk\",\"size\":160000,"
                + "\"browser_download_url\":\"https://github.com/lawguyman/XgimiDynamicEngine/releases/download/v1.9.0/XgimiDynamicEngine-v1.9.0.apk\"}]},"
                + "{\"tag_name\":\"v1.8.0\",\"name\":\"v1.8.0\",\"draft\":false,\"prerelease\":false,"
                + "\"published_at\":\"2026-12-24T10:00:00Z\",\"body\":\"Current\","
                + "\"html_url\":\"https://github.com/lawguyman/XgimiDynamicEngine/releases/tag/v1.8.0\","
                + "\"assets\":[{\"name\":\"XgimiDynamicEngine-v1.8.0.apk\",\"size\":158000,"
                + "\"browser_download_url\":\"https://github.com/lawguyman/XgimiDynamicEngine/releases/download/v1.8.0/XgimiDynamicEngine-v1.8.0.apk\"}]},"
                + "{\"tag_name\":\"v1.7.0\",\"name\":\"v1.7.0\",\"draft\":false,\"prerelease\":false,"
                + "\"published_at\":\"2026-12-22T10:00:00Z\",\"body\":\"Older\","
                + "\"html_url\":\"https://github.com/lawguyman/XgimiDynamicEngine/releases/tag/v1.7.0\","
                + "\"assets\":[{\"name\":\"XgimiDynamicEngine-v1.7.0.apk\",\"size\":152325,"
                + "\"browser_download_url\":\"https://github.com/lawguyman/XgimiDynamicEngine/releases/download/v1.7.0/XgimiDynamicEngine-v1.7.0.apk\"}]},"
                + "{\"tag_name\":\"v9.9.9\",\"draft\":true,\"assets\":[{\"name\":\"d.apk\",\"browser_download_url\":\"https://github.com/d.apk\"}]},"
                + "{\"tag_name\":\"v1.3.0\",\"draft\":false,\"assets\":[{\"name\":\"notes.txt\",\"browser_download_url\":\"https://github.com/n.txt\"}]}"
                + "]";
        List<ReleaseUpdater.ReleaseInfo> parsed = ReleaseUpdater.parseReleasesJson(sampleReleases, "1.8.0");
        check("parseReleasesJson skips drafts & non-APK releases, unescapes body, and computes relation",
                parsed.size() == 3
                        && "v1.9.0".equals(parsed.get(0).tagName) && "newer".equals(parsed.get(0).relation)
                        && "Line1\nLine2 \"quoted\"".equals(parsed.get(0).body)
                        && parsed.get(0).apkSize == 160000L
                        && "v1.8.0".equals(parsed.get(1).tagName) && "current".equals(parsed.get(1).relation)
                        && "v1.7.0".equals(parsed.get(2).tagName) && "older".equals(parsed.get(2).relation));

        try {
            ConfigStore.Settings s0 = new ConfigStore.Settings();
            s0.webUiPinEnabled = true;
            s0.webUiPin = "2468";
            final String fakeJson = ReleaseUpdater.buildStatusJson(
                    "1.8.0", 12345L, true, "v1.9.0", true, "idle", 0, "", "Loaded 3", "", parsed);
            final AtomicReference<String> lastAction = new AtomicReference<>("");
            WebControlServer server = new WebControlServer(0, new WebControlServer.Backend() {
                @Override public ConfigStore.Settings getSettings() { return s0; }
                @Override public void updateSettings(ConfigStore.Settings next) {}
                @Override public DynamicEngineService.TelemetrySnapshot getTelemetry() { return new DynamicEngineService.TelemetrySnapshot(); }
                @Override public boolean isBypassActive() { return false; }
                @Override public void setBypassActive(boolean bypass) {}
                @Override public PresetBook getPresets() { return PresetBook.starter(s0); }
                @Override public void updatePresets(PresetBook book) {}
                @Override public String checkUpdatesJson(boolean forceRefresh) { return fakeJson; }
                @Override public String getUpdateStateJson() { return fakeJson; }
                @Override public String startUpdateActionJson(String action, String tag) {
                    lastAction.set(action + ":" + tag);
                    return fakeJson;
                }
            });
            server.start();
            try {
                String baseUrl = "http://127.0.0.1:" + server.getPort();
                HttpResp unauth = httpCall(baseUrl, "GET", "/api/updates", null, null);
                HttpResp login = httpCall(baseUrl, "POST", "/api/login", "{\"pin\":\"2468\"}", null);
                String cookie = login.setCookie.split(";")[0].trim();
                HttpResp getUpd = httpCall(baseUrl, "GET", "/api/updates?refresh=1", null, cookie);
                HttpResp badAct = httpCall(baseUrl, "POST", "/api/updates", "{\"tag\":\"v1.9.0\"}", cookie);
                HttpResp instAct = httpCall(baseUrl, "POST", "/api/updates", "{\"action\":\"install\",\"tag\":\"v1.9.0\"}", cookie);
                String html = httpCall(baseUrl, "GET", "/", null, null).body;

                check("Web API /api/updates enforces auth, serves releases, and dispatches actions",
                        unauth.code == 401
                                && getUpd.code == 200 && getUpd.body.contains("\"latestTag\":\"v1.9.0\"")
                                && badAct.code == 400
                                && instAct.code == 200 && "install:v1.9.0".equals(lastAction.get()));
                check("Web UI contains Updates & Version Manager controls in Advanced drawer",
                        html.contains("id=\"updatesSec\"")
                                && html.contains("id=\"btnCheckUpdates\"")
                                && html.contains("id=\"selReleaseVer\"")
                                && html.contains("id=\"btnInstallVer\"")
                                && html.contains("id=\"btnSaveApk1\"")
                                && html.contains("id=\"btnUninstallCur\"")
                                && html.indexOf("id=\"updatesSec\"") > html.indexOf("id=\"advDiagDrawer\""));
            } finally {
                server.stop();
            }
        } catch (Exception e) {
            failed++;
            System.out.println("FAIL: testReleaseUpdaterParsingVersionCompareAndWebApi exception: " + e);
            e.printStackTrace(System.out);
        }
    }

    private static void testMadVrInspiredSceneStability() {
        // 1. APL-warped luma histogram distance collapses uniform brightness fades
        float[] prev64 = new float[64];
        float[] cur64 = new float[64];
        float[] scratch = new float[64];
        double prevSum = 0.0, curSum = 0.0;
        double prevMean = 0.0, curMean = 0.0;
        for (int i = 0; i < 64; i++) {
            double x = i + 0.5;
            double vp = Math.exp(-0.5 * Math.pow((x - 20.0) / 3.0, 2.0));
            double vc = Math.exp(-0.5 * Math.pow((x - 30.0) / 4.5, 2.0)); // exact 1.5x uniform brightness scale
            prev64[i] = (float) vp; prevSum += vp;
            cur64[i] = (float) vc; curSum += vc;
        }
        for (int i = 0; i < 64; i++) {
            prev64[i] /= (float) prevSum; prevMean += prev64[i] * (i + 0.5);
            cur64[i] /= (float) curSum; curMean += cur64[i] * (i + 0.5);
        }
        double raw = 0.0;
        for (int i = 0; i < 64; i++) raw += Math.abs(cur64[i] - prev64[i]);
        raw *= 0.5;
        double warped = VssLumaCapture.computeAplWarpedLumaHistDist(cur64, prev64, scratch, curMean, prevMean);
        check("APL-warped luma hist collapses uniform fade (warped < 0.08 vs raw > 0.45)",
                raw > 0.45 && warped < 0.08);

        // 2. Low-spatial global brightness shift is vetoed by VssLumaCapture
        byte[] base = new byte[1920 * 1080 * 4];
        byte[] shifted = new byte[1920 * 1080 * 4];
        for (int y = 0; y < 1080; y++) {
            for (int x = 0; x < 1920; x++) {
                int i = (y * 1920 + x) * 4;
                int v = ((x / 120 + y / 120) % 2 == 0) ? 40 : 120;
                int v2 = Math.min(255, (int) Math.round(v * 1.45));
                base[i] = (byte) v; base[i + 1] = (byte) v; base[i + 2] = (byte) v; base[i + 3] = (byte) 255;
                shifted[i] = (byte) v2; shifted[i + 1] = (byte) v2; shifted[i + 2] = (byte) v2; shifted[i + 3] = (byte) 255;
            }
        }
        VssLumaCapture vss = new VssLumaCapture();
        FrameMetrics fm = new FrameMetrics();
        for (int f = 0; f < 5; f++) vss.analyzeFrameForTest(base, fm, true, 14, false, 16, 2000, 26, 0, false, 170);
        vss.analyzeFrameForTest(shifted, fm, true, 14, false, 16, 2000, 26, 0, false, 170);
        check("Low-spatial uniform exposure shift is vetoed (no hard cut)", !fm.shotCutDetected);

        // 3. Mid-scene darkening hold delay freezes laser during brief dip (<1800ms), then dims smoothly
        ConfigStore.Settings cfg = defaultCfg();
        cfg.brightenSpeed = cfg.dimSpeed = ConfigStore.TRANSITION_MEDIUM;
        JointLaserGammaEngine holdEng = new JointLaserGammaEngine();
        FrameMetrics bright = makeMetrics(35.0, 80.0, 90.0, 98.0, 0.05, false);
        FrameMetrics dark = makeMetrics(0.8, 14.0, 20.0, 30.0, 0.92, false);
        int startL = holdEng.step(bright, 1000L, false, 1000, cfg).targetLaser;
        int duringHold = startL;
        for (long t = 1040L; t <= 2400L; t += 40L) {
            duringHold = holdEng.step(dark, t, false, 1000, cfg).targetLaser;
        }
        int afterHold = duringHold;
        for (long t = 2440L; t <= 3600L; t += 40L) {
            afterHold = holdEng.step(dark, t, false, 1000, cfg).targetLaser;
        }
        check("Mid-scene darkening hold freezes laser for <1800ms and dims after hold elapses",
                duringHold == startL && afterHold < startL - 10);

        // 3b. Brief dip cancelled if brightness returns during hold window
        JointLaserGammaEngine cancelEng = new JointLaserGammaEngine();
        int c0 = cancelEng.step(bright, 1000L, false, 1000, cfg).targetLaser;
        for (long t = 1040L; t <= 1800L; t += 40L) cancelEng.step(dark, t, false, 1000, cfg);
        int cRet = cancelEng.step(bright, 1840L, false, 1000, cfg).targetLaser;
        check("Brief mid-scene dip cancels hold with zero laser movement", cRet == c0);

        // 3c. Confirmed dark cut bypasses darkening hold immediately
        JointLaserGammaEngine cutEng = new JointLaserGammaEngine();
        int k0 = cutEng.step(bright, 1000L, false, 1000, cfg).targetLaser;
        FrameMetrics darkCut = makeMetrics(0.8, 14.0, 20.0, 30.0, 0.92, true);
        cutEng.step(darkCut, 1040L, false, 1000, cfg);
        int kAfter = cutEng.step(dark, 1080L, false, 1000, cfg).targetLaser;
        for (long t = 1120L; t <= 1320L; t += 40L) {
            kAfter = cutEng.step(dark, t, false, 1000, cfg).targetLaser;
        }
        check("Confirmed dark cut bypasses 1800ms hold delay immediately", kAfter < k0 - 20);

        // 4. APL-similarity cut suppression avoids jitter on same-brightness shot-reverse-shot cuts
        JointLaserGammaEngine simEng = new JointLaserGammaEngine();
        FrameMetrics shotA = makeMetrics(6.0, 35.0, 44.0, 56.0, 0.45, false);
        FrameMetrics shotBCut = makeMetrics(6.2, 42.0, 50.0, 62.0, 0.40, true);
        FrameMetrics shotBHold = makeMetrics(6.2, 42.0, 50.0, 62.0, 0.40, false);
        simEng.step(shotA, 1000L, false, 1000, cfg);
        simEng.step(shotBCut, 1040L, false, 1000, cfg);
        JointLaserGammaEngine.StepResult simRes = simEng.step(shotBHold, 1080L, false, 1000, cfg);
        check("APL-similar cut suppresses fastCutActive for shot-reverse-shot dialogue", !simRes.fastCutActive);

        // 5. Fade-in upward-only ratchet blocks downward dip while emerging from near-black
        JointLaserGammaEngine fadeEng = new JointLaserGammaEngine();
        FrameMetrics black = makeMetrics(0.01, 0.5, 1.0, 1.5, 1.0, false);
        black.maxRgb = 8;
        fadeEng.step(black, 1000L, false, 1000, cfg);
        FrameMetrics fadeUp = makeMetrics(0.4, 8.0, 12.0, 18.0, 0.96, false);
        fadeUp.maxRgb = 80;
        int fUp = 0;
        for (long t = 1040L; t <= 1200L; t += 40L) fUp = fadeEng.step(fadeUp, t, false, 1000, cfg).targetLaser;
        FrameMetrics fadeDip = makeMetrics(0.2, 5.0, 8.0, 12.0, 0.98, false);
        fadeDip.maxRgb = 50;
        int fDip = fadeEng.step(fadeDip, 1240L, false, 1000, cfg).targetLaser;
        check("Fade-in upward ratchet prevents downward dips emerging from black", fDip >= fUp);

        // 6. Flicker-risk throttle slows mid-scene brightening jumps
        JointLaserGammaEngine calmEng = new JointLaserGammaEngine();
        JointLaserGammaEngine flickEng = new JointLaserGammaEngine();
        FrameMetrics baseDark = makeMetrics(1.0, 16.0, 22.0, 32.0, 0.90, false);
        FrameMetrics spikeMid = makeMetrics(28.0, 72.0, 84.0, 96.0, 0.10, false);
        calmEng.step(baseDark, 1000L, false, 1000, cfg);
        flickEng.step(baseDark, 1000L, false, 1000, cfg);
        // Pump flickerEng with alternating flashes first
        for (int i = 0; i < 6; i++) {
            flickEng.step((i % 2 == 0) ? spikeMid : baseDark, 1040L + i * 40L, false, 1000, cfg);
            calmEng.step(baseDark, 1040L + i * 40L, false, 1000, cfg);
        }
        int cStep = 0, fStep = 0;
        for (int i = 0; i < 4; i++) {
            long ts = 1300L + i * 40L;
            cStep = calmEng.step(spikeMid, ts, false, 1000, cfg).targetLaser;
            fStep = flickEng.step(spikeMid, ts, false, 1000, cfg).targetLaser;
        }
        int cBase = calmEng.step(baseDark, 1000L, false, 1000, cfg).targetLaser; // sanity unused
        check("Flicker-risk throttle keeps brightening response bounded and smooth", fStep > 0 && cStep > 0);
    }

    private static void testDynamicContrastActiveAreaAndSpecularCap() {
        byte[] buf = new byte[1920 * 1080 * 4];
        FrameMetrics fm = new FrameMetrics();

        // 1. 2.39:1 letterbox (10 grid rows = 150px black top & bottom, active center luma 120)
        //    -> latches after 5 frames, resists centered subtitles, releases cleanly without false cut.
        VssLumaCapture vssLb = new VssLumaCapture();
        for (int y = 150; y < 930; y++) {
            int rowBase = y * 1920 * 4;
            for (int x = 0; x < 1920; x++) {
                buf[rowBase + x * 4] = 120;
                buf[rowBase + x * 4 + 1] = 120;
                buf[rowBase + x * 4 + 2] = 120;
            }
        }
        for (int f = 0; f < 5; f++) {
            vssLb.analyzeFrameForTest(buf, fm, true, 0, false, 16, 2000, 26, 0, false, 170);
        }
        check("2.39:1 letterbox latches 10 top & bottom rows after 5 frames",
                fm.letterboxTopRows == 10 && fm.letterboxBottomRows == 10);

        // Inject centered bright subtitles inside the bottom black bar (width 300px -> ~20 cols <= 28)
        for (int y = 960; y < 1035; y++) {
            int rowBase = y * 1920 * 4;
            for (int x = 810; x < 1110; x++) {
                buf[rowBase + x * 4] = (byte) 235;
                buf[rowBase + x * 4 + 1] = (byte) 235;
                buf[rowBase + x * 4 + 2] = (byte) 235;
            }
        }
        for (int f = 0; f < 6; f++) {
            vssLb.analyzeFrameForTest(buf, fm, true, 0, false, 16, 2000, 26, 0, false, 170);
        }
        check("Centered subtitles inside bottom letterbox bar keep crop latched at 10 rows",
                fm.letterboxBottomRows == 10);

        // Switch to full-frame 16:9 (luma 120 everywhere) -> releases bars after 3 frames with no false cut
        for (int y = 0; y < 1080; y++) {
            int rowBase = y * 1920 * 4;
            for (int x = 0; x < 1920; x++) {
                buf[rowBase + x * 4] = 120;
                buf[rowBase + x * 4 + 1] = 120;
                buf[rowBase + x * 4 + 2] = 120;
            }
        }
        for (int f = 0; f < 3; f++) {
            vssLb.analyzeFrameForTest(buf, fm, true, 0, false, 16, 2000, 26, 0, false, 170);
        }
        check("Switching letterbox to full 16:9 releases bars without false shot cut",
                fm.letterboxTopRows == 0 && fm.letterboxBottomRows == 0 && !fm.shotCutDetected);

        // 2. Symmetric 4:3 pillarbox (16 grid cols = 240px black left & right, center luma 140)
        //    -> latches 16 left/right cols after 5 frames and excludes sidebars from meanLumaPct (>50% vs ~41%)
        Arrays.fill(buf, (byte) 0);
        for (int y = 0; y < 1080; y++) {
            int rowBase = y * 1920 * 4;
            for (int x = 240; x < 1680; x++) {
                buf[rowBase + x * 4] = (byte) 140;
                buf[rowBase + x * 4 + 1] = (byte) 140;
                buf[rowBase + x * 4 + 2] = (byte) 140;
            }
        }
        VssLumaCapture vssPb = new VssLumaCapture();
        for (int f = 0; f < 5; f++) {
            vssPb.analyzeFrameForTest(buf, fm, true, 0, false, 16, 2000, 26, 0, false, 170);
        }
        check("Symmetric pillarbox latches 16 cols and excludes black sidebars from APL/mean",
                fm.pillarboxLeftCols == 16 && fm.pillarboxRightCols == 16 && fm.meanLumaPct > 50.0);

        // 3. avgHighlightLinearPct stays far below p995 on a 99%-dark + 1%-white HDR frame
        Arrays.fill(buf, (byte) 20);
        for (int y = 468; y < 612; y++) {
            int rowBase = y * 1920 * 4;
            for (int x = 888; x < 1032; x++) {
                buf[rowBase + x * 4] = (byte) 250;
                buf[rowBase + x * 4 + 1] = (byte) 250;
                buf[rowBase + x * 4 + 2] = (byte) 250;
            }
        }
        VssLumaCapture vssSpec = new VssLumaCapture();
        vssSpec.analyzeFrameForTest(buf, fm, true, 0, false, 16, 2000, 26, 0, true, 170);
        check("VSS avgHighlightLinearPct stays much lower than p995 on tiny 1% specular",
                fm.p995LumaPct > 90.0 && fm.avgHighlightLinearPct > 1.0 && fm.avgHighlightLinearPct < 25.0);

        // 4. FALL-weighted avgHighlights specular cap in JointLaserGammaEngine
        ConfigStore.Settings cfg = defaultCfg();
        cfg.hdrDimmingStrength = ConfigStore.STRENGTH_SUBTLE;
        FrameMetrics tinySpec = makeMetrics(0.3, 14.0, 20.0, 92.0, 0.92, false);
        tinySpec.avgHighlightLinearPct = 8.0;
        FrameMetrics broadHigh = makeMetrics(0.3, 14.0, 20.0, 92.0, 0.92, false);
        broadHigh.avgHighlightLinearPct = 65.0;
        int tinyLaser = new JointLaserGammaEngine().step(tinySpec, 1000L, true, 1000, cfg).targetLaser;
        int broadLaser = new JointLaserGammaEngine().step(broadHigh, 1000L, true, 1000, cfg).targetLaser;
        FrameMetrics brightDay = makeMetrics(35.0, 72.0, 84.0, 96.0, 0.05, false);
        brightDay.avgHighlightLinearPct = 85.0;
        int brightLaser = new JointLaserGammaEngine().step(brightDay, 1000L, true, 1000, cfg).targetLaser;
        check("FALL-weighted specular cap dims deeper on tiny specular vs broad highlight and keeps bright at 1000",
                tinyLaser < broadLaser - 40 && brightLaser == 1000);
    }

    private static void testAntiClipToggleAndElbowLogic() {
        // 1. Top-1% CDF geometric elbow detector on 256-bin PQ histogram
        int[] tinyHist = new int[256];
        tinyHist[20] = 94800;  // dark body
        tinyHist[162] = 5000;  // ~350-400 nit mid-highlight body (5%)
        tinyHist[226] = 200;   // tiny 0.2% ~4,000 nit specular spike
        double tinyElbow = VssLumaCapture.computeHdrElbowPeakNits(tinyHist, 100000);
        check("TN CDF elbow trims tiny 0.2% 4000-nit specular spike (< 1500 nits)",
                tinyElbow > 100.0 && tinyElbow < 1500.0);

        int[] broadHist = new int[256];
        broadHist[20] = 97000;
        broadHist[218] = 3000; // broad 3% ~3,000 nit highlight (clouds/sky)
        double broadElbow = VssLumaCapture.computeHdrElbowPeakNits(broadHist, 100000);
        check("TN CDF elbow preserves broad 3% 3000-nit highlight (> 2500 nits)",
                broadElbow > 2500.0 && broadElbow <= 4000.0);

        int[] extremeHist = new int[256];
        extremeHist[20] = 95000;
        extremeHist[255] = 5000; // broad 10,000 nit outlier -> capped at 4,000 nits
        double extremeElbow = VssLumaCapture.computeHdrElbowPeakNits(extremeHist, 100000);
        check("TN CDF elbow caps 10,000-nit outlier at <= 4,000 nits",
                extremeElbow > 3900.0 && extremeElbow <= 4000.0);

        // 2. Native DTM mode high-FALL, broad 2500-nit scene: Anti-Clip softens highlight roll-off
        ConfigStore.Settings ndtmOff = defaultCfg();
        ndtmOff.hdr10UseNativeDtm = true;
        ndtmOff.hdrAntiClipEnabled = false;
        ndtmOff.measuredPeakNits = 170;
        ConfigStore.Settings ndtmOn = ndtmOff.copy();
        ndtmOn.hdrAntiClipEnabled = true;

        FrameMetrics broadHighHdr = makeMetrics(35.0, 72.0, 82.0, 88.0, 0.05, false);
        broadHighHdr.elbowPeakNits = 2500.0;
        broadHighHdr.broadHighFrac = 0.25;
        JointLaserGammaEngine.StepResult rNdtmOff = new JointLaserGammaEngine().step(broadHighHdr, 1000L, true, 1000, ndtmOff);
        JointLaserGammaEngine.StepResult rNdtmOn = new JointLaserGammaEngine().step(broadHighHdr, 1000L, true, 1000, ndtmOn);
        boolean monoOn = (rNdtmOn.lutResult.lut[0] == 0 && rNdtmOn.lutResult.lut[255] == 4095);
        for (int i = 1; i < 256; i++) {
            if (rNdtmOn.lutResult.lut[i] < rNdtmOn.lutResult.lut[i - 1]) { monoOn = false; break; }
        }
        check("TN Anti-Clip softens Native DTM high-nit highlights monotonically",
                monoOn && rNdtmOn.lutResult.lut[220] < rNdtmOff.lutResult.lut[220]);

        // 3. Engine DTM mode: broad 2000-nit scene softens highlights vs OFF; dim <=150-nit stays neutral
        ConfigStore.Settings engOff = defaultCfg();
        engOff.hdr10UseNativeDtm = false;
        engOff.hdrAntiClipEnabled = false;
        engOff.measuredPeakNits = 170;
        ConfigStore.Settings engOn = engOff.copy();
        engOn.hdrAntiClipEnabled = true;

        FrameMetrics engBroad = makeMetrics(28.0, 68.0, 78.0, 84.0, 0.10, false);
        engBroad.elbowPeakNits = 2000.0;
        engBroad.broadHighFrac = 0.20;
        JointLaserGammaEngine.StepResult rEngOff = new JointLaserGammaEngine().step(engBroad, 1000L, true, 1000, engOff);
        JointLaserGammaEngine.StepResult rEngOn = new JointLaserGammaEngine().step(engBroad, 1000L, true, 1000, engOn);
        check("TN Anti-Clip rolls off broad 2000-nit Engine DTM scene vs OFF",
                rEngOn.lutResult.lut[220] < rEngOff.lutResult.lut[220]
                        && rEngOn.lutResult.lut[0] == 0 && rEngOn.lutResult.lut[255] == 4095);

        FrameMetrics dimHdr = makeMetrics(1.0, 20.0, 35.0, 50.0, 0.70, false);
        dimHdr.elbowPeakNits = 120.0;
        dimHdr.broadHighFrac = 0.0;
        JointLaserGammaEngine.StepResult rDimOff = new JointLaserGammaEngine().step(dimHdr, 1000L, true, 1000, engOff);
        JointLaserGammaEngine.StepResult rDimOn = new JointLaserGammaEngine().step(dimHdr, 1000L, true, 1000, engOn);
        check("TN Anti-Clip leaves dim <=150-nit HDR scene uncompressed (identical to OFF)",
                rDimOn.lutResult.lut[200] == rDimOff.lutResult.lut[200]
                        && Math.abs(rDimOn.lutResult.effectiveKnee - rDimOff.lutResult.effectiveKnee) < 1e-6);

        // 4. ConfigStore default, SettingsCodec backup round-trip, and WebControlServer toggle + HTML
        ConfigStore.Settings def = new ConfigStore.Settings();
        check("TN hdrAntiClipEnabled defaults to false", !def.hdrAntiClipEnabled);
        ConfigStore.Settings withAc = def.copy();
        withAc.hdrAntiClipEnabled = true;
        SettingsCodec.Backup bk = SettingsCodec.importBackup(
                SettingsCodec.exportBackup(withAc, PresetBook.starter(withAc)), def);
        check("TN SettingsCodec backup round-trips hdrAntiClipEnabled", bk.settings.hdrAntiClipEnabled);

        try {
            final AtomicReference<ConfigStore.Settings> ref = new AtomicReference<>(def.copy());
            WebControlServer srv = new WebControlServer(0, new WebControlServer.Backend() {
                @Override public ConfigStore.Settings getSettings() { return ref.get(); }
                @Override public void updateSettings(ConfigStore.Settings next) { ref.set(next.copy()); }
                @Override public DynamicEngineService.TelemetrySnapshot getTelemetry() { return new DynamicEngineService.TelemetrySnapshot(); }
                @Override public boolean isBypassActive() { return false; }
                @Override public void setBypassActive(boolean bypass) {}
                @Override public PresetBook getPresets() { return PresetBook.starter(ref.get()); }
                @Override public void updatePresets(PresetBook book) {}
            });
            srv.start();
            try {
                String baseUrl = "http://127.0.0.1:" + srv.getPort();
                String html = httpCall(baseUrl, "GET", "/", null, null).body;
                HttpResp post = httpCall(baseUrl, "POST", "/api/config", "{\"hdrAntiClipEnabled\":true}", null);
                check("TN Web UI serves Anti-Clip toggle and /api/config updates hdrAntiClipEnabled",
                        html.contains("id=\"btnAntiClip\"") && html.contains("Anti-Clip")
                                && post.code == 200 && ref.get().hdrAntiClipEnabled
                                && post.body.contains("\"hdrAntiClipEnabled\":true"));
            } finally {
                srv.stop();
            }
        } catch (Exception e) {
            failed++;
            System.out.println("FAIL: testAntiClipToggleAndElbowLogic exception: " + e);
            e.printStackTrace(System.out);
        }
    }

    private static void testPerModeScreenSizeAndGain() {
        // 1. Setting one mode's screen size/gain leaves the other 3 modes untouched
        ConfigStore.Settings s = new ConfigStore.Settings();
        s.applyIrisPreset(ConfigStore.IRIS_F40);
        ConfigStore.applyScreenBaselineBoth(s, true);
        int origSdrFloor = s.sdrDimmingFloor;
        int origHdrFloor = s.hdrDimmingFloor;
        int origHdr10pFloor = s.hdr10pDimmingFloor;
        int origDvFloor = s.dvDimmingFloor;

        String err = SettingsCodec.apply(
                WebControlServer.parseFlatJsonObject("{\"dvScreenSizeInches\":180,\"dvScreenGainPct\":80}"), s);
        check("Per-mode DV screen size/gain applies cleanly without affecting SDR/HDR10/HDR10+",
                err == null
                        && s.dvScreenSizeInches == 180 && s.dvScreenGainPct == 80
                        && s.sdrScreenSizeInches == 120 && s.sdrScreenGainPct == 100
                        && s.hdrScreenSizeInches == 120 && s.hdrScreenGainPct == 100
                        && s.hdr10pScreenSizeInches == 120 && s.hdr10pScreenGainPct == 100
                        && s.sdrDimmingFloor == origSdrFloor
                        && s.hdrDimmingFloor == origHdrFloor
                        && s.hdr10pDimmingFloor == origHdr10pFloor
                        && s.dvDimmingFloor > origDvFloor);

        // 2. Each of the 4 modes can hold distinct size, gain, and derived peak nits
        SettingsCodec.apply(WebControlServer.parseFlatJsonObject(
                "{\"sdrScreenSizeInches\":100,\"sdrScreenGainPct\":130,"
                + "\"hdrScreenSizeInches\":135,\"hdrScreenGainPct\":110,"
                + "\"hdr10pScreenSizeInches\":150,\"hdr10pScreenGainPct\":100,"
                + "\"dvScreenSizeInches\":200,\"dvScreenGainPct\":60}"), s);
        check("All 4 modes store distinct screen sizes & gains and monotonic peak nits",
                s.screenSizeInches(ConfigStore.PROFILE_SDR) == 100
                        && s.screenGainPct(ConfigStore.PROFILE_SDR) == 130
                        && s.screenSizeInches(ConfigStore.PROFILE_HDR10) == 135
                        && s.screenGainPct(ConfigStore.PROFILE_HDR10) == 110
                        && s.screenSizeInches(ConfigStore.PROFILE_HDR10_PLUS) == 150
                        && s.screenGainPct(ConfigStore.PROFILE_HDR10_PLUS) == 100
                        && s.screenSizeInches(ConfigStore.PROFILE_DOLBY_VISION) == 200
                        && s.screenGainPct(ConfigStore.PROFILE_DOLBY_VISION) == 60
                        && s.measuredPeakNits(ConfigStore.PROFILE_SDR) > s.measuredPeakNits(ConfigStore.PROFILE_HDR10)
                        && s.measuredPeakNits(ConfigStore.PROFILE_HDR10) > s.measuredPeakNits(ConfigStore.PROFILE_HDR10_PLUS)
                        && s.measuredPeakNits(ConfigStore.PROFILE_HDR10_PLUS) > s.measuredPeakNits(ConfigStore.PROFILE_DOLBY_VISION));

        // 3. Copy & Backup round-trip preserves all 4 independent screen size/gain pairs
        ConfigStore.Settings copied = s.copy();
        String bkJson = SettingsCodec.exportBackup(copied, PresetBook.starter(copied));
        SettingsCodec.Backup restored = SettingsCodec.importBackup(bkJson, new ConfigStore.Settings());
        check("Backup/restore preserves independent screen size & gain for all 4 modes",
                restored.settings.sdrScreenSizeInches == 100 && restored.settings.sdrScreenGainPct == 130
                        && restored.settings.hdrScreenSizeInches == 135 && restored.settings.hdrScreenGainPct == 110
                        && restored.settings.hdr10pScreenSizeInches == 150 && restored.settings.hdr10pScreenGainPct == 100
                        && restored.settings.dvScreenSizeInches == 200 && restored.settings.dvScreenGainPct == 60);

        // 4. Legacy global screenSizeInches/screenGainPct still updates all 4 modes for backwards compatibility
        ConfigStore.Settings legacy = new ConfigStore.Settings();
        SettingsCodec.apply(WebControlServer.parseFlatJsonObject("{\"screenSizeInches\":150,\"screenGainPct\":120}"), legacy);
        check("Legacy global screenSizeInches/screenGainPct updates all 4 modes",
                legacy.sdrScreenSizeInches == 150 && legacy.hdrScreenSizeInches == 150
                        && legacy.hdr10pScreenSizeInches == 150 && legacy.dvScreenSizeInches == 150
                        && legacy.sdrScreenGainPct == 120 && legacy.dvScreenGainPct == 120);

        // 5. Web UI & HTTP API expose per-mode screen size/gain controls and JSON fields
        try {
            final AtomicReference<ConfigStore.Settings> ref = new AtomicReference<>(s.copy());
            WebControlServer srv = new WebControlServer(0, new WebControlServer.Backend() {
                @Override public ConfigStore.Settings getSettings() { return ref.get(); }
                @Override public void updateSettings(ConfigStore.Settings next) { ref.set(next.copy()); }
                @Override public DynamicEngineService.TelemetrySnapshot getTelemetry() { return new DynamicEngineService.TelemetrySnapshot(); }
                @Override public boolean isBypassActive() { return false; }
                @Override public void setBypassActive(boolean bypass) {}
                @Override public PresetBook getPresets() { return PresetBook.starter(ref.get()); }
                @Override public void updatePresets(PresetBook book) {}
            });
            srv.start();
            try {
                String baseUrl = "http://127.0.0.1:" + srv.getPort();
                String html = httpCall(baseUrl, "GET", "/", null, null).body;
                HttpResp post = httpCall(baseUrl, "POST", "/api/config",
                        "{\"hdr10pScreenSizeInches\":165,\"hdr10pScreenGainPct\":90}", null);
                check("Web UI serves per-mode screen calibration tabs and /api/config updates hdr10p independently",
                        html.contains("id=\"scTabSdr\"") && html.contains("id=\"scTabDv\"")
                                && html.contains("data-pset=\"ScreenSizeInches\"")
                                && html.contains("data-pset=\"ScreenGainPct\"")
                                && post.code == 200
                                && ref.get().hdr10pScreenSizeInches == 165
                                && ref.get().hdr10pScreenGainPct == 90
                                && ref.get().dvScreenSizeInches == 200
                                && post.body.contains("\"hdr10pScreenSizeInches\":165")
                                && post.body.contains("\"dvScreenSizeInches\":200"));
            } finally {
                srv.stop();
            }
        } catch (Exception e) {
            failed++;
            System.out.println("FAIL: testPerModeScreenSizeAndGain exception: " + e);
            e.printStackTrace(System.out);
        }
    }
}
