package com.shixu.minibrowser

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.appcompat.app.AlertDialog
import kotlin.math.roundToInt

internal class MalUi(val context: Context) {
    val ink = Color.rgb(38, 38, 40)
    val gray = Color.rgb(243, 243, 244)
    val line = Color.rgb(223, 223, 225)
    fun dp(n: Int) = (context.resources.displayMetrics.density * n).roundToInt()
    fun shape(fill: Int, radius: Int, border: Int? = null) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radius).toFloat()
        border?.let { setStroke(dp(1), it) }
    }
    fun label(value: String, size: Int, bold: Boolean = false) = TextView(context).apply {
        text = value
        textSize = size.toFloat()
        setTextColor(ink)
        if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        gravity = Gravity.CENTER_VERTICAL
    }
    fun action(value: String, primary: Boolean = false) = Button(context).apply {
        text = value
        styleButton(this, primary)
    }
    fun styleButton(button: Button, primary: Boolean) = with(button) {
        isAllCaps = false
        stateListAnimator = null
        backgroundTintList = null
        textSize = 14f
        setTextColor(if (primary) Color.WHITE else ink)
        background = RippleDrawable(ColorStateList.valueOf(0x22000000),
            shape(if (primary) ink else gray, 14), null)
        minHeight = dp(48)
        minimumHeight = dp(48)
        minWidth = 0
        setPadding(dp(12), dp(8), dp(12), dp(8))
    }
    fun field(placeholder: String) = EditText(context).apply {
        hint = placeholder
        isSingleLine = true
        textSize = 15f
        setTextColor(ink)
        setHintTextColor(Color.DKGRAY)
        background = shape(Color.WHITE, 14, line)
        minHeight = dp(52)
        setPadding(dp(16), dp(10), dp(16), dp(10))
    }
    fun column() = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    fun append(box: LinearLayout, child: View, gap: Int = 0) {
        box.addView(child, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(gap) })
    }
    fun header(title: String, back: () -> Unit) = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(16), dp(6), dp(12), dp(6))
        addView(label(title, 19, true), LinearLayout.LayoutParams(0, -2, 1f))
        addView(action("返回").apply { setOnClickListener { back() } })
    }
}

internal class MalDialog(context: Context) : AlertDialog.Builder(context) {
    private var heading: CharSequence? = null
    override fun setTitle(title: CharSequence?): AlertDialog.Builder = apply { heading = title }
    override fun setTitle(titleId: Int): AlertDialog.Builder = setTitle(context.getString(titleId))

    override fun setView(view: View?): AlertDialog.Builder {
        if (view == null) return super.setView(view)
        val ui = MalUi(context)
        fun styleFields(item: View) {
            when (item) {
                is EditText -> {
                    item.backgroundTintList = null
                    item.background = ui.shape(Color.WHITE, 14, ui.line)
                    item.minHeight = ui.dp(48)
                    item.textSize = 15f
                    item.setPadding(ui.dp(14), ui.dp(10), ui.dp(14), ui.dp(10))
                }
                is ViewGroup -> for (i in 0 until item.childCount) {
                    val child = item.getChildAt(i)
                    styleFields(child)
                    if (i > 0 && child is EditText && child.layoutParams is ViewGroup.MarginLayoutParams)
                        (child.layoutParams as ViewGroup.MarginLayoutParams).topMargin = ui.dp(8)
                }
            }
        }
        styleFields(view)
        val wrap = ui.column().apply {
            setPadding(ui.dp(16), ui.dp(6), ui.dp(16), ui.dp(8))
            addView(view)
        }
        return super.setView(wrap)
    }

    override fun create(): AlertDialog {
        val ui = MalUi(context)
        lateinit var dialog: AlertDialog
        setCustomTitle(ui.header(heading?.toString().orEmpty()) { dialog.cancel() })
        dialog = super.create()
        dialog.setCanceledOnTouchOutside(true)
        dialog.setOnShowListener {
            val screen = context.resources.displayMetrics.widthPixels
            dialog.window?.apply {
                setBackgroundDrawable(ui.shape(Color.WHITE, 24))
                setLayout(minOf(screen - ui.dp(40), ui.dp(460)), ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            val buttons = listOf(AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_NEUTRAL)
                .mapNotNull { key -> dialog.getButton(key)?.takeIf { it.visibility == View.VISIBLE }?.let { key to it } }
            if (buttons.isNotEmpty()) {
                val bar = buttons.first().second.parent as? LinearLayout
                if (bar != null) {
                    bar.removeAllViews()
                    val actions = ui.column()
                    bar.addView(actions, LinearLayout.LayoutParams(-1, -2))
                    bar.setPadding(ui.dp(16), ui.dp(2), ui.dp(16), ui.dp(14))
                    for ((key, button) in buttons) {
                        ui.styleButton(button, key == AlertDialog.BUTTON_POSITIVE)
                        ui.append(actions, button, 6)
                    }
                }
            }
            dialog.listView?.apply { divider = null; dividerHeight = 0 }
        }
        return dialog
    }
}
