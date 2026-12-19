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
    private static final int[] SENTINEL_OFFSETS = {
            3,
            (FRAME_W / 2) * 4 + 3,
            ((FRAME_H / 2) * FRAME_W) * 4 + 3,
            FRAME_BYTES - 1
    };
    private static final byte[] SENTINEL_BYTES = { 0x5A, (byte) 0xA5, 0x3C, (byte) 0xC3 };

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

    // Staged vendor JNI + VNDK runtime dependencies.
    // On Android 14 MT5877, libhidlbase.so -> libvndksupport.so -> libdl_android.so -> ld-android.so,
    // and neither libdl_android.so nor ld-android.so is in /system/etc/public.libraries.txt, so both
    // must be staged in the PathClassLoader namespace for dlopen("libvsscapture.so") to succeed.
    private static final String[] NATIVE_LIB_NAMES = {
            "libvsscapture.so",
            "vendor.mediatek.tv.mtkvsscapture-V1-ndk.so",
            "libmtkdmabuffer.so",
            "libcutils.so",
            "libbase.so",
            "libutils.so",
            "libdmabufheap.so",
            "libhidlbase.so",
            "libc++.so",
            "libvndksupport.so",
            "android.hardware.common-V2-ndk.so",
            "libdl_android.so",
            "ld-android.so"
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
    private final int[] wfCounts = new int[FrameMetrics.WF_COLS * FrameMetrics.WF_BINS];
    private final int[] wfColMaxRgb = new int[FrameMetrics.WF_COLS];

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
    private int fftbScanParity = 0;
    private boolean hasAnchor = false;
    private boolean hasPrevGrid;
    private int stableLetterboxRows;
    private int letterboxCandidateRows;
    private int letterboxCandidateCount;

    private String lastError = "";

    VssLumaCapture() {
        this.appContext = null;
        this.capturePoint = ConfigStore.CAPTURE_POINT_MON_OUT;
    }

    public VssLumaCapture(Context context, int capturePoint) {
        this.appContext = context.getApplicationContext();
        this.capturePoint = capturePoint;
    }

    public String getLastError() { return lastError; }
    public boolean isOpen() { return opened && vssInstance != null; }
    public boolean isPreLutPoint() { return capturePoint == ConfigStore.CAPTURE_POINT_MON_OUT; }

    public String getBackendLabel() {
        return "VSS(" + (isPreLutPoint() ? "MON_OUT" : "MAIN") + ")";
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
                Log.w(TAG, "initMtvSS returned " + initRet + "; cleaning own capture slot " + capturePoint);
                try { discMethod.invoke(inst, capturePoint); } catch (Throwable ignored) {}
                clearOwnVssHalSlot(cl, capturePoint);
                try {
                    Thread.sleep(300);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new IOException("VSSCapture open interrupted", ie);
                }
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
        return capture(out, letterboxDetect, subtitleMaskPct, runFftbScan,
                blackThreshold, pixelLimit, wakeThreshold, excludeTopPx, isHdr, measuredPeakNits, null);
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
            int measuredPeakNits,
            int[] postLutInverse256
    ) {
        if (!opened || vssInstance == null) {
            out.reset();
            return false;
        }
        if (frameBuf == null) {
            frameBuf = new byte[FRAME_BYTES];
        }

        long t0 = SystemClock.elapsedRealtimeNanos();
        for (int s = 0; s < SENTINEL_OFFSETS.length; s++) {
            frameBuf[SENTINEL_OFFSETS[s]] = SENTINEL_BYTES[s];
        }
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
            boolean allSentinelsIntact = true;
            for (int s = 0; s < SENTINEL_OFFSETS.length; s++) {
                if (frameBuf[SENTINEL_OFFSETS[s]] != SENTINEL_BYTES[s]) {
                    allSentinelsIntact = false;
                    break;
                }
            }
            if (allSentinelsIntact) {
                lastError = "Buffer unchanged (4-point sentinel intact)";
                out.reset();
                return false;
            }
        } catch (Throwable t) {
            lastError = describeThrowable(t);
            out.reset();
            return false;
        }

        long t1 = SystemClock.elapsedRealtimeNanos();
        int[] invLut = (!isPreLutPoint() && postLutInverse256 != null && postLutInverse256.length >= 256)
                ? postLutInverse256 : null;
        analyzeFrame(frameBuf, out, letterboxDetect, subtitleMaskPct,
                runFftbScan, blackThreshold, pixelLimit, wakeThreshold,
                excludeTopPx, isHdr, measuredPeakNits, invLut);
        long t2 = SystemClock.elapsedRealtimeNanos();

        out.valid = true;
        out.pixelExact = true;
        out.preLutCapture = isPreLutPoint();
        out.backendName = getBackendLabel();
        out.timestampMs = SystemClock.elapsedRealtime();
        out.captureMs = (t1 - t0) / 1_000_000f;
        out.analyzeMs = (t2 - t1) / 1_000_000f;
        return true;
    }

    /** Package-private test hook to analyze synthetic 1920x1080 RGBA buffers without native HAL. */
    synchronized void analyzeFrameForTest(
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
        if (buf == null || buf.length < FRAME_BYTES) {
            throw new IllegalArgumentException("Expected 1920x1080 RGBA buffer");
        }
        analyzeFrame(buf, out, letterboxDetect, subtitleMaskPct, runFftbScan,
                blackThreshold, pixelLimit, wakeThreshold, excludeTopPx, isHdr, measuredPeakNits, null);
        out.valid = true;
        out.pixelExact = true;
        out.preLutCapture = true;
        out.backendName = "TEST";
    }

    /** Package-private test hook for post-LUT capture with inverse-LUT compensation. */
    synchronized void analyzePostLutFrameForTest(
            byte[] buf,
            FrameMetrics out,
            int[] invLut256,
            boolean isHdr,
            int measuredPeakNits
    ) {
        if (buf == null || buf.length < FRAME_BYTES) {
            throw new IllegalArgumentException("Expected 1920x1080 RGBA buffer");
        }
        analyzeFrame(buf, out, true, 14, true, 16, 2000, 26, 0, isHdr, measuredPeakNits, invLut256);
        out.valid = true;
        out.pixelExact = true;
        out.preLutCapture = false;
        out.backendName = "TEST_MAIN";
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
            int measuredPeakNits,
            int[] invLut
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
                if (invLut != null) {
                    r = invLut[r];
                    g = invLut[g];
                    b = invLut[b];
                }
                // BT.2020 luma coefficients for HDR10 (0.2627, 0.6780, 0.0593); BT.709 for SDR
                int luma = isHdr
                        ? ((67 * r + 174 * g + 15 * b) >> 8)
                        : ((54 * r + 183 * g + 19 * b) >> 8);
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
            // Start from i = 0 so symmetric bottom rows are always verified even when top HUD skips rows.
            for (int i = 0; i < maxBarRows; i++) {
                boolean topBlack = (i < topSkipGridRows) || (rowMaxLuma[i] <= 18);
                boolean botBlack = rowMaxLuma[GRID_ROWS - 1 - i] <= 18;
                if (topBlack && botBlack) {
                    detected = i + 1;
                } else {
                    break;
                }
            }
            // Allow releasing bars even on dark 16:9 frames; require active brightness to latch deeper bars.
            boolean releasing = detected < stableLetterboxRows;
            if (releasing || gridMaxRgb > 28) {
                if (detected == letterboxCandidateRows) {
                    if (letterboxCandidateCount < 8) letterboxCandidateCount++;
                    int requiredFrames = releasing ? 3 : 5;
                    if (letterboxCandidateCount >= requiredFrames) {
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
        // On 16:9 full-frame content with broad lit imagery (>22% of bottom band > luma 48, vs <12% for
        // sparse subtitle text), unmask the bottom band so bright ground/horizons are not clipped.
        if (bottomCrop == 0 && subRows > 0 && eblEndRow < GRID_ROWS) {
            int bandRows = GRID_ROWS - eblEndRow;
            int bandTotal = bandRows * GRID_COLS;
            int bandLit = 0;
            for (int row = eblEndRow; row < GRID_ROWS; row++) {
                int base = row * GRID_COLS;
                for (int col = 0; col < GRID_COLS; col++) {
                    if (curGrid[base + col] > 48) bandLit++;
                }
            }
            if (bandTotal > 0 && (bandLit * 100) > (bandTotal * 22)) {
                eblEndRow = GRID_ROWS;
            }
        }

        Arrays.fill(hist256, 0);
        Arrays.fill(histPeakRgb256, 0);
        Arrays.fill(wfCounts, 0);
        Arrays.fill(wfColMaxRgb, 0);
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
                int wfCol = col >> 1;
                wfCounts[(wfCol << 5) | (y >> 3)]++;
                if (pxMax > wfColMaxRgb[wfCol]) wfColMaxRgb[wfCol] = pxMax;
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

            int colSamples = Math.max(1, (eblEndRow - eblStartRow) * 2);
            int wfTotal = FrameMetrics.WF_COLS * FrameMetrics.WF_BINS;
            for (int wIdx = 0; wIdx < wfTotal; wIdx++) {
                int wc = wfCounts[wIdx];
                if (wc == 0) {
                    out.wfDensity[wIdx] = 0;
                } else {
                    int q = (int) Math.ceil(15.0 * Math.sqrt(Math.min(1.0, (wc * 3.0) / colSamples)));
                    out.wfDensity[wIdx] = (byte) Math.max(1, Math.min(15, q));
                }
            }
            System.arraycopy(wfColMaxRgb, 0, out.wfPeakRgb64, 0, FrameMetrics.WF_COLS);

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
            out.maxRgb = ensureSubtitleBandMaxRgb(buf, subRows, gridMaxRgb, invLut);
            out.pixelsAboveThreshold = out.maxRgb > blackThreshold ? (pixelLimit + 1) : 0;
            out.fastVetoTriggered = out.maxRgb > hardWake;
            return;
        }

        if (gridMaxRgb > hardWake) {
            out.maxRgb = ensureSubtitleBandMaxRgb(buf, subRows, gridMaxRgb, invLut);
            out.pixelsAboveThreshold = pixelLimit + 1;
            out.fastVetoTriggered = true;
            return;
        }

        int maxRgb = gridMaxRgb;
        int above = 0;
        int softWakeCount = 0;
        boolean veto = false;
        // 4-phase interleaved 2x2 scan covers 100% of pixels across 4 ticks at 4x lower CPU cost.
        final int phase = (fftbScanParity++) & 3;
        final int xParity = phase & 1;
        final int yParity = (phase >> 1) & 1;
        final int scaledLimit = Math.max(0, pixelLimit / 4);
        final int scaledSoftLimit = Math.max(3, MAX_SOFT_WAKE_NOISE_PIXELS / 4);
        for (int y = topSkipPx + yParity; y < FRAME_H; y += 2) {
            int rowBase = y * FRAME_W;
            for (int x = xParity; x < FRAME_W; x += 2) {
                int i = (rowBase + x) << 2;
                int r = buf[i] & 0xFF;
                int g = buf[i + 1] & 0xFF;
                int b = buf[i + 2] & 0xFF;
                if (invLut != null) {
                    r = invLut[r];
                    g = invLut[g];
                    b = invLut[b];
                }
                int px = r > g ? (r > b ? r : b) : (g > b ? g : b);
                if (px > maxRgb) maxRgb = px;
                if (px > hardWake) {
                    veto = true;
                    above = scaledLimit + 1;
                    break;
                }
                if (px > wakeThreshold) {
                    softWakeCount++;
                    if (softWakeCount > scaledSoftLimit) {
                        veto = true;
                        above = scaledLimit + 1;
                        break;
                    }
                }
                if (px > blackThreshold) {
                    above++;
                    if (above > scaledLimit) {
                        break;
                    }
                }
            }
            if (veto || above > scaledLimit) {
                break;
            }
        }
        // Ensure early FFTB break in upper rows never hides bright bottom subtitles from subtitleOnlyBlack guard.
        out.maxRgb = ensureSubtitleBandMaxRgb(buf, subRows, maxRgb, invLut);
        out.pixelsAboveThreshold = (above <= scaledLimit) ? (above * 4) : (pixelLimit + 1);
        out.fastVetoTriggered = veto || (out.maxRgb > hardWake);
    }

    private static int ensureSubtitleBandMaxRgb(byte[] buf, int subRows, int currentMax, int[] invLut) {
        if (subRows <= 0 || currentMax > 110) return currentMax;
        int startY = Math.max(0, FRAME_H - subRows * 15);
        int max = currentMax;
        for (int y = startY; y < FRAME_H; y += 4) {
            int rowBase = y * FRAME_W;
            for (int x = 160; x < FRAME_W - 160; x += 4) {
                int off = (rowBase + x) << 2;
                int r = buf[off] & 0xFF;
                int g = buf[off + 1] & 0xFF;
                int b = buf[off + 2] & 0xFF;
                if (invLut != null) {
                    r = invLut[r];
                    g = invLut[g];
                    b = invLut[b];
                }
                int px = r > g ? (r > b ? r : b) : (g > b ? g : b);
                if (px > max) {
                    max = px;
                    if (max > 180) return max;
                }
            }
        }
        return max;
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

    private static void clearOwnVssHalSlot(ClassLoader cl, int targetSlot) {
        if (targetSlot < 0 || targetSlot >= 8) return;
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
            try { mStop.invoke(svc, targetSlot); } catch (Throwable ignored) {}
            try { mUnreg.invoke(svc, targetSlot); } catch (Throwable ignored) {}
            try { mClear.invoke(svc, targetSlot); } catch (Throwable ignored) {}
            Log.i(TAG, "Cleared stale IMtkVssCapture HAL slot " + targetSlot);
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
        String libSub = is64 ? "lib64" : "lib";
        String buildId = Build.FINGERPRINT + ":" + Build.TIME;
        String dirName = "vss-native-" + Integer.toHexString(buildId.hashCode())
                + (is64 ? "-64" : "-32");
        File cacheRoot = ctx.getCodeCacheDir();
        File dir = new File(cacheRoot, dirName);
        if (!dir.isDirectory() && !dir.mkdirs()) {
            throw new IOException("Cannot create codeCache dir: " + dir);
        }
        File[] siblings = cacheRoot.listFiles();
        if (siblings != null) {
            for (File sib : siblings) {
                if (sib.isDirectory() && sib.getName().startsWith("vss-native-")
                        && !sib.getName().equals(dirName)) {
                    File[] oldFiles = sib.listFiles();
                    if (oldFiles != null) {
                        for (File of : oldFiles) of.delete();
                    }
                    sib.delete();
                }
            }
        }
        boolean foundPrimary = false;
        byte[] copyBuf = new byte[65536];
        for (String libName : NATIVE_LIB_NAMES) {
            File vendorCand = new File("/vendor/" + libSub + "/" + libName);
            File sysCand = new File("/system/" + libSub + "/" + libName);
            File src = (vendorCand.isFile() && vendorCand.canRead()) ? vendorCand : sysCand;
            if (!src.isFile() || !src.canRead()) continue;
            if ("libvsscapture.so".equals(libName)) foundPrimary = true;
            File dst = new File(dir, libName);
            if (dst.isFile() && dst.length() == src.length()) continue;
            File tmp = new File(dir, libName + ".tmp");
            try (FileInputStream fis = new FileInputStream(src);
                 FileOutputStream fos = new FileOutputStream(tmp)) {
                int n;
                while ((n = fis.read(copyBuf)) != -1) fos.write(copyBuf, 0, n);
            }
            tmp.setReadOnly();
            if (dst.exists()) dst.delete();
            if (!tmp.renameTo(dst)) throw new IOException("Failed to stage " + libName);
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
