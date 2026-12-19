package com.ymid.wakeonlan.voice;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * Runs in the default app process and bridges recovery requests from the
 * independent :voice_bridge_recovery process to the bound AccessibilityService.
 */
public final class VoiceBridgeRecoveryRequestReceiver extends BroadcastReceiver {
    public static final String ACTION_RECOVER =
            "com.ymid.wakeonlan.ACTION_RECOVER_VOICE_BRIDGE";
    private static final String TAG = "RevisionVoiceBridge";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !ACTION_RECOVER.equals(intent.getAction())) return;

        boolean connected = VoiceBridgeAccessibilityService.isServiceConnected();
        boolean running = connected
                && VoiceBridgeAccessibilityService.ensureBridgeServerRunning();
        Log.i(TAG, "Recovery request handled in main process; accessibilityConnected="
                + connected + ", bridgeRunning=" + running);
    }
}
