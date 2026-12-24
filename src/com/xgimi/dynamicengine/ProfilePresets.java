package com.xgimi.dynamicengine;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Stores 3 independent, user-nameable picture presets for HDR10 and 3 for SDR.
 * Each slot stores its Iris F-stop mode, Look mode (Dark / Standard / Bright),
 * Shadow Toe mode (Constant / Dynamic) & level, Highlight Knee, and (for SDR)
 * Curve Strategy. When applied, screen size, gain, and the preset's iris lumens
 * dynamically recalculate the exact floor/gain baseline.
 */
final class ProfilePresets {
    static final int SLOT_COUNT = 3;

    static final class Slot {
        String name;
        int irisMode;
        int lookMode;
        int toeMode;
        int lowEndLutLiftPct;
        int kneeMode;
        int highlightKneePct;
        int manualKneeInputPct;
        int sdrLutMode;
        boolean hdr10UseNativeDtm;
        boolean hdr10St2084TrackEnabled;
        int hdr10NativeDtmMidtonePct;
        int hdr10NativeDtmHighlightPct;

        Slot(String name, int irisMode, int lookMode, int toeMode, int lowEndLutLiftPct,
             int kneeMode, int highlightKneePct, int manualKneeInputPct, int sdrLutMode) {
            this(name, irisMode, lookMode, toeMode, lowEndLutLiftPct,
                    kneeMode, highlightKneePct, manualKneeInputPct, sdrLutMode,
                    false, false, 0, 0);
        }

        Slot(String name, int irisMode, int lookMode, int toeMode, int lowEndLutLiftPct,
             int kneeMode, int highlightKneePct, int manualKneeInputPct, int sdrLutMode,
             boolean hdr10UseNativeDtm, boolean hdr10St2084TrackEnabled,
             int hdr10NativeDtmMidtonePct, int hdr10NativeDtmHighlightPct) {
            this.name = name;
            this.irisMode = ConfigStore.clamp(irisMode, 0, ConfigStore.IRIS_COUNT - 1);
            this.lookMode = ConfigStore.clamp(lookMode, ConfigStore.LOOK_DARK, ConfigStore.LOOK_BRIGHT);
            this.toeMode = ConfigStore.clamp(toeMode, ConfigStore.TOE_MODE_CONSTANT, ConfigStore.TOE_MODE_DYNAMIC);
            this.lowEndLutLiftPct = ConfigStore.clamp(lowEndLutLiftPct,
                    ConfigStore.LOW_END_LUT_MIN, ConfigStore.LOW_END_LUT_MAX);
            this.kneeMode = ConfigStore.clamp(kneeMode,
                    ConfigStore.KNEE_MODE_ADAPTIVE, ConfigStore.KNEE_MODE_MANUAL_INPUT);
            this.highlightKneePct = ConfigStore.snapKnee(highlightKneePct);
            this.manualKneeInputPct = ConfigStore.clampManualKnee(manualKneeInputPct);
            this.sdrLutMode = ConfigStore.clamp(sdrLutMode,
                    ConfigStore.SDR_LUT_KNEE_COMP, ConfigStore.SDR_LUT_DYNAMIC_GAMMA);
            this.hdr10UseNativeDtm = hdr10UseNativeDtm;
            this.hdr10St2084TrackEnabled = hdr10St2084TrackEnabled;
            this.hdr10NativeDtmMidtonePct = ConfigStore.clamp(hdr10NativeDtmMidtonePct,
                    ConfigStore.LOW_END_LUT_MIN, ConfigStore.LOW_END_LUT_MAX);
            this.hdr10NativeDtmHighlightPct = ConfigStore.clamp(hdr10NativeDtmHighlightPct,
                    ConfigStore.LOW_END_LUT_MIN, ConfigStore.LOW_END_LUT_MAX);
        }

        Slot copy() {
            return new Slot(name, irisMode, lookMode, toeMode, lowEndLutLiftPct,
                    kneeMode, highlightKneePct, manualKneeInputPct, sdrLutMode,
                    hdr10UseNativeDtm, hdr10St2084TrackEnabled,
                    hdr10NativeDtmMidtonePct, hdr10NativeDtmHighlightPct);
        }
    }

