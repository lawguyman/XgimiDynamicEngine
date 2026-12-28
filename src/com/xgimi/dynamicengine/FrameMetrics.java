package com.xgimi.dynamicengine;

import java.util.Arrays;

/**
 * Per-frame pre-LUT luma, linear APL, CIE L*, percentiles, shot-boundary signals,
 * 64-bin Luma & Peak-RGB histograms, and full-frame FFTB blackout metrics from VSSCapture.
 */
public final class FrameMetrics {
    public static final int HIST_BINS = 64;
    public static final int WF_COLS = 64;
    public static final int WF_BINS = 32;

    public boolean valid;
    public boolean pixelExact;
    public boolean preLutCapture = true;
    public String backendName = "none";

    // Core scene statistics (0..100%)
    public double meanLumaPct;
    public double linearAplPct;         // Gamma 2.2 linearized optical APL (0..100%)
    public double avgHighlightLinearPct; // Mean linear brightness of top 10% active pixels (0..100%)
    public double elbowPeakNits;        // Top-1% CDF elbow-clipped peak nits in HDR (0..4000)
    public double broadHighFrac;        // Fraction of active HDR pixels >= 240 nits (0..1)
    public double meanCieLStar;         // Perceptual CIE 1976 L* lightness (0..100)
    public double p10LumaPct;
    public double medianLumaPct;
    public double p75LumaPct;
    public double p90LumaPct;
    public double p95LumaPct;
    public double p99LumaPct;
    public double p995LumaPct;          // Specular peak (99.5th percentile)
    public double p95PeakRgbPct;        // 95th percentile of max(R,G,B)
    public double p995PeakRgbPct;       // 99.5th percentile of max(R,G,B)
    public final int[] lumaHist64 = new int[HIST_BINS];     // Per-mille 0..1000
    public final int[] peakRgbHist64 = new int[HIST_BINS];  // Per-mille 0..1000
    public final byte[] wfDensity = new byte[WF_COLS * WF_BINS]; // Column-major [col*32+bin], 0..15
    public final int[] wfPeakRgb64 = new int[WF_COLS];           // 0..255 max(R,G,B) per column
    public double darkFraction;         // Fraction with luma <= 32
    public double nearBlackDetailFrac;  // Fraction in shadow-detail band (18..56)
    public double highlightFraction;    // Fraction with luma >= 192
    public double bimodalScore;         // Contrast dark scene index (starfields, neon-at-night)
    public double sceneDiffPct;         // Mean abs luma diff vs previous frame

    // Shot-boundary detection metrics
    public double cutColorHistDist;
    public double cutSpatialDist;
    public double cutChangedBlockFrac;
    public double cutCombinedScore;
    public double cutAdaptiveRatio;
    public double anchorDissolveScore;
    public boolean shotCutDetected;
    public boolean dissolveActive;
    public boolean dissolveEnded;
    public boolean flashReturnDetected;

    // Unmasked full-frame FFTB metrics
    public int maxRgb;
    public int pixelsAboveThreshold;
    public boolean fastVetoTriggered;

    // Detected letterbox bars (rows in 72-row grid) and pillarbox bars (cols in 128-col grid)
    public int letterboxTopRows;
    public int letterboxBottomRows;
    public int pillarboxLeftCols;
    public int pillarboxRightCols;

    // Timing telemetry
    public long timestampMs;
    public float captureMs;
    public float analyzeMs;

