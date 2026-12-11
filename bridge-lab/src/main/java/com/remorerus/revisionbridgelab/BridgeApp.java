package com.remorerus.revisionbridgelab;

import android.app.Activity;
import android.app.Application;
import android.content.ComponentCallbacks2;
import android.content.res.Configuration;
import android.os.Bundle;

/**
 * Process-wide diagnostics. Does not start LocalBridgeService: inspecting the journal
 * must not change the state being observed.
 */
public final class BridgeApp extends Application
        implements Application.ActivityLifecycleCallbacks, ComponentCallbacks2 {

    private int startedActivities;

    @Override public void onCreate() {
        super.onCreate();
        BridgeDiag.init(this);
        BridgeDiag.registerSystemObservers(this);
        BridgeDiag.startHeartbeat();
        registerActivityLifecycleCallbacks(this);
        registerComponentCallbacks(this);
    }

    @Override public void onActivityStarted(Activity activity) {
        startedActivities++;
        if (startedActivities == 1) {
            BridgeDiag.log("APP_FOREGROUND", "activity=" + activity.getClass().getSimpleName());
        }
    }

    @Override public void onActivityStopped(Activity activity) {
        startedActivities = Math.max(0, startedActivities - 1);
        if (startedActivities == 0) {
            BridgeDiag.log("APP_BACKGROUND", "activity=" + activity.getClass().getSimpleName());
        }
    }

    @Override public void onTrimMemory(int level) {
        BridgeDiag.log("APP_TRIM_MEMORY", "level=" + level
                + " startedActivities=" + startedActivities);
    }

    @Override public void onLowMemory() {
        BridgeDiag.log("APP_LOW_MEMORY", "startedActivities=" + startedActivities);
    }

    @Override public void onActivityCreated(Activity activity, Bundle state) {}
    @Override public void onActivityResumed(Activity activity) {}
    @Override public void onActivityPaused(Activity activity) {}
    @Override public void onActivitySaveInstanceState(Activity activity, Bundle state) {}
    @Override public void onActivityDestroyed(Activity activity) {}
    @Override public void onConfigurationChanged(Configuration configuration) {}
}
