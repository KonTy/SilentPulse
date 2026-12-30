package com.silentpulse.messenger.feature.assistant

import android.content.Context
import com.silentpulse.messenger.feature.drivemode.MicrophoneInput
import com.silentpulse.messenger.feature.drivemode.OwnSpeech
import com.silentpulse.messenger.feature.drivemode.SpeechLog as Log
import com.silentpulse.messenger.feature.drivemode.UtteranceAudio
import com.silentpulse.messenger.feature.drivemode.VoiceInteractor
import com.silentpulse.messenger.feature.drivemode.VoskListener
import org.json.JSONArray
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer

/**
 * Listens for [wakeWord] on this device with a small Vosk model. See [WakeWordMatcher] for what counts as hearing it.
 *
 * All callbacks arrive on the main thread, and never from a session that has been stopped.
 */
class VoskWakeWordDetector(private val context: Context, private val wakeWord: String) {

    /**
     * @property command what was said straight after the wake word, or null if nothing was clearly understood
     * @property stop whether it was not the wake word but one of the [StopPhrases]
     */
    class Detection(val command: String?, val stop: Boolean = false)

    private var model: Model? = null
    private var listener: VoskListener<Detection>? = null
    private var destroyed = false

    /** Loads the model. Call once, before [start]. */
    fun init(onModelReady: () -> Unit, onModelError: () -> Unit) = WakeWordVocabulary.loadModel(
        context,
        onReady = { loaded ->
            if (destroyed) loaded.close() else {
                model = loaded
                onModelReady()
            }
        },
        onError = {
            Log.e(TAG, "Failed to load installed Vosk model")
            if (!destroyed) onModelError()
        }
    )

    /** False when the wake word can never be heard, because the model does not know it. */
    fun canHearWakeWord(): Boolean = model?.let { WakeWordVocabulary.unknownWords(it, wakeWord).isEmpty() } ?: false

    /**
     * Starts listening, replacing any earlier session. Listening ends when the wake word is heard or on an error.
     *
     * @param whileSpeaking listens during the app's own speech, also for the [StopPhrases]
     */
    fun start(whileSpeaking: Boolean = false, onDetected: (Detection) -> Unit, onError: () -> Unit) {
        val model = model ?: return onError()
        stop()
        listener = VoskListener(
            previous = listener,
            model = { model },
            grammar = JSONArray(
                (WakeWordMatcher.vocabulary(wakeWord) + if (whileSpeaking) StopPhrases.vocabulary else emptyList()).distinct()
            ).toString(),
            withoutEcho = whileSpeaking,
            ignoreAudio = { !whileSpeaking && VoiceInteractor.isAnySpeaking },
            interpret = { json, audio -> detect(model, json, audio, whileSpeaking) },
            onEnd = { outcome ->
                if (outcome is VoskListener.Outcome.Heard) onDetected(outcome.result) else {
                    Log.e(TAG, "Wake word listening failed")
                    onError()
                }
            }
        ).also { it.start() }
    }

    /** Stops listening and releases the microphone. */
    fun stop() {
        listener?.cancel()
    }

    fun destroy() {
        destroyed = true
        stop()
        val model = model ?: return
        this.model = null
        listener?.whenFinished(model::close) ?: model.close()
    }

    private fun detect(model: Model, json: String, audio: UtteranceAudio, whileSpeaking: Boolean): Detection? {
        val heard = words(json)
        if (whileSpeaking && StopPhrases.isIn(heard, OwnSpeech::saidRecently)) return Detection(null, stop = true)
        val match = WakeWordMatcher.find(heard, wakeWord) ?: return null
        if (whileSpeaking && OwnSpeech.saidRecently(WakeWordMatcher.normalize(wakeWord))) return null
        Log.d(TAG, "[FIRE]")
        // Transcribing takes a moment, so only do it when something followed the wake word
        val command = if (match == heard.size) null else WakeWordMatcher.commandAfter(transcribe(model, audio), wakeWord)
        return Detection(command)
    }

    /** Listens to the same audio again, this time for any words. */
    private fun transcribe(model: Model, audio: UtteranceAudio): String {
        val samples = audio.toArray()
        return Recognizer(model, MicrophoneInput.SAMPLE_RATE.toFloat()).use { recognizer ->
            val parts = samples.asList().chunked(MicrophoneInput.SAMPLE_RATE / 5).mapNotNull { chunk ->
                if (recognizer.acceptWaveForm(chunk.toShortArray(), chunk.size)) recognizer.result else null
            } + recognizer.finalResult
            parts.joinToString(" ") { JSONObject(it).optString("text") }.trim()
        }
    }

    private fun words(json: String): List<WakeWordMatcher.HeardWord> {
        val words = JSONObject(json).optJSONArray("result") ?: return emptyList()
        return (0 until words.length()).map { index ->
            val word = words.getJSONObject(index)
            WakeWordMatcher.HeardWord(word.optString("word"), word.optDouble("conf", 0.0))
        }
    }

    private companion object {
        const val TAG = "VoskWakeWord"
    }
}
