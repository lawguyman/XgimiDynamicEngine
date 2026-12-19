package com.xgimi.dynamicengine;

import android.content.Context;
import android.content.SharedPreferences;

import java.security.SecureRandom;

/**
 * Clean, minimal persistent configuration for XGIMI Dynamic Engine.
 * All settings are pure preferences; hardware laser/LUT writes remain strictly RAM-only.
 */
public final class ConfigStore {
    private static final String PREFS_NAME = "dynamic_engine_prefs";

    // Dimming strength presets
    public static final int STRENGTH_SUBTLE = 0;
    public static final int STRENGTH_CINEMA = 1;
    public static final int STRENGTH_DEEP = 2;

    // Shadow-detail expansion presets
    public static final int SHADOW_OFF = 0;
    public static final int SHADOW_LOW = 1;
    public static final int SHADOW_MED = 2;
    public static final int SHADOW_HIGH = 3;

    // FFTB sensitivity presets
    public static final int FFTB_STRICT = 0;
    public static final int FFTB_BALANCED = 1;
    public static final int FFTB_VIDEO_BLACK = 2;
    public static final int FFTB_AGGRESSIVE = 3;

    // FFTB fade speeds
    public static final int FFTB_FADE_INSTANT = 0;
    public static final int FFTB_FADE_FAST = 1;
    public static final int FFTB_FADE_CINEMA = 2;
    public static final int FFTB_FADE_SLOW = 3;

    // Optional physical Iris F-stop presets (used only when opticalScatterGuardEnabled == true)
    public static final int IRIS_F20 = 0;
    public static final int IRIS_F30 = 1;
    public static final int IRIS_F40 = 2;
    public static final int IRIS_F55 = 3;
    public static final int IRIS_F70 = 4;
    public static final int IRIS_DYNAMIC = 5;
    public static final int IRIS_COUNT = 6;

    private static final int[] DEFAULT_IRIS_NATIVE_CR = { 2200, 3000, 3900, 4900, 6000, 6000 };
    private static final int[] DEFAULT_IRIS_ANSI_CR = { 600, 680, 760, 830, 900, 750 };

    public static final int NATIVE_CR_MIN = 1000;
    public static final int NATIVE_CR_MAX = 20000;
    public static final int ANSI_CR_MIN = 150;
    public static final int ANSI_CR_MAX = 1500;

    // VSSCapture points on MT5877
    public static final int CAPTURE_POINT_MAIN = 0;
    public static final int CAPTURE_POINT_MON_OUT = 1;

    // Laser diode roll-off curve compensation modes
    public static final int LASER_CURVE_LINEAR = 0;
    public static final int LASER_CURVE_SOFT_DIODE = 1;
    public static final int LASER_CURVE_DEEP_DIODE = 2;

    // Transition speed presets (anti-flicker / anti-pumping)
    public static final int TRANSITION_LOW = 0;
    public static final int TRANSITION_MEDIUM = 1;
    public static final int TRANSITION_HIGH = 2;

    // Low-laser per-channel RGB trim weighting modes (<250/1000)
    public static final int TRIM_MODE_UNIFORM = 0;
    public static final int TRIM_MODE_SHADOW_BIAS = 1;

    // SDR LUT curve strategy
    public static final int SDR_LUT_KNEE_COMP = 0;
    public static final int SDR_LUT_DYNAMIC_GAMMA = 1;

    // Highlight knee mode
    public static final int KNEE_MODE_ADAPTIVE = 0;
    public static final int KNEE_MODE_MANUAL_INPUT = 1;

    // Bounds for v1.3.0 / v1.5.2 controls
    public static final int LOW_END_LUT_MIN = -20;
    public static final int LOW_END_LUT_MAX = 20;
    public static final int KNEE_MIN = 55;
    public static final int KNEE_MAX = 90;
    public static final int MANUAL_KNEE_MIN = 25;
    public static final int MANUAL_KNEE_MAX = 85;
    public static final int PEAK_NITS_MIN = 50;
    public static final int PEAK_NITS_MAX = 500;
    public static final int RGB_TRIM_MIN = -10;
    public static final int RGB_TRIM_MAX = 10;

    // Web Remote UI defaults
    public static final int DEFAULT_WEB_UI_PORT = 8787;
    private static final SecureRandom PIN_RNG = new SecureRandom();

    // Key names (global + legacy fallback keys for seamless v1.3 -> v1.4 migration)
    private static final String KEY_ENABLED = "enabled";
    private static final String KEY_DIMMING_FLOOR = "dimming_floor";
    private static final String KEY_DIMMING_STRENGTH = "dimming_strength";
    private static final String KEY_LUT_COMP_ENABLED = "lut_comp_enabled";
    private static final String KEY_HIGHLIGHT_KNEE_PCT = "highlight_knee_pct";
    private static final String KEY_SHADOW_EXPANSION = "shadow_expansion";
    private static final String KEY_MAX_LINEAR_GAIN = "max_linear_gain";
    private static final String KEY_LOW_END_LUT_LIFT = "low_end_lut_lift_pct";

