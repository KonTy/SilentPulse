package com.silentpulse.messenger.feature.stocks

import com.silentpulse.messenger.R
import com.silentpulse.messenger.feature.stocks.data.StockSearchResult
import org.junit.Assert.*
import org.junit.Test

class StockSuggestionsTest {
    private val suggestions = StockSuggestions { if (it == R.string.stock_asset_gold) "Gold futures" else "" }

    private fun online(vararg stocks: Pair<String, String>) =
        suggestions.setOnline(stocks.map { (symbol, name) -> StockSearchResult(symbol, name, "NYSE", "Equity") })

    private fun List<StockSearchResult>.symbols() = map { it.symbol }

    @Test
    fun `the commodity comes before a company whose ticker is the same word`() {
        online("GOLD" to "Gold.com, Inc.", "GC=F" to "Gold Feb 27", "GLD" to "SPDR Gold Shares")
        val found = suggestions.forQuery("gold")
        assertEquals(listOf("GC=F", "GOLD", "GLD"), found.symbols())
        assertEquals(StockSearchResult("GC=F", "Gold futures", "NYSE", "Equity"), found.first())
    }

    @Test
    fun `an exact ticker comes before other matches`() {
        online("TSLA" to "Tesla, Inc.", "T" to "AT&T Inc.")
        assertEquals("T", suggestions.forQuery("t").first().symbol)
    }

    @Test
    fun `futures on a single company come last`() {
        online("TSLA" to "Tesla, Inc.", "XTSLA=F" to "Micro Tesla Inc Stock Futures,M", "TSLA.TO" to "Tesla, Inc.")
        assertEquals(listOf("TSLA", "TSLA.TO", "XTSLA=F"), suggestions.forQuery("tesla").symbols())
    }

    @Test
    fun `online results that fit stay visible while typing on`() {
        online("F" to "Ford Motor Company", "FSLR" to "First Solar, Inc.")
        assertEquals(listOf("F"), suggestions.whileTyping("for").symbols())
        assertTrue(suggestions.whileTyping("forx").isEmpty())
    }

    @Test
    fun `an empty search shows every built-in choice`() {
        online("F" to "Ford Motor Company")
        assertEquals(StockAssets.entries.map { it.symbol }, suggestions.whileTyping("").symbols())
    }
}
