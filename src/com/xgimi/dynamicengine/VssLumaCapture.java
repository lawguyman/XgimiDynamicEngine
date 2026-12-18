package com.xgimi.dynamicengine;

import android.content.Context;
import android.os.Build;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.Method;
import java.util.Arrays;

import dalvik.system.PathClassLoader;

/**
 * Live pre-LUT video frame luma, CIE L*, linear APL, shot-cut signals, and pixel-exact FFTB capture
 * using MediaTek MT5877 VSSCapture (/vendor/framework/com.mediatek.VSSCapture.jar).
 *
 * Pre-LUT capture guarantees zero feedback oscillation when dynamic 256-pt gamma LUT changes.
 * Includes Binder death handler registration so HAL capture slots never leak on crash/update.
 */
public final class VssLumaCapture implements AutoCloseable {
    private static final String TAG = "XgimiDynVss";

    private static final int FRAME_W = 1920;
    private static final int FRAME_H = 1080;
    private static final int FRAME_BYTES = FRAME_W * FRAME_H * 4;
    private static final byte SENTINEL_ALPHA = 0x5A;

    private static final int GRID_COLS = 128;
    private static final int GRID_ROWS = 72;
    private static final int GRID_SIZE = GRID_COLS * GRID_ROWS;

    private static final int MAX_SOFT_WAKE_NOISE_PIXELS = 12;

    private static final int BLK_COLS = 16;
    private static final int BLK_ROWS = 9;
    private static final int BLK_COUNT = BLK_COLS * BLK_ROWS;
    private static final int CUT_HIST_WIN = 10;

    private static final double[] LUT_LINEAR_PCT = new double[256];
    private static final double[] LUT_LINEAR_PQ_NITS = new double[256];
    private static final double[] LUT_CIE_LSTAR = new double[256];
    private static final int[] LUT_RGB_Q4 = new int[256];
    private static final int[] LUT_LUMA_Q16 = new int[256];

    private static final double PQ_M1 = 2610.0 / 16384.0;
    private static final double PQ_M2 = (2523.0 / 4096.0) * 128.0;
    private static final double PQ_C1 = 3424.0 / 4096.0;
    private static final double PQ_C2 = (2413.0 / 4096.0) * 32.0;
    private static final double PQ_C3 = (2392.0 / 4096.0) * 32.0;

    static {
        for (int i = 0; i < 256; i++) {
            double norm = i / 255.0;
            double lin = Math.pow(norm, 2.2);
            LUT_LINEAR_PCT[i] = lin * 100.0;
            LUT_LINEAR_PQ_NITS[i] = pqCodeToNits(norm);
            LUT_CIE_LSTAR[i] = (lin > 0.008856)
                    ? (116.0 * Math.cbrt(lin) - 16.0)
                    : (903.3 * lin);
            LUT_RGB_Q4[i] = (i <= 22) ? 0 : (i <= 62 ? 1 : (i <= 135 ? 2 : 3));
            LUT_LUMA_Q16[i] = Math.min(15, (int) (Math.sqrt(norm) * 16.0));
        }
    }

    /** SMPTE ST.2084 PQ EOTF mapping normalized code [0..1] to display luminance in nits [0..10000]. */
    public static double pqCodeToNits(double codeNorm) {
        double c = Math.max(0.0, Math.min(1.0, codeNorm));
        if (c <= 0.0) return 0.0;
        double ep = Math.pow(c, 1.0 / PQ_M2);
        double num = Math.max(0.0, ep - PQ_C1);
        double den = Math.max(1e-6, PQ_C2 - PQ_C3 * ep);
        return 10000.0 * Math.pow(num / den, 1.0 / PQ_M1);
    }

    private static final String[] CANDIDATE_JARS = {
            "/vendor/framework/com.mediatek.VSSCapture.jar",
            "/system_ext/framework/com.mediatek.VSSCapture.jar",
            "/system/framework/com.mediatek.VSSCapture.jar"
    };

    private static final String[] NATIVE_LIBS_64 = {
            "/vendor/lib64/libvsscapture.so",
            "/vendor/lib64/vendor.mediatek.tv.mtkvsscapture-V1-ndk.so",
            "/vendor/lib64/libmtkdmabuffer.so",
            "/system/lib64/libcutils.so",
            "/system/lib64/libbase.so",
            "/system/lib64/libutils.so",
            "/system/lib64/libdmabufheap.so",
            "/system/lib64/libhidlbase.so",
            "/system/lib64/libc++.so",
            "/system/lib64/libvndksupport.so",
            "/system/lib64/android.hardware.common-V2-ndk.so",
            "/system/lib64/libdl_android.so",
            "/system/lib64/ld-android.so"
    };