    final Slot[] hdr = new Slot[SLOT_COUNT];
    final Slot[] hdr10p = new Slot[SLOT_COUNT];
    final Slot[] dv = new Slot[SLOT_COUNT];
    final Slot[] sdr = new Slot[SLOT_COUNT];

    private ProfilePresets() {}

    static ProfilePresets defaults(ConfigStore.Settings base) {
        ProfilePresets pp = new ProfilePresets();
        ConfigStore.Settings ref = (base != null) ? base.copy() : new ConfigStore.Settings();
        String[] defNames = { "Dark Room", "Reference", "Bright Room" };
        int[] defIris = { ConfigStore.IRIS_F55, ConfigStore.IRIS_F40, ConfigStore.IRIS_F20 };
        int[] defLooks = { ConfigStore.LOOK_DARK, ConfigStore.LOOK_STANDARD, ConfigStore.LOOK_BRIGHT };
        int[] defToeModes = { ConfigStore.TOE_MODE_DYNAMIC, ConfigStore.TOE_MODE_CONSTANT, ConfigStore.TOE_MODE_CONSTANT };
        int[] defToes = { -4, 0, 6 };
        for (int i = 0; i < SLOT_COUNT; i++) {
            ConfigStore.Settings hTmp = ref.copy();
            hTmp.applyIrisPreset(defIris[i]);
            hTmp.hdrLookMode = defLooks[i];
            ConfigStore.applyScreenLookBaseline(hTmp, ConfigStore.PROFILE_HDR10, true, true);
            pp.hdr[i] = new Slot(defNames[i], defIris[i], defLooks[i], defToeModes[i], defToes[i],
                    ConfigStore.KNEE_MODE_ADAPTIVE, hTmp.hdrHighlightKneePct, 50,
                    ConfigStore.SDR_LUT_KNEE_COMP);

            ConfigStore.Settings pTmp = ref.copy();
            pTmp.applyIrisPreset(defIris[i]);
            pTmp.hdr10pLookMode = defLooks[i];
            ConfigStore.applyScreenLookBaseline(pTmp, ConfigStore.PROFILE_HDR10_PLUS, true, false);
            pp.hdr10p[i] = new Slot(defNames[i], defIris[i], defLooks[i], defToeModes[i], defToes[i],
                    ConfigStore.KNEE_MODE_ADAPTIVE, pTmp.hdr10pHighlightKneePct, 55,
                    ConfigStore.SDR_LUT_KNEE_COMP);

            ConfigStore.Settings dTmp = ref.copy();
            dTmp.applyIrisPreset(defIris[i]);
            dTmp.dvLookMode = defLooks[i];
            ConfigStore.applyScreenLookBaseline(dTmp, ConfigStore.PROFILE_DOLBY_VISION, true, false);
            pp.dv[i] = new Slot(defNames[i], defIris[i], defLooks[i], defToeModes[i], defToes[i],
                    ConfigStore.KNEE_MODE_ADAPTIVE, dTmp.dvHighlightKneePct, 55,
                    ConfigStore.SDR_LUT_KNEE_COMP);

            ConfigStore.Settings sTmp = ref.copy();
            sTmp.applyIrisPreset(defIris[i]);
            sTmp.sdrLookMode = defLooks[i];
            ConfigStore.applyScreenLookBaseline(sTmp, ConfigStore.PROFILE_SDR, true, false);
            pp.sdr[i] = new Slot(defNames[i], defIris[i], defLooks[i], defToeModes[i], defToes[i],
                    ConfigStore.KNEE_MODE_ADAPTIVE, sTmp.sdrHighlightKneePct, 50,
                    ref.sdrLutMode);
        }
        return pp;
    }

