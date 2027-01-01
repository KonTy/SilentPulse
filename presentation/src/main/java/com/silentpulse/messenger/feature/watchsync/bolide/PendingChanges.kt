package com.silentpulse.messenger.feature.watchsync.bolide

import com.silentpulse.messenger.feature.watchsync.source.DataKind
import com.silentpulse.messenger.feature.watchsync.source.PhoneChanges
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Collects changes until each kind has been quiet for a moment, but not for longer than its limit.
 * The phone is kept awake only for notifications and the user's choices; the rest can wait for it to wake up.
 */
internal class PendingChanges(
    private val delays: Delays = Delays(),
    private val keepAwake: (limitMs: Long) -> AutoCloseable
) : PhoneChanges.Listener, AutoCloseable {

    class Delay(val quietMs: Long, val limitMs: Long)
    class Delays(
        val notifications: Delay = Delay(1_000, 4_000),
        val others: Delay = Delay(30_000, 120_000)
    )

    /** What to send. The phone is awake until [awake] is closed. */
    class Batch(val kinds: Set<DataKind>, private val awake: AutoCloseable?) : AutoCloseable {
        override fun close() {
            awake?.close()
        }
    }

    private class Due(val at: Long, val limit: Long)

    private val due = HashMap<DataKind, Due>()
    private val changed = Channel<Unit>(Channel.CONFLATED)
    private var awake: AutoCloseable? = null
    private var reconnect = false
    private var closed = false

    @Synchronized
    override fun onChange(kind: DataKind, urgent: Boolean) {
        if (closed) return
        val delay = when {
            urgent -> Delay(0, 0)
            kind == DataKind.NOTIFICATIONS -> delays.notifications
            else -> delays.others
        }
        val now = now()
        val limit = minOf(due[kind]?.limit ?: Long.MAX_VALUE, now + delay.limitMs)
        due[kind] = Due(minOf(now + delay.quietMs, limit), limit)
        if (awake == null && (urgent || kind == DataKind.NOTIFICATIONS)) awake = keepAwake(AWAKE_MS)
        changed.trySend(Unit)
    }

    @Synchronized
    override fun onReconnectNeeded() {
        reconnect = true
        changed.trySend(Unit)
    }

    /** Waits for the next changes. Null when the watch has to be connected again. */
    suspend fun next(): Batch? {
        while (true) {
            val waitMs = synchronized(this) {
                if (reconnect) return null
                val wait = due.values.minOfOrNull { it.at }?.minus(now())
                if (wait != null && wait <= 0) return take()
                wait
            }
            if (waitMs == null) changed.receive() else withTimeoutOrNull(waitMs) { changed.receive() }
        }
    }

    /** Takes waiting notifications along, as the phone is awake for them anyway. */
    private fun take(): Batch {
        val now = now()
        val kinds = due.filter { (kind, due) -> due.at <= now || kind == DataKind.NOTIFICATIONS }.keys.toSet()
        due -= kinds
        return Batch(kinds, awake).also { awake = null }
    }

    @Synchronized
    override fun close() {
        closed = true
        awake?.close()
        awake = null
    }

    private fun now() = System.nanoTime() / 1_000_000

    private companion object {
        const val AWAKE_MS = 10_000L
    }
}