    private static ClassLoader sVssClassLoader;
    private static String sLoadedJarPath;

    private final Context appContext;
    private final int capturePoint;
    private Object vssInstance;
    private Method mSetTrigger;
    private Method mGetFrameBuffer;
    private Method mDisconnectEx;
    private boolean opened;

    private byte[] frameBuf;
    private final int[] rowMaxLuma = new int[GRID_ROWS];
    private final int[] curGrid = new int[GRID_SIZE];
    private final int[] prevGrid = new int[GRID_SIZE];
    private final int[] curGridRgb = new int[GRID_SIZE];
    private final int[] hist256 = new int[256];
    private final int[] histPeakRgb256 = new int[256];

    private final float[] curRgbHist = new float[64];
    private final float[] prevRgbHist = new float[64];
    private final float[] anchorRgbHist = new float[64];
    private final float[] curLuma16 = new float[16];
    private final float[] prevLuma16 = new float[16];
    private final float[] anchorLuma16 = new float[16];
    private final int[] blkSumY = new int[BLK_COUNT];
    private final int[] blkSumR = new int[BLK_COUNT];
    private final int[] blkSumG = new int[BLK_COUNT];
    private final int[] blkSumB = new int[BLK_COUNT];
    private final int[] blkCnt = new int[BLK_COUNT];
    private final float[] curBlkY = new float[BLK_COUNT];
    private final float[] prevBlkY = new float[BLK_COUNT];
    private final float[] anchorBlkY = new float[BLK_COUNT];
    private final float[] curBlkR = new float[BLK_COUNT];
    private final float[] prevBlkR = new float[BLK_COUNT];
    private final float[] curBlkG = new float[BLK_COUNT];
    private final float[] prevBlkG = new float[BLK_COUNT];
    private final float[] curBlkB = new float[BLK_COUNT];
    private final float[] prevBlkB = new float[BLK_COUNT];
    private final boolean[] curBlkActive = new boolean[BLK_COUNT];
    private final double[] cutScoreRing = new double[CUT_HIST_WIN];
    private final double[] cutScoreSort = new double[CUT_HIST_WIN];
    private int cutScoreCount = 0;
    private int cutScorePos = 0;
    private boolean hasAnchor = false;
    private boolean hasPrevGrid;
    private int stableLetterboxRows;
    private int letterboxCandidateRows;
    private int letterboxCandidateCount;

    private String lastError = "";

    public VssLumaCapture(Context context, int capturePoint) {
        this.appContext = context.getApplicationContext();
        this.capturePoint = capturePoint;
    }

    public String getLastError() { return lastError; }
    public boolean isOpen() { return opened && vssInstance != null; }

    public String getBackendLabel() {
        return "VSS(" + (capturePoint == ConfigStore.CAPTURE_POINT_MON_OUT ? "MON_OUT" : "MAIN") + ")";
    }

    public synchronized void latchSceneAnchor() {
        if (!hasPrevGrid) return;
        System.arraycopy(prevRgbHist, 0, anchorRgbHist, 0, 64);
        System.arraycopy(prevLuma16, 0, anchorLuma16, 0, 16);
        System.arraycopy(prevBlkY, 0, anchorBlkY, 0, BLK_COUNT);
        hasAnchor = true;
    }

    public synchronized void clearSceneAnchor() {
        hasAnchor = false;
    }

    public synchronized void open() throws IOException {
        if (opened) return;
        lastError = "";
        try {
            File nativeDir = stageNativeLibs(appContext);
            ClassLoader cl = getOrCreateClassLoader(appContext, nativeDir);
            Class<?> vssClass = Class.forName("com.mediatek.VSSCapture.VSSCapture", true, cl);
            Object inst = vssClass.getConstructor().newInstance();
            Method initMethod = vssClass.getMethod("initMtvSS");
            Method discMethod = vssClass.getMethod("disConnectEx", int.class);
            vssInstance = inst;
            mDisconnectEx = discMethod;

            int initRet = ((Number) initMethod.invoke(inst)).intValue();
            if (initRet != 0) {
                Log.w(TAG, "initMtvSS returned " + initRet + "; running HAL stale-slot cleanup");
                try { discMethod.invoke(inst, capturePoint); } catch (Throwable ignored) {}
                clearStaleVssHalSlots(cl);
                try { Thread.sleep(300); } catch (InterruptedException ignored) {}
                initRet = ((Number) initMethod.invoke(inst)).intValue();
                if (initRet != 0) {
                    throw new IOException("initMtvSS returned " + initRet);
                }
            }

            invokeIntChecked(inst, "connectEx", new Class<?>[]{int.class}, new Object[]{capturePoint});
            try {
                vssClass.getMethod("regVssFrameCbHandler").invoke(inst);
            } catch (Throwable t) {
                Log.w(TAG, "regVssFrameCbHandler skipped: " + t.getMessage());
            }
            invokeIntChecked(inst, "setDumpFormat", new Class<?>[]{int.class}, new Object[]{0});
            invokeIntChecked(inst, "setCrop",
                    new Class<?>[]{int.class, int.class, int.class, int.class},
                    new Object[]{0, 0, 3840, 2160});
            invokeIntChecked(inst, "setMonOutOutputWindow",
                    new Class<?>[]{int.class, int.class},
                    new Object[]{FRAME_W, FRAME_H});

            mSetTrigger = vssClass.getMethod("setTrigger");
            mGetFrameBuffer = vssClass.getMethod("getframeBuffer", byte[].class);
            opened = true;
            hasPrevGrid = false;
            hasAnchor = false;
            cutScoreCount = 0;
            cutScorePos = 0;
            Log.i(TAG, "Opened " + getBackendLabel() + " via " + sLoadedJarPath);
        } catch (Throwable t) {
            lastError = describeThrowable(t);
            closeQuietly();
            throw new IOException("VSSCapture open failed: " + lastError, t);
        }
    }

