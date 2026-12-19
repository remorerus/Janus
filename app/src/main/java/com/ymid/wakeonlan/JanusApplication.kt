package com.ymid.wakeonlan

import android.app.Application
import android.os.Build
import android.os.Process
import android.util.Log
import android.content.Context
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
    override fun attachBaseContext(base: Context) {
        Log.i("RevisionDeviceMirror", "APPLICATION_ATTACH_BEGIN pid=${Process.myPid()}")
        super.attachBaseContext(base)
        Log.i("RevisionDeviceMirror", "APPLICATION_ATTACH_END pid=${Process.myPid()}")
    }

    override fun onCreate() {
        Log.i("RevisionDeviceMirror", "APPLICATION_ONCREATE_BEGIN pid=${Process.myPid()}")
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
        Log.i("RevisionDeviceMirror", "APPLICATION_PROCESS name=$processName pid=${Process.myPid()}")
        if (processName == "$packageName:device_mirror"
            || processName == "$packageName:voice_bridge_recovery") {
            Log.i("RevisionDeviceMirror", "APPLICATION_AUXILIARY_PROCESS_EARLY_RETURN name=$processName pid=${Process.myPid()}")
            return
        }

        // ContentProviders are published immediately after Application.onCreate().
        // Keep this method free of filesystem, Firebase/Crashlytics, service and
        // database initialization so a cold DeviceMirrorProvider request can bind
        // before any optional startup work begins.
        Log.i("RevisionDeviceMirror", "APPLICATION_ONCREATE_READY pid=${Process.myPid()}")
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
