package com.silentpulse.messenger.feature.stocks

import android.annotation.SuppressLint
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.PopupMenu
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import com.silentpulse.messenger.R

/** Shows the watchlist's rows, which can be dragged into another order or group. */
class StockWatchlistAdapter(
    private val labels: StockLabels,
    private val actions: Actions
) : RecyclerView.Adapter<StockWatchlistAdapter.Holder>() {

    interface Actions {
        /** Moves the row for good only in [onMoved]; until then it may be called for every step of a drag. */
        fun move(from: Int, to: Int)
        fun onMoved()
        fun remove(position: Int)
        fun addTo(heading: Int)
        fun showGroupMenu(anchor: View, heading: Int)
    }

    private var rows: List<WatchlistRow> = emptyList()

    private val touchHelper = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(
        ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0
    ) {
        private var moved = false

        override fun getMovementFlags(recyclerView: RecyclerView, holder: RecyclerView.ViewHolder) =
            if (holder.bindingAdapter === this@StockWatchlistAdapter &&
                rows.getOrNull(holder.bindingAdapterPosition) is WatchlistRow.Stock
            ) super.getMovementFlags(recyclerView, holder) else 0

        override fun onMove(
            recyclerView: RecyclerView, holder: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder
        ): Boolean {
            if (target.bindingAdapter !== this@StockWatchlistAdapter) return false
            val from = holder.bindingAdapterPosition
            val to = target.bindingAdapterPosition
            if (from !in rows.indices || to !in rows.indices) return false
            actions.move(from, to)
            moved = true
            return true
        }

        override fun onSwiped(holder: RecyclerView.ViewHolder, direction: Int) = Unit

        override fun clearView(recyclerView: RecyclerView, holder: RecyclerView.ViewHolder) {
            super.clearView(recyclerView, holder)
            if (moved) actions.onMoved()
            moved = false
        }
    })

    fun show(updated: List<WatchlistRow>) {
        val previous = rows
        rows = updated
        if (previous.isEmpty() != updated.isEmpty()) {
            // The hint for an empty list takes a place of its own
            notifyItemRangeRemoved(0, maxOf(1, previous.size))
            notifyItemRangeInserted(0, maxOf(1, updated.size))
            return
        }
        DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize() = previous.size
            override fun getNewListSize() = updated.size
            override fun areItemsTheSame(old: Int, new: Int) = previous[old] == updated[new]
            override fun areContentsTheSame(old: Int, new: Int) = true
        }).dispatchUpdatesTo(this)
    }

    override fun onAttachedToRecyclerView(recyclerView: RecyclerView) = touchHelper.attachToRecyclerView(recyclerView)

    override fun getItemCount() = maxOf(1, rows.size)

    override fun getItemViewType(position: Int) = when (rows.getOrNull(position)) {
        is WatchlistRow.Group -> R.layout.stock_watchlist_group
        is WatchlistRow.Stock -> R.layout.stock_watchlist_item
        null -> R.layout.stock_watchlist_empty
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val holder = Holder(LayoutInflater.from(parent.context).inflate(viewType, parent, false))
        fun onClick(id: Int, action: (View, Int) -> Unit) = holder.itemView.findViewById<View>(id)?.setOnClickListener {
            val position = holder.bindingAdapterPosition
            if (position in rows.indices) action(it, position)
        }
        onClick(R.id.remove) { _, position -> actions.remove(position) }
        onClick(R.id.add) { _, position -> actions.addTo(position) }
        onClick(R.id.more, actions::showGroupMenu)
        // Dragging swallows touches, so this serves keyboards, switches and screen readers
        onClick(R.id.drag, ::showMoveMenu)
        holder.itemView.findViewById<View>(R.id.drag)?.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN) touchHelper.startDrag(holder)
            false
        }
        return holder
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val view = holder.itemView
        when (val row = rows.getOrNull(position)) {
            is WatchlistRow.Group -> {
                val name = StockGroup(row.name, emptyList()).displayName
                view.findViewById<TextView>(R.id.title).text = name
                view.findViewById<View>(R.id.add).contentDescription =
                    view.context.getString(R.string.stock_group_add_to, name)
                view.findViewById<View>(R.id.more).contentDescription =
                    view.context.getString(R.string.stock_group_options, name)
            }
            is WatchlistRow.Stock -> {
                val stock = labels.of(row.symbol)
                view.findViewById<TextView>(R.id.title).text = stock.name
                view.findViewById<TextView>(R.id.subtitle).text = StockLabels.details(view.context, stock)
                view.findViewById<View>(R.id.remove).contentDescription =
                    view.context.getString(R.string.stock_remove, stock.name)
                view.findViewById<View>(R.id.drag).contentDescription =
                    view.context.getString(R.string.menu_settings_drag, stock.name)
            }
            null -> Unit
        }
    }

    private fun showMoveMenu(anchor: View, position: Int) {
        PopupMenu(anchor.context, anchor).apply {
            fun add(title: Int, to: Int) = menu.add(title).setOnMenuItemClickListener {
                actions.move(position, to)
                actions.onMoved()
                true
            }
            if (position > 0) add(R.string.menu_settings_move_up, position - 1)
            if (position < rows.lastIndex) add(R.string.menu_settings_move_down, position + 1)
        }.show()
    }

    class Holder(view: View) : RecyclerView.ViewHolder(view)
}
