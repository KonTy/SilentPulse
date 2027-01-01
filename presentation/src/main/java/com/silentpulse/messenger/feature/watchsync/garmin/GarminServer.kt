package com.silentpulse.messenger.feature.watchsync.garmin

import android.content.Context
import com.silentpulse.messenger.feature.watchsync.BluetoothAccess
import com.silentpulse.messenger.feature.watchsync.SyncWakeLock
import com.silentpulse.messenger.feature.watchsync.WatchSyncPreferences
import com.silentpulse.messenger.feature.watchsync.source.PhoneData
import com.silentpulse.messenger.feature.watchsync.source.SelectedPhoneData
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.TimeZone
import javax.inject.Inject
import javax.inject.Singleton

/** Keeps at most one [GarminHost] running. Called on the main thread only. */
@Singleton
class GarminServer internal constructor(
    private val preferences: WatchSyncPreferences,
    private val data: PhoneData,
    private val canOpen: () -> Boolean,
    private val newRadio: () -> GarminRadio,
    private val keepAwake: (limitMs: Long) -> AutoCloseable
) {
    @Inject constructor(
        context: Context, preferences: WatchSyncPreferences, bluetooth: BluetoothAccess, data: SelectedPhoneData
    ) : this(
        preferences, data,
        canOpen = { bluetooth.canAdvertise && bluetooth.isOn },
        newRadio = { AndroidGarminRadio(context, bluetooth) },
        keepAwake = { limit -> SyncWakeLock(context, "garmin-sync").also { it.hold(limit) } }
    )

    enum class State { OFF, WAITING, UNAVAILABLE }

    private companion object {
        /** Longer than reading the phone's data may take. */
        const val READ_MS = 15_000L
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _state = MutableStateFlow(State.OFF)
    val state: StateFlow<State> = _state

    /** One radio at a time: the next opens only after the last has closed. */
    private val radioInUse = Mutex()
    private var job: Job? = null
    private var key: ByteArray? = null

    /** Changes nothing while it runs with the same key. Tries again after a failure. */
    fun open() {
        val wanted = preferences.garminKey
        if (wanted == null || !canOpen()) return close()
        if (job?.isActive == true && wanted.contentEquals(key)) return
        job?.cancel()
        key = wanted
        job = scope.launch { radioInUse.withLock { host(wanted) } }
    }

    fun close() {
        job?.cancel()
        job = null
        _state.value = State.OFF
    }

    private suspend fun host(key: ByteArray) {
        var ended = State.OFF
        try {
            GarminHost(
                key, newRadio(), preferences,
                readItems = {
                    keepAwake(READ_MS).use {
                        GarminItems.read(data, System.currentTimeMillis(), TimeZone.getDefault())
                    }
                },
                onWaiting = { _state.value = State.WAITING },
                onSynced = { notSent -> preferences.garminSynced(System.currentTimeMillis(), notSent) }
            ).run()
            currentCoroutineContext().ensureActive()
            ended = State.UNAVAILABLE
        } finally {
            _state.value = ended
        }
    }
}
