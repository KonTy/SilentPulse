package com.silentpulse.messenger.feature.watchsync

import java.io.Serializable

/**
 * The steps from a tap on a watch button to a sync: permission, Bluetooth, finding the watch. All there is
 * to remember is in [state], so it goes on after a question by Android and after the screen was made anew.
 */
internal class WatchSetup(
    private val screen: Screen, private val elapsed: () -> Long, saved: State? = null
) {
    enum class Action { FIND_WATCH, SYNC }

    enum class Phase {
        IDLE,
        /** Android asks the user for the permission or for Bluetooth. */
        ALLOWING, SWITCHING_ON,
        /** Android looks for the watch. */
        SEARCHING,
        /** Android shows its list, whose result alone ends the search. */
        CHOOSING,
        /** Before the next search. */
        PAUSED
    }

    enum class Problem { NOT_ALLOWED, BLUETOOTH_OFF, NOT_CHOSEN, NOT_PAIRED_IN_ANDROID }

    data class State(
        val action: Action = Action.FIND_WATCH,
        val phase: Phase = Phase.IDLE,
        val deadline: Long = 0,
        val problem: Problem? = null,
        /** From choosing a watch until it has synced once. */
        val isFinishing: Boolean = false,
        val wasPaired: Boolean = false
    ) : Serializable {
        val isSearching get() = phase == Phase.SEARCHING || phase == Phase.CHOOSING || phase == Phase.PAUSED
    }

    interface Screen {
        val isAllowed: Boolean
        val isOn: Boolean
        fun askPermission()
        fun askBluetooth()
        /** Answers with [onList] or [onSearchFailed], naming the same [search]. */
        fun search(search: Int)
        fun sync()
        /** Calls [retry] after [ms] unless this is called again first. Null only cancels. */
        fun retryAfter(ms: Long?)
        fun show()
    }

    companion object {
        /** As long as the watch stays open for pairing. Android gives up much sooner. */
        const val SEARCH_MS = 5 * 60_000L
        /** Android may refuse a search at once. */
        const val PAUSE_MS = 2_000L
    }

    /** Nobody answers a search of the screen before this one. */
    var state = (saved ?: State()).let { if (it.phase == Phase.SEARCHING) it.copy(phase = Phase.PAUSED) else it }
        private set(value) {
            field = value
            screen.show()
        }
    private var search = 0

    fun begin(action: Action) {
        if (state.isSearching) return
        state = state.copy(action = action, problem = null, deadline = elapsed() + SEARCH_MS)
        proceed()
    }

    fun promptAnswered() = when {
        state.phase == Phase.ALLOWING && !screen.isAllowed -> fail(Problem.NOT_ALLOWED)
        state.phase == Phase.SWITCHING_ON && !screen.isOn -> fail(Problem.BLUETOOTH_OFF)
        state.phase == Phase.ALLOWING || state.phase == Phase.SWITCHING_ON -> {
            // Answering took its own time
            state = state.copy(deadline = elapsed() + SEARCH_MS)
            proceed()
        }
        else -> Unit
    }

    private fun proceed() {
        when {
            !screen.isAllowed -> enter(Phase.ALLOWING).also { screen.askPermission() }
            !screen.isOn -> enter(Phase.SWITCHING_ON).also { screen.askBluetooth() }
            state.action == Action.SYNC -> enter(Phase.IDLE).also { screen.sync() }
            else -> enter(Phase.SEARCHING).also { screen.search(++search) }
        }
    }

    /** False when the list belongs to a search that is over. */
    fun onList(search: Int): Boolean {
        if (state.phase != Phase.SEARCHING || search != this.search) return false
        enter(Phase.CHOOSING)
        return true
    }

    fun onSearchFailed(search: Int, byUser: Boolean) {
        if (state.phase == Phase.SEARCHING && search == this.search) searchAgain(byUser)
    }

    /** The list closed without a watch. */
    fun onNothingChosen(byUser: Boolean) {
        if (state.phase == Phase.CHOOSING) searchAgain(byUser)
    }

    fun onChosen(wasPaired: Boolean) {
        screen.retryAfter(null)
        state = State(isFinishing = true, wasPaired = wasPaired)
    }

    fun onNotPairedInAndroid() = fail(Problem.NOT_PAIRED_IN_ANDROID)

    private fun searchAgain(byUser: Boolean) {
        if (byUser || elapsed() + PAUSE_MS >= state.deadline) return fail(Problem.NOT_CHOSEN)
        enter(Phase.PAUSED)
        screen.retryAfter(PAUSE_MS)
    }

    /** After the pause, or when the screen is shown again. */
    fun retry() {
        if (state.phase != Phase.PAUSED && state.phase != Phase.SEARCHING) return
        screen.retryAfter(null)
        when {
            elapsed() >= state.deadline -> fail(Problem.NOT_CHOSEN)
            state.phase == Phase.PAUSED -> proceed()
        }
    }

    fun onFinished() {
        state = state.copy(isFinishing = false)
    }

    private fun enter(phase: Phase) {
        state = state.copy(phase = phase)
    }

    private fun fail(problem: Problem) {
        state = state.copy(phase = Phase.IDLE, problem = problem)
    }
}
