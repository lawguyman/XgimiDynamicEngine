package com.xgimi.dynamicengine;

import java.util.Arrays;
import java.util.Locale;

/**
 * Rolling timing statistics for the control loop and hardware writes.
 * Read with: adb shell dumpsys activity service com.xgimi.dynamicengine/.DynamicEngineService
 */
final class LoopStats {
    static final int TICK_PERIOD = 0;
    static final int TICK_WORK = 1;
    static final int CAPTURE = 2;
    static final int ANALYZE = 3;
    static final int STATUS_POLL = 4;
    static final int LASER_WRITE = 5;
    static final int LUT_WRITE = 6;
    static final int OUTPUT_PERIOD = 7;
    private static final String[] NAMES = {
            "tick period", "tick work", "capture", "analyze",
            "status poll", "laser write", "LUT write", "laser write period"
    };
    private static final int RING = 512;

    private final float[][] ring = new float[NAMES.length][RING];
    private final long[] count = new long[NAMES.length];

    synchronized void record(int stage, double ms) {
        ring[stage][(int) (count[stage]++ % RING)] = (float) ms;
    }

    synchronized void recordNs(int stage, long startNs, long endNs) {
        record(stage, (endNs - startNs) / 1_000_000.0);
    }

    synchronized void reset() {
        Arrays.fill(count, 0L);
    }

    synchronized double percentile(int stage, double p) {
        int n = (int) Math.min(RING, count[stage]);
        if (n == 0) return 0.0;
        float[] s = Arrays.copyOf(ring[stage], n);
        Arrays.sort(s);
        return s[(int) Math.min(n - 1, Math.round(p * (n - 1)))];
    }

    synchronized String format() {
        StringBuilder sb = new StringBuilder("XgimiDynTiming (ms, last " + RING + " samples)\n");
        for (int i = 0; i < NAMES.length; i++) {
            sb.append(String.format(Locale.US, "  %-19s n=%-7d p50=%6.1f p95=%6.1f max=%6.1f%n",
                    NAMES[i], count[i], percentile(i, 0.5), percentile(i, 0.95), percentile(i, 1.0)));
        }
        return sb.toString();
    }
}