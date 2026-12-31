package com.silentpulse.messenger.feature.stocks

import android.content.Context
import com.silentpulse.messenger.R
import com.silentpulse.messenger.feature.stocks.data.StockSearchResult

/** Readable names for tickers, from the built-in list, earlier quotes and [remember]ed search results. */
class StockLabels(private val context: Context) {
    private val cache = StockQuoteCache(context)
    private val known = mutableMapOf<String, StockSearchResult>()

    fun of(symbol: String): StockSearchResult = known.getOrPut(symbol) {
        val quote = cache.load(symbol).quote
        val builtIn = StockAssets.entries.find { it.symbol == symbol }?.let { context.getString(it.label) }
        StockSearchResult(symbol, builtIn ?: quote?.name ?: symbol, quote?.exchange.orEmpty())
    }

    fun remember(results: List<StockSearchResult>) = results.associateByTo(known) { it.symbol }

    companion object {
        fun details(context: Context, stock: StockSearchResult): String {
            val type = if (stock.type.equals("equity", true)) context.getString(R.string.stock_type_equity) else stock.type
            return listOf(stock.symbol, type, stock.exchange).filter(String::isNotEmpty).joinToString(" · ")
        }
    }
}
