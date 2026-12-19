package com.xgimi.dynamicengine;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * Ensures the laser output gate (setScreenOnOff(true)) is never left OFF across reboots,
 * app updates, or shutdowns, and restarts the foreground service if enabled.
 */
public final class SafetyRecoveryReceiver extends BroadcastReceiver {
    private static final String TAG = "XgimiDynSafety";

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = (intent != null) ? intent.getAction() : "";
        Log.i(TAG, "SafetyRecoveryReceiver: " + action);

        XgimiHardwareBridge bridge = new XgimiHardwareBridge();
        bridge.connect();
        // Only the display service is needed to reopen the laser; TV/LUT services may start later.
        if (bridge.isDisplayReady() && bridge.getScreenOnOffState() == 0) {
            bridge.setLaserOutputEnabled(true);
        }
        bridge.disconnect();

        if (Intent.ACTION_BOOT_COMPLETED.equals(action)
                || "android.intent.action.QUICKBOOT_POWERON".equals(action)
                || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            ConfigStore.Settings cfg = new ConfigStore(context).load();
            if (DynamicEngineService.shouldRunService(cfg)) {
                DynamicEngineService.syncFromConfig(context);
            }
        }
    }
}
