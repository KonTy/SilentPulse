package com.silentpulse.messenger.feature.assistant

import com.silentpulse.messenger.feature.assistant.WakeWordMatcher.HeardWord

/** What the user can say to end a long answer while it is being read aloud. */
object StopPhrases {
    /** Two words are heard far more reliably over the phone's own voice than "stop" alone. */
    private val phrases = listOf("stop reading", "stop talking", "stop")

    /** Words that sound similar. See the decoys in [WakeWordMatcher]. */
    private val similar = ("top shop drop step stock stuff stopped star start stand still state story strong up what " +
        "off talk staff spot").split(' ')

    val vocabulary: List<String> = phrases + similar

    /** @param isOwnWord whether the app just said that word itself */
    fun isIn(heard: List<HeardWord>, isOwnWord: (String) -> Boolean): Boolean =
        phrases.any { WakeWordMatcher.find(heard, it) != null } && !isOwnWord("stop")
}
