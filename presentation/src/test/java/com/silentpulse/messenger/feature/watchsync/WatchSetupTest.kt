package com.silentpulse.messenger.feature.watchsync

import com.silentpulse.messenger.feature.watchsync.WatchSetup.Step
import org.junit.Assert.*
import org.junit.Test

class WatchSetupTest {
    @Test
    fun `the button asks for what is missing, one thing at a time`() {
        assertEquals(Step.ALLOW, WatchSetup.next(isAllowed = false, isOn = false, isSetUp = false))
        assertEquals(Step.SWITCH_ON, WatchSetup.next(isAllowed = true, isOn = false, isSetUp = false))
        assertEquals(Step.FIND_WATCH, WatchSetup.next(isAllowed = true, isOn = true, isSetUp = false))
        assertEquals(Step.SYNC, WatchSetup.next(isAllowed = true, isOn = true, isSetUp = true))
        assertEquals(Step.ALLOW, WatchSetup.next(isAllowed = false, isOn = true, isSetUp = true))
    }

    @Test
    fun `it waits for the watch, but not against the user or for ever`() {
        assertTrue(WatchSetup.searchesAgain("timeout", 20_000))
        assertTrue(WatchSetup.searchesAgain("discovery_timeout", 290_000))
        assertFalse(WatchSetup.searchesAgain("timeout", 300_000))
        assertFalse(WatchSetup.searchesAgain("user_rejected", 1_000))
        assertFalse(WatchSetup.searchesAgain("canceled", 1_000))
    }
}
