package com.silentpulse.messenger.feature.watchsync

/** Decides what the one button for the watch does next, and how long to look for a watch. */
internal object WatchSetup {
    enum class Step { ALLOW, SWITCH_ON, FIND_WATCH, SYNC }

    /** As long as the watch stays open for pairing. */
    const val SEARCH_MS = 5 * 60_000L
    /** Android may refuse a search at once. */
    const val SEARCH_PAUSE_MS = 2_000L

    fun next(isAllowed: Boolean, isOn: Boolean, isSetUp: Boolean) = when {
        !isAllowed -> Step.ALLOW
        !isOn -> Step.SWITCH_ON
        isSetUp -> Step.SYNC
        else -> Step.FIND_WATCH
    }

    /** Android gives up after some seconds, often before the user has the watch ready. */
    fun searchesAgain(reason: String, searchedMs: Long): Boolean {
        val byUser = reason.contains("reject", ignoreCase = true) || reason.contains("cancel", ignoreCase = true)
        return !byUser && searchedMs < SEARCH_MS
    }
}
