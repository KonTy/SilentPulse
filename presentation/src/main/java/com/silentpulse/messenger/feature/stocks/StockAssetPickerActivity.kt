package com.silentpulse.messenger.feature.stocks

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContract
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import com.silentpulse.messenger.R
import com.silentpulse.messenger.common.base.QkThemedActivity
import com.silentpulse.messenger.common.util.extensions.dpToPx
import com.silentpulse.messenger.common.util.extensions.hideKeyboard
import com.silentpulse.messenger.common.util.extensions.limitContentWidth
import com.silentpulse.messenger.common.util.extensions.resolveThemeColor
import com.silentpulse.messenger.common.util.extensions.setBackgroundTint
import com.silentpulse.messenger.common.util.extensions.setTint
import com.silentpulse.messenger.common.util.extensions.showKeyboard
import com.silentpulse.messenger.databinding.StockAssetPickerActivityBinding
import com.silentpulse.messenger.feature.stocks.data.StockSearchResult
import com.silentpulse.messenger.feature.stocks.data.YahooStockSearch
import dagger.android.AndroidInjection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import timber.log.Timber
import java.io.IOException

/** Finds stocks, funds, commodities and more while typing. Tapping a result adds it, tapping it again removes it. */
class StockAssetPickerActivity : QkThemedActivity() {
    private lateinit var binding: StockAssetPickerActivityBinding
    private val adapter = ResultAdapter()
    private val suggestions by lazy { StockSuggestions(::getString) }
    private val selected = linkedMapOf<String, StockSearchResult>()
    private var searchJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        AndroidInjection.inject(this)
        super.onCreate(savedInstanceState)
        (savedInstanceState ?: intent.extras)?.let(::readStocks)?.associateByTo(selected) { it.symbol }
        reportSelection()
        setContentView(R.layout.stock_asset_picker_activity)
        binding = StockAssetPickerActivityBinding.bind(findViewById(R.id.stock_asset_picker_root))
        title = ""
        showBackButton(true)

