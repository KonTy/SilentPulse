package com.silentpulse.messenger.feature.stocks

import org.junit.Assert.*
import org.junit.Test

class StockWatchlistEditorTest {
    private val editor = StockWatchlistEditor(listOf(
        StockGroup("", listOf("AAPL")), StockGroup("Tech", listOf("MSFT", "TSLA")), StockGroup("Metals-", listOf("GC=F"))
    ))

    private fun assertRows(vararg rows: String) = assertEquals(rows.toList(), editor.encode())

    @Test
    fun `rows turn back into the same groups`() {
        assertRows("AAPL", "[Tech]", "MSFT", "TSLA", "[Metals-]", "GC=F")
        assertEquals(StockWatchlist.parse("AAPL\n[Tech]\nMSFT,TSLA\n[Metals-]\nGC=F"), editor.groups())
        assertEquals(editor.rows, StockWatchlistEditor.decode(editor.encode()))
    }

    @Test
    fun `new stocks go to the chosen group and unselected ones disappear`() {
        editor.select(listOf("AAPL", "MSFT", "GC=F", "NVDA"), heading = 1)
        assertRows("AAPL", "[Tech]", "MSFT", "NVDA", "[Metals-]", "GC=F")
        editor.select(editor.symbols + "SI=F")
        assertRows("AAPL", "[Tech]", "MSFT", "NVDA", "[Metals-]", "GC=F", "SI=F")
    }

    @Test
    fun `dragging past a heading changes the group`() {
        editor.move(5, 2)
        assertEquals(listOf("GC=F", "MSFT", "TSLA"), editor.groups()[1].symbols)
        assertEquals("a group without stocks is not saved", 2, editor.groups().size)
        assertTrue("but stays on screen", WatchlistRow.Group("Metals-") in editor.rows)
    }

    @Test
    fun `whole groups can be swapped`() {
        assertFalse(editor.canMoveGroup(1, -1))
        editor.moveGroup(4, -1)
        assertRows("AAPL", "[Metals-]", "GC=F", "[Tech]", "MSFT", "TSLA")
        editor.moveGroup(1, 1)
        assertRows("AAPL", "[Tech]", "MSFT", "TSLA", "[Metals-]", "GC=F")
        assertFalse(editor.canMoveGroup(4, 1))
    }

    @Test
    fun `removing a heading keeps its stocks and can be undone`() {
        val before = editor.rows
        editor.remove(4)
        assertEquals(listOf("MSFT", "TSLA", "GC=F"), editor.groups()[1].symbols)
        editor.restore(before)
        assertEquals("Metals-", editor.groups()[2].name)
    }

    @Test
    fun `a stock dragged into a group that has it already is saved once`() {
        val doubled = StockWatchlistEditor(listOf(StockGroup("A", listOf("T")), StockGroup("B", listOf("T", "F"))))
        doubled.move(0, 1)
        assertEquals(listOf("T"), doubled.symbols.filter { it == "T" })
        StockWidgetPreferences.requireValid(
            StockWidgetSettings(StockWatchlist.symbols(doubled.groups()), groups = doubled.groups())
        )
    }

    @Test
    fun `an emptied list has no groups`() {
        editor.select(emptyList())
        assertTrue(editor.groups().isEmpty())
        assertRows("[Tech]", "[Metals-]")
    }
}
