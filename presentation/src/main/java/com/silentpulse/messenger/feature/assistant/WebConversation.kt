package com.silentpulse.messenger.feature.assistant

/** Knows whether the next web question continues the last conversation. A long silence ends it. */
class WebConversation(private val now: () -> Long) {
    private enum class State { NONE, ANSWERING, WAITING }

    private var state = State.NONE
    private var waitingSince = 0L

    val isOpen: Boolean
        get() = state == State.ANSWERING || (state == State.WAITING && now() - waitingSince < LONGEST_SILENCE_MS)

    fun answering() {
        state = State.ANSWERING
    }

    /** The answer was read to its end or stopped. Reading can take long, so the silence only starts here. */
    fun waiting() {
        if (state != State.ANSWERING) return
        state = State.WAITING
        waitingSince = now()
    }

    fun end() {
        state = State.NONE
    }

    companion object {
        const val LONGEST_SILENCE_MS = 10 * 60_000L
    }
}
