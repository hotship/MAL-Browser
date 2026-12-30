package com.shixu.minibrowser

import android.content.ClipboardManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Outline
import android.net.Uri
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.text.TextUtils
import android.text.format.Formatter
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.*
import androidx.core.widget.doAfterTextChanged
import com.shixu.minibrowser.web.UrlTools
import android.widget.LinearLayout.LayoutParams as RowParams

/** Clip the image itself. A background would show through transparent logos. */
internal fun ImageView.styleWebsiteIcon() {
    background = null
    setPadding(0, 0, 0, 0)
    scaleType = ImageView.ScaleType.FIT_CENTER
    outlineProvider = object : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: Outline) {
            outline.setRoundRect(0, 0, view.width, view.height, minOf(view.width, view.height) * .20f)
        }
    }
    clipToOutline = true
}

internal enum class ImportSourceType(val label: String, val detail: String, val icon: Int) {
    HTML("HTML 文件", "导入单个网页", R.drawable.mal_add_html),
    ZIP("ZIP 压缩包", "包含网页、图片等完整资源", R.drawable.mal_add_zip),
    DIRECTORY("网站文件夹", "选择已解压的网站目录", R.drawable.mal_add_folder)
}

internal data class LocalSelection(
    val site: LocalSites.Imported,
    val source: ImportSourceType,
    val filename: String,
    val entry: String
) {
    val fallback: String get() = (if (source == ImportSourceType.DIRECTORY) filename else filename.substringBeforeLast('.'))
        .ifBlank { entry.substringAfterLast('/') }
}

/** Only value state crosses a configuration change, never a View, Activity or callback. */
internal class AddDraft(category: String) {
    class Identity(var category: String) {
        var name: String? = null
        var icon: Bitmap? = null
    }
    val web = Identity(category)
    var local = Identity(category)
    var selection: LocalSelection? = null
    var localTab = false
    var pickingLocalIcon: Boolean? = null
}

