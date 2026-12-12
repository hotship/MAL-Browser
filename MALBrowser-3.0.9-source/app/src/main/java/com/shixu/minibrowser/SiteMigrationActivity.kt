package com.shixu.minibrowser

import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.shixu.minibrowser.backup.SiteMigrationArchive
import com.shixu.minibrowser.data.BrowserDatabase
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import javax.crypto.AEADBadTagException

class SiteMigrationActivity : AppCompatActivity() {
    private data class Candidate(
        val url: String,
        val title: String,
        val category: String,
        val cookieCount: Int,
        val lastOpenedAt: Long,
        val localSite: Boolean
    )

    private lateinit var status: TextView
    private lateinit var listContainer: LinearLayout
    private lateinit var riskAccepted: CheckBox
    private lateinit var exportButton: Button
    private lateinit var directMigrationButton: Button
    private lateinit var importButton: Button
    private lateinit var activateButton: Button
    private lateinit var selectAllButton: Button
    private lateinit var clearSelectionButton: Button
    private lateinit var hiddenWebView: WebView

    private val checks = linkedMapOf<String, CheckBox>()
    private val handler = Handler(Looper.getMainLooper())

    private var pendingExportPassword: CharArray? = null
    private var capturePassword: CharArray? = null
    private var captureOutputUri: Uri? = null
    private var directMigration = false
    private var exportingUrls: Set<String> = emptySet()
    private var captureUrls: List<String> = emptyList()
    private var captureIndex = 0
    private var captureToken = 0
    private var currentCaptureUrl: String? = null
    private var captureTimeout: Runnable? = null
    private var captureStates = JSONArray()
    private var capturedStateBytes = 0L
    private var captureSkipped = 0
    private var busy = false

    private var importedUrls: Set<String> = emptySet()
    private var importedPreferredUrl: String? = null

