package com.silentpulse.messenger.feature.drivemode

import com.silentpulse.messenger.feature.drivemode.SpeechEndpointer.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechEndpointerTest {
    private val endpointer = SpeechEndpointer()

    /** Speech alternates between loud and softer moments, on top of [background]. */
    private fun speak(chunks: Int, level: Float, background: Float) =
        repeat(chunks) { endpointer.add(background + if (it % 5 == 4) level / 6 else level) }

    private fun pause(chunks: Int, background: Float) = repeat(chunks) { endpointer.add(background) }

    @Test
    fun `waits for a slow start and ends after the speech`() {
        pause(50, 0.001f)
        assertEquals(State.WAITING, endpointer.state)
        speak(20, 0.1f, 0.001f)
        assertEquals(State.SPEAKING, endpointer.state)
        assertEquals(47, endpointer.firstChunk)
        pause(14, 0.001f)
        assertEquals(State.SPEAKING, endpointer.state)
        pause(1, 0.001f)
        assertEquals(State.ENDED, endpointer.state)
    }

    @Test
    fun `a short pause for thought does not end the recording`() {
        speak(10, 0.1f, 0.001f)
        pause(10, 0.001f)
        speak(10, 0.1f, 0.001f)
        assertEquals(State.SPEAKING, endpointer.state)
    }

    @Test
    fun `road noise neither counts as speech nor keeps the recording going`() {
        pause(20, 0.03f)
        assertEquals(State.WAITING, endpointer.state)
        speak(20, 0.2f, 0.03f)
        pause(15, 0.03f)
        assertEquals(State.ENDED, endpointer.state)
    }

    @Test
    fun `hears a quiet voice in a quiet room`() {
        pause(5, 0.0005f)
        speak(10, 0.008f, 0.0005f)
        assertEquals(State.SPEAKING, endpointer.state)
    }

    @Test
    fun `hears someone who speaks from a meter away`() {
        pause(5, 0.0001f)
        speak(10, 0.0025f, 0.0001f)
        assertEquals(State.SPEAKING, endpointer.state)
    }

    @Test
    fun `gives up when nobody speaks`() {
        pause(80, 0.002f)
        assertEquals(State.NOTHING_HEARD, endpointer.state)
    }

    @Test
    fun `loudness ranges from silence to full scale`() {
        assertEquals(0f, SpeechEndpointer.loudness(ShortArray(10), 10), 0f)
        assertEquals(0f, SpeechEndpointer.loudness(ShortArray(0), 0), 0f)
        assertTrue(SpeechEndpointer.loudness(ShortArray(10) { Short.MIN_VALUE }, 10) == 1f)
    }

    @Test
    fun `a microphone that starts silently does not make road noise count as endless speech`() {
        pause(2, 0f)
        pause(20, 0.03f)
        assertEquals(State.WAITING, endpointer.state)

        val almostSilent = SpeechEndpointer()
        almostSilent.add(0.0001f)
        repeat(60) { almostSilent.add(0.03f) }
        assertEquals(State.ENDED, almostSilent.state)
    }
}
