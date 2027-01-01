package com.silentpulse.messenger.feature.watchsync

import android.companion.CompanionDeviceService
import android.os.Build
import androidx.annotation.RequiresApi
import com.silentpulse.messenger.feature.watchsync.bolide.BolideSync
import com.silentpulse.messenger.injection.appComponent

/** Android binds this while the watch is near, which also keeps the process alive during the sync. */
@RequiresApi(Build.VERSION_CODES.S)
class WatchPresenceService : CompanionDeviceService() {

    override fun onCreate() {
        super.onCreate()
        appComponent.bolideSync().resumeLive()
    }

    @Deprecated("Later versions still call it through their replacements")
    override fun onDeviceAppeared(address: String) {
        if (isWatch(address)) appComponent.bolideSync().start(BolideSync.Trigger.APPEARED)
    }

    @Deprecated("Later versions still call it through their replacements")
    override fun onDeviceDisappeared(address: String) {
        if (isWatch(address)) appComponent.bolideSync().disappeared()
    }

    private fun isWatch(address: String): Boolean {
        val preferences = appComponent.watchSyncPreferences()
        return preferences.bolideEnabled && preferences.watch?.address.equals(address, ignoreCase = true)
    }
}
