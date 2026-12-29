package com.silentpulse.messenger.feature.main

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MenuLayoutTest {
    @Test
    fun `default shows five icons and lists the rest`() {
        val layout = MenuLayout.decode("")
        assertEquals(5, layout.bar.size)
        assertEquals(MenuEntry.entries.toSet(), (layout.bar + layout.more).toSet())
    }

    @Test
    fun `saved order round trips`() {
        val layout = MenuLayout.of(listOf(MenuEntry.STOCKS, MenuEntry.INBOX), listOf(MenuEntry.INVITE, MenuEntry.SETTINGS))
        assertEquals(layout, MenuLayout.decode(layout.encode()))
        assertEquals(listOf(MenuEntry.STOCKS, MenuEntry.INBOX), layout.bar)
        assertEquals(listOf(MenuEntry.INVITE, MenuEntry.SETTINGS), layout.more.take(2))
    }

    @Test
    fun `nothing becomes unreachable or duplicated from damaged or oversized data`() {
        for (saved in listOf("|", "INBOX,INBOX,GONE|INBOX", MenuEntry.entries.joinToString(",") + "|", "x|y|z")) {
            val layout = MenuLayout.decode(saved)
            assertTrue(layout.bar.size <= MenuLayout.MAX_BAR)
            assertEquals(MenuEntry.entries.sorted(), (layout.bar + layout.more).sorted())
        }
        assertEquals(MenuEntry.entries[5], MenuLayout.decode(MenuEntry.entries.joinToString(",") + "|").more.first())
    }
}
