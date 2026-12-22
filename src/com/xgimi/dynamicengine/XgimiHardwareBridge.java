package com.xgimi.dynamicengine;

import android.os.IBinder;
import android.os.Parcel;
import android.util.Log;

import java.lang.reflect.Method;

/**
 * Clean, minimal Binder HAL bridge for XGIMI MT5877 (H0063):
 *  - xgimi.hardware.gmpf.IDisplayManager/default:
 *      * Fine RAM-only laser dimming TX 116/117 (3..1000, bSave=false, bIgnoreWB=false)
 *      * Direct FFTB laser gate TX 27/28 (setScreenOnOff / getScreenOnOff)
 *      * HDR video playback flag TX 26 (isPlayingHDRVideo)
 *      * Native DBLE guard TX 172/174/175 (setDynamicBlackType / getDynamicBlackType / Level)
 *  - xgimi.hardware.gmpf.IGmTvManager/default:
 *      * HDR signal type TX 78 (getHdrType)
 *      * PQ Gamma baseline read/restore TX 116/115 (getTvGammaLevel / setTvGammaLevel)
 *      * Picture mode TX 34, HDR Dynamic Tone Mapping status TX 175
 *  - xgimi.hardware.gmpf.IGmFactoryManager/default:
 *      * Hardware RGB laser current readout TX 128 (getCurHwCurrent)
 *  - vendor.mediatek.tv.mtktvfactory.IMtkTvFApiDisplay/default:
 *      * Direct 256-point 12-bit RAM gamma LUT TX 13 (disp_set_gamma_curve, ~0.6 ms)
 */
public final class XgimiHardwareBridge {
    private static final String TAG = "XgimiDynBridge";

    public static final int FINE_MIN_LASER = 3;
    public static final int FINE_MAX_LASER = 1000;

    public static final int DBLE_TYPE_OFF = 0;
    public static final int DBLE_TYPE_ON = 1;
    public static final int DBLE_TYPE_INSTANT_OFF = 2;
    public static final int DBLE_TYPE_PAUSE = 3;

    // IGmTvManager::getHdrType() enum values (verified from xgimi_settings.apk PictureManager)
    public static final int HDR_TYPE_SDR = 0;
    public static final int HDR_TYPE_HDR10 = 1;
    public static final int HDR_TYPE_DOLBY_VISION = 2;
    public static final int HDR_TYPE_HLG = 4;
    public static final int HDR_TYPE_HDR10_PLUS = 5;
    public static final int HDR_TYPE_HDR_VIVID = 6;

    public static boolean isDynamicHdrFormat(int hdrType) {
        return hdrType == HDR_TYPE_DOLBY_VISION
                || hdrType == HDR_TYPE_HDR10_PLUS
                || hdrType == HDR_TYPE_HDR_VIVID;
    }

    public static String hdrTypeLabel(int hdrType, boolean isHdr) {
        switch (hdrType) {
            case HDR_TYPE_DOLBY_VISION: return "Dolby Vision";
            case HDR_TYPE_HDR10_PLUS: return "HDR10+";
            case HDR_TYPE_HDR_VIVID: return "HDR Vivid";
            case HDR_TYPE_HLG: return "HLG";
            case HDR_TYPE_HDR10: return "HDR10";
            default: return isHdr ? "HDR10" : "SDR";
        }
    }

    private static final String DM_SERVICE = "xgimi.hardware.gmpf.IDisplayManager/default";
    private static final String DM_DESC = "xgimi.hardware.gmpf.IDisplayManager";

    private static final String TV_SERVICE = "xgimi.hardware.gmpf.IGmTvManager/default";
    private static final String TV_DESC = "xgimi.hardware.gmpf.IGmTvManager";

    private static final String FAC_SERVICE = "xgimi.hardware.gmpf.IGmFactoryManager/default";
    private static final String FAC_DESC = "xgimi.hardware.gmpf.IGmFactoryManager";

    private static final String MTK_DISP_SERVICE = "vendor.mediatek.tv.mtktvfactory.IMtkTvFApiDisplay/default";
    private static final String MTK_DISP_DESC = "vendor.mediatek.tv.mtktvfactory.IMtkTvFApiDisplay";

