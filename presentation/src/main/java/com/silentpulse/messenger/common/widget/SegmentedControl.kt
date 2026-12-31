package com.silentpulse.messenger.common.widget

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.util.AttributeSet
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.RadioButton
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import com.silentpulse.messenger.R
import com.silentpulse.messenger.common.util.Colors
import com.silentpulse.messenger.common.util.TextViewStyler
import com.silentpulse.messenger.common.util.extensions.dpToPx
import com.silentpulse.messenger.common.util.extensions.resolveThemeColor
import com.silentpulse.messenger.common.util.extensions.withAlpha
import com.silentpulse.messenger.injection.appComponent
import javax.inject.Inject

/** A row of short options, exactly one of which is selected. */
class SegmentedControl @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : LinearLayout(context, attrs) {

    @Inject lateinit var colors: Colors

    /** Called when the user picks another option, not when [selected] is set. */
    var onSelected: (Int) -> Unit = {}

    var selected = 0
        set(value) {
            field = value
            render()
        }

    init {
        orientation = HORIZONTAL
        val inset = 4.dpToPx(context)
        setPadding(inset, inset, inset, inset)
        background = rounded(context.resolveThemeColor(R.attr.bubbleColor))
        if (!isInEditMode) appComponent.inject(this)
    }

    fun setOptions(labels: List<String>) {
        removeAllViews()
        labels.forEachIndexed { index, label ->
            addView(QkTextView(context).apply {
                text = label
                gravity = Gravity.CENTER
                maxLines = 2
                minHeight = 48.dpToPx(context)
                setPadding(4.dpToPx(context), 4.dpToPx(context), 4.dpToPx(context), 4.dpToPx(context))
                textViewStyler.setTextSize(this, TextViewStyler.SIZE_SECONDARY)
                isFocusable = true
                setOnClickListener {
                    if (index != selected) {
                        selected = index
                        onSelected(index)
                    }
                }
                ViewCompat.setAccessibilityDelegate(this, object : AccessibilityDelegateCompat() {
                    override fun onInitializeAccessibilityNodeInfo(
                        host: android.view.View, info: AccessibilityNodeInfoCompat
                    ) {
                        super.onInitializeAccessibilityNodeInfo(host, info)
                        info.className = RadioButton::class.java.name
                        info.isCheckable = true
                        info.isChecked = index == selected
                    }
                })
            }, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
        }
        render()
    }

    private fun render() {
        val theme = colors.theme()
        for (index in 0 until childCount) {
            val option = getChildAt(index) as QkTextView
            val chosen = index == selected
            val text = if (chosen) theme.textPrimary else context.resolveThemeColor(android.R.attr.textColorPrimary)
            option.setTextColor(text)
            option.background = RippleDrawable(
                ColorStateList.valueOf(text.withAlpha(0x33)),
                if (chosen) rounded(theme.theme) else null,
                rounded(text)
            )
        }
    }

    private fun rounded(color: Int) = GradientDrawable().apply {
        cornerRadius = 24.dpToPx(context).toFloat()
        setColor(color)
    }
}
