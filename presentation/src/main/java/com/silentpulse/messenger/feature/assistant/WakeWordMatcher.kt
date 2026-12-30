package com.silentpulse.messenger.feature.assistant

/** Decides whether a finished utterance contains the wake word. */
object WakeWordMatcher {
    data class HeardWord(val text: String, val confidence: Double)

    /**
     * Chosen by measurement with synthetic voices in simulated rooms and recorded speech. Lower values trigger on
     * unrelated speech far more often, and higher ones miss more real wake words.
     */
    private const val MIN_CONFIDENCE = 0.9

    /**
     * Words the recognizer may choose instead. Speech is forced onto the nearest word it is allowed to hear, so
     * without everyday words and near misses among them, ordinary conversation is heard as the wake word.
     */
    private val decoys = ("banana butterfly beautiful blanket chocolate strawberry watermelon pineapple umbrella " +
        "elephant telephone adventure wonderful cucumber helicopter microphone dinosaur catastrophe aluminum " +
        "trampoline bubble double the and of to a in that it was he his with for but be had not you they come some " +
        "one above become").split(' ')

    fun vocabulary(wakeWord: String): List<String> {
        val wake = normalize(wakeWord)
        return listOf(wake) + decoys.filter { it !in wake.split(' ') } + "[unk]"
    }

    /**
     * Returns how many words were heard up to the end of the wake word, or null if it was not heard. The wake word
     * counts anywhere in the utterance.
     */
    fun find(heard: List<HeardWord>, wakeWord: String): Int? {
        val wake = normalize(wakeWord).split(' ')
        return heard.windowed(wake.size).indexOfFirst { words ->
            words.map { it.text } == wake && words.all { it.confidence >= MIN_CONFIDENCE }
        }.takeIf { it >= 0 }?.plus(wake.size)
    }

    /**
     * Returns what follows the wake word in [transcript], an ordinary transcription of the same speech.
     *
     * Null unless that transcription contains the wake word too, so that a conversation mistaken for the wake word is
     * never carried out as a command. It may be split differently, as in "bubble gum".
     */
    fun commandAfter(transcript: String, wakeWord: String): String? {
        val wake = normalize(wakeWord).replace(" ", "")
        val words = normalize(transcript).split(' ')
        for (first in words.indices) {
            var joined = ""
            for (last in first until words.size) {
                joined += words[last]
                if (joined == wake) return words.drop(last + 1).joinToString(" ").takeIf { it.isNotEmpty() }
                if (!wake.startsWith(joined)) break
            }
        }
        return null
    }

    fun isUsable(wakeWord: String): Boolean =
        normalize(wakeWord).let { it.length in 3..40 && it.all { char -> char.isLetter() || char in " '-" } }

    fun normalize(wakeWord: String): String = wakeWord.trim().lowercase().replace(Regex("\\s+"), " ")
}