    public synchronized boolean capture(
            FrameMetrics out,
            boolean letterboxDetect,
            int subtitleMaskPct,
            boolean runFftbScan,
            int blackThreshold,
            int pixelLimit,
            int wakeThreshold
    ) {
        return capture(out, letterboxDetect, subtitleMaskPct, runFftbScan,
                blackThreshold, pixelLimit, wakeThreshold, 0);
    }

    public synchronized boolean capture(
            FrameMetrics out,
            boolean letterboxDetect,
            int subtitleMaskPct,
            boolean runFftbScan,
            int blackThreshold,
            int pixelLimit,
            int wakeThreshold,
            int excludeTopPx
    ) {
        return capture(out, letterboxDetect, subtitleMaskPct, runFftbScan,
                blackThreshold, pixelLimit, wakeThreshold, excludeTopPx, false, 170);
    }

    public synchronized boolean capture(
            FrameMetrics out,
            boolean letterboxDetect,
            int subtitleMaskPct,
            boolean runFftbScan,
            int blackThreshold,
            int pixelLimit,
            int wakeThreshold,
            int excludeTopPx,
            boolean isHdr,
            int measuredPeakNits
    ) {
        if (!opened || vssInstance == null) {
            out.reset();
            return false;
        }
        if (frameBuf == null) {
            frameBuf = new byte[FRAME_BYTES];
        }

        long t0 = SystemClock.elapsedRealtimeNanos();
        frameBuf[3] = SENTINEL_ALPHA;
        try {
            int trigRet = ((Number) mSetTrigger.invoke(vssInstance)).intValue();
            if (trigRet != 0) {
                lastError = "setTrigger returned " + trigRet;
                out.reset();
                return false;
            }
            int readRet = ((Number) mGetFrameBuffer.invoke(vssInstance, (Object) frameBuf)).intValue();
            if (readRet != 0) {
                lastError = "getframeBuffer returned " + readRet;
                out.reset();
                return false;
            }
            if (frameBuf[3] == SENTINEL_ALPHA) {
                lastError = "Buffer unchanged (sentinel intact)";
                out.reset();
                return false;
            }
        } catch (Throwable t) {
            lastError = describeThrowable(t);
            out.reset();
            return false;
        }

        long t1 = SystemClock.elapsedRealtimeNanos();
        analyzeFrame(frameBuf, out, letterboxDetect, subtitleMaskPct,
                runFftbScan, blackThreshold, pixelLimit, wakeThreshold,
                excludeTopPx, isHdr, measuredPeakNits);
        long t2 = SystemClock.elapsedRealtimeNanos();

        out.valid = true;
        out.pixelExact = true;
        out.backendName = getBackendLabel();
        out.timestampMs = SystemClock.elapsedRealtime();
        out.captureMs = (t1 - t0) / 1_000_000f;
        out.analyzeMs = (t2 - t1) / 1_000_000f;
        return true;
    }

