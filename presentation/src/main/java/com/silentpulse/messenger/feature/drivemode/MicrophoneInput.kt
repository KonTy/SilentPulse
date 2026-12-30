package com.silentpulse.messenger.feature.drivemode

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder.AudioSource
import android.media.audiofx.AcousticEchoCanceler
import java.io.Closeable
import java.io.IOException

/**
 * The microphone as a stream of 16 kHz mono samples, the format every speech engine here needs.
 *
 * Any problem, including another app taking the microphone away, is reported as an [IOException].
 */
class MicrophoneInput private constructor(
    private val recorder: AudioRecord,
    private val echoCanceler: AcousticEchoCanceler?
) : Closeable {

    /** Fills [buffer] as far as possible and returns the number of samples read. Waits for audio if needed. */
    fun read(buffer: ShortArray): Int {
        val count = recorder.read(buffer, 0, buffer.size)
        if (count < 0) throw IOException("Microphone lost: $count")
        return count
    }

    override fun close() {
        echoCanceler?.release()
        recorder.release()
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        private const val BUFFER_BYTES = SAMPLE_RATE * 2

        @SuppressLint("MissingPermission") // A missing or withdrawn permission is reported like any other failure
        /** @param withoutEcho removes what the phone itself is playing, as in a phone call */
        fun open(withoutEcho: Boolean = false): MicrophoneInput {
            var recorder: AudioRecord? = null
            try {
                val minimum = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                recorder = AudioRecord(if (withoutEcho) AudioSource.VOICE_COMMUNICATION else AudioSource.VOICE_RECOGNITION, SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minimum, BUFFER_BYTES))
                check(recorder.state == AudioRecord.STATE_INITIALIZED) { "Microphone unavailable" }
                recorder.startRecording()
                check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "Microphone busy" }
                val echoCanceler = if (withoutEcho && AcousticEchoCanceler.isAvailable()) {
                    AcousticEchoCanceler.create(recorder.audioSessionId)?.apply { enabled = true }
                } else null
                return MicrophoneInput(recorder, echoCanceler)
            } catch (e: RuntimeException) {
                recorder?.release()
                throw IOException("Cannot open the microphone", e)
            }
        }
    }
}
