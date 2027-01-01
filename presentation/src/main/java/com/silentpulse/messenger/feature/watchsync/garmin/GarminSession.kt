package com.silentpulse.messenger.feature.watchsync.garmin

/** Remembers, by name, which items the watch holds. */
interface DeliveredItems {
    fun isDelivered(name: String): Boolean
    fun markDelivered(name: String)
    fun forgetDelivered()
}

/**
 * What the phone answers to one connected Garmin app, without the Bluetooth.
 * After each message it waits for [offer] before it has a [reply].
 */
internal class GarminSession(
    key: ByteArray,
    private val delivered: DeliveredItems,
    private val now: () -> Long = System::currentTimeMillis
) {
    companion object {
        private const val PART = 18

        fun isFetch(frame: ByteArray) = frame.size >= 2 && frame.u16(0) == GarminProtocol.FETCH
        fun startsMessage(frame: ByteArray) = frame.size >= 2 && frame.u16(0) == 0
    }

    private val protocol = GarminProtocol(key)
    private var session = -1
    private var offered = emptyList<GarminItem>()
    private var item: GarminItem? = null
    private var sealed = ByteArray(0)
    private var sent = 0

    /** What the watch reads after each message and receipt; empty until there is an answer. */
    var reply = ByteArray(0)
        private set

    private var completed = false

    /** True once per message: the watch holds everything that was offered. */
    fun takeCompletion(): Boolean = completed.also { completed = false }

    /** True when a whole message arrived. Throws [GarminProtocolException] when the watch has to be refused. */
    fun write(frame: ByteArray): Boolean {
        if (frame.size < 3) throw GarminProtocolException("frame too short")
        when (frame.u16(0)) {
            GarminProtocol.FETCH -> fetch(frame)
            GarminProtocol.DELIVERED -> confirm(frame)
            else -> {
                if (startsMessage(frame)) startOver()
                val message = protocol.add(frame) ?: return false
                if (message.holdsNothing) delivered.forgetDelivered()
                session = message.session
                return true
            }
        }
        return false
    }

    fun offer(items: List<GarminItem>) {
        offered = items
        offerNext()
    }

    /** The next piece of the item being fetched: offset, then up to 18 bytes. Null when all is sent. */
    fun nextPart(): ByteArray? {
        if (sent >= sealed.size) return null
        return littleEndian(sent.toLong(), 2) + sealed.copyOfRange(sent, minOf(sent + PART, sealed.size))
    }

    /** After Android took the [nextPart]. */
    fun partAccepted() {
        sent = minOf(sent + PART, sealed.size)
    }

    private fun startOver() {
        reply = ByteArray(0)
        item = null
        sealed = ByteArray(0)
        sent = 0
        completed = false
    }

    private fun offerNext() {
        item = offered.firstOrNull { !delivered.isDelivered(it.name) }
        sealed = item?.let(protocol::seal) ?: ByteArray(0)
        sent = sealed.size
        reply = protocol.reply(session, item, now())
        completed = item == null
    }

    private fun fetch(frame: ByteArray) {
        if (frame.size != 4 || frame.u16(2) >= sealed.size) throw GarminProtocolException("nothing to fetch there")
        sent = frame.u16(2)
    }

    private fun confirm(frame: ByteArray) {
        val item = item ?: throw GarminProtocolException("nothing to confirm")
        if (protocol.delivered(session, frame)?.contentEquals(item.hash) != true) {
            throw GarminProtocolException("wrong receipt")
        }
        delivered.markDelivered(item.name)
        offerNext()
    }
}