    // IDisplayManager TX codes
    private static final int DM_TX_GET_DLP_LUMENS_MODE = 5;
    private static final int DM_TX_IS_PLAYING_HDR = 26;
    private static final int DM_TX_SET_SCREEN_ON_OFF = 27;
    private static final int DM_TX_GET_SCREEN_ON_OFF = 28;
    private static final int DM_TX_SET_USER_LUMENS = 116;
    private static final int DM_TX_GET_USER_LUMENS = 117;
    private static final int DM_TX_SET_DYNAMIC_BLACK_TYPE = 172;
    private static final int DM_TX_GET_DYNAMIC_BLACK_TYPE = 174;
    private static final int DM_TX_GET_DYNAMIC_BLACK_LEVEL = 175;

    // IGmTvManager TX codes
    private static final int TV_TX_GET_PICTURE_MODE = 34;
    private static final int TV_TX_SET_DV_TMAX = 73;
    private static final int TV_TX_SET_DV_PIC_MODE = 74;
    private static final int TV_TX_GET_DV_PIC_MODE = 75;
    private static final int TV_TX_GET_DV_TMAX_SIZE = 76;
    private static final int TV_TX_GET_DV_TMAX_GAIN = 77;
    private static final int TV_TX_GET_HDR_TYPE = 78;
    private static final int TV_TX_SET_TV_GAMMA = 115;
    private static final int TV_TX_GET_TV_GAMMA = 116;
    private static final int TV_TX_TOGGLE_HDR_DY_TONE = 174;
    private static final int TV_TX_GET_HDR_DY_TONE_STATUS = 175;
    private static final int TV_TX_SET_IRIS_LEVEL = 199;
    private static final int TV_TX_GET_IRIS_LEVEL = 200;

    // IGmFactoryManager TX codes
    private static final int FAC_TX_GET_CUR_HW_CURRENT = 128;

    // IMtkTvFApiDisplay TX codes
    private static final int MTK_TX_SET_GAMMA_CURVE = 13;

    private static Method sParcelObtainForBinder;
    private static boolean sParcelObtainChecked;
    // One lock per service, so a slow laser write never blocks LUT writes or signal reads
    private static final Object DM_LOCK = new Object();
    private static final Object TV_LOCK = new Object();
    private static final Object FAC_LOCK = new Object();
    private static final Object LUT_LOCK = new Object();

    private volatile IBinder dmBinder;
    private volatile IBinder tvBinder;
    private volatile IBinder facBinder;
    private volatile IBinder mtkDispBinder;

    private volatile int cachedLumensMode = 0;
    private volatile int rawDlpLumensMode = -1;
    private volatile int maxLaser = FINE_MAX_LASER;
    private volatile String lastError = "";

    private static Parcel obtainParcel(IBinder target) {
        if (!sParcelObtainChecked) {
            sParcelObtainChecked = true;
            try {
                sParcelObtainForBinder = Parcel.class.getMethod("obtain", IBinder.class);
            } catch (Throwable ignored) {
                sParcelObtainForBinder = null;
            }
        }
        if (sParcelObtainForBinder != null && target != null) {
            try {
                return (Parcel) sParcelObtainForBinder.invoke(null, target);
            } catch (Throwable ignored) {
            }
        }
        return Parcel.obtain();
    }

    private static IBinder lookupService(String name) throws Exception {
        Class<?> smCls = Class.forName("android.os.ServiceManager");
        Method getSvc = smCls.getMethod("getService", String.class);
        Object res = getSvc.invoke(null, name);
        return (res instanceof IBinder) ? (IBinder) res : null;
    }

    public synchronized boolean connect() {
        StringBuilder err = new StringBuilder();
        try {
            dmBinder = lookupService(DM_SERVICE);
            if (dmBinder == null || !dmBinder.isBinderAlive()) err.append("DM offline; ");
        } catch (Throwable t) {
            dmBinder = null;
            err.append("DM=").append(t.getMessage()).append("; ");
        }
        try {
            tvBinder = lookupService(TV_SERVICE);
            if (tvBinder == null || !tvBinder.isBinderAlive()) err.append("TV offline; ");
        } catch (Throwable t) {
            tvBinder = null;
            err.append("TV=").append(t.getMessage()).append("; ");
        }
        try {
            facBinder = lookupService(FAC_SERVICE);
        } catch (Throwable ignored) {
            facBinder = null;
        }
        try {
            mtkDispBinder = lookupService(MTK_DISP_SERVICE);
            if (mtkDispBinder == null || !mtkDispBinder.isBinderAlive()) err.append("MTK_LUT offline; ");
        } catch (Throwable t) {
            mtkDispBinder = null;
            err.append("MTK_LUT=").append(t.getMessage()).append("; ");
        }

        if (isDisplayReady()) {
            refreshDisplayBounds();
        }
        lastError = err.toString().trim();
        return isDisplayReady() && isTvReady() && isLutReady();
    }

