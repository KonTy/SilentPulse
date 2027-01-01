package com.silentpulse.messenger.feature.watchsync

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.silentpulse.messenger.injection.appComponent

/** A restart or an app update stops the service. Switched off in the manifest until the service is needed. */
class WatchRestartReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED ->
                appComponent.watchSyncManager().resume()
        }
    }
}