    private void analyzeFrame(
            byte[] buf,
            FrameMetrics out,
            boolean letterboxDetect,
            int subtitleMaskPct,
            boolean runFftbScan,
            int blackThreshold,
            int pixelLimit,
            int wakeThreshold,
            int excludeTopPx,
            boolean isHdr,
            int measuredPeakNits
    ) {
        int topSkipPx = Math.max(0, Math.min(120, excludeTopPx));
        int topSkipGridRows = (topSkipPx + 14) / 15;
        int gridMaxRgb = 0;

        for (int row = 0; row < GRID_ROWS; row++) {
            int y = row * 15 + 7;
            int rowBase = y * FRAME_W;
            int rMax = 0;
            int gridRowBase = row * GRID_COLS;
            boolean inExcludedHud = row < topSkipGridRows;
            for (int col = 0; col < GRID_COLS; col++) {
                int x = col * 15 + 7;
                int off = (rowBase + x) << 2;
                int r = buf[off] & 0xFF;
                int g = buf[off + 1] & 0xFF;
                int b = buf[off + 2] & 0xFF;
                int luma = (54 * r + 183 * g + 19 * b) >> 8;
                int gIdx = gridRowBase + col;
                curGrid[gIdx] = luma;
                curGridRgb[gIdx] = (r << 16) | (g << 8) | b;
                if (!inExcludedHud) {
                    if (luma > rMax) rMax = luma;
                    int pxMax = r > g ? (r > b ? r : b) : (g > b ? g : b);
                    if (pxMax > gridMaxRgb) gridMaxRgb = pxMax;
                }
            }
            rowMaxLuma[row] = rMax;
        }

        int topCrop = topSkipGridRows;
        int bottomCrop = 0;
        if (letterboxDetect) {
            int maxBarRows = 13;
            int detected = 0;
            for (int i = topSkipGridRows; i < maxBarRows; i++) {
                if (rowMaxLuma[i] <= 18 && rowMaxLuma[GRID_ROWS - 1 - i] <= 18) {
                    detected = i + 1;
                } else {
                    break;
                }
            }
            if (gridMaxRgb > 28) {
                if (detected == letterboxCandidateRows) {
                    if (letterboxCandidateCount < 8) letterboxCandidateCount++;
                    if (letterboxCandidateCount >= 5) {
                        stableLetterboxRows = detected;
                    }
                } else {
                    letterboxCandidateRows = detected;
                    letterboxCandidateCount = 1;
                }
            }
            topCrop = Math.max(topSkipGridRows, stableLetterboxRows);
            bottomCrop = stableLetterboxRows;
        } else {
            stableLetterboxRows = 0;
        }

        int subRows = (GRID_ROWS * subtitleMaskPct) / 100;
        int eblStartRow = topCrop;
        int eblEndRow = Math.max(eblStartRow + 4, GRID_ROWS - Math.max(bottomCrop, subRows));

        Arrays.fill(hist256, 0);
        Arrays.fill(histPeakRgb256, 0);
        Arrays.fill(curRgbHist, 0f);
        Arrays.fill(curLuma16, 0f);
        Arrays.fill(blkSumY, 0);
        Arrays.fill(blkSumR, 0);
        Arrays.fill(blkSumG, 0);
        Arrays.fill(blkSumB, 0);
        Arrays.fill(blkCnt, 0);
        long lumaSum = 0;
        long diffSum = 0;
        int darkCount = 0;
        int nearBlackDetailCount = 0;
        int highlightCount = 0;
        int sampleCount = 0;

        for (int row = eblStartRow; row < eblEndRow; row++) {
            int base = row * GRID_COLS;
            int bRow = (row >> 3) * BLK_COLS;
            for (int col = 0; col < GRID_COLS; col++) {
                int idx = base + col;
                int y = curGrid[idx];
                int rgb = curGridRgb[idx];
                int r = (rgb >> 16) & 0xFF;
                int g = (rgb >> 8) & 0xFF;
                int b = rgb & 0xFF;
                lumaSum += y;
                hist256[y]++;
                int pxMax = r > g ? (r > b ? r : b) : (g > b ? g : b);
                histPeakRgb256[pxMax]++;
                curRgbHist[(LUT_RGB_Q4[r] << 4) | (LUT_RGB_Q4[g] << 2) | LUT_RGB_Q4[b]] += 1f;
                curLuma16[LUT_LUMA_Q16[y]] += 1f;
                int bIdx = bRow + (col >> 3);
                blkSumY[bIdx] += y;
                blkSumR[bIdx] += r;
                blkSumG[bIdx] += g;
                blkSumB[bIdx] += b;
                blkCnt[bIdx]++;
                if (y <= 32) darkCount++;
                if (y >= 18 && y <= 56) nearBlackDetailCount++;
                if (y >= 192) highlightCount++;
                if (hasPrevGrid) {
                    int d = y - prevGrid[idx];
                    diffSum += (d < 0 ? -d : d);
                }
                sampleCount++;
            }
        }

        boolean hadPrev = hasPrevGrid;
        if (sampleCount > 0) {
            float invN = 1f / sampleCount;
            for (int i = 0; i < 64; i++) curRgbHist[i] *= invN;
            for (int i = 0; i < 16; i++) curLuma16[i] *= invN;
            for (int bIdx = 0; bIdx < BLK_COUNT; bIdx++) {
                int c = blkCnt[bIdx];
                if (c >= 16) {
                    float invC = 1f / c;
                    curBlkY[bIdx] = blkSumY[bIdx] * invC;
                    curBlkR[bIdx] = blkSumR[bIdx] * invC;
                    curBlkG[bIdx] = blkSumG[bIdx] * invC;
                    curBlkB[bIdx] = blkSumB[bIdx] * invC;
                    curBlkActive[bIdx] = true;
                } else {
                    curBlkY[bIdx] = 0f;
                    curBlkR[bIdx] = 0f;
                    curBlkG[bIdx] = 0f;
                    curBlkB[bIdx] = 0f;
                    curBlkActive[bIdx] = false;
                }
            }

            if (hadPrev) {
                double colorHistDist = computeHistDistance(curRgbHist, prevRgbHist, curLuma16, prevLuma16);
                double spatialDist = computeSpatialCorrDist(curBlkY, prevBlkY, curBlkActive);
                double changedBlkFrac = computeChangedBlockFrac(
                        curBlkR, curBlkG, curBlkB, prevBlkR, prevBlkG, prevBlkB, curBlkActive);
                double combined = Math.min(1.0, Math.max(0.0,
                        0.45 * spatialDist + 0.35 * colorHistDist + 0.20 * changedBlkFrac));
                double baseMedian = (cutScoreCount >= 3) ? computeCutScoreMedian() : 0.05;
                double ratio = combined / Math.max(0.035, baseMedian);
                boolean isHardCut = (combined >= 0.28 && ratio >= 2.6 && spatialDist >= 0.24)
                        || (combined >= 0.48 && spatialDist >= 0.36);

                out.cutColorHistDist = colorHistDist;
                out.cutSpatialDist = spatialDist;
                out.cutChangedBlockFrac = changedBlkFrac;
                out.cutCombinedScore = combined;
                out.cutAdaptiveRatio = ratio;
                out.shotCutDetected = isHardCut;

                double ringVal = isHardCut ? Math.min(combined, Math.max(baseMedian * 1.5, 0.12)) : combined;
                cutScoreRing[cutScorePos] = ringVal;
                cutScorePos = (cutScorePos + 1) % CUT_HIST_WIN;
                if (cutScoreCount < CUT_HIST_WIN) cutScoreCount++;

                if (hasAnchor) {
                    double aColor = computeHistDistance(curRgbHist, anchorRgbHist, curLuma16, anchorLuma16);
                    double aSpatial = computeSpatialCorrDist(curBlkY, anchorBlkY, curBlkActive);
                    out.anchorDissolveScore = Math.min(1.0, Math.max(0.0, 0.50 * aSpatial + 0.50 * aColor));
                } else {
                    out.anchorDissolveScore = 0.0;
                }
            } else {
                out.cutColorHistDist = 0.0;
                out.cutSpatialDist = 0.0;
                out.cutChangedBlockFrac = 0.0;
                out.cutCombinedScore = 0.0;
                out.cutAdaptiveRatio = 0.0;
                out.anchorDissolveScore = 0.0;
                out.shotCutDetected = false;
            }

            System.arraycopy(curRgbHist, 0, prevRgbHist, 0, 64);
            System.arraycopy(curLuma16, 0, prevLuma16, 0, 16);
            System.arraycopy(curBlkY, 0, prevBlkY, 0, BLK_COUNT);
            System.arraycopy(curBlkR, 0, prevBlkR, 0, BLK_COUNT);
            System.arraycopy(curBlkG, 0, prevBlkG, 0, BLK_COUNT);
            System.arraycopy(curBlkB, 0, prevBlkB, 0, BLK_COUNT);
            if (!hasAnchor) {
                System.arraycopy(curRgbHist, 0, anchorRgbHist, 0, 64);
                System.arraycopy(curLuma16, 0, anchorLuma16, 0, 16);
                System.arraycopy(curBlkY, 0, anchorBlkY, 0, BLK_COUNT);
                hasAnchor = true;
            }
        }

        System.arraycopy(curGrid, 0, prevGrid, 0, GRID_SIZE);
        hasPrevGrid = true;

        if (sampleCount > 0) {
            out.meanLumaPct = (lumaSum * 100.0) / (sampleCount * 255.0);
            out.darkFraction = (double) darkCount / sampleCount;
            out.nearBlackDetailFrac = (double) nearBlackDetailCount / sampleCount;
            out.highlightFraction = (double) highlightCount / sampleCount;
            out.sceneDiffPct = hadPrev ? (diffSum * 100.0) / (sampleCount * 255.0) : 0.0;

            int t10 = Math.max(1, (int) (sampleCount * 0.10));
            int t50 = Math.max(1, (int) (sampleCount * 0.50));
            int t75 = Math.max(1, (int) (sampleCount * 0.75));
            int t90 = Math.max(1, (int) (sampleCount * 0.90));
            int t95 = Math.max(1, (int) (sampleCount * 0.95));
            int t99 = Math.max(1, (int) (sampleCount * 0.99));
            int t995 = Math.max(1, (int) (sampleCount * 0.995));
            int accum = 0;
            double linSum = 0.0;
            double lstarSum = 0.0;
            double peakNits = Math.max(50.0, (double) measuredPeakNits);
            int p10 = -1, p50 = -1, p75 = -1, p90 = -1, p95 = -1, p99 = -1, p995 = -1;
            for (int i = 0; i < 256; i++) {
                int c = hist256[i];
                if (c == 0) continue;
                double linPct = isHdr
                        ? Math.min(100.0, (LUT_LINEAR_PQ_NITS[i] / peakNits) * 100.0)
                        : LUT_LINEAR_PCT[i];
                linSum += c * linPct;
                lstarSum += c * LUT_CIE_LSTAR[i];
                accum += c;
                if (p10 < 0 && accum >= t10) p10 = i;
                if (p50 < 0 && accum >= t50) p50 = i;
                if (p75 < 0 && accum >= t75) p75 = i;
                if (p90 < 0 && accum >= t90) p90 = i;
                if (p95 < 0 && accum >= t95) p95 = i;
                if (p99 < 0 && accum >= t99) p99 = i;
                if (p995 < 0 && accum >= t995) p995 = i;
            }
            if (p10 < 0) p10 = 0;
            if (p50 < 0) p50 = p10;
            if (p75 < 0) p75 = p50;
            if (p90 < 0) p90 = p75;
            if (p95 < 0) p95 = p90;
            if (p99 < 0) p99 = p95;
            if (p995 < 0) p995 = p99;

            int peakAccum = 0;
            int p95Peak = -1, p995Peak = -1;
            for (int i = 0; i < 256; i++) {
                int c = histPeakRgb256[i];
                if (c == 0) continue;
                peakAccum += c;
                if (p95Peak < 0 && peakAccum >= t95) p95Peak = i;
                if (p995Peak < 0 && peakAccum >= t995) p995Peak = i;
            }
            if (p95Peak < 0) p95Peak = p95;
            if (p995Peak < 0) p995Peak = p995;

            for (int bIdx = 0; bIdx < FrameMetrics.HIST_BINS; bIdx++) {
                int i0 = bIdx << 2;
                int ySum = hist256[i0] + hist256[i0 + 1] + hist256[i0 + 2] + hist256[i0 + 3];
                int pSum = histPeakRgb256[i0] + histPeakRgb256[i0 + 1]
                        + histPeakRgb256[i0 + 2] + histPeakRgb256[i0 + 3];
                out.lumaHist64[bIdx] = (int) Math.round((ySum * 1000.0) / sampleCount);
                out.peakRgbHist64[bIdx] = (int) Math.round((pSum * 1000.0) / sampleCount);
            }

            out.linearAplPct = linSum / sampleCount;
            out.meanCieLStar = lstarSum / sampleCount;
            out.p10LumaPct = (p10 * 100.0) / 255.0;
            out.medianLumaPct = (p50 * 100.0) / 255.0;
            out.p75LumaPct = (p75 * 100.0) / 255.0;
            out.p90LumaPct = (p90 * 100.0) / 255.0;
            out.p95LumaPct = (p95 * 100.0) / 255.0;
            out.p99LumaPct = (p99 * 100.0) / 255.0;
            out.p995LumaPct = (p995 * 100.0) / 255.0;
            out.p95PeakRgbPct = (p95Peak * 100.0) / 255.0;
            out.p995PeakRgbPct = (p995Peak * 100.0) / 255.0;

            double dynSpan = Math.max(0.0, Math.min(1.0, (out.p99LumaPct - out.p10LumaPct) / 100.0));
            out.bimodalScore = dynSpan * out.darkFraction;
        } else {
            out.reset();
        }
        out.letterboxTopRows = topCrop;
        out.letterboxBottomRows = bottomCrop;

        int hardWake = wakeThreshold + 16;
        if (!runFftbScan) {
            out.maxRgb = gridMaxRgb;
            out.pixelsAboveThreshold = gridMaxRgb > blackThreshold ? (pixelLimit + 1) : 0;
            out.fastVetoTriggered = gridMaxRgb > hardWake;
            return;
        }

        if (gridMaxRgb > hardWake) {
            out.maxRgb = gridMaxRgb;
            out.pixelsAboveThreshold = pixelLimit + 1;
            out.fastVetoTriggered = true;
            return;
        }

        int maxRgb = gridMaxRgb;
        int above = 0;
        int softWakeCount = 0;
        boolean veto = false;
        final int startByte = topSkipPx * FRAME_W * 4;
        final int len = buf.length;
        for (int i = startByte; i < len; i += 4) {
            int r = buf[i] & 0xFF;
            int g = buf[i + 1] & 0xFF;
            int b = buf[i + 2] & 0xFF;
            int px = r > g ? (r > b ? r : b) : (g > b ? g : b);
            if (px > maxRgb) maxRgb = px;
            if (px > hardWake) {
                veto = true;
                above = Math.max(above + 1, pixelLimit + 1);
                break;
            }
            if (px > wakeThreshold) {
                softWakeCount++;
                if (softWakeCount > MAX_SOFT_WAKE_NOISE_PIXELS) {
                    veto = true;
                    above = Math.max(above + 1, pixelLimit + 1);
                    break;
                }
            }
            if (px > blackThreshold) {
                above++;
                if (above > pixelLimit) {
                    break;
                }
            }
        }
        out.maxRgb = maxRgb;
        out.pixelsAboveThreshold = above;
        out.fastVetoTriggered = veto;
    }

