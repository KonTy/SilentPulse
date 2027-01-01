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
        PAUSED,
        /** A connection shows whether the chosen device is a watch. Until then nothing else knows of it. */
        CHECKING,
        /** The same, while the user may have to compare the codes. */
        PAIRING,
        /** The watch has synced, and Android is to tell from now on when it is near. */
        LINKING,
        /** Android asks the user about that. */
        CONFIRMING
    }

    enum class Problem { NOT_ALLOWED, BLUETOOTH_OFF, NOT_CHOSEN, NOT_PAIRED_IN_ANDROID, LEFT }

    data class State(
        val action: Action = Action.FIND_WATCH,
        val phase: Phase = Phase.IDLE,
        val deadline: Long = 0,
        /** Number of the last search. Answers to an earlier one come too late. */
        val search: Int = 0,
        /** The watch is not among the paired devices, so only a search can find it. */
        val isNotListed: Boolean = false,
        val problem: Problem? = null,
        /** Why the chosen device is not used. */
        val checkProblem: SyncProblem? = null,
        /** From a successful check until it has synced once. */
        val isFinishing: Boolean = false,
        val wasPaired: Boolean = false
    ) : Serializable {
        val isSearching get() = phase == Phase.SEARCHING || phase == Phase.CHOOSING || phase == Phase.PAUSED
        val isChecking get() = phase == Phase.CHECKING || phase == Phase.PAIRING
        val isLinking get() = phase == Phase.LINKING || phase == Phase.CONFIRMING
        /** Android has something open whose result is still to come. */
        val isListOpen get() = phase == Phase.CHOOSING || phase == Phase.CONFIRMING
    }

    interface Screen {
        val isAllowed: Boolean
        val isOn: Boolean
        fun askPermission()
        fun askBluetooth()
        /** Answers with [onList] or [onSearchFailed], naming the same [search]. */
        fun search(search: Int)
        fun sync()
        /** Connects to the chosen device once and answers with [onChecked], naming the same [search]. */
        fun check(search: Int)
        /** Forgets the chosen device and ends its check. */
        fun drop()
        /** Saves the chosen device as the watch and starts to sync with it. */
        fun use()
        /** Answers with [onList] or [onLinked], naming the same [search]. */
        fun link(search: Int)
        /** All is done. Not [isLinked] when Android would not tell when the watch is near. */
        fun connected(wasPaired: Boolean, isLinked: Boolean)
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
    var state = (saved ?: State()).let {
        when (it.phase) {
            Phase.SEARCHING -> it.copy(phase = Phase.PAUSED)
            Phase.LINKING -> it.copy(phase = Phase.IDLE) // onSynced comes again.
            Phase.CHECKING, Phase.PAIRING -> it.copy(phase = Phase.IDLE, problem = Problem.LEFT)
            else -> it
        }
    }
        private set(value) {
            field = value
            screen.show()
        }

    fun begin(action: Action) {
        if (state.isSearching || state.isChecking || state.isLinking) return
        state = state.copy(
            action = action, problem = null, checkProblem = null, isNotListed = false, deadline = elapsed() + SEARCH_MS
        )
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
            else -> {
                state = state.copy(phase = Phase.SEARCHING, search = state.search + 1)
                screen.retryAfter(state.deadline - elapsed())
                screen.search(state.search)
            }
        }
    }

    /** False when the list belongs to a search that is over. */
    fun onList(search: Int): Boolean {
        if (search != state.search) return false
        when (state.phase) {
            Phase.SEARCHING -> enter(Phase.CHOOSING)
            Phase.LINKING -> enter(Phase.CONFIRMING)
            else -> return false
        }
        return true
    }

    fun onSearchFailed(search: Int, byUser: Boolean) {
        if (state.phase == Phase.SEARCHING && search == state.search) searchAgain(byUser)
    }

    /** The list closed without a watch. */
    fun onNothingChosen(search: Int, byUser: Boolean) {
        if (state.phase == Phase.CHOOSING && search == state.search) searchAgain(byUser)
    }

    fun onNotListed(search: Int) {
        if (state.phase != Phase.SEARCHING || search != state.search) return
        state = state.copy(isNotListed = true)
        screen.search(search)
    }

    /** Not [accept]ed when the choice comes too late. */
    fun onChosen(search: Int, wasPaired: Boolean, accept: () -> Unit = {}): Boolean {
        val isOpen = state.phase == Phase.SEARCHING || state.phase == Phase.CHOOSING
        if (!isOpen || search != state.search || elapsed() >= state.deadline) return false
        screen.retryAfter(null)
        accept()
        state = state.copy(phase = Phase.CHECKING, wasPaired = wasPaired)
        screen.check(search)
        return true
    }

    fun onPairing(search: Int) {
        if (state.phase == Phase.CHECKING && !state.wasPaired && search == state.search) enter(Phase.PAIRING)
    }

    /** With a [problem] all stays as it was before the choice. */
    fun onChecked(search: Int, problem: SyncProblem?) {
        if (!state.isChecking || search != state.search) return
        if (problem != null) {
            screen.drop()
            state = state.copy(phase = Phase.IDLE, checkProblem = problem)
            return
        }
        screen.use() // First, as the results of the former watch must not pass for those of this one.
        state = State(search = search, isFinishing = true, wasPaired = state.wasPaired)
    }

    /** The user left the screen. */
    fun onLeft() {
        if (!state.isChecking) return
        screen.drop()
        state = state.copy(phase = Phase.IDLE, problem = Problem.LEFT)
    }

    fun onNotPairedInAndroid() = fail(Problem.NOT_PAIRED_IN_ANDROID)

    private fun searchAgain(byUser: Boolean) {
        if (byUser || elapsed() + PAUSE_MS >= state.deadline) return fail(Problem.NOT_CHOSEN)
        enter(Phase.PAUSED)
        screen.retryAfter(PAUSE_MS)
    }

    /** After the pause, at the deadline, or when the screen is shown again. */
    fun retry() = when {
        !state.isSearching && !state.isLinking -> Unit
        elapsed() >= state.deadline -> if (state.isLinking) onLinked(state.search, false) else fail(Problem.NOT_CHOSEN)
        state.phase == Phase.PAUSED -> proceed()
        else -> screen.retryAfter(state.deadline - elapsed())
    }

    /** The chosen watch has synced for the first time. */
    fun onSynced(canLink: Boolean) {
        if (!state.isFinishing || state.phase != Phase.IDLE) return
        if (!canLink) return finish(isLinked = true)
        state = state.copy(phase = Phase.LINKING, search = state.search + 1, deadline = elapsed() + SEARCH_MS)
        screen.retryAfter(SEARCH_MS)
        screen.link(state.search)
    }

    fun onLinked(search: Int, isLinked: Boolean) {
        if (state.isLinking && search == state.search) finish(isLinked)
    }

    private fun finish(isLinked: Boolean) {
        screen.retryAfter(null)
        val wasPaired = state.wasPaired
        state = State(search = state.search)
        screen.connected(wasPaired, isLinked)
    }

    private fun enter(phase: Phase) {
        state = state.copy(phase = phase)
    }

    private fun fail(problem: Problem) {
        screen.retryAfter(null)
        state = state.copy(phase = Phase.IDLE, problem = problem)
    }
}
