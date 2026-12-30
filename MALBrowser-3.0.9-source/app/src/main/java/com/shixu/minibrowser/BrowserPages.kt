package com.shixu.minibrowser

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.*
import androidx.core.widget.doAfterTextChanged

internal data class WebsitePreview(
    val url: String,
    val title: String?,
    val icon: Bitmap?,
    val completed: Boolean,
    val finalUrl: String = url
)

internal class BrowserPages(private val host: FrameLayout) {
    private val context: Context get() = host.context
    private val ui = MalUi(context)
    private var surface: LinearLayout? = null
    private var goBack: (() -> Unit)? = null
    private val thumbnails = android.util.LruCache<BrowserTab, Bitmap>(6)
    var screen: String? = null
        private set

    private var input: EditText? = null
    private var addFromTabs = false
    var addPage: AddWebsitePage? = null
        private set
    fun saveState(bundle: Bundle) {
        addPage?.saveState(bundle)
        bundle.putString("mal_screen", screen)
        bundle.putString("mal_input", input?.text?.toString())
        bundle.putBoolean("mal_add_from_tabs", addFromTabs)
    }
    fun restoreInput(text: String?) { input?.setText(text.orEmpty()) }
    fun capture(page: BrowserTab) {
        if (page.width <= 0 || page.height <= 0 || page.url == null) return
        page.captureBitmap { source ->
            if (source == null || source.isRecycled) return@captureBitmap
            val scale = minOf(1f, 320f / source.width)
            val width = (source.width * scale).toInt().coerceAtLeast(1)
            val height = (source.height * scale).toInt().coerceIn(1, 400)
            val image = runCatching {
                Bitmap.createScaledBitmap(source, width, height, true)
            }.getOrNull()
            if (image != null) thumbnails.put(page, image)
            if (source !== image && !source.isRecycled) source.recycle()
        }
    }

    fun trimPreviews() { thumbnails.evictAll() }
    fun forget(page: BrowserTab) { thumbnails.remove(page) }
    fun clear() {
        addPage?.close()
        addPage = null
        surface?.let {
            context.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                .hideSoftInputFromWindow(it.windowToken, 0)
            host.removeView(it)
        }
        input = null
        surface = null
        goBack = null
        screen = null
    }
    fun back(): Boolean {
        val callback = goBack ?: return false
        callback()
        return true
    }
    private fun page(name: String, title: String?, back: () -> Unit): LinearLayout {
        clear()
        val panel = ui.column().apply {
            setBackgroundColor(Color.WHITE)
            isClickable = true
            isFocusableInTouchMode = true
            elevation = ui.dp(6).toFloat()
        }
        if (title != null) panel.addView(ui.header(title, back))
        host.addView(panel, FrameLayout.LayoutParams(-1, -1))
        panel.requestFocus()
        surface = panel
        screen = name
        goBack = back
        return panel
    }

    fun add(fromTabs: Boolean, returnTabs: () -> Unit, build: (LinearLayout, () -> Unit) -> AddWebsitePage) {
        val back = {
            if (addPage?.handleBack() != true) {
                if (fromTabs) returnTabs() else clear()
            }
        }
        val panel = page("add", null, back)
        addFromTabs = fromTabs
        addPage = build(panel, back)
        input = addPage?.url
    }

    fun tabs(pages: List<BrowserTab>, active: () -> BrowserTab, urlOf: (BrowserTab) -> String,
             select: (BrowserTab) -> Unit, close: (BrowserTab) -> Unit, add: () -> Unit) {
        val panel = page("tabs", "标签页") { clear() }
        val search = ui.field("搜索标签页").apply { textSize = 14f }
        input = search
        panel.addView(search, LinearLayout.LayoutParams(-1, -2).apply {
            setMargins(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(10))
        })
        val scroll = ScrollView(context)
        panel.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        val grid = ui.column().apply { setPadding(ui.dp(10), 0, ui.dp(10), ui.dp(12)) }
        scroll.addView(grid)
        val remaining = pages.toMutableList()
        fun render() {
            grid.removeAllViews()
            val query = search.text.toString().trim()
            val matches = remaining.filter { it.title.orEmpty().contains(query, true) || urlOf(it).contains(query, true) }
            if (matches.isEmpty()) ui.append(grid, ui.label("没有匹配的标签页", 14))
            for (pair in matches.chunked(2)) {
                val row = LinearLayout(context)
                grid.addView(row)
                for (index in 0..1) {
                    val params = LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(ui.dp(5), ui.dp(6), ui.dp(5), ui.dp(6)) }
                    val web = pair.getOrNull(index)
                    if (web == null) { row.addView(View(context), params); continue }
                    val address = urlOf(web)
                    val domain = android.net.Uri.parse(address).host.orEmpty()
                    val name = web.title?.takeIf { it.isNotBlank() } ?: domain.ifBlank { "空白页" }
                    val card = ui.column().apply {
                        background = ui.shape(ui.gray, 17)
                        clipToOutline = true
                        foreground = ui.shape(Color.TRANSPARENT, 17, if (web === active()) ui.ink else ui.line)
                        setOnClickListener { clear(); select(web) }
                    }
                    row.addView(card, params)
                    val strip = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(ui.dp(10),0,0,0) }
                    card.addView(strip)
                    val label = ui.label(name, 13, true).apply { isSingleLine = true; ellipsize = TextUtils.TruncateAt.END }
                    strip.addView(label, LinearLayout.LayoutParams(0,-2,1f))
                    strip.addView(ui.label("×", 22).apply {
                        gravity = Gravity.CENTER
                        contentDescription = "关闭" + name
                        setOnClickListener {
                            remaining.remove(web)
                            forget(web)
                            close(web)
                            if (remaining.isEmpty()) clear() else render()
                        }
                    }, LinearLayout.LayoutParams(ui.dp(44),ui.dp(44)))
                    val preview = FrameLayout(context).apply { setBackgroundColor(Color.WHITE) }
                    card.addView(preview, LinearLayout.LayoutParams(-1, ui.dp(148)))
                    val image = thumbnails.get(web)
                    if (image != null) preview.addView(ImageView(context).apply {
                        setImageBitmap(image)
                        scaleType = ImageView.ScaleType.FIT_START
                    }, FrameLayout.LayoutParams(-1,-1))
                    else {
                        val symbol = web.favicon
                        if (symbol != null) preview.addView(ImageView(context).apply { setImageBitmap(symbol) },
                            FrameLayout.LayoutParams(ui.dp(36),ui.dp(36),Gravity.CENTER))
                        else preview.addView(ui.label(name.take(1), 26, true).apply { gravity = Gravity.CENTER })
                    }
                    card.addView(ui.label(domain.ifBlank { name }, 11).apply {
                        setPadding(ui.dp(10),ui.dp(5),ui.dp(10),ui.dp(6)); isSingleLine = true; ellipsize = TextUtils.TruncateAt.END
                    })
                }
            }
        }
        search.doAfterTextChanged { render() }
        render()
        panel.addView(ui.action("＋  新开网页", true).apply { setOnClickListener { add() } },
            LinearLayout.LayoutParams(-1,-2).apply { setMargins(ui.dp(16),ui.dp(8),ui.dp(16),ui.dp(12)) })
    }
}