    // Independent SDR profile keys
    private static final String KEY_SDR_DIMMING_FLOOR = "sdr_dimming_floor";
    private static final String KEY_SDR_DIMMING_STRENGTH = "sdr_dimming_strength";
    private static final String KEY_SDR_LUT_COMP_ENABLED = "sdr_lut_comp_enabled";
    private static final String KEY_SDR_HIGHLIGHT_KNEE_PCT = "sdr_highlight_knee_pct";
    private static final String KEY_SDR_KNEE_MODE = "sdr_knee_mode";
    private static final String KEY_SDR_MANUAL_KNEE_INPUT = "sdr_manual_knee_input_pct";
    private static final String KEY_SDR_SHADOW_EXPANSION = "sdr_shadow_expansion";
    private static final String KEY_SDR_MAX_LINEAR_GAIN = "sdr_max_linear_gain";
    private static final String KEY_SDR_LOW_END_LUT_LIFT = "sdr_low_end_lut_lift_pct";
    private static final String KEY_SDR_LUT_MODE = "sdr_lut_mode";

    // Independent HDR10 profile keys
    private static final String KEY_HDR_DIMMING_FLOOR = "hdr_dimming_floor";
    private static final String KEY_HDR_DIMMING_STRENGTH = "hdr_dimming_strength";
    private static final String KEY_HDR_LUT_COMP_ENABLED = "hdr_lut_comp_enabled";
    private static final String KEY_HDR_HIGHLIGHT_KNEE_PCT = "hdr_highlight_knee_pct";
    private static final String KEY_HDR_KNEE_MODE = "hdr_knee_mode";
    private static final String KEY_HDR_MANUAL_KNEE_INPUT = "hdr_manual_knee_input_pct";
    private static final String KEY_HDR_SHADOW_EXPANSION = "hdr_shadow_expansion";
    private static final String KEY_HDR_MAX_LINEAR_GAIN = "hdr_max_linear_gain";
    private static final String KEY_HDR_LOW_END_LUT_LIFT = "hdr_low_end_lut_lift_pct";

    private static final String KEY_FFTB_ENABLED = "fftb_enabled";
    private static final String KEY_FFTB_SENSITIVITY = "fftb_sensitivity";
    private static final String KEY_FFTB_FADE_MODE = "fftb_fade_mode";
    private static final String KEY_SUBTITLE_MASK_PCT = "subtitle_mask_pct";
    private static final String KEY_HUD_ENABLED = "hud_enabled";
    private static final String KEY_WEB_UI_ENABLED = "web_ui_enabled";
    private static final String KEY_WEB_UI_PORT = "web_ui_port";
    private static final String KEY_WEB_UI_PIN = "web_ui_pin";
    private static final String KEY_LASER_CURVE_MODE = "laser_curve_mode";
    private static final String KEY_TRANSITION_SPEED = "transition_speed";
    private static final String KEY_BRIGHTEN_SPEED = "brighten_speed";
    private static final String KEY_DIM_SPEED = "dim_speed";
    private static final String KEY_PRESETS = "presets_json";
    private static final String KEY_MEASURED_PEAK_NITS = "measured_peak_nits";
    private static final String KEY_RGB_TRIM_MODE = "rgb_trim_mode";
    private static final String KEY_LOW_LASER_RED_TRIM = "low_laser_red_trim_pct";
    private static final String KEY_LOW_LASER_GREEN_TRIM = "low_laser_green_trim_pct";
    private static final String KEY_LOW_LASER_BLUE_TRIM = "low_laser_blue_trim_pct";
    private static final String KEY_BLOCK_NATIVE_DBLE = "block_native_dble";
    private static final String KEY_OPTICAL_SCATTER_GUARD = "optical_scatter_guard_enabled";
    private static final String KEY_IRIS_MODE = "iris_mode";
    private static final String KEY_NATIVE_CONTRAST_RATIO = "native_contrast_ratio";
    private static final String KEY_ANSI_CONTRAST_RATIO = "ansi_contrast_ratio";

    // Crash/SIGKILL hardware baseline recovery keys
    private static final String KEY_HW_DIRTY_SESSION = "hw_dirty_session";
    private static final String KEY_HW_SAVED_CEILING = "hw_saved_ceiling_laser";
    private static final String KEY_HW_SAVED_LUMENS_MODE = "hw_saved_lumens_mode";
    private static final String KEY_HW_SAVED_SYS_LEVEL = "hw_saved_sys_level";

