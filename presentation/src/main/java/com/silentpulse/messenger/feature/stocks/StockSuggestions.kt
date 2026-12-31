package com.silentpulse.messenger.feature.stocks

import com.silentpulse.messenger.feature.stocks.data.StockSearchResult

/** Combines the built-in names, which appear at once, with Yahoo's answer into one list of choices. */
class StockSuggestions(private val label: (Int) -> String) {
    private var online = emptyList<StockSearchResult>()

    fun setOnline(results: List<StockSearchResult>) {
        online = results
    }

    /** Until the answer to [query] arrives, only those earlier online results that still fit it are kept. */
    fun whileTyping(query: String): List<StockSearchResult> {
        val terms = StockTextMatch.words(query)
        online = if (terms.isEmpty()) emptyList() else online.filter {
            StockTextMatch.startsWords(terms, StockTextMatch.words("${it.symbol} ${it.name}"))
        }
        return forQuery(query)
    }

    fun forQuery(query: String): List<StockSearchResult> {
        val ticker = query.trim().removePrefix("$")
        val details = online.associateBy { it.symbol }
        val local = StockAssets.search(query, label).map { asset ->
            val found = details[asset.symbol]
            StockSearchResult(asset.symbol, label(asset.label), found?.exchange.orEmpty(), found?.type.orEmpty())
        }
        return (local + online).distinctBy { it.symbol }.sortedBy {
            when {
                StockAssets.isAlias(query, it.symbol) -> 0
                it.symbol.equals(ticker, ignoreCase = true) -> 1
                stockFutures.containsMatchIn(it.name) -> 3
                else -> 2
            }
        }
    }

    private companion object {
        /** Yahoo lists futures on a single company before that company's other listings and funds. */
        val stockFutures = Regex("\\bstock futu", RegexOption.IGNORE_CASE)
    }
}
