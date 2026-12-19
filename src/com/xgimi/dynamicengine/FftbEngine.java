package com.xgimi.dynamicengine;

/**
 * Full-Frame Total Blackout (FFTB) state machine with Weber-Fechner smoothstep S-curve
 * fade-out to true hardware minimum (3/1000) before laser cutoff, and smooth fade-in
 * from 3/1000 on wake (never flashing 0 -> 1000 on bright cuts or white titles).
 *
 * State transitions:
 *   OPEN -> (N blank frames) -> FADING_OUT (log S-curve to hwMin=3) -> BLANKED (laser OFF)
 *   BLANKED -> (1st non-blank/subtitle frame, zero debounce!) -> OPEN laser at hwMin=3 -> FADING_IN -> OPEN
 *   FADING_OUT -> (any non-blank/subtitle frame) -> instant abort to FADING_IN -> OPEN
 */
public final class FftbEngine {

    public static final int ACTION_KEEP = 0;
    public static final int ACTION_CLOSE_LASER = 1;
    public static final int ACTION_OPEN_LASER = 2;
    public static final int ACTION_FADE_STEP = 3;

    public static final int STATE_OPEN = 0;
    public static final int STATE_FADING_OUT = 1;
    public static final int STATE_BLANKED = 2;
    public static final int STATE_FADING_IN = 3;

    private static final long STALE_FRAME_FAILSAFE_MS = 1500L;

    public static final class Step {
        public int action = ACTION_KEEP;
        public int state = STATE_OPEN;
        public int fadeBacklight = -1;
        public double fadeCompScale = 1.0; // Eases LUT compensation cleanly to/from identity during fade
        public boolean handoffToEngine;
    }

    private int state = STATE_OPEN;
    private int consecutiveBlankFrames;
    private long lastValidFrameMs;

    private long fadeStartMs;
    private int fadeStartBl = 3;
    private int fadeTargetBl = 3;
    private int lastFadeBl = -1;
    private double lastFadeScale = 1.0;   // LUT compensation scale sent on the previous tick
    private double fadeStartScale = 1.0;  // Scale the current fade started from, so fades never jump

    public static int blackThresholdFor(int sensitivity) {
        switch (sensitivity) {
            case ConfigStore.FFTB_STRICT: return 4;
            case ConfigStore.FFTB_BALANCED: return 10;
            case ConfigStore.FFTB_AGGRESSIVE: return 22;
            default: return 16;
        }
    }

    public static int pixelLimitFor(int sensitivity) {
        switch (sensitivity) {
            case ConfigStore.FFTB_STRICT: return 0;
            case ConfigStore.FFTB_BALANCED: return 500;
            case ConfigStore.FFTB_AGGRESSIVE: return 6000;
            default: return 2000;
        }
    }

    public static int wakeThresholdFor(int sensitivity) {
        switch (sensitivity) {
            case ConfigStore.FFTB_STRICT: return 10;
            case ConfigStore.FFTB_BALANCED: return 18;
            case ConfigStore.FFTB_AGGRESSIVE: return 34;
            default: return 26;
        }
    }

    public static long fadeOutDurationMs(int fadeMode) {
        switch (fadeMode) {
            case ConfigStore.FFTB_FADE_INSTANT: return 0L;
            case ConfigStore.FFTB_FADE_FAST: return 500L;
            case ConfigStore.FFTB_FADE_SLOW: return 2000L;
            default: return 1000L;
        }
    }

    public static long fadeInDurationMs(int fadeMode) {
        switch (fadeMode) {
            case ConfigStore.FFTB_FADE_INSTANT: return 0L;
            case ConfigStore.FFTB_FADE_FAST: return 250L;
            case ConfigStore.FFTB_FADE_SLOW: return 750L;
            default: return 450L;
        }
    }

    public boolean isLaserBlanked() { return state == STATE_BLANKED; }
    public boolean isOwningLaser() { return state != STATE_OPEN; }
    public int getState() { return state; }

    public String stateLabel() {
        switch (state) {
            case STATE_FADING_OUT: return "FADE-OUT";
            case STATE_BLANKED: return "OFF";
            case STATE_FADING_IN: return "FADE-IN";
            default: return "ARM";
        }
    }

    public void reset() {
        state = STATE_OPEN;
        consecutiveBlankFrames = 0;
        lastValidFrameMs = 0L;
        fadeStartMs = 0L;
        fadeStartBl = 3;
        fadeTargetBl = 3;
        lastFadeBl = -1;
        lastFadeScale = 1.0;
        fadeStartScale = 1.0;
    }

    public Step evaluateWithFade(
            FrameMetrics m,
            long nowMs,
            int sensitivity,
            int requiredEntryFrames,
            int fadeMode,
            int currentBl,
            int hwMin,
            int resumeBl
    ) {
        Step out = evaluateInternal(m, nowMs, sensitivity, requiredEntryFrames, fadeMode,
                currentBl, hwMin, resumeBl);
        if (state == STATE_OPEN) {
            lastFadeScale = 1.0;
        } else if (out.action != ACTION_KEEP) {
            lastFadeScale = out.fadeCompScale;
        }
        return out;
    }