    public void reset() {
        valid = false;
        pixelExact = false;
        meanLumaPct = 0.0;
        linearAplPct = 0.0;
        avgHighlightLinearPct = 0.0;
        elbowPeakNits = 0.0;
        broadHighFrac = 0.0;
        meanCieLStar = 0.0;
        p10LumaPct = 0.0;
        medianLumaPct = 0.0;
        p75LumaPct = 0.0;
        p90LumaPct = 0.0;
        p95LumaPct = 0.0;
        p99LumaPct = 0.0;
        p995LumaPct = 0.0;
        p95PeakRgbPct = 0.0;
        p995PeakRgbPct = 0.0;
        Arrays.fill(lumaHist64, 0);
        Arrays.fill(peakRgbHist64, 0);
        Arrays.fill(wfDensity, (byte) 0);
        Arrays.fill(wfPeakRgb64, 0);
        darkFraction = 0.0;
        nearBlackDetailFrac = 0.0;
        highlightFraction = 0.0;
        bimodalScore = 0.0;
        sceneDiffPct = 0.0;
        cutColorHistDist = 0.0;
        cutSpatialDist = 0.0;
        cutChangedBlockFrac = 0.0;
        cutCombinedScore = 0.0;
        cutAdaptiveRatio = 0.0;
        anchorDissolveScore = 0.0;
        shotCutDetected = false;
        dissolveActive = false;
        dissolveEnded = false;
        flashReturnDetected = false;
        maxRgb = 0;
        pixelsAboveThreshold = 0;
        fastVetoTriggered = false;
        letterboxTopRows = 0;
        letterboxBottomRows = 0;
        pillarboxLeftCols = 0;
        pillarboxRightCols = 0;
        captureMs = 0f;
        analyzeMs = 0f;
    }

    public FrameMetrics copy() {
        FrameMetrics c = new FrameMetrics();
        c.valid = valid;
        c.pixelExact = pixelExact;
        c.preLutCapture = preLutCapture;
        c.backendName = backendName;
        c.meanLumaPct = meanLumaPct;
        c.linearAplPct = linearAplPct;
        c.avgHighlightLinearPct = avgHighlightLinearPct;
        c.elbowPeakNits = elbowPeakNits;
        c.broadHighFrac = broadHighFrac;
        c.meanCieLStar = meanCieLStar;
        c.p10LumaPct = p10LumaPct;
        c.medianLumaPct = medianLumaPct;
        c.p75LumaPct = p75LumaPct;
        c.p90LumaPct = p90LumaPct;
        c.p95LumaPct = p95LumaPct;
        c.p99LumaPct = p99LumaPct;
        c.p995LumaPct = p995LumaPct;
        c.p95PeakRgbPct = p95PeakRgbPct;
        c.p995PeakRgbPct = p995PeakRgbPct;
        System.arraycopy(lumaHist64, 0, c.lumaHist64, 0, HIST_BINS);
        System.arraycopy(peakRgbHist64, 0, c.peakRgbHist64, 0, HIST_BINS);
        System.arraycopy(wfDensity, 0, c.wfDensity, 0, WF_COLS * WF_BINS);
        System.arraycopy(wfPeakRgb64, 0, c.wfPeakRgb64, 0, WF_COLS);
        c.darkFraction = darkFraction;
        c.nearBlackDetailFrac = nearBlackDetailFrac;
        c.highlightFraction = highlightFraction;
        c.bimodalScore = bimodalScore;
        c.sceneDiffPct = sceneDiffPct;
        c.cutColorHistDist = cutColorHistDist;
        c.cutSpatialDist = cutSpatialDist;
        c.cutChangedBlockFrac = cutChangedBlockFrac;
        c.cutCombinedScore = cutCombinedScore;
        c.cutAdaptiveRatio = cutAdaptiveRatio;
        c.anchorDissolveScore = anchorDissolveScore;
        c.shotCutDetected = shotCutDetected;
        c.dissolveActive = dissolveActive;
        c.dissolveEnded = dissolveEnded;
        c.flashReturnDetected = flashReturnDetected;
        c.maxRgb = maxRgb;
        c.pixelsAboveThreshold = pixelsAboveThreshold;
        c.fastVetoTriggered = fastVetoTriggered;
        c.letterboxTopRows = letterboxTopRows;
        c.letterboxBottomRows = letterboxBottomRows;
        c.pillarboxLeftCols = pillarboxLeftCols;
        c.pillarboxRightCols = pillarboxRightCols;
        c.timestampMs = timestampMs;
        c.captureMs = captureMs;
        c.analyzeMs = analyzeMs;
        return c;
    }
}