/** One screen with two independent forms and a fixed action strip above the root's IME inset. */
internal class AddWebsitePage(
    private val panel: LinearLayout,
    val draft: AddDraft,
    back: () -> Unit,
    private val open: (String) -> Unit,
    private val detect: (String, (WebsitePreview) -> Unit) -> (() -> Unit),
    private val pickIcon: () -> Unit,
    private val pickCategory: ((String) -> Unit) -> Unit,
    private val saveWebsite: (WebsitePreview, String, String, Bitmap?) -> Unit,
    private val pickSource: (ImportSourceType) -> Unit,
    private val selectEntry: (LocalSelection) -> Unit,
    private val discard: (LocalSites.Imported) -> Unit,
    private val library: () -> Unit,
    private val librarySize: () -> Int
) {
    private val context = panel.context
    private val ui = MalUi(context)
    private fun dp(n: Int) = ui.dp(n)
    private val muted = Color.rgb(101, 101, 106)
    private val soft = Color.rgb(234, 234, 237)
    private val ime = context.getSystemService(InputMethodManager::class.java)
    private val onlineTab = segment("在线网页")
    private val localTab = segment("本地网页")
    private val online = ui.column()
    private val local = ui.column()
    private val chooser = ui.column()
    private val preview = ui.column()
    private val webActions = row()
    private val confirm = ui.action("确认导入并保存", true)
    private val scroll = ScrollView(context)
    private val status = ui.label("", 13).apply { setTextColor(muted) }
    private val count = ui.label("", 15)
    val url = input("输入或粘贴网址")
    private val webFields: IdentityFields
    private var localFields: IdentityFields? = null
    private var cancelPreview: (() -> Unit)? = null
    private var replacing = false

    private fun row() = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
    private fun stretch() = RowParams(0, -2, 1f)
    private fun icon(id: Int, size: Int = 22, box: Int = size) = ImageView(context).apply {
        setImageResource(id)
        val pad = dp((box - size) / 2)
        setPadding(pad, pad, pad, pad)
        layoutParams = RowParams(dp(box), dp(box))
    }

    private fun card() = ui.column().apply {
        background = ui.shape(Color.WHITE, 18)
        clipToOutline = true
    }

    private fun cell(height: Int = 54) = row().apply {
        minimumHeight = dp(height)
        setPadding(dp(14), dp(8), dp(12), dp(8))
    }

    private fun LinearLayout.line(start: Int = 14) {
        addView(View(context).apply { setBackgroundColor(soft) }, RowParams(-1, 1).apply {
            marginStart = dp(start)
            marginEnd = dp(14)
        })
    }

    private fun LinearLayout.section(title: String) {
        ui.append(this, ui.label(title, 14, true).apply {
            setTextColor(muted)
            setPadding(dp(5), 0, 0, dp(9))
        }, if (childCount > 0) 22 else 0)
    }

    private fun LinearLayout.arrow() = addView(icon(R.drawable.mal_add_next, 18).apply {
        setColorFilter(muted)
    })

    private fun LinearLayout.leading(id: Int, box: Int = 40) {
        addView(icon(id, if (box > 36) 24 else 20, box).apply {
            background = ui.shape(ui.gray, 11)
        }, RowParams(dp(box), dp(box)).apply { marginEnd = dp(12) })
    }

    private fun input(placeholder: String) = ui.field(placeholder).apply {
        background = null
        setPadding(0, 0, 0, 0)
        minimumHeight = dp(44)
        setHintTextColor(muted)
        imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI
    }

    private fun segment(title: String) = ui.label(title, 15, true).apply {
        gravity = Gravity.CENTER
        minimumHeight = dp(38)
    }

    private fun hideIme() {
        panel.requestFocus()
        ime?.hideSoftInputFromWindow(panel.windowToken, 0)
    }

    private inner class IdentityFields(parent: LinearLayout, val state: AddDraft.Identity) {
        val name = input("输入名称")
        private val image = ImageView(context).apply { styleWebsiteIcon() }
        private var suggesting = false

        init {
            parent.section("网页信息")
            val group = card()
            ui.append(parent, group)
            val top = cell(96)
            val avatar = FrameLayout(context).apply {
                contentDescription = "从相册选择网站图标"
                addView(image, FrameLayout.LayoutParams(dp(64), dp(64)))
                addView(icon(R.drawable.mal_add_camera, 16, 26).apply {
                    background = ui.shape(ui.ink, 13, Color.WHITE)
                }, FrameLayout.LayoutParams(dp(26), dp(26), Gravity.BOTTOM or Gravity.END))
                setOnClickListener {
                    hideIme()
                    draft.pickingLocalIcon = state === draft.local
                    pickIcon()
                }
            }
            top.addView(avatar, RowParams(dp(68), dp(68)).apply { marginEnd = dp(14) })
            val text = ui.column()
            ui.append(text, ui.label("网页名称", 13).apply { setTextColor(muted) })
            val edit = row()
            name.textSize = 17f
            name.filters = arrayOf(InputFilter.LengthFilter(160))
            name.setText(state.name.orEmpty())
            name.doAfterTextChanged { if (!suggesting) state.name = it.toString() }
            edit.addView(name, stretch())
            edit.addView(icon(R.drawable.mal_add_pencil, 18, 44).apply {
                contentDescription = "编辑网页名称"
                setOnClickListener {
                    name.requestFocus()
                    name.setSelection(name.text.length)
                    ime?.showSoftInput(name, InputMethodManager.SHOW_IMPLICIT)
                }
            })
            ui.append(text, edit)
            top.addView(text, stretch())
            ui.append(group, top)
            group.line()
            val category = cell()
            category.addView(icon(R.drawable.mal_add_folder))
            category.addView(ui.label("所属分类", 15), RowParams(-2, -2).apply { marginStart = dp(10) })
            val value = ui.label(state.category, 15).apply {
                setTextColor(muted)
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
            }
            category.addView(value, stretch().apply { marginStart = dp(8) })
            category.arrow()
            category.setOnClickListener {
                hideIme()
                pickCategory { selected ->
                    state.category = selected
                    value.text = selected
                }
            }
            ui.append(group, category)
            suggest(null, null)
        }

        fun suggest(title: String?, bitmap: Bitmap?) {
            if (state.name == null && name.text.toString() != title.orEmpty()) {
                suggesting = true
                name.setText(title.orEmpty())
                suggesting = false
            }
            val shown = state.icon ?: bitmap
            if (shown != null) {
                image.styleWebsiteIcon()
                image.setImageBitmap(shown)
            } else {
                image.background = ui.shape(ui.gray, 12)
                image.setPadding(dp(17), dp(17), dp(17), dp(17))
                image.setImageResource(R.drawable.mal_add_image)
            }
        }

        fun choose(bitmap: Bitmap) {
            state.icon = bitmap
            image.styleWebsiteIcon()
            image.setImageBitmap(bitmap)
        }
    }

    init {
        panel.setBackgroundColor(Color.rgb(246, 246, 248))
        val header = FrameLayout(context)
        header.addView(ui.label("添加网页", 18, true).apply {
            gravity = Gravity.CENTER
            minimumHeight = dp(52)
        }, FrameLayout.LayoutParams(-1, -2))
        header.addView(icon(R.drawable.mal_add_back, 24, 48).apply {
            contentDescription = "返回"
            setOnClickListener { back() }
        }, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.START or Gravity.CENTER_VERTICAL))
        ui.append(panel, header)
        val segments = row().apply {
            background = ui.shape(soft, 14)
            setPadding(dp(3), dp(3), dp(3), dp(3))
            addView(onlineTab, stretch())
            addView(localTab, stretch())
        }
        panel.addView(segments, RowParams(-1, -2).apply { setMargins(dp(16), dp(8), dp(16), dp(4)) })
        onlineTab.setOnClickListener { switchTab(false) }
        localTab.setOnClickListener { switchTab(true) }
        val body = ui.column().apply { setPadding(dp(16), dp(18), dp(16), dp(18)) }
        scroll.addView(body)
        panel.addView(scroll, RowParams(-1, 0, 1f))
        ui.append(body, online)
        ui.append(body, local)

        online.section("网页地址")
        val address = cell().apply {
            background = ui.shape(Color.WHITE, 18)
            setPadding(dp(14), dp(5), dp(4), dp(5))
            addView(icon(R.drawable.mal_add_link))
        }
        url.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        url.imeOptions = EditorInfo.IME_ACTION_GO or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        address.addView(url, stretch().apply { marginStart = dp(10) })
        address.addView(icon(R.drawable.mal_add_paste, 20, 46).apply {
            contentDescription = "粘贴网址"
            setOnClickListener {
                val clip = context.getSystemService(ClipboardManager::class.java)?.primaryClip
                val pasted = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()?.trim()
                if (pasted.isNullOrEmpty()) {
                    Toast.makeText(context, "剪贴板中没有可粘贴的网址", Toast.LENGTH_SHORT).show()
                } else {
                    url.setText(pasted)
                    url.setSelection(url.text.length)
                }
            }
        })
        ui.append(online, address)
        webFields = IdentityFields(online, draft.web)
        status.setPadding(dp(5), 0, dp(5), 0)
        status.compoundDrawablePadding = dp(6)
        ui.append(online, status, 10)
        val save = ui.action("保存到首页", true)
        val direct = ui.action("直接打开").apply {
            background = ui.shape(soft, 14)
            setOnClickListener { submit(open) }
        }
        // Reserve room for both labels at accessibility font sizes on narrow screens.
        val largeText = save.textSize > dp(19)
        if (largeText) {
            for (button in listOf(direct, save)) button.setPadding(dp(4), dp(8), dp(4), dp(8))
        }
        webActions.addView(direct, RowParams(0, -2, if (largeText) 4f else 2f))
        webActions.addView(save, RowParams(0, -2, if (largeText) 5f else 3f).apply { marginStart = dp(10) })
        bindOnline(save)

        chooser.section("选择导入方式")
        val options = card()
        ImportSourceType.values().forEachIndexed { index, source ->
            if (index > 0) options.line(66)
            val option = cell(78)
            option.leading(source.icon)
            val text = ui.column()
            ui.append(text, ui.label(source.label, 16, true))
            ui.append(text, ui.label(source.detail, 13).apply { setTextColor(muted) }, 4)
            option.addView(text, stretch())
            option.arrow()
            option.setOnClickListener {
                replacing = false
                updateVisibility()
                pickSource(source)
            }
            ui.append(options, option)
        }
        ui.append(chooser, options)
        ui.append(local, chooser)
        ui.append(local, preview)
        val manage = cell(60).apply { background = ui.shape(Color.WHITE, 18) }
        manage.leading(R.drawable.mal_add_archive, 32)
        manage.addView(ui.label("已导入的网页", 15, true), stretch())
        count.setTextColor(muted)
        manage.addView(count)
        manage.arrow()
        manage.setOnClickListener { hideIme(); library() }
        ui.append(local, manage, 16)

        listOf(webActions, confirm).forEach { action ->
            panel.addView(action, RowParams(-1, -2).apply { setMargins(dp(16), dp(8), dp(16), dp(14)) })
        }
        updateVisibility()
    }

    private fun submit(action: (String) -> Unit) {
        val normalized = UrlTools.normalize(url.text.toString())
        if (normalized == null) {
            url.error = "请输入有效网址"
            url.requestFocus()
            return
        }
        hideIme()
        action(normalized)
    }

    private fun bindOnline(save: Button) {
        var ready: WebsitePreview? = null
        var generation = 0
        fun enable(valid: Boolean) {
            save.isEnabled = valid
            save.alpha = if (valid) 1f else .42f
        }
        enable(false)
        url.doAfterTextChanged {
            cancelPreview?.invoke()
            url.error = null
            ready = null
            status.text = ""
            status.setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, 0, 0)
            val address = UrlTools.normalize(url.text.toString())
            enable(address != null)
            val host = address?.let { Uri.parse(it).host }
            webFields.suggest(host, null)
            if (address == null) return@doAfterTextChanged
            status.text = "正在读取网页名称和图标…"
            val ticket = ++generation
            var stop: (() -> Unit)? = null
            val lookup = Runnable {
                if (ticket != generation) return@Runnable
                stop = detect(address) { result ->
                    if (ticket == generation) {
                        ready = result
                        webFields.suggest(result.title ?: host, result.icon)
                        status.text = when {
                            !result.completed -> "正在读取网页名称和图标…"
                            result.title != null && result.icon != null -> "已自动识别名称和图标"
                            result.title == null && result.icon == null -> "可手动填写，或直接用网址保存"
                            result.icon == null -> "已读取名称，可点击图标更换图片"
                            else -> "已读取图标，可手动填写名称"
                        }
                        if (result.completed && result.title != null && result.icon != null) {
                            status.setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.mal_add_check, 0, 0, 0)
                        }
                    }
                }
            }
            cancelPreview = {
                generation++
                panel.removeCallbacks(lookup)
                stop?.invoke()
            }
            panel.postDelayed(lookup, 450L)
        }
        url.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO) { submit(open); true } else false
        }
        save.setOnClickListener {
            submit { address ->
                val preview = ready?.takeIf { it.url == address } ?: WebsitePreview(address, null, null, false)
                saveWebsite(preview, draft.web.category, webFields.name.text.toString().trim(), draft.web.icon)
            }
        }
    }

    private fun updateVisibility() {
        val isLocal = draft.localTab
        val selected = draft.selection != null && !replacing
        for (tab in listOf(onlineTab, localTab)) {
            tab.isSelected = (tab === localTab) == isLocal
            tab.background = if (tab.isSelected) ui.shape(Color.WHITE, 11) else null
            tab.setTextColor(if (tab.isSelected) ui.ink else muted)
            tab.elevation = if (tab.isSelected) dp(1).toFloat() else 0f
        }
        online.visibility = if (isLocal) View.GONE else View.VISIBLE
        local.visibility = if (isLocal) View.VISIBLE else View.GONE
        webActions.visibility = online.visibility
        chooser.visibility = if (selected) View.GONE else View.VISIBLE
        preview.visibility = if (selected) View.VISIBLE else View.GONE
        confirm.visibility = if (isLocal && selected) View.VISIBLE else View.GONE
        if (isLocal) count.text = librarySize().toString()
    }

    private fun switchTab(local: Boolean) {
        hideIme()
        draft.localTab = local
        updateVisibility()
        scroll.scrollTo(0, 0)
    }

    fun showSources() {
        replacing = draft.selection != null
        switchTab(true)
    }

    fun handleBack(): Boolean {
        if (!draft.localTab || !replacing) return false
        replacing = false
        switchTab(true)
        return true
    }

    fun receiveIcon(bitmap: Bitmap?) {
        val localIcon = draft.pickingLocalIcon ?: return
        draft.pickingLocalIcon = null
        if (bitmap != null) (if (localIcon) localFields else webFields)?.choose(bitmap)
    }

    fun prepareLocal(choice: LocalSelection, save: (String, String, Bitmap?) -> Unit) {
        val old = draft.selection
        if (old?.site !== choice.site) {
            if (old != null) discard(old.site)
            draft.local = AddDraft.Identity(draft.local.category)
        }
        draft.selection = choice
        replacing = false
        preview.removeAllViews()
        preview.section("已选文件")
        val file = card()
        val summary = cell(76)
        summary.leading(choice.source.icon)
        val text = ui.column()
        ui.append(text, ui.label(choice.filename, 16, true).apply {
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.MIDDLE
        })
        ui.append(text, ui.label(Formatter.formatShortFileSize(context, choice.site.sourceBytes), 13).apply {
            setTextColor(muted)
        }, 3)
        summary.addView(text, stretch())
        summary.addView(ui.label("重新选择", 14).apply {
            setTextColor(muted)
            minimumHeight = dp(48)
            setPadding(dp(8), 0, dp(2), 0)
            setOnClickListener { showSources() }
        })
        ui.append(file, summary)
        file.line()
        val entry = cell()
        entry.addView(ui.label("入口文件", 15))
        entry.addView(ui.label(choice.entry, 14).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setTextColor(muted)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }, stretch().apply { marginStart = dp(10) })
        if (choice.site.entries.size > 1) {
            entry.arrow()
            entry.setOnClickListener { hideIme(); selectEntry(choice) }
        }
        ui.append(file, entry)
        ui.append(preview, file)
        val fields = IdentityFields(preview, draft.local)
        localFields = fields
        fields.suggest(choice.fallback, null)
        confirm.setOnClickListener {
            hideIme()
            save(fields.name.text.toString().trim(), draft.local.category, draft.local.icon)
        }
        val wasLocal = draft.localTab
        switchTab(true)
        if (old === choice && !wasLocal) switchTab(false)
    }

    fun suggestLocal(title: String, icon: Bitmap?) { localFields?.suggest(title, icon) }

    fun saveState(out: Bundle) {
        out.putBoolean("mal_add_local", draft.localTab)
        out.putString("mal_web_name", draft.web.name)
        out.putString("mal_web_category", draft.web.category)
        out.putString("mal_local_category", draft.local.category)
    }

    fun close() {
        cancelPreview?.invoke()
        draft.selection?.let { discard(it.site) }
    }
}