    @Override
    public synchronized void close() {
        closeQuietly();
    }

    public synchronized void closeQuietly() {
        Object inst = vssInstance;
        Method disc = mDisconnectEx;
        vssInstance = null;
        mSetTrigger = null;
        mGetFrameBuffer = null;
        mDisconnectEx = null;
        opened = false;
        if (inst != null && disc != null) {
            try { disc.invoke(inst, capturePoint); } catch (Throwable ignored) {}
        }
    }

    private static void clearStaleVssHalSlots(ClassLoader cl) {
        try {
            Class<?> smCls = Class.forName("android.os.ServiceManager");
            Method getSvc = smCls.getMethod("getService", String.class);
            Object binder = getSvc.invoke(null, "vendor.mediatek.tv.mtkvsscapture.IMtkVssCapture/default");
            if (binder == null) return;
            Class<?> stubCls = Class.forName("vendor.mediatek.tv.mtkvsscapture.IMtkVssCapture$Stub", true, cl);
            Class<?> iBinderCls = Class.forName("android.os.IBinder");
            Object svc = stubCls.getMethod("asInterface", iBinderCls).invoke(null, binder);
            if (svc == null) return;
            Method mStop = svc.getClass().getMethod("stopCapture", int.class);
            Method mUnreg = svc.getClass().getMethod("unregisterCallback", int.class);
            Method mClear = svc.getClass().getMethod("clear", int.class);
            for (int slot = 0; slot < 8; slot++) {
                try { mStop.invoke(svc, slot); } catch (Throwable ignored) {}
                try { mUnreg.invoke(svc, slot); } catch (Throwable ignored) {}
                try { mClear.invoke(svc, slot); } catch (Throwable ignored) {}
            }
            Log.i(TAG, "Cleared stale IMtkVssCapture HAL slots (0..7)");
        } catch (Throwable t) {
            Log.w(TAG, "Stale HAL slot cleanup skipped: " + t.getMessage());
        }
    }