    public static final class Settings {
        public boolean enabled = false;

        // Independent SDR profile (Gamma 2.2)
        public int sdrDimmingFloor = 25;         // 3..300 (out of 1000)
        public int sdrDimmingStrength = STRENGTH_CINEMA;
        public boolean sdrLutCompensationEnabled = true;
        public int sdrHighlightKneePct = 75;     // 55..90 (adaptive headroom)
        public int sdrKneeMode = KNEE_MODE_ADAPTIVE;
        public int sdrManualKneeInputPct = 50;   // 25..85 (input-space X-axis %)
        public int sdrShadowExpansion = SHADOW_OFF;
        public float sdrMaxLinearGain = 6.0f;    // 2.0..8.0
        public int sdrLowEndLutLiftPct = 0;      // -20..+20
        public int sdrLutMode = SDR_LUT_KNEE_COMP; // 0 = Gain + Knee, 1 = Dynamic Gamma

        // Independent HDR10 profile (ST.2084 PQ)
        public int hdrDimmingFloor = 25;         // 3..300 (out of 1000)
        public int hdrDimmingStrength = STRENGTH_CINEMA;
        public boolean hdrLutCompensationEnabled = true;
        public int hdrHighlightKneePct = 75;     // 55..90 (adaptive headroom)
        public int hdrKneeMode = KNEE_MODE_ADAPTIVE;
        public int hdrManualKneeInputPct = 50;   // 25..85 (input-space X-axis %)
        public int hdrShadowExpansion = SHADOW_OFF;
        public float hdrMaxLinearGain = 6.0f;    // 2.0..8.0
        public int hdrLowEndLutLiftPct = 0;      // -20..+20
        public int measuredPeakNits = 170;       // 50..500 (HDR10 PQ reference)

        // Global hardware & FFTB settings
        public boolean fftbEnabled = true;
        public int fftbSensitivity = FFTB_VIDEO_BLACK;
        public int fftbFadeMode = FFTB_FADE_CINEMA;
        public int subtitleMaskPct = 14;         // 0..25%
        public boolean hudEnabled = true;
        public boolean webUiEnabled = true;
        public int webUiPort = DEFAULT_WEB_UI_PORT;
        public String webUiPin = "";
        public int laserCurveMode = LASER_CURVE_SOFT_DIODE;
        public int brightenSpeed = TRANSITION_MEDIUM;
        public int dimSpeed = TRANSITION_MEDIUM;
        public int rgbTrimMode = TRIM_MODE_SHADOW_BIAS;
        public int lowLaserRedTrimPct = 0;       // -10..+10
        public int lowLaserGreenTrimPct = 0;     // -10..+10
        public int lowLaserBlueTrimPct = 0;      // -10..+10
        public boolean blockNativeDble = true;

        // Optional ANSI optical scatter guard & Iris F-stop calibration (default OFF)
        public boolean opticalScatterGuardEnabled = false;
        public int irisMode = IRIS_F70;
        public int nativeContrastRatio = 6000;   // 1000..20000:1
        public int ansiContrastRatio = 900;      // 150..1500:1

        public void applyIrisPreset(int nextIris) {
            irisMode = clamp(nextIris, 0, IRIS_COUNT - 1);
            nativeContrastRatio = DEFAULT_IRIS_NATIVE_CR[irisMode];
            ansiContrastRatio = DEFAULT_IRIS_ANSI_CR[irisMode];
        }

        public int dimmingFloor(boolean isHdr) { return isHdr ? hdrDimmingFloor : sdrDimmingFloor; }
        public int dimmingStrength(boolean isHdr) { return isHdr ? hdrDimmingStrength : sdrDimmingStrength; }
        public boolean lutCompEnabled(boolean isHdr) {
            return isHdr ? hdrLutCompensationEnabled : sdrLutCompensationEnabled;
        }
        public int highlightKneePct(boolean isHdr) {
            return isHdr ? hdrHighlightKneePct : sdrHighlightKneePct;
        }
        public int kneeMode(boolean isHdr) { return isHdr ? hdrKneeMode : sdrKneeMode; }
        public int manualKneeInputPct(boolean isHdr) {
            return isHdr ? hdrManualKneeInputPct : sdrManualKneeInputPct;
        }
        public int shadowExpansion(boolean isHdr) { return isHdr ? hdrShadowExpansion : sdrShadowExpansion; }
        public float maxLinearGain(boolean isHdr) { return isHdr ? hdrMaxLinearGain : sdrMaxLinearGain; }
        public int lowEndLutLiftPct(boolean isHdr) {
            return isHdr ? hdrLowEndLutLiftPct : sdrLowEndLutLiftPct;
        }

