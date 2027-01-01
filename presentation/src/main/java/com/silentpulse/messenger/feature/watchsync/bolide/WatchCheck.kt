package com.silentpulse.messenger.feature.watchsync.bolide

import android.content.Context
import com.silentpulse.messenger.feature.watchsync.BluetoothAccess
import com.silentpulse.messenger.feature.watchsync.SyncException
import com.silentpulse.messenger.feature.watchsync.SyncProblem
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject

/** Finds out whether a device is a watch to sync with, over one connection and without saving or sending anything. */
class WatchCheck internal constructor(
    private val limitMs: Long = LIMIT_MS, private val newLink: (address: String) -> BolideLink?
) {
    @Inject constructor(context: Context, bluetooth: BluetoothAccess) : this(
        newLink = { address -> bluetooth.adapter?.getRemoteDevice(address)?.let { BolideGatt(context, it) } }
    )

    private companion object {
        /** A little more than all steps of the connection may take together. */
        const val LIMIT_MS = 120_000L
    }

    /** Null when it is one. [onConnected] is called before Android may ask the user to compare the codes. */
    suspend fun run(address: String, onConnected: () -> Unit): SyncProblem? {
        val link = newLink(address) ?: return SyncProblem.BLUETOOTH_OFF
        return try {
            withTimeoutOrNull(limitMs) {
                link.connect(patiently = false)
                onConnected()
                link.bond()
                link.open()
                true
            }.let { if (it == null) SyncProblem.INTERRUPTED else null }
        } catch (e: SyncException) {
            e.problem
        } catch (_: SecurityException) { // The permission was just taken away.
            SyncProblem.NO_PERMISSION
        } finally {
            link.close()
        }
    }
}
