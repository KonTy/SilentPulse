package com.silentpulse.messenger.feature.assistant

import android.content.Context
import com.silentpulse.messenger.feature.drivemode.VoskPrivacy
import com.sun.jna.Library
import com.sun.jna.Native
import org.vosk.Model
import org.vosk.android.StorageService

/** The words that the bundled wake word model knows. It can never hear any others. */
object WakeWordVocabulary {
    /** Part of Vosk's native library, but missing from its Java interface. */
    private interface VoskLibrary : Library {
        fun vosk_model_find_word(model: Model, word: String): Int
    }

    private val library by lazy { Native.load("vosk", VoskLibrary::class.java) }

    fun unknownWords(model: Model, wakeWord: String): List<String> =
        WakeWordMatcher.normalize(wakeWord).split(' ').filter { library.vosk_model_find_word(model, it) < 0 }

    /** Loads the bundled model in the background. The callbacks run on the main thread. */
    fun loadModel(context: Context, onReady: (Model) -> Unit, onError: () -> Unit) {
        try {
            VoskPrivacy.disableNativeLogging()
        } catch (_: LinkageError) {
            return onError()
        }
        StorageService.unpack(context, "model-en-us", "model", { onReady(it) }, { onError() })
    }

    /** Reports the words of [wakeWord] that cannot be heard, or null if that could not be checked. */
    fun check(context: Context, wakeWord: String, onResult: (unknown: List<String>?) -> Unit) = loadModel(
        context.applicationContext,
        onReady = { model -> onResult(model.use { unknownWords(it, wakeWord) }) },
        onError = { onResult(null) }
    )
}
