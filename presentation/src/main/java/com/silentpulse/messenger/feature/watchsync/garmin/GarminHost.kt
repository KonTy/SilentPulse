package com.silentpulse.messenger.feature.watchsync.garmin

import com.silentpulse.messenger.feature.watchsync.PrivacyGate
import com.silentpulse.messenger.feature.watchsync.source.DataKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import timber.log.Timber
import java.util.concurrent.atomic.AtomicInteger

/**
 * Serves the Garmin app from opening the radio until [run] is cancelled or the radio fails.
 * Everything happens in [run]'s coroutine, one event after another; the radio's callbacks only add
 * events, so those that come after the end are never looked at.
 */
internal class GarminHost(
    private val key: ByteArray,
    private val radio: GarminRadio,
    private val delivered: DeliveredItems,
    private val privacy: PrivacyGate.Access,
    private val limits: Limits = Limits(),
    private val readItems: suspend () -> GarminItems.Snapshot,
    private val onWaiting: () -> Unit,
    private val onSynced: (notSent: Set<DataKind>) -> Unit
) : GarminRadio.Listener {

    class Limits(val startMs: Long = 10_000, val sendMs: Long = 5_000, val requests: Int = 64)

    /** What belongs to one device for as long as it is connected. */
    private inner class Connection(val peer: String) {
        val session = GarminSession(key, delivered)
        var subscribed = false
        var reading: Job? = null
        /** Set while a notification is on its way. */
        var sending: Job? = null
        var waitingRead: Read? = null
        var notSent = emptySet<DataKind>()
        /** Of what is offered. */
        var permit: PrivacyGate.Permit? = null
        /** Told to disconnect, and refused everything until it has. */
        var dropped = false

        fun end() {
            reading?.cancel()
            reading = null // Its result may be waiting among the events already.
            sending?.cancel()
            sending = null
        }
    }

    private class Read(val requestId: Int, val offset: Int)
    private class RadioFailed(message: String) : Exception(message)

    // Never full: requests are counted, and there are few other events
    private val events = Channel<() -> Unit>(Channel.UNLIMITED)
    private val openRequests = AtomicInteger()
    private val connections = HashMap<String, Connection>()
    private lateinit var scope: CoroutineScope
    private var starting: Job? = null

    /** Returns only when the radio does not work. The radio is closed in every case. */
    suspend fun run() {
        val watching = privacy.observe(::dropAll)
        try {
            coroutineScope {
                scope = this
                starting = after(limits.startMs) { timer ->
                    if (starting === timer) throw RadioFailed("no answer to the start")
                }
                if (!radio.open(this@GarminHost)) throw RadioFailed("not available")
                for (event in events) event()
            }
        } catch (e: RadioFailed) {
            Timber.w("garmin host: ${e.message}")
        } catch (e: SecurityException) { // The permission was just taken away.
            Timber.w("garmin host: not allowed")
        } finally {
            watching.close()
            radio.close()
        }
    }

    /** What was read before may no longer be sent. The watches come back and get what may be. */
    private fun dropAll() = post { connections.values.filterNot { it.dropped }.forEach(::drop) }

    override fun onServiceAdded(ok: Boolean) = post {
        if (!ok) throw RadioFailed("service not added")
        radio.advertise()
    }

    override fun onAdvertising(ok: Boolean) = post {
        if (!ok) throw RadioFailed("no advertising")
        starting?.cancel()
        starting = null
        onWaiting()
    }

    override fun onConnectionChanged(peer: String) = post { forget(peer) }

    override fun onWrite(peer: String, requestId: Int?, frame: ByteArray?) = request(peer, requestId) { connection ->
        val accepted = frame != null && write(connection, frame)
        if (requestId != null) radio.respond(peer, requestId, if (accepted) ByteArray(0) else null)
        if (accepted && connection.sending == null) sendPart(connection)
    }

    override fun onRead(peer: String, requestId: Int, offset: Int) = request(peer, requestId) { connection ->
        val read = Read(requestId, offset)
        // An empty answer would make the watch send its message again
        if (connection.reading == null) answer(connection, read)
        else if (connection.waitingRead == null) connection.waitingRead = read
        else radio.respond(peer, requestId, null)
    }

    override fun onSubscribe(peer: String, requestId: Int?, on: Boolean) = request(peer, requestId) { connection ->
        connection.subscribed = on
        if (requestId != null) radio.respond(peer, requestId, ByteArray(0))
    }

    override fun onSent(peer: String, ok: Boolean) = post {
        val connection = connections[peer] ?: return@post
        val sending = connection.sending ?: return@post
        sending.cancel()
        connection.sending = null
        if (ok) sendPart(connection) else drop(connection)
    }

    /** False when the request has to be refused. */
    private fun write(connection: Connection, frame: ByteArray): Boolean {
        try {
            if (GarminSession.isFetch(frame) && !connection.subscribed) return false
            if (GarminSession.startsMessage(frame)) {
                connection.reading?.cancel()
                connection.reading = null
                connection.waitingRead?.let { radio.respond(connection.peer, it.requestId, null) }
                connection.waitingRead = null
            }
            if (connection.session.write(frame)) read(connection)
        } catch (e: GarminProtocolException) {
            Timber.w("garmin host: refused, ${e.message}")
            return false
        }
        reportIfDone(connection)
        return true
    }

    /** Away from the events, so that a slow phone holds up only this connection's answer. */
    private fun read(connection: Connection) {
        connection.reading = scope.launch {
            val permit = privacy.permit()
            val snapshot = readItems()
            val job = coroutineContext.job
            post {
                if (connection.reading !== job) return@post
                connection.reading = null
                connection.permit = permit
                connection.notSent = snapshot.notSent
                connection.session.offer(snapshot.items)
                connection.waitingRead?.let { answer(connection, it) }
                connection.waitingRead = null
                reportIfDone(connection)
            }
        }
    }

    private fun answer(connection: Connection, read: Read) {
        val reply = connection.session.reply
        val value = if (read.offset <= reply.size) reply.copyOfRange(read.offset, reply.size) else null
        val permit = connection.permit ?: return radio.respond(connection.peer, read.requestId, value, read.offset)
        if (permit.ifValid { radio.respond(connection.peer, read.requestId, value, read.offset) } == null) {
            radio.respond(connection.peer, read.requestId, null)
            drop(connection)
        }
    }

    private fun reportIfDone(connection: Connection) {
        if (!connection.dropped && connection.session.takeCompletion()) onSynced(connection.notSent)
    }

    /** One notification at a time; the next follows once this one is sent. */
    private fun sendPart(connection: Connection) {
        if (!connection.subscribed) return
        val part = connection.session.nextPart() ?: return
        val permit = connection.permit ?: return
        connection.sending = after(limits.sendMs) { timer ->
            if (connection.sending === timer) drop(connection)
        }
        val accepted = permit.ifValid { radio.notify(connection.peer, part) } == true
        if (accepted) connection.session.partAccepted() else drop(connection)
    }

    /**
     * After a notification that failed, the watch would wait in vain. Disconnected, it comes back and goes on
     * where it stopped; until then a late [onSent] finds nothing it could count for.
     */
    private fun drop(connection: Connection) {
        connection.end()
        connection.dropped = true
        radio.disconnect(connection.peer)
    }

    private fun forget(peer: String) {
        connections.remove(peer)?.end()
    }

    /** A cancelled timer may have added its event already, so [action] checks that it is still the one wanted. */
    private fun after(ms: Long, action: (timer: Job) -> Unit): Job = scope.launch {
        delay(ms)
        val timer = coroutineContext.job
        post { action(timer) }
    }

    /** Refuses at once when more requests wait than a watch ever sends, which can only be a broken device. */
    private fun request(peer: String, requestId: Int?, event: (Connection) -> Unit) {
        if (openRequests.incrementAndGet() > limits.requests) {
            openRequests.decrementAndGet()
            if (requestId != null) radio.respond(peer, requestId, null)
            return
        }
        post {
            openRequests.decrementAndGet()
            val connection = connections.getOrPut(peer) { Connection(peer) }
            if (!connection.dropped) event(connection)
            else if (requestId != null) radio.respond(peer, requestId, null)
        }
    }

    private fun post(event: () -> Unit) {
        events.trySend(event)
    }
}
