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

    // Optional physical Iris F-stop presets (measured Titan Noir ISO lumens)
    public static final int IRIS_F20 = 0;
    public static final int IRIS_F30 = 1;
    public static final int IRIS_F40 = 2;
    public static final int IRIS_F55 = 3;
    public static final int IRIS_F70 = 4;
    public static final int IRIS_DYNAMIC = 5;
    public static final int IRIS_COUNT = 6;

    public static final int[] IRIS_MEASURED_LUMENS = { 3481, 3008, 2620, 1830, 811, 2900 };

    // Look modes (derived relative to Screen Size + Gain + Iris lumens baseline)
    public static final int LOOK_DARK = 0;
    public static final int LOOK_STANDARD = 1;
    public static final int LOOK_BRIGHT = 2;

    // Photometric screen baseline bounds
    public static final int SCREEN_SIZE_MIN = 100;
    public static final int SCREEN_SIZE_MAX = 200;
    public static final int SCREEN_GAIN_PCT_MIN = 60;  // 0.60
    public static final int SCREEN_GAIN_PCT_MAX = 150; // 1.50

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

    // Shadow toe mode
    public static final int TOE_MODE_CONSTANT = 0;
    public static final int TOE_MODE_DYNAMIC = 1;

    // Independent per-signal picture profiles
    public static final int PROFILE_SDR = 0;
    public static final int PROFILE_HDR10 = 1;
    public static final int PROFILE_HDR10_PLUS = 2;
    public static final int PROFILE_DOLBY_VISION = 3;
    public static final int PROFILE_COUNT = 4;

    public static int profileForSignal(boolean isHdr, int hdrType) {
        if (hdrType == XgimiHardwareBridge.HDR_TYPE_DOLBY_VISION) return PROFILE_DOLBY_VISION;
        if (hdrType == XgimiHardwareBridge.HDR_TYPE_HDR10_PLUS
                || hdrType == XgimiHardwareBridge.HDR_TYPE_HDR_VIVID) return PROFILE_HDR10_PLUS;
        return isHdr ? PROFILE_HDR10 : PROFILE_SDR;
    }

    public static boolean isHdrProfile(int profile) {
        return profile != PROFILE_SDR;
    }

    public static String profileLabel(int profile) {
        switch (profile) {
            case PROFILE_HDR10: return "HDR10";
            case PROFILE_HDR10_PLUS: return "HDR10+";
            case PROFILE_DOLBY_VISION: return "Dolby Vision";
            default: return "SDR";
        }
    }

    // Bounds for v1.3.0 / v1.5.2 controls
    public static final int LOW_END_LUT_MIN = -20;
    public static final int LOW_END_LUT_MAX = 20;
    public static final int KNEE_MIN = 55;
    public static final int KNEE_MAX = 90;
    public static final int MANUAL_KNEE_MIN = 25;
    public static final int MANUAL_KNEE_MAX = 85;
    public static final int PEAK_NITS_MIN = 15;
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
    private static final String KEY_SDR_TOE_MODE = "sdr_toe_mode";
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
    private static final String KEY_HDR_TOE_MODE = "hdr_toe_mode";
    private static final String KEY_HDR10_USE_NATIVE_DTM = "hdr10_use_native_dtm";
    private static final String KEY_HDR10_ST2084_TRACK = "hdr10_st2084_track";
    private static final String KEY_HDR_ANTI_CLIP = "hdr_anti_clip_enabled";
    private static final String KEY_HDR10_NATIVE_DTM_MIDTONE = "hdr10_native_dtm_midtone_pct";
    private static final String KEY_HDR10_NATIVE_DTM_HIGHLIGHT = "hdr10_native_dtm_highlight_pct";

    // Independent HDR10+ profile keys
    private static final String KEY_HDR10P_DIMMING_FLOOR = "hdr10p_dimming_floor";
    private static final String KEY_HDR10P_DIMMING_STRENGTH = "hdr10p_dimming_strength";
    private static final String KEY_HDR10P_LUT_COMP_ENABLED = "hdr10p_lut_comp_enabled";
    private static final String KEY_HDR10P_HIGHLIGHT_KNEE_PCT = "hdr10p_highlight_knee_pct";
    private static final String KEY_HDR10P_KNEE_MODE = "hdr10p_knee_mode";
    private static final String KEY_HDR10P_MANUAL_KNEE_INPUT = "hdr10p_manual_knee_input_pct";
    private static final String KEY_HDR10P_MAX_LINEAR_GAIN = "hdr10p_max_linear_gain";
    private static final String KEY_HDR10P_LOW_END_LUT_LIFT = "hdr10p_low_end_lut_lift_pct";
    private static final String KEY_HDR10P_TOE_MODE = "hdr10p_toe_mode";
    private static final String KEY_HDR10P_LOOK_MODE = "hdr10p_look_mode";

    // Independent Dolby Vision profile keys
    private static final String KEY_DV_DIMMING_FLOOR = "dv_dimming_floor";
    private static final String KEY_DV_DIMMING_STRENGTH = "dv_dimming_strength";
    private static final String KEY_DV_LUT_COMP_ENABLED = "dv_lut_comp_enabled";
    private static final String KEY_DV_HIGHLIGHT_KNEE_PCT = "dv_highlight_knee_pct";
    private static final String KEY_DV_KNEE_MODE = "dv_knee_mode";
    private static final String KEY_DV_MANUAL_KNEE_INPUT = "dv_manual_knee_input_pct";
    private static final String KEY_DV_MAX_LINEAR_GAIN = "dv_max_linear_gain";
    private static final String KEY_DV_LOW_END_LUT_LIFT = "dv_low_end_lut_lift_pct";
    private static final String KEY_DV_TOE_MODE = "dv_toe_mode";
    private static final String KEY_DV_LOOK_MODE = "dv_look_mode";

    private static final String KEY_FFTB_ENABLED = "fftb_enabled";
    private static final String KEY_FFTB_SENSITIVITY = "fftb_sensitivity";
    private static final String KEY_FFTB_FADE_MODE = "fftb_fade_mode";
    private static final String KEY_SUBTITLE_MASK_PCT = "subtitle_mask_pct";
    private static final String KEY_HUD_ENABLED = "hud_enabled";
    private static final String KEY_WEB_UI_ENABLED = "web_ui_enabled";
    private static final String KEY_WEB_UI_PORT = "web_ui_port";
    private static final String KEY_WEB_UI_PIN_ENABLED = "web_ui_pin_enabled";
    private static final String KEY_WEB_UI_PIN = "web_ui_pin";
    private static final String KEY_LASER_CURVE_MODE = "laser_curve_mode";
    private static final String KEY_TRANSITION_SPEED = "transition_speed";
    private static final String KEY_BRIGHTEN_SPEED = "brighten_speed";
    private static final String KEY_DIM_SPEED = "dim_speed";
    private static final String KEY_PRESETS = "presets_json";
    private static final String KEY_PROFILE_PRESETS = "profile_presets_json";
    private static final String KEY_SCREEN_SIZE_INCHES = "screen_size_inches";
    private static final String KEY_SCREEN_GAIN_PCT = "screen_gain_pct";
    private static final String KEY_SDR_SCREEN_SIZE_INCHES = "sdr_screen_size_inches";
    private static final String KEY_SDR_SCREEN_GAIN_PCT = "sdr_screen_gain_pct";
    private static final String KEY_HDR_SCREEN_SIZE_INCHES = "hdr_screen_size_inches";
    private static final String KEY_HDR_SCREEN_GAIN_PCT = "hdr_screen_gain_pct";
    private static final String KEY_HDR10P_SCREEN_SIZE_INCHES = "hdr10p_screen_size_inches";
    private static final String KEY_HDR10P_SCREEN_GAIN_PCT = "hdr10p_screen_gain_pct";
    private static final String KEY_DV_SCREEN_SIZE_INCHES = "dv_screen_size_inches";
    private static final String KEY_DV_SCREEN_GAIN_PCT = "dv_screen_gain_pct";
    private static final String KEY_HDR_LOOK_MODE = "hdr_look_mode";
    private static final String KEY_SDR_LOOK_MODE = "sdr_look_mode";
    private static final String KEY_MEASURED_PEAK_NITS = "measured_peak_nits";
    private static final String KEY_RGB_TRIM_MODE = "rgb_trim_mode";
    private static final String KEY_LOW_LASER_RED_TRIM = "low_laser_red_trim_pct";
    private static final String KEY_LOW_LASER_GREEN_TRIM = "low_laser_green_trim_pct";
    private static final String KEY_LOW_LASER_BLUE_TRIM = "low_laser_blue_trim_pct";
    private static final String KEY_BLOCK_NATIVE_DBLE = "block_native_dble";
    private static final String KEY_OPTICAL_SCATTER_GUARD = "optical_scatter_guard_enabled";
    private static final String KEY_IRIS_MODE = "iris_mode";
    private static final String KEY_AUTO_IRIS_PER_FORMAT = "auto_iris_per_format";
    private static final String KEY_SDR_IRIS_MODE = "sdr_iris_mode";
    private static final String KEY_HDR_IRIS_MODE = "hdr_iris_mode";
    private static final String KEY_HDR10P_IRIS_MODE = "hdr10p_iris_mode";
    private static final String KEY_DV_IRIS_MODE = "dv_iris_mode";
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
        public int sdrToeMode = TOE_MODE_CONSTANT;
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
        public int hdrToeMode = TOE_MODE_CONSTANT;
        public boolean hdr10UseNativeDtm = false;
        public boolean hdr10St2084TrackEnabled = false;
        public boolean hdrAntiClipEnabled = false;
        public int hdr10NativeDtmMidtonePct = 0;   // -20..+20
        public int hdr10NativeDtmHighlightPct = 0; // -20..+20
        public int measuredPeakNits = 170;       // 15..500 (HDR10 PQ reference)

        // Independent HDR10+ profile
        public int hdr10pDimmingFloor = 25;
        public int hdr10pDimmingStrength = STRENGTH_CINEMA;
        public boolean hdr10pLutCompensationEnabled = true;
        public int hdr10pHighlightKneePct = 80;
        public int hdr10pKneeMode = KNEE_MODE_ADAPTIVE;
        public int hdr10pManualKneeInputPct = 55;
        public int hdr10pShadowExpansion = SHADOW_OFF;
        public float hdr10pMaxLinearGain = 6.0f;
        public int hdr10pLowEndLutLiftPct = 0;
        public int hdr10pToeMode = TOE_MODE_CONSTANT;
        public int hdr10pLookMode = LOOK_STANDARD;

        // Independent Dolby Vision profile
        public int dvDimmingFloor = 25;
        public int dvDimmingStrength = STRENGTH_CINEMA;
        public boolean dvLutCompensationEnabled = true;
        public int dvHighlightKneePct = 80;
        public int dvKneeMode = KNEE_MODE_ADAPTIVE;
        public int dvManualKneeInputPct = 55;
        public int dvShadowExpansion = SHADOW_OFF;
        public float dvMaxLinearGain = 6.0f;
        public int dvLowEndLutLiftPct = 0;
        public int dvToeMode = TOE_MODE_CONSTANT;
        public int dvLookMode = LOOK_STANDARD;

        // Global hardware & FFTB settings
        public boolean fftbEnabled = true;
        public int fftbSensitivity = FFTB_VIDEO_BLACK;
        public int fftbFadeMode = FFTB_FADE_CINEMA;
        public int subtitleMaskPct = 14;         // 0..25%
        public boolean hudEnabled = true;
        public boolean webUiEnabled = true;
        public int webUiPort = DEFAULT_WEB_UI_PORT;
        public boolean webUiPinEnabled = false;
        public String webUiPin = "";

        public boolean isWebPinActive() {
            return webUiPinEnabled && ConfigStore.isValidPin(webUiPin);
        }
        public int laserCurveMode = LASER_CURVE_SOFT_DIODE;
        public int brightenSpeed = TRANSITION_MEDIUM;
        public int dimSpeed = TRANSITION_MEDIUM;
        public int rgbTrimMode = TRIM_MODE_SHADOW_BIAS;
        public int lowLaserRedTrimPct = 0;       // -10..+10
        public int lowLaserGreenTrimPct = 0;     // -10..+10
        public int lowLaserBlueTrimPct = 0;      // -10..+10
        public boolean blockNativeDble = true;

        // Photometric screen baseline & per-signal look mode
        public int screenSizeInches = 120;       // Legacy/default 100..200" diagonal (16:9)
        public int screenGainPct = 100;          // Legacy/default 60..150 (0.60..1.50 gain)
        public int sdrScreenSizeInches = 120;
        public int sdrScreenGainPct = 100;
        public int hdrScreenSizeInches = 120;
        public int hdrScreenGainPct = 100;
        public int hdr10pScreenSizeInches = 120;
        public int hdr10pScreenGainPct = 100;
        public int dvScreenSizeInches = 120;
        public int dvScreenGainPct = 100;
        public int hdrLookMode = LOOK_STANDARD;
        public int sdrLookMode = LOOK_STANDARD;

        // Optional ANSI optical scatter guard & Iris F-stop calibration (default OFF)
        public boolean opticalScatterGuardEnabled = false;
        public int irisMode = IRIS_F40;
        public boolean autoIrisPerFormat = false;
        public int sdrIrisMode = IRIS_F40;
        public int hdrIrisMode = IRIS_F40;
        public int hdr10pIrisMode = IRIS_F40;
        public int dvIrisMode = IRIS_F40;
        public int nativeContrastRatio = 3900;   // 1000..20000:1
        public int ansiContrastRatio = 760;      // 150..1500:1

        public void applyIrisPreset(int nextIris) {
            irisMode = clamp(nextIris, 0, IRIS_COUNT - 1);
            nativeContrastRatio = DEFAULT_IRIS_NATIVE_CR[irisMode];
            ansiContrastRatio = DEFAULT_IRIS_ANSI_CR[irisMode];
        }

        public int irisModeForProfile(int profile) {
            switch (profile) {
                case PROFILE_DOLBY_VISION: return dvIrisMode;
                case PROFILE_HDR10_PLUS: return hdr10pIrisMode;
                case PROFILE_HDR10: return hdrIrisMode;
                default: return sdrIrisMode;
            }
        }

        public void setIrisModeForProfile(int profile, int mode) {
            int clamped = clamp(mode, 0, IRIS_COUNT - 1);
            switch (profile) {
                case PROFILE_DOLBY_VISION: dvIrisMode = clamped; break;
                case PROFILE_HDR10_PLUS: hdr10pIrisMode = clamped; break;
                case PROFILE_HDR10: hdrIrisMode = clamped; break;
                default: sdrIrisMode = clamped; break;
            }
        }

        public int lookMode(boolean isHdr) { return isHdr ? hdrLookMode : sdrLookMode; }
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
        public int toeMode(boolean isHdr) { return isHdr ? hdrToeMode : sdrToeMode; }

        public int lookMode(int profile) {
            switch (profile) {
                case PROFILE_DOLBY_VISION: return dvLookMode;
                case PROFILE_HDR10_PLUS: return hdr10pLookMode;
                case PROFILE_HDR10: return hdrLookMode;
                default: return sdrLookMode;
            }
        }
        public int dimmingFloor(int profile) {
            switch (profile) {
                case PROFILE_DOLBY_VISION: return dvDimmingFloor;
                case PROFILE_HDR10_PLUS: return hdr10pDimmingFloor;
                case PROFILE_HDR10: return hdrDimmingFloor;
                default: return sdrDimmingFloor;
            }
        }
        public int dimmingStrength(int profile) {
            switch (profile) {
                case PROFILE_DOLBY_VISION: return dvDimmingStrength;
                case PROFILE_HDR10_PLUS: return hdr10pDimmingStrength;
                case PROFILE_HDR10: return hdrDimmingStrength;
                default: return sdrDimmingStrength;
            }
        }
        public boolean lutCompEnabled(int profile) {
            switch (profile) {
                case PROFILE_DOLBY_VISION: return dvLutCompensationEnabled;
                case PROFILE_HDR10_PLUS: return hdr10pLutCompensationEnabled;
                case PROFILE_HDR10: return hdrLutCompensationEnabled;
                default: return sdrLutCompensationEnabled;
            }
        }
        public int highlightKneePct(int profile) {
            switch (profile) {
                case PROFILE_DOLBY_VISION: return dvHighlightKneePct;
                case PROFILE_HDR10_PLUS: return hdr10pHighlightKneePct;
                case PROFILE_HDR10: return hdrHighlightKneePct;
                default: return sdrHighlightKneePct;
            }
        }
        public int kneeMode(int profile) {
            switch (profile) {
                case PROFILE_DOLBY_VISION: return dvKneeMode;
                case PROFILE_HDR10_PLUS: return hdr10pKneeMode;
                case PROFILE_HDR10: return hdrKneeMode;
                default: return sdrKneeMode;
            }
        }
        public int manualKneeInputPct(int profile) {
            switch (profile) {
                case PROFILE_DOLBY_VISION: return dvManualKneeInputPct;
                case PROFILE_HDR10_PLUS: return hdr10pManualKneeInputPct;
                case PROFILE_HDR10: return hdrManualKneeInputPct;
                default: return sdrManualKneeInputPct;
            }
        }
        public float maxLinearGain(int profile) {
            switch (profile) {
                case PROFILE_DOLBY_VISION: return dvMaxLinearGain;
                case PROFILE_HDR10_PLUS: return hdr10pMaxLinearGain;
                case PROFILE_HDR10: return hdrMaxLinearGain;
                default: return sdrMaxLinearGain;
            }
        }
        public int lowEndLutLiftPct(int profile) {
            switch (profile) {
                case PROFILE_DOLBY_VISION: return dvLowEndLutLiftPct;
                case PROFILE_HDR10_PLUS: return hdr10pLowEndLutLiftPct;
                case PROFILE_HDR10: return hdrLowEndLutLiftPct;
                default: return sdrLowEndLutLiftPct;
            }
        }
        public int toeMode(int profile) {
            switch (profile) {
                case PROFILE_DOLBY_VISION: return dvToeMode;
                case PROFILE_HDR10_PLUS: return hdr10pToeMode;
                case PROFILE_HDR10: return hdrToeMode;
                default: return sdrToeMode;
            }
        }
        public int screenSizeInches(int profile) {
            switch (profile) {
                case PROFILE_DOLBY_VISION: return dvScreenSizeInches;
                case PROFILE_HDR10_PLUS: return hdr10pScreenSizeInches;
                case PROFILE_HDR10: return hdrScreenSizeInches;
                default: return sdrScreenSizeInches;
            }
        }
        public int screenGainPct(int profile) {
            switch (profile) {
                case PROFILE_DOLBY_VISION: return dvScreenGainPct;
                case PROFILE_HDR10_PLUS: return hdr10pScreenGainPct;
                case PROFILE_HDR10: return hdrScreenGainPct;
                default: return sdrScreenGainPct;
            }
        }
        public void setScreenSizeInches(int profile, int sizeInches) {
            int clamped = clamp(sizeInches, SCREEN_SIZE_MIN, SCREEN_SIZE_MAX);
            switch (profile) {
                case PROFILE_DOLBY_VISION: dvScreenSizeInches = clamped; break;
                case PROFILE_HDR10_PLUS: hdr10pScreenSizeInches = clamped; break;
                case PROFILE_HDR10:
                    hdrScreenSizeInches = clamped;
                    screenSizeInches = clamped;
                    break;
                default: sdrScreenSizeInches = clamped; break;
            }
        }
        public void setScreenGainPct(int profile, int gainPct) {
            int clamped = clamp(gainPct, SCREEN_GAIN_PCT_MIN, SCREEN_GAIN_PCT_MAX);
            switch (profile) {
                case PROFILE_DOLBY_VISION: dvScreenGainPct = clamped; break;
                case PROFILE_HDR10_PLUS: hdr10pScreenGainPct = clamped; break;
                case PROFILE_HDR10:
                    hdrScreenGainPct = clamped;
                    screenGainPct = clamped;
                    break;
                default: sdrScreenGainPct = clamped; break;
            }
        }
        public void setAllScreenSizeInches(int sizeInches) {
            int clamped = clamp(sizeInches, SCREEN_SIZE_MIN, SCREEN_SIZE_MAX);
            screenSizeInches = clamped;
            sdrScreenSizeInches = clamped;
            hdrScreenSizeInches = clamped;
            hdr10pScreenSizeInches = clamped;
            dvScreenSizeInches = clamped;
        }
        public void setAllScreenGainPct(int gainPct) {
            int clamped = clamp(gainPct, SCREEN_GAIN_PCT_MIN, SCREEN_GAIN_PCT_MAX);
            screenGainPct = clamped;
            sdrScreenGainPct = clamped;
            hdrScreenGainPct = clamped;
            hdr10pScreenGainPct = clamped;
            dvScreenGainPct = clamped;
        }
        public int measuredPeakNits(int profile) {
            if (profile == PROFILE_HDR10) {
                return clamp(measuredPeakNits, PEAK_NITS_MIN, PEAK_NITS_MAX);
            }
            double peak = computeScreenPeakNits(screenSizeInches(profile), screenGainPct(profile), irisMode);
            return clamp((int) Math.round(peak), PEAK_NITS_MIN, PEAK_NITS_MAX);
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
            s.sdrToeMode = sdrToeMode;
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
            s.hdrToeMode = hdrToeMode;
            s.hdr10UseNativeDtm = hdr10UseNativeDtm;
            s.hdr10St2084TrackEnabled = hdr10St2084TrackEnabled;
            s.hdrAntiClipEnabled = hdrAntiClipEnabled;
            s.hdr10NativeDtmMidtonePct = hdr10NativeDtmMidtonePct;
            s.hdr10NativeDtmHighlightPct = hdr10NativeDtmHighlightPct;
            s.measuredPeakNits = measuredPeakNits;
            s.hdr10pDimmingFloor = hdr10pDimmingFloor;
            s.hdr10pDimmingStrength = hdr10pDimmingStrength;
            s.hdr10pLutCompensationEnabled = hdr10pLutCompensationEnabled;
            s.hdr10pHighlightKneePct = hdr10pHighlightKneePct;
            s.hdr10pKneeMode = hdr10pKneeMode;
            s.hdr10pManualKneeInputPct = hdr10pManualKneeInputPct;
            s.hdr10pShadowExpansion = hdr10pShadowExpansion;
            s.hdr10pMaxLinearGain = hdr10pMaxLinearGain;
            s.hdr10pLowEndLutLiftPct = hdr10pLowEndLutLiftPct;
            s.hdr10pToeMode = hdr10pToeMode;
            s.hdr10pLookMode = hdr10pLookMode;
            s.dvDimmingFloor = dvDimmingFloor;
            s.dvDimmingStrength = dvDimmingStrength;
            s.dvLutCompensationEnabled = dvLutCompensationEnabled;
            s.dvHighlightKneePct = dvHighlightKneePct;
            s.dvKneeMode = dvKneeMode;
            s.dvManualKneeInputPct = dvManualKneeInputPct;
            s.dvShadowExpansion = dvShadowExpansion;
            s.dvMaxLinearGain = dvMaxLinearGain;
            s.dvLowEndLutLiftPct = dvLowEndLutLiftPct;
            s.dvToeMode = dvToeMode;
            s.dvLookMode = dvLookMode;
            s.fftbEnabled = fftbEnabled;
            s.fftbSensitivity = fftbSensitivity;
            s.fftbFadeMode = fftbFadeMode;
            s.subtitleMaskPct = subtitleMaskPct;
            s.hudEnabled = hudEnabled;
            s.webUiEnabled = webUiEnabled;
            s.webUiPort = webUiPort;
            s.webUiPinEnabled = webUiPinEnabled;
            s.webUiPin = webUiPin;
            s.laserCurveMode = laserCurveMode;
            s.brightenSpeed = brightenSpeed;
            s.dimSpeed = dimSpeed;
            s.rgbTrimMode = rgbTrimMode;
            s.lowLaserRedTrimPct = lowLaserRedTrimPct;
            s.lowLaserGreenTrimPct = lowLaserGreenTrimPct;
            s.lowLaserBlueTrimPct = lowLaserBlueTrimPct;
            s.blockNativeDble = blockNativeDble;
            s.screenSizeInches = screenSizeInches;
            s.screenGainPct = screenGainPct;
            s.sdrScreenSizeInches = sdrScreenSizeInches;
            s.sdrScreenGainPct = sdrScreenGainPct;
            s.hdrScreenSizeInches = hdrScreenSizeInches;
            s.hdrScreenGainPct = hdrScreenGainPct;
            s.hdr10pScreenSizeInches = hdr10pScreenSizeInches;
            s.hdr10pScreenGainPct = hdr10pScreenGainPct;
            s.dvScreenSizeInches = dvScreenSizeInches;
            s.dvScreenGainPct = dvScreenGainPct;
            s.hdrLookMode = hdrLookMode;
            s.sdrLookMode = sdrLookMode;
            s.opticalScatterGuardEnabled = opticalScatterGuardEnabled;
            s.irisMode = irisMode;
            s.autoIrisPerFormat = autoIrisPerFormat;
            s.sdrIrisMode = sdrIrisMode;
            s.hdrIrisMode = hdrIrisMode;
            s.hdr10pIrisMode = hdr10pIrisMode;
            s.dvIrisMode = dvIrisMode;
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
        s.sdrToeMode = clamp(prefs.getInt(KEY_SDR_TOE_MODE, TOE_MODE_CONSTANT),
                TOE_MODE_CONSTANT, TOE_MODE_DYNAMIC);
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
        s.hdrToeMode = clamp(prefs.getInt(KEY_HDR_TOE_MODE, TOE_MODE_CONSTANT),
                TOE_MODE_CONSTANT, TOE_MODE_DYNAMIC);
        s.hdr10UseNativeDtm = prefs.getBoolean(KEY_HDR10_USE_NATIVE_DTM, false);
        s.hdr10St2084TrackEnabled = prefs.getBoolean(KEY_HDR10_ST2084_TRACK, false);
        s.hdrAntiClipEnabled = prefs.getBoolean(KEY_HDR_ANTI_CLIP, false);
        s.hdr10NativeDtmMidtonePct = clamp(prefs.getInt(KEY_HDR10_NATIVE_DTM_MIDTONE, 0),
                LOW_END_LUT_MIN, LOW_END_LUT_MAX);
        s.hdr10NativeDtmHighlightPct = clamp(prefs.getInt(KEY_HDR10_NATIVE_DTM_HIGHLIGHT, 0),
                LOW_END_LUT_MIN, LOW_END_LUT_MAX);
        s.measuredPeakNits = clamp(prefs.getInt(KEY_MEASURED_PEAK_NITS, 170),
                PEAK_NITS_MIN, PEAK_NITS_MAX);

        int dynHdrKneeFallback = snapKnee(Math.min(KNEE_MAX, s.hdrHighlightKneePct + 4));
        s.hdr10pDimmingFloor = clamp(prefs.getInt(KEY_HDR10P_DIMMING_FLOOR, s.hdrDimmingFloor), 3, 300);
        s.hdr10pDimmingStrength = clamp(prefs.getInt(KEY_HDR10P_DIMMING_STRENGTH, s.hdrDimmingStrength),
                STRENGTH_SUBTLE, STRENGTH_DEEP);
        s.hdr10pLutCompensationEnabled = prefs.getBoolean(KEY_HDR10P_LUT_COMP_ENABLED, s.hdrLutCompensationEnabled);
        s.hdr10pHighlightKneePct = snapKnee(prefs.getInt(KEY_HDR10P_HIGHLIGHT_KNEE_PCT, dynHdrKneeFallback));
        s.hdr10pKneeMode = clamp(prefs.getInt(KEY_HDR10P_KNEE_MODE, s.hdrKneeMode),
                KNEE_MODE_ADAPTIVE, KNEE_MODE_MANUAL_INPUT);
        s.hdr10pManualKneeInputPct = clampManualKnee(prefs.getInt(KEY_HDR10P_MANUAL_KNEE_INPUT, 55));
        s.hdr10pShadowExpansion = SHADOW_OFF;
        s.hdr10pMaxLinearGain = clampFloat(prefs.getFloat(KEY_HDR10P_MAX_LINEAR_GAIN, s.hdrMaxLinearGain), 2.0f, 8.0f);
        s.hdr10pLowEndLutLiftPct = clamp(prefs.getInt(KEY_HDR10P_LOW_END_LUT_LIFT, s.hdrLowEndLutLiftPct),
                LOW_END_LUT_MIN, LOW_END_LUT_MAX);
        s.hdr10pToeMode = clamp(prefs.getInt(KEY_HDR10P_TOE_MODE, s.hdrToeMode),
                TOE_MODE_CONSTANT, TOE_MODE_DYNAMIC);
        s.hdr10pLookMode = clamp(prefs.getInt(KEY_HDR10P_LOOK_MODE,
                clamp(prefs.getInt(KEY_HDR_LOOK_MODE, LOOK_STANDARD), LOOK_DARK, LOOK_BRIGHT)),
                LOOK_DARK, LOOK_BRIGHT);

        s.dvDimmingFloor = clamp(prefs.getInt(KEY_DV_DIMMING_FLOOR, s.hdrDimmingFloor), 3, 300);
        s.dvDimmingStrength = clamp(prefs.getInt(KEY_DV_DIMMING_STRENGTH, s.hdrDimmingStrength),
                STRENGTH_SUBTLE, STRENGTH_DEEP);
        s.dvLutCompensationEnabled = prefs.getBoolean(KEY_DV_LUT_COMP_ENABLED, s.hdrLutCompensationEnabled);
        s.dvHighlightKneePct = snapKnee(prefs.getInt(KEY_DV_HIGHLIGHT_KNEE_PCT, dynHdrKneeFallback));
        s.dvKneeMode = clamp(prefs.getInt(KEY_DV_KNEE_MODE, s.hdrKneeMode),
                KNEE_MODE_ADAPTIVE, KNEE_MODE_MANUAL_INPUT);
        s.dvManualKneeInputPct = clampManualKnee(prefs.getInt(KEY_DV_MANUAL_KNEE_INPUT, 55));
        s.dvShadowExpansion = SHADOW_OFF;
        s.dvMaxLinearGain = clampFloat(prefs.getFloat(KEY_DV_MAX_LINEAR_GAIN, s.hdrMaxLinearGain), 2.0f, 8.0f);
        s.dvLowEndLutLiftPct = clamp(prefs.getInt(KEY_DV_LOW_END_LUT_LIFT, s.hdrLowEndLutLiftPct),
                LOW_END_LUT_MIN, LOW_END_LUT_MAX);
        s.dvToeMode = clamp(prefs.getInt(KEY_DV_TOE_MODE, s.hdrToeMode),
                TOE_MODE_CONSTANT, TOE_MODE_DYNAMIC);
        s.dvLookMode = clamp(prefs.getInt(KEY_DV_LOOK_MODE,
                clamp(prefs.getInt(KEY_HDR_LOOK_MODE, LOOK_STANDARD), LOOK_DARK, LOOK_BRIGHT)),
                LOOK_DARK, LOOK_BRIGHT);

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
        s.screenSizeInches = clamp(prefs.getInt(KEY_SCREEN_SIZE_INCHES, 120),
                SCREEN_SIZE_MIN, SCREEN_SIZE_MAX);
        s.screenGainPct = clamp(prefs.getInt(KEY_SCREEN_GAIN_PCT, 100),
                SCREEN_GAIN_PCT_MIN, SCREEN_GAIN_PCT_MAX);
        s.sdrScreenSizeInches = clamp(prefs.getInt(KEY_SDR_SCREEN_SIZE_INCHES, s.screenSizeInches),
                SCREEN_SIZE_MIN, SCREEN_SIZE_MAX);
        s.sdrScreenGainPct = clamp(prefs.getInt(KEY_SDR_SCREEN_GAIN_PCT, s.screenGainPct),
                SCREEN_GAIN_PCT_MIN, SCREEN_GAIN_PCT_MAX);
        s.hdrScreenSizeInches = clamp(prefs.getInt(KEY_HDR_SCREEN_SIZE_INCHES, s.screenSizeInches),
                SCREEN_SIZE_MIN, SCREEN_SIZE_MAX);
        s.hdrScreenGainPct = clamp(prefs.getInt(KEY_HDR_SCREEN_GAIN_PCT, s.screenGainPct),
                SCREEN_GAIN_PCT_MIN, SCREEN_GAIN_PCT_MAX);
        s.hdr10pScreenSizeInches = clamp(prefs.getInt(KEY_HDR10P_SCREEN_SIZE_INCHES, s.screenSizeInches),
                SCREEN_SIZE_MIN, SCREEN_SIZE_MAX);
        s.hdr10pScreenGainPct = clamp(prefs.getInt(KEY_HDR10P_SCREEN_GAIN_PCT, s.screenGainPct),
                SCREEN_GAIN_PCT_MIN, SCREEN_GAIN_PCT_MAX);
        s.dvScreenSizeInches = clamp(prefs.getInt(KEY_DV_SCREEN_SIZE_INCHES, s.screenSizeInches),
                SCREEN_SIZE_MIN, SCREEN_SIZE_MAX);
        s.dvScreenGainPct = clamp(prefs.getInt(KEY_DV_SCREEN_GAIN_PCT, s.screenGainPct),
                SCREEN_GAIN_PCT_MIN, SCREEN_GAIN_PCT_MAX);
        s.hdrLookMode = clamp(prefs.getInt(KEY_HDR_LOOK_MODE, LOOK_STANDARD), LOOK_DARK, LOOK_BRIGHT);
        s.sdrLookMode = clamp(prefs.getInt(KEY_SDR_LOOK_MODE, LOOK_STANDARD), LOOK_DARK, LOOK_BRIGHT);
        s.blockNativeDble = prefs.getBoolean(KEY_BLOCK_NATIVE_DBLE, true);
        s.opticalScatterGuardEnabled = prefs.getBoolean(KEY_OPTICAL_SCATTER_GUARD, false);
        s.irisMode = clamp(prefs.getInt(KEY_IRIS_MODE, IRIS_F40), 0, IRIS_COUNT - 1);
        s.autoIrisPerFormat = prefs.getBoolean(KEY_AUTO_IRIS_PER_FORMAT, false);
        s.sdrIrisMode = clamp(prefs.getInt(KEY_SDR_IRIS_MODE, s.irisMode), 0, IRIS_COUNT - 1);
        s.hdrIrisMode = clamp(prefs.getInt(KEY_HDR_IRIS_MODE, s.irisMode), 0, IRIS_COUNT - 1);
        s.hdr10pIrisMode = clamp(prefs.getInt(KEY_HDR10P_IRIS_MODE, s.irisMode), 0, IRIS_COUNT - 1);
        s.dvIrisMode = clamp(prefs.getInt(KEY_DV_IRIS_MODE, s.irisMode), 0, IRIS_COUNT - 1);
        s.nativeContrastRatio = clamp(prefs.getInt(KEY_NATIVE_CONTRAST_RATIO,
                DEFAULT_IRIS_NATIVE_CR[s.irisMode]), NATIVE_CR_MIN, NATIVE_CR_MAX);
        s.ansiContrastRatio = clamp(prefs.getInt(KEY_ANSI_CONTRAST_RATIO,
                DEFAULT_IRIS_ANSI_CR[s.irisMode]), ANSI_CR_MIN,
                Math.min(ANSI_CR_MAX, s.nativeContrastRatio - 100));
        s.webUiPinEnabled = prefs.getBoolean(KEY_WEB_UI_PIN_ENABLED, false);
        String pin = prefs.getString(KEY_WEB_UI_PIN, "");
        s.webUiPin = isValidPin(pin) ? pin : "";
        if (s.webUiPinEnabled && s.webUiPin.isEmpty()) {
            s.webUiPinEnabled = false;
        }
        return s;
    }

    public synchronized void save(Settings s) {
        String pin = isValidPin(s.webUiPin) ? s.webUiPin : "";
        boolean pinOn = s.webUiPinEnabled && !pin.isEmpty();
        s.webUiPinEnabled = pinOn;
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
                .putInt(KEY_SDR_TOE_MODE, clamp(s.sdrToeMode, TOE_MODE_CONSTANT, TOE_MODE_DYNAMIC))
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
                .putInt(KEY_HDR_TOE_MODE, clamp(s.hdrToeMode, TOE_MODE_CONSTANT, TOE_MODE_DYNAMIC))
                .putBoolean(KEY_HDR10_USE_NATIVE_DTM, s.hdr10UseNativeDtm)
                .putBoolean(KEY_HDR10_ST2084_TRACK, s.hdr10St2084TrackEnabled)
                .putBoolean(KEY_HDR_ANTI_CLIP, s.hdrAntiClipEnabled)
                .putInt(KEY_HDR10_NATIVE_DTM_MIDTONE, clamp(s.hdr10NativeDtmMidtonePct, LOW_END_LUT_MIN, LOW_END_LUT_MAX))
                .putInt(KEY_HDR10_NATIVE_DTM_HIGHLIGHT, clamp(s.hdr10NativeDtmHighlightPct, LOW_END_LUT_MIN, LOW_END_LUT_MAX))
                .putInt(KEY_MEASURED_PEAK_NITS, clamp(s.measuredPeakNits, PEAK_NITS_MIN, PEAK_NITS_MAX))
                .putInt(KEY_HDR10P_DIMMING_FLOOR, clamp(s.hdr10pDimmingFloor, 3, 300))
                .putInt(KEY_HDR10P_DIMMING_STRENGTH, clamp(s.hdr10pDimmingStrength, STRENGTH_SUBTLE, STRENGTH_DEEP))
                .putBoolean(KEY_HDR10P_LUT_COMP_ENABLED, s.hdr10pLutCompensationEnabled)
                .putInt(KEY_HDR10P_HIGHLIGHT_KNEE_PCT, snapKnee(s.hdr10pHighlightKneePct))
                .putInt(KEY_HDR10P_KNEE_MODE, clamp(s.hdr10pKneeMode, KNEE_MODE_ADAPTIVE, KNEE_MODE_MANUAL_INPUT))
                .putInt(KEY_HDR10P_MANUAL_KNEE_INPUT, clampManualKnee(s.hdr10pManualKneeInputPct))
                .putFloat(KEY_HDR10P_MAX_LINEAR_GAIN, clampFloat(s.hdr10pMaxLinearGain, 2.0f, 8.0f))
                .putInt(KEY_HDR10P_LOW_END_LUT_LIFT, clamp(s.hdr10pLowEndLutLiftPct, LOW_END_LUT_MIN, LOW_END_LUT_MAX))
                .putInt(KEY_HDR10P_TOE_MODE, clamp(s.hdr10pToeMode, TOE_MODE_CONSTANT, TOE_MODE_DYNAMIC))
                .putInt(KEY_HDR10P_LOOK_MODE, clamp(s.hdr10pLookMode, LOOK_DARK, LOOK_BRIGHT))
                .putInt(KEY_DV_DIMMING_FLOOR, clamp(s.dvDimmingFloor, 3, 300))
                .putInt(KEY_DV_DIMMING_STRENGTH, clamp(s.dvDimmingStrength, STRENGTH_SUBTLE, STRENGTH_DEEP))
                .putBoolean(KEY_DV_LUT_COMP_ENABLED, s.dvLutCompensationEnabled)
                .putInt(KEY_DV_HIGHLIGHT_KNEE_PCT, snapKnee(s.dvHighlightKneePct))
                .putInt(KEY_DV_KNEE_MODE, clamp(s.dvKneeMode, KNEE_MODE_ADAPTIVE, KNEE_MODE_MANUAL_INPUT))
                .putInt(KEY_DV_MANUAL_KNEE_INPUT, clampManualKnee(s.dvManualKneeInputPct))
                .putFloat(KEY_DV_MAX_LINEAR_GAIN, clampFloat(s.dvMaxLinearGain, 2.0f, 8.0f))
                .putInt(KEY_DV_LOW_END_LUT_LIFT, clamp(s.dvLowEndLutLiftPct, LOW_END_LUT_MIN, LOW_END_LUT_MAX))
                .putInt(KEY_DV_TOE_MODE, clamp(s.dvToeMode, TOE_MODE_CONSTANT, TOE_MODE_DYNAMIC))
                .putInt(KEY_DV_LOOK_MODE, clamp(s.dvLookMode, LOOK_DARK, LOOK_BRIGHT))
                .putBoolean(KEY_FFTB_ENABLED, s.fftbEnabled)
                .putInt(KEY_FFTB_SENSITIVITY, clamp(s.fftbSensitivity, FFTB_STRICT, FFTB_AGGRESSIVE))
                .putInt(KEY_FFTB_FADE_MODE, clamp(s.fftbFadeMode, FFTB_FADE_INSTANT, FFTB_FADE_SLOW))
                .putInt(KEY_SUBTITLE_MASK_PCT, clamp(s.subtitleMaskPct, 0, 25))
                .putBoolean(KEY_HUD_ENABLED, s.hudEnabled)
                .putBoolean(KEY_WEB_UI_ENABLED, s.webUiEnabled)
                .putInt(KEY_WEB_UI_PORT, clamp(s.webUiPort, 1024, 65535))
                .putBoolean(KEY_WEB_UI_PIN_ENABLED, pinOn)
                .putString(KEY_WEB_UI_PIN, pin)
                .putInt(KEY_LASER_CURVE_MODE, clamp(s.laserCurveMode,
                        LASER_CURVE_LINEAR, LASER_CURVE_DEEP_DIODE))
                .putInt(KEY_BRIGHTEN_SPEED, clamp(s.brightenSpeed, TRANSITION_LOW, TRANSITION_HIGH))
                .putInt(KEY_DIM_SPEED, clamp(s.dimSpeed, TRANSITION_LOW, TRANSITION_HIGH))
                .putInt(KEY_RGB_TRIM_MODE, clamp(s.rgbTrimMode, TRIM_MODE_UNIFORM, TRIM_MODE_SHADOW_BIAS))
                .putInt(KEY_LOW_LASER_RED_TRIM, clamp(s.lowLaserRedTrimPct, RGB_TRIM_MIN, RGB_TRIM_MAX))
                .putInt(KEY_LOW_LASER_GREEN_TRIM, clamp(s.lowLaserGreenTrimPct, RGB_TRIM_MIN, RGB_TRIM_MAX))
                .putInt(KEY_LOW_LASER_BLUE_TRIM, clamp(s.lowLaserBlueTrimPct, RGB_TRIM_MIN, RGB_TRIM_MAX))
                .putInt(KEY_SCREEN_SIZE_INCHES, clamp(s.hdrScreenSizeInches, SCREEN_SIZE_MIN, SCREEN_SIZE_MAX))
                .putInt(KEY_SCREEN_GAIN_PCT, clamp(s.hdrScreenGainPct, SCREEN_GAIN_PCT_MIN, SCREEN_GAIN_PCT_MAX))
                .putInt(KEY_SDR_SCREEN_SIZE_INCHES, clamp(s.sdrScreenSizeInches, SCREEN_SIZE_MIN, SCREEN_SIZE_MAX))
                .putInt(KEY_SDR_SCREEN_GAIN_PCT, clamp(s.sdrScreenGainPct, SCREEN_GAIN_PCT_MIN, SCREEN_GAIN_PCT_MAX))
                .putInt(KEY_HDR_SCREEN_SIZE_INCHES, clamp(s.hdrScreenSizeInches, SCREEN_SIZE_MIN, SCREEN_SIZE_MAX))
                .putInt(KEY_HDR_SCREEN_GAIN_PCT, clamp(s.hdrScreenGainPct, SCREEN_GAIN_PCT_MIN, SCREEN_GAIN_PCT_MAX))
                .putInt(KEY_HDR10P_SCREEN_SIZE_INCHES, clamp(s.hdr10pScreenSizeInches, SCREEN_SIZE_MIN, SCREEN_SIZE_MAX))
                .putInt(KEY_HDR10P_SCREEN_GAIN_PCT, clamp(s.hdr10pScreenGainPct, SCREEN_GAIN_PCT_MIN, SCREEN_GAIN_PCT_MAX))
                .putInt(KEY_DV_SCREEN_SIZE_INCHES, clamp(s.dvScreenSizeInches, SCREEN_SIZE_MIN, SCREEN_SIZE_MAX))
                .putInt(KEY_DV_SCREEN_GAIN_PCT, clamp(s.dvScreenGainPct, SCREEN_GAIN_PCT_MIN, SCREEN_GAIN_PCT_MAX))
                .putInt(KEY_HDR_LOOK_MODE, clamp(s.hdrLookMode, LOOK_DARK, LOOK_BRIGHT))
                .putInt(KEY_SDR_LOOK_MODE, clamp(s.sdrLookMode, LOOK_DARK, LOOK_BRIGHT))
                .putBoolean(KEY_BLOCK_NATIVE_DBLE, s.blockNativeDble)
                .putBoolean(KEY_OPTICAL_SCATTER_GUARD, s.opticalScatterGuardEnabled)
                .putInt(KEY_IRIS_MODE, clamp(s.irisMode, 0, IRIS_COUNT - 1))
                .putBoolean(KEY_AUTO_IRIS_PER_FORMAT, s.autoIrisPerFormat)
                .putInt(KEY_SDR_IRIS_MODE, clamp(s.sdrIrisMode, 0, IRIS_COUNT - 1))
                .putInt(KEY_HDR_IRIS_MODE, clamp(s.hdrIrisMode, 0, IRIS_COUNT - 1))
                .putInt(KEY_HDR10P_IRIS_MODE, clamp(s.hdr10pIrisMode, 0, IRIS_COUNT - 1))
                .putInt(KEY_DV_IRIS_MODE, clamp(s.dvIrisMode, 0, IRIS_COUNT - 1))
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

    public synchronized ProfilePresets loadProfilePresets() {
        String json = prefs.getString(KEY_PROFILE_PRESETS, null);
        Settings cur = load();
        if (json != null) {
            try {
                ProfilePresets parsed = ProfilePresets.parse(json, cur);
                if (parsed.upgradeUntouchedStarterDefaults(cur)) {
                    saveProfilePresets(parsed);
                }
                return parsed;
            } catch (IllegalArgumentException e) {
                android.util.Log.w("XgimiDynConfig", "Stored profile presets unreadable: " + e.getMessage());
            }
        }
        ProfilePresets pp = ProfilePresets.defaults(cur);
        saveProfilePresets(pp);
        return pp;
    }

    public synchronized void saveProfilePresets(ProfilePresets pp) {
        prefs.edit().putString(KEY_PROFILE_PRESETS, pp.toJson()).apply();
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

    /** Cycles to the next saved Web Remote ProfilePreset slot for the active signal format (including iris & HDR10 DTM). */
    public synchronized Settings applyNextProfilePreset(int profile) {
        Settings cur = load();
        ProfilePresets pp = loadProfilePresets();
        int curSlot = pp.matchingSlot(profile, cur);
        int nextSlot = (curSlot >= 0) ? ((curSlot + 1) % ProfilePresets.SLOT_COUNT) : 0;
        Settings next = cur.copy();
        pp.applySlot(profile, nextSlot, next);
        next.setIrisModeForProfile(profile, next.irisMode);
        save(next);
        return next;
    }

    public synchronized String profilePresetLabel(int profile, Settings s) {
        ProfilePresets pp = loadProfilePresets();
        int idx = pp.matchingSlot(profile, s);
        String irisLbl = irisModeLabel(s.irisMode);
        if (idx >= 0) {
            return pp.slotsFor(profile)[idx].name + " (" + irisLbl + ")";
        }
        return "Custom (" + irisLbl + ")";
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
        prefs.edit()
                .putBoolean(KEY_WEB_UI_PIN_ENABLED, true)
                .putString(KEY_WEB_UI_PIN, pin)
                .apply();
        return pin;
    }

    public synchronized void clearWebUiPin() {
        prefs.edit()
                .putBoolean(KEY_WEB_UI_PIN_ENABLED, false)
                .putString(KEY_WEB_UI_PIN, "")
                .apply();
    }

    public static String generateRandomPin() {
        int val = PIN_RNG.nextInt(1_000_000);
        return String.format(java.util.Locale.US, "%06d", val);
    }

    public static boolean isValidPin(String pin) {
        if (pin == null || pin.length() < 4 || pin.length() > 8) return false;
        for (int i = 0; i < pin.length(); i++) {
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

    public static int irisMeasuredLumens(int irisMode) {
        return IRIS_MEASURED_LUMENS[clamp(irisMode, 0, IRIS_COUNT - 1)];
    }

    public static int irisModeToHardwareLevel(int irisMode) {
        switch (clamp(irisMode, 0, IRIS_COUNT - 1)) {
            case IRIS_F20: return 20;
            case IRIS_F30: return 30;
            case IRIS_F40: return 40;
            case IRIS_F55: return 55;
            case IRIS_F70: return 70;
            default: return 0; // IRIS_DYNAMIC
        }
    }

    public static int hardwareLevelToIrisMode(int hwLevel) {
        switch (hwLevel) {
            case 0: return IRIS_DYNAMIC;
            case 20: return IRIS_F20;
            case 30: return IRIS_F30;
            case 40: return IRIS_F40;
            case 55: return IRIS_F55;
            case 70: return IRIS_F70;
            default: return -1;
        }
    }

    public static int screenSizeToDolbySize(int screenSizeInches) {
        return clamp(((int) Math.round(screenSizeInches / 10.0)) * 10, 80, 200);
    }

    public static int screenGainToDolbyGain(int screenGainPct) {
        return clamp((int) Math.round(screenGainPct / 10.0), 5, 20);
    }

    public static String dolbyPicModeLabel(int mode) {
        switch (mode) {
            case 0: return "Bright";
            case 1: return "Dark (Soft)";
            case 2: return "Custom";
            default: return "--";
        }
    }

    public static double computeScreenFootLamberts(int sizeInches, int gainPct, int irisMode) {
        double d = clamp(sizeInches, SCREEN_SIZE_MIN, SCREEN_SIZE_MAX);
        double g = clamp(gainPct, SCREEN_GAIN_PCT_MIN, SCREEN_GAIN_PCT_MAX) / 100.0;
        double areaSqFt = (d * d) / 337.0; // exact 16:9 area
        return (irisMeasuredLumens(irisMode) * g) / areaSqFt;
    }

    public static double computeScreenPeakNits(int sizeInches, int gainPct, int irisMode) {
        return computeScreenFootLamberts(sizeInches, gainPct, irisMode) * 3.42626;
    }

    public static String lookModeLabel(int mode) {
        switch (mode) {
            case LOOK_DARK: return "Dark";
            case LOOK_BRIGHT: return "Bright";
            default: return "Standard";
        }
    }

    public static void applyScreenLookBaseline(Settings s, boolean isHdr, boolean updateKnee) {
        applyScreenLookBaseline(s, isHdr, updateKnee, true);
    }

    public static void applyScreenLookBaseline(Settings s, boolean isHdr, boolean updateKnee, boolean updatePeakNits) {
        applyScreenLookBaseline(s, isHdr ? PROFILE_HDR10 : PROFILE_SDR, updateKnee, updatePeakNits);
    }

    public static void applyScreenLookBaseline(Settings s, int profile, boolean updateKnee, boolean updatePeakNits) {
        boolean isHdr = isHdrProfile(profile);
        double peakNits = computeScreenPeakNits(s.screenSizeInches(profile), s.screenGainPct(profile), s.irisMode);
        if (updatePeakNits && profile == PROFILE_HDR10) {
            s.measuredPeakNits = clamp((int) Math.round(peakNits), PEAK_NITS_MIN, PEAK_NITS_MAX);
        }
        int idx = clamp(s.irisMode, 0, IRIS_COUNT - 1);
        s.nativeContrastRatio = DEFAULT_IRIS_NATIVE_CR[idx];
        s.ansiContrastRatio = DEFAULT_IRIS_ANSI_CR[idx];

        double u = Math.max(0.0, Math.min(1.0,
                Math.log(Math.max(15.0, peakNits) / 15.0) / Math.log(450.0 / 15.0)));
        double floorStd = isHdr ? (90.0 - 78.0 * u) : (75.0 - 65.0 * u);
        double gainStd = isHdr ? (3.5 + 3.5 * u) : (4.0 + 3.5 * u);
        double kneeStd = 86.0 - 16.0 * u;
        if (profile == PROFILE_HDR10_PLUS || profile == PROFILE_DOLBY_VISION) {
            kneeStd = Math.min(KNEE_MAX, kneeStd + 4.0);
        }

        int look = s.lookMode(profile);
        int floor;
        double gain;
        int knee;
        int strength;
        if (look == LOOK_DARK) {
            floor = clamp((int) Math.round(floorStd * 0.50), 6, 150);
            gain = Math.min(8.0, gainStd + 1.50);
            knee = clamp((int) Math.round(kneeStd - 5.0), KNEE_MIN, KNEE_MAX);
            strength = (s.irisMode == IRIS_DYNAMIC) ? STRENGTH_CINEMA : STRENGTH_DEEP;
        } else if (look == LOOK_BRIGHT) {
            floor = clamp((int) Math.round(floorStd * 1.90), 25, 240);
            gain = Math.max(2.8, gainStd - 1.50);
            knee = clamp((int) Math.round(kneeStd + 6.0), KNEE_MIN, KNEE_MAX);
            strength = STRENGTH_SUBTLE;
        } else {
            floor = clamp((int) Math.round(floorStd), 10, 180);
            gain = gainStd;
            knee = clamp((int) Math.round(kneeStd), KNEE_MIN, KNEE_MAX);
            strength = STRENGTH_CINEMA;
        }

        if (s.irisMode == IRIS_DYNAMIC) {
            floor = Math.max(45, floor);
            gain = Math.min(4.5, gain);
        }

        float maxGainF = clampFloat((float) gain, 2.0f, 8.0f);
        switch (profile) {
            case PROFILE_DOLBY_VISION:
                s.dvDimmingFloor = clamp(floor, 3, 300);
                s.dvDimmingStrength = strength;
                s.dvMaxLinearGain = maxGainF;
                if (updateKnee) s.dvHighlightKneePct = knee;
                break;
            case PROFILE_HDR10_PLUS:
                s.hdr10pDimmingFloor = clamp(floor, 3, 300);
                s.hdr10pDimmingStrength = strength;
                s.hdr10pMaxLinearGain = maxGainF;
                if (updateKnee) s.hdr10pHighlightKneePct = knee;
                break;
            case PROFILE_HDR10:
                s.hdrDimmingFloor = clamp(floor, 3, 300);
                s.hdrDimmingStrength = strength;
                s.hdrMaxLinearGain = maxGainF;
                if (updateKnee) s.hdrHighlightKneePct = knee;
                break;
            default:
                s.sdrDimmingFloor = clamp(floor, 3, 300);
                s.sdrDimmingStrength = strength;
                s.sdrMaxLinearGain = maxGainF;
                if (updateKnee) s.sdrHighlightKneePct = knee;
                break;
        }
    }

    public static void applyScreenBaselineBoth(Settings s, boolean updateKnee) {
        if (s.screenSizeInches != s.hdrScreenSizeInches) {
            s.setAllScreenSizeInches(s.screenSizeInches);
        }
        if (s.screenGainPct != s.hdrScreenGainPct) {
            s.setAllScreenGainPct(s.screenGainPct);
        }
        applyScreenLookBaseline(s, PROFILE_HDR10, updateKnee, true);
        applyScreenLookBaseline(s, PROFILE_SDR, updateKnee, false);
        applyScreenLookBaseline(s, PROFILE_HDR10_PLUS, updateKnee, false);
        applyScreenLookBaseline(s, PROFILE_DOLBY_VISION, updateKnee, false);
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
