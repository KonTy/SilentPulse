package com.silentpulse.messenger.feature.drivemode

import android.os.SystemClock

/** Remembers what the app is saying, so that it does not take its own voice for the user's. */
object OwnSpeech {
    private const val RECENT_MS = 4_000L
    private const val REMEMBERED_WORDS = 40

    private class Said(val word: String, val at: Long)

    private val said = ArrayDeque<Said>()
    private var text = ""
    /** Whether the speech engine tells when it says each word of [text]. */
    private var timed = false

    @Synchronized
    fun begin(text: String) {
        this.text = text
        timed = false
    }

    @Synchronized
    fun word(word: String, now: Long = SystemClock.elapsedRealtime()) {
        timed = true
        said.addLast(Said(word, now))
        if (said.size > REMEMBERED_WORDS) said.removeFirst()
    }

    /** True if the app said [word], or a longer word made from it, within the last few seconds. */
    @Synchronized
    fun saidRecently(word: String, now: Long = SystemClock.elapsedRealtime()): Boolean =
        said.any { now - it.at < RECENT_MS && it.word.contains(word, ignoreCase = true) } ||
            (!timed && text.contains(word, ignoreCase = true))
}
