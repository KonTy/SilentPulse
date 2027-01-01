package com.silentpulse.messenger.feature.watchsync.bolide

import android.content.Context
import android.os.SystemClock
import com.silentpulse.messenger.feature.watchsync.BluetoothAccess
import com.silentpulse.messenger.feature.watchsync.SyncException
import com.silentpulse.messenger.feature.watchsync.SyncProblem
import com.silentpulse.messenger.feature.watchsync.WatchSyncPreferences
import com.silentpulse.messenger.feature.watchsync.releaseEach
import com.silentpulse.messenger.feature.watchsync.source.AndroidPhoneChanges
import com.silentpulse.messenger.feature.watchsync.source.DataKind
import com.silentpulse.messenger.feature.watchsync.source.PhoneChanges
import com.silentpulse.messenger.feature.watchsync.source.PhoneData
import com.silentpulse.messenger.feature.watchsync.source.SelectedPhoneData
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/** Runs syncs with the BolideOS watch, one at a time. */
@Singleton
class BolideSync internal constructor(
    private val preferences: WatchSyncPreferences,
    private val data: PhoneData,
    private val radio: BolideRadio,
    private val changes: PhoneChanges,
    private val delays: PendingChanges.Delays = PendingChanges.Delays(),
    private val elapsed: () -> Long
) {
    @Inject constructor(
        context: Context, preferences: WatchSyncPreferences, bluetooth: BluetoothAccess,
        data: SelectedPhoneData.Factory, changes: AndroidPhoneChanges
    ) : this(
        preferences, data.create(SelectedPhoneData.Limits.BOLIDE),
        AndroidBolideRadio(context, bluetooth, preferences), changes, elapsed = SystemClock::elapsedRealtime
    )

    enum class State {
        IDLE, WAITING, CONNECTING,
        /** Android asks the user to compare the codes. */
        PAIRING,
        SYNCING,
        /** Connected, and every change goes to the watch at once. */
        LIVE
    }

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
    private class Attempt(val pairing: WatchSyncPreferences.BolidePairing, @Volatile var isWaiting: Boolean) {
        lateinit var job: Job
        /** Leaves a watch that keeps failing alone for a while. */
        @Volatile var isPausing = false
    }

    /** One connection at a time: the next starts only after the last has closed. */
    private val radioInUse = Mutex()
    private val reconnects = Reconnects(elapsed)
    private var current: Attempt? = null
    @Volatile private var syncedAt: Long? = null

    val state: StateFlow<State> = _state

    /** When nothing runs any more: what went wrong, or null. */
    val finished: SharedFlow<SyncProblem?> = _finished

    val isPaired: Boolean get() = radio.isPaired

    /** Does nothing while a sync runs. Waiting for the watch gives way to a sync that can start now. */
    @Synchronized
    fun start(trigger: Trigger) {
        val recent = syncedAt?.let { elapsed() - it < SEEN_AGAIN_MS } == true
        if (trigger == Trigger.APPEARED && recent) return
        current?.takeIf { it.job.isActive }?.let { running ->
            if (!running.isWaiting || trigger == Trigger.WAIT) return
            if (trigger == Trigger.APPEARED && running.isPausing && !reconnects.allowsAppearance()) return
            running.job.cancel()
        }
        if (trigger == Trigger.USER) reconnects.reset()
        val attempt = Attempt(preferences.bolidePairing, isWaiting = trigger == Trigger.WAIT)
        current = attempt
        attempt.job = scope.launch { radioInUse.withLock { run(trigger, attempt) } }
    }

    /** After Android started the app again, which it does not always tell as a watch that appeared. */
    @Synchronized
    fun resumeLive() {
        if (preferences.bolideEnabled && preferences.bolideLive) start(Trigger.WAIT)
    }

    @Synchronized
    fun stop() {
        current?.job?.cancel()
        current = null
    }

    private suspend fun run(trigger: Trigger, attempt: Attempt) {
        var problem: SyncProblem? = null
        try {
            _state.value = if (trigger == Trigger.WAIT) State.WAITING else State.CONNECTING
            var liveMs = whileLive(attempt, trigger == Trigger.USER) { syncWithRetries(trigger, attempt, ATTEMPTS) }
            while (liveMs != null) {
                attempt.isWaiting = true
                _state.value = State.WAITING
                val pauseMs = reconnects.pauseAfter(liveMs)
                if (pauseMs > 0) {
                    attempt.isPausing = true
                    radio.pause(pauseMs)
                    attempt.isPausing = false
                }
                liveMs = whileLive(attempt, false) { syncWithRetries(Trigger.WAIT, attempt, 1) }
            }
        } catch (e: SyncException) {
            currentCoroutineContext().ensureActive() // A cancelled attempt has nothing to report.
            Timber.w("watch sync: ${e.problem} ${e.message}")
            attempt.pairing.failed(e.problem)
            problem = e.problem
        } finally {
            _state.value = State.IDLE
        }
        _finished.tryEmit(problem)
    }

    /** With a live watch a passing problem is no reason to give up, only to wait longer. */
    private suspend fun whileLive(attempt: Attempt, byUser: Boolean, sync: suspend () -> Long?): Long? = try {
        sync()
    } catch (e: SyncException) {
        if (!preferences.bolideLive || !e.isPassing) throw e
        currentCoroutineContext().ensureActive()
        if (byUser || reconnects.isSlow) attempt.pairing.failed(e.problem)
        0
    }

    /** How long the watch stayed connected after the sync, or null if it did not ask for that. */
    private suspend fun syncWithRetries(trigger: Trigger, attempt: Attempt, attempts: Int): Long? {
        var patiently = trigger == Trigger.WAIT
        var first: DataKind? = null
        var count = 1
        while (true) {
            try {
                return sync(trigger, patiently, attempt, first)
            } catch (e: PrivacyTightened) {
                first = e.kind // Its replacement goes before everything else.
            } catch (e: SyncException) {
                val isWorthIt = e.isPassing && (e.problem != SyncProblem.NOT_FOUND || trigger == Trigger.USER)
                if (!isWorthIt || count++ >= attempts) throw e
            }
            patiently = false
            _state.value = State.CONNECTING
            radio.pause(RETRY_MS)
        }
    }

    private val SyncException.isPassing
        get() = problem == SyncProblem.INTERRUPTED || problem == SyncProblem.NO_SYNC_SERVICE ||
            problem == SyncProblem.NOT_FOUND

    private suspend fun sync(trigger: Trigger, patiently: Boolean, attempt: Attempt, first: DataKind?): Long? {
        val link = radio.link()
        val byUser = trigger == Trigger.USER
        if (!byUser && !isPaired) throw SyncException(SyncProblem.NOT_PAIRED, "not paired")
        var awake = if (patiently) null else radio.keepAwake(SESSION_MS)
        val pending = PendingChanges(delays, radio::keepAwake)
        val guard = PrivacyGuard()
        val choices = preferences.observeChoices { kind, isTighter -> if (isTighter) guard.tighten(kind) }
        var observing: AutoCloseable? = null
        try {
            link.connect(patiently)
            attempt.isWaiting = false
            if (awake == null) awake = radio.keepAwake(SESSION_MS)
            _state.value = if (byUser && !isPaired) State.PAIRING else State.SYNCING
            val client = LinkClient(link, data)
            val report = withTimeoutOrNull(SESSION_MS) {
                if (byUser) link.bond()
                _state.value = State.SYNCING
                link.open()
                guard.run { client.sync(first) { observing = changes.observe(pending) } }
            } ?: throw SyncException(SyncProblem.INTERRUPTED, "sync took too long")
            currentCoroutineContext().ensureActive()
            attempt.pairing.synced(System.currentTimeMillis(), report.notSent, live = observing != null)
            syncedAt = elapsed()
            if (observing == null) return null

            val since = elapsed()
            link.rest()
            _state.value = State.LIVE
            awake.close()
            stayLive(client, pending, guard, attempt, report)
            syncedAt = null // The watch may come back at any moment.
            return elapsed() - since
        } catch (e: SecurityException) { // The permission was just taken away.
            throw SyncException(SyncProblem.NO_PERMISSION, "may not connect")
        } finally {
            releaseEach(
                { link.close() }, { choices.close() }, { observing?.close() }, { pending.close() }, { awake?.close() }
            )
        }
    }

    /** Sends each change until the connection ends, which is no failure: the watch left or stopped asking for it. */
    private suspend fun stayLive(
        client: LinkClient, pending: PendingChanges, guard: PrivacyGuard, attempt: Attempt, first: LinkReport
    ) {
        var notSent = first.notSent
        pending.afterSending(first)
        try {
            while (true) {
                val kinds = coroutineScope {
                    val idle = launch { client.idle() }
                    pending.next().also { idle.cancelAndJoin() }
                } ?: return
                val report = radio.keepAwake(SESSION_MS).use {
                    pending.taken()
                    withTimeoutOrNull(SESSION_MS) { guard.run { client.update(kinds) } }
                } ?: return
                pending.afterSending(report)
                if (report.sent.isEmpty() && report.notSent == notSent) continue
                notSent = report.notSent
                currentCoroutineContext().ensureActive()
                attempt.pairing.synced(System.currentTimeMillis(), notSent, live = true)
            }
        } catch (e: SyncException) {
            Timber.i("watch sync: live connection ended, ${e.message}")
        }
    }
}