    /** Fades laser and LUT compensation from wherever the last fade left them to the engine's target. */
    private Step fadeInStep(Step out, long nowMs, int safeFloor, int safeResumeBl, long fadeInMs) {
        fadeTargetBl = safeResumeBl;
        double progress = (fadeInMs > 0L)
                ? clamp01((double) (nowMs - fadeStartMs) / (double) fadeInMs) : 1.0;
        out.action = ACTION_FADE_STEP;
        if (progress >= 1.0) {
            state = STATE_OPEN;
            lastFadeBl = fadeTargetBl;
            out.state = state;
            out.fadeBacklight = fadeTargetBl;
            out.fadeCompScale = 1.0;
            out.handoffToEngine = true;
            return out;
        }
        double s = progress * progress * (3.0 - 2.0 * progress);
        int start = Math.max(1, fadeStartBl);
        int bl = (int) Math.round(start * Math.pow((double) fadeTargetBl / start, s));
        lastFadeBl = Math.max(safeFloor, bl);
        out.state = state;
        out.fadeBacklight = lastFadeBl;
        out.fadeCompScale = fadeStartScale + (1.0 - fadeStartScale) * s;
        return out;
    }

    private Step evaluateInternal(
            FrameMetrics m,
            long nowMs,
            int sensitivity,
            int requiredEntryFrames,
            int fadeMode,
            int currentBl,
            int hwMin,
            int resumeBl
    ) {
        Step out = new Step();
        int safeFloor = Math.max(1, hwMin);
        int safeCurBl = Math.max(safeFloor, currentBl);
        int safeResumeBl = Math.max(safeFloor, resumeBl);

        if (m == null || !m.valid || !m.pixelExact) {
            consecutiveBlankFrames = 0;
            if (state == STATE_BLANKED) {
                state = STATE_OPEN;
                out.action = ACTION_OPEN_LASER;
                out.state = state;
                out.fadeBacklight = safeResumeBl;
                out.handoffToEngine = true;
                return out;
            }
            if (state == STATE_FADING_OUT || state == STATE_FADING_IN) {
                state = STATE_OPEN;
                lastFadeBl = safeResumeBl;
                out.action = ACTION_FADE_STEP;
                out.state = state;
                out.fadeBacklight = safeResumeBl;
                out.fadeCompScale = 1.0;
                out.handoffToEngine = true;
                return out;
            }
            out.state = STATE_OPEN;
            return out;
        }

        lastValidFrameMs = m.timestampMs > 0 ? m.timestampMs : nowMs;

        int pixelLimit = pixelLimitFor(sensitivity);
        int hardWake = wakeThresholdFor(sensitivity) + 16;

        boolean frameIsBlank = !m.fastVetoTriggered
                && m.maxRgb <= hardWake
                && m.pixelsAboveThreshold <= pixelLimit;

        long fadeOutMs = fadeOutDurationMs(fadeMode);
        long fadeInMs = fadeInDurationMs(fadeMode);

        // NON-BLANK FRAME (zero debounce wake!)
        if (!frameIsBlank) {
            consecutiveBlankFrames = 0;

            if (state == STATE_BLANKED) {
                if (fadeInMs > 0L && safeResumeBl > safeFloor) {
                    state = STATE_FADING_IN;
                    fadeStartMs = nowMs;
                    fadeStartBl = safeFloor;
                    fadeTargetBl = safeResumeBl;
                    lastFadeBl = safeFloor;
                    fadeStartScale = 0.15;
                    out.action = ACTION_OPEN_LASER;
                    out.state = state;
                    out.fadeBacklight = safeFloor;
                    out.fadeCompScale = 0.15;
                    return out;
                } else {
                    state = STATE_OPEN;
                    lastFadeBl = safeResumeBl;
                    out.action = ACTION_OPEN_LASER;
                    out.state = state;
                    out.fadeBacklight = safeResumeBl;
                    out.fadeCompScale = 1.0;
                    out.handoffToEngine = true;
                    return out;
                }
            }

            if (state == STATE_FADING_OUT) {
                int curPos = (lastFadeBl >= safeFloor) ? lastFadeBl : safeCurBl;
                if (fadeInMs > 0L) {
                    state = STATE_FADING_IN;
                    fadeStartMs = nowMs;
                    fadeStartBl = curPos;
                    fadeTargetBl = safeResumeBl;
                    out.action = ACTION_FADE_STEP;
                    out.state = state;
                    out.fadeBacklight = curPos;
                    fadeStartScale = lastFadeScale;
                    out.fadeCompScale = fadeStartScale;
                    return out;
                } else {
                    state = STATE_OPEN;
                    lastFadeBl = safeResumeBl;
                    out.action = ACTION_FADE_STEP;
                    out.state = state;
                    out.fadeBacklight = safeResumeBl;
                    out.fadeCompScale = 1.0;
                    out.handoffToEngine = true;
                    return out;
                }
            }

            if (state == STATE_FADING_IN) {
                return fadeInStep(out, nowMs, safeFloor, safeResumeBl, fadeInMs);
            }

            out.state = STATE_OPEN;
            return out;
        }

        // BLANK FRAME
        if (consecutiveBlankFrames < 1000) {
            consecutiveBlankFrames++;
        }

        if (state == STATE_BLANKED) {
            out.state = STATE_BLANKED;
            return out;
        }

        int entryNeeded = Math.max(1, requiredEntryFrames);
        if (state == STATE_FADING_IN) {
            if (consecutiveBlankFrames < entryNeeded) {
                return fadeInStep(out, nowMs, safeFloor, safeResumeBl, fadeInMs);
            }
            state = STATE_OPEN;
        }

        if (state == STATE_OPEN) {
            if (consecutiveBlankFrames >= entryNeeded) {
                if (fadeOutMs <= 0L) {
                    state = STATE_BLANKED;
                    lastFadeBl = safeFloor;
                    out.action = ACTION_CLOSE_LASER;
                    out.state = state;
                    out.fadeBacklight = safeFloor;
                    out.fadeCompScale = 0.0;
                    return out;
                }
                state = STATE_FADING_OUT;
                fadeStartMs = nowMs;
                fadeStartBl = safeCurBl;
                fadeStartScale = lastFadeScale;
                fadeTargetBl = safeFloor;
                long eff0 = effectiveFadeOutMs(fadeOutMs, fadeStartBl, safeFloor);
                double p0 = (eff0 > 0L) ? clamp01(25.0 / (double) eff0) : 1.0;
                double s0 = Math.pow(1.0 - p0, 1.35);
                int bl0 = interpPerceptual(safeFloor, fadeStartBl, s0);
                bl0 = Math.max(safeFloor, Math.min(fadeStartBl, bl0));
                lastFadeBl = bl0;
                out.action = ACTION_FADE_STEP;
                out.state = state;
                out.fadeBacklight = bl0;
                out.fadeCompScale = fadeStartScale * s0;
                return out;
            }
            out.state = STATE_OPEN;
            return out;
        }

        // FADING_OUT
        long effFadeMs = effectiveFadeOutMs(fadeOutMs, fadeStartBl, safeFloor);
        double progress = (effFadeMs > 0L)
                ? clamp01((double) (nowMs - fadeStartMs) / (double) effFadeMs)
                : 1.0;

        if (progress >= 1.0) {
            state = STATE_BLANKED;
            lastFadeBl = safeFloor;
            out.action = ACTION_CLOSE_LASER;
            out.state = state;
            out.fadeBacklight = safeFloor;
            out.fadeCompScale = 0.0;
            return out;
        }

        double s = Math.pow(1.0 - progress, 1.35);
        int bl = interpPerceptual(safeFloor, fadeStartBl, s);
        bl = Math.max(safeFloor, Math.min(fadeStartBl, bl));
        lastFadeBl = bl;

        out.action = ACTION_FADE_STEP;
        out.state = state;
        out.fadeBacklight = bl;
        out.fadeCompScale = fadeStartScale * s;
        return out;
    }

