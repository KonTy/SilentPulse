package com.silentpulse.messenger.feature.watchsync.bolide

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.Context
import com.silentpulse.messenger.feature.watchsync.BluetoothAccess
import com.silentpulse.messenger.feature.watchsync.SyncException
import com.silentpulse.messenger.feature.watchsync.SyncProblem
import com.silentpulse.messenger.feature.watchsync.SyncWakeLock
import com.silentpulse.messenger.feature.watchsync.WatchSyncPreferences

/** One connection to the watch. */
internal interface BolideLink : LinkChannel {
    /** With [patiently] it waits as long as it takes. */
    suspend fun connect(patiently: Boolean)
    /** Pairs, unless that is done. The user confirms it. */
    suspend fun bond()
    /** Prepares the link for [send] and [receive]. */
    suspend fun open()
    /** Saves power between two messages. They still work, only slower. */
    fun rest()
    fun close()
}

/** The phone's Bluetooth as far as [BolideSync] needs it. */
internal interface BolideRadio {
    val isPaired: Boolean
    /** Throws [SyncException] when there is no way to connect now. */
    fun link(): BolideLink
    fun keepAwake(limitMs: Long): AutoCloseable
}

@SuppressLint("MissingPermission")
internal class AndroidBolideRadio(
    private val context: Context,
    private val bluetooth: BluetoothAccess,
    private val preferences: WatchSyncPreferences
) : BolideRadio {

    override val isPaired: Boolean
        get() = bluetooth.canConnect && device()?.bondState == BluetoothDevice.BOND_BONDED

    override fun link(): BolideLink {
        if (!bluetooth.canConnect) throw SyncException(SyncProblem.NO_PERMISSION, "may not connect")
        if (!bluetooth.isOn) throw SyncException(SyncProblem.BLUETOOTH_OFF, "Bluetooth is off")
        val device = device() ?: throw SyncException(SyncProblem.NOT_PAIRED, "no watch chosen")
        return BolideGatt(context, device)
    }

    override fun keepAwake(limitMs: Long) = SyncWakeLock(context, "watch-sync").also { it.hold(limitMs) }

    private fun device(): BluetoothDevice? = preferences.watch?.let { bluetooth.adapter?.getRemoteDevice(it.address) }
}
