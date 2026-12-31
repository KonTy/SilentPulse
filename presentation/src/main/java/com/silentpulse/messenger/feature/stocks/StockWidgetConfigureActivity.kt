package com.silentpulse.messenger.feature.stocks

import android.app.Activity
import android.appwidget.AppWidgetManager
import android.content.DialogInterface
import android.content.Intent
import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.PopupMenu
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.snackbar.Snackbar
import com.silentpulse.messenger.R
import com.silentpulse.messenger.common.base.QkThemedActivity
import com.silentpulse.messenger.common.util.TextViewStyler
import com.silentpulse.messenger.common.util.extensions.limitContentWidth
import com.silentpulse.messenger.common.util.extensions.showKeyboard
import com.silentpulse.messenger.common.widget.QkEditText
import com.silentpulse.messenger.databinding.StockWidgetAppearanceBinding
import com.silentpulse.messenger.databinding.StockWidgetConfigureActivityBinding
import com.silentpulse.messenger.feature.settingsbackup.ImportedWidgetPresets
import dagger.android.AndroidInjection
import timber.log.Timber
import javax.inject.Inject

/** Edits one stock widget. Every change is saved and shown on the widget immediately. */
class StockWidgetConfigureActivity : QkThemedActivity(), StockWatchlistAdapter.Actions {
    @Inject lateinit var textViewStyler: TextViewStyler

    private lateinit var binding: StockWidgetConfigureActivityBinding
    private lateinit var editor: StockWatchlistEditor
    private lateinit var adapter: StockWatchlistAdapter
    private lateinit var form: StockAppearanceForm
    private val preferences by lazy { StockWidgetPreferences(this) }
    private val labels by lazy { StockLabels(this) }
    private var widgetId = AppWidgetManager.INVALID_APPWIDGET_ID
    private var searchHeading: Int? = null
    private var groupDialog: AlertDialog? = null

    private val picker = registerForActivityResult(StockAssetPickerActivity.PickStocks()) { picked ->
        if (picked == null || !::editor.isInitialized) return@registerForActivityResult
        labels.remember(picked)
        editor.select(picked.map { it.symbol }, searchHeading)
        showAndSave()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        AndroidInjection.inject(this)
        super.onCreate(savedInstanceState)
        widgetId = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        if (!StockWidgetProvider.isOwnWidget(this, widgetId)) {
            setResult(RESULT_CANCELED)
            reportInvalidWidget()
            return
        }
        // Leaving in any way places the widget, at first with the last used watchlist.
        placeWidget()
        preferences.ensureConfigured(widgetId)
        StockWidgetProvider.updateWidget(this, widgetId)
        StockWidgetWorker.requestRefresh(this)
        setContentView(R.layout.stock_widget_configure_activity)
        binding = StockWidgetConfigureActivityBinding.bind(findViewById(R.id.stock_configure_root))
        title = getString(R.string.stock_configure_title)
        showBackButton(true)

        val settings = preferences.load(widgetId)!!
        editor = StockWatchlistEditor(StockWatchlist.effectiveGroups(settings))
        savedInstanceState?.getStringArrayList(STATE_ROWS)?.let { editor.restore(StockWatchlistEditor.decode(it)) }
        searchHeading = savedInstanceState?.getInt(STATE_HEADING, -1)?.takeIf { it >= 0 }

        val options = StockWidgetAppearanceBinding.inflate(layoutInflater, binding.stockWatchlist, false)
        form = StockAppearanceForm(options, textViewStyler, colors.theme().theme, ::saveAppearance)
        form.show(StockWidgetAppearance.from(settings))
        options.stockAddGroup.setOnClickListener { askGroupName(null) }
        adapter = StockWatchlistAdapter(labels, this)
        binding.stockWatchlist.adapter = ConcatAdapter(adapter, SingleViewAdapter(options.root))
        binding.stockWatchlist.limitContentWidth()
        binding.stockSearchBar.limitContentWidth()
        binding.stockAddAsset.setOnClickListener { search(null) }
        showRows()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (!::editor.isInitialized) return
        outState.putStringArrayList(STATE_ROWS, editor.encode())
        outState.putInt(STATE_HEADING, searchHeading ?: -1)
    }

