package com.xgimi.dynamicengine;

import android.accessibilityservice.AccessibilityService;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityEvent;

import java.io.FileDescriptor;
import java.io.PrintWriter;

/**
 * Global remote-control hotkey listener to summon/dismiss the Quick-Tune Overlay,
 * toggle Instant A/B Bypass, or toggle the Top HUD from any screen (HDMI, Home, apps):
 *  - Double-tap XGIMI Shortcut (Star) button (keyCode=313, scanCode=185, within 750 ms) -> Quick-Tune Panel
 *  - Double-tap or Hold MENU / SETTINGS / MOVE_HOME / INFO (600 ms) -> Quick-Tune Panel
 *  - Double-tap MUTE (within 750 ms; passes 2nd MUTE through so audio unmutes) -> Instant A/B Bypass
 *  - Hold BACK (750 ms) -> Toggle Top HUD Overlay
 */
public final class RemoteHotkeyService extends AccessibilityService {
    private static final String TAG = "XgimiDynHotkey";
    private static final long DOUBLE_TAP_WINDOW_MS = 750L;
    private static final long HOLD_MENU_MS = 600L;
    private static final long HOLD_BACK_MS = 750L;
    private static final int KEYCODE_XGIMI_STAR = 313;
    private static final int SCANCODE_XGIMI_STAR = 185;

    private static volatile RemoteHotkeyService sInstance;
    private static volatile boolean sConnected;
    private static volatile int sLastKeyCode = -1;
    private static volatile int sLastScanCode = -1;
    private static volatile int sTriggerCount = 0;
    private static volatile String sLastTriggerError = "";

    public static RemoteHotkeyService getInstance() { return sInstance; }
    public static boolean isConnected() { return sConnected; }
    public static int getLastKeyCode() { return sLastKeyCode; }
    public static int getLastScanCode() { return sLastScanCode; }
    public static int getTriggerCount() { return sTriggerCount; }
    public static String getLastTriggerError() { return sLastTriggerError; }

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private OverlayController fallbackOverlay;
    private long lastStarDownMs;
    private long lastMuteDownMs;
    private long lastMenuDownMs;
    private int lastMenuKeyCode = -1;
    private boolean holdTriggered;
    private int holdKeyCode = -1;

    private final Runnable menuHoldRunnable = () -> {
        holdTriggered = true;
        toggleOverlayPanel();
    };

    private final Runnable backHoldRunnable = () -> {
        holdTriggered = true;
        toggleHud();
    };

    private static boolean isStarKey(int keyCode, int scanCode) {
        return keyCode == KEYCODE_XGIMI_STAR && scanCode == SCANCODE_XGIMI_STAR;
    }

    private static boolean isMuteKey(int keyCode) {
        return keyCode == KeyEvent.KEYCODE_VOLUME_MUTE || keyCode == KeyEvent.KEYCODE_MUTE;
    }

