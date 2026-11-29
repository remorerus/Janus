package com.remorerus.revisionbridgelab;

import android.app.Application;

/**
 * Records PROCESS_START and runs the process-wide heartbeat. It deliberately does NOT start
 * LocalBridgeService: opening the diagnostic viewer must not change the state being observed.
 */
public final class BridgeApp extends Application {
    @Override public void onCreate() {
        super.onCreate();
        BridgeDiag.init(this);
        BridgeDiag.startHeartbeat();
    }
}
