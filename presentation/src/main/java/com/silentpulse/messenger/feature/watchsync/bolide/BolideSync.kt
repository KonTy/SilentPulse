package com.silentpulse.messenger.feature.watchsync.bolide

import android.content.Context
import android.os.SystemClock
import com.silentpulse.messenger.feature.watchsync.BluetoothAccess
import com.silentpulse.messenger.feature.watchsync.SyncException
import com.silentpulse.messenger.feature.watchsync.SyncProblem
import com.silentpulse.messenger.feature.watchsync.WatchSyncPreferences
import com.silentpulse.messenger.feature.watchsync.releaseEach
import com.silentpulse.messenger.feature.watchsync.source.AndroidPhoneChanges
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
import kotlinx.coroutines.delay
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
    private val retryMs: Long = RETRY_MS,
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
        IDLE, WAITING, CONNECTING, SYNCING,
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
        /** After a live connection that broke sooner than this, the next waits longer and longer. */
        const val STABLE_MS = 60_000L
        /** About three minutes, in which a live watch can restart its sync. */
        const val LIVE_RETRIES = 6
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _state = MutableStateFlow(State.IDLE)
    private val _finished = MutableSharedFlow<SyncProblem?>(
        extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    private class Attempt(val pairing: WatchSyncPreferences.BolidePairing, @Volatile var isWaiting: Boolean) {
        lateinit var job: Job
    }

    /** One connection at a time: the next starts only after the last has closed. */
    private val radioInUse = Mutex()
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
            running.job.cancel()
        }
        val attempt = Attempt(preferences.bolidePairing, isWaiting = trigger == Trigger.WAIT)
        current = attempt
        attempt.job = scope.launch { radioInUse.withLock { run(trigger, attempt) } }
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
            var liveMs = syncWithRetries(trigger, attempt)
            var broken = 0
            while (liveMs != null) {
                attempt.isWaiting = true
                _state.value = State.WAITING
                broken = if (liveMs >= STABLE_MS) 0 else broken + 1
                if (broken > 0) delay(retryMs shl minOf(broken, LIVE_RETRIES) - 1)
                liveMs = try {
                    syncWithRetries(Trigger.WAIT, attempt)
                } catch (e: SyncException) {
                    if (!e.isPassing && e.problem != SyncProblem.NOT_FOUND || broken >= LIVE_RETRIES) throw e
                    0
                }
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

    /** How long the watch stayed connected after the sync, or null if it did not ask for that. */
    private suspend fun syncWithRetries(trigger: Trigger, attempt: Attempt): Long? {
        var patiently = trigger == Trigger.WAIT
        for (count in 1..ATTEMPTS) {
            try {
                return sync(trigger, patiently, attempt)
            } catch (e: SyncException) {
                if (!e.isPassing || count == ATTEMPTS) throw e
            }
            patiently = false
            delay(retryMs)
        }
        error("unreachable")
    }

    private val SyncException.isPassing
        get() = problem == SyncProblem.INTERRUPTED || problem == SyncProblem.NO_SYNC_SERVICE

    private suspend fun sync(trigger: Trigger, patiently: Boolean, attempt: Attempt): Long? {
        val link = radio.link()
        val byUser = trigger == Trigger.USER
        if (!byUser && !isPaired) throw SyncException(SyncProblem.NOT_PAIRED, "not paired")
        var awake = if (patiently) null else radio.keepAwake(SESSION_MS)
        val pending = PendingChanges(delays, radio::keepAwake)
        var observing: AutoCloseable? = null
        try {
            link.connect(patiently)
            attempt.isWaiting = false
            if (awake == null) awake = radio.keepAwake(SESSION_MS)
            _state.value = State.SYNCING
            val client = LinkClient(link, data)
            val report = withTimeoutOrNull(SESSION_MS) {
                if (byUser) link.bond()
                link.open()
                client.sync(onLive = { observing = changes.observe(pending) })
            } ?: throw SyncException(SyncProblem.INTERRUPTED, "sync took too long")
            currentCoroutineContext().ensureActive()
            attempt.pairing.synced(System.currentTimeMillis(), report.notSent, live = observing != null)
            syncedAt = elapsed()
            if (observing == null) return null

            val since = elapsed()
            link.rest()
            _state.value = State.LIVE
            awake.close()
            stayLive(client, pending, attempt, report)
            syncedAt = null // The watch may come back at any moment.
            return elapsed() - since
        } catch (e: SecurityException) { // The permission was just taken away.
            throw SyncException(SyncProblem.NO_PERMISSION, "may not connect")
        } finally {
            releaseEach({ observing?.close() }, { pending.close() }, { link.close() }, { awake?.close() })
        }
    }

    /** Sends each change until the connection ends, which is no failure: the watch left or stopped asking for it. */
    private suspend fun stayLive(client: LinkClient, pending: PendingChanges, attempt: Attempt, first: LinkReport) {
        var notSent = first.notSent
        try {
            while (true) {
                val batch = coroutineScope {
                    val idle = launch { client.idle() }
                    pending.next().also { idle.cancelAndJoin() }
                } ?: return
                val report = batch.use {
                    radio.keepAwake(SESSION_MS).use { withTimeoutOrNull(SESSION_MS) { client.update(batch.kinds) } }
                } ?: return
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
