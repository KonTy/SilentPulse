package com.silentpulse.messenger.feature.watchsync.bolide

import com.silentpulse.messenger.feature.watchsync.source.DataKind
import com.silentpulse.messenger.feature.watchsync.source.PhoneChanges
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Collects changes until each kind has been quiet for a moment, but not for longer than its limit.
 * A kind stays here until the watch holds what the phone has now.
 * The phone is kept awake only for notifications and the user's choices; the rest can wait for it to wake up.
 */
internal class PendingChanges(
    private val delays: Delays = Delays(),
    private val keepAwake: (limitMs: Long) -> AutoCloseable
) : PhoneChanges.Listener, AutoCloseable {

    private companion object {
        const val AWAKE_MS = 10_000L
        /** After this many failures a kind waits for a change. */
        const val RETRIES = 4
        const val NO_TIMER = Long.MAX_VALUE
    }

    class Delay(val quietMs: Long, val limitMs: Long)
    class Delays(
        val notifications: Delay = Delay(1_000, 4_000),
        /** From an app that changes its notifications all the time. */
        val busyNotifications: Delay = Delay(60_000, 300_000),
        val others: Delay = Delay(30_000, 120_000),
        /** Grows fivefold each time. */
        val retryMs: Long = 15_000
    )

    private class Due(val at: Long, val limit: Long, val isQuick: Boolean)

    private val due = HashMap<DataKind, Due>()
    private val changed = Channel<Unit>(Channel.CONFLATED)
    private val failures = HashMap<DataKind, Int>()
    private var awake: AutoCloseable? = null
    /** Keeps the phone awake for what [next] returned last. */
    private var handedOver: AutoCloseable? = null
    private var reconnect = false
    private var closed = false

    @Synchronized
    override fun onChange(kind: DataKind, pace: PhoneChanges.Pace) {
        if (closed) return
        val isQuick = pace == PhoneChanges.Pace.AT_ONCE || pace == PhoneChanges.Pace.SOON
        val delay = when {
            pace == PhoneChanges.Pace.AT_ONCE -> Delay(0, 0)
            kind != DataKind.NOTIFICATIONS -> delays.others
            isQuick -> delays.notifications
            else -> delays.busyNotifications
        }
        val before = due[kind]
        if (before?.isQuick == true && !isQuick) return
        val now = now()
        val limit = minOf(before?.limit ?: Long.MAX_VALUE, now + delay.limitMs)
        due[kind] = Due(minOf(now + delay.quietMs, limit), limit, isQuick)
        if (awake == null && isQuick) awake = keepAwake(AWAKE_MS)
        changed.trySend(Unit)
    }

    /** What could not be read or was refused is tried again later and later. */
    @Synchronized
    fun afterSending(report: LinkReport) {
        failures.keys.retainAll(report.notSent)
        for (kind in report.notSent.filter { it !in due }) {
            val count = failures[kind] ?: 0
            var at = NO_TIMER
            if (count < RETRIES) {
                failures[kind] = count + 1
                var delayMs = delays.retryMs
                repeat(count) { delayMs *= 5 }
                at = now() + delayMs
            }
            due[kind] = Due(at, at, isQuick = false)
        }
    }

    @Synchronized
    override fun onReconnectNeeded() {
        reconnect = true
        changed.trySend(Unit)
    }

    /** Waits for the next changes. Null when the watch has to be connected again. The phone is awake until [taken]. */
    suspend fun next(): Set<DataKind>? {
        while (true) {
            val waitMs = synchronized(this) {
                if (reconnect) return null
                val wait = due.values.minOfOrNull { it.at }?.takeIf { it != NO_TIMER }?.minus(now())
                if (wait != null && wait <= 0) return take()
                wait
            }
            if (waitMs == null) changed.receive() else withTimeoutOrNull(waitMs) { changed.receive() }
        }
    }

    /** The earliest first. Takes waiting notifications along, as the phone is awake for them anyway. */
    private fun take(): Set<DataKind> {
        val now = now()
        val kinds = due.entries
            .filter { (kind, due) ->
                due.at <= now || kind == DataKind.NOTIFICATIONS && (due.isQuick || due.at == NO_TIMER)
            }
            .sortedBy { it.value.at }.mapTo(LinkedHashSet()) { it.key }
        due -= kinds
        handedOver?.close()
        handedOver = awake
        awake = null
        return kinds
    }

    /** The caller keeps the phone awake from now on. */
    @Synchronized
    fun taken() {
        handedOver?.close()
        handedOver = null
    }

    @Synchronized
    override fun close() {
        closed = true
        taken()
        awake?.close()
        awake = null
    }

    private fun now() = System.nanoTime() / 1_000_000
}