    private static boolean isMenuLikeKey(int keyCode) {
        return keyCode == KeyEvent.KEYCODE_MENU
                || keyCode == KeyEvent.KEYCODE_SETTINGS
                || keyCode == KeyEvent.KEYCODE_MOVE_HOME
                || keyCode == KeyEvent.KEYCODE_INFO;
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        sInstance = this;
        sConnected = true;
        Log.i(TAG, "RemoteHotkeyService connected");
        ConfigStore.Settings cfg = new ConfigStore(this).load();
        if (DynamicEngineService.shouldRunService(cfg)) {
            DynamicEngineService.syncFromConfig(this);
        }
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) return;
        if (event.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            CharSequence pkg = event.getPackageName();
            // Cancel pending hold timer if the OS or foreground app already opened a menu/dialog.
            if (pkg != null && !"com.xgimi.dynamicengine".contentEquals(pkg)
                    && holdKeyCode != -1 && !holdTriggered) {
                cancelPendingHold();
            }
        }
    }

    @Override
    public void onInterrupt() {
        cancelPendingHold();
    }

    @Override
    public boolean onUnbind(Intent intent) {
        cancelPendingHold();
        if (fallbackOverlay != null) {
            fallbackOverlay.hidePanel();
            fallbackOverlay.setHudVisible(false);
            fallbackOverlay = null;
        }
        sConnected = false;
        sInstance = null;
        DynamicEngineService.onAccessibilityUnbound();
        return super.onUnbind(intent);
    }

    @Override
    protected boolean onKeyEvent(KeyEvent event) {
        if (event == null) return false;
        int code = event.getKeyCode();
        int scan = event.getScanCode();
        int action = event.getAction();
        if (action == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
            sLastKeyCode = code;
            sLastScanCode = scan;
        }
        long now = SystemClock.uptimeMillis();

        if (isStarKey(code, scan)) {
            if (action == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                if (lastStarDownMs > 0L && (now - lastStarDownMs) <= DOUBLE_TAP_WINDOW_MS) {
                    lastStarDownMs = 0L;
                    toggleOverlayPanel();
                } else {
                    lastStarDownMs = now;
                }
            }
            return true;
        }

        if (isMuteKey(code)) {
            if (action == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                if (lastMuteDownMs > 0L && (now - lastMuteDownMs) <= DOUBLE_TAP_WINDOW_MS) {
                    lastMuteDownMs = 0L;
                    // Pass 2nd MUTE through so mute state toggles back to unmuted
                    toggleBypass();
                } else {
                    lastMuteDownMs = now;
                }
            }
            return false;
        }

        if (isMenuLikeKey(code)) {
            if (action == KeyEvent.ACTION_DOWN) {
                if (event.getRepeatCount() == 0) {
                    if (code == lastMenuKeyCode && lastMenuDownMs > 0L
                            && (now - lastMenuDownMs) <= DOUBLE_TAP_WINDOW_MS) {
                        lastMenuDownMs = 0L;
                        lastMenuKeyCode = -1;
                        cancelPendingHold();
                        toggleOverlayPanel();
                        return true;
                    }
                    lastMenuDownMs = now;
                    lastMenuKeyCode = code;
                    holdTriggered = false;
                    holdKeyCode = code;
                    mainHandler.removeCallbacks(menuHoldRunnable);
                    mainHandler.removeCallbacks(backHoldRunnable);
                    mainHandler.postDelayed(menuHoldRunnable, HOLD_MENU_MS);
                }
                return holdTriggered;
            } else if (action == KeyEvent.ACTION_UP) {
                boolean wasTriggered = holdTriggered && holdKeyCode == code;
                cancelPendingHold();
                return wasTriggered;
            }
            return false;
        }

        if (code == KeyEvent.KEYCODE_BACK) {
            if (action == KeyEvent.ACTION_DOWN) {
                if (event.getRepeatCount() == 0) {
                    holdTriggered = false;
                    holdKeyCode = code;
                    mainHandler.removeCallbacks(menuHoldRunnable);
                    mainHandler.removeCallbacks(backHoldRunnable);
                    mainHandler.postDelayed(backHoldRunnable, HOLD_BACK_MS);
                }
                return holdTriggered;
            } else if (action == KeyEvent.ACTION_UP) {
                boolean wasTriggered = holdTriggered && holdKeyCode == code;
                cancelPendingHold();
                return wasTriggered;
            }
            return false;
        }

        return false;
    }

    private void cancelPendingHold() {
        mainHandler.removeCallbacks(menuHoldRunnable);
        mainHandler.removeCallbacks(backHoldRunnable);
        holdTriggered = false;
        holdKeyCode = -1;
    }

    private OverlayController getOrCreateFallbackOverlay() {
        if (fallbackOverlay == null) {
            final ConfigStore store = new ConfigStore(this);
            fallbackOverlay = new OverlayController(this, store, new OverlayController.Callback() {
                @Override
                public void onConfigChanged() {
                    DynamicEngineService.CONFIG_REVISION++;
                    DynamicEngineService.syncFromConfig(RemoteHotkeyService.this);
                }

                @Override
                public void onHudToggled(boolean enabled) {
                    ConfigStore.Settings next = store.load();
                    DynamicEngineService.CONFIG_REVISION++;
                    fallbackOverlay.setHudVisible(next.enabled && enabled);
                }
            });
        }
        return fallbackOverlay;
    }

    private void toggleOverlayPanel() {
        sTriggerCount++;
        try {
            DynamicEngineService inst = DynamicEngineService.getActiveInstance();
            if (inst != null) {
                if (fallbackOverlay != null && fallbackOverlay.isPanelVisible()) {
                    fallbackOverlay.hidePanel();
                }
                inst.toggleOverlayPanelDirect();
                sLastTriggerError = "";
                return;
            }
            getOrCreateFallbackOverlay().togglePanel();
            sLastTriggerError = "";
        } catch (Throwable t) {
            sLastTriggerError = t.getClass().getSimpleName() + ": " + t.getMessage();
            Log.w(TAG, "toggleOverlayPanel err: " + sLastTriggerError);
        }
    }

    private void toggleBypass() {
        sTriggerCount++;
        try {
            DynamicEngineService.toggleBypass(this);
            sLastTriggerError = "";
        } catch (Throwable t) {
            sLastTriggerError = t.getClass().getSimpleName() + ": " + t.getMessage();
            Log.w(TAG, "toggleBypass err: " + sLastTriggerError);
        }
    }

    private void toggleHud() {
        sTriggerCount++;
        try {
            DynamicEngineService.toggleHud(this);
            sLastTriggerError = "";
        } catch (Throwable t) {
            sLastTriggerError = t.getClass().getSimpleName() + ": " + t.getMessage();
            Log.w(TAG, "toggleHud err: " + sLastTriggerError);
        }
    }

    @Override
    protected void dump(FileDescriptor fd, PrintWriter pw, String[] args) {
        pw.println("XgimiDynHotkey connected=" + sConnected
                + " lastKeyCode=" + sLastKeyCode
                + " lastScanCode=" + sLastScanCode
                + " triggerCount=" + sTriggerCount
                + " lastTriggerError=" + sLastTriggerError);
    }
}
