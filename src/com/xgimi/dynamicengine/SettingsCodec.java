package com.xgimi.dynamicengine;

import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** Converts settings to and from flat JSON for the Web Remote, presets and backup files. */
final class SettingsCodec {
    static final String BACKUP_FORMAT = "xgimi-dynamic-engine-backup";
    private static final long BACKUP_VERSION = 1L;

    /** Machine calibration and display options: kept in backups, but never changed by a preset. */
    private static final Set<String> NOT_IN_PRESETS = new HashSet<>(Arrays.asList(
            "screenSizeInches", "screenGainPct",
            "sdrScreenSizeInches", "sdrScreenGainPct",
            "hdrScreenSizeInches", "hdrScreenGainPct",
            "hdr10pScreenSizeInches", "hdr10pScreenGainPct",
            "dvScreenSizeInches", "dvScreenGainPct",
            "measuredPeakNits", "laserCurveMode", "rgbTrimMode",
            "lowLaserRedTrimPct", "lowLaserGreenTrimPct", "lowLaserBlueTrimPct",
            "hudEnabled", "blockNativeDble",
            "opticalScatterGuardEnabled", "irisMode", "autoIrisPerFormat",
            "sdrIrisMode", "hdrIrisMode", "hdr10pIrisMode", "dvIrisMode",
            "nativeContrastRatio", "ansiContrastRatio"));

    private SettingsCodec() {}

    static final class Backup {
        ConfigStore.Settings settings;
        PresetBook presets; // null if the file has none
        ProfilePresets profilePresets; // null if the file has none
    }

    /** Everything worth backing up. The PIN, web port and engine on/off state are deliberately left out. */
    private static Map<String, Object> toMap(ConfigStore.Settings s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("screenSizeInches", s.hdrScreenSizeInches);
        m.put("screenGainPct", s.hdrScreenGainPct);
        m.put("sdrScreenSizeInches", s.sdrScreenSizeInches);
        m.put("sdrScreenGainPct", s.sdrScreenGainPct);
        m.put("hdrScreenSizeInches", s.hdrScreenSizeInches);
        m.put("hdrScreenGainPct", s.hdrScreenGainPct);
        m.put("hdr10pScreenSizeInches", s.hdr10pScreenSizeInches);
        m.put("hdr10pScreenGainPct", s.hdr10pScreenGainPct);
        m.put("dvScreenSizeInches", s.dvScreenSizeInches);
        m.put("dvScreenGainPct", s.dvScreenGainPct);
        m.put("hdrLookMode", s.hdrLookMode);
        m.put("hdr10pLookMode", s.hdr10pLookMode);
        m.put("dvLookMode", s.dvLookMode);
        m.put("sdrLookMode", s.sdrLookMode);
        m.put("sdrDimmingFloor", s.sdrDimmingFloor);
        m.put("sdrDimmingStrength", s.sdrDimmingStrength);
        m.put("sdrLutCompensationEnabled", s.sdrLutCompensationEnabled);
        m.put("sdrHighlightKneePct", s.sdrHighlightKneePct);
        m.put("sdrKneeMode", s.sdrKneeMode);
        m.put("sdrManualKneeInputPct", s.sdrManualKneeInputPct);
        m.put("sdrLowEndLutLiftPct", s.sdrLowEndLutLiftPct);
        m.put("sdrToeMode", s.sdrToeMode);
        m.put("sdrLutMode", s.sdrLutMode);
        m.put("hdrDimmingFloor", s.hdrDimmingFloor);
        m.put("hdrDimmingStrength", s.hdrDimmingStrength);
        m.put("hdrLutCompensationEnabled", s.hdrLutCompensationEnabled);
        m.put("hdrHighlightKneePct", s.hdrHighlightKneePct);
        m.put("hdrKneeMode", s.hdrKneeMode);
        m.put("hdrManualKneeInputPct", s.hdrManualKneeInputPct);
        m.put("hdrLowEndLutLiftPct", s.hdrLowEndLutLiftPct);
        m.put("hdrToeMode", s.hdrToeMode);
        m.put("hdr10UseNativeDtm", s.hdr10UseNativeDtm);
        m.put("hdr10St2084TrackEnabled", s.hdr10St2084TrackEnabled);
        m.put("hdrAntiClipEnabled", s.hdrAntiClipEnabled);
        m.put("hdr10NativeDtmMidtonePct", s.hdr10NativeDtmMidtonePct);
        m.put("hdr10NativeDtmHighlightPct", s.hdr10NativeDtmHighlightPct);
        m.put("hdr10pDimmingFloor", s.hdr10pDimmingFloor);
        m.put("hdr10pDimmingStrength", s.hdr10pDimmingStrength);
        m.put("hdr10pLutCompensationEnabled", s.hdr10pLutCompensationEnabled);
        m.put("hdr10pHighlightKneePct", s.hdr10pHighlightKneePct);
        m.put("hdr10pKneeMode", s.hdr10pKneeMode);
        m.put("hdr10pManualKneeInputPct", s.hdr10pManualKneeInputPct);
        m.put("hdr10pLowEndLutLiftPct", s.hdr10pLowEndLutLiftPct);
        m.put("hdr10pToeMode", s.hdr10pToeMode);
        m.put("dvDimmingFloor", s.dvDimmingFloor);
        m.put("dvDimmingStrength", s.dvDimmingStrength);
        m.put("dvLutCompensationEnabled", s.dvLutCompensationEnabled);
        m.put("dvHighlightKneePct", s.dvHighlightKneePct);
        m.put("dvKneeMode", s.dvKneeMode);
        m.put("dvManualKneeInputPct", s.dvManualKneeInputPct);
        m.put("dvLowEndLutLiftPct", s.dvLowEndLutLiftPct);
        m.put("dvToeMode", s.dvToeMode);
        m.put("brightenSpeed", s.brightenSpeed);
        m.put("dimSpeed", s.dimSpeed);
        m.put("fftbEnabled", s.fftbEnabled);
        m.put("fftbSensitivity", s.fftbSensitivity);
        m.put("fftbFadeMode", s.fftbFadeMode);
        m.put("subtitleMaskPct", s.subtitleMaskPct);
        m.put("measuredPeakNits", s.measuredPeakNits);
        m.put("laserCurveMode", s.laserCurveMode);
        m.put("rgbTrimMode", s.rgbTrimMode);
        m.put("lowLaserRedTrimPct", s.lowLaserRedTrimPct);
        m.put("lowLaserGreenTrimPct", s.lowLaserGreenTrimPct);
        m.put("lowLaserBlueTrimPct", s.lowLaserBlueTrimPct);
        m.put("hudEnabled", s.hudEnabled);
        m.put("blockNativeDble", s.blockNativeDble);
        m.put("opticalScatterGuardEnabled", s.opticalScatterGuardEnabled);
        m.put("irisMode", s.irisMode);
        m.put("autoIrisPerFormat", s.autoIrisPerFormat);
        m.put("sdrIrisMode", s.sdrIrisMode);
        m.put("hdrIrisMode", s.hdrIrisMode);
        m.put("hdr10pIrisMode", s.hdr10pIrisMode);
        m.put("dvIrisMode", s.dvIrisMode);
        m.put("nativeContrastRatio", s.nativeContrastRatio);
        m.put("ansiContrastRatio", s.ansiContrastRatio);
        return m;
    }