    /** Refreshes active DLP lumens mode and maximum hardware laser ceiling at runtime. */
    public int[] refreshDisplayBounds() {
        int mode = getDlpLumensMode();
        rawDlpLumensMode = mode;
        if (mode >= 0 && mode != 6) {
            cachedLumensMode = mode;
        }
        int[] info = readUserLumens1000();
        if (info != null && info[1] >= 100) {
            maxLaser = Math.min(FINE_MAX_LASER, info[1]);
        }
        return info;
    }

    public synchronized void disconnect() {
        dmBinder = null;
        tvBinder = null;
        facBinder = null;
        mtkDispBinder = null;
    }

    public boolean isDisplayReady() { return dmBinder != null && dmBinder.isBinderAlive(); }
    public boolean isTvReady() { return tvBinder != null && tvBinder.isBinderAlive(); }
    public boolean isLutReady() { return mtkDispBinder != null && mtkDispBinder.isBinderAlive(); }
    public int getMaxLaser() { return maxLaser; }
    public int getRawDlpLumensMode() { return rawDlpLumensMode; }
    public int getCachedLumensMode() { return cachedLumensMode; }
    public String getLastError() { return lastError; }

    // --- Laser control (RAM-only TX 116/117 + TX 27/28) ---

    public int getDlpLumensMode() {
        synchronized (DM_LOCK) {
            IBinder b = dmBinder;
            if (b == null) return -1;
            Parcel d = obtainParcel(b), r = Parcel.obtain();
            try {
                d.writeInterfaceToken(DM_DESC);
                if (!b.transact(DM_TX_GET_DLP_LUMENS_MODE, d, r, 0)) return -1;
                r.readException();
                return r.readByte() & 0xFF;
            } catch (Throwable t) {
                return -1;
            } finally { r.recycle(); d.recycle(); }
        }
    }

    /** Returns int[]{allLevelBy1000, maxAllLvlBy1000, sysSettingLevel} or null. */
    public int[] readUserLumens1000() {
        synchronized (DM_LOCK) {
            IBinder b = dmBinder;
            if (b == null) return null;
            Parcel d = obtainParcel(b), r = Parcel.obtain();
            try {
                d.writeInterfaceToken(DM_DESC);
                d.writeInt(cachedLumensMode);
                d.writeBoolean(false);
                d.writeBoolean(false);
                if (!b.transact(DM_TX_GET_USER_LUMENS, d, r, 0)) return null;
                r.readException();
                boolean ok = r.readBoolean();
                if (!ok || r.readInt() == 0) return null;
                int start = r.dataPosition(), size = r.readInt();
                int sysLvl = -1, all1000 = -1;
                if (r.readInt() != 0) {
                    int uStart = r.dataPosition(), uSize = r.readInt();
                    sysLvl = r.readInt();
                    all1000 = r.readInt();
                    r.setDataPosition(uStart + uSize);
                }
                if (r.dataPosition() - start < size && r.readInt() != 0) {
                    int mStart = r.dataPosition(), mSize = r.readInt();
                    r.setDataPosition(mStart + mSize);
                }
                int maxAll = (r.dataPosition() - start < size) ? r.readInt() : FINE_MAX_LASER;
                r.setDataPosition(start + size);
                return new int[] { all1000, maxAll, sysLvl };
            } catch (Throwable t) {
                Log.w(TAG, "readUserLumens err: " + t.getMessage());
                return null;
            } finally { r.recycle(); d.recycle(); }
        }
    }

    public int getLaserLevel() {
        int[] info = readUserLumens1000();
        return (info != null) ? info[0] : -1;
    }