    /** Upgrades old unmodified v1.7.0 starter presets (without distinct iris/toe modes) without touching custom edits. */
    boolean upgradeUntouchedStarterDefaults(ConfigStore.Settings base) {
        String[] defNames = { "Dark Room", "Reference", "Bright Room" };
        int[] defLooks = { ConfigStore.LOOK_DARK, ConfigStore.LOOK_STANDARD, ConfigStore.LOOK_BRIGHT };
        boolean allOldZeroToe = true;
        boolean allPrevToes = true;
        int firstIris = hdr[0] != null ? hdr[0].irisMode : -1;
        boolean sameIris = true;
        for (int i = 0; i < SLOT_COUNT; i++) {
            Slot h = hdr[i];
            Slot s = sdr[i];
            if (h == null || s == null
                    || !defNames[i].equals(h.name) || h.lookMode != defLooks[i]
                    || h.kneeMode != ConfigStore.KNEE_MODE_ADAPTIVE
                    || !defNames[i].equals(s.name) || s.lookMode != defLooks[i]
                    || s.kneeMode != ConfigStore.KNEE_MODE_ADAPTIVE) {
                return false;
            }
            if (h.lowEndLutLiftPct != 0 || s.lowEndLutLiftPct != 0) allOldZeroToe = false;
            int expToe = (i == 0) ? -4 : ((i == 1) ? 0 : 6);
            if (h.lowEndLutLiftPct != expToe || s.lowEndLutLiftPct != expToe) allPrevToes = false;
            if (h.irisMode != firstIris || s.irisMode != firstIris) sameIris = false;
        }
        if (!(allOldZeroToe || (allPrevToes && sameIris))) {
            return false;
        }
        ProfilePresets upgraded = defaults(base);
        for (int i = 0; i < SLOT_COUNT; i++) {
            hdr[i] = upgraded.hdr[i];
            sdr[i] = upgraded.sdr[i];
        }
        return true;
    }

    ProfilePresets copy() {
        ProfilePresets out = new ProfilePresets();
        for (int i = 0; i < SLOT_COUNT; i++) {
            out.hdr[i] = hdr[i].copy();
            out.hdr10p[i] = hdr10p[i].copy();
            out.dv[i] = dv[i].copy();
            out.sdr[i] = sdr[i].copy();
        }
        return out;
    }

    Slot[] slotsFor(boolean isHdr) {
        return slotsFor(isHdr ? ConfigStore.PROFILE_HDR10 : ConfigStore.PROFILE_SDR);
    }

    Slot[] slotsFor(int profile) {
        switch (profile) {
            case ConfigStore.PROFILE_DOLBY_VISION: return dv;
            case ConfigStore.PROFILE_HDR10_PLUS: return hdr10p;
            case ConfigStore.PROFILE_HDR10: return hdr;
            default: return sdr;
        }
    }

    void applySlot(boolean isHdr, int slotIdx, ConfigStore.Settings target) {
        applySlot(isHdr ? ConfigStore.PROFILE_HDR10 : ConfigStore.PROFILE_SDR, slotIdx, target);
    }

    void applySlot(int profile, int slotIdx, ConfigStore.Settings target) {
        if (slotIdx < 0 || slotIdx >= SLOT_COUNT) {
            throw new IllegalArgumentException("Invalid preset slot");
        }
        Slot s = slotsFor(profile)[slotIdx];
        boolean irisChanged = (target.irisMode != s.irisMode);
        target.applyIrisPreset(s.irisMode);
        target.setIrisModeForProfile(profile, s.irisMode);
        switch (profile) {
            case ConfigStore.PROFILE_DOLBY_VISION:
                target.dvLookMode = s.lookMode;
                target.dvToeMode = s.toeMode;
                target.dvLowEndLutLiftPct = s.lowEndLutLiftPct;
                target.dvKneeMode = s.kneeMode;
                target.dvHighlightKneePct = s.highlightKneePct;
                target.dvManualKneeInputPct = s.manualKneeInputPct;
                break;
            case ConfigStore.PROFILE_HDR10_PLUS:
                target.hdr10pLookMode = s.lookMode;
                target.hdr10pToeMode = s.toeMode;
                target.hdr10pLowEndLutLiftPct = s.lowEndLutLiftPct;
                target.hdr10pKneeMode = s.kneeMode;
                target.hdr10pHighlightKneePct = s.highlightKneePct;
                target.hdr10pManualKneeInputPct = s.manualKneeInputPct;
                break;
            case ConfigStore.PROFILE_HDR10:
                target.hdrLookMode = s.lookMode;
                target.hdrToeMode = s.toeMode;
                target.hdrLowEndLutLiftPct = s.lowEndLutLiftPct;
                target.hdrKneeMode = s.kneeMode;
                target.hdrHighlightKneePct = s.highlightKneePct;
                target.hdrManualKneeInputPct = s.manualKneeInputPct;
                target.hdr10UseNativeDtm = s.hdr10UseNativeDtm;
                target.hdr10St2084TrackEnabled = s.hdr10St2084TrackEnabled;
                target.hdr10NativeDtmMidtonePct = s.hdr10NativeDtmMidtonePct;
                target.hdr10NativeDtmHighlightPct = s.hdr10NativeDtmHighlightPct;
                break;
            default:
                target.sdrLookMode = s.lookMode;
                target.sdrToeMode = s.toeMode;
                target.sdrLowEndLutLiftPct = s.lowEndLutLiftPct;
                target.sdrKneeMode = s.kneeMode;
                target.sdrHighlightKneePct = s.highlightKneePct;
                target.sdrManualKneeInputPct = s.manualKneeInputPct;
                target.sdrLutMode = s.sdrLutMode;
                break;
        }
        for (int p = 0; p < ConfigStore.PROFILE_COUNT; p++) {
            ConfigStore.applyScreenLookBaseline(target, p, false, p == profile && irisChanged);
        }
    }

