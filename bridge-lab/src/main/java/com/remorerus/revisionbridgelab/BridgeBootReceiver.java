package com.remorerus.revisionbridgelab;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.util.Log;

/** Restarts the user-installed local bridge after device boot or app update. */
public final class BridgeBootReceiver extends BroadcastReceiver {
    private static final String TAG = "RevisionBridgeBoot";

    @Override public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action)
                && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) return;
        try {
            Intent service = new Intent(context, LocalBridgeService.class);
            service.setAction(LocalBridgeService.ACTION_START);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(service);
            } else {
                context.startService(service);
            }
            Log.i(TAG, "Bridge Lab start requested after " + action);
        } catch (Exception e) {
            Log.e(TAG, "Unable to start Bridge Lab after " + action, e);
        }
    }
}
