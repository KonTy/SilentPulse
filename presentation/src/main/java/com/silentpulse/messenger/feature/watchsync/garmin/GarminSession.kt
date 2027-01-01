package com.silentpulse.messenger.feature.watchsync.garmin

/** Remembers, by name, which items the watch holds. */
interface DeliveredItems {
    fun isDelivered(name: String): Boolean
    fun markDelivered(name: String)
    fun forgetDelivered()
}

/**
 * What the phone answers to the Garmin app's requests, without the Bluetooth.
 * [items] reads the phone's data; it is asked once per message.
 */
internal class GarminSession(
    key: ByteArray,
    private val delivered: DeliveredItems,
    private val now: () -> Long = System::currentTimeMillis,
    private val items: suspend () -> List<GarminItem>
) {
    private companion object {
        const val PART = 18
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

    /** True once the watch sent its message and holds everything. */
    val isComplete get() = reply.isNotEmpty() && item == null

    /** Throws [GarminProtocolException] when the watch has to be refused. */
    suspend fun write(frame: ByteArray) {
        if (frame.size < 3) throw GarminProtocolException("frame too short")
        when (frame.u16(0)) {
            GarminProtocol.FETCH -> fetch(frame)
            GarminProtocol.DELIVERED -> confirm(frame)
            else -> {
                if (frame.u16(0) == 0) startOver()
                protocol.add(frame)?.let { message ->
                    if (message.holdsNothing) delivered.forgetDelivered()
                    session = message.session
                    offered = items()
                    offerNext()
                }
            }
        }
    }

    /** The next piece of the item being fetched: offset, then up to 18 bytes. Null when all is sent. */
    fun nextPart(): ByteArray? {
        if (sent >= sealed.size) return null
        val end = minOf(sent + PART, sealed.size)
        return (littleEndian(sent.toLong(), 2) + sealed.copyOfRange(sent, end)).also { sent = end }
    }

    private fun startOver() {
        reply = ByteArray(0)
        item = null
        sealed = ByteArray(0)
        sent = 0
    }

    private fun offerNext() {
        item = offered.firstOrNull { !delivered.isDelivered(it.name) }
        sealed = item?.let(protocol::seal) ?: ByteArray(0)
        sent = sealed.size
        reply = protocol.reply(session, item, now())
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
