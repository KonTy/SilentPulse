package com.silentpulse.messenger.feature.stocks

import org.junit.Assert.*
import org.junit.Test

class StockWidgetOfflineTest {
    @Test
    fun `a new widget shows the default watchlist, or the last used one, even offline`() {
        val store = StockTestStore()
        store.widgets.ensureConfigured(7)
        val settings = store.widgets.load(7)!!
        assertEquals(StockWatchlist.symbols(StockWatchlist.parse(StockWatchlist.DEFAULT)!!), settings.symbols)
        assertEquals(StockWidgetStatus.WAITING_FOR_NETWORK,
            StockWidgetDisplay.status(true, settings.symbols.map(store.cache::load), online = false))

        store.widgets.save(7, StockWidgetSettings(listOf("TSLA"), dense = true))
        store.widgets.ensureConfigured(7)
        store.widgets.ensureConfigured(8)
        assertTrue(store.widgets.load(7)!!.dense)
        assertEquals(listOf("TSLA"), store.widgets.load(8)!!.symbols)
    }

    @Test
    fun `configured widget refreshed offline waits for the network`() {
        val store = StockTestStore()
        val groups = StockWatchlist.parse(StockWatchlist.DEFAULT)!!
        store.widgets.save(7, StockWidgetSettings(StockWatchlist.symbols(groups), groups = groups))
        val entries = store.widgets.load(7)!!.symbols.map(store.cache::load)
        assertEquals(StockWidgetStatus.WAITING_FOR_NETWORK, StockWidgetDisplay.status(true, entries, online = false))
        assertTrue(StockWidgetWorker.shouldAwaitNetwork(online = false, entries = entries))
        assertFalse(StockWidgetWorker.shouldAwaitNetwork(online = true, entries = entries))
    }
}
