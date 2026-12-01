package com.silentpulse.messenger.feature.stocks

import com.silentpulse.messenger.feature.stocks.data.StockHttpStatusException
import com.silentpulse.messenger.feature.stocks.data.StockQuote
import com.silentpulse.messenger.feature.stocks.data.StockResponseException
import java.io.IOException
import java.util.concurrent.CancellationException

/**
 * [retryable] failures mean the provider could not be reached or answered from its side (offline,
 * DNS, TLS, timeouts, blocking, rate limits, 5xx); they say nothing about the ticker. Other failures reject it.
 */
class StockVerificationException(
    val symbol: String,
    cause: IOException,
    val retryable: Boolean = false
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
                throw StockVerificationException(symbol, failure, isRetryable(failure))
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

enum class StockVerificationFailureAction { ADD_EMPTY, KEEP_EXISTING, REJECT_TICKER }

/**
 * Adding the widget never depends on the network: the configure screen places it from the start and an
 * unreachable quote service leaves a new widget with no stocks saved, or an existing watchlist unchanged.
 */
object StockWidgetConfigureFlow {
    fun placesWidgetOnExit(ownWidget: Boolean): Boolean = ownWidget

    fun onVerificationFailure(failure: StockVerificationException, configured: Boolean) = when {
        !failure.retryable -> StockVerificationFailureAction.REJECT_TICKER
        configured -> StockVerificationFailureAction.KEEP_EXISTING
        else -> StockVerificationFailureAction.ADD_EMPTY
    }
}