        public Settings copy() {
            Settings s = new Settings();
            s.enabled = enabled;
            s.sdrDimmingFloor = sdrDimmingFloor;
            s.sdrDimmingStrength = sdrDimmingStrength;
            s.sdrLutCompensationEnabled = sdrLutCompensationEnabled;
            s.sdrHighlightKneePct = sdrHighlightKneePct;
            s.sdrKneeMode = sdrKneeMode;
            s.sdrManualKneeInputPct = sdrManualKneeInputPct;
            s.sdrShadowExpansion = sdrShadowExpansion;
            s.sdrMaxLinearGain = sdrMaxLinearGain;
            s.sdrLowEndLutLiftPct = sdrLowEndLutLiftPct;
            s.sdrLutMode = sdrLutMode;
            s.hdrDimmingFloor = hdrDimmingFloor;
            s.hdrDimmingStrength = hdrDimmingStrength;
            s.hdrLutCompensationEnabled = hdrLutCompensationEnabled;
            s.hdrHighlightKneePct = hdrHighlightKneePct;
            s.hdrKneeMode = hdrKneeMode;
            s.hdrManualKneeInputPct = hdrManualKneeInputPct;
            s.hdrShadowExpansion = hdrShadowExpansion;
            s.hdrMaxLinearGain = hdrMaxLinearGain;
            s.hdrLowEndLutLiftPct = hdrLowEndLutLiftPct;
            s.measuredPeakNits = measuredPeakNits;
            s.fftbEnabled = fftbEnabled;
            s.fftbSensitivity = fftbSensitivity;
            s.fftbFadeMode = fftbFadeMode;
            s.subtitleMaskPct = subtitleMaskPct;
            s.hudEnabled = hudEnabled;
            s.webUiEnabled = webUiEnabled;
            s.webUiPort = webUiPort;
            s.webUiPin = webUiPin;
            s.laserCurveMode = laserCurveMode;
            s.brightenSpeed = brightenSpeed;
            s.dimSpeed = dimSpeed;
            s.rgbTrimMode = rgbTrimMode;
            s.lowLaserRedTrimPct = lowLaserRedTrimPct;
            s.lowLaserGreenTrimPct = lowLaserGreenTrimPct;
            s.lowLaserBlueTrimPct = lowLaserBlueTrimPct;
            s.blockNativeDble = blockNativeDble;
            s.opticalScatterGuardEnabled = opticalScatterGuardEnabled;
            s.irisMode = irisMode;
            s.nativeContrastRatio = nativeContrastRatio;
            s.ansiContrastRatio = ansiContrastRatio;
            return s;
        }
    }

    private final SharedPreferences prefs;