    private val createArchive = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        val password = pendingExportPassword
        pendingExportPassword = null
        if (uri == null || password == null) {
            password?.fill(Char.MIN_VALUE)
            return@registerForActivityResult
        }
        beginCapture(password, uri)
    }

    private val openArchive = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        if (!riskAccepted.isChecked) {
            status.text = "请先阅读并勾选风险确认。"
            return@registerForActivityResult
        }
        requestPassword(restoring = true) { password -> importArchive(uri, password) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = FrameLayout(this)
        hiddenWebView = WebView(this).apply {
            alpha = 0f
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.javaScriptCanOpenWindowsAutomatically = false
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest) =
                    LocalSites(this@SiteMigrationActivity).response(request)
                        ?: super.shouldInterceptRequest(view, request)

                override fun onPageFinished(view: WebView, url: String) {
                    super.onPageFinished(view, url)
                    val requested = currentCaptureUrl ?: return
                    val token = captureToken
                    if (SiteMigrationArchive.originOf(url) != SiteMigrationArchive.originOf(requested)) {
                        // WebView may deliver a late finish callback from the previous site.
                        // Ignore mismatched origins; the active capture's timeout handles redirects.
                        return
                    }
                    handler.postDelayed({
                        if (token != captureToken || currentCaptureUrl != requested) return@postDelayed
                        view.evaluateJavascript(CAPTURE_SCRIPT) { raw ->
                            if (token != captureToken || currentCaptureUrl != requested) return@evaluateJavascript
                            val payload = runCatching {
                                val value = org.json.JSONTokener(raw ?: "null").nextValue() as? String
                                value?.let(::JSONObject)
                            }.getOrNull()
                            if (payload != null && payload.optString("origin") == SiteMigrationArchive.originOf(requested)) {
                                payload.put("requestedUrl", requested)
                                payload.put("capturedAt", System.currentTimeMillis())
                                val stateBytes = payload.toString().toByteArray(Charsets.UTF_8).size.toLong()
                                if (capturedStateBytes + stateBytes > MAX_CAPTURED_STATE_BYTES) {
                                    finishCurrentCapture(null, token)
                                } else {
                                    captureStates.put(payload)
                                    capturedStateBytes += stateBytes
                                    finishCurrentCapture(payload, token)
                                }
                            } else {
                                finishCurrentCapture(null, token)
                            }
                        }
                    }, 450L)
                }

                override fun onReceivedError(
                    view: WebView,
                    request: WebResourceRequest,
                    error: android.webkit.WebResourceError
                ) {
                    val requested = currentCaptureUrl
                    if (
                        request.isForMainFrame &&
                        requested != null &&
                        SiteMigrationArchive.originOf(request.url.toString()) ==
                            SiteMigrationArchive.originOf(requested)
                    ) {
                        finishCurrentCapture(null, captureToken)
                    }
                    super.onReceivedError(view, request, error)
                }
            }
        }
        root.addView(hiddenWebView, FrameLayout.LayoutParams(1, 1, Gravity.BOTTOM or Gravity.END))

        val scroll = ScrollView(this)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(22), dp(20), dp(24))
        }
        scroll.addView(content)
        root.addView(scroll, FrameLayout.LayoutParams(-1, -1))

        content.addView(TextView(this).apply {
            text = "迁移到内置 Chromium"
            textSize = 23f
            setTextColor(Color.rgb(35, 35, 35))
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        })
        content.addView(label(
            "迁移的好处：Chromium 版本随 MAL 安装包固定，能减少不同手机系统 WebView 版本带来的差异，对部分现代网页、PWA 和复杂页面可能有更好的兼容性。它不保证每个网站都更快，也不能保证大文件或高内存页面永不白屏、卡顿或闪退。",
            14
        ))
        content.addView(label(
            "迁移的风险：旧 WebView 与 Chromium 使用相互独立的网站数据目录。向导只能尝试读取页面脚本可访问的 Cookie 和 localStorage。HttpOnly 登录 Cookie、IndexedDB、sessionStorage、Service Worker、Cache Storage、密码管理器和 Passkey 不会完整迁移；Cookie 的 Domain、Path、SameSite、Secure 和有效期等属性也无法完整保留，部分网站仍可能要求重新登录。读取到 Cookie 不等于登录一定能保住。",
            13,
            warning = true
        ))
        content.addView(label(
            "本地网页文件不会因切换内核而删除，仍保留在本机；但本迁移包不包含本地网页源文件。若要换手机或完整转移大文件，请先到备份中心使用“完整浏览器备份与恢复”。",
            13
        ))
        content.addView(label(
            "网站数据会逐个读取，网站数量较多时需要等待；读取失败会在结果中列出。单个迁移包最多 48 MB，数据量较大时建议分批导出。",
            12
        ))

        riskAccepted = CheckBox(this).apply {
            text = "我已了解迁移限制，并愿意自行决定哪些网站接受迁移风险"
            textSize = 14f
            setTextColor(Color.rgb(45, 45, 45))
            setOnCheckedChangeListener { _, _ -> updateButtons() }
        }
        content.addView(riskAccepted)

        val selectionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        selectAllButton = Button(this).apply {
            text = "全选网站"
            isAllCaps = false
            setOnClickListener {
                checks.values.forEach { it.isChecked = true }
                updateButtons()
            }
        }
        clearSelectionButton = Button(this).apply {
            text = "清空选择"
            isAllCaps = false
            setOnClickListener {
                checks.values.forEach { it.isChecked = false }
                updateButtons()
            }
        }
        selectionRow.addView(selectAllButton, LinearLayout.LayoutParams(0, dp(46), 1f))
        selectionRow.addView(clearSelectionButton, LinearLayout.LayoutParams(0, dp(46), 1f))
        content.addView(selectionRow)

        listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        content.addView(listContainer)
        status = label("", 13)
        content.addView(status)

        directMigrationButton = Button(this).apply {
            text = "直接迁移所选网站（本机）"
            isAllCaps = false
            setOnClickListener { beginDirectMigration() }
        }
        content.addView(directMigrationButton, LinearLayout.LayoutParams(-1, dp(52)).apply { topMargin = dp(12) })

        exportButton = Button(this).apply {
            text = "加密导出迁移包（跨设备）"
            isAllCaps = false
            setOnClickListener { beginExport() }
        }
        content.addView(exportButton, LinearLayout.LayoutParams(-1, dp(50)).apply { topMargin = dp(8) })

        importButton = Button(this).apply {
            text = "导入已有网站迁移包"
            isAllCaps = false
            setOnClickListener { openArchive.launch(arrayOf("*/*")) }
        }
        content.addView(importButton, LinearLayout.LayoutParams(-1, dp(50)).apply { topMargin = dp(8) })

        activateButton = Button(this).apply {
            text = "切换已导入网站到 C 引擎"
            isAllCaps = false
            visibility = View.GONE
            setOnClickListener { activateMigration() }
        }
        content.addView(activateButton, LinearLayout.LayoutParams(-1, dp(50)).apply { topMargin = dp(8) })

        content.addView(Button(this).apply {
            text = "打开完整备份中心"
            isAllCaps = false
            setOnClickListener { startActivity(Intent(this@SiteMigrationActivity, BackupActivity::class.java)) }
        }, LinearLayout.LayoutParams(-1, dp(48)).apply { topMargin = dp(8) })

        setContentView(root)
        loadCandidates()
    }

    private fun loadCandidates() {
        val candidates = linkedMapOf<String, Candidate>()
        val database = BrowserDatabase(this)
        try {
            fun needsMigration(url: String) = isHttpUrl(url) && database.isLegacyPage(url) &&
                !BrowserPrefs.isChromiumMigratedUrl(this, url)
            database.getWebsites().filter { needsMigration(it.url) }.forEach { site ->
                candidates[site.url] = candidate(site.url, site.title, site.category, site.lastOpenedAt)
            }
            database.getAllShortcuts().filter { needsMigration(it.url) }.forEach { shortcut ->
                if (shortcut.url !in candidates) {
                    candidates[shortcut.url] = candidate(shortcut.url, shortcut.title, "桌面快捷方式", 0L)
                }
            }
            database.getLastUrl()?.takeIf(::needsMigration)?.let { url ->
                if (url !in candidates) {
                    val host = Uri.parse(url).host.orEmpty()
                    candidates[url] = candidate(url, host.ifBlank { url }, "最近访问", System.currentTimeMillis())
                }
            }
        } finally {
            database.close()
        }

        listContainer.removeAllViews()
        checks.clear()
        if (candidates.isEmpty()) {
            listContainer.addView(label("没有需要迁移的旧网站。新添加的网站直接使用 C 引擎。", 13))
        } else {
            candidates.values
                .sortedWith(compareByDescending<Candidate> { it.lastOpenedAt }.thenBy { it.title.lowercase(Locale.ROOT) })
                .forEach { site ->
                    val risk = if (site.cookieCount > 0) {
                        "系统检测到 " + site.cookieCount + " 个 Cookie，可能包含登录信息；不代表都能迁移"
                    } else {
                        "暂未检测到 Cookie；仍可能存在其他网站数据"
                    }
                    val localNote = if (site.localSite) "\n本地网页：文件保留在本机，迁移包不包含源文件" else ""
                    val recent = if (site.lastOpenedAt > 0L) {
                        "\n最近使用：" + SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date(site.lastOpenedAt))
                    } else ""
                    val check = CheckBox(this).apply {
                        text = site.title + "\n" + site.url + "\n" + site.category + " · " + risk + recent + localNote
                        textSize = 13f
                        setTextColor(if (site.cookieCount > 0) Color.rgb(145, 76, 18) else Color.rgb(45, 45, 45))
                        setPadding(dp(8), dp(8), dp(8), dp(8))
                        isChecked = false
                        setOnCheckedChangeListener { _, _ -> updateButtons() }
                    }
                    checks[site.url] = check
                    listContainer.addView(check)
                }
        }
        updateButtons()
    }

    private fun candidate(url: String, title: String, category: String, lastOpenedAt: Long): Candidate {
        val cookieCount = runCatching {
            CookieManager.getInstance().getCookie(url)
                ?.split(';')
                ?.count { it.substringBefore('=').trim().isNotBlank() }
                ?: 0
        }.getOrDefault(0)
        return Candidate(
            url = url,
            title = title.ifBlank { url },
            category = category,
            cookieCount = cookieCount,
            lastOpenedAt = lastOpenedAt,
            localSite = LocalSites(this).isLocalUrl(url)
        )
    }

    private fun beginExport() {
        val selected = selectedUrls()
        if (selected.isEmpty()) {
            status.text = "请先勾选至少一个网站，或使用“全选网站”。"
            return
        }
        if (!riskAccepted.isChecked) {
            status.text = "请先阅读并勾选风险确认。"
            return
        }
        exportingUrls = selected
        directMigration = false
        requestPassword(restoring = false) { password ->
            pendingExportPassword?.fill(Char.MIN_VALUE)
            pendingExportPassword = password
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
            createArchive.launch("MAL-site-migration-" + stamp + ".malmigrate")
        }
    }

    private fun beginDirectMigration() {
        val selected = selectedUrls()
        if (selected.isEmpty()) {
            status.text = "请先勾选至少一个网站，或使用“全选网站”。"
            return
        }
        if (!riskAccepted.isChecked) {
            status.text = "请先阅读并勾选风险确认。"
            return
        }
        exportingUrls = selected
        val ephemeralPassword = (UUID.randomUUID().toString() + UUID.randomUUID().toString()).toCharArray()
        beginCapture(ephemeralPassword, null, direct = true)
    }

    private fun requestPassword(restoring: Boolean, accepted: (CharArray) -> Unit) {
        val password = EditText(this).apply {
            hint = if (restoring) "迁移包密码" else "至少 10 个字符"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            isSaveEnabled = false
        }
        val confirm = EditText(this).apply {
            hint = "再次输入密码"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            isSaveEnabled = false
            visibility = if (restoring) View.GONE else View.VISIBLE
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(password)
            addView(confirm)
        }
        AlertDialog.Builder(this)
            .setTitle(if (restoring) "导入加密迁移包" else "加密网站迁移包")
            .setMessage(
                if (restoring) "请输入导出时设置的密码。密码错误或文件损坏时，不会开始导入。"
                else "迁移包可能包含可读取的登录 Cookie 和本地存储。请设置至少 10 位密码，并妥善保管；忘记密码无法恢复。"
            )
            .setView(panel)
            .setNegativeButton("取消", null)
            .setPositiveButton(if (restoring) "继续导入" else "选择保存位置") { _, _ ->
                val first = password.text.toString()
                val second = confirm.text.toString()
                password.text.clear()
                confirm.text.clear()
                val valid = if (restoring) first.isNotBlank() else first.length >= 10 && first == second
                if (!valid) {
                    status.text = if (restoring) "密码不能为空，请重试。" else "两次密码不一致，或密码少于 10 位，请重试。"
                    requestPassword(restoring, accepted)
                } else {
                    accepted(CharArray(first.length) { first[it] })
                }
            }
            .show()
    }

    private fun beginCapture(password: CharArray, uri: Uri?, direct: Boolean = false) {
        capturePassword?.fill(Char.MIN_VALUE)
        capturePassword = password
        captureOutputUri = uri
        directMigration = direct
        captureUrls = exportingUrls.filter(::isHttpUrl).distinctBy(SiteMigrationArchive::originOf)
        captureIndex = 0
        captureStates = JSONArray()
        capturedStateBytes = 0L
        captureSkipped = 0
        busy = true
        updateButtons()
        status.text = "正在读取所选网站的数据……"
        captureNext()
    }

    private fun captureNext() {
        if (isDestroyed) return
        if (captureIndex >= captureUrls.size) {
            finishCaptureAndExport()
            return
        }
        val url = captureUrls[captureIndex]
        currentCaptureUrl = url
        val token = ++captureToken
        status.text = "正在读取网站数据：" + (captureIndex + 1) + "/" + captureUrls.size + "\n" + url
        captureTimeout?.let(handler::removeCallbacks)
        captureTimeout = Runnable {
            if (token == captureToken && currentCaptureUrl == url) finishCurrentCapture(null, token)
        }
        handler.postDelayed(captureTimeout!!, 18_000L)
        runCatching {
            hiddenWebView.stopLoading()
            hiddenWebView.loadUrl(url)
        }.onFailure {
            finishCurrentCapture(null, token)
        }
    }

    private fun finishCurrentCapture(payload: JSONObject?, token: Int) {
        if (token != captureToken || currentCaptureUrl == null) return
        captureTimeout?.let(handler::removeCallbacks)
        captureTimeout = null
        if (payload == null) captureSkipped++
        captureIndex++
        currentCaptureUrl = null
        handler.postDelayed(::captureNext, 180L)
    }

    private fun finishCaptureAndExport() {
        val password = capturePassword
        if (password == null) {
            finishExportFailure("迁移包保存状态丢失。")
            return
        }
        val selected = exportingUrls
        val states = captureStates
        val captured = states.length()
        val skipped = captureSkipped
        val truncated = (0 until states.length()).count {
            states.optJSONObject(it)?.optBoolean("localStorageTruncated") == true
        }

        if (directMigration) {
            status.text = "正在加密并直接迁移所选网站……"
            val temporaryArchive = File(cacheDir, "MAL-direct-migration-" + UUID.randomUUID() + ".malmigrate")
            Thread {
                val result = runCatching {
                    try {
                        FileOutputStream(temporaryArchive).use { output ->
                            SiteMigrationArchive.export(this, selected, states, output, password)
                        }
                        FileInputStream(temporaryArchive).use { input ->
                            SiteMigrationArchive.importArchive(this, input, password)
                        }
                    } finally {
                        temporaryArchive.delete()
                    }
                }
                password.fill(Char.MIN_VALUE)
                runOnUiThread {
                    busy = false
                    directMigration = false
                    capturePassword = null
                    updateButtons()
                    if (isDestroyed) return@runOnUiThread
                    result.onSuccess { showImportComplete(it) }
                        .onFailure { error ->
                            status.text = "直接迁移失败：" + (error.localizedMessage ?: error.javaClass.simpleName) +
                                "\n原 WebView 数据没有删除。你仍可尝试加密导出后再导入。"
                        }
                }
            }.start()
            return
        }

        val uri = captureOutputUri
        if (uri == null) {
            finishExportFailure("没有选择迁移包保存位置。")
            return
        }
        status.text = "正在加密并保存迁移包……"
        Thread {
            val result = runCatching {
                val output = contentResolver.openOutputStream(uri, "w") ?: error("无法打开迁移包保存位置")
                output.use { SiteMigrationArchive.export(this, selected, states, it, password) }
            }
            runOnUiThread {
                busy = false
                directMigration = false
                updateButtons()
                if (isDestroyed) {
                    password.fill(Char.MIN_VALUE)
                    capturePassword = null
                    return@runOnUiThread
                }
                if (result.isSuccess) {
                    capturePassword = null
                    showExportComplete(uri, password, captured, skipped, truncated)
                } else {
                    removeIncomplete(uri)
                    password.fill(Char.MIN_VALUE)
                    capturePassword = null
                    status.text = "导出失败：" + (result.exceptionOrNull()?.localizedMessage ?: "未知错误")
                }
            }
        }.start()
    }

    private fun showExportComplete(uri: Uri, password: CharArray, captured: Int, skipped: Int, truncated: Int) {
        AlertDialog.Builder(this)
            .setTitle("迁移包已保存")
            .setMessage(
                "已将所选网站资料加密保存。\n页面数据读取成功：" + captured +
                    " 个站点\n未能读取页面数据：" + skipped +
                    " 个站点\nlocalStorage 超出读取上限：" + truncated +
                    " 个站点\n\n这些结果不代表登录状态一定恢复。原 WebView 数据没有删除。"
            )
            .setNegativeButton("稍后导入") { _, _ -> password.fill(Char.MIN_VALUE) }
            .setPositiveButton("立即导入") { _, _ -> importArchive(uri, password) }
            .setOnCancelListener { password.fill(Char.MIN_VALUE) }
            .show()
    }

    private fun importArchive(uri: Uri, password: CharArray) {
        if (busy) {
            password.fill(Char.MIN_VALUE)
            return
        }
        busy = true
        updateButtons()
        status.text = "正在验证迁移包并导入网站数据……"
        Thread {
            val result = runCatching {
                val input = contentResolver.openInputStream(uri) ?: error("无法读取迁移包")
                input.use { SiteMigrationArchive.importArchive(this, it, password) }
            }
            password.fill(Char.MIN_VALUE)
            runOnUiThread {
                busy = false
                updateButtons()
                if (isDestroyed) return@runOnUiThread
                result.onSuccess { showImportComplete(it) }
                    .onFailure { error ->
                        val authFailure = generateSequence(error) { it.cause }.any { it is AEADBadTagException }
                        status.text = if (authFailure) {
                            "密码不正确，或迁移包已损坏。现有网站数据没有被删除。"
                        } else {
                            "导入失败：" + (error.localizedMessage ?: error.javaClass.simpleName) +
                                "\n原有网站数据没有被删除。"
                        }
                    }
            }
        }.start()
    }

    private fun showImportComplete(result: SiteMigrationArchive.ImportResult) {
        importedUrls = result.urls
        importedPreferredUrl = result.preferredUrl
        val message = buildString {
            append("已合并 " + result.websiteCount + " 个首页网站，恢复 " + result.shortcutCount + " 个快捷方式记录。")
            append("\n已暂存 " + result.stateCount + " 个网站的数据。")
            append("\n读取到 " + result.cookieCount + " 个可读取 Cookie、" + result.localStorageCount + " 项 localStorage。")
            if (result.truncatedStorageCount > 0) {
                append("\n有 " + result.truncatedStorageCount + " 个网站的 localStorage 超出读取上限，只迁移了部分内容。")
            }
            append("\n\n登录状态仍可能需要重新验证。桌面快捷方式的系统图标无法跨设备自动恢复，需要重新添加。")
            append("\n原 WebView 数据没有删除。")
        }
        activateButton.visibility = View.VISIBLE
        AlertDialog.Builder(this)
            .setTitle("导入完成")
            .setMessage(message)
            .setNegativeButton("稍后切换", null)
            .setPositiveButton("现在切换") { _, _ -> activateMigration() }
            .show()
        status.text = "导入完成。可现在切换，也可稍后点击页面中的“切换已导入网站到 C 引擎”。"
    }

    private fun activateMigration() {
        if (importedUrls.isEmpty()) {
            status.text = "没有可切换的网站。"
            return
        }
        BrowserPrefs.addChromiumMigratedUrls(this, importedUrls)
        val target = importedPreferredUrl?.takeIf { it in importedUrls } ?: importedUrls.first()
        startActivity(
            Intent(this, MainActivity::class.java)
                .setAction(BrowserPrefs.ACTION_OPEN_MIGRATED_SITE)
                .putExtra(BrowserPrefs.EXTRA_MIGRATED_URL, target)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        )
        finish()
    }

    private fun finishExportFailure(message: String) {
        busy = false
        directMigration = false
        capturePassword?.fill(Char.MIN_VALUE)
        capturePassword = null
        updateButtons()
        status.text = message
    }

    private fun removeIncomplete(uri: Uri) {
        runCatching { DocumentsContract.deleteDocument(contentResolver, uri) }
    }

    private fun selectedUrls(): Set<String> = checks.filterValues { it.isChecked }.keys.toSet()

    private fun updateButtons() {
        if (!::status.isInitialized) return
        val count = selectedUrls().size
        if (!busy) status.text = "已选择 " + count + "/" + checks.size + " 个网站。勾选包含重要登录状态的网站前，请先考虑重新登录风险。"
        directMigrationButton.isEnabled = !busy && count > 0 && riskAccepted.isChecked
        exportButton.isEnabled = !busy && count > 0 && riskAccepted.isChecked
        importButton.isEnabled = !busy && riskAccepted.isChecked
        activateButton.isEnabled = !busy && importedUrls.isNotEmpty()
        selectAllButton.isEnabled = !busy
        clearSelectionButton.isEnabled = !busy
        riskAccepted.isEnabled = !busy
        checks.values.forEach { it.isEnabled = !busy }
    }

    private fun isHttpUrl(url: String): Boolean = runCatching {
        val uri = Uri.parse(url)
        (uri.scheme.equals("http", true) || uri.scheme.equals("https", true)) &&
            !uri.host.isNullOrBlank() && uri.encodedAuthority?.contains('@') != true
    }.getOrDefault(false)

    private fun label(value: String, size: Int, warning: Boolean = false) = TextView(this).apply {
        text = value
        textSize = size.toFloat()
        setTextColor(if (warning) Color.rgb(145, 76, 18) else Color.rgb(90, 90, 90))
        setPadding(0, dp(10), 0, dp(10))
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onPause() {
        if (::hiddenWebView.isInitialized) hiddenWebView.onPause()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        if (::hiddenWebView.isInitialized) hiddenWebView.onResume()
    }

    override fun onDestroy() {
        captureTimeout?.let(handler::removeCallbacks)
        handler.removeCallbacksAndMessages(null)
        pendingExportPassword?.fill(Char.MIN_VALUE)
        capturePassword?.fill(Char.MIN_VALUE)
        if (::hiddenWebView.isInitialized) {
            runCatching {
                hiddenWebView.stopLoading()
                hiddenWebView.webChromeClient = null
                hiddenWebView.webViewClient = WebViewClient()
                hiddenWebView.destroy()
            }
        }
        super.onDestroy()
    }

    companion object {
        // Keep states.json below its 16 MiB ZIP-entry limit with room for JSON overhead.
        private const val MAX_CAPTURED_STATE_BYTES = 12L * 1024L * 1024L

        private val CAPTURE_SCRIPT = """
            (function(){
              var values = {};
              var used = 0;
              var truncated = false;
              try {
                for (var i = 0; i < localStorage.length; i++) {
                  var key = localStorage.key(i);
                  if (key === null) continue;
                  var value = localStorage.getItem(key) || '';
                  var next = key.length + value.length;
                  if (used + next > 4 * 1024 * 1024) {
                    truncated = true;
                    break;
                  }
                  values[key] = value;
                  used += next;
                }
              } catch (e) {}
              return JSON.stringify({
                origin: location.origin,
                finalUrl: location.href,
                cookies: document.cookie || '',
                localStorage: values,
                localStorageTruncated: truncated
              });
            })();
        """.trimIndent()
    }
}
