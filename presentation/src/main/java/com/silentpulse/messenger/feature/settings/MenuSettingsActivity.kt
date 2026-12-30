package com.silentpulse.messenger.feature.settings

import android.annotation.SuppressLint
import android.os.Bundle
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.isVisible
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import com.silentpulse.messenger.R
import com.silentpulse.messenger.common.base.QkThemedActivity
import com.silentpulse.messenger.feature.main.MenuEntry
import com.silentpulse.messenger.feature.main.MenuLayout
import dagger.android.AndroidInjection

/** Chooses and orders the bottom bar's icons. Every change is saved and applied immediately. */
class MenuSettingsActivity : QkThemedActivity() {

    // Null marks the heading that separates the bar's entries from the rest.
    private val rows = mutableListOf<MenuEntry?>()
    private val adapter = Adapter()
    private var barWasFull = false
    private val touchHelper = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(
        ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0
    ) {
        override fun isLongPressDragEnabled() = true

        override fun getMovementFlags(recyclerView: RecyclerView, holder: RecyclerView.ViewHolder) =
            if (rows.getOrNull(holder.bindingAdapterPosition) == null) 0 else super.getMovementFlags(recyclerView, holder)

        override fun onMove(
            recyclerView: RecyclerView, holder: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder
        ): Boolean {
            val from = holder.bindingAdapterPosition
            val to = target.bindingAdapterPosition
            return from >= 0 && to >= 0 && move(from, to)
        }

        override fun onSwiped(holder: RecyclerView.ViewHolder, direction: Int) = Unit

        override fun clearView(recyclerView: RecyclerView, holder: RecyclerView.ViewHolder) {
            super.clearView(recyclerView, holder)
            if (barWasFull) showBarFull()
            barWasFull = false
        }
    })

    override fun onCreate(savedInstanceState: Bundle?) {
        AndroidInjection.inject(this)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.menu_settings_activity)
        title = getString(R.string.menu_settings_title)
        showBackButton(true)
        show(MenuLayout.decode(prefs.menuLayout.get()))
        findViewById<RecyclerView>(R.id.menuEntries).let { list ->
            list.adapter = adapter
            touchHelper.attachToRecyclerView(list)
        }
        findViewById<View>(R.id.reset).setOnClickListener { save(MenuLayout.DEFAULT) }
    }

    private fun current(): MenuLayout {
        val divider = rows.indexOf(null)
        return MenuLayout.of(rows.take(divider).filterNotNull(), rows.drop(divider).filterNotNull())
    }

    /** Saves every step, so leaving or rotating mid-drag cannot lose it. */
    private fun move(from: Int, to: Int): Boolean {
        val divider = rows.indexOf(null)
        if (from > divider && to <= divider && divider >= MenuLayout.MAX_BAR) {
            barWasFull = true
            return false
        }
        rows.add(to, rows.removeAt(from))
        prefs.menuLayout.set(current().encode())
        adapter.notifyItemMoved(from, to)
        // The payload keeps the dragged view, while its add or remove button follows its new section
        adapter.notifyItemChanged(to, Unit)
        return true
    }

    private fun showMoveMenu(anchor: View, holder: RecyclerView.ViewHolder) {
        val from = holder.bindingAdapterPosition
        val entry = rows.getOrNull(from) ?: return
        PopupMenu(this, anchor).apply {
            if (from > 0) menu.add(R.string.menu_settings_move_up).setOnMenuItemClickListener { moveBy(anchor, entry, -1) }
            if (from < rows.lastIndex) {
                menu.add(R.string.menu_settings_move_down).setOnMenuItemClickListener { moveBy(anchor, entry, 1) }
            }
        }.show()
    }

    private fun moveBy(anchor: View, entry: MenuEntry, step: Int): Boolean {
        val from = rows.indexOf(entry)
        val to = from + step
        if (to !in rows.indices) return true
        if (move(from, to)) {
            val layout = current()
            val section = if (entry in layout.bar) layout.bar else layout.more
            anchor.announceForAccessibility(getString(
                R.string.menu_settings_moved, getString(entry.title), section.indexOf(entry) + 1, section.size
            ))
        } else {
            barWasFull = false
            showBarFull()
        }
        return true
    }

    private fun showBarFull() {
        Toast.makeText(this, getString(R.string.menu_settings_full, MenuLayout.MAX_BAR), Toast.LENGTH_LONG).show()
    }

    private fun save(layout: MenuLayout) {
        prefs.menuLayout.set(layout.encode())
        show(layout)
    }

    @SuppressLint("NotifyDataSetChanged")
    private fun show(layout: MenuLayout) {
        rows.clear()
        rows += layout.bar
        rows += null
        rows += layout.more
        adapter.notifyDataSetChanged()
    }

    private fun toggle(entry: MenuEntry) {
        val layout = current()
        when {
            entry in layout.bar -> save(MenuLayout.of(layout.bar - entry, listOf(entry) + layout.more))
            layout.bar.size < MenuLayout.MAX_BAR -> save(MenuLayout.of(layout.bar + entry, layout.more))
            else -> showBarFull()
        }
    }

    private class Holder(view: View) : RecyclerView.ViewHolder(view)

    private inner class Adapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount() = rows.size

        override fun getItemViewType(position: Int) =
            if (rows[position] == null) R.layout.menu_settings_heading else R.layout.menu_settings_item

        @SuppressLint("ClickableViewAccessibility")
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val holder = Holder(LayoutInflater.from(parent.context).inflate(viewType, parent, false))
            holder.itemView.findViewById<View>(R.id.drag)?.let { drag ->
                drag.setOnTouchListener { _, event ->
                    if (event.actionMasked == MotionEvent.ACTION_DOWN) touchHelper.startDrag(holder)
                    false
                }
                // Dragging swallows touches, so this serves keyboards, switches and screen readers
                drag.setOnClickListener { showMoveMenu(drag, holder) }
            }
            holder.itemView.findViewById<View>(R.id.toggle)?.setOnClickListener {
                rows.getOrNull(holder.bindingAdapterPosition)?.let(::toggle)
            }
            return holder
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val entry = rows[position] ?: return
            val inBar = position < rows.indexOf(null)
            holder.itemView.findViewById<ImageView>(R.id.icon).setImageResource(entry.icon)
            holder.itemView.findViewById<TextView>(R.id.title).setText(entry.title)
            holder.itemView.findViewById<View>(R.id.drag).contentDescription =
                getString(R.string.menu_settings_drag, getString(entry.title))
            holder.itemView.findViewById<ImageView>(R.id.toggle).apply {
                setImageResource(if (inBar) R.drawable.ic_remove_black_24dp else R.drawable.ic_add_black_24dp)
                contentDescription = getString(
                    if (inBar) R.string.menu_settings_remove else R.string.menu_settings_add, getString(entry.title)
                )
                isVisible = true
            }
        }
    }
}