    static String toJson(Map<String, ?> m) {
        StringBuilder sb = new StringBuilder("{");
        for (Map.Entry<String, ?> e : m.entrySet()) {
            if (sb.length() > 1) sb.append(',');
            sb.append('"').append(WebControlServer.jsonEscape(e.getKey())).append("\":");
            Object v = e.getValue();
            if (v instanceof String) sb.append('"').append(WebControlServer.jsonEscape((String) v)).append('"');
            else sb.append(v);
        }
        return sb.append('}').toString();
    }

    static String presetJson(ConfigStore.Settings s) {
        Map<String, Object> m = toMap(s);
        m.keySet().removeAll(NOT_IN_PRESETS);
        return toJson(m);
    }

    /** Returns a copy of current with the preset's picture settings applied. */
    static ConfigStore.Settings withPreset(ConfigStore.Settings current, String presetJson) {
        Map<String, Object> m = new HashMap<>(WebControlServer.parseFlatJsonObject(presetJson));
        m.keySet().retainAll(toMap(current).keySet());
        m.keySet().removeAll(NOT_IN_PRESETS);
        ConfigStore.Settings next = current.copy();
        String err = apply(m, next);
        if (err != null) throw new IllegalArgumentException(err);
        return next;
    }

    static String exportBackup(ConfigStore.Settings s, PresetBook presets) {
        return exportBackup(s, presets, null);
    }

