package com.silentpulse.messenger.feature.watchsync

import com.silentpulse.messenger.feature.watchsync.WatchSetup.Action
import com.silentpulse.messenger.feature.watchsync.WatchSetup.Phase
import com.silentpulse.messenger.feature.watchsync.WatchSetup.Problem
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.ObjectInputStream
import java.io.ObjectOutputStream

class WatchSetupTest {
    private var time = 1_000L

    private inner class Screen : WatchSetup.Screen {
        override var isAllowed = true
        override var isOn = true
        val asked = ArrayList<String>()
        val searches = ArrayList<Int>()
        var retryIn: Long? = null
        val retries get() = pauses.size
        private val pauses = ArrayList<Long>()

        override fun askPermission() { asked += "permission" }
        override fun askBluetooth() { asked += "bluetooth" }
        override fun search(search: Int) { searches += search }
        override fun sync() { asked += "sync" }
        override fun link(search: Int) { asked += "link $search" }
        override fun connected(wasPaired: Boolean, isLinked: Boolean) { asked += "connected $wasPaired $isLinked" }
        override fun retryAfter(ms: Long?) {
            retryIn = ms
            if (ms == WatchSetup.PAUSE_MS) pauses += ms
        }
        override fun show() = Unit
    }

    private val screen = Screen()
    private val setup = WatchSetup(screen, { time })

    /** As Android does it: to bytes, and into a new screen. */
    private fun recreate(from: WatchSetup, screen: Screen): WatchSetup {
        val bytes = ByteArrayOutputStream().also { ObjectOutputStream(it).writeObject(from.state) }.toByteArray()
        val saved = ObjectInputStream(ByteArrayInputStream(bytes)).readObject() as WatchSetup.State
        return WatchSetup(screen, { time }, saved)
    }

    @Test
    fun `another watch is looked for after both questions, also on a new screen`() {
        screen.isAllowed = false
        screen.isOn = false
        setup.begin(Action.FIND_WATCH)
        assertEquals(listOf("permission"), screen.asked)
        screen.isAllowed = true
        setup.promptAnswered()
        assertEquals(listOf("permission", "bluetooth"), screen.asked)

        val next = Screen()
        val restored = recreate(setup, next)
        restored.promptAnswered()
        assertEquals("not the old watch", emptyList<String>(), next.asked)
        assertEquals(1, next.searches.size)
    }

    @Test
    fun `a sync stays a sync after the question`() {
        screen.isOn = false
        setup.begin(Action.SYNC)
        screen.isOn = true
        setup.promptAnswered()
        assertEquals(listOf("bluetooth", "sync"), screen.asked)
        assertEquals(Phase.IDLE, setup.state.phase)
        assertTrue(screen.searches.isEmpty())
    }

    @Test
    fun `a no is said and can be tried again`() {
        screen.isAllowed = false
        setup.begin(Action.FIND_WATCH)
        setup.promptAnswered()
        assertEquals(Problem.NOT_ALLOWED, setup.state.problem)
        screen.isAllowed = true
        screen.isOn = false
        setup.begin(Action.FIND_WATCH)
        assertNull(setup.state.problem)
        setup.promptAnswered()
        assertEquals(Problem.BLUETOOTH_OFF, setup.state.problem)
    }

    @Test
    fun `a timeout told twice starts one new search`() {
        for (listFirst in listOf(true, false)) {
            val screen = Screen()
            val setup = WatchSetup(screen, { time })
            setup.begin(Action.FIND_WATCH)
            assertTrue(setup.onList(1))
            if (listFirst) setup.onNothingChosen(1, byUser = false)
            setup.onSearchFailed(1, byUser = false)
            if (!listFirst) setup.onNothingChosen(1, byUser = false)
            assertEquals(1, screen.retries)
            setup.retry()
            setup.retry()
            assertEquals(listOf(1, 2), screen.searches)
            setup.onSearchFailed(1, byUser = true)
            assertFalse("the list of the first search", setup.onList(1))
            assertEquals(Phase.SEARCHING, setup.state.phase)
        }
    }

    @Test
    fun `it searches for five minutes, not longer and not against the user`() {
        setup.begin(Action.FIND_WATCH)
        while (setup.state.isSearching) {
            setup.onList(screen.searches.last())
            time += 20_000
            setup.onNothingChosen(setup.state.search, byUser = false)
            time += WatchSetup.PAUSE_MS
            setup.retry()
        }
        assertEquals(14, screen.searches.size)
        assertEquals(Problem.NOT_CHOSEN, setup.state.problem)

        setup.begin(Action.FIND_WATCH)
        setup.onSearchFailed(screen.searches.last(), byUser = true)
        assertEquals(Phase.IDLE, setup.state.phase)
        assertEquals(Problem.NOT_CHOSEN, setup.state.problem)
    }

    @Test
    fun `a search Android never answers ends when the screen is shown again`() {
        setup.begin(Action.FIND_WATCH)
        setup.retry()
        assertEquals(Phase.SEARCHING, setup.state.phase)
        time += WatchSetup.SEARCH_MS
        setup.retry()
        assertEquals(Problem.NOT_CHOSEN, setup.state.problem)
        assertFalse(setup.onList(1))
        assertEquals(1, screen.searches.size)
    }

    @Test
    fun `a search or list that is never answered ends in time, also on a new screen`() {
        for (isListed in listOf(false, true)) {
            val screen = Screen()
            var setup = WatchSetup(screen, { time })
            setup.begin(Action.FIND_WATCH)
            if (isListed) setup.onList(1)
            assertEquals(WatchSetup.SEARCH_MS, screen.retryIn)
            time += 100_000
            val next = Screen()
            setup = recreate(setup, next)
            setup.retry()
            assertEquals(WatchSetup.SEARCH_MS - 100_000, next.retryIn)
            time += next.retryIn!!
            setup.retry()
            assertEquals(Problem.NOT_CHOSEN, setup.state.problem)
            assertNull(next.retryIn)
            setup.begin(Action.FIND_WATCH)
            assertEquals(Phase.SEARCHING, setup.state.phase)
        }
    }

