package com.silentpulse.messenger.feature.drivemode

import android.os.Handler
import android.os.Looper
import org.vosk.Model
import org.vosk.Recognizer

/**
 * One listening session with Vosk, from opening the microphone until something is heard, time runs out or it fails.
 *
 * The session's own thread owns the microphone and the native recognizer and always releases both. Vosk's own
 * SpeechService is not used, because losing the microphone there crashes the app.
 *
 * @param previous the session that this one replaces. Its microphone is released before this one opens it.
 * @param model loaded or fetched on the session's thread
 * @param grammar the only words to listen for, or null for ordinary speech
 * @param timeoutMs how long to listen, or null for no limit
 * @param withoutEcho listens while the app itself is talking, by removing its voice from the audio
 * @param ignoreAudio true while the app itself is talking
 * @param interpret turns a finished utterance into a result, or null to keep listening. Runs on the session's thread
 * and receives the recognizer's JSON and the utterance's audio.
 * @param onEnd receives the outcome on the main thread, with everything released, but never after [cancel]
 */
class VoskListener<T : Any>(
    private var previous: VoskListener<T>?,
    private val model: () -> Model,
    private val grammar: String? = null,
    private val timeoutMs: Long? = null,
    private val withoutEcho: Boolean = false,
    private val ignoreAudio: () -> Boolean = { false },
    private val interpret: (json: String, audio: UtteranceAudio) -> T?,
    private val onEnd: (Outcome<T>) -> Unit
) : Thread("VoskListener") {

    sealed class Outcome<out T> {
        class Heard<T>(val result: T) : Outcome<T>()
        object TimedOut : Outcome<Nothing>()
        class Failed(val cause: Throwable) : Outcome<Nothing>()
    }

    @Volatile private var active = true

    /** Stops listening. The microphone is released within a moment, on the session's own thread. */
    fun cancel() {
        active = false
    }

    /** Runs [action] once this session no longer uses the model. */
    fun whenFinished(action: () -> Unit) {
        if (!isAlive) action() else Thread {
            join()
            action()
        }.start()
    }

    override fun run() {
        val outcome = try {
            listen()
        } catch (e: Exception) {
            Outcome.Failed(e)
        } catch (e: LinkageError) {
            Outcome.Failed(e)
        }
        Handler(Looper.getMainLooper()).post {
            if (active) {
                active = false
                onEnd(outcome)
            }
        }
    }

    private fun listen(): Outcome<T> {
        previous?.join()
        // Finished sessions must not be kept in memory by later ones
        previous = null
        if (!active) return Outcome.TimedOut
        val model = model()
        if (!active) return Outcome.TimedOut
        val recognizer = if (grammar == null) Recognizer(model, RATE) else Recognizer(model, RATE, grammar)
        recognizer.use {
            recognizer.setWords(true)
            if (!active) return Outcome.TimedOut
            MicrophoneInput.open(withoutEcho).use { microphone ->
                val chunk = ShortArray(CHUNK)
                val utterance = UtteranceAudio(MAX_UTTERANCE)
                val deadline = timeoutMs?.let { System.nanoTime() + it * 1_000_000 }
                var ignored = 0
                while (active) {
                    val count = microphone.read(chunk)
                    if (ignoreAudio()) ignored = ECHO_CHUNKS + 1
                    if (ignored > 0) {
                        if (--ignored == 0) {
                            recognizer.reset()
                            utterance.clear()
                        }
                        continue
                    }
                    utterance.append(chunk, count)
                    val expired = deadline != null && System.nanoTime() > deadline
                    if (recognizer.acceptWaveForm(chunk, count) || expired) {
                        val json = if (expired) recognizer.finalResult else recognizer.result
                        interpret(json, utterance)?.let { return Outcome.Heard(it) }
                        utterance.clear()
                    }
                    if (expired) break
                }
                return Outcome.TimedOut
            }
        }
    }

    private companion object {
        const val RATE = MicrophoneInput.SAMPLE_RATE.toFloat()
        /** 200 ms of audio. */
        const val CHUNK = MicrophoneInput.SAMPLE_RATE / 5
        const val MAX_UTTERANCE = MicrophoneInput.SAMPLE_RATE * 12
        /** Audio ignored after the app stops speaking, so that it does not hear its own echo. */
        const val ECHO_CHUNKS = 2
    }
}