    static String exportBackup(ConfigStore.Settings s, PresetBook presets, ProfilePresets profilePresets) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("format", BACKUP_FORMAT);
        m.put("formatVersion", BACKUP_VERSION);
        m.putAll(toMap(s));
        m.put("presets", presets.toJson());
        if (profilePresets != null) {
            m.put("profilePresets", profilePresets.toJson());
        }
        return toJson(m);
    }

    /** Validates the whole file before returning, so a bad file never changes anything. */
    static Backup importBackup(String json, ConfigStore.Settings current) {
        Map<String, Object> m = new HashMap<>(WebControlServer.parseFlatJsonObject(json));
        if (!BACKUP_FORMAT.equals(m.get("format"))) {
            throw new IllegalArgumentException("Not a Dynamic Engine backup file");
        }
        if (!Long.valueOf(BACKUP_VERSION).equals(m.get("formatVersion"))) {
            throw new IllegalArgumentException("Unsupported backup version");
        }
        Backup b = new Backup();
        Object presets = m.get("presets");
        if (presets != null) {
            if (!(presets instanceof String)) throw new IllegalArgumentException("Invalid presets");
            b.presets = PresetBook.parse((String) presets);
        }
        Object pp = m.get("profilePresets");
        if (pp != null) {
            if (!(pp instanceof String)) throw new IllegalArgumentException("Invalid profilePresets");
            b.profilePresets = ProfilePresets.parse((String) pp, current);
        }
        m.keySet().retainAll(toMap(current).keySet());
        b.settings = current.copy();
        String err = apply(m, b.settings);
        if (err != null) throw new IllegalArgumentException(err);
        return b;
    }

    private static Boolean asBool(Object o) { return (o instanceof Boolean) ? (Boolean) o : null; }

    private static Integer asInt(Object o) {
        if (o instanceof Long) {
            long l = (Long) o;
            if (l >= Integer.MIN_VALUE && l <= Integer.MAX_VALUE) return (int) l;
        }
        return null;
    }

    /** Applies every known key to next (clamped). Returns an error message, or null if all values were valid. */
    static String apply(Map<String, Object> json, ConfigStore.Settings next) {
        if (json.containsKey("enabled")) {
            Boolean v = asBool(json.get("enabled"));
            if (v == null) return "Invalid enabled";
            next.enabled = v;
        }
        boolean screenChanged = false;
        boolean sdrScreenChanged = false;
        boolean hdrScreenChanged = false;
        boolean hdr10pScreenChanged = false;
        boolean dvScreenChanged = false;
        boolean hdrLookChanged = false;
        boolean hdr10pLookChanged = false;
        boolean dvLookChanged = false;
        boolean sdrLookChanged = false;
        if (json.containsKey("screenSizeInches")) {
            Integer v = asInt(json.get("screenSizeInches"));
            if (v == null) return "Invalid screenSizeInches";
            next.setAllScreenSizeInches(v);
            screenChanged = true;
        }
        if (json.containsKey("screenGainPct")) {
            Integer v = asInt(json.get("screenGainPct"));
            if (v == null) return "Invalid screenGainPct";
            next.setAllScreenGainPct(v);
            screenChanged = true;
        }
        if (json.containsKey("sdrScreenSizeInches")) {
            Integer v = asInt(json.get("sdrScreenSizeInches"));
            if (v == null) return "Invalid sdrScreenSizeInches";
            next.setScreenSizeInches(ConfigStore.PROFILE_SDR, v);
            sdrScreenChanged = true;
        }
        if (json.containsKey("sdrScreenGainPct")) {
            Integer v = asInt(json.get("sdrScreenGainPct"));
            if (v == null) return "Invalid sdrScreenGainPct";
            next.setScreenGainPct(ConfigStore.PROFILE_SDR, v);
            sdrScreenChanged = true;
        }
        if (json.containsKey("hdrScreenSizeInches")) {
            Integer v = asInt(json.get("hdrScreenSizeInches"));
            if (v == null) return "Invalid hdrScreenSizeInches";
            next.setScreenSizeInches(ConfigStore.PROFILE_HDR10, v);
            hdrScreenChanged = true;
        }
        if (json.containsKey("hdrScreenGainPct")) {
            Integer v = asInt(json.get("hdrScreenGainPct"));
            if (v == null) return "Invalid hdrScreenGainPct";
            next.setScreenGainPct(ConfigStore.PROFILE_HDR10, v);
            hdrScreenChanged = true;
        }
        if (json.containsKey("hdr10pScreenSizeInches")) {
            Integer v = asInt(json.get("hdr10pScreenSizeInches"));
            if (v == null) return "Invalid hdr10pScreenSizeInches";
            next.setScreenSizeInches(ConfigStore.PROFILE_HDR10_PLUS, v);
            hdr10pScreenChanged = true;
        }
        if (json.containsKey("hdr10pScreenGainPct")) {
            Integer v = asInt(json.get("hdr10pScreenGainPct"));
            if (v == null) return "Invalid hdr10pScreenGainPct";
            next.setScreenGainPct(ConfigStore.PROFILE_HDR10_PLUS, v);
            hdr10pScreenChanged = true;
        }
        if (json.containsKey("dvScreenSizeInches")) {
            Integer v = asInt(json.get("dvScreenSizeInches"));
            if (v == null) return "Invalid dvScreenSizeInches";
            next.setScreenSizeInches(ConfigStore.PROFILE_DOLBY_VISION, v);
            dvScreenChanged = true;
        }
        if (json.containsKey("dvScreenGainPct")) {
            Integer v = asInt(json.get("dvScreenGainPct"));
            if (v == null) return "Invalid dvScreenGainPct";
            next.setScreenGainPct(ConfigStore.PROFILE_DOLBY_VISION, v);
            dvScreenChanged = true;
        }
        if (json.containsKey("hdrLookMode")) {
            Integer v = asInt(json.get("hdrLookMode"));
            if (v == null) return "Invalid hdrLookMode";
            next.hdrLookMode = ConfigStore.clamp(v, ConfigStore.LOOK_DARK, ConfigStore.LOOK_BRIGHT);
            hdrLookChanged = true;
        }
        if (json.containsKey("hdr10pLookMode")) {
            Integer v = asInt(json.get("hdr10pLookMode"));
            if (v == null) return "Invalid hdr10pLookMode";
            next.hdr10pLookMode = ConfigStore.clamp(v, ConfigStore.LOOK_DARK, ConfigStore.LOOK_BRIGHT);
            hdr10pLookChanged = true;
        }
        if (json.containsKey("dvLookMode")) {
            Integer v = asInt(json.get("dvLookMode"));
            if (v == null) return "Invalid dvLookMode";
            next.dvLookMode = ConfigStore.clamp(v, ConfigStore.LOOK_DARK, ConfigStore.LOOK_BRIGHT);
            dvLookChanged = true;
        }
        if (json.containsKey("sdrLookMode")) {
            Integer v = asInt(json.get("sdrLookMode"));
            if (v == null) return "Invalid sdrLookMode";
            next.sdrLookMode = ConfigStore.clamp(v, ConfigStore.LOOK_DARK, ConfigStore.LOOK_BRIGHT);
            sdrLookChanged = true;
        }
        if (json.containsKey("irisMode")) {
            Integer v = asInt(json.get("irisMode"));
            if (v == null) return "Invalid irisMode";
            next.applyIrisPreset(v);
            Object ap = json.get("activeProfile");
            if (ap instanceof String) {
                String p = ((String) ap).trim().toLowerCase(java.util.Locale.US);
                if ("sdr".equals(p)) next.setIrisModeForProfile(ConfigStore.PROFILE_SDR, next.irisMode);
                else if ("hdr".equals(p) || "hdr10".equals(p)) next.setIrisModeForProfile(ConfigStore.PROFILE_HDR10, next.irisMode);
                else if ("hdr10p".equals(p) || "hdr10+".equals(p)) next.setIrisModeForProfile(ConfigStore.PROFILE_HDR10_PLUS, next.irisMode);
                else if ("dv".equals(p) || "dolby".equals(p)) next.setIrisModeForProfile(ConfigStore.PROFILE_DOLBY_VISION, next.irisMode);
            }
            screenChanged = true;
        }
        if (json.containsKey("autoIrisPerFormat")) {
            Boolean v = asBool(json.get("autoIrisPerFormat"));
            if (v == null) return "Invalid autoIrisPerFormat";
            next.autoIrisPerFormat = v;
        }
        if (json.containsKey("sdrIrisMode")) {
            Integer v = asInt(json.get("sdrIrisMode"));
            if (v == null) return "Invalid sdrIrisMode";
            next.setIrisModeForProfile(ConfigStore.PROFILE_SDR, v);
        }
        if (json.containsKey("hdrIrisMode")) {
            Integer v = asInt(json.get("hdrIrisMode"));
            if (v == null) return "Invalid hdrIrisMode";
            next.setIrisModeForProfile(ConfigStore.PROFILE_HDR10, v);
        }
        if (json.containsKey("hdr10pIrisMode")) {
            Integer v = asInt(json.get("hdr10pIrisMode"));
            if (v == null) return "Invalid hdr10pIrisMode";
            next.setIrisModeForProfile(ConfigStore.PROFILE_HDR10_PLUS, v);
        }
        if (json.containsKey("dvIrisMode")) {
            Integer v = asInt(json.get("dvIrisMode"));
            if (v == null) return "Invalid dvIrisMode";
            next.setIrisModeForProfile(ConfigStore.PROFILE_DOLBY_VISION, v);
        }
        // Recalculate photometric baseline first so any explicit manual overrides in the same patch win
        if (screenChanged && !json.containsKey("hdrDimmingFloor")
                && !json.containsKey("sdrDimmingFloor") && !json.containsKey("measuredPeakNits")) {
            ConfigStore.applyScreenBaselineBoth(next, false);
        } else {
            if (hdrScreenChanged && !json.containsKey("hdrDimmingFloor")) {
                ConfigStore.applyScreenLookBaseline(next, ConfigStore.PROFILE_HDR10, false, !json.containsKey("measuredPeakNits"));
            }
            if (sdrScreenChanged && !json.containsKey("sdrDimmingFloor")) {
                ConfigStore.applyScreenLookBaseline(next, ConfigStore.PROFILE_SDR, false, false);
            }
            if (hdr10pScreenChanged && !json.containsKey("hdr10pDimmingFloor")) {
                ConfigStore.applyScreenLookBaseline(next, ConfigStore.PROFILE_HDR10_PLUS, false, false);
            }
            if (dvScreenChanged && !json.containsKey("dvDimmingFloor")) {
                ConfigStore.applyScreenLookBaseline(next, ConfigStore.PROFILE_DOLBY_VISION, false, false);
            }
        }
        if (hdrLookChanged && !json.containsKey("hdrDimmingFloor")) {
            ConfigStore.applyScreenLookBaseline(next, ConfigStore.PROFILE_HDR10, !json.containsKey("hdrHighlightKneePct"), false);
        }
        if (hdr10pLookChanged && !json.containsKey("hdr10pDimmingFloor")) {
            ConfigStore.applyScreenLookBaseline(next, ConfigStore.PROFILE_HDR10_PLUS, !json.containsKey("hdr10pHighlightKneePct"), false);
        }
        if (dvLookChanged && !json.containsKey("dvDimmingFloor")) {
            ConfigStore.applyScreenLookBaseline(next, ConfigStore.PROFILE_DOLBY_VISION, !json.containsKey("dvHighlightKneePct"), false);
        }
        if (sdrLookChanged && !json.containsKey("sdrDimmingFloor")) {
            ConfigStore.applyScreenLookBaseline(next, ConfigStore.PROFILE_SDR, !json.containsKey("sdrHighlightKneePct"), false);
        }
        if (json.containsKey("sdrDimmingFloor")) {
            Integer v = asInt(json.get("sdrDimmingFloor"));
            if (v == null) return "Invalid sdrDimmingFloor";
            next.sdrDimmingFloor = ConfigStore.clamp(v, 3, 300);
        }
        if (json.containsKey("sdrDimmingStrength")) {
            Integer v = asInt(json.get("sdrDimmingStrength"));
            if (v == null) return "Invalid sdrDimmingStrength";
            next.sdrDimmingStrength = ConfigStore.clamp(v, ConfigStore.STRENGTH_SUBTLE, ConfigStore.STRENGTH_DEEP);
            next.sdrMaxLinearGain = (float) ConfigStore.defaultMaxGainForStrength(next.sdrDimmingStrength);
        }
        if (json.containsKey("sdrLutCompensationEnabled")) {
            Boolean v = asBool(json.get("sdrLutCompensationEnabled"));
            if (v == null) return "Invalid sdrLutCompensationEnabled";
            next.sdrLutCompensationEnabled = v;
        }
        if (json.containsKey("sdrHighlightKneePct")) {
            Integer v = asInt(json.get("sdrHighlightKneePct"));
            if (v == null) return "Invalid sdrHighlightKneePct";
            next.sdrHighlightKneePct = ConfigStore.snapKnee(v);
        }
        if (json.containsKey("sdrKneeMode")) {
            Integer v = asInt(json.get("sdrKneeMode"));
            if (v == null) return "Invalid sdrKneeMode";
            next.sdrKneeMode = ConfigStore.clamp(v, ConfigStore.KNEE_MODE_ADAPTIVE, ConfigStore.KNEE_MODE_MANUAL_INPUT);
        }
        if (json.containsKey("sdrManualKneeInputPct")) {
            Integer v = asInt(json.get("sdrManualKneeInputPct"));
            if (v == null) return "Invalid sdrManualKneeInputPct";
            next.sdrManualKneeInputPct = ConfigStore.clampManualKnee(v);
        }
        if (json.containsKey("sdrLowEndLutLiftPct")) {
            Integer v = asInt(json.get("sdrLowEndLutLiftPct"));
            if (v == null) return "Invalid sdrLowEndLutLiftPct";
            next.sdrLowEndLutLiftPct = ConfigStore.clamp(v, ConfigStore.LOW_END_LUT_MIN, ConfigStore.LOW_END_LUT_MAX);
        }
        if (json.containsKey("sdrToeMode")) {
            Integer v = asInt(json.get("sdrToeMode"));
            if (v == null) return "Invalid sdrToeMode";
            next.sdrToeMode = ConfigStore.clamp(v, ConfigStore.TOE_MODE_CONSTANT, ConfigStore.TOE_MODE_DYNAMIC);
        }
        if (json.containsKey("sdrLutMode")) {
            Integer v = asInt(json.get("sdrLutMode"));
            if (v == null) return "Invalid sdrLutMode";
            next.sdrLutMode = ConfigStore.clamp(v, ConfigStore.SDR_LUT_KNEE_COMP, ConfigStore.SDR_LUT_DYNAMIC_GAMMA);
        }
        if (json.containsKey("hdrDimmingFloor")) {
            Integer v = asInt(json.get("hdrDimmingFloor"));
            if (v == null) return "Invalid hdrDimmingFloor";
            next.hdrDimmingFloor = ConfigStore.clamp(v, 3, 300);
        }
        if (json.containsKey("hdrDimmingStrength")) {
            Integer v = asInt(json.get("hdrDimmingStrength"));
            if (v == null) return "Invalid hdrDimmingStrength";
            next.hdrDimmingStrength = ConfigStore.clamp(v, ConfigStore.STRENGTH_SUBTLE, ConfigStore.STRENGTH_DEEP);
            next.hdrMaxLinearGain = (float) ConfigStore.defaultMaxGainForStrength(next.hdrDimmingStrength);
        }
        if (json.containsKey("hdrLutCompensationEnabled")) {
            Boolean v = asBool(json.get("hdrLutCompensationEnabled"));
            if (v == null) return "Invalid hdrLutCompensationEnabled";
            next.hdrLutCompensationEnabled = v;
        }
        if (json.containsKey("hdrHighlightKneePct")) {
            Integer v = asInt(json.get("hdrHighlightKneePct"));
            if (v == null) return "Invalid hdrHighlightKneePct";
            next.hdrHighlightKneePct = ConfigStore.snapKnee(v);
        }
        if (json.containsKey("hdrKneeMode")) {
            Integer v = asInt(json.get("hdrKneeMode"));
            if (v == null) return "Invalid hdrKneeMode";
            next.hdrKneeMode = ConfigStore.clamp(v, ConfigStore.KNEE_MODE_ADAPTIVE, ConfigStore.KNEE_MODE_MANUAL_INPUT);
        }
        if (json.containsKey("hdrManualKneeInputPct")) {
            Integer v = asInt(json.get("hdrManualKneeInputPct"));
            if (v == null) return "Invalid hdrManualKneeInputPct";
            next.hdrManualKneeInputPct = ConfigStore.clampManualKnee(v);
        }
        if (json.containsKey("hdrLowEndLutLiftPct")) {
            Integer v = asInt(json.get("hdrLowEndLutLiftPct"));
            if (v == null) return "Invalid hdrLowEndLutLiftPct";
            next.hdrLowEndLutLiftPct = ConfigStore.clamp(v, ConfigStore.LOW_END_LUT_MIN, ConfigStore.LOW_END_LUT_MAX);
        }
        if (json.containsKey("hdrToeMode")) {
            Integer v = asInt(json.get("hdrToeMode"));
            if (v == null) return "Invalid hdrToeMode";
            next.hdrToeMode = ConfigStore.clamp(v, ConfigStore.TOE_MODE_CONSTANT, ConfigStore.TOE_MODE_DYNAMIC);
        }
        if (json.containsKey("hdr10UseNativeDtm")) {
            Boolean v = asBool(json.get("hdr10UseNativeDtm"));
            if (v == null) return "Invalid hdr10UseNativeDtm";
            next.hdr10UseNativeDtm = v;
        }
        if (json.containsKey("hdr10St2084TrackEnabled")) {
            Boolean v = asBool(json.get("hdr10St2084TrackEnabled"));
            if (v == null) return "Invalid hdr10St2084TrackEnabled";
            next.hdr10St2084TrackEnabled = v;
        }
        if (json.containsKey("hdrAntiClipEnabled")) {
            Boolean v = asBool(json.get("hdrAntiClipEnabled"));
            if (v == null) return "Invalid hdrAntiClipEnabled";
            next.hdrAntiClipEnabled = v;
        }
        if (json.containsKey("hdr10NativeDtmMidtonePct")) {
            Integer v = asInt(json.get("hdr10NativeDtmMidtonePct"));
            if (v == null) return "Invalid hdr10NativeDtmMidtonePct";
            next.hdr10NativeDtmMidtonePct = ConfigStore.clamp(v, ConfigStore.LOW_END_LUT_MIN, ConfigStore.LOW_END_LUT_MAX);
        }
        if (json.containsKey("hdr10NativeDtmHighlightPct")) {
            Integer v = asInt(json.get("hdr10NativeDtmHighlightPct"));
            if (v == null) return "Invalid hdr10NativeDtmHighlightPct";
            next.hdr10NativeDtmHighlightPct = ConfigStore.clamp(v, ConfigStore.LOW_END_LUT_MIN, ConfigStore.LOW_END_LUT_MAX);
        }
        if (json.containsKey("hdr10pDimmingFloor")) {
            Integer v = asInt(json.get("hdr10pDimmingFloor"));
            if (v == null) return "Invalid hdr10pDimmingFloor";
            next.hdr10pDimmingFloor = ConfigStore.clamp(v, 3, 300);
        }
        if (json.containsKey("hdr10pDimmingStrength")) {
            Integer v = asInt(json.get("hdr10pDimmingStrength"));
            if (v == null) return "Invalid hdr10pDimmingStrength";
            next.hdr10pDimmingStrength = ConfigStore.clamp(v, ConfigStore.STRENGTH_SUBTLE, ConfigStore.STRENGTH_DEEP);
            next.hdr10pMaxLinearGain = (float) ConfigStore.defaultMaxGainForStrength(next.hdr10pDimmingStrength);
        }
        if (json.containsKey("hdr10pLutCompensationEnabled")) {
            Boolean v = asBool(json.get("hdr10pLutCompensationEnabled"));
            if (v == null) return "Invalid hdr10pLutCompensationEnabled";
            next.hdr10pLutCompensationEnabled = v;
        }
        if (json.containsKey("hdr10pHighlightKneePct")) {
            Integer v = asInt(json.get("hdr10pHighlightKneePct"));
            if (v == null) return "Invalid hdr10pHighlightKneePct";
            next.hdr10pHighlightKneePct = ConfigStore.snapKnee(v);
        }
        if (json.containsKey("hdr10pKneeMode")) {
            Integer v = asInt(json.get("hdr10pKneeMode"));
            if (v == null) return "Invalid hdr10pKneeMode";
            next.hdr10pKneeMode = ConfigStore.clamp(v, ConfigStore.KNEE_MODE_ADAPTIVE, ConfigStore.KNEE_MODE_MANUAL_INPUT);
        }
        if (json.containsKey("hdr10pManualKneeInputPct")) {
            Integer v = asInt(json.get("hdr10pManualKneeInputPct"));
            if (v == null) return "Invalid hdr10pManualKneeInputPct";
            next.hdr10pManualKneeInputPct = ConfigStore.clampManualKnee(v);
        }
        if (json.containsKey("hdr10pLowEndLutLiftPct")) {
            Integer v = asInt(json.get("hdr10pLowEndLutLiftPct"));
            if (v == null) return "Invalid hdr10pLowEndLutLiftPct";
            next.hdr10pLowEndLutLiftPct = ConfigStore.clamp(v, ConfigStore.LOW_END_LUT_MIN, ConfigStore.LOW_END_LUT_MAX);
        }
        if (json.containsKey("hdr10pToeMode")) {
            Integer v = asInt(json.get("hdr10pToeMode"));
            if (v == null) return "Invalid hdr10pToeMode";
            next.hdr10pToeMode = ConfigStore.clamp(v, ConfigStore.TOE_MODE_CONSTANT, ConfigStore.TOE_MODE_DYNAMIC);
        }
        if (json.containsKey("dvDimmingFloor")) {
            Integer v = asInt(json.get("dvDimmingFloor"));
            if (v == null) return "Invalid dvDimmingFloor";
            next.dvDimmingFloor = ConfigStore.clamp(v, 3, 300);
        }
        if (json.containsKey("dvDimmingStrength")) {
            Integer v = asInt(json.get("dvDimmingStrength"));
            if (v == null) return "Invalid dvDimmingStrength";
            next.dvDimmingStrength = ConfigStore.clamp(v, ConfigStore.STRENGTH_SUBTLE, ConfigStore.STRENGTH_DEEP);
            next.dvMaxLinearGain = (float) ConfigStore.defaultMaxGainForStrength(next.dvDimmingStrength);
        }
        if (json.containsKey("dvLutCompensationEnabled")) {
            Boolean v = asBool(json.get("dvLutCompensationEnabled"));
            if (v == null) return "Invalid dvLutCompensationEnabled";
            next.dvLutCompensationEnabled = v;
        }
        if (json.containsKey("dvHighlightKneePct")) {
            Integer v = asInt(json.get("dvHighlightKneePct"));
            if (v == null) return "Invalid dvHighlightKneePct";
            next.dvHighlightKneePct = ConfigStore.snapKnee(v);
        }
        if (json.containsKey("dvKneeMode")) {
            Integer v = asInt(json.get("dvKneeMode"));
            if (v == null) return "Invalid dvKneeMode";
            next.dvKneeMode = ConfigStore.clamp(v, ConfigStore.KNEE_MODE_ADAPTIVE, ConfigStore.KNEE_MODE_MANUAL_INPUT);
        }
        if (json.containsKey("dvManualKneeInputPct")) {
            Integer v = asInt(json.get("dvManualKneeInputPct"));
            if (v == null) return "Invalid dvManualKneeInputPct";
            next.dvManualKneeInputPct = ConfigStore.clampManualKnee(v);
        }
        if (json.containsKey("dvLowEndLutLiftPct")) {
            Integer v = asInt(json.get("dvLowEndLutLiftPct"));
            if (v == null) return "Invalid dvLowEndLutLiftPct";
            next.dvLowEndLutLiftPct = ConfigStore.clamp(v, ConfigStore.LOW_END_LUT_MIN, ConfigStore.LOW_END_LUT_MAX);
        }
        if (json.containsKey("dvToeMode")) {
            Integer v = asInt(json.get("dvToeMode"));
            if (v == null) return "Invalid dvToeMode";
            next.dvToeMode = ConfigStore.clamp(v, ConfigStore.TOE_MODE_CONSTANT, ConfigStore.TOE_MODE_DYNAMIC);
        }
        if (json.containsKey("laserCurveMode")) {
            Integer v = asInt(json.get("laserCurveMode"));
            if (v == null) return "Invalid laserCurveMode";
            next.laserCurveMode = ConfigStore.clamp(v, ConfigStore.LASER_CURVE_LINEAR, ConfigStore.LASER_CURVE_DEEP_DIODE);
        }
        if (json.containsKey("measuredPeakNits")) {
            Integer v = asInt(json.get("measuredPeakNits"));
            if (v == null) return "Invalid measuredPeakNits";
            next.measuredPeakNits = ConfigStore.clamp(v, ConfigStore.PEAK_NITS_MIN, ConfigStore.PEAK_NITS_MAX);
        }
        if (json.containsKey("rgbTrimMode")) {
            Integer v = asInt(json.get("rgbTrimMode"));
            if (v == null) return "Invalid rgbTrimMode";
            next.rgbTrimMode = ConfigStore.clamp(v, ConfigStore.TRIM_MODE_UNIFORM, ConfigStore.TRIM_MODE_SHADOW_BIAS);
        }
        if (json.containsKey("lowLaserRedTrimPct")) {
            Integer v = asInt(json.get("lowLaserRedTrimPct"));
            if (v == null) return "Invalid lowLaserRedTrimPct";
            next.lowLaserRedTrimPct = ConfigStore.clamp(v, ConfigStore.RGB_TRIM_MIN, ConfigStore.RGB_TRIM_MAX);
        }
        if (json.containsKey("lowLaserGreenTrimPct")) {
            Integer v = asInt(json.get("lowLaserGreenTrimPct"));
            if (v == null) return "Invalid lowLaserGreenTrimPct";
            next.lowLaserGreenTrimPct = ConfigStore.clamp(v, ConfigStore.RGB_TRIM_MIN, ConfigStore.RGB_TRIM_MAX);
        }
        if (json.containsKey("lowLaserBlueTrimPct")) {
            Integer v = asInt(json.get("lowLaserBlueTrimPct"));
            if (v == null) return "Invalid lowLaserBlueTrimPct";
            next.lowLaserBlueTrimPct = ConfigStore.clamp(v, ConfigStore.RGB_TRIM_MIN, ConfigStore.RGB_TRIM_MAX);
        }
        if (json.containsKey("fftbEnabled")) {
            Boolean v = asBool(json.get("fftbEnabled"));
            if (v == null) return "Invalid fftbEnabled";
            next.fftbEnabled = v;
        }
        if (json.containsKey("fftbSensitivity")) {
            Integer v = asInt(json.get("fftbSensitivity"));
            if (v == null) return "Invalid fftbSensitivity";
            next.fftbSensitivity = ConfigStore.clamp(v, ConfigStore.FFTB_STRICT, ConfigStore.FFTB_AGGRESSIVE);
        }
        if (json.containsKey("fftbFadeMode")) {
            Integer v = asInt(json.get("fftbFadeMode"));
            if (v == null) return "Invalid fftbFadeMode";
            next.fftbFadeMode = ConfigStore.clamp(v, ConfigStore.FFTB_FADE_INSTANT, ConfigStore.FFTB_FADE_SLOW);
        }
        if (json.containsKey("subtitleMaskPct")) {
            Integer v = asInt(json.get("subtitleMaskPct"));
            if (v == null) return "Invalid subtitleMaskPct";
            next.subtitleMaskPct = ConfigStore.clamp(v, 0, 25);
        }
        if (json.containsKey("hudEnabled")) {
            Boolean v = asBool(json.get("hudEnabled"));
            if (v == null) return "Invalid hudEnabled";
            next.hudEnabled = v;
        }
        if (json.containsKey("blockNativeDble")) {
            Boolean v = asBool(json.get("blockNativeDble"));
            if (v == null) return "Invalid blockNativeDble";
            next.blockNativeDble = v;
        }
        if (json.containsKey("transitionSpeed")) {
            Integer v = asInt(json.get("transitionSpeed"));
            if (v == null) return "Invalid transitionSpeed";
            next.brightenSpeed = ConfigStore.clamp(v, ConfigStore.TRANSITION_LOW, ConfigStore.TRANSITION_HIGH);
            next.dimSpeed = next.brightenSpeed;
        }
        if (json.containsKey("brightenSpeed")) {
            Integer v = asInt(json.get("brightenSpeed"));
            if (v == null) return "Invalid brightenSpeed";
            next.brightenSpeed = ConfigStore.clamp(v, ConfigStore.TRANSITION_LOW, ConfigStore.TRANSITION_HIGH);
        }
        if (json.containsKey("dimSpeed")) {
            Integer v = asInt(json.get("dimSpeed"));
            if (v == null) return "Invalid dimSpeed";
            next.dimSpeed = ConfigStore.clamp(v, ConfigStore.TRANSITION_LOW, ConfigStore.TRANSITION_HIGH);
        }
        if (json.containsKey("opticalScatterGuardEnabled")) {
            Boolean v = asBool(json.get("opticalScatterGuardEnabled"));
            if (v == null) return "Invalid opticalScatterGuardEnabled";
            next.opticalScatterGuardEnabled = v;
        }
        if (json.containsKey("nativeContrastRatio")) {
            Integer v = asInt(json.get("nativeContrastRatio"));
            if (v == null) return "Invalid nativeContrastRatio";
            next.nativeContrastRatio = ConfigStore.clamp(v, ConfigStore.NATIVE_CR_MIN, ConfigStore.NATIVE_CR_MAX);
            next.ansiContrastRatio = ConfigStore.clamp(next.ansiContrastRatio, ConfigStore.ANSI_CR_MIN,
                    Math.min(ConfigStore.ANSI_CR_MAX, next.nativeContrastRatio - 100));
        }
        if (json.containsKey("ansiContrastRatio")) {
            Integer v = asInt(json.get("ansiContrastRatio"));
            if (v == null) return "Invalid ansiContrastRatio";
            next.ansiContrastRatio = ConfigStore.clamp(v, ConfigStore.ANSI_CR_MIN,
                    Math.min(ConfigStore.ANSI_CR_MAX, next.nativeContrastRatio - 100));
        }
        return null;
    }
}
