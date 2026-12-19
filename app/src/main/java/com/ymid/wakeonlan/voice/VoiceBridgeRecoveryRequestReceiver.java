package com.ymid.wakeonlan.voice;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * Runs in the default app process and bridges recovery requests from the
 * isolated :voice_bridge_recovery process to the user-enabled AccessibilityService.
 */
public final class VoiceBridgeRecoveryRequestReceiver extends BroadcastReceiver {
    public static final String ACTION_RECOVER_MAIN_BRIDGE =
            "com.ymid.wakeonlan.action.RECOVER_VOICE_BRIDGE";
    private static final String TAG = "VoiceBridgeRecovery";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !ACTION_RECOVER_MAIN_BRIDGE.equals(intent.getAction())) return;

        if (!VoiceBridgeAccessibilityService.isAccessibilityEnabled(context)) {
            Log.w(TAG, "Recovery request ignored: Accessibility is disabled by the user");
            return;
        }

        if (!VoiceBridgeAccessibilityService.isServiceConnected()) {
            // Android owns AccessibilityService binding. The isolated Guardian
            // cannot and must not enable or bind it on the user's behalf.
            Log.w(TAG, "Recovery request received; AccessibilityService is awaiting Android rebind");
            return;
        }

        boolean running = VoiceBridgeAccessibilityService.ensureBridgeServerRunning();
        Log.w(TAG, "Main Voice Bridge recovery request completed; running=" + running);
    }
}
