package com.silentpulse.messenger.feature.drivemode

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*
import kotlin.coroutines.coroutineContext
import com.silentpulse.messenger.feature.drivemode.SpeechDiagnostics as Timber
import java.io.Closeable
import java.io.IOException

/** A speech model stored on this device. Used by one thread at a time. */
interface SpeechModel : Closeable {
    /** @param samples 16 kHz mono in the range -1 to 1 */
    suspend fun transcribe(samples: FloatArray): String
}

/**
 * Records until the user has finished speaking, and then lets a model on this device write it down.
 * Audio is never written to disk or sent anywhere.
 *
 * @param name starts the error codes, such as "whisper_model_load_failed". See [SpeechFailure].
 * @param open loads the model, which can take seconds. It is kept until [shutdown].
 */
class LocalModelSttEngine(
    private val context: Context,
    private val name: String,
    private val open: () -> SpeechModel
) : SttEngine {

    companion object {
        private const val CHUNK_SAMPLES = MicrophoneInput.SAMPLE_RATE / 1000 * SpeechEndpointer.CHUNK_MS
        private const val MAX_RECORD_SECONDS = 30
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var recordingJob: Job? = null
    /** Changes on every start and stop. Only used on the main thread. */
    private var session = 0

    // Model is loaded once and reused across calls (loading can take 1-3 s for large models)
    @Volatile private var model: SpeechModel? = null
    private val modelLock = Any()
    private var closed = false

    init {
        // Pre-load model on background thread immediately so it's ready when the user speaks
        scope.launch(Dispatchers.IO) {
            loadModelIfNeeded()
        }
    }

    override fun startListening(onResult: (String) -> Unit, onError: (String) -> Unit) {
        if (!hasRecordPermission()) {
            onError("permission_denied")
            return
        }

        stopListening()
        val current = session
        fun <T> deliver(callback: (T) -> Unit): (T) -> Unit = { value ->
            mainHandler.post { if (current == session) callback(value) }
        }
        recordingJob = scope.launch {
            recordAndTranscribe(deliver(onResult), deliver(onError))
        }
    }

    override fun stopListening() {
        session++
        recordingJob?.cancel()
        recordingJob = null
    }

    override fun shutdown() {
        stopListening()
        scope.cancel()
        // The model may still be loading, which takes seconds
        Thread {
            synchronized(modelLock) {
                closed = true
                model?.close()
                model = null
            }
        }.start()
    }

    // ── Private ───────────────────────────────────────────────────────────────

    /**
     * Thread-safe model loader with double-checked locking.
     * The model is loaded once and cached for the lifetime of this engine.
     * Blocks the calling thread during the first load.
     */
    private fun loadModelIfNeeded(): SpeechModel? {
        // Fast path — already loaded
        model?.let { return it }
        // Slow path — synchronize to prevent two threads loading simultaneously
        synchronized(modelLock) {
            // Double-check inside lock
            model?.let { return it }
            if (closed) return null
            return try {
                Timber.d("LocalSTT: loading local model")
                val ctx = open()
                Timber.d("LocalSTT: model loaded")
                model = ctx
                ctx
            } catch (e: Throwable) {
                Timber.e("LocalSTT: failed to load model")
                null
            }
        }
    }

    private suspend fun recordAndTranscribe(
        onResult: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        // ── 1. Pre-load model BEFORE recording ──────────────────────────────
        // This ensures the model is warm when we need it and prevents the
        // race where recording finishes before the model is loaded.
        val ctx = withContext(Dispatchers.IO) { loadModelIfNeeded() }
        if (ctx == null) {
            onError("${name}_model_load_failed")
            return
        }

        playListeningTone()
        val recording = try {
            record()
        } catch (e: IOException) {
            Timber.e("LocalSTT: microphone unavailable")
            onError("audio_error")
            return
        }
        coroutineContext.ensureActive()
        if (recording.error != null) {
            Timber.d("LocalSTT: nothing to transcribe; code=${recording.error}")
            onError(recording.error)
            return
        }

        val samples = FloatArray(recording.speech.size) { recording.speech[it] / 32768f }
        Timber.d("LocalSTT: transcribing ${samples.size} samples")
        val text = try {
            ctx.transcribe(samples)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Timber.e("LocalSTT: transcription failed")
            onError("${name}_error")
            return
        }

        Timber.d("LocalSTT: transcription complete")

        if (text.isBlank()) {
            onError("no_match")
        } else {
            onResult(text)
        }
    }

    private class Recording(val speech: ShortArray, val error: String?)

    /** Records until the user has finished speaking. */
    private suspend fun record(): Recording = MicrophoneInput.open().use { microphone ->
        val audio = UtteranceAudio(MicrophoneInput.SAMPLE_RATE * MAX_RECORD_SECONDS)
        val chunk = ShortArray(CHUNK_SAMPLES)
        val endpointer = SpeechEndpointer()
        var loudest = 0f
        for (index in 0 until MAX_RECORD_SECONDS * 1000 / SpeechEndpointer.CHUNK_MS) {
            coroutineContext.ensureActive()
            val count = microphone.read(chunk)
            audio.append(chunk, count)
            val loudness = SpeechEndpointer.loudness(chunk, count)
            loudest = maxOf(loudest, loudness)
            val state = endpointer.add(loudness)
            if (state == SpeechEndpointer.State.ENDED || state == SpeechEndpointer.State.NOTHING_HEARD) break
        }
        when (endpointer.state) {
            SpeechEndpointer.State.SPEAKING, SpeechEndpointer.State.ENDED ->
                Recording(audio.toArray(from = endpointer.firstChunk * CHUNK_SAMPLES), null)
            // Android gives a background app pure silence instead of an error
            else -> Recording(ShortArray(0), if (loudest == 0f) "mic_silenced" else "no_match")
        }
    }

    /** A short beep, so the user knows when to speak. */
    private suspend fun playListeningTone() {
        try {
            val tone = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 80)
            try {
                tone.startTone(ToneGenerator.TONE_PROP_BEEP, 150)
                delay(200)
            } finally {
                tone.release()
            }
        } catch (e: RuntimeException) {
            if (e is CancellationException) throw e
            Timber.w("LocalSTT: beep failed (non-fatal)")
        }
    }

    private fun hasRecordPermission() =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
}
