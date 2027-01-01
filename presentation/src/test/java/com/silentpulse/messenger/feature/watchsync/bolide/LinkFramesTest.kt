package com.silentpulse.messenger.feature.watchsync.bolide

import org.junit.Assert.*
import org.junit.Test

class LinkFramesTest {
    private val joiner = LinkFrames.Joiner()

    @Test
    fun `messages of every length survive`() {
        for (size in listOf(0, 1, 18, 19, 20, 38, 39, 1000, LinkFrames.MAX_MESSAGE)) {
            val message = ByteArray(size) { it.toByte() }
            val frames = LinkFrames.split(message, 20)
            assertTrue(frames.all { it.size <= 20 })
            val joined = frames.mapNotNull(joiner::add)
            assertArrayEquals(message, joined.single())
        }
    }

    @Test
    fun `the first byte tells the place`() {
        assertEquals(listOf<Byte>(0), LinkFrames.split(ByteArray(19), 20).map { it[0] })
        assertEquals(listOf<Byte>(1, 3), LinkFrames.split(ByteArray(20), 20).map { it[0] })
        assertEquals(listOf<Byte>(1, 2, 3), LinkFrames.split(ByteArray(39), 20).map { it[0] })
    }

    @Test
    fun `a new message replaces a broken one and stray frames are ignored`() {
        assertNull(joiner.add(byteArrayOf(3, 7)))
        assertNull(joiner.add(byteArrayOf(1, 7)))
        assertNull(joiner.add(byteArrayOf()))
        assertArrayEquals(byteArrayOf(8), joiner.add(byteArrayOf(0, 8)))
        assertNull(joiner.add(byteArrayOf(2, 7)))
        assertNull(joiner.add(byteArrayOf(9, 7)))
    }

    @Test
    fun `a message beyond the limit is dropped as a whole`() {
        joiner.add(byteArrayOf(1) + ByteArray(40_000))
        assertNull(joiner.add(byteArrayOf(2) + ByteArray(40_000)))
        assertNull(joiner.add(byteArrayOf(3, 1)))
    }
}
