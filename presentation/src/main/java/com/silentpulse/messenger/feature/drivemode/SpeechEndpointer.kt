package com.silentpulse.messenger.feature.drivemode

import kotlin.math.sqrt

/**
 * Finds where speech starts and ends, given the loudness of each [CHUNK_MS] of audio.
 *
 * Loudness is judged against the background, so that road noise is not mistaken for endless speech and a quiet
 * voice in a quiet room is still heard. Silence before the first word does not end the recording.
 */
class SpeechEndpointer {
    enum class State { WAITING, SPEAKING, ENDED, NOTHING_HEARD }

    var state = State.WAITING
        private set
    /** Index of the first chunk to keep, a little before the first word. */
    var firstChunk = 0
        private set
    private var chunks = 0
    private var loud = 0
    private var quiet = 0
    private var background = Float.MAX_VALUE

    fun add(loudness: Float): State {
        chunks++
        background = minOf(background * BACKGROUND_RISE, loudness)
        val speech = loudness > maxOf(MIN_SPEECH, background * SPEECH_RATIO)
        if (speech) {
            loud++
            quiet = 0
        } else {
            quiet++
            loud = 0
        }
        if (state == State.WAITING) {
            if (loud >= START_CHUNKS) {
                state = State.SPEAKING
                firstChunk = maxOf(0, chunks - loud - LEAD_CHUNKS)
            } else if (chunks >= MAX_WAIT_CHUNKS) state = State.NOTHING_HEARD
        } else if (state == State.SPEAKING && quiet >= END_CHUNKS) state = State.ENDED
        return state
    }

    companion object {
        const val CHUNK_MS = 100
        private const val MIN_SPEECH = 0.006f
        private const val SPEECH_RATIO = 2.5f
        /** Lets the background estimate recover from one unusually quiet moment. */
        private const val BACKGROUND_RISE = 1.01f
        private const val START_CHUNKS = 2
        private const val END_CHUNKS = 15
        private const val LEAD_CHUNKS = 3
        private const val MAX_WAIT_CHUNKS = 80

        /** From 0 for silence to 1 for the loudest possible sound. */
        fun loudness(samples: ShortArray, count: Int): Float {
            if (count == 0) return 0f
            var sum = 0.0
            for (index in 0 until count) sum += samples[index].toDouble() * samples[index]
            return (sqrt(sum / count) / 32768).toFloat()
        }
    }
}
