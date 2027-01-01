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
        var retries = 0

        override fun askPermission() { asked += "permission" }
        override fun askBluetooth() { asked += "bluetooth" }
        override fun search(search: Int) { searches += search }
        override fun sync() { asked += "sync" }
        override fun retryAfter(ms: Long?) {
            retryIn = ms
            if (ms != null) retries++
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
            if (listFirst) setup.onNothingChosen(byUser = false)
            setup.onSearchFailed(1, byUser = false)
            if (!listFirst) setup.onNothingChosen(byUser = false)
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
            setup.onNothingChosen(byUser = false)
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
        restored.onNothingChosen(byUser = false)
        assertEquals(1, next.retries)

        val chosen = recreate(setup, Screen())
        chosen.onChosen(wasPaired = true)
        val last = recreate(chosen, Screen()).state
        assertTrue(last.isFinishing && last.wasPaired && !last.isSearching)
    }
}
