package com.ymid.wakeonlan

import android.app.Application
import com.ymid.wakeonlan.config.RemoteConfigManager
import com.ymid.wakeonlan.crash.CrashLogDirectory
import com.ymid.wakeonlan.crash.CrashReporter
import com.ymid.wakeonlan.monitoring.DeviceMirrorBackgroundMonitor
import com.ymid.wakeonlan.monitoring.LauncherIconWorker
import com.ymid.wakeonlan.monitoring.MonitoringScheduler
import com.ymid.wakeonlan.persistence.DatabaseInstanceManager
import com.ymid.wakeonlan.ui.LauncherIconManager
import com.ymid.wakeonlan.ui.notifications.NotificationHelper
import com.ymid.wakeonlan.voice.VoiceBridgeRecoveryService
import java.util.concurrent.Executors

class JanusApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        // Prepare local report locations and install the crash handler before
        // starting services or touching the encrypted database.
        CrashLogDirectory.ensure(this)
        CrashReporter.initialize(this)
        // Keep Application.onCreate short. Android publishes ContentProviders only
        // after Application startup; blocking here can make the first Bridge Lab
        // request time out before DeviceMirrorProvider is available.
        Executors.newSingleThreadExecutor().execute {
            try {
                CrashReporter.setOperation("application.initialize_services")
                LauncherIconManager.register(this)
                RemoteConfigManager.initialize()
                NotificationHelper.createChannels(this)
                MonitoringScheduler.scheduleIfEnabled(this)
                // Recovery endpoint is independent of the visual widget monitor.
                VoiceBridgeRecoveryService.start(this)
                LauncherIconWorker.schedule(this)
                CrashReporter.clearOperation()
            } catch (failure: Throwable) {
                CrashReporter.recordException("application.initialize_services", failure)
            }

            try {
                CrashReporter.setOperation("database.background_init")
                DatabaseInstanceManager.getInstance(this)
                CrashReporter.clearOperation()
            } catch (failure: Throwable) {
                CrashReporter.recordException("database.background_init", failure)
            } finally {
                // Retry attachment internally if SQLCipher is temporarily unavailable.
                // This monitor belongs to Janus, not Voice Bridge.
                DeviceMirrorBackgroundMonitor.start(this)
            }
        }
    }
}