    public ConfigStore(Context context) {
        this.prefs = context.getApplicationContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    public synchronized Settings load() {
        Settings s = new Settings();
        s.enabled = prefs.getBoolean(KEY_ENABLED, false);

        int legFloor = clamp(prefs.getInt(KEY_DIMMING_FLOOR, 25), 3, 300);
        int legStrength = clamp(prefs.getInt(KEY_DIMMING_STRENGTH, STRENGTH_CINEMA),
                STRENGTH_SUBTLE, STRENGTH_DEEP);
        boolean legLutComp = prefs.getBoolean(KEY_LUT_COMP_ENABLED, true);
        int legKnee = snapKnee(prefs.getInt(KEY_HIGHLIGHT_KNEE_PCT, 75));
        float legMaxGain = clampFloat(prefs.getFloat(KEY_MAX_LINEAR_GAIN, 6.0f), 2.0f, 8.0f);
        int legLowEnd = clamp(prefs.getInt(KEY_LOW_END_LUT_LIFT, 0),
                LOW_END_LUT_MIN, LOW_END_LUT_MAX);

        s.sdrDimmingFloor = clamp(prefs.getInt(KEY_SDR_DIMMING_FLOOR, legFloor), 3, 300);
        s.sdrDimmingStrength = clamp(prefs.getInt(KEY_SDR_DIMMING_STRENGTH, legStrength),
                STRENGTH_SUBTLE, STRENGTH_DEEP);
        s.sdrLutCompensationEnabled = prefs.getBoolean(KEY_SDR_LUT_COMP_ENABLED, legLutComp);
        s.sdrHighlightKneePct = snapKnee(prefs.getInt(KEY_SDR_HIGHLIGHT_KNEE_PCT, legKnee));
        s.sdrKneeMode = clamp(prefs.getInt(KEY_SDR_KNEE_MODE, KNEE_MODE_ADAPTIVE),
                KNEE_MODE_ADAPTIVE, KNEE_MODE_MANUAL_INPUT);
        s.sdrManualKneeInputPct = clampManualKnee(prefs.getInt(KEY_SDR_MANUAL_KNEE_INPUT, 50));
        s.sdrShadowExpansion = SHADOW_OFF;
        s.sdrMaxLinearGain = clampFloat(prefs.getFloat(KEY_SDR_MAX_LINEAR_GAIN, legMaxGain), 2.0f, 8.0f);
        s.sdrLowEndLutLiftPct = clamp(prefs.getInt(KEY_SDR_LOW_END_LUT_LIFT, legLowEnd),
                LOW_END_LUT_MIN, LOW_END_LUT_MAX);
        s.sdrLutMode = clamp(prefs.getInt(KEY_SDR_LUT_MODE, SDR_LUT_KNEE_COMP),
                SDR_LUT_KNEE_COMP, SDR_LUT_DYNAMIC_GAMMA);

        s.hdrDimmingFloor = clamp(prefs.getInt(KEY_HDR_DIMMING_FLOOR, legFloor), 3, 300);
        s.hdrDimmingStrength = clamp(prefs.getInt(KEY_HDR_DIMMING_STRENGTH, legStrength),
                STRENGTH_SUBTLE, STRENGTH_DEEP);
        s.hdrLutCompensationEnabled = prefs.getBoolean(KEY_HDR_LUT_COMP_ENABLED, legLutComp);
        s.hdrHighlightKneePct = snapKnee(prefs.getInt(KEY_HDR_HIGHLIGHT_KNEE_PCT, legKnee));
        s.hdrKneeMode = clamp(prefs.getInt(KEY_HDR_KNEE_MODE, KNEE_MODE_ADAPTIVE),
                KNEE_MODE_ADAPTIVE, KNEE_MODE_MANUAL_INPUT);
        s.hdrManualKneeInputPct = clampManualKnee(prefs.getInt(KEY_HDR_MANUAL_KNEE_INPUT, 50));
        s.hdrShadowExpansion = SHADOW_OFF;
        s.hdrMaxLinearGain = clampFloat(prefs.getFloat(KEY_HDR_MAX_LINEAR_GAIN, legMaxGain), 2.0f, 8.0f);
        s.hdrLowEndLutLiftPct = clamp(prefs.getInt(KEY_HDR_LOW_END_LUT_LIFT, legLowEnd),
                LOW_END_LUT_MIN, LOW_END_LUT_MAX);
        s.measuredPeakNits = clamp(prefs.getInt(KEY_MEASURED_PEAK_NITS, 170),
                PEAK_NITS_MIN, PEAK_NITS_MAX);

        s.fftbEnabled = prefs.getBoolean(KEY_FFTB_ENABLED, true);
        s.fftbSensitivity = clamp(prefs.getInt(KEY_FFTB_SENSITIVITY, FFTB_VIDEO_BLACK),
                FFTB_STRICT, FFTB_AGGRESSIVE);
        s.fftbFadeMode = clamp(prefs.getInt(KEY_FFTB_FADE_MODE, FFTB_FADE_CINEMA),
                FFTB_FADE_INSTANT, FFTB_FADE_SLOW);
        s.subtitleMaskPct = clamp(prefs.getInt(KEY_SUBTITLE_MASK_PCT, 14), 0, 25);
        s.hudEnabled = prefs.getBoolean(KEY_HUD_ENABLED, true);
        s.webUiEnabled = prefs.getBoolean(KEY_WEB_UI_ENABLED, true);
        s.webUiPort = clamp(prefs.getInt(KEY_WEB_UI_PORT, DEFAULT_WEB_UI_PORT), 1024, 65535);
        s.laserCurveMode = clamp(prefs.getInt(KEY_LASER_CURVE_MODE, LASER_CURVE_SOFT_DIODE),
                LASER_CURVE_LINEAR, LASER_CURVE_DEEP_DIODE);
        // Before 1.6.0 one speed covered both directions
        int legSpeed = prefs.getInt(KEY_TRANSITION_SPEED, TRANSITION_MEDIUM);
        s.brightenSpeed = clamp(prefs.getInt(KEY_BRIGHTEN_SPEED, legSpeed), TRANSITION_LOW, TRANSITION_HIGH);
        s.dimSpeed = clamp(prefs.getInt(KEY_DIM_SPEED, legSpeed), TRANSITION_LOW, TRANSITION_HIGH);
        s.rgbTrimMode = clamp(prefs.getInt(KEY_RGB_TRIM_MODE, TRIM_MODE_SHADOW_BIAS),
                TRIM_MODE_UNIFORM, TRIM_MODE_SHADOW_BIAS);
        s.lowLaserRedTrimPct = clamp(prefs.getInt(KEY_LOW_LASER_RED_TRIM, 0),
                RGB_TRIM_MIN, RGB_TRIM_MAX);
        s.lowLaserGreenTrimPct = clamp(prefs.getInt(KEY_LOW_LASER_GREEN_TRIM, 0),
                RGB_TRIM_MIN, RGB_TRIM_MAX);
        s.lowLaserBlueTrimPct = clamp(prefs.getInt(KEY_LOW_LASER_BLUE_TRIM, 0),
                RGB_TRIM_MIN, RGB_TRIM_MAX);
        s.blockNativeDble = prefs.getBoolean(KEY_BLOCK_NATIVE_DBLE, true);
        s.opticalScatterGuardEnabled = prefs.getBoolean(KEY_OPTICAL_SCATTER_GUARD, false);
        s.irisMode = clamp(prefs.getInt(KEY_IRIS_MODE, IRIS_F70), 0, IRIS_COUNT - 1);
        s.nativeContrastRatio = clamp(prefs.getInt(KEY_NATIVE_CONTRAST_RATIO,
                DEFAULT_IRIS_NATIVE_CR[s.irisMode]), NATIVE_CR_MIN, NATIVE_CR_MAX);
        s.ansiContrastRatio = clamp(prefs.getInt(KEY_ANSI_CONTRAST_RATIO,
                DEFAULT_IRIS_ANSI_CR[s.irisMode]), ANSI_CR_MIN,
                Math.min(ANSI_CR_MAX, s.nativeContrastRatio - 100));
        String pin = prefs.getString(KEY_WEB_UI_PIN, "");
        if (!isValidPin(pin)) {
            pin = generateRandomPin();
            prefs.edit().putString(KEY_WEB_UI_PIN, pin).apply();
        }
        s.webUiPin = pin;
        return s;
    }

    public synchronized void save(Settings s) {
        String pin = isValidPin(s.webUiPin) ? s.webUiPin : generateRandomPin();
        s.webUiPin = pin;
        prefs.edit()
                .putBoolean(KEY_ENABLED, s.enabled)
                .putInt(KEY_SDR_DIMMING_FLOOR, clamp(s.sdrDimmingFloor, 3, 300))
                .putInt(KEY_SDR_DIMMING_STRENGTH, clamp(s.sdrDimmingStrength, STRENGTH_SUBTLE, STRENGTH_DEEP))
                .putBoolean(KEY_SDR_LUT_COMP_ENABLED, s.sdrLutCompensationEnabled)
                .putInt(KEY_SDR_HIGHLIGHT_KNEE_PCT, snapKnee(s.sdrHighlightKneePct))
                .putInt(KEY_SDR_KNEE_MODE, clamp(s.sdrKneeMode, KNEE_MODE_ADAPTIVE, KNEE_MODE_MANUAL_INPUT))
                .putInt(KEY_SDR_MANUAL_KNEE_INPUT, clampManualKnee(s.sdrManualKneeInputPct))
                .putInt(KEY_SDR_SHADOW_EXPANSION, SHADOW_OFF)
                .putFloat(KEY_SDR_MAX_LINEAR_GAIN, clampFloat(s.sdrMaxLinearGain, 2.0f, 8.0f))
                .putInt(KEY_SDR_LOW_END_LUT_LIFT, clamp(s.sdrLowEndLutLiftPct, LOW_END_LUT_MIN, LOW_END_LUT_MAX))
                .putInt(KEY_SDR_LUT_MODE, clamp(s.sdrLutMode, SDR_LUT_KNEE_COMP, SDR_LUT_DYNAMIC_GAMMA))
                .putInt(KEY_HDR_DIMMING_FLOOR, clamp(s.hdrDimmingFloor, 3, 300))
                .putInt(KEY_HDR_DIMMING_STRENGTH, clamp(s.hdrDimmingStrength, STRENGTH_SUBTLE, STRENGTH_DEEP))
                .putBoolean(KEY_HDR_LUT_COMP_ENABLED, s.hdrLutCompensationEnabled)
                .putInt(KEY_HDR_HIGHLIGHT_KNEE_PCT, snapKnee(s.hdrHighlightKneePct))
                .putInt(KEY_HDR_KNEE_MODE, clamp(s.hdrKneeMode, KNEE_MODE_ADAPTIVE, KNEE_MODE_MANUAL_INPUT))
                .putInt(KEY_HDR_MANUAL_KNEE_INPUT, clampManualKnee(s.hdrManualKneeInputPct))
                .putInt(KEY_HDR_SHADOW_EXPANSION, SHADOW_OFF)
                .putFloat(KEY_HDR_MAX_LINEAR_GAIN, clampFloat(s.hdrMaxLinearGain, 2.0f, 8.0f))
                .putInt(KEY_HDR_LOW_END_LUT_LIFT, clamp(s.hdrLowEndLutLiftPct, LOW_END_LUT_MIN, LOW_END_LUT_MAX))
                .putInt(KEY_MEASURED_PEAK_NITS, clamp(s.measuredPeakNits, PEAK_NITS_MIN, PEAK_NITS_MAX))
                .putBoolean(KEY_FFTB_ENABLED, s.fftbEnabled)
                .putInt(KEY_FFTB_SENSITIVITY, clamp(s.fftbSensitivity, FFTB_STRICT, FFTB_AGGRESSIVE))
                .putInt(KEY_FFTB_FADE_MODE, clamp(s.fftbFadeMode, FFTB_FADE_INSTANT, FFTB_FADE_SLOW))
                .putInt(KEY_SUBTITLE_MASK_PCT, clamp(s.subtitleMaskPct, 0, 25))
                .putBoolean(KEY_HUD_ENABLED, s.hudEnabled)
                .putBoolean(KEY_WEB_UI_ENABLED, s.webUiEnabled)
                .putInt(KEY_WEB_UI_PORT, clamp(s.webUiPort, 1024, 65535))
                .putString(KEY_WEB_UI_PIN, pin)
                .putInt(KEY_LASER_CURVE_MODE, clamp(s.laserCurveMode,
                        LASER_CURVE_LINEAR, LASER_CURVE_DEEP_DIODE))
                .putInt(KEY_BRIGHTEN_SPEED, clamp(s.brightenSpeed, TRANSITION_LOW, TRANSITION_HIGH))
                .putInt(KEY_DIM_SPEED, clamp(s.dimSpeed, TRANSITION_LOW, TRANSITION_HIGH))
                .putInt(KEY_RGB_TRIM_MODE, clamp(s.rgbTrimMode, TRIM_MODE_UNIFORM, TRIM_MODE_SHADOW_BIAS))
                .putInt(KEY_LOW_LASER_RED_TRIM, clamp(s.lowLaserRedTrimPct, RGB_TRIM_MIN, RGB_TRIM_MAX))
                .putInt(KEY_LOW_LASER_GREEN_TRIM, clamp(s.lowLaserGreenTrimPct, RGB_TRIM_MIN, RGB_TRIM_MAX))
                .putInt(KEY_LOW_LASER_BLUE_TRIM, clamp(s.lowLaserBlueTrimPct, RGB_TRIM_MIN, RGB_TRIM_MAX))
                .putBoolean(KEY_BLOCK_NATIVE_DBLE, s.blockNativeDble)
                .putBoolean(KEY_OPTICAL_SCATTER_GUARD, s.opticalScatterGuardEnabled)
                .putInt(KEY_IRIS_MODE, clamp(s.irisMode, 0, IRIS_COUNT - 1))
                .putInt(KEY_NATIVE_CONTRAST_RATIO, clamp(s.nativeContrastRatio, NATIVE_CR_MIN, NATIVE_CR_MAX))
                .putInt(KEY_ANSI_CONTRAST_RATIO, clamp(s.ansiContrastRatio, ANSI_CR_MIN,
                        Math.min(ANSI_CR_MAX, clamp(s.nativeContrastRatio, NATIVE_CR_MIN, NATIVE_CR_MAX) - 100)))
                .apply();
    }

    public synchronized PresetBook loadPresets() {
        String json = prefs.getString(KEY_PRESETS, null);
        if (json != null) {
            try {
                return PresetBook.parse(json);
            } catch (IllegalArgumentException e) {
                android.util.Log.w("XgimiDynConfig", "Stored presets unreadable: " + e.getMessage());
            }
        }
        PresetBook book = PresetBook.starter(load());
        savePresets(book);
        return book;
    }

    public synchronized void savePresets(PresetBook book) {
        prefs.edit().putString(KEY_PRESETS, book.toJson()).apply();
    }

    /** Applies and saves the next preset. Returns the new settings, or null if there are no presets. */
    public synchronized Settings applyNextPreset() {
        Settings cur = load();
        PresetBook book = loadPresets();
        String name = book.nextName(cur);
        if (name == null) return null;
        Settings next = book.apply(name, cur);
        savePresets(book);
        save(next);
        return next;
    }

    public synchronized String presetLabel(Settings s) {
        String name = loadPresets().activeName(s);
        return name != null ? name : "Custom";
    }

    public synchronized void markHardwareSessionActive(int ceilingLaser, int lumensMode, int sysLevel) {
        prefs.edit()
                .putBoolean(KEY_HW_DIRTY_SESSION, true)
                .putInt(KEY_HW_SAVED_CEILING, clamp(ceilingLaser, XgimiHardwareBridge.FINE_MIN_LASER, XgimiHardwareBridge.FINE_MAX_LASER))
                .putInt(KEY_HW_SAVED_LUMENS_MODE, lumensMode)
                .putInt(KEY_HW_SAVED_SYS_LEVEL, sysLevel)
                .apply();
    }

    public synchronized void markHardwareSessionClean() {
        prefs.edit()
                .putBoolean(KEY_HW_DIRTY_SESSION, false)
                .apply();
    }

    public synchronized boolean isHardwareSessionDirty() {
        return prefs.getBoolean(KEY_HW_DIRTY_SESSION, false);
    }

    public synchronized int getSavedCeilingLaser(int fallback) {
        return clamp(prefs.getInt(KEY_HW_SAVED_CEILING, fallback),
                XgimiHardwareBridge.FINE_MIN_LASER, XgimiHardwareBridge.FINE_MAX_LASER);
    }

    public synchronized int getSavedLumensMode() {
        return prefs.getInt(KEY_HW_SAVED_LUMENS_MODE, -1);
    }

    public synchronized int getSavedSysLevel() {
        return prefs.getInt(KEY_HW_SAVED_SYS_LEVEL, -1);
    }

    public synchronized String rotateWebUiPin() {
        String pin = generateRandomPin();
        prefs.edit().putString(KEY_WEB_UI_PIN, pin).apply();
        return pin;
    }

    public static String generateRandomPin() {
        int val = PIN_RNG.nextInt(1_000_000);
        return String.format(java.util.Locale.US, "%06d", val);
    }

    public static boolean isValidPin(String pin) {
        if (pin == null || pin.length() != 6) return false;
        for (int i = 0; i < 6; i++) {
            char c = pin.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return true;
    }

    public static String strengthLabel(int strength) {
        switch (strength) {
            case STRENGTH_SUBTLE: return "Subtle";
            case STRENGTH_DEEP: return "Deep";
            default: return "Cinema";
        }
    }

    public static double defaultMaxGainForStrength(int strength) {
        switch (strength) {
            case STRENGTH_SUBTLE: return 4.0;
            case STRENGTH_DEEP: return 8.0;
            default: return 6.0;
        }
    }

    public static String shadowLabel(int level) {
        switch (level) {
            case SHADOW_OFF: return "Off";
            case SHADOW_LOW: return "Low";
            case SHADOW_MED: return "Med";
            case SHADOW_HIGH: return "High";
            default: return "Low";
        }
    }

    public static String fftbSensLabel(int s) {
        switch (s) {
            case FFTB_STRICT: return "Strict";
            case FFTB_BALANCED: return "Balanced";
            case FFTB_AGGRESSIVE: return "Aggressive";
            default: return "Video Black";
        }
    }

    public static String fftbFadeLabel(int f) {
        switch (f) {
            case FFTB_FADE_INSTANT: return "Instant (0s)";
            case FFTB_FADE_FAST: return "Fast (0.5s)";
            case FFTB_FADE_SLOW: return "Slow (2.0s)";
            default: return "Cinema (1.0s)";
        }
    }

    public static String irisModeLabel(int mode) {
        switch (mode) {
            case IRIS_F20: return "f/2.0";
            case IRIS_F30: return "f/3.0";
            case IRIS_F40: return "f/4.0";
            case IRIS_F55: return "f/5.5";
            case IRIS_DYNAMIC: return "Dynamic Iris";
            default: return "f/7.0";
        }
    }

    public static String laserCurveLabel(int mode) {
        switch (mode) {
            case LASER_CURVE_LINEAR: return "Linear";
            case LASER_CURVE_DEEP_DIODE: return "Diode Deep";
            default: return "Diode Soft";
        }
    }

    public static String transitionSpeedLabel(int speed) {
        switch (speed) {
            case TRANSITION_LOW: return "Low (Smooth)";
            case TRANSITION_HIGH: return "High (Fast)";
            default: return "Medium";
        }
    }

    public static String rgbTrimModeLabel(int mode) {
        return (mode == TRIM_MODE_UNIFORM) ? "Uniform" : "Shadow-Bias";
    }

    public static String lowEndLutLabel(int pct) {
        int clamped = clamp(pct, LOW_END_LUT_MIN, LOW_END_LUT_MAX);
        return clamped > 0 ? ("+" + clamped) : Integer.toString(clamped);
    }

    public static String sdrLutModeLabel(int mode) {
        return (mode == SDR_LUT_DYNAMIC_GAMMA) ? "Dynamic Gamma" : "Gain + Knee";
    }

    public static int snapKnee(int pct) {
        return clamp(pct, KNEE_MIN, KNEE_MAX);
    }

    public static int clampManualKnee(int pct) {
        return clamp(pct, MANUAL_KNEE_MIN, MANUAL_KNEE_MAX);
    }

    public static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    public static float clampFloat(float v, float lo, float hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
