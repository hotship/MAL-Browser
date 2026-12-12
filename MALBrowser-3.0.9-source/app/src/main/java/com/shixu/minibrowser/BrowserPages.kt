package com.shixu.minibrowser

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Bundle
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.webkit.WebView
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
    private var cancelWebsitePreview: (() -> Unit)? = null
    fun saveState(bundle: Bundle) {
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
        discardLocal?.invoke()
        discardLocal = null
        localFields = null
        localStatus = null
        localSave = null
        cancelWebsitePreview?.invoke()
        cancelWebsitePreview = null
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
    private fun page(name: String, title: String, back: () -> Unit): LinearLayout {
        clear()
        val panel = ui.column().apply {
            setBackgroundColor(Color.WHITE)
            isClickable = true
            isFocusableInTouchMode = true
            elevation = ui.dp(6).toFloat()
        }
        panel.addView(ui.header(title, back))
        host.addView(panel, FrameLayout.LayoutParams(-1, -1))
        panel.requestFocus()
        surface = panel
        screen = name
        goBack = back
        return panel
    }

    private inner class IdentityFields(
        column: LinearLayout,
        pick: (LinearLayout, ImageView, (Bitmap) -> Unit) -> Unit
    ) {
        val name = ui.field("输入网页名称")
        private val image = ImageView(context)
        var customImage: Bitmap? = null
            private set
        private var editing = false
        private var manualName = false

        init {
            ui.append(column, ui.label("网页名称", 14, true), 12)
            ui.append(column, name, 6)
            ui.append(column, ui.label("网站图标", 14, true), 12)
            image.contentDescription = "网站图标预览"
            image.scaleType = ImageView.ScaleType.FIT_CENTER
            image.background = ui.shape(ui.gray, 12)
            column.addView(image, LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)))
            pick(column, image) { customImage = it }
            name.doAfterTextChanged { if (!editing) manualName = true }
        }

        fun suggest(title: String?, icon: Bitmap?) {
            if (!manualName) {
                editing = true
                name.setText(title.orEmpty())
                editing = false
            }
            if (customImage == null) {
                if (icon == null) image.setImageResource(android.R.drawable.ic_menu_gallery)
                else image.setImageBitmap(icon)
            }
        }
    }

    private var localFields: IdentityFields? = null
    private var localSave: Button? = null
    private var localStatus: TextView? = null
    private var discardLocal: (() -> Unit)? = null

    fun prepareLocal(entry: String, title: String, discard: () -> Unit, save: (String, Bitmap?) -> Unit) {
        val fields = localFields ?: run { discard(); return }
        discardLocal?.invoke()
        discardLocal = discard
        fields.suggest(title, null)
        localStatus?.text = entry
        localSave?.apply {
            isEnabled = true
            setOnClickListener { save(fields.name.text.toString().trim(), fields.customImage) }
        }
    }

    fun suggestLocal(title: String, icon: Bitmap?) { localFields?.suggest(title, icon) }

    fun add(
        fromTabs: Boolean,
        returnTabs: () -> Unit,
        open: (String) -> Unit,
        detect: (String, (WebsitePreview) -> Unit) -> (() -> Unit),
        pickIcon: (LinearLayout, ImageView, (Bitmap) -> Unit) -> Unit,
        save: (WebsitePreview, String, Bitmap?) -> Unit,
        importFile: () -> Unit,
        localLibrary: () -> Unit
    ) {
        val panel = page("add", "添加网页") { if (fromTabs) returnTabs() else clear() }
        val scroll = ScrollView(context).apply { isFillViewport = true }
        panel.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        val column = ui.column().apply {
            setPadding(ui.dp(20), ui.dp(22), ui.dp(20), ui.dp(24))
        }
        scroll.addView(column)
        ui.append(column, ui.label("网址", 14, true))
        val url = ui.field("输入或粘贴网址").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_GO
        }
        input = url
        addFromTabs = fromTabs
        ui.append(column, url, 8)

        val fields = IdentityFields(column, pickIcon)
        fields.suggest(null, null)
        val status = ui.label("", 12)
        ui.append(column, status, 6)

        val saveButton = ui.action("保存到首页").apply { isEnabled = false }
        var ready: WebsitePreview? = null
        var generation = 0
        var pending: Runnable? = null
        var stopProbe: (() -> Unit)? = null
        fun cancelLookup() {
            generation++
            pending?.let { host.removeCallbacks(it) }
            pending = null
            stopProbe?.invoke()
            stopProbe = null
        }
        cancelWebsitePreview = ::cancelLookup

        url.doAfterTextChanged {
            cancelLookup()
            ready = null
            saveButton.isEnabled = false
            url.error = null
            val address = com.shixu.minibrowser.web.UrlTools.normalize(url.text.toString())
            fields.suggest(null, null)
            status.text = ""
            saveButton.isEnabled = address != null
            if (address != null) {
                fields.suggest(android.net.Uri.parse(address).host, null)
                status.text = "正在读取网页名称和图标…"
                val requestGeneration = generation
                val lookup = Runnable {
                    pending = null
                    stopProbe = detect(address) { result ->
                        if (generation == requestGeneration && surface === panel) {
                            fields.suggest(result.title ?: android.net.Uri.parse(address).host, result.icon)
                            ready = result
                            status.text = when {
                                !result.completed -> "正在读取网页名称和图标…"
                                result.title != null && result.icon != null -> "已读取名称和图标"
                                result.icon == null && result.title == null -> "未读取到名称和图标，可使用网址保存"
                                result.icon == null -> "已读取名称，未找到图标"
                                else -> "已读取图标，未找到网页名称"
                            }
                        }
                    }
                }
                pending = lookup
                host.postDelayed(lookup, 450L)
            }
        }

        fun submit(action: (String) -> Unit) {
            val normalized = com.shixu.minibrowser.web.UrlTools.normalize(url.text.toString())
            if (normalized == null) { url.error = "请输入有效网址"; url.requestFocus(); return }
            val ime = context.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
            ime.hideSoftInputFromWindow(url.windowToken, 0)
            action(normalized)
        }
        url.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_GO) { submit(open); true } else false
        }
        ui.append(column, ui.action("直接打开", true).apply { setOnClickListener { submit(open) } }, 16)
        saveButton.setOnClickListener {
            submit { address ->
                val result = ready?.takeIf { it.url == address } ?: WebsitePreview(address, null, null, false)
                save(result, fields.name.text.toString().trim(), fields.customImage)
            }
        }
        ui.append(column, saveButton, 10)
        ui.append(column, ui.label("本地网页", 14, true), 32)
        ui.append(column, ui.action("导入 HTML 或 ZIP").apply { setOnClickListener { importFile() } }, 10)
        val local = IdentityFields(column, pickIcon)
        local.suggest(null, null)
        localFields = local
        localStatus = ui.label("尚未选择本地文件", 12).also { ui.append(column, it, 6) }
        localSave = ui.action("保存本地网页到首页").also { it.isEnabled = false; ui.append(column, it, 10) }
        ui.append(column, ui.action("已导入的网页").apply { setOnClickListener { localLibrary() } }, 10)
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
