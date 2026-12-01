package com.silentpulse.messenger.feature.stocks

import com.silentpulse.messenger.feature.stocks.data.StockHttpStatusException
import com.silentpulse.messenger.feature.stocks.data.StockQuote
import com.silentpulse.messenger.feature.stocks.data.StockResponseException
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.UnknownHostException
import java.util.concurrent.CancellationException

class StockWatchlistVerifierTest {
    private fun quote(symbol: String) = StockQuote(symbol, symbol, "USD", 10.0, 9.0, 1_000, emptyList())

    @Test
    fun `new symbols are verified once and existing verified symbols are not re-requested`() {
        val fetched = mutableListOf<String>()
        val result = StockWatchlistVerifier { fetched.add(it); quote(it) }
            .verify(listOf("AAPL", "GC=F", "GC=F"), mapOf("AAPL" to quote("AAPL")))
        assertEquals(listOf("GC=F"), fetched)
        assertEquals(setOf("AAPL", "GC=F"), result.keys)
    }

    @Test
    fun `unavailable or unknown symbol rejects the complete verification result`() {
        val failure = assertThrows(StockVerificationException::class.java) {
            StockWatchlistVerifier { if (it == "BAD") throw IOException() else quote(it) }
                .verify(listOf("AAPL", "BAD"))
        }
        assertEquals("BAD", failure.symbol)
    }

    @Test
    fun `cancellation does not turn into an invalid ticker or continue requests`() {
        var requests = 0
        assertThrows(CancellationException::class.java) {
            StockWatchlistVerifier { requests++; quote(it) }.verify(listOf("AAPL")) { _, _, _ ->
                throw CancellationException()
            }
        }
        assertEquals(0, requests)
    }

    @Test
    fun `response for a different instrument is rejected`() {
        assertThrows(StockVerificationException::class.java) {
            StockWatchlistVerifier { quote("MSFT") }.verify(listOf("AAPL"))
        }
    }

    @Test
    fun `offline failure is retryable, stops requesting and keeps every quote confirmed so far`() {
        val fetched = mutableListOf<String>()
        val failure = assertThrows(StockVerificationException::class.java) {
            StockWatchlistVerifier {
                fetched.add(it)
                if (it == "MSFT") throw UnknownHostException("query1.finance.yahoo.com") else quote(it)
            }.verify(listOf("AAPL", "MSFT", "BND", "GC=F"), mapOf("GC=F" to quote("GC=F")))
        }
        assertTrue(failure.retryable)
        assertEquals("MSFT", failure.symbol)
        assertEquals(listOf("AAPL", "MSFT"), fetched)
        assertEquals(setOf("AAPL", "GC=F"), failure.verified.keys)
    }

    @Test
    fun `only an unknown ticker or invalid quote rejects the watchlist outright`() {
        fun retryable(error: IOException) = assertThrows(StockVerificationException::class.java) {
            StockWatchlistVerifier { throw error }.verify(listOf("AAPL"))
        }.retryable
        assertFalse(retryable(StockHttpStatusException(404)))
        assertFalse(retryable(StockResponseException()))
        listOf(401, 403, 429, 500, 503).forEach { assertTrue("HTTP $it", retryable(StockHttpStatusException(it))) }
        assertTrue(retryable(IOException("Connection refused")))
    }

    @Test
    fun `unverified save caches only newly fetched quotes and lists the symbols still to verify`() {
        val plan = StockUnverifiedSave.plan(
            listOf("AAPL", "MSFT", "GC=F", "MSFT"), existing = setOf("GC=F"),
            verified = mapOf("AAPL" to quote("AAPL"), "GC=F" to quote("GC=F"))
        )
        assertEquals(setOf("AAPL"), plan.fetched)
        assertEquals(listOf("MSFT"), plan.unverified)
    }

    @Test
    fun `first-run widget added offline is saved, configured and waits for the network`() {
        val store = StockTestStore()
        val groups = StockWatchlist.parse(StockWatchlist.DEFAULT)!!
        val failure = assertThrows(StockVerificationException::class.java) {
            StockWatchlistVerifier { throw UnknownHostException() }.verify(StockWatchlist.symbols(groups))
        }
        assertTrue(failure.retryable)
        store.widgets.save(7, StockWidgetSettings(StockWatchlist.symbols(groups), groups = groups))
        val saved = store.widgets.load(7)!!
        assertEquals(listOf("AAPL", "MSFT", "GC=F", "CL=F", "BND"), saved.symbols)
        val entries = saved.symbols.map(store.cache::load)
        assertEquals(StockWidgetStatus.WAITING_FOR_NETWORK, StockWidgetDisplay.status(true, entries, online = false))
        assertTrue(StockWidgetWorker.shouldAwaitNetwork(online = false, entries = entries))
        assertFalse(StockWidgetWorker.shouldAwaitNetwork(online = true, entries = entries))
    }
}
