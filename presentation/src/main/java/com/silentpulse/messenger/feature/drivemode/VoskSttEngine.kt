package com.silentpulse.messenger.feature.drivemode

import com.silentpulse.messenger.feature.drivemode.SpeechDiagnostics as Timber
import org.json.JSONObject
import org.vosk.Model
import java.io.File

/**
 * Fully air-gapped STT engine using Vosk (https://alphacephei.com/vosk/).
 *
 * Vosk runs entirely on-device with no network calls at all —
 * it doesn't even attempt to connect, unlike Android's SpeechRecognizer.
 * Perfect for voice-command recognition (fast, lightweight models).
 *
 * Model: vosk-model-small-en-us-0.15 (~40 MB) at [modelPath].
 * Expected latency: <1 second for short commands.
 */
class VoskSttEngine(private val modelPath: String) : SttEngine {
    private class ModelLoadException(cause: Throwable) : Exception(cause)

    /** Only touched by a listening session, or once the last one has finished. */
    @Volatile private var model: Model? = null
    private var listener: VoskListener<String>? = null

    override fun startListening(onResult: (String) -> Unit, onError: (String) -> Unit) {
        if (modelPath.isBlank()) return onError("vosk_no_model_path")
        if (!File(modelPath).isDirectory) return onError("vosk_model_not_found")
        stopListening()
        val previous = listener
        listener = VoskListener(
            model = {
                previous?.join()
                model ?: loadModel().also { model = it }
            },
            timeoutMs = TIMEOUT_MS,
            interpret = { json, _ -> JSONObject(json).optString("text").trim() },
            onEnd = { outcome ->
                when (outcome) {
                    is VoskListener.Outcome.Heard ->
                        if (outcome.result.isEmpty()) onError("no_match") else onResult(outcome.result)
                    is VoskListener.Outcome.TimedOut -> onError("speech_timeout")
                    is VoskListener.Outcome.Failed -> {
                        Timber.e("VoskSTT: listening failed")
                        onError(if (outcome.cause is ModelLoadException) "vosk_model_load_failed" else "vosk_error")
                    }
                }
            }
        ).also { it.start() }
    }

    override fun stopListening() {
        listener?.cancel()
    }

    override fun shutdown() {
        stopListening()
        val close = {
            model?.close()
            model = null
        }
        listener?.whenFinished(close) ?: close()
        listener = null
    }

    private fun loadModel(): Model = try {
        VoskPrivacy.disableNativeLogging()
        Model(modelPath)
    } catch (e: Exception) {
        throw ModelLoadException(e)
    } catch (e: LinkageError) {
        throw ModelLoadException(e)
    }

    private companion object {
        const val TIMEOUT_MS = 30_000L
    }
}
