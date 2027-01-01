package com.silentpulse.messenger.feature.watchsync.garmin

import org.junit.Assert.*
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Bluetooth without the air. [answers] false leaves the start to the test. */
internal class FakeRadio(private val answers: Boolean = true) : GarminRadio {
    lateinit var listener: GarminRadio.Listener
    val opened = LinkedBlockingQueue<Unit>()
    val parts = LinkedBlockingQueue<Pair<String, ByteArray>>()
    val disconnected = LinkedBlockingQueue<String>()
    @Volatile var acceptsParts = true
    @Volatile var closed = false
    @Volatile var advertised = 0
    @Volatile var blocked = false
    private val requests = AtomicInteger()
    private val responses = ConcurrentHashMap<Int, LinkedBlockingQueue<Optional<ByteArray>>>()
    private val gate = CountDownLatch(1)
    @Volatile private var blocks = false

    fun started() = assertNotNull(opened.poll(5, TimeUnit.SECONDS))
    fun nextRequest() = requests.incrementAndGet().also { responses[it] = LinkedBlockingQueue() }
    fun isAnswered(request: Int) = responses.getValue(request).isNotEmpty()

    /** Null when the request was refused. */
    fun answer(request: Int): ByteArray? =
        checkNotNull(responses.getValue(request).poll(5, TimeUnit.SECONDS)) { "no answer" }.orElse(null)

    fun part(peer: String): ByteArray {
        val (receiver, part) = checkNotNull(parts.poll(5, TimeUnit.SECONDS)) { "no notification" }
        assertEquals(peer, receiver)
        return part
    }

    fun blockNextAnswer() {
        blocks = true
    }

    fun unblock() = gate.countDown()

    override fun open(listener: GarminRadio.Listener): Boolean {
        this.listener = listener
        opened.put(Unit)
        if (answers) listener.onServiceAdded(true)
        return true
    }

    override fun advertise() {
        advertised++
        if (answers) listener.onAdvertising(true)
    }

    override fun respond(peer: String, requestId: Int, value: ByteArray?, offset: Int) {
        if (blocks) {
            blocks = false
            blocked = true
            gate.await()
        }
        responses.getValue(requestId).put(Optional.ofNullable(value))
    }

    override fun notify(peer: String, part: ByteArray): Boolean {
        if (acceptsParts) parts.put(peer to part)
        return acceptsParts
    }

    override fun disconnect(peer: String) = disconnected.put(peer)

    override fun close() {
        closed = true
    }
}
