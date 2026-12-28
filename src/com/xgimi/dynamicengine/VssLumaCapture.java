package com.xgimi.dynamicengine;

import android.content.Context;
import android.os.Build;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.IOException;
import java.io.PrintStream;
import java.io.RandomAccessFile;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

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

    /**
     * Top-1% CDF geometric elbow detector (madVR-inspired dynamic clipping).
     * Trims tiny (<0.5%) specular spikes back toward the elbow luminance while leaving
     * broad (>0.5%) bright highlights untouched, capped at 4,000 nits.
     */
    static double computeHdrElbowPeakNits(int[] hist256, int sampleCount) {
        if (hist256 == null || hist256.length < 256 || sampleCount <= 0) return 0.0;
        double[] cdf = new double[256];
        double inv = 100.0 / (double) sampleCount;
        long acc = 0L;
        int peakBin = 0;
        double cdfAt75 = 0.0;
        for (int i = 0; i < 256; i++) {
            int c = hist256[i];
            if (c > 0) {
                acc += c;
                peakBin = i;
            }
            cdf[i] = acc * inv;
            if (LUT_LINEAR_PQ_NITS[i] <= 75.0) {
                cdfAt75 = cdf[i];
            }
        }
        double peakNits = LUT_LINEAR_PQ_NITS[peakBin];
        if (peakNits <= 100.0) return peakNits;

        int tailStart = 0;
        for (int i = peakBin; i >= 0; i--) {
            if (cdf[i] <= 99.0 || LUT_LINEAR_PQ_NITS[i] <= 100.0) {
                tailStart = i;
                break;
            }
        }
        double spanCdf = Math.max(1e-6, cdf[peakBin] - cdf[tailStart]);
        double startNits = LUT_LINEAR_PQ_NITS[tailStart];
        double spanNits = Math.max(1.0, peakNits - startNits);

        int bestBin = -1;
        double bestAngle = 180.0;
        for (int b = tailStart + 1; b < peakBin; b++) {
            if (hist256[b] == 0) continue;
            double bNits = LUT_LINEAR_PQ_NITS[b];
            double dx1 = (cdf[b] - cdf[tailStart]) / spanCdf;
            double dy1 = (bNits - startNits) / spanNits;
            double dx2 = (cdf[peakBin] - cdf[b]) / spanCdf;
            double dy2 = (peakNits - bNits) / spanNits;
            if (dy2 * dx1 <= dy1 * dx2) continue;
            double len1 = Math.sqrt(dx1 * dx1 + dy1 * dy1);
            double len2 = Math.sqrt(dx2 * dx2 + dy2 * dy2);
            if (len1 <= 1e-9 || len2 <= 1e-9) continue;
            double cosA = (dx1 * dx2 + dy1 * dy2) / (len1 * len2);
            if (cosA < -1.0) cosA = -1.0;
            if (cosA > 1.0) cosA = 1.0;
            double angleDeg = 180.0 - Math.toDegrees(Math.acos(cosA));
            if (angleDeg < bestAngle) {
                bestAngle = angleDeg;
                bestBin = b;
            }
        }
        double cappedPeak = Math.min(4000.0, peakNits);
        if (bestBin >= 0 && bestAngle < 160.0) {
            double elbowNits = Math.max(100.0, LUT_LINEAR_PQ_NITS[bestBin]);
            double tailPct = Math.max(0.0, 100.0 - cdf[bestBin]);
            double wArea = (0.50 - tailPct) / 0.20;
            if (wArea < 0.0) wArea = 0.0;
            else if (wArea > 1.0) wArea = 1.0;
            double bodyPct = Math.max(0.0, cdf[bestBin] - cdfAt75);
            double wCtx;
            if (tailPct <= 1e-6) {
                wCtx = 1.0;
            } else {
                wCtx = ((bodyPct / tailPct) - 5.0) / 5.0;
                if (wCtx < 0.0) wCtx = 0.0;
                else if (wCtx > 1.0) wCtx = 1.0;
            }
            double blend = wArea * wCtx;
            return Math.min(4000.0, peakNits - (peakNits - elbowNits) * blend);
        }
        return cappedPeak;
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

    private static final Object STDOUT_LOCK = new Object();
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
    private final int[] rowLitCount = new int[GRID_ROWS];
    private final int[] rowOuterMaxLuma = new int[GRID_ROWS];
    private final int[] colMaxLuma = new int[GRID_COLS];
    private final int[] colLitCount = new int[GRID_COLS];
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
    private final float[] curLuma64 = new float[64];
    private final float[] prevLuma64 = new float[64];
    private final float[] warpedLuma64 = new float[64];
    private double prevMeanLuma = -1.0;
    private double prevSpatialDist = 0.0;
    private double prevColorHistDist = 0.0;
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
    private final DissolveDetector dissolves = new DissolveDetector();
    private final float[] preCutRgbHist = new float[64];
    private final float[] preCutLuma16 = new float[16];
    private final float[] preCutBlkY = new float[BLK_COUNT];
    private int preCutFramesLeft = 0;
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
    private int stablePillarboxCols;
    private int pillarboxCandidateCols;
    private int pillarboxCandidateCount;
    private int prevLetterboxRows;
    private int prevPillarboxCols;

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
        dissolves.reset();
        preCutFramesLeft = 0;
    }

    public synchronized void open() throws IOException {
        if (opened) return;
        lastError = "";
        String clinitLog = "";
        try {
            File nativeDir = stageNativeLibs(appContext);
            ClassLoader cl = getOrCreateClassLoader(appContext, nativeDir);
            Class<?> vssClass;
            synchronized (STDOUT_LOCK) {
                PrintStream origOut = System.out;
                ByteArrayOutputStream cap = new ByteArrayOutputStream(512);
                PrintStream tee = new PrintStream(cap, true, StandardCharsets.UTF_8.name()) {
                    @Override
                    public void write(int b) { super.write(b); origOut.write(b); }
                    @Override
                    public void write(byte[] buf, int off, int len) { super.write(buf, off, len); origOut.write(buf, off, len); }
                };
                System.setOut(tee);
                try {
                    vssClass = Class.forName("com.mediatek.VSSCapture.VSSCapture", true, cl);
                } finally {
                    System.setOut(origOut);
                }
                String captured = cap.toString(StandardCharsets.UTF_8.name());
                for (String line : captured.split("\r?\n")) {
                    if (line.contains("loadLibrary") && line.contains("fail")) {
                        clinitLog = line.trim();
                        break;
                    }
                }
            }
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
            prevMeanLuma = -1.0;
            prevSpatialDist = 0.0;
            prevColorHistDist = 0.0;
            stableLetterboxRows = 0;
            letterboxCandidateRows = 0;
            letterboxCandidateCount = 0;
            stablePillarboxCols = 0;
            pillarboxCandidateCols = 0;
            pillarboxCandidateCount = 0;
            prevLetterboxRows = 0;
            prevPillarboxCols = 0;
            cutScoreCount = 0;
            cutScorePos = 0;
            Log.i(TAG, "Opened " + getBackendLabel() + " via " + sLoadedJarPath);
        } catch (Throwable t) {
            Throwable root = t;
            while (root.getCause() != null && root.getCause() != root) root = root.getCause();
            if (root instanceof LinkageError) {
                synchronized (VssLumaCapture.class) {
                    sVssClassLoader = null;
                }
            }
            String desc = describeThrowable(t);
            if (!clinitLog.isEmpty()) {
                desc = desc + " [clinit: " + clinitLog + "]";
            }
            lastError = desc;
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
        Arrays.fill(colMaxLuma, 0);
        Arrays.fill(colLitCount, 0);

        for (int row = 0; row < GRID_ROWS; row++) {
            int y = row * 15 + 7;
            int rowBase = y * FRAME_W;
            int rMax = 0;
            int rLit = 0;
            int rOuterMax = 0;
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
                    if (luma > 20) rLit++;
                    if ((col < 26 || col >= GRID_COLS - 26) && luma > rOuterMax) rOuterMax = luma;
                    if (luma > colMaxLuma[col]) colMaxLuma[col] = luma;
                    if (luma > 20) colLitCount[col]++;
                    int pxMax = r > g ? (r > b ? r : b) : (g > b ? g : b);
                    if (pxMax > gridMaxRgb) gridMaxRgb = pxMax;
                }
            }
            rowMaxLuma[row] = rMax;
            rowLitCount[row] = rLit;
            rowOuterMaxLuma[row] = rOuterMax;
        }

        int topCrop = topSkipGridRows;
        int bottomCrop = 0;
        int leftCrop = 0;
        int rightCrop = 0;
        if (letterboxDetect) {
            int maxBarRows = 13;
            int detected = 0;
            // Start from i = 0 so symmetric bottom rows are always verified even when top HUD skips rows.
            for (int i = 0; i < maxBarRows; i++) {
                boolean topBlack = (i < topSkipGridRows)
                        || rowMaxLuma[i] <= 18
                        || (rowOuterMaxLuma[i] <= 18 && rowLitCount[i] <= 28);
                int bi = GRID_ROWS - 1 - i;
                boolean botBlack = rowMaxLuma[bi] <= 18
                        || (rowOuterMaxLuma[bi] <= 18 && rowLitCount[bi] <= 28);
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

            int maxSideCols = 22;
            int detectedCols = 0;
            for (int i = 0; i < maxSideCols; i++) {
                int ri = GRID_COLS - 1 - i;
                boolean leftBlack = colMaxLuma[i] <= 18 || colLitCount[i] <= 2;
                boolean rightBlack = colMaxLuma[ri] <= 18 || colLitCount[ri] <= 2;
                if (leftBlack && rightBlack) {
                    detectedCols = i + 1;
                } else {
                    break;
                }
            }
            boolean releasingCol = detectedCols < stablePillarboxCols;
            if (releasingCol || gridMaxRgb > 28) {
                if (detectedCols == pillarboxCandidateCols) {
                    if (pillarboxCandidateCount < 8) pillarboxCandidateCount++;
                    int requiredFrames = releasingCol ? 3 : 5;
                    if (pillarboxCandidateCount >= requiredFrames) {
                        stablePillarboxCols = detectedCols;
                    }
                } else {
                    pillarboxCandidateCols = detectedCols;
                    pillarboxCandidateCount = 1;
                }
            }
            leftCrop = stablePillarboxCols;
            rightCrop = stablePillarboxCols;
        } else {
            stableLetterboxRows = 0;
            stablePillarboxCols = 0;
        }

        int colStart = leftCrop;
        int colEnd = Math.max(colStart + 16, GRID_COLS - rightCrop);
        int subRows = (GRID_ROWS * subtitleMaskPct) / 100;
        int eblStartRow = topCrop;
        int eblEndRow = Math.max(eblStartRow + 4, GRID_ROWS - Math.max(bottomCrop, subRows));
        // On 16:9 full-frame content with broad lit imagery (>22% of bottom band > luma 48, vs <12% for
        // sparse subtitle text), unmask the bottom band so bright ground/horizons are not clipped.
        if (bottomCrop == 0 && subRows > 0 && eblEndRow < GRID_ROWS) {
            int bandRows = GRID_ROWS - eblEndRow;
            int bandTotal = bandRows * (colEnd - colStart);
            int bandLit = 0;
            for (int row = eblEndRow; row < GRID_ROWS; row++) {
                int base = row * GRID_COLS;
                for (int col = colStart; col < colEnd; col++) {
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
        Arrays.fill(curLuma64, 0f);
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
            for (int col = colStart; col < colEnd; col++) {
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
                curLuma64[y >> 2] += 1f;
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
        boolean cropChanged = hadPrev
                && (stableLetterboxRows != prevLetterboxRows || stablePillarboxCols != prevPillarboxCols);
        prevLetterboxRows = stableLetterboxRows;
        prevPillarboxCols = stablePillarboxCols;
        if (sampleCount > 0) {
            float invN = 1f / sampleCount;
            double curMeanLuma = (lumaSum * 1.0) / sampleCount;
            for (int i = 0; i < 64; i++) curRgbHist[i] *= invN;
            for (int i = 0; i < 16; i++) curLuma16[i] *= invN;
            for (int i = 0; i < 64; i++) curLuma64[i] *= invN;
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

            boolean isHardCut = false;
            boolean flashReturn = false;
            boolean dissolveEnded = false;
            if (hadPrev) {
                double rgbHistL1 = computeRgbHistDistance(curRgbHist, prevRgbHist);
                double warpedLumaDist = (prevMeanLuma >= 0.0)
                        ? computeAplWarpedLumaHistDist(curLuma64, prevLuma64, warpedLuma64, curMeanLuma, prevMeanLuma)
                        : computeLuma16Distance(curLuma16, prevLuma16);
                double colorHistDist = Math.min(1.0, Math.max(0.0, 0.60 * rgbHistL1 + 0.40 * warpedLumaDist));
                double spatialDist = computeShiftTolerantSpatialDist(curBlkY, prevBlkY, curBlkActive);
                double changedBlkFrac = computeChangedBlockFrac(
                        curBlkR, curBlkG, curBlkB, prevBlkR, prevBlkG, prevBlkB, curBlkActive);
                double spatialImpulse = Math.max(0.0, spatialDist - prevSpatialDist);
                double histImpulse = Math.max(0.0, colorHistDist - prevColorHistDist);
                double combined = Math.min(1.0, Math.max(0.0,
                        0.45 * spatialDist + 0.35 * colorHistDist + 0.20 * changedBlkFrac));
                double baseMedian = (cutScoreCount >= 3) ? computeCutScoreMedian() : 0.05;
                double ratio = combined / Math.max(0.035, baseMedian);
                if (cropChanged || spatialDist < 0.14) {
                    isHardCut = false;
                } else {
                    isHardCut =
                            (combined >= 0.30 && ratio >= 2.8 && spatialDist >= 0.26 && colorHistDist >= 0.14 && changedBlkFrac >= 0.25
                                    && (spatialImpulse >= 0.10 || histImpulse >= 0.08))
                            || (combined >= 0.50 && spatialDist >= 0.38 && colorHistDist >= 0.20
                                    && (spatialImpulse >= 0.14 || colorHistDist >= 0.42));
                }

                if (preCutFramesLeft > 0) {
                    double retSpatial = computeShiftTolerantSpatialDist(curBlkY, preCutBlkY, curBlkActive);
                    double retColor = computeHistDistance(curRgbHist, preCutRgbHist, curLuma16, preCutLuma16);
                    if (retSpatial < 0.22 && retColor < 0.22) {
                        flashReturn = true;
                        isHardCut = false;
                        preCutFramesLeft = 0;
                    } else {
                        preCutFramesLeft--;
                    }
                }
                if (isHardCut && preCutFramesLeft == 0) {
                    System.arraycopy(prevRgbHist, 0, preCutRgbHist, 0, 64);
                    System.arraycopy(prevLuma16, 0, preCutLuma16, 0, 16);
                    System.arraycopy(prevBlkY, 0, preCutBlkY, 0, BLK_COUNT);
                    preCutFramesLeft = 4;
                }

                prevSpatialDist = isHardCut ? Math.min(spatialDist, 0.12) : spatialDist;
                prevColorHistDist = isHardCut ? Math.min(colorHistDist, 0.12) : colorHistDist;

                out.cutColorHistDist = colorHistDist;
                out.cutSpatialDist = spatialDist;
                out.cutChangedBlockFrac = changedBlkFrac;
                out.cutCombinedScore = combined;
                out.cutAdaptiveRatio = ratio;
                out.shotCutDetected = isHardCut;
                out.flashReturnDetected = flashReturn;

                if (!cropChanged) {
                    double ringVal = isHardCut ? Math.min(combined, Math.max(baseMedian * 1.5, 0.12)) : combined;
                    cutScoreRing[cutScorePos] = ringVal;
                    cutScorePos = (cutScorePos + 1) % CUT_HIST_WIN;
                    if (cutScoreCount < CUT_HIST_WIN) cutScoreCount++;
                }

                if (hasAnchor) {
                    double aColor = computeHistDistance(curRgbHist, anchorRgbHist, curLuma16, anchorLuma16);
                    double aSpatial = computeSpatialCorrDist(curBlkY, anchorBlkY, curBlkActive);
                    out.anchorDissolveScore = Math.min(1.0, Math.max(0.0, 0.50 * aSpatial + 0.50 * aColor));
                } else {
                    out.anchorDissolveScore = 0.0;
                }
            } else {
                dissolves.reset();
                preCutFramesLeft = 0;
                prevSpatialDist = 0.0;
                prevColorHistDist = 0.0;
                out.cutColorHistDist = 0.0;
                out.cutSpatialDist = 0.0;
                out.cutChangedBlockFrac = 0.0;
                out.cutCombinedScore = 0.0;
                out.cutAdaptiveRatio = 0.0;
                out.anchorDissolveScore = 0.0;
                out.shotCutDetected = false;
                out.flashReturnDetected = false;
            }

            dissolveEnded = dissolves.add(curBlkY, curBlkActive, isHardCut);
            out.dissolveEnded = dissolveEnded;
            out.dissolveActive = dissolves.isActive();

            System.arraycopy(curRgbHist, 0, prevRgbHist, 0, 64);
            System.arraycopy(curLuma16, 0, prevLuma16, 0, 16);
            System.arraycopy(curLuma64, 0, prevLuma64, 0, 64);
            prevMeanLuma = curMeanLuma;
            System.arraycopy(curBlkY, 0, prevBlkY, 0, BLK_COUNT);
            System.arraycopy(curBlkR, 0, prevBlkR, 0, BLK_COUNT);
            System.arraycopy(curBlkG, 0, prevBlkG, 0, BLK_COUNT);
            System.arraycopy(curBlkB, 0, prevBlkB, 0, BLK_COUNT);
            if (!hasAnchor || ((isHardCut || dissolveEnded) && !flashReturn)) {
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
            int top10Start = sampleCount - Math.max(1, (int) (sampleCount * 0.10));
            int accum = 0;
            double linSum = 0.0;
            double top10LinSum = 0.0;
            int top10Count = 0;
            double lstarSum = 0.0;
            double peakNits = Math.max(15.0, (double) measuredPeakNits);
            int p10 = -1, p50 = -1, p75 = -1, p90 = -1, p95 = -1, p99 = -1, p995 = -1;
            for (int i = 0; i < 256; i++) {
                int c = hist256[i];
                if (c == 0) continue;
                double linPct = isHdr
                        ? Math.min(100.0, (LUT_LINEAR_PQ_NITS[i] / peakNits) * 100.0)
                        : LUT_LINEAR_PCT[i];
                linSum += c * linPct;
                lstarSum += c * LUT_CIE_LSTAR[i];
                int prevAccum = accum;
                accum += c;
                if (accum > top10Start) {
                    int inTop = accum - Math.max(prevAccum, top10Start);
                    top10LinSum += inTop * linPct;
                    top10Count += inTop;
                }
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
            out.avgHighlightLinearPct = (top10Count > 0) ? (top10LinSum / top10Count) : out.linearAplPct;
            if (isHdr) {
                out.elbowPeakNits = computeHdrElbowPeakNits(hist256, sampleCount);
                int broadHighCount = 0;
                for (int i = 0; i < 256; i++) {
                    if (LUT_LINEAR_PQ_NITS[i] >= 240.0) broadHighCount += hist256[i];
                }
                out.broadHighFrac = (double) broadHighCount / sampleCount;
            } else {
                out.elbowPeakNits = 0.0;
                out.broadHighFrac = 0.0;
            }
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
        out.pillarboxLeftCols = leftCrop;
        out.pillarboxRightCols = rightCrop;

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

    private static final String[] CORE_PUBLIC_LIBS = {
            "libc.so", "libm.so", "libdl.so", "liblog.so", "libbinder_ndk.so",
            "libz.so", "libnativewindow.so", "libsync.so", "libandroid.so",
            "libGLESv1_CM.so", "libGLESv2.so", "libGLESv3.so", "libEGL.so",
            "libvulkan.so", "libmediandk.so", "libnativehelper.so", "libstdc++.so",
            "libicu.so", "libicuuc.so", "libicui18n.so", "libaaudio.so",
            "libamidi.so", "libcamera2ndk.so", "libjnigraphics.so", "libneuralnetworks.so",
            "libOpenMAXAL.so", "libOpenSLES.so", "libRS.so", "libwebviewchromium_plat_support.so"
    };

    static Set<String> loadPublicLibraries() {
        Set<String> pub = new HashSet<>(Arrays.asList(CORE_PUBLIC_LIBS));
        File pubFile = new File("/system/etc/public.libraries.txt");
        if (pubFile.isFile() && pubFile.canRead()) {
            try (BufferedReader br = new BufferedReader(new FileReader(pubFile))) {
                String line;
                while ((line = br.readLine()) != null) {
                    line = line.trim();
                    if (line.isEmpty() || line.startsWith("#")) continue;
                    int sp = line.indexOf(' ');
                    if (sp > 0) line = line.substring(0, sp).trim();
                    if (line.endsWith(".so")) pub.add(line);
                }
            } catch (IOException ignored) {}
        }
        return pub;
    }

    private static List<String> buildSearchDirs(boolean is64, boolean preferVendor) {
        String libSub = is64 ? "lib64" : "lib";
        List<String> apexDirs = new ArrayList<>();
        File apexRoot = new File("/apex");
        File[] apexEntries = apexRoot.listFiles();
        if (apexEntries != null) {
            Arrays.sort(apexEntries);
            for (File e : apexEntries) {
                if (e.isDirectory() && e.getName().startsWith("com.android.vndk.") && !e.getName().contains("@")) {
                    File sub = new File(e, libSub);
                    if (sub.isDirectory()) apexDirs.add(sub.getAbsolutePath());
                }
            }
        }
        String bionicDir = "/apex/com.android.runtime/" + libSub + "/bionic";
        List<String> dirs = new ArrayList<>();
        if (preferVendor) {
            dirs.add("/vendor/" + libSub);
            dirs.add("/odm/" + libSub);
            dirs.add("/system_ext/" + libSub);
            dirs.add("/system/" + libSub);
            dirs.addAll(apexDirs);
            dirs.add(bionicDir);
        } else {
            dirs.add("/system/" + libSub);
            dirs.addAll(apexDirs);
            dirs.add(bionicDir);
            dirs.add("/system_ext/" + libSub);
            dirs.add("/vendor/" + libSub);
            dirs.add("/odm/" + libSub);
        }
        return dirs;
    }

    private static boolean isVendorLibraryName(String libName) {
        return "libvsscapture.so".equals(libName)
                || libName.startsWith("libmtk")
                || libName.startsWith("vendor.");
    }

    private static File findReadableLib(String libName, boolean is64) {
        for (String dir : buildSearchDirs(is64, isVendorLibraryName(libName))) {
            File cand = new File(dir, libName);
            if (cand.isFile() && cand.canRead()) return cand;
        }
        return null;
    }

    private static void copyLibIfNeeded(File src, File dir, byte[] copyBuf) throws IOException {
        File dst = new File(dir, src.getName());
        if (dst.isFile() && dst.length() == src.length()) return;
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

    /** Minimal pure-Java ELF32/ELF64 little-endian DT_NEEDED parser. Returns empty list on non-ELF/error. */
    static List<String> parseElfNeeded(File elfFile) {
        if (elfFile == null || !elfFile.isFile() || !elfFile.canRead()) return Collections.emptyList();
        try (RandomAccessFile raf = new RandomAccessFile(elfFile, "r")) {
            long fileLen = raf.length();
            if (fileLen < 64) return Collections.emptyList();
            byte[] eh = new byte[64];
            raf.readFully(eh);
            if (eh[0] != 0x7F || eh[1] != 'E' || eh[2] != 'L' || eh[3] != 'F') return Collections.emptyList();
            int elfClass = eh[4] & 0xFF; // 1 = ELF32, 2 = ELF64
            int dataEnc = eh[5] & 0xFF;  // 1 = little-endian
            if (dataEnc != 1 || (elfClass != 1 && elfClass != 2)) return Collections.emptyList();

            boolean is64 = (elfClass == 2);
            long ePhoff = is64 ? readU64Le(eh, 32) : readU32Le(eh, 28);
            int ePhentsize = readU16Le(eh, is64 ? 54 : 42);
            int ePhnum = readU16Le(eh, is64 ? 56 : 44);
            if (ePhoff <= 0 || ePhentsize < (is64 ? 56 : 32) || ePhnum <= 0 || ePhnum > 256) {
                return Collections.emptyList();
            }

            List<long[]> loads = new ArrayList<>(); // [vaddr, memsz, offset, filesz]
            long dynOffset = -1, dynSize = 0;
            byte[] ph = new byte[ePhentsize];
            for (int i = 0; i < ePhnum; i++) {
                long pos = ePhoff + (long) i * ePhentsize;
                if (pos + ePhentsize > fileLen) break;
                raf.seek(pos);
                raf.readFully(ph);
                long pType = readU32Le(ph, 0);
                long pOff, pVaddr, pFilesz, pMemsz;
                if (is64) {
                    pOff = readU64Le(ph, 8);
                    pVaddr = readU64Le(ph, 16);
                    pFilesz = readU64Le(ph, 32);
                    pMemsz = readU64Le(ph, 40);
                } else {
                    pOff = readU32Le(ph, 4);
                    pVaddr = readU32Le(ph, 8);
                    pFilesz = readU32Le(ph, 16);
                    pMemsz = readU32Le(ph, 20);
                }
                if (pType == 1) { // PT_LOAD
                    loads.add(new long[]{pVaddr, pMemsz, pOff, pFilesz});
                } else if (pType == 2) { // PT_DYNAMIC
                    dynOffset = pOff;
                    dynSize = pFilesz;
                }
            }
            if (dynOffset < 0 || dynSize <= 0 || dynOffset + dynSize > fileLen) {
                return Collections.emptyList();
            }

            int entSize = is64 ? 16 : 8;
            int count = (int) Math.min(4096, dynSize / entSize);
            long strTabVaddr = -1;
            long strSz = 0;
            List<Long> neededOffs = new ArrayList<>();
            byte[] dyn = new byte[count * entSize];
            raf.seek(dynOffset);
            raf.readFully(dyn);
            for (int i = 0; i < count; i++) {
                int base = i * entSize;
                long tag = is64 ? readU64Le(dyn, base) : readU32Le(dyn, base);
                long val = is64 ? readU64Le(dyn, base + 8) : readU32Le(dyn, base + 4);
                if (tag == 0) break; // DT_NULL
                else if (tag == 1) neededOffs.add(val); // DT_NEEDED
                else if (tag == 5) strTabVaddr = val;  // DT_STRTAB
                else if (tag == 10) strSz = val;       // DT_STRSZ
            }
            if (neededOffs.isEmpty() || strTabVaddr < 0) return Collections.emptyList();

            long strFileOff = -1;
            for (long[] seg : loads) {
                if (strTabVaddr >= seg[0] && strTabVaddr < seg[0] + Math.max(seg[1], seg[3])) {
                    strFileOff = seg[2] + (strTabVaddr - seg[0]);
                    break;
                }
            }
            if (strFileOff < 0 || strFileOff >= fileLen) return Collections.emptyList();
            int readLen = (int) Math.min(fileLen - strFileOff, (strSz > 0 && strSz <= 1024 * 1024) ? strSz : 65536);
            byte[] strTab = new byte[readLen];
            raf.seek(strFileOff);
            raf.readFully(strTab);

            List<String> needed = new ArrayList<>();
            for (long offLong : neededOffs) {
                int off = (int) offLong;
                if (off < 0 || off >= strTab.length) continue;
                int end = off;
                while (end < strTab.length && strTab[end] != 0) end++;
                if (end > off) {
                    String name = new String(strTab, off, end - off, StandardCharsets.US_ASCII);
                    if (!name.isEmpty()) needed.add(name);
                }
            }
            return needed;
        } catch (IOException ignored) {
            return Collections.emptyList();
        }
    }

    private static int readU16Le(byte[] b, int o) {
        return (b[o] & 0xFF) | ((b[o + 1] & 0xFF) << 8);
    }

    private static long readU32Le(byte[] b, int o) {
        return (b[o] & 0xFFL)
                | ((b[o + 1] & 0xFFL) << 8)
                | ((b[o + 2] & 0xFFL) << 16)
                | ((b[o + 3] & 0xFFL) << 24);
    }

    private static long readU64Le(byte[] b, int o) {
        return readU32Le(b, o) | (readU32Le(b, o + 4) << 32);
    }

    private static File stageNativeLibs(Context ctx) throws IOException {
        boolean is64 = Process.is64Bit();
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

        File primary = findReadableLib("libvsscapture.so", is64);
        if (primary == null) {
            throw new IOException("libvsscapture.so missing or unreadable");
        }

        Set<String> publicLibs = loadPublicLibraries();
        byte[] copyBuf = new byte[65536];
        List<String> rootDeps = parseElfNeeded(primary);
        if (rootDeps.isEmpty()) {
            // Fallback to known MT5877 list if ELF parsing fails unexpectedly
            for (String libName : NATIVE_LIB_NAMES) {
                File src = findReadableLib(libName, is64);
                if (src != null) copyLibIfNeeded(src, dir, copyBuf);
            }
            return dir;
        }

        Set<String> visited = new HashSet<>();
        ArrayDeque<String[]> queue = new ArrayDeque<>(); // [libName, parentName]
        copyLibIfNeeded(primary, dir, copyBuf);
        visited.add("libvsscapture.so");
        for (String dep : rootDeps) {
            if (!publicLibs.contains(dep) && visited.add(dep)) {
                queue.add(new String[]{dep, "libvsscapture.so"});
            }
        }

        while (!queue.isEmpty()) {
            String[] item = queue.poll();
            String libName = item[0];
            String parent = item[1];
            File src = findReadableLib(libName, is64);
            if (src == null) {
                throw new IOException("Missing/unreadable native dependency: " + libName + " (needed by " + parent + ")");
            }
            copyLibIfNeeded(src, dir, copyBuf);
            for (String dep : parseElfNeeded(src)) {
                if (!publicLibs.contains(dep) && visited.add(dep)) {
                    queue.add(new String[]{dep, libName});
                }
            }
        }
        Log.i(TAG, String.format(Locale.US, "Staged %d VSS native libs (%s) in %s",
                visited.size(), is64 ? "64-bit" : "32-bit", dir.getName()));
        return dir;
    }

    private static double computeRgbHistDistance(float[] rgbA, float[] rgbB) {
        double rgbDiff = 0.0;
        for (int i = 0; i < 64; i++) {
            float d = rgbA[i] - rgbB[i];
            rgbDiff += (d < 0f ? -d : d);
        }
        return Math.min(1.0, Math.max(0.0, 0.5 * rgbDiff));
    }

    private static double computeLuma16Distance(float[] lumaA, float[] lumaB) {
        double lumaDiff = 0.0;
        for (int i = 0; i < 16; i++) {
            float d = lumaA[i] - lumaB[i];
            lumaDiff += (d < 0f ? -d : d);
        }
        return Math.min(1.0, Math.max(0.0, 0.5 * lumaDiff));
    }

    static double computeAplWarpedLumaHistDist(
            float[] cur64, float[] prev64, float[] warpedScratch64, double curMean, double prevMean) {
        double raw = 0.0;
        for (int i = 0; i < 64; i++) {
            float d = cur64[i] - prev64[i];
            raw += (d < 0f ? -d : d);
        }
        raw = Math.min(1.0, Math.max(0.0, 0.5 * raw));
        if (prevMean < 1.5 || curMean < 1.5) return raw;

        double scale = curMean / prevMean;
        if (scale < 0.40) scale = 0.40;
        if (scale > 2.50) scale = 2.50;
        if (Math.abs(scale - 1.0) < 0.03) return raw;

        Arrays.fill(warpedScratch64, 0f);
        float sum = 0f;
        for (int i = 0; i < 64; i++) {
            double srcPos = ((i + 0.5) / scale) - 0.5;
            if (srcPos <= 0.0) {
                warpedScratch64[i] = prev64[0];
            } else if (srcPos >= 63.0) {
                warpedScratch64[i] = prev64[63];
            } else {
                int lo = (int) Math.floor(srcPos);
                float frac = (float) (srcPos - lo);
                warpedScratch64[i] = prev64[lo] * (1f - frac) + prev64[lo + 1] * frac;
            }
            sum += warpedScratch64[i];
        }
        if (sum <= 1e-6f) return raw;
        float invSum = 1f / sum;
        double warped = 0.0;
        for (int i = 0; i < 64; i++) {
            float d = cur64[i] - warpedScratch64[i] * invSum;
            warped += (d < 0f ? -d : d);
        }
        warped = Math.min(1.0, Math.max(0.0, 0.5 * warped));
        return Math.min(raw, warped);
    }

    private static double computeHistDistance(
            float[] rgbA, float[] rgbB, float[] lumaA, float[] lumaB) {
        double combined = 0.60 * computeRgbHistDistance(rgbA, rgbB)
                + 0.40 * computeLuma16Distance(lumaA, lumaB);
        return combined < 0.0 ? 0.0 : (combined > 1.0 ? 1.0 : combined);
    }

    private static double computeShiftTolerantSpatialDist(float[] a, float[] b, boolean[] active) {
        double d0 = computeSpatialCorrDist(a, b, active);
        if (d0 < 0.20) return d0;

        int n0 = 0;
        double sumA0 = 0.0, sumB0 = 0.0;
        for (int i = 0; i < BLK_COUNT; i++) {
            if (!active[i]) continue;
            sumA0 += a[i];
            sumB0 += b[i];
            n0++;
        }
        if (n0 < 4) return d0;
        double meanA0 = sumA0 / n0;
        double meanB0 = sumB0 / n0;
        double varA0 = 0.0, varB0 = 0.0;
        for (int i = 0; i < BLK_COUNT; i++) {
            if (!active[i]) continue;
            double da = a[i] - meanA0;
            double db = b[i] - meanB0;
            varA0 += da * da;
            varB0 += db * db;
        }
        double stdA0 = Math.sqrt(varA0 / n0);
        double stdB0 = Math.sqrt(varB0 / n0);
        if (stdA0 < 2.2 || stdB0 < 2.2) return d0;

        double minDist = d0;
        for (int dy = -1; dy <= 1; dy++) {
            for (int dx = -2; dx <= 2; dx++) {
                if (dx == 0 && dy == 0) continue;
                int n = 0;
                double sumA = 0.0, sumB = 0.0;
                for (int r = 0; r < BLK_ROWS; r++) {
                    int rb = r + dy;
                    if (rb < 0 || rb >= BLK_ROWS) continue;
                    int rowA = r * BLK_COLS;
                    int rowB = rb * BLK_COLS;
                    for (int c = 0; c < BLK_COLS; c++) {
                        int cb = c + dx;
                        if (cb < 0 || cb >= BLK_COLS) continue;
                        int idxA = rowA + c;
                        int idxB = rowB + cb;
                        if (!active[idxA] || !active[idxB]) continue;
                        sumA += a[idxA];
                        sumB += b[idxB];
                        n++;
                    }
                }
                if (n < 24) continue;
                double meanA = sumA / n;
                double meanB = sumB / n;
                double num = 0.0, varA = 0.0, varB = 0.0;
                for (int r = 0; r < BLK_ROWS; r++) {
                    int rb = r + dy;
                    if (rb < 0 || rb >= BLK_ROWS) continue;
                    int rowA = r * BLK_COLS;
                    int rowB = rb * BLK_COLS;
                    for (int c = 0; c < BLK_COLS; c++) {
                        int cb = c + dx;
                        if (cb < 0 || cb >= BLK_COLS) continue;
                        int idxA = rowA + c;
                        int idxB = rowB + cb;
                        if (!active[idxA] || !active[idxB]) continue;
                        double da = a[idxA] - meanA;
                        double db = b[idxB] - meanB;
                        num += da * db;
                        varA += da * da;
                        varB += db * db;
                    }
                }
                double stdA = Math.sqrt(varA / n);
                double stdB = Math.sqrt(varB / n);
                if (stdA < 2.2 || stdB < 2.2) continue;
                double corr = num / (Math.sqrt(varA * varB) + 1e-6);
                if (corr > 1.0) corr = 1.0;
                if (corr < -1.0) corr = -1.0;
                double dist = (1.0 - corr) * 0.72;
                if (dist < 0.0) dist = 0.0;
                if (dist > 1.0) dist = 1.0;
                if (dist < minDist) minDist = dist;
            }
        }
        return minDist;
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
