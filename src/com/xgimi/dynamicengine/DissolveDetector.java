package com.xgimi.dynamicengine;

/**
 * Finds slow changes from one scene to another (dissolves and fades) in the block brightness of each frame.
 *
 * In a dissolve every picture in between is a plain mix of the first and the last one, and those two are
 * unrelated pictures. Camera moves also end in an unrelated picture, but the ones in between are not a mix.
 */
final class DissolveDetector {
    private static final int[] WINDOWS = {8, 12, 16, 24, 32, 40}; // frames, about 0.5 to 2.6 s
    private static final int LEN = 41;
    private static final double MAX_MIX_ERROR = 0.04;  // of the total change, squared
    private static final double MIN_UNRELATED = 0.40;  // 0 = same picture, about 1 = unrelated
    private static final double MIN_CHANGE = 16.0;     // 4 of 255 levels, squared
    private static final int RATE_FRAMES = 3;
    private static final int MAX_WAIT = 45;

    private final float[][] ring = new float[LEN][];
    private int count;
    private int pos;
    private int waited;
    private boolean active;
    private double peakRate;

    void reset() {
        count = 0;
        pos = 0;
        waited = 0;
        active = false;
        peakRate = 0.0;
    }

    boolean isActive() {
        return active;
    }

    private float[] back(int n) {
        return ring[(pos - 1 - n + 2 * LEN) % LEN];
    }

    /** Adds a frame. True on the frame where a dissolve or fade has just finished. */
    boolean add(float[] blocks, boolean[] used, boolean hardCut) {
        if (hardCut) reset();
        if (ring[pos] == null || ring[pos].length != blocks.length) {
            ring[pos] = new float[blocks.length];
        }
        for (int i = 0; i < blocks.length; i++) {
            ring[pos][i] = used[i] ? blocks[i] : Float.NaN;
        }
        pos = (pos + 1) % LEN;
        if (count < LEN) count++;
        if (count <= RATE_FRAMES) return false;
        double rate = change(back(0), back(RATE_FRAMES));
        if (active) {
            peakRate = Math.max(peakRate, rate);
            if (rate < 0.25 * peakRate) { // squared: half the speed
                reset();
                return true;
            }
            if (++waited > MAX_WAIT) reset();
            return false;
        }
        for (int w : WINDOWS) {
            if (count <= w) break;
            if (isMix(w)) {
                active = true;
                waited = 0;
                peakRate = rate;
                break;
            }
        }
        return false;
    }

    private static double change(float[] a, float[] b) {
        double s = 0;
        int n = 0;
        for (int i = 0; i < a.length; i++) {
            double d = a[i] - b[i];
            if (d == d) {
                s += d * d;
                n++;
            }
        }
        return n == 0 ? 0 : s / n;
    }

    private boolean isMix(int w) {
        float[] a = back(w);
        float[] b = back(0);
        double sa = 0, sb = 0, saa = 0, sbb = 0, sdd = 0;
        int n = 0;
        for (int i = 0; i < a.length; i++) {
            double x = a[i];
            double y = b[i];
            double d = y - x;
            if (d != d) continue;
            sa += x;
            sb += y;
            saa += x * x;
            sbb += y * y;
            sdd += d * d;
            n++;
        }
        if (n * 2 < a.length) return false;
        double va = saa / n - (sa / n) * (sa / n);
        double vb = sbb / n - (sb / n) * (sb / n);
        double md = (sb - sa) / n;
        double vd = sdd / n - md * md;
        double total = sdd / n;
        if (vd < MIN_CHANGE || vd < MIN_UNRELATED * (va + vb)) return false;
        for (int q = 1; q <= 3; q++) {
            float[] m = back(w - w * q / 4);
            double f = q / 4.0;
            double e = 0;
            int k = 0;
            for (int i = 0; i < a.length; i++) {
                double d = m[i] - (a[i] + f * (b[i] - a[i]));
                if (d == d) {
                    e += d * d;
                    k++;
                }
            }
            if (k * 2 < a.length || e / k > MAX_MIX_ERROR * total) return false;
        }
        return true;
    }
}
