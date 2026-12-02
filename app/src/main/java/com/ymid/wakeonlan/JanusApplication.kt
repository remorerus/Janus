package com.ymid.wakeonlan

import android.app.Application
import android.app.ActivityManager
import android.os.Build
import android.os.Process
import android.util.Log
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
        Log.i("RevisionProcessTrace", "PROCESS_START package=$packageName pid=${Process.myPid()} uid=${Process.myUid()}")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val activityManager = getSystemService(ActivityManager::class.java)
                val previousExit = activityManager?.getHistoricalProcessExitReasons(packageName, 0, 5)
                    ?.firstOrNull()
                if (previousExit != null) {
                    Log.w(
                        "RevisionProcessTrace",
                        "PREVIOUS_EXIT pid=${previousExit.pid} reason=${previousExit.reason} " +
                            "status=${previousExit.status} importance=${previousExit.importance} " +
                            "timestamp=${previousExit.timestamp} process=${previousExit.processName}"
                    )
                }
            } catch (failure: RuntimeException) {
                Log.w("RevisionProcessTrace", "EXIT_HISTORY_UNAVAILABLE type=${failure.javaClass.simpleName}")
            }
        }
        // Prepare local report locations and install the crash handler before
        // starting services or touching the encrypted database.
        CrashLogDirectory.ensure(this)
        CrashReporter.initialize(this)
        CrashReporter.setOperation("application.initialize_services")
        LauncherIconManager.register(this)
        RemoteConfigManager.initialize()
        NotificationHelper.createChannels(this)
        MonitoringScheduler.scheduleIfEnabled(this)
        // Keep a local recovery endpoint available so the AIUI agent can reopen
        // Android Accessibility settings if the main bridge service is disabled.
        VoiceBridgeRecoveryService.start(this)
        LauncherIconWorker.schedule(this)
        CrashReporter.clearOperation()

        Executors.newSingleThreadExecutor().execute {
            CrashReporter.setOperation("database.background_init")
            try {
                DatabaseInstanceManager.getInstance(this)
                CrashReporter.clearOperation()
            } catch (failure: Throwable) {
                // The old startup path swallowed this exception. Preserve the app's
                // current behavior but persist the exact database startup failure.
                CrashReporter.recordException("database.background_init", failure)
            }
        }
    }
}