        listOf(binding.stockAssetList, binding.stockPickerFooter, binding.stockSearchStatus).forEach { it.limitContentWidth() }
        binding.stockSearchProgress.setTint(colors.theme().theme)
        binding.stockAssetList.adapter = adapter
        binding.stockAssetList.itemAnimator = null
        binding.stockAssetSearch.doAfterTextChanged { search() }
        binding.stockAssetSearch.setOnEditorActionListener { _, action, _ ->
            (action == EditorInfo.IME_ACTION_SEARCH).also { if (it) binding.stockAssetSearch.hideKeyboard() }
        }
        binding.stockSearchClear.setOnClickListener {
            binding.stockAssetSearch.text.clear()
            binding.stockAssetSearch.showKeyboard()
        }
        binding.stockPickerDone.setOnClickListener { finish() }
        binding.root.addOnLayoutChangeListener { root, _, top, _, bottom, _, _, _, _ ->
            // With the keyboard open in landscape, every bit of height is needed for the results
            val roomy = bottom - top >= MIN_HEIGHT_FOR_FOOTER_DP.dpToPx(this)
            if (binding.stockPickerFooter.isVisible != roomy) root.post { binding.stockPickerFooter.isVisible = roomy }
        }
        binding.stockAssetSearch.requestFocus()
        search()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        writeStocks(selected.values) { key, values -> outState.putStringArray(key, values) }
    }

    private fun search() {
        searchJob?.cancel()
        val query = binding.stockAssetSearch.text.toString().trim()
        val searchable = YahooStockSearch.validQuery(query)
        binding.stockSearchClear.isVisible = binding.stockAssetSearch.length() > 0
        binding.stockSearchProgress.isVisible = searchable
        binding.stockSearchStatus.isVisible = !searchable
        binding.stockSearchStatus.setText(R.string.stock_search_popular)
        show(suggestions.whileTyping(query))
        if (!searchable) return
        searchJob = lifecycleScope.launch {
            delay(TYPING_PAUSE_MILLIS)
            try {
                suggestions.setOnline(runInterruptible(Dispatchers.IO) { YahooStockSearch().search(query) })
                val found = suggestions.forQuery(query)
                show(found)
                showStatus(if (found.isEmpty()) getString(R.string.stock_search_nothing, query) else null)
            } catch (_: IOException) {
                ensureActive()
                Timber.w("Online stock lookup unavailable")
                showStatus(getString(R.string.stock_search_offline))
            }
        }
    }

    private fun showStatus(message: String?) {
        binding.stockSearchProgress.isVisible = false
        binding.stockSearchStatus.isVisible = message != null
        binding.stockSearchStatus.text = message
    }

    private fun show(results: List<StockSearchResult>) {
        adapter.show(results)
        binding.stockAssetList.scrollToPosition(0)
    }

    private fun toggle(stock: StockSearchResult) {
        if (selected.remove(stock.symbol) == null) selected[stock.symbol] = stock
        reportSelection()
    }

    /** Reports every tap, so that leaving with Back keeps the choices too. */
    private fun reportSelection() {
        setResult(Activity.RESULT_OK, Intent().apply {
            writeStocks(selected.values) { key, values -> putExtra(key, values) }
        })
    }

    private inner class ResultAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        private var results = emptyList<StockSearchResult>()

        fun show(updated: List<StockSearchResult>) {
            if (updated == results) return
            results = updated
            @Suppress("NotifyDataSetChanged")
            notifyDataSetChanged()
        }

        override fun getItemCount() = results.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val view = LayoutInflater.from(parent.context).inflate(R.layout.stock_asset_item, parent, false)
            val holder = object : RecyclerView.ViewHolder(view) {}
            view.setOnClickListener {
                val position = holder.bindingAdapterPosition
                results.getOrNull(position)?.let {
                    toggle(it)
                    notifyItemChanged(position)
                }
            }
            ViewCompat.setAccessibilityDelegate(view, object : AccessibilityDelegateCompat() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = CheckBox::class.java.name
                    info.isCheckable = true
                    info.isChecked = results.getOrNull(holder.bindingAdapterPosition)?.symbol in selected
                }
            })
            return holder
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val stock = results[position]
            val chosen = stock.symbol in selected
            val theme = colors.theme()
            holder.itemView.findViewById<TextView>(R.id.title).text = stock.name
            holder.itemView.findViewById<TextView>(R.id.subtitle).text = StockLabels.details(holder.itemView.context, stock)
            holder.itemView.findViewById<ImageView>(R.id.check).apply {
                setImageResource(if (chosen) R.drawable.ic_check_white_24dp else R.drawable.ic_add_black_24dp)
                setTint(if (chosen) theme.textPrimary else resolveThemeColor(android.R.attr.textColorSecondary))
                setBackgroundTint(if (chosen) theme.theme else resolveThemeColor(R.attr.bubbleColor))
            }
        }
    }

    /** Takes the tickers already in the watchlist and returns the complete new selection. */
    class PickStocks : ActivityResultContract<List<String>, List<StockSearchResult>?>() {
        override fun createIntent(context: Context, input: List<String>): Intent {
            val labels = StockLabels(context)
            return Intent(context, StockAssetPickerActivity::class.java).apply {
                writeStocks(input.map(labels::of)) { key, values -> putExtra(key, values) }
            }
        }

        override fun parseResult(resultCode: Int, intent: Intent?): List<StockSearchResult>? =
            intent?.extras?.takeIf { resultCode == Activity.RESULT_OK }?.let(::readStocks)
    }

    private companion object {
        const val TYPING_PAUSE_MILLIS = 300L
        const val MIN_HEIGHT_FOR_FOOTER_DP = 320
        const val SYMBOLS = "stock_symbols"
        const val NAMES = "stock_names"
        const val EXCHANGES = "stock_exchanges"

        fun writeStocks(stocks: Collection<StockSearchResult>, put: (String, Array<String>) -> Unit) {
            put(SYMBOLS, stocks.map { it.symbol }.toTypedArray())
            put(NAMES, stocks.map { it.name }.toTypedArray())
            put(EXCHANGES, stocks.map { it.exchange }.toTypedArray())
        }

        fun readStocks(source: Bundle): List<StockSearchResult>? {
            val names = source.getStringArray(NAMES) ?: return null
            val exchanges = source.getStringArray(EXCHANGES) ?: return null
            return source.getStringArray(SYMBOLS)?.mapIndexed { index, symbol ->
                StockSearchResult(symbol, names[index], exchanges[index])
            }
        }
    }
}
