package com.silentpulse.messenger.feature.stocks

import com.silentpulse.messenger.feature.stocks.data.StockHttpStatusException
import com.silentpulse.messenger.feature.stocks.data.StockQuote
import com.silentpulse.messenger.feature.stocks.data.StockResponseException
import java.io.IOException
import java.util.concurrent.CancellationException

/**
 * [retryable] failures mean the provider could not be reached or answered from its side (offline,
 * DNS, TLS, timeouts, blocking, rate limits, 5xx). Such a watchlist may be saved unverified: [verified] holds
 * every quote confirmed before the failure. Other failures reject the ticker itself.
 */
class StockVerificationException(
    val symbol: String,
    cause: IOException,
    val retryable: Boolean = false,
    val verified: Map<String, StockQuote> = emptyMap()
) : IOException("Stock verification failed", cause)

class StockWatchlistVerifier(private val fetch: (String) -> StockQuote) {
    fun verify(
        symbols: List<String>,
        existing: Map<String, StockQuote> = emptyMap(),
        beforeFetch: (String, Int, Int) -> Unit = { _, _, _ -> }
    ): Map<String, StockQuote> {
        val result = linkedMapOf<String, StockQuote>()
        val unique = symbols.distinct()
        for ((index, symbol) in unique.withIndex()) {
            beforeFetch(symbol, index + 1, unique.size)
            val quote = existing[symbol] ?: try {
                fetch(symbol)
            } catch (failure: IOException) {
                if (Thread.currentThread().isInterrupted) {
                    throw CancellationException("Stock verification interrupted").apply { initCause(failure) }
                }
                // Stop at the first unreachable request: offline, every further request would only wait too.
                val retryable = isRetryable(failure)
                val verified = if (retryable) unique.mapNotNull { s -> (result[s] ?: existing[s])?.let { s to it } }.toMap()
                else emptyMap()
                throw StockVerificationException(symbol, failure, retryable, verified)
            }
            if (quote.symbol != symbol) throw StockVerificationException(symbol, IOException("Mismatched instrument"))
            result[symbol] = quote
        }
        return result
    }

    companion object {
        internal fun isRetryable(failure: IOException): Boolean = when (failure) {
            is StockResponseException -> false
            is StockHttpStatusException -> failure.code != 404
            else -> true
        }
    }
}

/** What an unverified save stores: confirmed quotes are cached, the rest wait for the widget worker. */
object StockUnverifiedSave {
    data class Plan(val fetched: Set<String>, val unverified: List<String>)

    fun plan(symbols: List<String>, existing: Set<String>, verified: Map<String, StockQuote>): Plan = Plan(
        fetched = verified.keys.filterNotTo(LinkedHashSet()) { it in existing },
        unverified = symbols.distinct().filterNot(verified::containsKey)
    )
}
