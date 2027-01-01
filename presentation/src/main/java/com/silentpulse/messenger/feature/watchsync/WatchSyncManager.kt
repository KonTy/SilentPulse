package com.silentpulse.messenger.feature.watchsync

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import com.silentpulse.messenger.feature.watchsync.bolide.BolideSync
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/** Brings what runs in the background in line with the settings. With everything off, nothing does. */
@Singleton
class WatchSyncManager @Inject constructor(
    private val context: Context,
    private val preferences: WatchSyncPreferences,
    private val bluetooth: BluetoothAccess,
    private val presence: WatchPresence,
    private val bolideSync: BolideSync
) {

    /** After Android or the user stopped the app. */
    fun resume() {
        if (preferences.bolideEnabled || preferences.garminEnabled) apply()
        bolideSync.resumeLive()
    }

    /** After every change of a setting. */
    fun apply() {
        val watch = preferences.watch
        if (!preferences.bolideEnabled) {
            bolideSync.stop()
            watch?.let { presence.stopObserving(it.address) }
        }
        val needed = servesGarmin() || waitsForWatch()
        context.packageManager.setComponentEnabledSetting(
            ComponentName(context, WatchRestartReceiver::class.java),
            if (needed) PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            else PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
            PackageManager.DONT_KILL_APP
        )
        val service = Intent(context, WatchSyncService::class.java)
        if (!needed) {
            context.stopService(service)
            return
        }
        try {
            ContextCompat.startForegroundService(context, service)
        } catch (e: RuntimeException) { // Not allowed from here; opening the app tries again.
            Timber.w("watch sync service: ${e.javaClass.simpleName}")
        }
    }

    fun servesGarmin() = preferences.garminEnabled && preferences.garminKey != null && bluetooth.canAdvertise

    /** Only where Android does not tell when the watch is near. */
    fun waitsForWatch(): Boolean {
        val watch = preferences.watch ?: return false
        return preferences.bolideEnabled && bluetooth.canConnect && !presence.observe(watch.address)
    }

    fun setWatch(watch: WatchSyncPreferences.Watch) {
        val previous = preferences.watch
        if (previous != null && !previous.address.equals(watch.address, ignoreCase = true)) removeWatch()
        preferences.watch = watch
        apply()
    }

    fun removeWatch() {
        bolideSync.stop()
        preferences.watch?.let {
            presence.stopObserving(it.address)
            presence.forget(it.address)
        }
        preferences.watch = null
        apply()
    }
}