    /** Writes 3..maxLaser in RAM only (bSave=false, preserves WB & thermal guard). */
    public boolean setLaserLevel(int level) {
        synchronized (DM_LOCK) {
            IBinder b = dmBinder;
            if (b == null) return false;
            int clamped = Math.max(FINE_MIN_LASER, Math.min(maxLaser, level));
            Parcel d = obtainParcel(b), r = Parcel.obtain();
            try {
                d.writeInterfaceToken(DM_DESC);
                d.writeInt(cachedLumensMode);
                d.writeInt(1);
                int cfgStart = d.dataPosition();
                d.writeInt(0);
                d.writeInt(1);
                int ulStart = d.dataPosition();
                d.writeInt(0);
                d.writeInt(-1);      // s16SysSettingLevel
                d.writeInt(clamped); // s16AllLevelBy1000
                d.writeInt(1);
                int rgbStart = d.dataPosition();
                d.writeInt(0);
                for (int i = 0; i < 8; i++) d.writeInt(-1);
                int rgbEnd = d.dataPosition();
                d.setDataPosition(rgbStart);
                d.writeInt(rgbEnd - rgbStart);
                d.setDataPosition(rgbEnd);
                int ulEnd = d.dataPosition();
                d.setDataPosition(ulStart);
                d.writeInt(ulEnd - ulStart);
                d.setDataPosition(ulEnd);
                d.writeBoolean(false); // bIgnoreWhiteBalance = false
                d.writeBoolean(false); // bIgnoreLowPowerCfg = false
                d.writeBoolean(false); // bSave = false (RAM only)
                d.writeInt(0);         // adjTimeMs = 0
                d.writeInt(-1);        // reserved
                int cfgEnd = d.dataPosition();
                d.setDataPosition(cfgStart);
                d.writeInt(cfgEnd - cfgStart);
                d.setDataPosition(cfgEnd);
                if (!b.transact(DM_TX_SET_USER_LUMENS, d, r, 0)) return false;
                r.readException();
                return r.readBoolean();
            } catch (Throwable t) {
                Log.w(TAG, "setLaserLevel err: " + t.getMessage());
                return false;
            } finally { r.recycle(); d.recycle(); }
        }
    }

    public int getScreenOnOffState() {
        Boolean v = dmReadBool(DM_TX_GET_SCREEN_ON_OFF);
        return v != null ? (v ? 1 : 0) : -1;
    }

    public boolean setLaserOutputEnabled(boolean on) {
        synchronized (DM_LOCK) {
            IBinder b = dmBinder;
            if (b == null) return false;
            Parcel d = obtainParcel(b), r = Parcel.obtain();
            try {
                d.writeInterfaceToken(DM_DESC);
                d.writeBoolean(on);
                if (!b.transact(DM_TX_SET_SCREEN_ON_OFF, d, r, 0)) return false;
                r.readException();
                return true;
            } catch (Throwable t) {
                Log.w(TAG, "setScreenOnOff err: " + t.getMessage());
                return false;
            } finally { r.recycle(); d.recycle(); }
        }
    }

    // --- Signal / PQ state & restore ---

    public boolean isPlayingHdr() {
        int hdrType = getHdrType();
        if (hdrType > 0) return true;
        Boolean vid = dmReadBool(DM_TX_IS_PLAYING_HDR);
        return vid != null && vid;
    }

    /** Like isPlayingHdr(), but reports SignalState.UNKNOWN when a read fails instead of guessing SDR. */
    public int readHdrState() {
        int hdrType = getHdrType();
        if (hdrType > 0) return SignalState.HDR;
        Boolean vid = dmReadBool(DM_TX_IS_PLAYING_HDR);
        if (vid != null && vid) return SignalState.HDR;
        return (hdrType < 0 || vid == null) ? SignalState.UNKNOWN : SignalState.SDR;
    }

    public int getHdrType() {
        synchronized (TV_LOCK) {
            IBinder b = tvBinder;
            if (b == null) return -1;
            Parcel d = obtainParcel(b), r = Parcel.obtain();
            try {
                d.writeInterfaceToken(TV_DESC);
                if (!b.transact(TV_TX_GET_HDR_TYPE, d, r, 0)) return -1;
                r.readException();
                return r.readInt();
            } catch (Throwable t) {
                return -1;
            } finally { r.recycle(); d.recycle(); }
        }
    }

    public int getPictureMode() { return tvWinReadInt(TV_TX_GET_PICTURE_MODE, 0); }
    public int getTvGammaLevel() { return tvWinReadInt(TV_TX_GET_TV_GAMMA, 0); }
    public int getHdrDyToneStatus() { return tvWinReadInt(TV_TX_GET_HDR_DY_TONE_STATUS, 0); }

