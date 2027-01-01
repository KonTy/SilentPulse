package com.silentpulse.messenger.feature.watchsync

import android.content.Context
import android.os.PowerManager

/** Keeps the phone awake between two Bluetooth events of a running sync. */
internal class SyncWakeLock(context: Context, name: String) : AutoCloseable {

    private val lock = (context.getSystemService(Context.POWER_SERVICE) as PowerManager)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SilentPulse:$name")
        .apply { setReferenceCounted(false) }

    /** Android releases it after [limitMs] at the latest. */
    fun hold(limitMs: Long) = lock.acquire(limitMs)

    override fun close() {
        if (lock.isHeld) lock.release()
    }
}
