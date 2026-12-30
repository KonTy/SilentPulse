package com.silentpulse.messenger.feature.assistant

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import com.silentpulse.messenger.feature.drivemode.SpeechLog as Log
import com.silentpulse.messenger.feature.drivemode.VoiceInteractor
import com.silentpulse.messenger.feature.drivemode.VoskPrivacy
import org.json.JSONArray
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.StorageService

/**
 * Listens for [wakeWord] on this device with a small Vosk model. See [WakeWordMatcher] for what counts as hearing it.
 *
 * Each listening session has its own thread, which owns the microphone and the native recognizer and always
 * releases both. All callbacks arrive on the main thread, and never from a session that has been stopped.
 */
class VoskWakeWordDetector(private val context: Context, private val wakeWord: String) {

    companion object {
        private const val TAG = "VoskWakeWord"
        private const val SAMPLE_RATE = 16000
        /** 200 ms of audio. */
        private const val CHUNK = 3200
        /** Audio ignored after the app stops speaking, so that it does not hear its own echo. */
        private const val ECHO_CHUNKS = 2
        private const val STOP_TIMEOUT_MS = 1_000L
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var model: Model? = null
    private var session: Session? = null
    private var destroyed = false

    /**
     * Unpack the Vosk model from assets (async I/O).  Call once from onCreate.
     * [onModelReady] fires when the model is loaded and ready to start.
     * [onModelError] fires if unpacking or loading fails.
     */
    fun init(onModelReady: () -> Unit, onModelError: () -> Unit) {
        try {
            VoskPrivacy.disableNativeLogging()
        } catch (_: LinkageError) {
            Log.e(TAG, "Vosk library unavailable")
            onModelError()
            return
        }
        StorageService.unpack(context, "model-en-us", "model",
            { loaded ->
                if (destroyed) loaded.close() else {
                    model = loaded
                    onModelReady()
                }
            },
            { _ ->
                Log.e(TAG, "Failed to load installed Vosk model")
                if (!destroyed) onModelError()
            }
        )
    }

    /** Starts listening, replacing any earlier session. Listening ends when the wake word is heard or on an error. */
    fun start(onDetected: () -> Unit, onError: () -> Unit) {
        val model = model ?: return onError()
        stop()
        session = Session(model, onDetected, onError).also { it.start() }
    }

    /** Stops listening and releases the microphone. */
    fun stop() {
        session?.cancel()
        session = null
    }

    fun destroy() {
        destroyed = true
        val last = session
        stop()
        val model = model
        this.model = null
        // The model must outlive the thread that is using it
        if (last?.isAlive == true) Thread {
            last.join()
            model?.close()
        }.start() else model?.close()
    }

    private inner class Session(
        private val model: Model,
        private val onDetected: () -> Unit,
        private val onError: () -> Unit
    ) : Thread("WakeWord") {
        @Volatile private var active = true

        fun cancel() {
            active = false
            join(STOP_TIMEOUT_MS)
        }

        override fun run() {
            val heard = try {
                listen()
            } catch (e: Exception) {
                Log.e(TAG, "Wake word listening failed: ${e.javaClass.simpleName}")
                null
            } catch (_: LinkageError) {
                Log.e(TAG, "Vosk library incompatible with this device")
                null
            }
            // The microphone is already released here, so command recognition can use it at once
            mainHandler.post {
                if (!active || session !== this) return@post
                active = false
                session = null
                if (heard == true) onDetected() else onError()
            }
        }

        /** Returns true when the wake word was heard, or false when cancelled. */
        @SuppressLint("MissingPermission") // The service starts only with the permission, and its loss is caught above
        private fun listen(): Boolean {
            val grammar = JSONArray(WakeWordMatcher.vocabulary(wakeWord)).toString()
            Recognizer(model, SAMPLE_RATE.toFloat(), grammar).use { recognizer ->
                recognizer.setWords(true)
                val size = maxOf(CHUNK * 4, AudioRecord.getMinBufferSize(
                    SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT))
                val microphone = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, size)
                try {
                    check(microphone.state == AudioRecord.STATE_INITIALIZED) { "Microphone unavailable" }
                    microphone.startRecording()
                    check(microphone.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "Microphone busy" }
                    Log.d(TAG, "Vosk wake word listening")
                    val audio = ShortArray(CHUNK)
                    var ignore = 0
                    while (active) {
                        val count = microphone.read(audio, 0, audio.size)
                        check(count >= 0) { "Microphone lost" }
                        if (VoiceInteractor.isAnySpeaking) ignore = ECHO_CHUNKS + 1
                        if (ignore > 0) {
                            if (--ignore == 0) recognizer.reset()
                            continue
                        }
                        if (recognizer.acceptWaveForm(audio, count) && isWakeWord(recognizer.result)) {
                            Log.d("SP_WAKE", "[FIRE]")
                            return true
                        }
                    }
                    return false
                } finally {
                    microphone.release()
                }
            }
        }

        private fun isWakeWord(result: String): Boolean {
            val words = JSONObject(result).optJSONArray("result") ?: return false
            return WakeWordMatcher.matches((0 until words.length()).map { index ->
                val word = words.getJSONObject(index)
                WakeWordMatcher.HeardWord(word.optString("word"), word.optDouble("conf", 0.0))
            }, wakeWord)
        }
    }
}