    private static void invokeIntChecked(Object target, String name, Class<?>[] types, Object[] args)
            throws Exception {
        Method m = target.getClass().getMethod(name, types);
        Object res = m.invoke(target, args);
        int code = (res instanceof Number) ? ((Number) res).intValue() : -1;
        if (code != 0) {
            throw new IOException(name + " returned error code " + code);
        }
    }

    private static synchronized ClassLoader getOrCreateClassLoader(Context ctx, File nativeDir)
            throws IOException {
        if (sVssClassLoader != null) return sVssClassLoader;
        String foundJar = null;
        for (String p : CANDIDATE_JARS) {
            File f = new File(p);
            if (f.isFile() && f.canRead()) {
                foundJar = p;
                break;
            }
        }
        if (foundJar == null) {
            throw new IOException("com.mediatek.VSSCapture.jar not found in /vendor/framework");
        }
        sLoadedJarPath = foundJar;
        sVssClassLoader = new PathClassLoader(foundJar, nativeDir.getAbsolutePath(), ctx.getClassLoader());
        return sVssClassLoader;
    }

    private static File stageNativeLibs(Context ctx) throws IOException {
        boolean is64 = Process.is64Bit();
        String dirName = "vss-native-" + Integer.toHexString(Build.FINGERPRINT.hashCode())
                + (is64 ? "-64" : "-32");
        File dir = new File(ctx.getCodeCacheDir(), dirName);
        if (!dir.isDirectory() && !dir.mkdirs()) {
            throw new IOException("Cannot create codeCache dir: " + dir);
        }
        boolean foundPrimary = false;
        byte[] copyBuf = new byte[65536];
        for (String path64 : NATIVE_LIBS_64) {
            String srcPath = is64 ? path64 : path64.replace("/lib64/", "/lib/");
            File src = new File(srcPath);
            if (!src.isFile() || !src.canRead()) continue;
            if (src.getName().equals("libvsscapture.so")) foundPrimary = true;
            File dst = new File(dir, src.getName());
            if (dst.isFile() && dst.length() == src.length()) continue;
            File tmp = new File(dir, src.getName() + ".tmp");
            try (FileInputStream fis = new FileInputStream(src);
                 FileOutputStream fos = new FileOutputStream(tmp)) {
                int n;
                while ((n = fis.read(copyBuf)) != -1) fos.write(copyBuf, 0, n);
            }
            tmp.setReadOnly();
            if (dst.exists()) dst.delete();
            if (!tmp.renameTo(dst)) throw new IOException("Failed to stage " + src.getName());
        }
        if (!foundPrimary) {
            throw new IOException("libvsscapture.so missing or unreadable");
        }
        return dir;
    }