    /** Sets native HDR Dynamic Tone Mapping (0=OFF, 1=ON) on main window 0. */
    public boolean setHdrDyToneEnabled(boolean on) {
        synchronized (TV_LOCK) {
            IBinder b = tvBinder;
            if (b == null) return false;
            Parcel d = obtainParcel(b), r = Parcel.obtain();
            try {
                d.writeInterfaceToken(TV_DESC);
                d.writeInt(0);
                d.writeInt(on ? 1 : 0);
                if (!b.transact(TV_TX_TOGGLE_HDR_DY_TONE, d, r, 0)) return false;
                r.readException();
                return r.readBoolean();
            } catch (Throwable t) {
                Log.w(TAG, "setHdrDyToneEnabled(" + on + ") err: " + t.getMessage());
                return false;
            } finally { r.recycle(); d.recycle(); }
        }
    }

    // --- Native DBLE (Dynamic Black Level Enhancement) guard ---

    /** Returns 0=OFF, 1=ON, 2=INSTANT_OFF, 3=PAUSE, or -1 if unavailable. */
    public int getDynamicBlackType() {
        return dmReadInt(DM_TX_GET_DYNAMIC_BLACK_TYPE);
    }

    /** Returns native DBLE strength level (1=Low, 2=Mid, 3=High), or -1 if unavailable. */
    public int getDynamicBlackLevel() {
        return dmReadInt(DM_TX_GET_DYNAMIC_BLACK_LEVEL);
    }

    /** Sets native DBLE type (0=OFF disables hardware & clears active mode's DB flag, no toast). */
    public boolean setDynamicBlackType(int type) {
        synchronized (DM_LOCK) {
            IBinder b = dmBinder;
            if (b == null) return false;
            Parcel d = obtainParcel(b), r = Parcel.obtain();
            try {
                d.writeInterfaceToken(DM_DESC);
                d.writeInt(type);
                if (!b.transact(DM_TX_SET_DYNAMIC_BLACK_TYPE, d, r, 0)) return false;
                r.readException();
                return r.readBoolean();
            } catch (Throwable t) {
                Log.w(TAG, "setDynamicBlackType(" + type + ") err: " + t.getMessage());
                return false;
            } finally { r.recycle(); d.recycle(); }
        }
    }

    public boolean setTvGammaLevel(int level) {
        synchronized (TV_LOCK) {
            IBinder b = tvBinder;
            if (b == null) return false;
            Parcel d = obtainParcel(b), r = Parcel.obtain();
            try {
                d.writeInterfaceToken(TV_DESC);
                d.writeInt(0);
                d.writeInt(level);
                if (!b.transact(TV_TX_SET_TV_GAMMA, d, r, 0)) return false;
                r.readException();
                return r.readBoolean();
            } catch (Throwable t) {
                return false;
            } finally { r.recycle(); d.recycle(); }
        }
    }

    /** Reads Titan Noir motorized iris ring level (0=Dynamic, 20=f/2.0, 30=f/3.0, 40=f/4.0, 55=f/5.5, 70=f/7.0). */
    public int getIrisLevel() {
        synchronized (TV_LOCK) {
            IBinder b = tvBinder;
            if (b == null) return -1;
            Parcel d = obtainParcel(b), r = Parcel.obtain();
            try {
                d.writeInterfaceToken(TV_DESC);
                if (!b.transact(TV_TX_GET_IRIS_LEVEL, d, r, 0)) return -1;
                r.readException();
                return r.readInt();
            } catch (Throwable t) {
                Log.w(TAG, "getIrisLevel err: " + t.getMessage());
                return -1;
            } finally { r.recycle(); d.recycle(); }
        }
    }

    /** Sets Titan Noir motorized iris ring level (0=Dynamic, 20=f/2.0, 30=f/3.0, 40=f/4.0, 55=f/5.5, 70=f/7.0). */
    public boolean setIrisLevel(int hwLevel) {
        synchronized (TV_LOCK) {
            IBinder b = tvBinder;
            if (b == null) return false;
            Parcel d = obtainParcel(b), r = Parcel.obtain();
            try {
                d.writeInterfaceToken(TV_DESC);
                d.writeInt(hwLevel);
                if (!b.transact(TV_TX_SET_IRIS_LEVEL, d, r, 0)) return false;
                r.readException();
                int ret = r.readInt();
                Log.i(TAG, "setIrisLevel(" + hwLevel + ") -> " + ret);
                return true;
            } catch (Throwable t) {
                Log.w(TAG, "setIrisLevel(" + hwLevel + ") err: " + t.getMessage());
                return false;
            } finally { r.recycle(); d.recycle(); }
        }
    }

