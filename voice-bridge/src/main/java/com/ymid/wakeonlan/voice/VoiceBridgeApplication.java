package com.ymid.wakeonlan.voice;

import android.app.Application;

import com.ymid.wakeonlan.crash.CrashLogDirectory;
import com.ymid.wakeonlan.crash.CrashReporter;
import com.ymid.wakeonlan.ui.notifications.NotificationHelper;

/**
 * Minimal process initialization for the standalone voice-only package.
 * Intentionally does not initialize launcher, widget, or periodic monitoring
 * components from the full RE:Vision application.
 */
public final class VoiceBridgeApplication extends Application {
    @Override public void onCreate() {
        super.onCreate();
        CrashLogDirectory.ensure(this);
        CrashReporter.INSTANCE.initialize(this);
        NotificationHelper.INSTANCE.createChannels(this);
    }
}