    String saveSlot(boolean isHdr, int slotIdx, String rawName, ConfigStore.Settings src) {
        return saveSlot(isHdr ? ConfigStore.PROFILE_HDR10 : ConfigStore.PROFILE_SDR, slotIdx, rawName, src);
    }

    String saveSlot(int profile, int slotIdx, String rawName, ConfigStore.Settings src) {
        if (slotIdx < 0 || slotIdx >= SLOT_COUNT) return "Invalid preset slot";
        String name = PresetBook.cleanName(rawName);
        if (name == null) return "Preset name must be 1 to " + PresetBook.MAX_NAME_LENGTH + " characters";
        Slot[] arr = slotsFor(profile);
        int mode = (profile == ConfigStore.PROFILE_SDR) ? src.sdrLutMode : ConfigStore.SDR_LUT_KNEE_COMP;
        boolean dtm = (profile == ConfigStore.PROFILE_HDR10) && src.hdr10UseNativeDtm;
        boolean st2084 = (profile == ConfigStore.PROFILE_HDR10) && src.hdr10St2084TrackEnabled;
        int dMid = (profile == ConfigStore.PROFILE_HDR10) ? src.hdr10NativeDtmMidtonePct : 0;
        int dHi = (profile == ConfigStore.PROFILE_HDR10) ? src.hdr10NativeDtmHighlightPct : 0;
        arr[slotIdx] = new Slot(name, src.irisMode, src.lookMode(profile), src.toeMode(profile),
                src.lowEndLutLiftPct(profile), src.kneeMode(profile), src.highlightKneePct(profile),
                src.manualKneeInputPct(profile), mode, dtm, st2084, dMid, dHi);
        return null;
    }

    int matchingSlot(boolean isHdr, ConfigStore.Settings cur) {
        return matchingSlot(isHdr ? ConfigStore.PROFILE_HDR10 : ConfigStore.PROFILE_SDR, cur);
    }

    int matchingSlot(int profile, ConfigStore.Settings cur) {
        Slot[] arr = slotsFor(profile);
        int look = cur.lookMode(profile);
        int tm = cur.toeMode(profile);
        int toe = cur.lowEndLutLiftPct(profile);
        int km = cur.kneeMode(profile);
        int knee = cur.highlightKneePct(profile);
        int mk = cur.manualKneeInputPct(profile);
        for (int i = 0; i < SLOT_COUNT; i++) {
            Slot s = arr[i];
            boolean match = (s.irisMode == cur.irisMode)
                    && (s.lookMode == look)
                    && (s.toeMode == tm)
                    && (s.lowEndLutLiftPct == toe)
                    && (s.kneeMode == km)
                    && (km == ConfigStore.KNEE_MODE_MANUAL_INPUT
                            ? s.manualKneeInputPct == mk
                            : s.highlightKneePct == knee);
            if (profile == ConfigStore.PROFILE_SDR) {
                match = match && (s.sdrLutMode == cur.sdrLutMode);
            } else if (profile == ConfigStore.PROFILE_HDR10) {
                match = match
                        && (s.hdr10UseNativeDtm == cur.hdr10UseNativeDtm)
                        && (s.hdr10St2084TrackEnabled == cur.hdr10St2084TrackEnabled)
                        && (s.hdr10NativeDtmMidtonePct == cur.hdr10NativeDtmMidtonePct)
                        && (s.hdr10NativeDtmHighlightPct == cur.hdr10NativeDtmHighlightPct);
            }
            if (match) return i;
        }
        return -1;
    }