    @Test
    fun `a watch chosen too late or for an earlier search is not used`() {
        setup.begin(Action.FIND_WATCH)
        setup.onList(1)
        time += WatchSetup.SEARCH_MS
        assertFalse("before the timer came", setup.onChosen(1, wasPaired = false))
        setup.retry()
        assertFalse(setup.onChosen(1, wasPaired = false))
        setup.begin(Action.FIND_WATCH)
        setup.onList(2)
        assertFalse(setup.onChosen(1, wasPaired = false))
        setup.onNothingChosen(1, byUser = true)
        assertEquals(Phase.CHOOSING, setup.state.phase)
        assertTrue(setup.onChosen(2, wasPaired = false))
        assertFalse("twice", setup.onChosen(2, wasPaired = false))
    }

    /** A paired watch was chosen from the list of this app. */
    private fun choosePaired() {
        setup.begin(Action.FIND_WATCH)
        assertTrue(setup.onChosen(1, wasPaired = true))
    }

    @Test
    fun `a paired watch is linked once it has synced`() {
        choosePaired()
        setup.onSynced(canLink = true)
        setup.onSynced(canLink = true)
        assertTrue(setup.onList(2))
        setup.onLinked(2, true)
        setup.onLinked(2, false)
        assertEquals(listOf("link 2", "connected true true"), screen.asked)
        assertFalse(setup.state.isFinishing)
        assertNull(screen.retryIn)
    }

    @Test
    fun `setup ends without the link when Android refuses it or never answers`() {
        choosePaired()
        setup.onSynced(canLink = true)
        setup.onLinked(2, false)
        assertEquals("connected true false", screen.asked.last())

        setup.begin(Action.FIND_WATCH)
        setup.onChosen(3, wasPaired = false)
        setup.onSynced(canLink = true)
        setup.onList(4)
        val next = Screen()
        val restored = recreate(setup, next)
        time += WatchSetup.SEARCH_MS
        restored.retry()
        assertEquals(listOf("connected false false"), next.asked)
        assertNull(restored.state.problem)
    }

    @Test
    fun `a new screen asks for the link again unless the question is open`() {
        choosePaired()
        setup.onSynced(canLink = true)
        val next = Screen()
        val restored = recreate(setup, next)
        restored.onSynced(canLink = true)
        assertEquals(listOf("link 3"), next.asked)
        restored.onList(3)
        val last = Screen()
        val open = recreate(restored, last)
        open.onSynced(canLink = true)
        assertTrue(last.asked.isEmpty())
        open.onLinked(3, true)
        assertEquals(listOf("connected true true"), last.asked)
    }

    @Test
    fun `once the watch is not in the list the searches go on without it`() {
        setup.begin(Action.FIND_WATCH)
        setup.onNotListed(1)
        assertEquals(listOf(1, 1), screen.searches)
        setup.onSearchFailed(1, byUser = false)
        setup.retry()
        assertTrue(setup.state.isNotListed)
        setup.onSearchFailed(2, byUser = true)
        setup.begin(Action.FIND_WATCH)
        assertFalse(setup.state.isNotListed)
    }

    @Test
    fun `the former watch is replaced before its results count`() {
        setup.begin(Action.FIND_WATCH)
        setup.onChosen(1, wasPaired = true) { assertFalse(setup.state.isFinishing) }
        assertTrue(setup.state.isFinishing)
        setup.onChosen(1, wasPaired = true) { fail("too late") }
    }

    @Test
    fun `a watch found by a search is linked already`() {
        choosePaired()
        setup.onSynced(canLink = false)
        assertEquals(listOf("connected true true"), screen.asked)
    }

    @Test
    fun `a device without the service can be replaced by another`() {
        choosePaired()
        setup.onNoService()
        assertEquals(Problem.NO_SERVICE, setup.state.problem)
        assertFalse(setup.state.isFinishing)
        setup.begin(Action.FIND_WATCH)
        assertEquals(listOf(1, 2), screen.searches)
    }

    @Test
    fun `a second tap does not start a second search`() {
        setup.begin(Action.FIND_WATCH)
        setup.begin(Action.FIND_WATCH)
        setup.onSearchFailed(1, byUser = false)
        setup.begin(Action.FIND_WATCH)
        assertEquals(1, screen.searches.size)
    }

    @Test
    fun `a new screen searches again, or ends when the time is over`() {
        setup.begin(Action.FIND_WATCH)
        val next = Screen()
        val restored = recreate(setup, next)
        assertTrue(restored.state.isSearching)
        restored.retry()
        assertEquals(1, next.searches.size)

        time += WatchSetup.SEARCH_MS
        val late = Screen()
        val ended = recreate(restored, late)
        ended.retry()
        assertTrue(late.searches.isEmpty())
        assertEquals(Problem.NOT_CHOSEN, ended.state.problem)
    }

    @Test
    fun `a list left open over a new screen still counts`() {
        setup.begin(Action.FIND_WATCH)
        setup.onList(1)
        val next = Screen()
        val restored = recreate(setup, next)
        restored.retry()
        assertTrue("the list is still there", next.searches.isEmpty())
        restored.onNothingChosen(1, byUser = false)
        assertEquals(1, next.retries)

        val chosen = recreate(setup, Screen())
        assertTrue(chosen.onChosen(1, wasPaired = true))
        val last = recreate(chosen, Screen()).state
        assertTrue(last.isFinishing && last.wasPaired && !last.isSearching)
    }
}