    /** Reads Dolby Vision DM4 configured screen size in inches (80..300), or -1 if unavailable. */
    public int getDolbyVisionTmaxSize() {
        return tvReadInt(TV_TX_GET_DV_TMAX_SIZE);
    }

    /** Reads Dolby Vision DM4 configured screen gain in tenths (5..20 => 0.5..2.0), or -1 if unavailable. */
    public int getDolbyVisionTmaxGain() {
        return tvReadInt(TV_TX_GET_DV_TMAX_GAIN);
    }

    /**
     * Syncs screen gain & size into Dolby Vision DM4 tone mapping.
     * Exact parameter order verified from xgimi_settings.apk: arg0=gainTenths (5..20), arg1=sizeInches (80..300).
     */
    public boolean setDolbyVisionTmax(int gainTenths, int sizeInches) {
        synchronized (TV_LOCK) {
            IBinder b = tvBinder;
            if (b == null) return false;
            Parcel d = obtainParcel(b), r = Parcel.obtain();
            try {
                d.writeInterfaceToken(TV_DESC);
                d.writeInt(gainTenths);
                d.writeInt(sizeInches);
                if (!b.transact(TV_TX_SET_DV_TMAX, d, r, 0)) return false;
                r.readException();
                boolean ok = r.readBoolean();
                Log.i(TAG, "setDolbyVisionTmax(gain=" + gainTenths + ", size=" + sizeInches + ") -> " + ok);
                return ok;
            } catch (Throwable t) {
                Log.w(TAG, "setDolbyVisionTmax err: " + t.getMessage());
                return false;
            } finally { r.recycle(); d.recycle(); }
        }
    }

    /** Reads Dolby Vision picture mode (0=Bright, 1=Dark/Soft, 2=Custom), or -1 if unavailable. */
    public int getDolbyVisionPicMode() {
        return tvReadInt(TV_TX_GET_DV_PIC_MODE);
    }

    /** Sets Dolby Vision picture mode (0=Bright, 1=Dark/Soft, 2=Custom). */
    public boolean setDolbyVisionPicMode(int mode) {
        synchronized (TV_LOCK) {
            IBinder b = tvBinder;
            if (b == null) return false;
            Parcel d = obtainParcel(b), r = Parcel.obtain();
            try {
                d.writeInterfaceToken(TV_DESC);
                d.writeInt(mode);
                if (!b.transact(TV_TX_SET_DV_PIC_MODE, d, r, 0)) return false;
                r.readException();
                boolean ok = r.readBoolean();
                Log.i(TAG, "setDolbyVisionPicMode(" + mode + ") -> " + ok);
                return ok;
            } catch (Throwable t) {
                Log.w(TAG, "setDolbyVisionPicMode(" + mode + ") err: " + t.getMessage());
                return false;
            } finally { r.recycle(); d.recycle(); }
        }
    }

    private int tvReadInt(int tx) {
        synchronized (TV_LOCK) {
            IBinder b = tvBinder;
            if (b == null) return -1;
            Parcel d = obtainParcel(b), r = Parcel.obtain();
            try {
                d.writeInterfaceToken(TV_DESC);
                if (!b.transact(tx, d, r, 0)) return -1;
                r.readException();
                return r.readInt();
            } catch (Throwable t) {
                return -1;
            } finally { r.recycle(); d.recycle(); }
        }
    }

    /** Hardware RGB current telemetry [R, G, B] or null. */
    public int[] getCurHwCurrentRgb() {
        synchronized (FAC_LOCK) {
            IBinder b = facBinder;
            if (b == null) return null;
            Parcel d = obtainParcel(b), r = Parcel.obtain();
            try {
                d.writeInterfaceToken(FAC_DESC);
                if (!b.transact(FAC_TX_GET_CUR_HW_CURRENT, d, r, 0)) return null;
                r.readException();
                boolean ok = r.readBoolean();
                int present = r.readInt();
                if (!ok || present == 0) return null;
                int start = r.dataPosition(), sz = r.readInt();
                int cr = r.readInt(), cg = r.readInt(), cb = r.readInt();
                r.setDataPosition(start + sz);
                return new int[] { cr, cg, cb };
            } catch (Throwable t) {
                return null;
            } finally { r.recycle(); d.recycle(); }
        }
    }

