package com.xgimi.dynamicengine;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Receives PackageInstaller status callbacks for in-app GitHub updates. */
public final class UpdateInstallReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        ReleaseUpdater.onInstallResult(context, intent);
    }
}
