package com.silentpulse.messenger.common.widget

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.util.AttributeSet
import android.view.Gravity
import android.widget.Button
import com.silentpulse.messenger.R
import com.silentpulse.messenger.common.util.Colors
import com.silentpulse.messenger.common.util.TextViewStyler
import com.silentpulse.messenger.common.util.extensions.dpToPx
import com.silentpulse.messenger.common.util.extensions.withAlpha
import com.silentpulse.messenger.injection.appComponent
import javax.inject.Inject

/** Rounded button in the app's accent color: filled when [R.attr.prominent], otherwise lightly tinted. */
class QkButton @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : QkTextView(context, attrs) {

    @Inject lateinit var colors: Colors

    init {
        gravity = Gravity.CENTER
        minHeight = 48.dpToPx(context)
        setPadding(24.dpToPx(context), 12.dpToPx(context), 24.dpToPx(context), 12.dpToPx(context))
        isClickable = true
        isFocusable = true
        setTypeface(typeface, android.graphics.Typeface.BOLD)

        if (!isInEditMode) {
            appComponent.inject(this)
            textViewStyler.setTextSize(this, TextViewStyler.SIZE_PRIMARY)
            val theme = colors.theme()
            val prominent = context.obtainStyledAttributes(attrs, R.styleable.QkButton).run {
                getBoolean(R.styleable.QkButton_prominent, false).also { recycle() }
            }
            val shape = GradientDrawable().apply {
                cornerRadius = 24.dpToPx(context).toFloat()
                setColor(if (prominent) theme.theme else theme.theme.withAlpha(0x26))
            }
            val text = if (prominent) theme.textPrimary else theme.theme
            setTextColor(text)
            background = RippleDrawable(ColorStateList.valueOf(text.withAlpha(0x33)), shape, null)
        }
    }

    override fun setEnabled(enabled: Boolean) {
        super.setEnabled(enabled)
        alpha = if (enabled) 1f else 0.4f
    }

    override fun getAccessibilityClassName(): CharSequence = Button::class.java.name
}