    String toJson() {
        Map<String, Object> m = new LinkedHashMap<>();
        putArray(m, "hdr", hdr, ConfigStore.PROFILE_HDR10);
        putArray(m, "hdr10p", hdr10p, ConfigStore.PROFILE_HDR10_PLUS);
        putArray(m, "dv", dv, ConfigStore.PROFILE_DOLBY_VISION);
        putArray(m, "sdr", sdr, ConfigStore.PROFILE_SDR);
        return SettingsCodec.toJson(m);
    }

    private static void putArray(Map<String, Object> m, String pfx, Slot[] arr, int profile) {
        for (int i = 0; i < SLOT_COUNT; i++) {
            Slot s = arr[i];
            String k = pfx + i + "_";
            m.put(k + "name", s.name);
            m.put(k + "iris", s.irisMode);
            m.put(k + "look", s.lookMode);
            m.put(k + "tm", s.toeMode);
            m.put(k + "toe", s.lowEndLutLiftPct);
            m.put(k + "km", s.kneeMode);
            m.put(k + "knee", s.highlightKneePct);
            m.put(k + "mk", s.manualKneeInputPct);
            if (profile == ConfigStore.PROFILE_SDR) {
                m.put(k + "mode", s.sdrLutMode);
            } else if (profile == ConfigStore.PROFILE_HDR10) {
                m.put(k + "dtm", s.hdr10UseNativeDtm);
                m.put(k + "st2084", s.hdr10St2084TrackEnabled);
                m.put(k + "dmid", s.hdr10NativeDtmMidtonePct);
                m.put(k + "dhi", s.hdr10NativeDtmHighlightPct);
            }
        }
    }

    static ProfilePresets parse(String json, ConfigStore.Settings fallback) {
        ProfilePresets out = defaults(fallback);
        Map<String, Object> m = WebControlServer.parseFlatJsonObject(json);
        int defIris = (fallback != null) ? fallback.irisMode : ConfigStore.IRIS_F40;
        parseArray(m, "hdr", out.hdr, ConfigStore.PROFILE_HDR10, defIris);
        parseArray(m, "hdr10p", out.hdr10p, ConfigStore.PROFILE_HDR10_PLUS, defIris);
        parseArray(m, "dv", out.dv, ConfigStore.PROFILE_DOLBY_VISION, defIris);
        parseArray(m, "sdr", out.sdr, ConfigStore.PROFILE_SDR, defIris);
        return out;
    }

    private static void parseArray(Map<String, Object> m, String pfx, Slot[] arr, int profile, int fallbackIris) {
        for (int i = 0; i < SLOT_COUNT; i++) {
            String k = pfx + i + "_";
            Slot d = arr[i];
            String name = d.name;
            Object rn = m.get(k + "name");
            if (rn instanceof String) {
                String cleaned = PresetBook.cleanName((String) rn);
                if (cleaned != null) name = cleaned;
            }
            int iris = intOr(m.get(k + "iris"), fallbackIris);
            int look = intOr(m.get(k + "look"), d.lookMode);
            int tm = intOr(m.get(k + "tm"), ConfigStore.TOE_MODE_CONSTANT);
            int toe = intOr(m.get(k + "toe"), d.lowEndLutLiftPct);
            int km = intOr(m.get(k + "km"), d.kneeMode);
            int knee = intOr(m.get(k + "knee"), d.highlightKneePct);
            int mk = intOr(m.get(k + "mk"), d.manualKneeInputPct);
            int mode = (profile == ConfigStore.PROFILE_SDR) ? intOr(m.get(k + "mode"), d.sdrLutMode) : ConfigStore.SDR_LUT_KNEE_COMP;
            boolean dtm = (profile == ConfigStore.PROFILE_HDR10) && boolOr(m.get(k + "dtm"), d.hdr10UseNativeDtm);
            boolean st2084 = (profile == ConfigStore.PROFILE_HDR10) && boolOr(m.get(k + "st2084"), d.hdr10St2084TrackEnabled);
            int dMid = (profile == ConfigStore.PROFILE_HDR10) ? intOr(m.get(k + "dmid"), d.hdr10NativeDtmMidtonePct) : 0;
            int dHi = (profile == ConfigStore.PROFILE_HDR10) ? intOr(m.get(k + "dhi"), d.hdr10NativeDtmHighlightPct) : 0;
            arr[i] = new Slot(name, iris, look, tm, toe, km, knee, mk, mode, dtm, st2084, dMid, dHi);
        }
    }

