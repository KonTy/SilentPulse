package com.silentpulse.messenger.feature.drivemode

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import com.silentpulse.messenger.feature.drivemode.SpeechDiagnostics as Timber
import java.io.Closeable
import java.util.concurrent.Executors

/**
 * JNI bindings for whisper.cpp.
 *
 * The native library exports symbols like:
 *   Java_com_silentpulse_messenger_feature_drivemode_WhisperLib_00024Companion_initContext
 *
 * In Kotlin this corresponds to external functions declared in a companion object
 * WITHOUT @JvmStatic — so JNI dispatches through the Companion class.
 */
class WhisperLib {
    companion object {
        init {
            System.loadLibrary("whisper_silentpulse")
        }

        external fun initContext(modelPath: String): Long
        external fun freeContext(ctxPtr: Long)
        external fun fullTranscribe(
            ctxPtr: Long,
            audioData: FloatArray,
            language: String?,
            translate: Boolean
        )
        external fun getTextSegmentCount(ctxPtr: Long): Int
        external fun getTextSegment(ctxPtr: Long, index: Int): String
        external fun getDetectedLanguage(ctxPtr: Long): String
        external fun getSystemInfo(): String
    }
}

/**
 * Kotlin wrapper around the whisper.cpp JNI bridge.
 *
 * Thread safety: whisper inference is single-threaded by design. All
 * [transcribe] calls are serialised on a dedicated single-thread dispatcher.
 *
 * @param modelPath  Absolute path to a GGML Whisper model file (.bin).
 *                   Models available at https://huggingface.co/ggerganov/whisper.cpp
 *                   Recommended: ggml-base.bin (141 MB)  → fast, multilingual
 *                                ggml-small.bin (466 MB) → better accuracy
 *                                ggml-medium.bin (1.5 GB)→ best accuracy
 */
class WhisperContext(private val modelPath: String) : Closeable {

    private val nativePtr: Long = WhisperLib.initContext(modelPath).also {
        require(it != 0L) {
            "Failed to load Whisper model from: $modelPath\n" +
            "Make sure the file exists and is a valid GGML model. " +
            "Download models from https://huggingface.co/ggerganov/whisper.cpp"
        }
    }

    // Single-threaded dispatcher — whisper.cpp is not thread-safe
    private val inferenceDispatcher =
        Executors.newSingleThreadExecutor().asCoroutineDispatcher()

    /**
     * Transcribe raw 16 kHz mono PCM samples.
     *
     * @param samples    Float array of PCM data in range [-1.0, 1.0]
     * @param language   BCP-47 language code (e.g. "en", "fr") or null for
     *                   automatic language detection.
     * @param translate  If true, result is always in English regardless of source.
     * @return           Transcribed text, trimmed. Empty string if no speech.
     */
    suspend fun transcribe(
        samples: FloatArray,
        language: String? = null,
        translate: Boolean = false
    ): String = withContext(inferenceDispatcher) {
        Timber.d("Whisper: transcribing ${samples.size} samples")
        WhisperLib.fullTranscribe(nativePtr, samples, language, translate)
        val count = WhisperLib.getTextSegmentCount(nativePtr)
        buildString {
            for (i in 0 until count) {
                val seg = WhisperLib.getTextSegment(nativePtr, i)
                if (seg.isNotBlank()) append(seg.trim()).append(' ')
            }
        }.trim()
    }

    /** Returns the language detected in the last [transcribe] call (e.g. "en"). */
    val detectedLanguage: String
        get() = WhisperLib.getDetectedLanguage(nativePtr)

    /** Hardware/SIMD capabilities reported by ggml. */
    val systemInfo: String
        get() = WhisperLib.getSystemInfo()

    /** The model is freed only after a transcription that is still running. */
    override fun close() {
        inferenceDispatcher.executor.execute { WhisperLib.freeContext(nativePtr) }
        inferenceDispatcher.close()
    }

    companion object {
        /** Convert 16-bit PCM short samples to float in [-1, 1]. */
        fun shortsToFloats(shorts: ShortArray): FloatArray =
            FloatArray(shorts.size) { i -> shorts[i] / 32768.0f }
    }
}
