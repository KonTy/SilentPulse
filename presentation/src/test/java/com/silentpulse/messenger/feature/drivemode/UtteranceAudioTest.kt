package com.silentpulse.messenger.feature.drivemode

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class UtteranceAudioTest {
    private fun samples(range: IntRange) = ShortArray(range.count()) { (range.first + it).toShort() }

    @Test
    fun `keeps everything until full, then the newest`() {
        for (capacity in listOf(5, 20_000, 50_000)) {
            val audio = UtteranceAudio(capacity)
            var next = 0
            while (next < 30_000) {
                audio.append(samples(next until next + 7), 7)
                next += 7
            }
            val kept = minOf(capacity, next)
            assertEquals(kept, audio.size)
            assertArrayEquals(samples(next - kept until next), audio.toArray())
        }
    }

    @Test
    fun `uses only the filled part of a buffer and can start later or again`() {
        val audio = UtteranceAudio(10)
        audio.append(samples(0..9), 4)
        assertArrayEquals(samples(2..3), audio.toArray(from = 2))
        audio.clear()
        audio.append(samples(5..6), 2)
        assertArrayEquals(samples(5..6), audio.toArray())
    }
}
