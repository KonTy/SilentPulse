package com.silentpulse.messenger.feature.stocks

import java.util.Locale

/** Matches what someone types against names and tickers, also half-typed or with a typing mistake. */
internal object StockTextMatch {
    private val separators = Regex("[^\\p{L}\\p{N}&=.^-]+")

    fun words(text: String): List<String> = text.lowercase(Locale.ROOT).split(separators)
        .map { it.trimStart('^', '-', '.') }.filter(String::isNotEmpty)

    fun startsWords(terms: List<String>, words: List<String>): Boolean =
        terms.all { term -> words.any { it.startsWith(term) } }

    fun resembles(terms: List<String>, words: List<String>): Boolean =
        terms.all { term -> words.any { it.startsWith(term) || distance(term, it) <= allowedMistakes(term) } }

    private fun allowedMistakes(term: String) = when {
        term.length < 4 || term.none(Char::isLetter) -> 0
        term.length < 7 -> 1
        else -> 2
    }

    /** Letters to add, remove, replace or swap with their neighbour to turn [a] into [b]. */
    internal fun distance(a: String, b: String): Int {
        val rows = Array(a.length + 1) { IntArray(b.length + 1) }
        for (i in 0..a.length) rows[i][0] = i
        for (j in 0..b.length) rows[0][j] = j
        for (i in 1..a.length) for (j in 1..b.length) {
            val replaced = rows[i - 1][j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1
            rows[i][j] = minOf(rows[i - 1][j] + 1, rows[i][j - 1] + 1, replaced)
            if (i > 1 && j > 1 && a[i - 1] == b[j - 2] && a[i - 2] == b[j - 1]) {
                rows[i][j] = minOf(rows[i][j], rows[i - 2][j - 2] + 1)
            }
        }
        return rows[a.length][b.length]
    }
}
