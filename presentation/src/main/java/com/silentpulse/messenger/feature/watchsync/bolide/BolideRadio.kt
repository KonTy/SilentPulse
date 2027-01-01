package com.silentpulse.messenger.feature.watchsync.bolide

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.silentpulse.messenger.feature.watchsync.BluetoothAccess
import com.silentpulse.messenger.feature.watchsync.PrivacyGate
import com.silentpulse.messenger.feature.watchsync.SyncException
import com.silentpulse.messenger.feature.watchsync.SyncProblem
import com.silentpulse.messenger.feature.watchsync.SyncWakeLock
import com.silentpulse.messenger.feature.watchsync.WatchPresence
import com.silentpulse.messenger.feature.watchsync.WatchSyncPreferences
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/** One connection to the watch. */
internal interface BolideLink {
    /** With [patiently] it waits as long as it takes. */
    suspend fun connect(patiently: Boolean)
    /** Pairs, unless that is done. The user confirms it. */
    suspend fun bond()
    /** Prepares the link for [send] and [receive]. */
    suspend fun open()
    /** Asks [permit] before every single write, and throws why when it is not valid any more. */
    suspend fun send(message: ByteArray, permit: PrivacyGate.Permit)
    suspend fun receive(): ByteArray
    /** Saves power between two messages. They still work, only slower. */
    fun rest()
    fun close()
}

/** The phone's Bluetooth as far as [BolideSync] needs it. */
internal interface BolideRadio {
    val isPaired: Boolean
    /** Android tells when the watch comes near. */
    val noticesWatch: Boolean
    /** Throws [SyncException] when there is no way to connect now. */
    fun link(): BolideLink
    fun keepAwake(limitMs: Long): AutoCloseable
    /** A long pause ends only once the phone is awake anyway. */
    suspend fun pause(ms: Long)
}

@SuppressLint("MissingPermission")
internal class AndroidBolideRadio(
    private val context: Context,
    private val bluetooth: BluetoothAccess,
    private val preferences: WatchSyncPreferences,
    private val presence: WatchPresence
) : BolideRadio {

    override val isPaired: Boolean
        get() = bluetooth.canConnect && device()?.bondState == BluetoothDevice.BOND_BONDED

    override val noticesWatch: Boolean
        get() = preferences.watch?.let { presence.observe(it.address) } == true

    override fun link(): BolideLink {
        if (!bluetooth.canConnect) throw SyncException(SyncProblem.NO_PERMISSION, "may not connect")
        if (!bluetooth.isOn) throw SyncException(SyncProblem.BLUETOOTH_OFF, "Bluetooth is off")
        val device = device() ?: throw SyncException(SyncProblem.NOT_PAIRED, "no watch chosen")
        return BolideGatt(context, device)
    }

    override fun keepAwake(limitMs: Long) = SyncWakeLock(context, "watch-sync").also { it.hold(limitMs) }

    override suspend fun pause(ms: Long) {
        // A delay stands still while the phone sleeps, which would make hours of some minutes
        if (ms < LONG_MS || Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return delay(ms)
        val alarms = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        suspendCancellableCoroutine { waiting ->
            val listener = AlarmManager.OnAlarmListener { if (waiting.isActive) waiting.resume(Unit) }
            waiting.invokeOnCancellation { alarms.cancel(listener) }
            alarms.set(
                AlarmManager.ELAPSED_REALTIME, SystemClock.elapsedRealtime() + ms, "watch-sync",
                listener, Handler(Looper.getMainLooper())
            )
        }
    }

    private companion object {
        const val LONG_MS = 5 * 60_000L
    }

    private fun device(): BluetoothDevice? = preferences.watch?.let { bluetooth.adapter?.getRemoteDevice(it.address) }
}
