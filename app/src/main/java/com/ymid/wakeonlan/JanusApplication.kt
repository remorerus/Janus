package com.ymid.wakeonlan

import android.app.Application
import android.os.Build
import android.os.Process
import com.ymid.wakeonlan.config.RemoteConfigManager
import com.ymid.wakeonlan.crash.CrashLogDirectory
import com.ymid.wakeonlan.crash.CrashReporter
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

        // The mirror Provider runs in its own lightweight process. Do not start
        // unrelated application services (especially Voice Bridge recovery) there.
        // This keeps cold widget reads independent from the interactive app process.
        val processName = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            Application.getProcessName()
        } else {
            runCatching {
                java.io.File("/proc/" + Process.myPid() + "/cmdline").readText()
                    .substringBefore('\u0000')
            }.getOrNull()
        }
        if (processName == "$packageName:device_mirror") return

        // ContentProviders are published immediately after Application.onCreate().
        // Keep this method free of filesystem, Firebase/Crashlytics, service and
        // database initialization so a cold DeviceMirrorProvider request can bind
        // before any optional startup work begins.
        Executors.newSingleThreadExecutor().execute {
            try {
                CrashLogDirectory.ensure(this)
                CrashReporter.initialize(this)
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
            }
        }
    }
}