    private static boolean boolOr(Object o, boolean fallback) {
        if (o instanceof Boolean) return (Boolean) o;
        if (o instanceof Long) return ((Long) o) != 0L;
        return fallback;
    }

    private static int intOr(Object o, int fallback) {
        if (o instanceof Long) {
            long v = (Long) o;
            if (v >= Integer.MIN_VALUE && v <= Integer.MAX_VALUE) return (int) v;
        }
        return fallback;
    }

    String toApiJson(ConfigStore.Settings cur) {
        int hdrActive = (cur != null) ? matchingSlot(ConfigStore.PROFILE_HDR10, cur) : -1;
        int hdr10pActive = (cur != null) ? matchingSlot(ConfigStore.PROFILE_HDR10_PLUS, cur) : -1;
        int dvActive = (cur != null) ? matchingSlot(ConfigStore.PROFILE_DOLBY_VISION, cur) : -1;
        int sdrActive = (cur != null) ? matchingSlot(ConfigStore.PROFILE_SDR, cur) : -1;
        StringBuilder sb = new StringBuilder(1400);
        sb.append("{\"hdrActive\":").append(hdrActive)
                .append(",\"hdr10pActive\":").append(hdr10pActive)
                .append(",\"dvActive\":").append(dvActive)
                .append(",\"sdrActive\":").append(sdrActive)
                .append(",\"hdr\":[");
        appendApiArray(sb, hdr, ConfigStore.PROFILE_HDR10);
        sb.append("],\"hdr10p\":[");
        appendApiArray(sb, hdr10p, ConfigStore.PROFILE_HDR10_PLUS);
        sb.append("],\"dv\":[");
        appendApiArray(sb, dv, ConfigStore.PROFILE_DOLBY_VISION);
        sb.append("],\"sdr\":[");
        appendApiArray(sb, sdr, ConfigStore.PROFILE_SDR);
        sb.append("]}");
        return sb.toString();
    }

    private static void appendApiArray(StringBuilder sb, Slot[] arr, int profile) {
        for (int i = 0; i < SLOT_COUNT; i++) {
            if (i > 0) sb.append(',');
            Slot s = arr[i];
            sb.append("{\"slot\":").append(i)
                    .append(",\"name\":\"").append(WebControlServer.jsonEscape(s.name)).append('"')
                    .append(",\"irisMode\":").append(s.irisMode)
                    .append(",\"lookMode\":").append(s.lookMode)
                    .append(",\"toeMode\":").append(s.toeMode)
                    .append(",\"lowEndLutLiftPct\":").append(s.lowEndLutLiftPct)
                    .append(",\"kneeMode\":").append(s.kneeMode)
                    .append(",\"highlightKneePct\":").append(s.highlightKneePct)
                    .append(",\"manualKneeInputPct\":").append(s.manualKneeInputPct);
            if (profile == ConfigStore.PROFILE_SDR) {
                sb.append(",\"sdrLutMode\":").append(s.sdrLutMode);
            } else if (profile == ConfigStore.PROFILE_HDR10) {
                sb.append(",\"hdr10UseNativeDtm\":").append(s.hdr10UseNativeDtm)
                        .append(",\"hdr10St2084TrackEnabled\":").append(s.hdr10St2084TrackEnabled)
                        .append(",\"hdr10NativeDtmMidtonePct\":").append(s.hdr10NativeDtmMidtonePct)
                        .append(",\"hdr10NativeDtmHighlightPct\":").append(s.hdr10NativeDtmHighlightPct);
            }
            sb.append('}');
        }
    }
}
