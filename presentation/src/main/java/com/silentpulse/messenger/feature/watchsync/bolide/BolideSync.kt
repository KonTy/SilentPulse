package com.silentpulse.messenger.feature.watchsync.bolide

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.os.SystemClock
import com.silentpulse.messenger.feature.watchsync.BluetoothAccess
import com.silentpulse.messenger.feature.watchsync.SyncException
import com.silentpulse.messenger.feature.watchsync.SyncProblem
import com.silentpulse.messenger.feature.watchsync.SyncWakeLock
import com.silentpulse.messenger.feature.watchsync.WatchSyncPreferences
import com.silentpulse.messenger.feature.watchsync.source.SelectedPhoneData
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/** Runs syncs with the BolideOS watch, one at a time. */
@Singleton
class BolideSync @Inject constructor(
    private val context: Context,
    private val preferences: WatchSyncPreferences,
    private val bluetooth: BluetoothAccess,
    private val data: SelectedPhoneData
) {
    enum class State { IDLE, WAITING, CONNECTING, SYNCING }

    enum class Trigger {
        /** The user asked for it and is there to confirm the pairing. */
        USER,
        /** Android saw the watch. */
        APPEARED,
        /** Nobody tells when the watch is near, so wait until it connects. */
        WAIT
    }

    private companion object {
        const val ATTEMPTS = 3
        const val RETRY_MS = 3_000L
        const val SESSION_MS = 180_000L
        /** The end of a sync can look to Android as if the watch came back. */
        const val SEEN_AGAIN_MS = 60_000L
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _state = MutableStateFlow(State.IDLE)
    private val _finished = MutableSharedFlow<SyncProblem?>(
        extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    private var job: Job? = null
    @Volatile private var syncedAt: Long? = null

    val state: StateFlow<State> = _state

    /** After every sync: what went wrong, or null. */
    val finished: SharedFlow<SyncProblem?> = _finished

    val isPaired: Boolean
        @SuppressLint("MissingPermission")
        get() = bluetooth.canConnect && device()?.bondState == BluetoothDevice.BOND_BONDED

    /** Does nothing while a sync runs. Waiting for the watch gives way to a sync that can start now. */
    @Synchronized
    fun start(trigger: Trigger) {
        val recent = syncedAt?.let { SystemClock.elapsedRealtime() - it < SEEN_AGAIN_MS } == true
        if (trigger == Trigger.APPEARED && recent) return
        if (job?.isActive == true) {
            if (_state.value != State.WAITING || trigger == Trigger.WAIT) return
            job?.cancel()
        }
        _state.value = if (trigger == Trigger.WAIT) State.WAITING else State.CONNECTING
        job = scope.launch { run(trigger) }
    }

    @Synchronized
    fun stop() {
        job?.cancel()
        job = null
        _state.value = State.IDLE
    }

    private suspend fun run(trigger: Trigger) {
        val problem = try {
            val report = syncWithRetries(trigger)
            syncedAt = SystemClock.elapsedRealtime()
            preferences.bolideSynced(System.currentTimeMillis(), report.notSent)
            null
        } catch (e: SyncException) {
            Timber.w("watch sync: ${e.problem} ${e.message}")
            preferences.bolideFailed(e.problem)
            e.problem
        }
        _state.value = State.IDLE
        _finished.tryEmit(problem)
    }

    private suspend fun syncWithRetries(trigger: Trigger): LinkReport {
        var patiently = trigger == Trigger.WAIT
        for (attempt in 1..ATTEMPTS) {
            try {
                return sync(trigger, patiently)
            } catch (e: SyncException) {
                val passing = e.problem == SyncProblem.INTERRUPTED || e.problem == SyncProblem.NO_SYNC_SERVICE
                if (!passing || attempt == ATTEMPTS) throw e
            }
            patiently = false
            delay(RETRY_MS)
        }
        error("unreachable")
    }

    @SuppressLint("MissingPermission")
    private suspend fun sync(trigger: Trigger, patiently: Boolean): LinkReport {
        if (!bluetooth.canConnect) throw SyncException(SyncProblem.NO_PERMISSION, "may not connect")
        if (!bluetooth.isOn) throw SyncException(SyncProblem.BLUETOOTH_OFF, "Bluetooth is off")
        val device = device() ?: throw SyncException(SyncProblem.NOT_PAIRED, "no watch chosen")
        val byUser = trigger == Trigger.USER
        if (!byUser && device.bondState != BluetoothDevice.BOND_BONDED) {
            throw SyncException(SyncProblem.NOT_PAIRED, "not paired")
        }
        val link = BolideGatt(context, device)
        val wakeLock = SyncWakeLock(context, "watch-sync")
        try {
            if (!patiently) wakeLock.hold(SESSION_MS)
            link.connect(patiently)
            wakeLock.hold(SESSION_MS)
            _state.value = State.SYNCING
            return withTimeoutOrNull(SESSION_MS) {
                if (byUser) link.bond()
                link.open()
                LinkClient(link, data).sync()
            } ?: throw SyncException(SyncProblem.INTERRUPTED, "sync took too long")
        } catch (e: SecurityException) { // The permission was just taken away.
            throw SyncException(SyncProblem.NO_PERMISSION, "may not connect")
        } finally {
            link.close()
            wakeLock.release()
        }
    }

    private fun device(): BluetoothDevice? = preferences.watch?.let { bluetooth.adapter?.getRemoteDevice(it.address) }
}
