package com.silentpulse.messenger.feature.watchsync.garmin

import android.content.Context
import com.silentpulse.messenger.feature.watchsync.BluetoothAccess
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
    private val newRadio: () -> GarminRadio
) {
    @Inject constructor(
        context: Context, preferences: WatchSyncPreferences, bluetooth: BluetoothAccess,
        data: SelectedPhoneData.Factory
    ) : this(
        preferences, data.create(SelectedPhoneData.Limits.GARMIN),
        canOpen = { bluetooth.canAdvertise && bluetooth.isOn },
        newRadio = { AndroidGarminRadio(context, bluetooth) }
    )

    enum class State { OFF, WAITING, UNAVAILABLE }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _state = MutableStateFlow(State.OFF)
    val state: StateFlow<State> = _state

    /** One radio at a time: the next opens only after the last has closed. */
    private val radioInUse = Mutex()
    private var job: Job? = null
    private var pairing: WatchSyncPreferences.GarminPairing? = null

    /** Changes nothing while it runs with the same key. Tries again after a failure. */
    fun open() {
        val wanted = preferences.garminPairing
        if (wanted == null || !canOpen()) return close()
        if (job?.isActive == true && wanted === pairing) return
        job?.cancel()
        pairing = wanted
        job = scope.launch { radioInUse.withLock { host(wanted) } }
    }

    fun close() {
        job?.cancel()
        job = null
        _state.value = State.OFF
    }

    private suspend fun host(pairing: WatchSyncPreferences.GarminPairing) {
        var ended = State.OFF
        var choices: AutoCloseable? = null
        try {
            val host = GarminHost(
                pairing.key, newRadio(), pairing,
                readItems = { GarminItems.read(data, System.currentTimeMillis(), TimeZone.getDefault()) },
                onWaiting = { _state.value = State.WAITING },
                onSynced = { notSent -> pairing.synced(System.currentTimeMillis(), notSent) }
            )
            choices = preferences.observeChoices { _, isTighter -> if (isTighter) host.dropAll() }
            host.run()
            currentCoroutineContext().ensureActive()
            ended = State.UNAVAILABLE
        } finally {
            choices?.close()
            _state.value = ended
        }
    }
}
