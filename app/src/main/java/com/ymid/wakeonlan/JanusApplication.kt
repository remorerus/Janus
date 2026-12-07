package com.ymid.wakeonlan

import android.app.Application
import com.ymid.wakeonlan.crash.CrashLogDirectory
import com.ymid.wakeonlan.crash.CrashReporter
import com.ymid.wakeonlan.persistence.DatabaseInstanceManager
import com.ymid.wakeonlan.ui.LauncherIconManager
import com.ymid.wakeonlan.ui.notifications.NotificationHelper
import com.ymid.wakeonlan.voice.VoiceBridgeRecoveryService

/**
 * Minimal application bootstrap for the voice-only RE:Vision package.
 *
 * Keep the encrypted device database because voice commands resolve saved
 * device names and SSH credentials through DeviceRepository. Register only
 * the lifecycle callback needed by the existing manual UI; do not start
 * continuous device-monitoring workers automatically.
 */
class RevisionApplication : Application() {
    override fun onCreate() {
        super.onCreate()

        CrashLogDirectory.ensure(this)
        CrashReporter.initialize(this)
        CrashReporter.setOperation("application.initialize_revision_agent")

        // Keep status-driven launcher icon changes from closing an open UI screen.
        LauncherIconManager.register(this)

        // Notifications are used by the voice-triggered device actions and the
        // recovery foreground service.
        NotificationHelper.createChannels(this)

        // Starts the independent 127.0.0.1:38762 recovery endpoint. The main
        // 38761 listener remains owned by Android Accessibility.
        VoiceBridgeRecoveryService.start(this)
        CrashReporter.clearOperation()

        // Voice endpoints read saved devices and SSH configuration from Room.
        // Initialize it away from the main thread without keeping an executor
        // alive for the lifetime of the glasses process.
        Thread({
            CrashReporter.setOperation("database.background_init")
            try {
                DatabaseInstanceManager.getInstance(this)
            } catch (failure: Throwable) {
                CrashReporter.recordException("database.background_init", failure)
            } finally {
                CrashReporter.clearOperation()
            }
        }, "revision-voice-db-init").start()
    }
}