    private static long effectiveFadeOutMs(long fadeOutMs, int fadeStartBl, int safeFloor) {
        if (fadeStartBl <= safeFloor) {
            return Math.min(fadeOutMs, 250L);
        } else if (fadeStartBl <= safeFloor * 3) {
            return Math.max(300L, Math.round(fadeOutMs * 0.75));
        }
        return fadeOutMs;
    }

    public int checkStaleFailsafe(long nowMs) {
        if ((state == STATE_BLANKED || state == STATE_FADING_OUT)
                && lastValidFrameMs > 0
                && (nowMs - lastValidFrameMs) >= STALE_FRAME_FAILSAFE_MS) {
            boolean wasBlanked = (state == STATE_BLANKED);
            state = STATE_OPEN;
            consecutiveBlankFrames = 0;
            return wasBlanked ? ACTION_OPEN_LASER : ACTION_FADE_STEP;
        }
        return ACTION_KEEP;
    }

    public static int interpPerceptual(int lo, int hi, double t) {
        if (hi <= lo) return lo;
        double tc = clamp01(t);
        if (hi > 20 && lo >= 1) {
            double ratio = (double) hi / (double) lo;
            return (int) Math.round(lo * Math.pow(ratio, tc));
        }
        return (int) Math.round(lo + Math.pow(tc, 1.6) * (hi - lo));
    }

    private static double clamp01(double v) {
        return v < 0.0 ? 0.0 : (v > 1.0 ? 1.0 : v);
    }
}
