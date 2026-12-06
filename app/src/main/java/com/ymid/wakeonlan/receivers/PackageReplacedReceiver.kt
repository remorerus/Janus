package com.ymid.wakeonlan.receivers

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.ymid.wakeonlan.voice.VoiceBridgeRecoveryService

class PackageReplacedReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return

        // Keep the recovery endpoint available after an application update.
        Log.i("RevisionPackage", "Package replaced; restarting Voice Bridge recovery endpoint")
        VoiceBridgeRecoveryService.start(context.applicationContext)
    }
}