    // --- 256-point 12-bit Hardware LUT (RAM-only TX 13) ---

    /**
     * Writes symmetric 256-point 12-bit (0..4095) gamma LUT directly into MT5877 RAM.
     * Verified ~0.6 ms round-trip, zero flash/DB writes, active in both SDR and HDR10.
     */
    public boolean setGammaLut256(char[] rgbLut) {
        return setGammaLut256Rgb(rgbLut, rgbLut, rgbLut);
    }

    /** Writes independent R, G, B 256-point 12-bit LUTs directly into RAM (zero flash writes). */
    public boolean setGammaLut256Rgb(char[] rLut, char[] gLut, char[] bLut) {
        if (rLut == null || gLut == null || bLut == null
                || rLut.length != 256 || gLut.length != 256 || bLut.length != 256) return false;
        synchronized (LUT_LOCK) {
            IBinder b = mtkDispBinder;
            if (b == null) return false;
            Parcel d = obtainParcel(b), r = Parcel.obtain();
            try {
                d.writeInterfaceToken(MTK_DISP_DESC);
                d.writeCharArray(rLut);
                d.writeCharArray(gLut);
                d.writeCharArray(bLut);
                if (!b.transact(MTK_TX_SET_GAMMA_CURVE, d, r, 0)) return false;
                r.readException();
                return true;
            } catch (Throwable t) {
                Log.w(TAG, "setGammaLut256Rgb err: " + t.getMessage());
                return false;
            } finally { r.recycle(); d.recycle(); }
        }
    }

    /** Pure 100% RAM-only identity LUT restore (never writes TV NVRAM settings). */
    public boolean restoreIdentityLutOnly() {
        return setGammaLut256(DynamicLutSolver.buildIdentityLut());
    }

    /**
     * Restores RAM identity LUT and, only if the active signal format still matches
     * the mode where origGammaLevel was sampled, re-triggers the current mode's own
     * gamma preset without ever cross-contaminating SDR and HDR10 NVRAM presets.
     */
    public boolean restoreIdentityLutAndGamma(int origGammaLevel, boolean origWasHdr) {
        boolean ok = setGammaLut256(DynamicLutSolver.buildIdentityLut());
        if (origGammaLevel >= 0 && isTvReady() && (isPlayingHdr() == origWasHdr)) {
            int curGamma = getTvGammaLevel();
            if (curGamma == origGammaLevel) {
                ok &= setTvGammaLevel(curGamma);
            }
        }
        return ok;
    }

    public boolean restoreIdentityLutAndGamma(int origGammaLevel) {
        return restoreIdentityLutOnly();
    }

    // --- Generic helpers ---

    private Boolean dmReadBool(int tx) {
        synchronized (DM_LOCK) {
            IBinder b = dmBinder;
            if (b == null) return null;
            Parcel d = obtainParcel(b), r = Parcel.obtain();
            try {
                d.writeInterfaceToken(DM_DESC);
                if (!b.transact(tx, d, r, 0)) return null;
                r.readException();
                return r.readBoolean();
            } catch (Throwable t) {
                return null;
            } finally { r.recycle(); d.recycle(); }
        }
    }

    private int dmReadInt(int tx) {
        synchronized (DM_LOCK) {
            IBinder b = dmBinder;
            if (b == null) return -1;
            Parcel d = obtainParcel(b), r = Parcel.obtain();
            try {
                d.writeInterfaceToken(DM_DESC);
                if (!b.transact(tx, d, r, 0)) return -1;
                r.readException();
                return r.readInt();
            } catch (Throwable t) {
                return -1;
            } finally { r.recycle(); d.recycle(); }
        }
    }

    private int tvWinReadInt(int tx, int win) {
        synchronized (TV_LOCK) {
            IBinder b = tvBinder;
            if (b == null) return -1;
            Parcel d = obtainParcel(b), r = Parcel.obtain();
            try {
                d.writeInterfaceToken(TV_DESC);
                d.writeInt(win);
                if (!b.transact(tx, d, r, 0)) return -1;
                r.readException();
                return r.readInt();
            } catch (Throwable t) {
                return -1;
            } finally { r.recycle(); d.recycle(); }
        }
    }
}