    private static double computeHistDistance(
            float[] rgbA, float[] rgbB, float[] lumaA, float[] lumaB) {
        double rgbDiff = 0.0;
        for (int i = 0; i < 64; i++) {
            float d = rgbA[i] - rgbB[i];
            rgbDiff += (d < 0f ? -d : d);
        }
        double lumaDiff = 0.0;
        for (int i = 0; i < 16; i++) {
            float d = lumaA[i] - lumaB[i];
            lumaDiff += (d < 0f ? -d : d);
        }
        double combined = 0.60 * (0.5 * rgbDiff) + 0.40 * (0.5 * lumaDiff);
        return combined < 0.0 ? 0.0 : (combined > 1.0 ? 1.0 : combined);
    }

    private static double computeSpatialCorrDist(float[] a, float[] b, boolean[] active) {
        int n = 0;
        double sumA = 0.0, sumB = 0.0;
        for (int i = 0; i < BLK_COUNT; i++) {
            if (!active[i]) continue;
            sumA += a[i];
            sumB += b[i];
            n++;
        }
        if (n < 4) return 0.0;
        double meanA = sumA / n;
        double meanB = sumB / n;
        double num = 0.0, varA = 0.0, varB = 0.0;
        for (int i = 0; i < BLK_COUNT; i++) {
            if (!active[i]) continue;
            double da = a[i] - meanA;
            double db = b[i] - meanB;
            num += da * db;
            varA += da * da;
            varB += db * db;
        }
        double stdA = Math.sqrt(varA / n);
        double stdB = Math.sqrt(varB / n);
        if (stdA < 2.2 && stdB < 2.2) {
            double meanJump = Math.abs(meanA - meanB) / 48.0;
            return meanJump > 1.0 ? 1.0 : meanJump;
        }
        if (stdA < 2.2 || stdB < 2.2) {
            double contrastJump = Math.abs(stdA - stdB) / 20.0;
            return contrastJump > 1.0 ? 1.0 : contrastJump;
        }
        double corr = num / (Math.sqrt(varA * varB) + 1e-6);
        if (corr > 1.0) corr = 1.0;
        if (corr < -1.0) corr = -1.0;
        double dist = (1.0 - corr) * 0.72;
        return dist < 0.0 ? 0.0 : (dist > 1.0 ? 1.0 : dist);
    }

