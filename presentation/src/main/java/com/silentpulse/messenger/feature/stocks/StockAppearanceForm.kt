package com.silentpulse.messenger.feature.stocks

import android.content.res.ColorStateList
import android.widget.SeekBar
import androidx.core.view.isVisible
import com.silentpulse.messenger.R
import com.silentpulse.messenger.common.util.TextViewStyler
import com.silentpulse.messenger.databinding.StockWidgetAppearanceBinding

/** The widget's display options. Every change by the user is reported at once. */
class StockAppearanceForm(
    private val binding: StockWidgetAppearanceBinding,
    styler: TextViewStyler,
    accent: Int,
    private val onChanged: (StockWidgetAppearance) -> Unit
) {
    private val context = binding.root.context
    private val switches = with(binding) {
        listOf(stockCharts, stockColumns, stockCurrency, stockTransparent, stockFollowTheme, stockDark)
    }
    private var showing = false

    init {
        binding.stockMode.setOptions(listOf(
            R.string.stock_mode_compact, R.string.stock_mode_dense, R.string.stock_mode_cards
        ).map(context::getString))
        binding.stockGroupStyle.setOptions(listOf(
            R.string.stock_group_lines, R.string.stock_group_borders, R.string.stock_group_none
        ).map(context::getString))
        binding.stockInterval.setOptions(StockWidgetPreferences.refreshIntervals.map {
            context.getString(R.string.stock_refresh_interval, it)
        })
        listOf(binding.stockMode, binding.stockGroupStyle, binding.stockInterval).forEach { it.onSelected = { changed() } }
        switches.forEach { switch ->
            styler.applyAttributes(switch, null)
            styler.setTextSize(switch, TextViewStyler.SIZE_PRIMARY)
            // The saved settings are shown after a rotation, so Android must not restore older ones
            switch.isSaveEnabled = false
            switch.setOnCheckedChangeListener { _, _ -> changed() }
        }
        binding.stockFontSize.apply {
            isSaveEnabled = false
            max = (StockWidgetPreferences.MAX_FONT_SCALE - StockWidgetPreferences.MIN_FONT_SCALE) /
                StockWidgetPreferences.FONT_SCALE_STEP
            progressTintList = ColorStateList.valueOf(accent)
            thumbTintList = ColorStateList.valueOf(accent)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) = changed()
                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
            })
        }
    }

    fun show(appearance: StockWidgetAppearance) {
        showing = true
        binding.stockMode.selected = when {
            appearance.multiline -> CARDS
            appearance.dense -> DENSE
            else -> COMPACT
        }
        binding.stockCharts.isChecked = appearance.charts
        binding.stockColumns.isChecked = appearance.twoColumns
        binding.stockCurrency.isChecked = appearance.showCurrency
        binding.stockTransparent.isChecked = appearance.transparent
        binding.stockFollowTheme.isChecked = appearance.followAppTheme
        binding.stockDark.isChecked = appearance.dark
        binding.stockFontSize.progress = (appearance.fontScalePercent - StockWidgetPreferences.MIN_FONT_SCALE) /
            StockWidgetPreferences.FONT_SCALE_STEP
        binding.stockGroupStyle.selected = appearance.groupStyle.ordinal
        binding.stockInterval.selected = StockWidgetPreferences.refreshIntervals.indexOf(appearance.refreshMinutes)
        showing = false
        updateOptions()
    }

    fun setHasGroups(hasGroups: Boolean) {
        binding.stockGroupStyleLabel.isVisible = hasGroups
        binding.stockGroupStyle.isVisible = hasGroups
    }

    private fun changed() {
        if (showing) return
        updateOptions()
        onChanged(appearance())
    }

    /** Hides options that have no effect together with the others. */
    private fun updateOptions() {
        binding.stockCharts.isVisible = binding.stockMode.selected == CARDS
        binding.stockColumns.isVisible = binding.stockMode.selected != COMPACT
        binding.stockDark.isVisible = !binding.stockFollowTheme.isChecked
        binding.stockDark.setText(if (binding.stockTransparent.isChecked) R.string.stock_light_text else R.string.stock_dark)
        binding.stockFontSizeLabel.text = context.getString(R.string.stock_font_size_value, fontScale())
    }

    private fun fontScale() = StockWidgetPreferences.MIN_FONT_SCALE +
        binding.stockFontSize.progress * StockWidgetPreferences.FONT_SCALE_STEP

    private fun appearance() = StockWidgetAppearance(
        multiline = binding.stockMode.selected == CARDS,
        charts = binding.stockCharts.isChecked,
        twoColumns = binding.stockColumns.isChecked,
        dark = binding.stockDark.isChecked,
        refreshMinutes = StockWidgetPreferences.refreshIntervals[binding.stockInterval.selected],
        dense = binding.stockMode.selected == DENSE,
        transparent = binding.stockTransparent.isChecked,
        showCurrency = binding.stockCurrency.isChecked,
        groupStyle = StockGroupStyle.values()[binding.stockGroupStyle.selected],
        followAppTheme = binding.stockFollowTheme.isChecked,
        fontScalePercent = fontScale()
    )

    private companion object {
        const val COMPACT = 0
        const val DENSE = 1
        const val CARDS = 2
    }
}
