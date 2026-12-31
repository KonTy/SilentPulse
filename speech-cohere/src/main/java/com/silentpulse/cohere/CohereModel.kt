package com.silentpulse.cohere

import android.os.Build
import java.io.Closeable
import java.io.File
import java.io.IOException

/**
 * A Cohere Transcribe model in GGUF format that turns speech into text on this device.
 *
 * Not thread-safe. Opening is quick, because Android reads the file into memory only as it is needed.
 *
 * @throws IOException if [file] is no such model
 */
class CohereModel(file: File) : Closeable {
    private var handle: Long

    init {
        if (!isSupported) throw IOException("This device cannot run Cohere models")
        handle = CohereNative.open(file.absolutePath, THREADS)
        if (handle == 0L) throw IOException("Not a Cohere model")
    }

    /** @param samples 16 kHz mono in the range -1 to 1, at most about half a minute */
    fun transcribe(samples: FloatArray, language: String = "en"): String {
        check(handle != 0L) { "Closed" }
        val text = CohereNative.transcribe(handle, samples, language) ?: throw IOException("Transcription failed")
        return String(text, Charsets.UTF_8).trim()
    }

    override fun close() {
        if (handle != 0L) CohereNative.close(handle)
        handle = 0
    }

    companion object {
        /** More threads were not faster, since they end up on slower cores. */
        private const val THREADS = 4

        /** Needs a 64-bit processor from about 2018 or later, and Android 9. */
        val isSupported: Boolean by lazy {
            Build.VERSION.SDK_INT >= 28 && try {
                CohereNative.isSupported()
            } catch (_: LinkageError) {
                false
            }
        }
    }
}

internal object CohereNative {
    init {
        System.loadLibrary("cohere_silentpulse")
    }

    external fun isSupported(): Boolean
    external fun open(path: String, threads: Int): Long
    external fun transcribe(handle: Long, samples: FloatArray, language: String): ByteArray?
    external fun close(handle: Long)
}