    override fun onCreateOptionsMenu(menu: Menu?): Boolean {
        super.onCreateOptionsMenu(menu)
        menu?.add(Menu.NONE, ImportedWidgetPresets.MENU_ID, Menu.NONE, R.string.settings_backup_presets)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId != ImportedWidgetPresets.MENU_ID) return super.onOptionsItemSelected(item)
        if (!::editor.isInitialized) return true
        ImportedWidgetPresets.chooseStock(this) { preset ->
            val appearance = StockWidgetAppearance.from(preset)
            editor.replace(StockWatchlist.effectiveGroups(preset))
            form.show(appearance)
            saveAppearance(appearance)
            showAndSave()
        }
        return true
    }

    private fun search(heading: Int?) {
        searchHeading = heading
        picker.launch(editor.symbols)
    }

    override fun move(from: Int, to: Int) {
        editor.move(from, to)
        adapter.show(editor.rows)
    }

    override fun onMoved() = save()

    override fun remove(position: Int) {
        val before = editor.rows
        val removed = (before[position] as WatchlistRow.Stock).symbol
        editor.remove(position)
        showAndSave()
        offerUndo(getString(R.string.stock_removed, labels.of(removed).name), before)
    }

    override fun addTo(heading: Int) = search(heading)

    override fun showGroupMenu(anchor: View, heading: Int) {
        val group = StockGroup((editor.rows[heading] as WatchlistRow.Group).name, emptyList())
        PopupMenu(this, anchor).apply {
            fun add(title: Int, action: () -> Unit) = menu.add(title).setOnMenuItemClickListener {
                action()
                true
            }
            add(R.string.stock_group_rename) { askGroupName(heading) }
            if (editor.canMoveGroup(heading, -1)) add(R.string.menu_settings_move_up) { moveGroup(heading, -1) }
            if (editor.canMoveGroup(heading, 1)) add(R.string.menu_settings_move_down) { moveGroup(heading, 1) }
            add(R.string.stock_group_line) {
                editor.rename(heading, StockGroup.name(group.displayName, !group.hasSeparator))
                showAndSave()
            }.apply { menu.getItem(menu.size() - 1).setCheckable(true).isChecked = group.hasSeparator }
            add(R.string.stock_group_remove) {
                val before = editor.rows
                editor.remove(heading)
                showAndSave()
                offerUndo(getString(R.string.stock_removed, group.displayName), before)
            }
        }.show()
    }

    private fun moveGroup(heading: Int, step: Int) {
        editor.moveGroup(heading, step)
        showAndSave()
    }

    /** Asks for the name of the group under [heading], or of a new one, which then is ready to be filled. */
    private fun askGroupName(heading: Int?) {
        val current = heading?.let { StockGroup((editor.rows[it] as WatchlistRow.Group).name, emptyList()) }
        val view = layoutInflater.inflate(R.layout.text_input_dialog, null)
        val field = view.findViewById<QkEditText>(R.id.field)
        field.setHint(R.string.stock_group_name)
        field.setText(current?.displayName)
        field.setSelection(field.length())
        groupDialog = AlertDialog.Builder(this)
            .setTitle(if (heading == null) R.string.stock_add_group else R.string.stock_group_rename)
            .setView(view)
            .setNegativeButton(R.string.button_cancel, null)
            .setPositiveButton(R.string.button_save, null)
            .create().apply {
                setOnShowListener {
                    listOf(DialogInterface.BUTTON_NEGATIVE, DialogInterface.BUTTON_POSITIVE).forEach {
                        getButton(it).setTextColor(colors.theme().theme)
                    }
                    getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                        val name = StockGroup.name(field.text.toString().trim(), current?.hasSeparator == true)
                        if (StockWatchlist.validGroupName(name) && field.text.isNotBlank()) {
                            dismiss()
                            saveGroup(heading, name)
                        } else {
                            field.error = getString(R.string.stock_group_invalid)
                        }
                    }
                    field.postDelayed({ field.showKeyboard() }, 100)
                }
                show()
            }
    }

    private fun saveGroup(heading: Int?, name: String) {
        if (heading != null) {
            editor.rename(heading, name)
            showAndSave()
        } else {
            val added = editor.addGroup(name)
            showRows()
            search(added)
        }
    }

    private fun offerUndo(message: String, before: List<WatchlistRow>) {
        Snackbar.make(binding.root, message, UNDO_MILLIS)
            .setAction(R.string.button_undo) {
                editor.restore(before)
                showAndSave()
            }
            .setActionTextColor(colors.theme().theme)
            .show()
    }

    private fun showRows() {
        adapter.show(editor.rows)
        form.setHasGroups(editor.rows.any { it is WatchlistRow.Group })
    }

    private fun showAndSave() {
        showRows()
        save()
    }

    private fun save() {
        if (!checkWidget()) return
        val groups = editor.groups()
        // A widget always has something to show, so an emptied list only counts once it is filled again
        if (groups.isEmpty()) return
        val saved = preferences.load(widgetId) ?: return
        val updated = saved.copy(symbols = StockWatchlist.symbols(groups), groups = groups)
        if (updated == saved) return
        preferences.save(widgetId, updated)
        StockWidgetProvider.updateWidget(this, widgetId)
        if (!saved.symbols.containsAll(updated.symbols)) StockWidgetWorker.requestRefresh(this, widgetId)
    }

    private fun saveAppearance(appearance: StockWidgetAppearance) {
        if (checkWidget() && preferences.updateAppearance(widgetId, appearance)) {
            StockWidgetProvider.updateWidget(this, widgetId)
        }
    }

    private fun placeWidget() {
        setResult(Activity.RESULT_OK, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId))
    }

    override fun onDestroy() {
        groupDialog?.dismiss()
        super.onDestroy()
    }

    private fun checkWidget(): Boolean = StockWidgetProvider.isOwnWidget(this, widgetId).also {
        if (!it) reportInvalidWidget()
    }

    private fun reportInvalidWidget() {
        Timber.w("Cannot configure a missing or unrelated stock widget")
        Toast.makeText(this, R.string.stock_invalid_widget, Toast.LENGTH_LONG).show()
        finish()
    }

    /** Scrolls [view] along with the list above it. */
    private class SingleViewAdapter(private val view: View) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount() = 1
        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) = Unit
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            (view.parent as? ViewGroup)?.removeView(view)
            return object : RecyclerView.ViewHolder(view) {}.apply { setIsRecyclable(false) }
        }
    }

    private companion object {
        const val UNDO_MILLIS = 7_000
        const val STATE_ROWS = "watchlist_rows"
        const val STATE_HEADING = "search_heading"
    }
}
