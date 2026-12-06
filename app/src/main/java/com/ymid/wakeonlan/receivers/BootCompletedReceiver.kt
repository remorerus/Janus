package com.ymid.wakeonlan.receivers

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.ymid.wakeonlan.voice.VoiceBridgeRecoveryService

class BootCompletedReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return

        // Restore only the independent voice recovery endpoint after reboot.
        // The 38761 listener reconnects when Android rebinds the enabled
        // AccessibilityService.
        Log.i("RevisionBoot", "Boot completed; restarting Voice Bridge recovery endpoint")
        VoiceBridgeRecoveryService.start(context.applicationContext)
    }
}
