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
            "measuredPeakNits", "laserCurveMode", "rgbTrimMode",
            "lowLaserRedTrimPct", "lowLaserGreenTrimPct", "lowLaserBlueTrimPct",
            "hudEnabled", "blockNativeDble",
            "opticalScatterGuardEnabled", "irisMode", "nativeContrastRatio", "ansiContrastRatio"));

    private SettingsCodec() {}

    static final class Backup {
        ConfigStore.Settings settings;
        PresetBook presets; // null if the file has none
    }

    /** Everything worth backing up. The PIN, web port and engine on/off state are deliberately left out. */
    private static Map<String, Object> toMap(ConfigStore.Settings s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("sdrDimmingFloor", s.sdrDimmingFloor);
        m.put("sdrDimmingStrength", s.sdrDimmingStrength);
        m.put("sdrLutCompensationEnabled", s.sdrLutCompensationEnabled);
        m.put("sdrHighlightKneePct", s.sdrHighlightKneePct);
        m.put("sdrKneeMode", s.sdrKneeMode);
        m.put("sdrManualKneeInputPct", s.sdrManualKneeInputPct);
        m.put("sdrLowEndLutLiftPct", s.sdrLowEndLutLiftPct);
        m.put("sdrLutMode", s.sdrLutMode);
        m.put("hdrDimmingFloor", s.hdrDimmingFloor);
        m.put("hdrDimmingStrength", s.hdrDimmingStrength);
        m.put("hdrLutCompensationEnabled", s.hdrLutCompensationEnabled);
        m.put("hdrHighlightKneePct", s.hdrHighlightKneePct);
        m.put("hdrKneeMode", s.hdrKneeMode);
        m.put("hdrManualKneeInputPct", s.hdrManualKneeInputPct);
        m.put("hdrLowEndLutLiftPct", s.hdrLowEndLutLiftPct);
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
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("format", BACKUP_FORMAT);
        m.put("formatVersion", BACKUP_VERSION);
        m.putAll(toMap(s));
        m.put("presets", presets.toJson());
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
        if (json.containsKey("irisMode")) {
            Integer v = asInt(json.get("irisMode"));
            if (v == null) return "Invalid irisMode";
            next.applyIrisPreset(v);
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
