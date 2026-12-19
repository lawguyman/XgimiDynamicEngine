package com.xgimi.dynamicengine;

/**
 * SDR/HDR signal tracking that ignores failed or one-off reads, plus the rule for choosing
 * the laser ceiling after a signal switch. Pure Java so it can be unit tested.
 */
final class SignalState {
    static final int UNKNOWN = -1;
    static final int SDR = 0;
    static final int HDR = 1;

    private static final int CONFIRM_READS = 2;
    private static final int MAX_UNKNOWN_READS = 6;
    private static final int OWN_LEVEL_TOLERANCE = 40;

    private boolean hdr;
    private int differingReads;
    private int unknownReads;

    SignalState(boolean initialHdr) {
        hdr = initialHdr;
    }

    /** True while a possible switch is waiting for its confirming read. */
    boolean isPending() {
        return differingReads > 0;
    }

    /** Feeds one read and returns the confirmed state. A persistent read failure falls back to SDR. */
    boolean update(int reading) {
        if (reading == UNKNOWN) {
            if (++unknownReads < MAX_UNKNOWN_READS) return hdr;
            reading = SDR;
        } else {
            unknownReads = 0;
        }
        if ((reading == HDR) == hdr) {
            differingReads = 0;
        } else if (++differingReads >= CONFIRM_READS) {
            hdr = !hdr;
            differingReads = 0;
        }
        return hdr;
    }

    /**
     * Picks the ceiling after a signal switch. The level read back may just be the engine's own
     * dimmed level, which must never become the new maximum.
     *
     * @param info {current level, max level, system brightness step} or null if unreadable
     */
    static int ceilingAfterSwitch(int[] info, int maxLaser, int mode, int prevMode, int prevSysLvl,
                                  int lastEngineLaser, int prevCeiling) {
        if (info == null) return Math.min(maxLaser, prevCeiling);
        boolean ownLevel = lastEngineLaser > 0
                && Math.abs(info[0] - lastEngineLaser) < OWN_LEVEL_TOLERANCE;
        if (info[0] >= 100 && !ownLevel) return Math.min(maxLaser, info[0]);
        boolean userLevelChanged = mode != prevMode || info[2] != prevSysLvl;
        if (userLevelChanged && info[2] >= 1 && info[2] <= 10) return Math.min(maxLaser, info[2] * 100);
        return Math.min(maxLaser, prevCeiling);
    }
}