    private static double computeChangedBlockFrac(
            float[] rA, float[] gA, float[] bA,
            float[] rB, float[] gB, float[] bB,
            boolean[] active) {
        int n = 0, changed = 0;
        for (int i = 0; i < BLK_COUNT; i++) {
            if (!active[i]) continue;
            n++;
            float dr = Math.abs(rA[i] - rB[i]);
            float dg = Math.abs(gA[i] - gB[i]);
            float db = Math.abs(bA[i] - bB[i]);
            float sum = dr + dg + db;
            float base = Math.max(24f, (rA[i] + gA[i] + bA[i] + rB[i] + gB[i] + bB[i]) * 0.14f);
            if (sum >= base) changed++;
        }
        return n > 0 ? ((double) changed / n) : 0.0;
    }

    private double computeCutScoreMedian() {
        int n = cutScoreCount;
        if (n <= 0) return 0.05;
        System.arraycopy(cutScoreRing, 0, cutScoreSort, 0, n);
        Arrays.sort(cutScoreSort, 0, n);
        return cutScoreSort[n / 2];
    }

    private static String describeThrowable(Throwable t) {
        Throwable root = t;
        while (root.getCause() != null && root.getCause() != root) root = root.getCause();
        String msg = root.getMessage();
        return root.getClass().getSimpleName() + (msg != null ? (": " + msg) : "");
    }
}
