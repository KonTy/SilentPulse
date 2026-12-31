package com.silentpulse.messenger.feature.stocks

sealed class WatchlistRow {
    data class Group(val name: String) : WatchlistRow()
    data class Stock(val symbol: String) : WatchlistRow()
}

/** The watchlist as the rows on screen: each group's heading is followed by its stocks. */
class StockWatchlistEditor(groups: List<StockGroup>) {
    var rows: List<WatchlistRow> = toRows(groups)
        private set

    val symbols: List<String> get() = rows.filterIsInstance<WatchlistRow.Stock>().map { it.symbol }.distinct()

    /** Leaves out groups that are still empty. */
    fun groups(): List<StockGroup> = sections().map { (name, stocks) -> StockGroup(name, stocks.distinct()) }
        .filter { it.symbols.isNotEmpty() }

    fun replace(groups: List<StockGroup>) = restore(toRows(groups))

    fun restore(saved: List<WatchlistRow>) {
        rows = saved
    }

    fun move(from: Int, to: Int) = edit { add(to, removeAt(from)) }

    /** Removes one row. The stocks of a removed heading join the group above. */
    fun remove(index: Int) = edit { removeAt(index) }

    /** Returns the position of the new heading. */
    fun addGroup(name: String): Int {
        edit { add(WatchlistRow.Group(name)) }
        return rows.lastIndex
    }

    fun rename(heading: Int, name: String) = edit { set(heading, WatchlistRow.Group(name)) }

    fun canMoveGroup(heading: Int, step: Int): Boolean {
        val headings = headings()
        return headings.indexOf(heading) + step in headings.indices
    }

    /** Swaps a whole group with the named group before or after it. */
    fun moveGroup(heading: Int, step: Int) {
        if (!canMoveGroup(heading, step)) return
        val headings = headings()
        val first = minOf(headings.indexOf(heading), headings.indexOf(heading) + step)
        val start = headings[first]
        val middle = headings[first + 1]
        val end = headings.getOrElse(first + 2) { rows.size }
        rows = rows.subList(0, start) + rows.subList(middle, end) + rows.subList(start, middle) +
            rows.subList(end, rows.size)
    }

    /** Makes the list contain exactly [selection]; new stocks go to the end of the group under [heading]. */
    fun select(selection: List<String>, heading: Int? = null) {
        val added = selection.distinct() - symbols.toSet()
        val end = heading?.takeIf { it in rows.indices }
            ?.let { start -> headings().firstOrNull { it > start } } ?: rows.size
        rows = (rows.subList(0, end) + added.map(WatchlistRow::Stock) + rows.subList(end, rows.size))
            .filter { it !is WatchlistRow.Stock || it.symbol in selection }
    }

    /** Keeps empty groups too, unlike [groups]. */
    fun encode(): ArrayList<String> = rows.mapTo(ArrayList()) {
        when (it) {
            is WatchlistRow.Group -> "[${it.name}]"
            is WatchlistRow.Stock -> it.symbol
        }
    }

    private fun edit(change: MutableList<WatchlistRow>.() -> Unit) {
        rows = rows.toMutableList().apply(change)
    }

    private fun headings() = rows.indices.filter { rows[it] is WatchlistRow.Group }

    private fun sections(): List<Pair<String, List<String>>> {
        val result = mutableListOf("" to mutableListOf<String>())
        rows.forEach {
            when (it) {
                is WatchlistRow.Group -> result += it.name to mutableListOf()
                is WatchlistRow.Stock -> result.last().second += it.symbol
            }
        }
        return result
    }

    companion object {
        fun decode(saved: List<String>): List<WatchlistRow> = saved.map {
            if (it.startsWith("[")) WatchlistRow.Group(it.substring(1, it.lastIndex)) else WatchlistRow.Stock(it)
        }

        private fun toRows(groups: List<StockGroup>): List<WatchlistRow> = groups.flatMap { group ->
            listOfNotNull(group.name.takeIf(String::isNotEmpty)?.let(WatchlistRow::Group)) +
                group.symbols.map(WatchlistRow::Stock)
        }
    }
}
