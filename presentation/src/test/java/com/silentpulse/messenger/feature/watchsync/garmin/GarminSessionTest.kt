package com.silentpulse.messenger.feature.watchsync.garmin

import com.silentpulse.messenger.feature.watchsync.MemoryPreferences
import com.silentpulse.messenger.feature.watchsync.WatchSyncPreferences
import kotlinx.coroutines.runBlocking
import okio.ByteString.Companion.decodeHex
import org.junit.Assert.*
import org.junit.Test

/** The fixed messages come from microcore-garmin-companion/receiver/protocol.py, key 00 to 1f. */
class GarminSessionTest {
    private val key = ByteArray(32) { it.toByte() }
    private val delivered = WatchSyncPreferences(MemoryPreferences())
    private val hello = GarminItem(16, "hello ✓".toByteArray())
    private var items = listOf(hello)
    private var reads = 0
    private val session = GarminSession(key, delivered, now = { 1_798_796_672_927 }) { reads++; items }

    /** Session 0x1234 with an unknown record, record 9 and record 12. */
    private val message = ("4d430100341210006465666768696a6b6c6d6e6f7071727328d2e6469f053d7b362f0bc8b66e9958" +
        "402fb88c1d22595011f50918d33fafb1").decodeHex().toByteArray()
    private val sealedHello = ("4d43021000001000891409e420cdc81ca567fba5bb22ab2a73894e34b559f24df03e1bf927209e39" +
        "b71c283b5685c43665029da32c56a376").decodeHex().toByteArray()
    private val receipt = "ffff58e783118ffb69dd916d68ee".decodeHex().toByteArray()

    private fun write(vararg frames: ByteArray) = runBlocking { frames.forEach { session.write(it) } }

    private fun frames(message: ByteArray) = message.toList().chunked(18).mapIndexed { index, part ->
        littleEndian(index.toLong(), 2) + part.toByteArray()
    }.toTypedArray()

    private fun fetch(offset: Int) = byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + littleEndian(offset.toLong(), 2)

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }

    private fun refused(vararg frames: ByteArray) {
        assertThrows(GarminProtocolException::class.java) { write(*frames) }
    }

    @Test
    fun `an item is offered, fetched and confirmed`() {
        write(*frames(message))
        assertEquals("3412008075376b58e78311aa49dbfa327aa742", hex(session.reply))
        assertNull(session.nextPart())
        assertFalse(session.isComplete)

        write(fetch(0))
        val parts = generateSequence { session.nextPart() }.toList()
        assertTrue(parts.all { it.size <= 20 })
        assertArrayEquals(sealedHello, parts.flatMap { it.drop(2) }.toByteArray())
        assertEquals(18, parts[1].u16(0))

        write(receipt)
        assertEquals("3412008075376b6649f174b221d496", hex(session.reply))
        assertTrue(session.isComplete)
        assertTrue(delivered.isDelivered(hello.name))
        assertEquals(1, reads)
    }

    @Test
    fun `a transfer goes on where it stopped`() {
        write(*frames(message), fetch(36))
        val part = session.nextPart()!!
        assertEquals(36, part.u16(0))
        assertArrayEquals(sealedHello.copyOfRange(36, 54), part.copyOfRange(2, part.size))
    }

    @Test
    fun `record 9 offers delivered items again`() {
        delivered.markDelivered(hello.name)
        write(*frames(message))
        assertFalse(session.isComplete)
    }

    @Test
    fun `a new message drops an unfinished transfer`() {
        write(*frames(message), fetch(0))
        session.nextPart()
        write(frames(message).first())
        assertEquals(0, session.reply.size)
        assertNull(session.nextPart())
        refused(fetch(0))
    }

    @Test
    fun `nothing readable completes at once and keeps what was delivered`() {
        items = emptyList()
        write(*frames(message))
        assertTrue(session.isComplete)
        assertEquals(15, session.reply.size)
    }

    @Test
    fun `damaged, foreign and misplaced requests are refused`() {
        refused(byteArrayOf(0, 0))
        refused(fetch(0))
        refused(receipt)
        refused(frames(message)[1])
        refused(*frames(message.copyOf().also { it[30] = 0 }))
        write(*frames(message))
        refused(fetch(sealedHello.size))
        refused(receipt.copyOf().also { it[13] = 0 })
        assertFalse(delivered.isDelivered(hello.name))
        val other = GarminSession(ByteArray(32), delivered) { items }
        assertThrows(GarminProtocolException::class.java) {
            runBlocking { frames(message).forEach { other.write(it) } }
        }
    }
}
