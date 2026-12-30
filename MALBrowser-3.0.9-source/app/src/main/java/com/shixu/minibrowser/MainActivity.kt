package com.shixu.minibrowser

import androidx.core.widget.doAfterTextChanged
import android.Manifest
import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.util.LruCache
import android.provider.MediaStore
import android.view.Gravity
import android.view.KeyEvent
import android.view.WindowManager
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.webkit.CookieManager
import android.webkit.DownloadListener
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import com.shixu.minibrowser.MalDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.shixu.minibrowser.backup.BackupManager
import com.shixu.minibrowser.backup.BackupScheduler
import com.shixu.minibrowser.data.BrowserDatabase
import com.shixu.minibrowser.data.SiteMetadataRepository
import com.shixu.minibrowser.data.SavedWebsite
import com.shixu.minibrowser.data.WebsiteShortcut
import com.shixu.minibrowser.databinding.ActivityMainBinding
import com.shixu.minibrowser.service.KeepAliveService
import com.shixu.minibrowser.shortcut.ShortcutManagerHelper
import com.shixu.minibrowser.update.UpdateManager
import com.shixu.minibrowser.engine.CefriumRuntime
import com.shixu.minibrowser.backup.SiteMigrationArchive
import com.shixu.minibrowser.backup.FullArchiveActivity
import com.cefrium.CefriumBrowser
import com.cefrium.CefriumChromeClient
import com.cefrium.CefriumContextMenu
import com.cefrium.CefriumDownloadClient
import com.cefrium.CefriumPermission
import com.cefrium.CefriumPermissionRequest
import com.cefrium.CefriumLoadError
import com.cefrium.CefriumNavigationClient
import com.cefrium.CefriumNavigationRequest
import com.cefrium.CefriumRendererTerminationStatus
import com.shixu.minibrowser.web.CefriumNativeWebBridge
import com.shixu.minibrowser.web.NativeWebBridge
import com.shixu.minibrowser.web.SiteIdentityHelper
import com.shixu.minibrowser.web.ExternalAppLink
import com.shixu.minibrowser.web.WebAuthorization
import com.shixu.minibrowser.web.UrlTools
import com.shixu.minibrowser.web.WebViewCompatibility
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors

open class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var database: BrowserDatabase
    private val siteMetadataRepository by lazy { SiteMetadataRepository(database) }
    private lateinit var activeWeb: BrowserTab
    private val pages by lazy { BrowserPages(binding.root) }

    // The first tab is configured inside createBrowserTab(), before onCreate can assign
    // its return value to activeWeb. Never dereference the lateinit property from setup callbacks.
    private fun isActiveTab(tab: BrowserTab): Boolean =
        ::activeWeb.isInitialized && activeWeb === tab
    private val tabs = mutableListOf<BrowserTab>()
    private val storageCheckTabs = mutableSetOf<BrowserTab>()
    private val bridges = mutableMapOf<BrowserTab, NativeWebBridge>()
    private val cefriumBridges = mutableMapOf<BrowserTab, CefriumNativeWebBridge>()
    private val deferredLoads = mutableSetOf<BrowserTab>()
    @Volatile private var gridGeneration = 0
    private val homeReader = Executors.newSingleThreadExecutor()
    private val tabUrls = mutableMapOf<BrowserTab, String>()
    private data class PopupOpener(val tab: BrowserTab, val shortcut: Boolean, val immersive: Boolean)
    private val popupOpeners = mutableMapOf<BrowserTab, PopupOpener>()
    private val pendingChromiumPopups = mutableSetOf<CefriumBrowser>()
    private val pendingWebAppLinks = mutableMapOf<BrowserTab, String>()
    private data class ContinuingWebLink(val url: String, val startedAt: Long)
    private val continuingWebLinks = mutableMapOf<BrowserTab, ContinuingWebLink>()
    private data class Authorization(val target: WebAuthorization.ReturnTarget, val observedAt: Long)
    private val authorizations = mutableMapOf<BrowserTab, Authorization>()
    private val externalReturns = mutableMapOf<BrowserTab, Authorization>()
    private var externalAppOpenedAt: Long? = null
    private var externalAppPrompt = false
    private val chromiumMetadataRequestedUrls = mutableMapOf<BrowserTab, String>()
    private val pendingLocalStorageOrigins = mutableSetOf<String>()

    private var fullscreen = false
    private var pageFullscreenOwner: BrowserTab? = null
    private var toolbarAction = View.NO_ID
    private var viewportRefreshPending = false
    private val localSites by lazy { LocalSites(this) }

    private var shortcutMode = false
    private var currentShortcutId: String? = null
    private var lastPageTitle: String = ""
    private var lastFavicon: Bitmap? = null
    private var currentCategory = "未分类"
    private lateinit var homeEditBar: View
    private val editingHome get() = homeEditBar.visibility == View.VISIBLE
    private var browserVisible = false
    private var mainRendererGone = false
    private var startupFailed = false
    private var lastSystemInsets = Insets.NONE
    // Keyboard inset is tracked separately so edge-to-edge WebView pages can resize above the IME.
    private var lastImeBottom = 0
    private var cutout = Insets.NONE
    private var edgePage: BrowserTab? = null
    private var edgeUrl: String? = null
    private val topEdge = TopEdge()
    private var edgeStops: IntArray? = null
    private var clearancePage: BrowserTab? = null
    private var clearanceUrl: String? = null
    private var clearanceWidth = 0
    private var clearancePx = 0
    private var probeAfter = 0L
    private var lastPageScrollAt = 0L
    private val clearanceScript by lazy { assets.open("header-clearance.js").bufferedReader().use { it.readText() } }
    private var edgePending = false
    private val edgeHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val edgeDraw = android.view.ViewTreeObserver.OnDrawListener {
        if (!edgePending && shouldSampleEdge()) {
            edgePending = true
            edgeHandler.postDelayed(::sampleTopEdge, 400)
        }
    }
    private var browserChromeColor = Color.WHITE
    private val homeWebsites = mutableListOf<SavedWebsite>()
    private data class HomeIcon(val image: ImageView, val site: SavedWebsite, val paths: List<String>)
    private val visibleHomeIcons = mutableSetOf<HomeIcon>()
    private var iconRefreshPending = false

    private fun scheduleHomeIcons() {
        if (iconRefreshPending) return
        iconRefreshPending = true
        binding.websiteList.postOnAnimation {
            iconRefreshPending = false
            val grid = binding.websiteList
            val viewport = android.graphics.Rect()
            val wanted = mutableSetOf<HomeIcon>()
            if (!browserVisible && grid.getLocalVisibleRect(viewport)) {
                viewport.inset(0, -dp(100))
                for (index in 0 until grid.childCount) {
                    val card = grid.getChildAt(index) as FrameLayout
                    if (card.bottom <= viewport.top || card.top >= viewport.bottom) continue
                    val holder = card.getChildAt(0).tag as HomeIcon
                    wanted.add(holder)
                    if (holder !in visibleHomeIcons) loadStoredIconInto(holder.image, holder.site, holder.paths)
                }
            }
            for (holder in visibleHomeIcons) {
                if (holder !in wanted) {
                    holder.image.tag = null
                    holder.image.setImageDrawable(null)
                }
            }
            visibleHomeIcons.clear()
            visibleHomeIcons.addAll(wanted)
        }
    }
    private val sessionWriter = Executors.newSingleThreadScheduledExecutor()
    private var pendingCookieWrite: java.util.concurrent.ScheduledFuture<*>? = null
    private val iconDecodeExecutor = Executors.newFixedThreadPool(2)
    private val iconCache = object : LruCache<String, Bitmap>(
        minOf(16 * 1024, (Runtime.getRuntime().maxMemory() / 1024L / 16L).toInt().coerceAtLeast(2048))
    ) {
        override fun sizeOf(key: String, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
    }

    private var fileChooserCallback: ValueCallback<Array<Uri>>? = null
    private var fileChooserPage: BrowserTab? = null
    private var cameraPhotoUri: Uri? = null
    private var pendingFileChooserParams: WebChromeClient.FileChooserParams? = null
    private var pendingWebPermissionRequest: PermissionRequest? = null
    private var pendingCefriumPermissionRequest: CefriumPermissionRequest? = null
    private var pendingCefriumPermissionTab: BrowserTab? = null
    private var cefriumPermissionLauncherPending = false

    private val cefriumPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        cefriumPermissionLauncherPending = false
        val request = pendingCefriumPermissionRequest ?: return@registerForActivityResult
        val tab = pendingCefriumPermissionTab
        pendingCefriumPermissionRequest = null
        pendingCefriumPermissionTab = null
        if (tab == null || !isActiveTab(tab) || !browserVisible) {
            runCatching { request.deny() }
            return@registerForActivityResult
        }
        val granted = request.permissions.all { permission ->
            when (permission) {
                CefriumPermission.CAMERA -> permissionGranted(Manifest.permission.CAMERA, results)
                CefriumPermission.MICROPHONE -> permissionGranted(Manifest.permission.RECORD_AUDIO, results)
                CefriumPermission.GEOLOCATION ->
                    permissionGranted(Manifest.permission.ACCESS_FINE_LOCATION, results) ||
                        permissionGranted(Manifest.permission.ACCESS_COARSE_LOCATION, results)
                CefriumPermission.NOTIFICATIONS ->
                    Build.VERSION.SDK_INT < 33 || permissionGranted(Manifest.permission.POST_NOTIFICATIONS, results)
                else -> false
            }
        }
        runCatching { if (granted) request.grant() else request.deny() }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = fileChooserCallback ?: return@registerForActivityResult
        val uris = if (result.resultCode == RESULT_OK) {
            val parsed = WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
            if (!parsed.isNullOrEmpty()) parsed else cameraPhotoUri?.let { arrayOf(it) }
        } else null
        fileChooserCallback = null
        fileChooserPage = null
        cameraPhotoUri = null
        callback.onReceiveValue(uris)
    }

    private val cameraPermissionForChooser = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        pendingFileChooserParams?.let { params ->
            pendingFileChooserParams = null
            launchFileChooser(params)
        }
    }

    private val webPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val request = pendingWebPermissionRequest ?: return@registerForActivityResult
        pendingWebPermissionRequest = null
        val grantedResources = request.resources.filter { resource ->
            when (resource) {
                PermissionRequest.RESOURCE_VIDEO_CAPTURE ->
                    results[Manifest.permission.CAMERA] == true ||
                        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                PermissionRequest.RESOURCE_AUDIO_CAPTURE ->
                    results[Manifest.permission.RECORD_AUDIO] == true ||
                        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                else -> false
            }
        }.toTypedArray()
        if (grantedResources.isNotEmpty()) request.grant(grantedResources) else request.deny()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        runCatching { initializeBrowser(savedInstanceState) }.onFailure(::showStartupFailure)
    }

    private fun initializeBrowser(savedInstanceState: Bundle?) {
        CrashDiagnostics.event(this, "启动：检查浏览器数据")
        if (!browserDataAvailable()) {
            startActivity(Intent(this, FullArchiveActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            finish()
            return
        }
        exportId = savedInstanceState?.getString("local_export_id")
        savedInstanceState?.getString("mal_import_mode")?.let { mode ->
            pendingImportMode = LocalSites.ImportMode.values().firstOrNull { it.name == mode } ?: LocalSites.ImportMode.AUTO
        }
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        database = BrowserDatabase(this)
        iconDecodeExecutor.execute { runCatching { TemporaryCache.pruneCamera(cacheDir) } }
        val shortcutLaunch = intent.action == ShortcutManagerHelper.ACTION_OPEN_SHORTCUT
        val shortcutUrl = if (shortcutLaunch) {
            intent.getStringExtra(ShortcutManagerHelper.EXTRA_SHORTCUT_ID)
                ?.let(database::getShortcut)?.url ?: intent.getStringExtra(ShortcutManagerHelper.EXTRA_SHORTCUT_URL)
        } else null
        val lastCrash = if (intent.action == Intent.ACTION_MAIN && this !is ShortcutActivity) {
            CrashDiagnostics.unhandledCrashTime(this)
        } else null
        val launchState = if (lastCrash == null) {
            savedInstanceState ?: if (this !is ShortcutActivity) takeArchiveSession() else null
        } else null
        val restoredUrl = launchState?.getString(STATE_CURRENT_URL)?.takeIf(UrlTools::isHttpOrHttps)
        val wasBrowserVisible = launchState?.getBoolean("browser_visible", false) == true
        val session = launchState?.getStringArrayList("tab_urls").orEmpty().filter(UrlTools::isHttpOrHttps)
        val legacyTabs = launchState?.getStringArrayList("legacy_tabs")?.toSet()
        val savedEngines = launchState?.getBooleanArray("tab_engines")
        fun restoreChromium(url: String, index: Int): Boolean {
            savedEngines?.getOrNull(index)?.let { return it }
            if (url in session && legacyTabs != null) return url !in legacyTabs
            if (url == restoredUrl && launchState?.containsKey("current_engine") == true) {
                return launchState.getBoolean("current_engine")
            }
            return wantsChromium(url)
        }
        val firstUrl = session.firstOrNull() ?: restoredUrl ?: shortcutUrl
        val useChromium = firstUrl != null && restoreChromium(firstUrl, 0)
        activeWeb = createBrowserTab(forceChromium = useChromium, forceLegacy = !useChromium)
        database.addCategory("未分类")

        configureSystemInsets()
        binding.root.viewTreeObserver.addOnDrawListener(edgeDraw)
        configureBrowserUi()
        configureBackHandling()
        requestNotificationPermissionOnce()

        if (session.isNotEmpty()) {
            session.forEachIndexed { index, url ->
                val tab = if (index == 0) activeWeb else createBrowserTab(forceLegacy = !restoreChromium(url, index)).also {
                    it.visibility = View.GONE
                }
                tabUrls[tab] = url
                deferredLoads.add(tab)
            }
            activeWeb = tabs[launchState!!.getInt("selected_tab").coerceIn(tabs.indices)]
            if (!wasBrowserVisible) showHome() else {
                selectTab(activeWeb)
                if (launchState.getBoolean("immersive")) setFullscreen(true)
                else if (launchState.getBoolean("pinned_mode")) applyDisplayMode(true)
            }
        } else if (!restoredUrl.isNullOrBlank() && wasBrowserVisible) {
            shortcutMode = intent.action == ShortcutManagerHelper.ACTION_OPEN_SHORTCUT
            if (shortcutMode) {
                applyDisplayMode(true)
                activeWeb.loadUrl(restoredUrl)
            } else {
                openSite(restoredUrl, newTab = false, chromium = useChromium)
            }
        } else if (launchState != null && !wasBrowserVisible) {
            shortcutMode = false
            showHome()
        } else if (lastCrash != null) {
            showHome()
            CrashDiagnostics.event(this, "进程异常退出后已进入首页")
        } else {
            handleLaunchIntent(intent, initialLaunch = true)
        }

        if (lastCrash == null) {
            when (savedInstanceState?.getString("mal_screen")) {
                "tabs" -> showTabs()
                "add" -> addPanel(savedInstanceState.getBoolean("mal_add_from_tabs"), savedInstanceState)
            }
            pages.restoreInput(savedInstanceState?.getString("mal_input"))
        }

        if (!shortcutLaunch && lastCrash == null && intent.action == Intent.ACTION_MAIN) {
            val notices = getSharedPreferences("release_notices", MODE_PRIVATE)
            if (!notices.getBoolean("seen_3_0_22", false)) {
                MalDialog(this).setTitle("已更新至 MAL 3.0.22")
                    .setMessage("点「＋」切换在线或本地网页。本地可直接选择 HTML、ZIP 或网站文件夹，确认名称、图标和分类后保存。首页图标已去掉外圈，原有网页无需重新导入。重要存档建议先备份。")
                    .setNegativeButton("继续使用", null)
                    .setPositiveButton("先做完整备份") { _, _ ->
                        startActivity(Intent(this, FullArchiveActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        (application as MinimalBrowserApp).closeForArchive()
                    }.show()
                notices.edit().putBoolean("seen_3_0_22", true).apply()
            }
        }
        if (lastCrash != null) CrashDiagnostics.acknowledgeLaunchCrash(this, lastCrash)
        CrashDiagnostics.event(this, "启动：界面就绪")
        if (!shortcutLaunch) {
            binding.root.post { if (!isDestroyed && !startupFailed) syncPinnedShortcutConfirmations() }
        }
    }

    private fun showStartupFailure(error: Throwable) {
        startupFailed = true
        CrashDiagnostics.record(this, Thread.currentThread(), error)
        CrashDiagnostics.event(this, "启动失败：" + error.javaClass.simpleName)
        android.util.Log.e("MALStartup", "Browser launch failed", error)
        edgeHandler.removeCallbacksAndMessages(null)
        val ui = MalUi(this)
        val body = ui.column().apply {
            val padding = ui.dp(24)
            setPadding(padding, padding, padding, padding)
            gravity = Gravity.CENTER_VERTICAL
        }
        val retry = ui.action("重试启动").apply { setOnClickListener { recreate() } }
        val diagnostics = ui.action("查看崩溃诊断").apply { setOnClickListener { CrashDiagnostics.show(this@MainActivity) } }
        ui.append(body, ui.label("MAL 启动失败", 22, true))
        ui.append(body, ui.label("启动时遇到了错误。可以查看诊断日志或重试。", 14), 12)
        ui.append(body, retry, 20)
        ui.append(body, diagnostics, 8)
        WindowCompat.setDecorFitsSystemWindows(window, true)
        WindowCompat.getInsetsController(window, window.decorView).show(WindowInsetsCompat.Type.systemBars())
        setContentView(body)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { finish() }
        })
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (startupFailed || !::activeWeb.isInitialized) return
        if (handleIncomingBrowserLink(intent)) return
        setIntent(intent)
        if (intent.action == BrowserPrefs.ACTION_MIGRATE_LEGACY_SITES) {
            startActivity(Intent(this, SiteMigrationActivity::class.java))
            return
        }
        handleLaunchIntent(intent, initialLaunch = false)
    }

    override fun onStart() {
        super.onStart()
        // The last IME frame may belong to a window that was stopped mid-animation.
        lastImeBottom = 0
        if (startupFailed || !::activeWeb.isInitialized) return
        if (!mainRendererGone) runCatching { activeWeb.onResume() }
        syncChromiumPageVisibility()
        if (!activeWeb.isChromium && BrowserPrefs.keepAlive(this)) {
            runCatching { startService(Intent(this, KeepAliveService::class.java).setAction(KeepAliveService.ACTION_PAUSE_WEB)) }
        }
    }

    override fun onResume() {
        super.onResume()
        if (startupFailed || !::activeWeb.isInitialized) return
        val resumed = runCatching {
            if (!mainRendererGone) applyUserAgentSetting()
            cefriumBridges.forEach { (tab, bridge) ->
                tab.chromiumBrowser?.takeUnless { it.isClosed() }?.let(bridge::refreshNotificationState)
            }
            if (!browserVisible) {
                syncPinnedShortcutConfirmations(refresh = false)
                refreshHome()
            }
            applySystemUiMode()
            ViewCompat.requestApplyInsets(binding.root)
            if (fullscreen || shortcutMode) scheduleViewportRefresh()
        }.onFailure(::showStartupFailure)
        if (resumed.isFailure) return
        BackupScheduler.rescheduleAll(this)
        BackupManager.maybeRunAutomaticBackups(this)
        UpdateManager.resumePendingWork(this)
        UpdateManager.resumeUpdateAfterBackup(this)
        if (UpdateManager.shouldAutoCheck(this)) {
            // Main browser and pinned website sessions both participate in automatic update checks.
            // Shortcut sessions wait a little longer so the website opens first, then the update dialog can appear.
            val updateCheckDelay = if (intent.action == ShortcutManagerHelper.ACTION_OPEN_SHORTCUT) 1200L else 700L
            binding.root.postDelayed({
                if (!isFinishing && !isDestroyed) UpdateManager.checkAndPrompt(this, manual = false)
            }, updateCheckDelay)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        if (startupFailed || !::activeWeb.isInitialized) {
            super.onSaveInstanceState(outState)
            return
        }
        if (!mainRendererGone && activeWeb !in storageCheckTabs) {
            activeWeb.url?.takeIf { shouldStorePageUrl(activeWeb, it) }?.let { outState.putString(STATE_CURRENT_URL, it) }
        }
        outState.putBoolean("current_engine", activeWeb.isChromium)
        outState.putString("local_export_id", exportId)
        outState.putString("mal_import_mode", pendingImportMode.name)
        pages.saveState(outState)
        val restorable = tabs.filterNot { it in storageCheckTabs }.mapNotNull { page -> tabUrls[page]?.takeIf { shouldStorePageUrl(page, it) }?.let { page to it } }
        outState.putBooleanArray("tab_engines", restorable.map { it.first.isChromium }.toBooleanArray())
        outState.putStringArrayList("legacy_tabs", ArrayList(restorable.filterNot { it.first.isChromium }.map { it.second }))
        outState.putStringArrayList("tab_urls", ArrayList(restorable.map { it.second }))
        outState.putInt("selected_tab", restorable.indexOfFirst { it.first === activeWeb }.coerceAtLeast(0))
        outState.putBoolean("immersive", fullscreen)
        outState.putBoolean("pinned_mode", shortcutMode)
        outState.putBoolean("browser_visible", browserVisible)
        super.onSaveInstanceState(outState)
    }

    override fun onStop() {
        if (startupFailed || !::activeWeb.isInitialized) {
            super.onStop()
            return
        }
        if (!mainRendererGone) runCatching { activeWeb.onPause() }
        syncChromiumPageVisibility(activityVisible = false)
        tabs.firstOrNull { it.chromiumBrowser?.isClosed() == false }?.chromiumBrowser?.let { browser ->
            runCatching { browser.flushCookies() }
        }
        if (tabs.any { !it.isChromium }) {
            sessionWriter.execute { runCatching { CookieManager.getInstance().flush() } }
        }
        if (!(application as MinimalBrowserApp).closingForArchive &&
            activeWeb !in storageCheckTabs && !activeWeb.isChromium && BrowserPrefs.keepAlive(this) &&
            activeWeb !in popupOpeners && activeWeb !in externalReturns && authorizationFor(activeWeb) == null &&
            externalAppOpenedAt?.let { android.os.SystemClock.elapsedRealtime() - it < 5_000L } != true
        ) {
            val url = if (!mainRendererGone) activeWeb.url?.takeIf(UrlTools::isHttpOrHttps) ?: database.getLastUrl() else database.getLastUrl()
            val intent = Intent(this, KeepAliveService::class.java)
                .setAction(KeepAliveService.ACTION_RESUME_WEB)
                .putExtra(KeepAliveService.EXTRA_URL, url)
            runCatching { ContextCompat.startForegroundService(this, intent) }
        }
        super.onStop()
    }

    override fun onDestroy() {
        if (!::binding.isInitialized) {
            super.onDestroy()
            return
        }
        binding.root.viewTreeObserver.removeOnDrawListener(edgeDraw)
        edgeHandler.removeCallbacksAndMessages(null)
        cancelWebFileChooser()
        runCatching { pendingWebPermissionRequest?.deny() }
        pendingWebPermissionRequest = null
        denyPendingCefriumPermission()
        if (isChangingConfigurations) {
            pages.addPage?.draft?.let { draft ->
                // Transfer cleanup responsibility to the recreated Activity.
                draft.selection?.let { pendingLocalImports.remove(it.site) }
                retainedAdd.draft = draft
            }
        }
        runCatching { pages.clear() }
        probes.toList().forEach { probe -> runCatching { probe.stopLoading(); probe.destroy() } }
        probes.clear()
        pendingLocalImports.toList().forEach(::discardImport)
        bridges.values.forEach { runCatching { it.close() } }
        cefriumBridges.values.forEach { runCatching { it.close() } }
        bridges.clear()
        cefriumBridges.clear()
        pendingCookieWrite?.cancel(false)
        sessionWriter.shutdown()
        importWorker.shutdown()
        gridGeneration++
        homeReader.shutdownNow()
        iconDecodeExecutor.shutdownNow()
        iconCache.evictAll()
        // Tear down both engine types through the tab abstraction. Do not dereference
        // tab.webView for a Chromium tab: that would throw and skip native close().
        tabs.toList().forEach { tab ->
            runCatching {
                if (!tab.isChromium) {
                    tab.webView.apply {
                        stopLoading()
                        removeJavascriptInterface(NativeWebBridge.INTERFACE_NAME)
                        webChromeClient = null
                        webViewClient = WebViewClient()
                    }
                }
                (tab.parent as? ViewGroup)?.removeView(tab)
                tab.destroy()
            }
        }
        tabs.clear()
        val pendingPopups = pendingChromiumPopups.toList()
        pendingChromiumPopups.clear()
        pendingPopups.forEach { popup -> runCatching { if (!popup.isClosed()) popup.close() } }
        pendingWebAppLinks.clear()
        continuingWebLinks.clear()
        popupOpeners.clear()
        authorizations.clear()
        externalReturns.clear()
        if (::database.isInitialized) runCatching { database.close() }
        super.onDestroy()
    }

    internal fun saveArchiveSession() {
        if (startupFailed || !::activeWeb.isInitialized) return
        val restorable = tabs.filterNot { it in storageCheckTabs }.mapNotNull { page ->
            tabUrls[page]?.takeIf { shouldStorePageUrl(page, it) }?.let { page to it }
        }
        getSharedPreferences("mal_archive_session", MODE_PRIVATE).edit()
            .putString("tab_engines", restorable.joinToString("") { if (it.first.isChromium) "C" else "W" })
            .putStringSet("legacy_tabs", restorable.filterNot { it.first.isChromium }.map { it.second }.toSet())
            .putString("tabs", JSONArray(restorable.map { it.second }).toString())
            .putInt("selected_tab", restorable.indexOfFirst { it.first === activeWeb }.coerceAtLeast(0))
            .putBoolean("browser_visible", browserVisible)
            .putBoolean("immersive", fullscreen)
            .commit()
    }

    private fun takeArchiveSession(): Bundle? {
        val prefs = getSharedPreferences("mal_archive_session", MODE_PRIVATE)
        val encoded = prefs.getString("tabs", null) ?: return null
        val urls = runCatching { JSONArray(encoded) }.getOrNull() ?: return null
        val state = Bundle().apply {
            prefs.getString("tab_engines", null)?.takeIf { it.length == urls.length() }?.let { engines ->
                putBooleanArray("tab_engines", BooleanArray(engines.length) { engines[it] == 'C' })
            }
            prefs.getStringSet("legacy_tabs", null)?.let { putStringArrayList("legacy_tabs", ArrayList(it)) }
            putStringArrayList("tab_urls", ArrayList(List(urls.length()) { urls.optString(it) }))
            putInt("selected_tab", prefs.getInt("selected_tab", 0))
            putBoolean("browser_visible", prefs.getBoolean("browser_visible", false))
            putBoolean("immersive", prefs.getBoolean("immersive", false))
        }
        prefs.edit().clear().apply()
        return state
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (::binding.isInitialized && level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) pages.trimPreviews()
        when {
            level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND -> iconCache.evictAll()
            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> iconCache.trimToSize((iconCache.maxSize() / 2).coerceAtLeast(1024))
        }
    }

    private fun configureSystemInsets() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        // We apply the IME inset once, on the root. Suppress the extra window pan on
        // Android 11+, keeping adjustResize on Android 10 for compat IME detection.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
            window.isStatusBarContrastEnforced = false
        }
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            cutout = insets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.displayCutout())
            lastSystemInsets = insets.getInsetsIgnoringVisibility(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val imeType = WindowInsetsCompat.Type.ime()
            val wasTyping = lastImeBottom > 0
            val legacyBarLimit = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R && (fullscreen || shortcutMode))
                maxOf(lastSystemInsets.bottom, dp(72)) else 0
            lastImeBottom = keyboardInset(insets.isVisible(imeType), insets.getInsets(imeType).bottom, legacyBarLimit)
            applySystemUiMode()
            if (wasTyping && lastImeBottom == 0) scheduleViewportRefresh()
            WindowInsetsCompat.CONSUMED
        }
        ViewCompat.requestApplyInsets(binding.root)
    }

    private fun scheduleViewportRefresh() {
        if (!browserVisible || mainRendererGone || viewportRefreshPending || !::activeWeb.isInitialized) return
        viewportRefreshPending = true
        binding.tabHost.requestLayout()
        // Wait for the window insets and the native Chromium surface to settle.
        binding.root.postOnAnimation {
            binding.root.postOnAnimation {
                viewportRefreshPending = false
                val page = activeWeb
                if (!isFinishing && !isDestroyed && !startupFailed && browserVisible && !mainRendererGone &&
                    page in tabs && page.isShown && page.isAttachedToWindow && pages.screen == null &&
                    page.width > 0 && page.height > 0 && !page.hasPageError
                ) {
                    page.invalidate()
                    page.evaluateJavascript(
                        "window.dispatchEvent(new Event('resize'));window.visualViewport?.dispatchEvent(new Event('resize'));", null)
                }
            }
        }
    }

    private fun applySystemUiMode() {
        if (!::binding.isInitialized || !::activeWeb.isInitialized) return
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        if (binding.root.background !== topEdge) binding.root.background = topEdge
        val stops = edgeStops?.takeIf { browserVisible && edgePage === activeWeb && edgeUrl == activeWeb.url }
        val chrome = stops?.get(TopEdge.STOPS / 2) ?: browserChromeColor
        val gap = if (browserVisible && BrowserPrefs.avoidCutout(this)) dp(BrowserPrefs.topGap(this)) else 0
        syncFullscreenControls()
        if (fullscreen || shortcutMode) {
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            if (!fullscreen && BrowserPrefs.showStatusBarInShortcut(this)) {
                // Optional top status bar for pinned web-app sessions: keep the bottom navigation
                // hidden, but reserve the real status-bar/cutout space so content is never covered.
                controller.show(WindowInsetsCompat.Type.statusBars())
                controller.hide(WindowInsetsCompat.Type.navigationBars())
                binding.root.setPadding(
                    lastSystemInsets.left,
                    lastSystemInsets.top,
                    lastSystemInsets.right,
                    lastImeBottom
                )
                val topColor = chrome
                controller.isAppearanceLightStatusBars = ColorUtils.calculateLuminance(topColor) > 0.5
            } else {
                if (BrowserPrefs.avoidCutout(this)) {
                    binding.root.setPadding(cutout.left, maxOf(cutout.top - verifiedClearance(), gap),
                        cutout.right, maxOf(cutout.bottom, lastImeBottom))
                } else {
                    binding.root.setPadding(0, 0, 0, lastImeBottom)
                }
                controller.hide(WindowInsetsCompat.Type.systemBars())
            }
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
            binding.root.setPadding(
                lastSystemInsets.left,
                lastSystemInsets.top,
                lastSystemInsets.right,
                maxOf(lastSystemInsets.bottom, lastImeBottom)
            )
            val topColor = if (browserVisible) chrome else ContextCompat.getColor(this, R.color.surface)
            controller.isAppearanceLightStatusBars = ColorUtils.calculateLuminance(topColor) > 0.5
            controller.isAppearanceLightNavigationBars = ColorUtils.calculateLuminance(topColor) > 0.5
        }
        topEdge.update(if (browserVisible) chrome else ContextCompat.getColor(this, R.color.surface),
            stops, binding.root.paddingTop, binding.root.paddingLeft, binding.root.width - binding.root.paddingRight)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!startupFailed && hasFocus && browserVisible && (shortcutMode || fullscreen)) {
            applySystemUiMode()
            ViewCompat.requestApplyInsets(binding.root)
        }
    }

    private fun configureBrowserUi() {
        val ui = MalUi(this)
        homeEditBar = LinearLayout(this).apply {
            visibility = View.GONE
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(4), dp(12), dp(4))
            addView(ui.label("点图标编辑网页", 14, true), LinearLayout.LayoutParams(0, -2, 1f))
            addView(ui.action("更多").apply { setOnClickListener { manageHome() } })
            addView(ui.action("完成", true).apply { setOnClickListener { setHomeEditing(false) } },
                LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
        }
        binding.homeScreen.addView(homeEditBar, binding.homeScreen.indexOfChild(binding.homeScroll))
        binding.manageButton.setOnClickListener { setHomeEditing(!editingHome) }
        binding.searchButton.setOnClickListener { searchHome() }
        binding.addWebsiteButton.setOnClickListener { addPanel() }
        binding.homeTabButton.setOnClickListener { showHome() }
        binding.testTabButton.setOnClickListener { addPanel() }
        binding.settingsTabButton.setOnClickListener { startActivity(Intent(this, SettingsActivity::class.java)) }
        binding.openButton.setOnClickListener { activeWeb.reload() }
        binding.urlInput.setOnEditorActionListener { _, actionId, event ->
            val enterPressed = event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_UP
            if (actionId == EditorInfo.IME_ACTION_GO || enterPressed) {
                openTypedUrl(); true
            } else false
        }
        binding.backButton.setOnClickListener { showTabs() }
        configureFloatingButton()
        binding.browserMenuButton.setOnClickListener { showBrowserMenu() }
        configureWebsiteDragging()
        binding.homeScroll.setOnScrollChangeListener { _: View, _: Int, _: Int, _: Int, _: Int -> scheduleHomeIcons() }
        binding.websiteList.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> scheduleHomeIcons() }
    }

    private fun configureBackHandling() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    lastImeBottom > 0 -> WindowCompat.getInsetsController(window, window.decorView).hide(WindowInsetsCompat.Type.ime())
                    pages.back() -> Unit
                    editingHome -> setHomeEditing(false)
                    browserVisible && (fullscreen || shortcutMode) && binding.browserHeader.visibility == View.VISIBLE ->
                        setToolbarVisible(false)
                    browserVisible && !mainRendererGone && activeWeb.canGoBack() -> activeWeb.goBack()
                    browserVisible && activeWeb in popupOpeners -> closeTab(activeWeb)
                    shortcutMode -> finish()
                    browserVisible -> showHome()
                    else -> finish()
                }
            }
        })
    }

    @Suppress("SetJavaScriptEnabled")
    private fun createBrowserTab(
        forceLegacy: Boolean = false,
        forceChromium: Boolean = false
    ): BrowserTab {
        require(!(forceLegacy && forceChromium)) { "不能同时强制选择 WebView 和 Chromium。" }
        val useChromium = forceChromium || !forceLegacy
        val tab = if (useChromium) BrowserTab.chromium(this) else BrowserTab(this, WebView(this))
        try {
            tabs.add(tab)
            binding.tabHost.addView(tab)
            tab.setPageVisible(false)
            configureBrowserTab(tab)
        } catch (error: Throwable) {
            runCatching { bridges.remove(tab)?.close() }
            runCatching { cefriumBridges.remove(tab)?.close() }
            tabs.remove(tab)
            runCatching { binding.tabHost.removeView(tab) }
            runCatching { tab.destroy() }
            throw error
        }
        return tab
    }

    private fun applyPendingCookiesToChromium(tab: BrowserTab, url: String) {
        val browser = tab.chromiumBrowser ?: return
        if (tab in storageCheckTabs) return
        val state = SiteMigrationArchive.pendingState(this, url) ?: return
        if (state.optBoolean("cookiesApplied")) return

        val origin = state.optString("origin")
        val sourceUrl = state.optString("url")
            .takeIf { SiteMigrationArchive.originOf(it) == origin }
            ?: url
        var allWritesSucceeded = true
        val cookies = state.optString("cookies")
        if (cookies.isNotBlank()) {
            cookies.split(';').forEach { part ->
                val pair = part.trim()
                val separator = pair.indexOf('=')
                if (separator > 0) {
                    val name = pair.substring(0, separator).trim()
                    val value = pair.substring(separator + 1).trim()
                    if (name.isNotBlank() && runCatching {
                        browser.setCookie(sourceUrl, name, value)
                    }.isFailure) {
                        allWritesSucceeded = false
                    }
                }
            }
            if (runCatching { browser.flushCookies() }.isFailure) allWritesSucceeded = false
        }
        if (allWritesSucceeded) {
            SiteMigrationArchive.markCookiesApplied(this, url)
        } else {
            android.util.Log.w("MALMigration", "Cookie restore will be retried for origin " + origin)
        }
    }

    private fun restorePendingLocalStorage(tab: BrowserTab, url: String) {
        if (tab in storageCheckTabs) return
        val state = SiteMigrationArchive.pendingState(this, url) ?: return
        val origin = state.optString("origin")
        if (origin.isBlank() || SiteMigrationArchive.originOf(url) != origin) return
        if (state.optBoolean("localStorageApplied")) return

        val storage = state.optJSONObject("localStorage") ?: JSONObject()
        if (storage.length() == 0) {
            SiteMigrationArchive.markLocalStorageApplied(this, url)
            return
        }
        if (!pendingLocalStorageOrigins.add(origin)) return

        val script = "(function(){try{if(location.origin!==" +
            JSONObject.quote(origin) +
            ")return 'origin-mismatch';var data=" +
            storage.toString() +
            ";Object.keys(data).forEach(function(k){if(localStorage.getItem(k)===null)localStorage.setItem(k,String(data[k]));});return 'ok';}catch(e){return 'error:'+String(e);}})()"

        tab.evaluateJavascript(script) { raw ->
            pendingLocalStorageOrigins.remove(origin)
            if (isDestroyed) return@evaluateJavascript
            val result = runCatching {
                org.json.JSONTokener(raw.orEmpty()).nextValue() as? String
            }.getOrNull()
            if (result == "ok") {
                SiteMigrationArchive.markLocalStorageApplied(this, url)
                tab.reload()
            } else if (result?.startsWith("error:") == true) {
                android.util.Log.w("MALMigration", "Could not restore localStorage for origin " + origin + ": " + result)
            }
        }
    }

    private fun chromiumFailureText(error: Throwable): String {
        val messages = linkedSetOf<String>()
        CefriumRuntime.failureReason()?.takeIf { it.isNotBlank() }
            ?.let { messages.add("运行时配置：$it") }
        generateSequence(error) { it.cause }.forEach { cause ->
            val message = cause.message?.trim().orEmpty()
            messages.add(cause.javaClass.simpleName + if (message.isBlank()) "" else ": " + message)
        }
        return messages.joinToString("；").ifBlank { error.javaClass.simpleName }
    }

    private fun showTabCreationFailure(stage: String, error: Throwable) {
        CrashDiagnostics.record(this, Thread.currentThread(), error)
        val diagnostic = buildString {
            append("阶段：").append(stage).append("\n\n")
            append("原因：").append(chromiumFailureText(error)).append("\n\n")
            append(android.util.Log.getStackTraceString(error))
        }
        android.util.Log.e("MALStartup", "Tab creation failed: " + stage, error)
        val body = TextView(this).apply {
            text = diagnostic
            textSize = 13f
            setTextIsSelectable(true)
            setPadding(dp(18), dp(12), dp(18), dp(12))
        }
        val scroll = android.widget.ScrollView(this).apply {
            addView(body)
            layoutParams = ViewGroup.LayoutParams(-1, dp(320))
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("网页标签打开失败")
            .setView(scroll)
            .setPositiveButton("知道了", null)
            .setNeutralButton("复制诊断信息") { _, _ ->
                getSystemService(android.content.ClipboardManager::class.java)
                    ?.setPrimaryClip(ClipData.newPlainText("MAL Chromium diagnostics", diagnostic))
                Toast.makeText(this, "诊断信息已复制", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun openMigratedUrlInChromium(
        url: String,
        forceNew: Boolean,
        pinnedMode: Boolean = false
    ) {
        if (!UrlTools.isHttpOrHttps(url)) {
            Toast.makeText(this, "这个地址暂不支持通过 C 引擎迁移。", Toast.LENGTH_SHORT).show()
            return
        }

        val page = try {
            val canReuseCurrentChromium = activeWeb.isChromium &&
                (!forceNew || (activeWeb.url.isNullOrBlank() && activeWeb !in tabUrls))
            if (canReuseCurrentChromium) activeWeb else createBrowserTab(forceChromium = true)
        } catch (error: Throwable) {
            showChromiumMigrationFailure(url, error, forceNew, pinnedMode)
            return
        }

        pages.clear()
        tabUrls[page] = url
        selectTab(page)
        applyPendingCookiesToChromium(page, url)
        page.loadUrl(url)
        if (pinnedMode) applyDisplayMode(true)
    }

    private fun showChromiumMigrationFailure(
        url: String,
        error: Throwable,
        forceNew: Boolean,
        pinnedMode: Boolean
    ) {
        val detail = chromiumFailureText(error).take(700)
        android.util.Log.e("MALChromium", "Could not migrate URL to Chromium: $url", error)
        MalDialog(this)
            .setTitle("C 引擎打开失败")
            .setMessage("内置 Chromium 没能打开这个网站。\n\n错误原因：$detail\n\n本次没有迁移成功。原 Web 页面、Cookie 和网站数据均保留。你可以稍后重试，或暂时使用 Web 引擎打开。")
            .setNegativeButton("保留当前页面", null)
            .setPositiveButton("使用 Web 打开") { _, _ ->
                openUrlInLegacy(url, forceNew, pinnedMode)
            }
            .show()
    }

    private fun openUrlInLegacy(url: String, forceNew: Boolean, pinnedMode: Boolean) {
        val canReuseCurrentLegacy = !activeWeb.isChromium &&
            (!forceNew || (activeWeb.url.isNullOrBlank() && activeWeb !in tabUrls))
        val page = if (canReuseCurrentLegacy) activeWeb else createBrowserTab(forceLegacy = true)
        pages.clear()
        tabUrls[page] = url
        selectTab(page)
        page.loadUrl(url)
        if (pinnedMode) applyDisplayMode(true)
    }

    private fun configureBrowserTab(tab: BrowserTab) {
        tab.onReturnHome = ::showHome
        if (tab.isChromium) configureCefriumTab(tab) else configureWebView(tab)
    }

    @Suppress("SetJavaScriptEnabled")
    private fun configureCefriumTab(tab: BrowserTab) {
        val browser = tab.chromiumBrowser ?: return
        val bridge = CefriumNativeWebBridge(
            context = this,
            browserProvider = { tab.chromiumBrowser },
            notificationToggle = { BrowserPrefs.webNotifications(this) },
            onPageScroll = { tab.dispatchPageScrollChanged() }
        )
        cefriumBridges[tab] = bridge
        bridge.install(browser)
        browser.setMediaPlaybackRequiresUserGesture(true)
        if (BrowserPrefs.desktopMode(this)) browser.setUserAgentOverride(buildUserAgent())
        browser.setNavigationClient(object : CefriumNavigationClient {
            override fun onBeforeNavigate(
                browser: CefriumBrowser,
                request: CefriumNavigationRequest
            ): Boolean {
                val url = request.url
                if (UrlTools.isHttpOrHttps(url)) applyPendingCookiesToChromium(tab, url)
                if (localSites.isLocalUrl(url)) {
                    val mainFrameMissing = request.isForMainFrame && !localSites.hasEntry(url)
                    if (mainFrameMissing || !localSites.registerCefrium(browser.profile, url)) {
                        if (request.isForMainFrame) showNavigationError(tab, url, "本地网页文件不存在或无法打开。")
                        return true
                    }
                }
                return handleBrowserNavigation(
                    tab, url, request.isForMainFrame, request.hasGesture(), request.method
                )
            }

            override fun onLoadStart(browser: CefriumBrowser, url: String) {
                observeAuthorization(tab, url)
                tab.pageLoading(url)
                if (clearancePage === tab) clearancePage = null
                chromiumMetadataRequestedUrls.remove(tab)
                if (url.isNotBlank()) tabUrls[tab] = url
                if (!isActiveTab(tab)) return
                pendingWebPermissionRequest?.deny()
                pendingWebPermissionRequest = null
                denyPendingCefriumPermission(tab)
                lastPageTitle = ""
                lastFavicon = null
                binding.loadingProgress.visibility = View.VISIBLE
                if (!shortcutMode || BrowserPrefs.showStatusBarInShortcut(this@MainActivity)) {
                    setBrowserChromeColor(Color.WHITE)
                }
            }

            override fun onUrlChanged(browser: CefriumBrowser, url: String) {
                if (url.isNotBlank()) tabUrls[tab] = url
                if (isActiveTab(tab) && browserVisible) binding.urlInput.setText(url)
            }

            override fun onDocumentAvailable(browser: CefriumBrowser) {
                tab.pageAvailable()
            }

            override fun onLoadError(browser: CefriumBrowser, error: CefriumLoadError) {
                if (error.errorCode == -3) return // A navigation was intentionally cancelled.
                val message = when (error.errorCode) {
                    -105 -> "找不到网站地址。"
                    -106 -> "当前设备未连接网络。"
                    -102 -> "网站拒绝连接。"
                    -7, -118 -> "连接网站超时。"
                    else -> "网页加载失败（代码 ${error.errorCode}）。"
                }
                showNavigationError(tab, error.failedUrl.orEmpty(), message)
            }

            override fun onRenderProcessUnresponsive(browser: CefriumBrowser) {
                tab.rendererUnresponsive()
            }

            override fun onRenderProcessResponsive(browser: CefriumBrowser) {
                tab.rendererResponsive()
            }

            override fun onLoadingStateChanged(
                browser: CefriumBrowser,
                loading: Boolean,
                canGoBack: Boolean,
                canGoForward: Boolean
            ) {
                if (tab.hasPageError) return
                if (!loading) {
                    tab.pageAvailable()
                    runCatching { browser.flushCookies() }
                    val loadedUrl = browser.url.orEmpty()
                    if (UrlTools.isHttpOrHttps(loadedUrl)) {
                        restorePendingLocalStorage(tab, loadedUrl)
                    }
                    if (shouldStorePageUrl(tab, loadedUrl) || loadedUrl.startsWith("file:", true)) {
                        collectChromiumPageMetadata(tab, browser, loadedUrl)
                    }
                }
                if (!isActiveTab(tab)) return
                binding.loadingProgress.visibility = if (loading) View.VISIBLE else View.GONE
                if (!loading) {
                    val url = browser.url.orEmpty()
                    if (UrlTools.isHttpOrHttps(url)) {
                        if (shouldStorePageUrl(tab, url)) {
                            if (tab !in storageCheckTabs) database.saveLastUrl(url, tab.isChromium)
                            database.markWebsiteOpened(url)
                        }
                        binding.urlInput.setText(url)
                        updatePageChromeColor(tab)
                    }
                }
                updateNavButtons()
            }

            override fun onProgressChanged(browser: CefriumBrowser, percent: Int) {
                if (!isActiveTab(tab) || tab.hasPageError) return
                binding.loadingProgress.progress = percent.coerceIn(0, 100)
                binding.loadingProgress.visibility = if (percent in 1..99) View.VISIBLE else View.GONE
            }

            override fun onRenderProcessTerminated(
                browser: CefriumBrowser,
                status: CefriumRendererTerminationStatus,
                errorCode: Int
            ) {
                handleChromiumRendererGone(tab, status, errorCode)
            }
        })

        browser.setChromeClient(object : CefriumChromeClient {
            override fun onContextMenu(browser: CefriumBrowser, menu: CefriumContextMenu): Boolean {
                if (!isActiveTab(tab) || !browserVisible || isFinishing || isDestroyed) return false
                if (!menu.isEditable && menu.selectionText.isNullOrBlank() && menu.linkUrl.isNullOrBlank()) {
                    return false
                }
                val items = menu.items.filter { it.isEnabled && !it.label.isNullOrBlank() }
                val selected = menu.selectionText.orEmpty()
                if (items.isEmpty() && selected.isBlank()) return false
                val labels = items.map {
                    when (it.label.lowercase(Locale.ROOT)) {
                        "cut" -> "剪切"
                        "copy" -> "复制"
                        "paste" -> "粘贴"
                        "select all" -> "全选"
                        "copy link", "copy link address" -> "复制链接"
                        else -> it.label
                    }
                }
                val offerCopy = selected.isNotBlank() && labels.none { it == "复制" }
                var handled = false
                return tab.startActionMode(object : android.view.ActionMode.Callback2() {
                    override fun onCreateActionMode(mode: android.view.ActionMode, actions: android.view.Menu): Boolean {
                        val names = if (offerCopy) labels + "复制" else labels
                        names.forEachIndexed { index, name ->
                            actions.add(0, index + 1, index, name)
                                .setShowAsAction(android.view.MenuItem.SHOW_AS_ACTION_IF_ROOM)
                        }
                        return true
                    }
                    override fun onGetContentRect(mode: android.view.ActionMode, view: View, outRect: android.graphics.Rect) =
                        tab.copyContextAnchor(outRect)
                    override fun onPrepareActionMode(mode: android.view.ActionMode, actions: android.view.Menu) = false
                    override fun onActionItemClicked(mode: android.view.ActionMode, item: android.view.MenuItem): Boolean {
                        if (!browser.isClosed() && isActiveTab(tab)) {
                            val action = items.getOrNull(item.itemId - 1)
                            if (action != null) {
                                handled = true
                                action.execute()
                            } else {
                                getSystemService(android.content.ClipboardManager::class.java)
                                    ?.setPrimaryClip(ClipData.newPlainText("网页文字", selected))
                            }
                        }
                        mode.finish()
                        return true
                    }
                    override fun onDestroyActionMode(mode: android.view.ActionMode) {
                        if (!handled && !browser.isClosed()) menu.cancel()
                    }
                }, android.view.ActionMode.TYPE_FLOATING) != null
            }

            override fun onTitleChanged(browser: CefriumBrowser, title: String) {
                if (isActiveTab(tab)) lastPageTitle = title
                val pageUrl = browser.url ?: tabUrls[tab]
                if (!pageUrl.isNullOrBlank() && (shouldStorePageUrl(tab, pageUrl) || pageUrl.startsWith("file:", true))) {
                    siteMetadataRepository.record(
                        pageUrl,
                        title = title,
                        isLocalSite = localSites.isLocalUrl(pageUrl) || pageUrl.startsWith("file:", true),
                        metadataStatus = "title"
                    )
                }
            }

            override fun onFaviconUrlsChanged(browser: CefriumBrowser, urls: List<String>) {
                val pageUrl = browser.url ?: tabUrls[tab] ?: return
                if (!shouldStorePageUrl(tab, pageUrl) && !pageUrl.startsWith("file:", true)) return
                if (urls.isEmpty()) {
                    collectChromiumPageMetadata(tab, browser, pageUrl)
                    return
                }
                SiteIdentityHelper.fetchBestBitmapForChromium(browser, pageUrl, urls) { bitmap ->
                    if (bitmap != null) {
                        persistChromiumIdentity(
                            tab, browser, pageUrl, bitmap, urls.firstOrNull(),
                            "chromium_favicon", if (localSites.isLocalUrl(pageUrl) || pageUrl.startsWith("file:", true)) 85 else 80,
                            browser.title
                        )
                    }
                }
            }

            override fun onCreateWindow(
                browser: CefriumBrowser,
                popup: CefriumBrowser,
                url: String,
                isUserGesture: Boolean
            ): Boolean {
                if (!canOpenPagePopup(tab, isUserGesture)) return false
                val opener = PopupOpener(tab, shortcutMode, fullscreen)
                pendingChromiumPopups.add(popup)
                CrashDiagnostics.event(this@MainActivity, "Chromium 请求新窗口")
                binding.root.post {
                    if (!pendingChromiumPopups.remove(popup) || popup.isClosed()) return@post
                    if (isFinishing || isDestroyed || tab !in tabs || !isActiveTab(tab)) {
                        runCatching { popup.close() }
                        return@post
                    }
                    var child: BrowserTab? = null
                    runCatching {
                        val popupTab = BrowserTab(this@MainActivity, popup)
                        child = popupTab
                        tabs.add(popupTab)
                        binding.tabHost.addView(popupTab)
                        popupOpeners[popupTab] = opener
                        configureBrowserTab(popupTab)
                        observeAuthorization(popupTab, url)
                        pages.clear()
                        selectTab(popupTab)
                        CrashDiagnostics.event(this@MainActivity, "Chromium 新窗口已显示")
                    }.onFailure {
                        CrashDiagnostics.event(this@MainActivity, "Chromium 新窗口失败 " + it.javaClass.simpleName)
                        if (child != null) closeTab(checkNotNull(child))
                        else runCatching { if (!popup.isClosed()) popup.close() }
                        if (isActiveTab(tab) && UrlTools.isHttpOrHttps(url) &&
                            !WebAuthorization.isDiscordAuthorization(url) && WebAuthorization.returnTarget(url) == null
                        ) {
                            tab.loadUrl(url)
                        } else {
                            showPopupFailure(tab)
                        }
                    }
                }
                return true
            }

            override fun onCloseWindow(browser: CefriumBrowser, popup: CefriumBrowser) {
                if (pendingChromiumPopups.remove(popup)) return
                val page = tabs.firstOrNull { it.chromiumBrowser === popup } ?: return
                binding.root.post {
                    if (!isDestroyed) closeTab(page, browserAlreadyClosing = true)
                }
            }

            override fun onFullscreenChanged(browser: CefriumBrowser, fullscreen: Boolean) {
                runOnUiThread {
                    if (isFinishing || isDestroyed || !browserVisible || !isActiveTab(tab) || tab !in tabs) return@runOnUiThread
                    // A page may exit HTML fullscreen without owning MAL's immersive or shortcut mode.
                    if (fullscreen) {
                        if (!this@MainActivity.fullscreen && !shortcutMode) {
                            setFullscreen(true)
                            pageFullscreenOwner = tab
                        } else setToolbarVisible(false)
                    } else if (pageFullscreenOwner === tab) setFullscreen(false)
                }
            }

            override fun onPermissionRequest(browser: CefriumBrowser, request: CefriumPermissionRequest) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed && tab in tabs && isActiveTab(tab) && browserVisible) {
                        promptCefriumPermissions(tab, request)
                    } else {
                        runCatching { request.deny() }
                    }
                }
            }

            override fun onPermissionRequestCanceled(browser: CefriumBrowser, request: CefriumPermissionRequest) {
                if (pendingCefriumPermissionRequest === request) {
                    pendingCefriumPermissionRequest = null
                    pendingCefriumPermissionTab = null
                }
            }
        })
        browser.setDownloadClient(object : CefriumDownloadClient {
            private val notified = mutableSetOf<Int>()
            private val delegatedToDownloadManager = mutableSetOf<Int>()

            override fun onBeforeDownload(
                browser: CefriumBrowser,
                item: CefriumBrowser.DownloadItem,
                callback: CefriumBrowser.BeforeDownloadCallback
            ) {
                val url = item.url.orEmpty()
                if (!UrlTools.isHttpOrHttps(url) || !item.method.equals("GET", ignoreCase = true)) {
                    callback.allow(null)
                    return
                }
                runCatching {
                    browser.evaluateJavaScript("navigator.userAgent") { rawUserAgent ->
                        val userAgent = runCatching {
                            org.json.JSONTokener(rawUserAgent.orEmpty()).nextValue() as? String
                        }.getOrNull() ?: if (BrowserPrefs.desktopMode(this@MainActivity)) buildUserAgent() else null
                        runCatching {
                            browser.profile.cookieManager.getCookie(url) { cookie ->
                                if (browser.isClosed()) {
                                    runCatching { callback.cancel() }
                                    return@getCookie
                                }
                                val suggestedName = item.suggestedName.orEmpty()
                                    .substringAfterLast('/')
                                    .substringAfterLast('\\')
                                    .replace(Regex("[\\r\\n\\\"]"), "")
                                    .take(120)
                                val disposition = suggestedName.takeIf { it.isNotBlank() }
                                    ?.let { "attachment; filename=\"$it\"" }
                                if (enqueueDownload(url, userAgent, disposition, item.mimeType, cookie, useWebViewCookies = false)) {
                                    delegatedToDownloadManager.add(item.id)
                                    callback.cancel()
                                } else {
                                    callback.allow(null)
                                }
                            }
                        }.onFailure {
                            runCatching { callback.allow(null) }
                        }
                    }
                }.onFailure {
                    runCatching { callback.allow(null) }
                }
            }

            override fun onDownloadUpdated(browser: CefriumBrowser, item: CefriumBrowser.DownloadItem) {
                if (browser.isClosed() || delegatedToDownloadManager.contains(item.id)) return
                if (item.isComplete && notified.add(item.id)) {
                    runOnUiThread {
                        Toast.makeText(this@MainActivity, "下载完成：" + item.suggestedName.orEmpty(), Toast.LENGTH_LONG).show()
                    }
                } else if ((item.isInterrupted || item.isCanceled) && notified.add(item.id)) {
                    runOnUiThread {
                        Toast.makeText(this@MainActivity, "下载未完成：" + item.suggestedName.orEmpty(), Toast.LENGTH_LONG).show()
                    }
                }
            }
        })
        browser.setPageVisible(isActiveTab(tab) && browserVisible)
        tab.setOnPageScrollChangeListener {
            if (isActiveTab(tab)) lastPageScrollAt = android.os.SystemClock.uptimeMillis()
        }
    }

    private fun configureWebView(tab: BrowserTab) {
        val target = tab.webView
        val nativeBridge = NativeWebBridge(this, { target }, { BrowserPrefs.webNotifications(this) })
        bridges[tab] = nativeBridge
        if (BuildConfig.DEBUG) WebView.setWebContentsDebuggingEnabled(true)
        WebViewCompatibility.applyVisibleProfile(
            webView = target,
            context = this,
            supportMultipleWindows = true,
            mediaPlaybackRequiresGesture = true
        )
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(target, true)
        }
        target.addJavascriptInterface(nativeBridge, NativeWebBridge.INTERFACE_NAME)
        NativeWebBridge.installDocumentStartScript(target)
        tab.setOnPageScrollChangeListener {
            if (isActiveTab(tab)) lastPageScrollAt = android.os.SystemClock.uptimeMillis()
        }

        target.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): android.webkit.WebResourceResponse? =
                localSites.response(request) ?: super.shouldInterceptRequest(view, request)

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                url?.let {
                    observeAuthorization(tab, it)
                    tab.pageLoading(it)
                }
                if (clearancePage === tab) clearancePage = null
                view.evaluateJavascript(NativeWebBridge.injectionScript(), null)
                if (url != null) tabUrls[tab] = url
                if (isActiveTab(tab)) { pendingWebPermissionRequest?.deny(); pendingWebPermissionRequest = null }
                if (!isActiveTab(tab)) return
                lastPageTitle = ""
                lastFavicon = null
                binding.loadingProgress.visibility = View.VISIBLE


                if (!shortcutMode || BrowserPrefs.showStatusBarInShortcut(this@MainActivity)) setBrowserChromeColor(Color.WHITE)
                super.onPageStarted(view, url, favicon)
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url.toString()
                if (handleBrowserNavigation(tab, url, request.isForMainFrame, request.hasGesture(), request.method)) {
                    return true
                }
                if (UrlTools.isHttpOrHttps(url) && request.isForMainFrame && isActiveTab(tab) &&
                    tab !in storageCheckTabs && tab !in popupOpeners && authorizationFor(tab) == null &&
                    !WebAuthorization.isOAuthResponse(url) &&
                    BrowserPrefs.isChromiumMigratedUrl(this@MainActivity, url)
                ) {
                    openMigratedUrlInChromium(url, forceNew = false, pinnedMode = shortcutMode)
                    return true
                }
                return false
            }

            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                if (!shortcutMode || BrowserPrefs.showStatusBarInShortcut(this@MainActivity)) {
                    tab.postDelayed({ updatePageChromeColor(tab) }, 120L)
                }
            }

            override fun onPageCommitVisible(view: WebView, url: String) {
                tab.pageAvailable()
            }

            override fun onReceivedError(
                view: WebView, request: WebResourceRequest, error: android.webkit.WebResourceError
            ) {
                if (!request.isForMainFrame) return
                val message = when (error.errorCode) {
                    WebViewClient.ERROR_HOST_LOOKUP -> "找不到网站地址。"
                    WebViewClient.ERROR_CONNECT -> "无法连接网站。"
                    WebViewClient.ERROR_TIMEOUT -> "连接网站超时。"
                    WebViewClient.ERROR_FAILED_SSL_HANDSHAKE -> "网站的安全连接未能建立。"
                    else -> "网页加载失败（代码 ${error.errorCode}）。"
                }
                showNavigationError(tab, request.url.toString(), message)
            }

            override fun onReceivedHttpError(
                view: WebView, request: WebResourceRequest, response: android.webkit.WebResourceResponse
            ) {
                if (!request.isForMainFrame) return
                val url = request.url.toString()
                val message = if (localSites.isLocalUrl(url) && response.statusCode == 404) {
                    "本地网页入口文件不存在。"
                } else {
                    "网站返回错误（HTTP ${response.statusCode}）。"
                }
                showNavigationError(tab, url, message, showServerPage = !localSites.isLocalUrl(url))
            }

            override fun onPageFinished(view: WebView, url: String) {
                super.onPageFinished(view, url)
                if (tab.hasPageError) return
                tab.pageAvailable()
                view.evaluateJavascript(NativeWebBridge.injectionScript(), null)
                if (!isActiveTab(tab)) return
                binding.loadingProgress.visibility = View.GONE
                if (UrlTools.isHttpOrHttps(url)) {
                    if (pendingCookieWrite?.isDone != false) {
                        pendingCookieWrite = sessionWriter.schedule({ CookieManager.getInstance().flush() },
                            5, java.util.concurrent.TimeUnit.SECONDS)
                    }
                    if (shouldStorePageUrl(tab, url)) {
                        if (tab !in storageCheckTabs) database.saveLastUrl(url, tab.isChromium)
                        database.markWebsiteOpened(url)
                        resolveVisiblePageIdentity(view, url)
                        if (tab !in storageCheckTabs) notifyKeepAliveUrl(url)
                    }
                    binding.urlInput.setText(url)
                    updatePageChromeColor(tab)
                }
                updateNavButtons()
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                return handleMainRendererGone(tab, detail)
            }
        }

        target.webChromeClient = object : WebChromeClient() {
            override fun onReceivedTitle(view: WebView, title: String?) {
                if (!isActiveTab(tab)) return
                lastPageTitle = title.orEmpty()

                super.onReceivedTitle(view, title)
            }

            override fun onReceivedIcon(view: WebView, icon: Bitmap?) {
                if (!isActiveTab(tab)) return
                lastFavicon = icon
                super.onReceivedIcon(view, icon)
            }

            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                if (!isActiveTab(tab)) return
                binding.loadingProgress.progress = newProgress
                binding.loadingProgress.visibility = if (newProgress in 1..99) View.VISIBLE else View.GONE
                super.onProgressChanged(view, newProgress)
            }

            override fun onShowFileChooser(
                webView: WebView,
                filePathCallback: ValueCallback<Array<Uri>>,
                fileChooserParams: FileChooserParams
            ): Boolean {
                cancelWebFileChooser()
                fileChooserCallback = filePathCallback
                fileChooserPage = tab
                val wantsCameraCapture = fileChooserParams.isCaptureEnabled && acceptsImages(fileChooserParams)
                if (wantsCameraCapture &&
                    ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED
                ) {
                    pendingFileChooserParams = fileChooserParams
                    cameraPermissionForChooser.launch(Manifest.permission.CAMERA)
                } else launchFileChooser(fileChooserParams)
                return true
            }

            override fun onPermissionRequest(request: PermissionRequest) {
                runOnUiThread { if (isActiveTab(tab) && browserVisible) promptWebPermissions(request) else request.deny() }
            }

            override fun onPermissionRequestCanceled(request: PermissionRequest) {
                if (pendingWebPermissionRequest == request) pendingWebPermissionRequest = null
                super.onPermissionRequestCanceled(request)
            }

            override fun onCreateWindow(
                view: WebView,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: android.os.Message
            ): Boolean {
                if (!canOpenPagePopup(tab, isUserGesture)) return false
                val transport = resultMsg.obj as? WebView.WebViewTransport ?: return false
                val opener = PopupOpener(tab, shortcutMode, fullscreen)
                CrashDiagnostics.event(this@MainActivity, "WebView 请求新窗口")
                val popupTab = runCatching { createBrowserTab(forceLegacy = true) }.getOrElse {
                    CrashDiagnostics.event(this@MainActivity, "WebView 新窗口创建失败 " + it.javaClass.simpleName)
                    showPopupFailure(tab)
                    return false
                }
                popupOpeners[popupTab] = opener
                transport.webView = popupTab.webView
                binding.root.post {
                    if (isDestroyed || isFinishing || popupTab !in tabs) return@post
                    val openerStillActive = isActiveTab(tab) && browserVisible
                    if (openerStillActive) runCatching {
                        pages.clear()
                        selectTab(popupTab)
                        CrashDiagnostics.event(this@MainActivity, "WebView 新窗口已显示")
                    }.onFailure {
                        CrashDiagnostics.event(this@MainActivity, "WebView 新窗口显示失败 " + it.javaClass.simpleName)
                    }
                    runCatching { resultMsg.sendToTarget() }.onFailure {
                        CrashDiagnostics.event(this@MainActivity, "WebView 新窗口连接失败 " + it.javaClass.simpleName)
                        closeTab(popupTab)
                        showPopupFailure(tab)
                    }
                }
                return true
            }

            override fun onCloseWindow(window: WebView) {
                if (window !== target || tab !in popupOpeners) return
                binding.root.post { if (!isDestroyed) closeTab(tab) }
            }
        }

        target.setDownloadListener(DownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            if (url.startsWith("blob:") || url.startsWith("data:")) {
                val fileName = URLUtil.guessFileName("https://mal.local/file", contentDisposition, mimeType)
                target.evaluateJavascript(
                    "window.__MALSaveBlobUrl && window.__MALSaveBlobUrl(${JSONObject.quote(url)}, ${JSONObject.quote(fileName)});",
                    null
                )
            } else enqueueDownload(url, userAgent, contentDisposition, mimeType)
        })
    }

    private fun handleLaunchIntent(intent: Intent, initialLaunch: Boolean) {
        if (handleIncomingBrowserLink(intent)) return
        if (intent.action == BrowserPrefs.ACTION_MIGRATE_LEGACY_SITES) {
            startActivity(Intent(this, SiteMigrationActivity::class.java))
            return
        }
        if (intent.action == BrowserPrefs.ACTION_OPEN_MIGRATED_SITE) {
            val migrationUrl = intent.getStringExtra(BrowserPrefs.EXTRA_MIGRATED_URL)
                ?.takeIf(UrlTools::isHttpOrHttps)
            if (migrationUrl != null) {
                currentShortcutId = null
                shortcutMode = false
                openMigratedUrlInChromium(migrationUrl, forceNew = false)
                return
            }
        }
        intent.getStringExtra(EXTRA_RENDERER_RECOVERY_URL)?.takeIf(UrlTools::isHttpOrHttps)?.let { recoveryUrl ->
            intent.removeExtra(EXTRA_RENDERER_RECOVERY_URL)
            currentShortcutId = null
            shortcutMode = false
            openUrl(recoveryUrl)
            return
        }
        val shortcutId = if (intent.action == ShortcutManagerHelper.ACTION_OPEN_SHORTCUT) {
            intent.getStringExtra(ShortcutManagerHelper.EXTRA_SHORTCUT_ID)
        } else null
        if (!shortcutId.isNullOrBlank()) {
            if (database.isShortcutTombstoned(shortcutId)) {
                Toast.makeText(this, "这个桌面快捷方式对应的网页已经从 MAL 删除。请长按桌面旧图标将它移除。", Toast.LENGTH_LONG).show()
                finish()
                return
            }
            val shortcut = database.getShortcut(shortcutId)
            if (shortcut != null) {
                currentShortcutId = shortcutId
                val pinnedMode = shortcut.displayMode == DISPLAY_FULLSCREEN
                openSite(shortcut.url, newTab = true, pinnedMode = pinnedMode)
                return
            }
            val fallbackUrl = intent.getStringExtra(ShortcutManagerHelper.EXTRA_SHORTCUT_URL)?.takeIf(UrlTools::isHttpOrHttps)
            if (!fallbackUrl.isNullOrBlank()) {
                val title = intent.getStringExtra(ShortcutManagerHelper.EXTRA_SHORTCUT_TITLE).orEmpty().ifBlank { "网页" }
                val iconPath = intent.getStringExtra(ShortcutManagerHelper.EXTRA_SHORTCUT_ICON_PATH)
                database.upsertShortcut(
                    WebsiteShortcut(
                        id = 0,
                        shortcutId = shortcutId,
                        title = title,
                        url = fallbackUrl,
                        iconPath = iconPath,
                        displayMode = DISPLAY_FULLSCREEN,
                        createdAt = System.currentTimeMillis(),
                        pinConfirmed = true
                    )
                )
                currentShortcutId = shortcutId
                openSite(fallbackUrl, newTab = true, pinnedMode = true)
                Toast.makeText(this, "已自动修复这个快捷方式的本地记录。", Toast.LENGTH_SHORT).show()
                return
            }
            Toast.makeText(this, "这个桌面快捷方式缺少本地记录，而且没带上网页地址，所以暂时无法打开。", Toast.LENGTH_LONG).show()
        }

        currentShortcutId = null
        shortcutMode = false
        if (BrowserPrefs.startOnHome(this)) {
            showHome()
        } else if (initialLaunch || activeWeb.url.isNullOrBlank()) {
            val last = database.lastSessionPage()
            if (last == null) showHome() else openSite(last.first, newTab = false,
                chromium = last.second ?: wantsChromium(last.first))
        } else showBrowserUi()
    }

    private fun applyDisplayMode(shortcutMode: Boolean, immersive: Boolean = false) {
        this.shortcutMode = shortcutMode
        fullscreen = immersive && !shortcutMode
        browserVisible = true
        syncChromiumPageVisibility()
        releaseHomeGrid()
        binding.homeScreen.visibility = View.GONE
        binding.browserScreen.visibility = View.VISIBLE
        setToolbarVisible(!shortcutMode && !fullscreen)
        applySystemUiMode()
    }

    private fun showBrowserUi() = applyDisplayMode(false)

    private fun showHome() {
        setHomeEditing(false)
        if (browserVisible && !mainRendererGone) pages.capture(activeWeb)
        releaseAddressFocus()
        pageFullscreenOwner = null
        pages.clear()
        shortcutMode = false
        fullscreen = false
        binding.floatButton.visibility = View.GONE
        browserVisible = false
        syncChromiumPageVisibility()
        binding.browserScreen.visibility = View.GONE
        binding.homeScreen.visibility = View.VISIBLE
        applySystemUiMode()
        refreshHome()
    }

    /**
     * Cefrium's page-visibility signal is separate from Android View visibility.
     * Keep background tabs and the home screen from leaving Chromium renderers visible.
     */
    private fun syncChromiumPageVisibility(activityVisible: Boolean = true) {
        val shouldShow = activityVisible && browserVisible
        tabs.forEach { tab ->
            if (tab.isChromium) runCatching { tab.setPageVisible(shouldShow && isActiveTab(tab)) }
        }
    }

    private fun releaseHomeGrid() {
        visibleHomeIcons.clear()
        gridGeneration++
        if (!::binding.isInitialized) return
        setHomeEditing(false)
        binding.websiteList.removeAllViews()
        homeWebsites.clear()
    }

    private fun openTypedUrl() {
        val normalized = UrlTools.normalize(binding.urlInput.text?.toString().orEmpty())
        if (normalized == null) {
            Toast.makeText(this, R.string.invalid_url, Toast.LENGTH_SHORT).show(); return
        }
        releaseAddressFocus()
        openUrl(normalized)
    }

    private fun wantsChromium(url: String): Boolean =
        !database.isLegacyPage(url) || BrowserPrefs.isChromiumMigratedUrl(this, url)

    private fun openUrl(url: String) = openSite(url, newTab = false)

    private fun openSite(url: String, newTab: Boolean, pinnedMode: Boolean = false, chromium: Boolean = wantsChromium(url)) {
        val previous = activeWeb
        val empty = previous.url.isNullOrBlank() && previous !in tabUrls
        val canReuse = !mainRendererGone && previous in tabs && previous.isChromium == chromium &&
            (!newTab || empty)
        val page = if (canReuse) previous else runCatching {
            createBrowserTab(forceLegacy = !chromium)
        }.getOrElse { error ->
            showTabCreationFailure("打开网页", error)
            return
        }
        pages.clear()
        tabUrls[page] = url
        selectTab(page)
        if (page !== previous && empty && previous in tabs) closeTab(previous)
        if (chromium) applyPendingCookiesToChromium(page, url)
        page.loadUrl(url)
        if (pinnedMode) applyDisplayMode(true)
    }

    private fun homeColumns() = BrowserPrefs.homeColumns(this).coerceAtMost((resources.configuration.screenWidthDp / 64).coerceAtLeast(3))

    private fun refreshHome() {
        if (!::binding.isInitialized || !::database.isInitialized) return
        val categories = listOf("未分类") + database.getCategories()
        if (currentCategory !in categories) currentCategory = "未分类"
        binding.categoryContainer.removeAllViews()
        categories.distinct().forEach { name ->
            val button = Button(this).apply {
                text = name
                isAllCaps = false
                textSize = 12f
                setTextColor(if (name == currentCategory) Color.BLACK else Color.DKGRAY)
                if (name == currentCategory) paintFlags = paintFlags or android.graphics.Paint.UNDERLINE_TEXT_FLAG
                setBackgroundColor(Color.TRANSPARENT)
                stateListAnimator = null
                minimumHeight = 0
                minHeight = 0
                minimumWidth = 0
                minWidth = 0
                setPadding(dp(14), dp(6), dp(14), dp(6))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36)).apply { marginEnd = dp(8) }
                setOnClickListener { currentCategory = name; refreshHome() }
                if (name != "未分类") {
                    setOnLongClickListener { showCategoryMenu(name); true }
                }
            }
            binding.categoryContainer.addView(button)
        }

        val generation = ++gridGeneration
        val category = currentCategory
        homeWebsites.clear()
        binding.websiteList.removeAllViews()
        if (browserVisible) return
        homeReader.execute {
            if (generation != gridGeneration) return@execute
            BrowserDatabase(applicationContext).use { reader ->
                val websites = reader.getWebsites(category)
                val desktopIcons = reader.getConfirmedShortcuts().asReversed()
                    .filter { !it.iconPath.isNullOrBlank() }
                    .groupBy({ SiteIconSources.key(it.url) }, { checkNotNull(it.iconPath) })
                val cachedIcons = reader.siteMetadataIconPaths().mapKeys { SiteIconSources.key(it.key) }
                runOnUiThread {
                    if (generation == gridGeneration && !browserVisible && !isDestroyed)
                        renderHomeGrid(generation, websites, desktopIcons, cachedIcons)
                }
            }
        }
    }

    private fun renderHomeGrid(generation: Int, websites: List<SavedWebsite>,
                               desktopIcons: Map<String, List<String>>, cachedIcons: Map<String, String>) {
        homeWebsites.clear()
        homeWebsites.addAll(websites)

        binding.emptyState.visibility = if (websites.isEmpty()) View.VISIBLE else View.GONE
        binding.websiteList.removeAllViews()
        binding.websiteList.columnCount = homeColumns()
        var next = 0
        fun appendBatch() {
            if (generation != gridGeneration || browserVisible || isDestroyed) return
            val end = minOf(next + 12, websites.size)
            val start = System.nanoTime()
            while (next < end) {
                val site = websites[next++]
                val key = SiteIconSources.key(site.url)
                val iconPaths = SiteIconSources.paths(site.iconPath, desktopIcons[key].orEmpty(), cachedIcons[key])
                binding.websiteList.addView(createWebsiteCard(site, iconPaths))
                if (System.nanoTime() - start >= 4_000_000L) break
            }
            scheduleHomeIcons()
            if (next < websites.size) binding.websiteList.postOnAnimation { appendBatch() }
        }
        appendBatch()
    }

    private fun configureWebsiteDragging() {
        binding.websiteList.setOnDragListener { _, event ->
            val draggedId = event.localState as? Long
            when (event.action) {
                android.view.DragEvent.ACTION_DRAG_STARTED -> draggedId != null && binding.websiteList.childCount == homeWebsites.size
                android.view.DragEvent.ACTION_DRAG_LOCATION -> {
                    if (draggedId == null) return@setOnDragListener false
                    autoScrollHomeDuringDrag(event.y)
                    val from = homeWebsites.indexOfFirst { it.id == draggedId }
                    val target = findNearestWebsiteIndex(event.x, event.y)
                    if (from >= 0 && target >= 0 && target != from && target < homeWebsites.size) {
                        val movedSite = homeWebsites.removeAt(from)
                        homeWebsites.add(target, movedSite)
                        val movedView = binding.websiteList.getChildAt(from)
                        binding.websiteList.removeViewAt(from)
                        binding.websiteList.addView(movedView, target)
                    }
                    true
                }
                android.view.DragEvent.ACTION_DROP -> {
                    if (draggedId != null && homeWebsites.size > 1) {
                        database.reorderWebsites(currentCategory, homeWebsites.map { it.id })
                    }
                    true
                }
                android.view.DragEvent.ACTION_DRAG_ENDED -> {
                    for (i in 0 until binding.websiteList.childCount) {
                        binding.websiteList.getChildAt(i).alpha = 1f
                    }
                    true
                }
                else -> draggedId != null
            }
        }
    }

    private fun autoScrollHomeDuringDrag(gridY: Float) {
        val gridLocation = IntArray(2)
        val scrollLocation = IntArray(2)
        binding.websiteList.getLocationOnScreen(gridLocation)
        binding.homeScroll.getLocationOnScreen(scrollLocation)
        val pointerY = gridLocation[1] + gridY
        val edge = dp(76)
        val step = dp(34)
        val topEdge = scrollLocation[1] + edge
        val bottomEdge = scrollLocation[1] + binding.homeScroll.height - edge
        when {
            pointerY < topEdge -> binding.homeScroll.scrollBy(0, -step)
            pointerY > bottomEdge -> binding.homeScroll.scrollBy(0, step)
        }
    }

    private fun findNearestWebsiteIndex(x: Float, y: Float): Int {
        if (binding.websiteList.childCount == 0) return -1
        var bestIndex = 0
        var bestDistance = Float.MAX_VALUE
        for (i in 0 until binding.websiteList.childCount) {
            val child = binding.websiteList.getChildAt(i)
            val cx = child.left + child.width / 2f
            val cy = child.top + child.height / 2f
            val dx = x - cx
            val dy = y - cy
            val distance = dx * dx + dy * dy
            if (distance < bestDistance) {
                bestDistance = distance
                bestIndex = i
            }
        }
        return bestIndex
    }

    private fun createWebsiteCard(site: SavedWebsite, iconPaths: List<String>): View {
        val columns = homeColumns()
        val iconSize = when (columns) {
            3 -> 68
            4 -> 60
            5 -> 52
            else -> 46
        }
        val titleSize = when (columns) {
            3 -> 13f
            4 -> 12.5f
            5 -> 11.5f
            else -> 10.5f
        }

        // Launcher-style item: no outer card. Only a rounded-square icon and its name remain,
        // matching Android home-screen/PWA shortcuts while preserving drag sorting and the menu.
        val onSiteClick = View.OnClickListener { view ->
            if (view.isAttachedToWindow && !browserVisible && site.category == currentCategory) {
                if (editingHome) editSite(site, iconPaths) else newTab(site.url)
            }
        }
        val item = FrameLayout(this).apply {
            tag = site.id
            setPadding(dp(2), dp(4), dp(2), dp(5))
            layoutParams = GridLayout.LayoutParams().apply {
                this.width = 0
                this.height = ViewGroup.LayoutParams.WRAP_CONTENT
                columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                setMargins(dp(1), 0, dp(1), dp(7))
            }
            setOnClickListener(onSiteClick)
            setOnLongClickListener { view ->
                if (binding.websiteList.childCount != homeWebsites.size) return@setOnLongClickListener true
                val data = ClipData.newPlainText("mal-site", site.id.toString())
                if (view.startDragAndDrop(data, View.DragShadowBuilder(view), site.id, 0)) view.alpha = 0.62f
                true
            }
        }

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val icon = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(iconSize), dp(iconSize))
            styleWebsiteIcon()
        }
        content.tag = HomeIcon(icon, site, iconPaths)
        content.addView(icon)
        content.addView(TextView(this).apply {
            text = site.title
            textSize = titleSize
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.ink))
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(dp(2), dp(6), dp(2), 0)
            setOnClickListener(onSiteClick)
            // Keep the launcher-like appearance clean: long-press the name for management,
            // long-press the icon/empty area to drag-sort.
            setOnLongClickListener { showWebsiteMenu(site); true }
        })
        item.addView(content)
        return item
    }

    private fun showWebsiteMenu(site: SavedWebsite) {
        val items = arrayOf("打开", "移动到分类", "添加到桌面", "删除网页", "修改名称、网址或图标", "查找原存档")
        MalDialog(this)
            .setTitle(site.title)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> newTab(site.url)
                    4 -> editSite(site)
                    5 -> checkSiteStorage(site.url)
                    1 -> chooseCategory(site)
                    2 -> createAndPinShortcut(site.title, site.url, site.iconPath)
                    3 -> confirmSiteRemoval(listOf(site))
                }
            }.show()
    }

    private fun checkSiteStorage(url: String) {
        val current = if (wantsChromium(url)) "C" else "Web"
        MalDialog(this).setTitle("查找原存档")
            .setMessage("这个入口默认用 " + current + " 引擎。可以用原网址临时打开任一引擎，查看聊天和设置。找到后请先在网页内导出。")
            .setNegativeButton("用 Web 查看") { _, _ -> openStorageCheck(url, false) }
            .setPositiveButton("用 C 查看") { _, _ -> openStorageCheck(url, true) }
            .show()
    }

    private fun openStorageCheck(url: String, chromium: Boolean) {
        val page = runCatching { createBrowserTab(forceLegacy = !chromium, forceChromium = chromium) }
            .getOrElse { showTabCreationFailure("查看原存档", it); return }
        storageCheckTabs.add(page)
        pages.clear()
        tabUrls[page] = url
        selectTab(page)
        page.loadUrl(url)
    }

    private fun siteKey(url: String): String = SiteStorage.key(Uri.parse(url).host.orEmpty())

    private fun retainedSiteUrls(): Set<String> =
        (database.getWebsites().map { it.url } + localIndex.all.keys + database.getAllShortcuts().map { it.url }).toSet()

    private fun confirmSiteRemoval(chosen: List<SavedWebsite>) {
        val urls = chosen.map { it.url }.toSet()
        val groups = urls.map(::siteKey).filter(String::isNotEmpty).toSet()
        val kept = retainedSiteUrls() - urls
        val shared = groups.intersect(kept.map(::siteKey).toSet())
        val message = buildString {
            append("移除选中的网页，并清除它们的登录状态、网页存档、缓存和本地导入文件。")
            if (shared.isNotEmpty()) append("\n其他入口仍在使用的同站数据，会在最后一个入口移除时清除。")
            if (urls.any(localSites::isLocalUrl) && kept.any(localSites::isLocalUrl)) {
                append("\n旧版本地网址共用的 WebView 数据，会在最后一个本地网站移除时清除。")
            }
        }
        MalDialog(this).setTitle("移除网页并清除数据？").setMessage(message)
            .setNegativeButton("取消", null).setPositiveButton("确认移除") { _, _ ->
                removeSites(chosen, urls)
            }.show()
    }

    private fun removeSites(chosen: List<SavedWebsite>, urls: Set<String>) {
        val kept = retainedSiteUrls() - urls
        val keepGroups = kept.map(::siteKey).toSet()
        val purge = SiteStorage.clearableSites(urls.map(::siteKey).toSet(), keepGroups)
        val targets = SiteStorage.engineTargets(purge, keepGroups)
        val matches = { url: String -> url in urls || siteKey(url) in purge }
        (application as MinimalBrowserApp).closeTabsForRemovedSites(matches)
        if (database.getLastUrl()?.let(matches) == true) {
            database.saveLastUrl("")
            stopService(Intent(this, KeepAliveService::class.java))
        }

        val icons = chosen.mapNotNull { it.iconPath }.toMutableSet()
        icons.addAll(database.getAllShortcuts().filter { it.url in urls }.mapNotNull { it.iconPath })
        chosen.forEach { site ->
            val ids = database.deleteWebsiteAndShortcutMappings(site.id, site.url)
            ShortcutManagerHelper.disableShortcuts(this, ids)
        }
        localIndex.edit().apply {
            urls.forEach { remove(it) }
        }.apply()
        icons.addAll(database.deleteSiteMetadataMatching(matches))
        icons.removeAll(database.referencedSiteMetadataIcons())
        icons.removeAll(database.getWebsites().mapNotNull { it.iconPath }.toSet())
        icons.removeAll(database.getAllShortcuts().mapNotNull { it.iconPath }.toSet())
        if (BrowserPrefs.localSelectionInitialized(this)) {
            BrowserPrefs.setLocalSelectedUrls(this, BrowserPrefs.localSelectedUrls(this) - urls)
        }
        if (BrowserPrefs.githubSelectionInitialized(this)) {
            BrowserPrefs.setGithubSelectedUrls(this, BrowserPrefs.githubSelectedUrls(this) - urls)
        }
        val pendingMigrations = (BrowserPrefs.chromiumMigratedUrls(this) + urls).filter(matches)
        BrowserPrefs.removeChromiumMigratedUrls(this, matches)

        val systemWebView = androidx.webkit.WebViewFeature.isFeatureSupported(
            androidx.webkit.WebViewFeature.DELETE_BROWSING_DATA
        )
        val profile = if (targets.isNotEmpty()) runCatching { CefriumRuntime.persistentProfile() }.getOrNull() else null
        var remaining = 1 + targets.size * 2
        var failed = false
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        fun complete(ok: Boolean) {
            if (!ok) failed = true
            if (--remaining == 0 && !isDestroyed) {
                Toast.makeText(this,
                    if (failed) "网页已移除，部分浏览器数据未能清除" else "网页和对应数据已处理",
                    Toast.LENGTH_LONG).show()
            }
        }
        fun clearWithTimeout(start: (Runnable) -> Unit) {
            var reported = false
            fun report(ok: Boolean) {
                if (reported) return
                reported = true
                complete(ok)
            }
            val timeout = Runnable { report(false) }
            handler.postDelayed(timeout, 15_000)
            runCatching {
                start(Runnable {
                    handler.post {
                        handler.removeCallbacks(timeout)
                        report(true)
                    }
                })
            }.onFailure {
                handler.removeCallbacks(timeout)
                report(false)
            }
        }
        targets.forEach { domain ->
            if (systemWebView) clearWithTimeout { done ->
                androidx.webkit.WebStorageCompat.deleteBrowsingDataForSite(
                    android.webkit.WebStorage.getInstance(), domain, done
                )
            } else complete(false)
            if (profile != null) clearWithTimeout { done ->
                profile.clearSiteData(domain, done)
            } else complete(false)
        }

        val localIds = urls.filter(localSites::isLocalUrl).map(::siteKey).toSet()
            .intersect(purge).map { it.removeSuffix("-mal.invalid") }
        importWorker.execute {
            val ok = runCatching {
                val iconDirs = listOf("website_icons", "shortcut_icons").map { File(filesDir, it).canonicalFile }
                val iconFiles = icons.map { path ->
                    File(path).let { if (it.isAbsolute) it else File(filesDir, path) }.canonicalFile
                }.filter { file -> iconDirs.any { file.path.startsWith(it.path + File.separator) } }
                val localDirs = localIds.filter { runCatching { UUID.fromString(it).toString() == it }.getOrDefault(false) }
                    .map { File(File(filesDir, "local_sites"), it) }
                val failedFiles = (iconFiles + localDirs).count { it.exists() && !it.deleteRecursively() }
                val failedMigrations = pendingMigrations.count { !SiteMigrationArchive.removePendingState(this, it) }
                failedFiles + failedMigrations == 0
            }.getOrDefault(false)
            handler.post { complete(ok) }
        }
        refreshHome()
    }

    internal fun closeTabsForRemovedSites(matches: (String) -> Boolean) {
        if (!::activeWeb.isInitialized || isDestroyed || isFinishing) return
        tabs.filter { tab ->
            val savedUrl = tabUrls[tab].orEmpty()
            val actualUrl = tab.url.orEmpty()
            matches(savedUrl) || matches(actualUrl)
        }.sortedBy { isActiveTab(it) }.forEach(::closeTab)
    }

    private fun chooseCategory(site: SavedWebsite) {
        if (database.getCategories().isEmpty()) database.addCategory("未分类")
        val categories = database.getCategories().toTypedArray()
        val checked = categories.indexOf(site.category).coerceAtLeast(0)
        MalDialog(this)
            .setTitle("移动到分类")
            .setSingleChoiceItems(categories, checked) { dialog, which ->
                database.updateWebsiteCategory(site.id, categories[which])
                dialog.dismiss(); refreshHome()
            }.show()
    }

    private fun showAddCategoryDialog() {
        val input = EditText(this).apply {
            hint = "例如：小手机 / 工作 / 娱乐"
            setPadding(dp(20), dp(14), dp(20), dp(14))
            maxLines = 1
        }
        MalDialog(this)
            .setTitle("新建网页分类")
            .setView(input)
            .setNegativeButton("取消", null)
            .setPositiveButton("创建") { _, _ ->
                val name = input.text?.toString().orEmpty().trim()
                if (database.addCategory(name)) {
                    currentCategory = name; refreshHome()
                } else Toast.makeText(this, "分类为空或已经存在。", Toast.LENGTH_SHORT).show()
            }.show()
    }

    private fun showManageCategoryDialog() {
        val categories = database.getCategories().filterNot { it == "未分类" }
        if (categories.isEmpty()) {
            Toast.makeText(this, "还没有分类，可以先新建一个。", Toast.LENGTH_SHORT).show()
            return
        }
        MalDialog(this)
            .setTitle("管理分类")
            .setItems(categories.toTypedArray()) { _, which -> showCategoryMenu(categories[which]) }
            .show()
    }

    private fun showCategoryMenu(name: String) {
        MalDialog(this)
            .setTitle("分类 · $name")
            .setItems(arrayOf("重命名", "删除")) { _, which ->
                if (which == 0) showRenameCategoryDialog(name) else showDeleteCategoryDialog(name)
            }.show()
    }

    private fun showRenameCategoryDialog(name: String) {
        val input = EditText(this).apply {
            setText(name)
            selectAll()
            maxLines = 1
            setPadding(dp(20), dp(14), dp(20), dp(14))
        }
        MalDialog(this)
            .setTitle("重命名分类")
            .setView(input)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存") { _, _ ->
                val newName = input.text?.toString().orEmpty().trim()
                if (database.renameCategory(name, newName)) {
                    if (currentCategory == name) currentCategory = newName
                    refreshHome()
                } else {
                    Toast.makeText(this, "分类名为空、重复，或不能使用“全部”。", Toast.LENGTH_SHORT).show()
                }
            }.show()
    }

    private fun showDeleteCategoryDialog(name: String) {
        MalDialog(this)
            .setTitle("删除分类“$name”？")
            .setMessage("不会删除分类里的网页；有网页时会自动移动到其他分类。")
            .setNegativeButton("取消", null)
            .setPositiveButton("删除") { _, _ ->
                val fallback = database.deleteCategory(name)
                currentCategory = "未分类"
                refreshHome()
                if (fallback != null) Toast.makeText(this, "原分类网页已移到“$fallback”。", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun showBrowserMenu() {
        val expanded = fullscreen || shortcutMode
        val items = mutableListOf<Pair<String, () -> Unit>>(
            "主页" to ::showHome,
            "刷新" to { activeWeb.reload() },
            "网页缩放 · ${activeWeb.pageZoom}%" to ::showPageZoom,
            "添加到桌面" to ::showAddShortcutDialog,
            "保存到首页" to ::saveCurrentPageToLibrary,
            "添加网页" to { addPanel() },
            "浏览器设置" to { startActivity(Intent(this, SettingsActivity::class.java)) },
            "返回上一页" to {
                when {
                    activeWeb.canGoBack() -> activeWeb.goBack()
                    activeWeb in popupOpeners -> closeTab(activeWeb)
                    else -> showHome()
                }
            },
            (if (expanded) "退出全屏" else "进入全屏") to { setFullscreen(!expanded) },
            "网页通知" to ::notificationSettings,
            "获取/重新读取图标和名称" to { refreshCurrentPageIdentity() }
        )
        if (expanded) items += "收起底栏" to { setToolbarVisible(false) }
        MalDialog(this).setTitle("网页菜单")
            .setItems(items.map { it.first }.toTypedArray()) { _, which -> items[which].second() }
            .show()
    }

    private fun saveCurrentPageToLibrary() {
        val url = activeWeb.url?.takeIf(UrlTools::isHttpOrHttps) ?: run {
            Toast.makeText(this, "当前页面不能保存。", Toast.LENGTH_SHORT).show(); return
        }
        if (database.getCategories().isEmpty()) database.addCategory("未分类")
        val categories = database.getCategories().toTypedArray()
        MalDialog(this)
            .setTitle("保存到哪个分类？")
            .setSingleChoiceItems(categories, 0) { dialog, which ->
                val previous = database.getWebsiteByUrl(url)
                val metadata = siteMetadataRepository.get(url)
                val title = previous?.title ?: metadata?.title?.takeIf(String::isNotBlank)
                    ?: lastPageTitle.ifBlank { SiteIdentityHelper.cleanDisplayName(null, url) }
                val iconPath = previous?.iconPath?.takeIf(SiteIconSources::isManuallySelected)
                    ?: metadata?.iconLocalPath?.takeIf { resolveStoredIcon(it).isFile }
                    ?: lastFavicon?.let { saveWebsiteIcon("site_${System.currentTimeMillis()}", it) }
                    ?: previous?.iconPath
                val saved = previous ?: SavedWebsite(title = title, url = url, iconPath = null,
                    category = categories[which], createdAt = System.currentTimeMillis())
                database.upsertWebsite(saved.copy(
                    iconPath = iconPath, category = categories[which], lastOpenedAt = System.currentTimeMillis()
                ))
                if (iconPath == null) resolveSavedIdentity(url)
                dialog.dismiss()
                Toast.makeText(this, "已保存到 ${categories[which]}", Toast.LENGTH_SHORT).show()
                refreshHome()
            }.show()
    }

    private fun showAddShortcutDialog() {
        val url = activeWeb.url?.takeIf(UrlTools::isHttpOrHttps)
        if (url == null) {
            Toast.makeText(this, "当前页面不能添加到桌面。", Toast.LENGTH_SHORT).show(); return
        }
        if (!ShortcutManagerHelper.isPinSupported(this)) {
            Toast.makeText(this, "当前桌面启动器不支持应用内固定快捷方式。", Toast.LENGTH_LONG).show(); return
        }
        val defaultTitle = lastPageTitle.ifBlank { Uri.parse(url).host.orEmpty().ifBlank { "网页" } }
        val input = EditText(this).apply {
            setText(defaultTitle); selectAll(); maxLines = 1; setPadding(dp(20), dp(14), dp(20), dp(14))
        }
        val refreshIdentity = android.widget.CheckBox(this).apply {
            text = "添加前重新读取网页名称和图标"
            isChecked = true
            setPadding(dp(4), dp(8), dp(4), dp(8))
        }
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(input)
            addView(refreshIdentity)
        }
        MalDialog(this)
            .setTitle("添加到主屏幕")
            .setMessage("桌面入口仍保持无浏览器工具栏的独立网页模式。重新读取尤其适合本地 HTML、图标刚更新或之前没有读取到图标的页面。")
            .setView(form)
            .setNegativeButton("取消", null)
            .setPositiveButton("添加") { _, _ ->
                val typedTitle = input.text?.toString()?.trim().orEmpty().ifBlank { defaultTitle }
                val keepTypedTitle = typedTitle != defaultTitle
                if (refreshIdentity.isChecked) {
                    Toast.makeText(this, "正在重新读取网页名称和图标…", Toast.LENGTH_SHORT).show()
                    refreshCurrentPageIdentity { refreshedTitle, _ ->
                        val finalTitle = if (keepTypedTitle) typedTitle else refreshedTitle.ifBlank { typedTitle }
                        createAndPinShortcut(finalTitle, url, null)
                    }
                } else {
                    createAndPinShortcut(typedTitle, url, null)
                }
            }.show()
    }

    private fun createAndPinShortcut(title: String, url: String, storedIconPath: String?) {
        if (!ShortcutManagerHelper.isPinSupported(this)) {
            Toast.makeText(this, "当前桌面启动器不支持固定快捷方式。", Toast.LENGTH_LONG).show(); return
        }
        val shortcutId = "site_${UUID.randomUUID()}"
        val currentIcon = lastFavicon.takeIf { activeWeb.url?.let(SiteIconSources::key) == SiteIconSources.key(url) }
        val iconPath = storedIconPath?.takeIf { resolveStoredIcon(it).isFile }
            ?: currentIcon?.let { saveShortcutIcon(shortcutId, it) }
            ?: siteMetadataRepository.get(url)?.iconLocalPath?.takeIf { resolveStoredIcon(it).isFile }
            ?: database.getWebsiteByUrl(url)?.iconPath?.takeIf { resolveStoredIcon(it).isFile }
            ?: saveBitmapToPrivateFolder("shortcut_icons", "fallback_$shortcutId.png",
                SiteIdentityHelper.createFallbackIcon(this, title, url))
        val shortcut = WebsiteShortcut(
            id = 0,
            shortcutId = shortcutId,
            title = title,
            url = url,
            iconPath = iconPath,
            displayMode = DISPLAY_FULLSCREEN,
            createdAt = System.currentTimeMillis(),
            pinConfirmed = false
        )
        database.upsertShortcut(shortcut)
        if (ShortcutManagerHelper.requestPin(this, shortcut)) {
            Toast.makeText(this, "请在系统弹窗中确认添加到主屏幕。", Toast.LENGTH_LONG).show()
        } else Toast.makeText(this, "无法请求添加桌面快捷方式。", Toast.LENGTH_LONG).show()
    }

    private fun updatePageChromeColor(view: BrowserTab) {
        if (mainRendererGone) return
        if (shortcutMode && !BrowserPrefs.showStatusBarInShortcut(this)) return
        val script = """
            (function() {
              try {
                var color = '';
                var metas = Array.prototype.slice.call(document.querySelectorAll('meta[name="theme-color"]'));
                for (var i = 0; i < metas.length; i++) {
                  var media = metas[i].getAttribute('media');
                  if (!media || !window.matchMedia || window.matchMedia(media).matches) {
                    color = metas[i].getAttribute('content') || '';
                    if (color) break;
                  }
                }
                function usable(c) {
                  return c && c !== 'transparent' && c !== 'rgba(0, 0, 0, 0)' && c !== 'rgba(0,0,0,0)';
                }
                if (!usable(color)) color = getComputedStyle(document.documentElement).backgroundColor || '';
                if (!usable(color) && document.body) color = getComputedStyle(document.body).backgroundColor || '';
                return usable(color) ? color : '#ffffff';
              } catch (e) { return '#ffffff'; }
            })();
        """.trimIndent()
        view.evaluateJavascript(script) { raw ->
            val css = runCatching { JSONArray("[$raw]").getString(0) }.getOrNull()
            if (view === activeWeb && browserVisible) parseCssColor(css)?.let(::setBrowserChromeColor)
        }
    }

    private fun parseCssColor(raw: String?): Int? {
        val value = raw?.trim()?.lowercase(Locale.US)?.takeIf { it.isNotBlank() } ?: return null
        runCatching { Color.parseColor(value) }.getOrNull()?.let { parsed ->
            return ColorUtils.compositeColors(parsed, Color.WHITE) or 0xFF000000.toInt()
        }
        val match = Regex("rgba?\\(([^)]+)\\)").matchEntire(value) ?: return null
        val parts = match.groupValues[1].split(',').map { it.trim() }
        if (parts.size < 3) return null
        val r = parts[0].toFloatOrNull()?.toInt()?.coerceIn(0, 255) ?: return null
        val g = parts[1].toFloatOrNull()?.toInt()?.coerceIn(0, 255) ?: return null
        val b = parts[2].toFloatOrNull()?.toInt()?.coerceIn(0, 255) ?: return null
        val a = if (parts.size >= 4) ((parts[3].toFloatOrNull() ?: 1f).coerceIn(0f, 1f) * 255).toInt() else 255
        return ColorUtils.compositeColors(Color.argb(a, r, g, b), Color.WHITE) or 0xFF000000.toInt()
    }

    private fun verifiedClearance(): Int =
        if (clearancePage === activeWeb && clearanceUrl == activeWeb.url && clearanceWidth == activeWeb.width)
            clearancePx else 0

    private fun probeClearance(page: BrowserTab) {
        val now = android.os.SystemClock.uptimeMillis()
        if (cutout.top == 0 || !(fullscreen || shortcutMode) || now < probeAfter) return
        probeAfter = now + 1200
        val url = page.url
        val width = page.width
        page.evaluateJavascript(clearanceScript) { raw ->
            if (isDestroyed || page !== activeWeb || page.url != url || page.width != width || !browserVisible) return@evaluateJavascript
            val fraction = raw?.toDoubleOrNull()?.takeIf { it.isFinite() } ?: 0.0
            val px = (fraction * width).toInt().coerceIn(0, cutout.top)
            val before = verifiedClearance()
            clearancePage = page
            clearanceWidth = width
            clearanceUrl = url
            clearancePx = px
            if (before != px) applySystemUiMode()
        }
    }

    private fun shouldSampleEdge() = !isDestroyed && !isFinishing && browserVisible &&
        BrowserPrefs.avoidCutout(this) && (fullscreen || shortcutMode) &&
        !mainRendererGone && pages.screen == null && hasWindowFocus() &&
        (binding.root.paddingTop > 0 || cutout.top > 0) && activeWeb.isShown && activeWeb.width > 0 && activeWeb.height > 1

    private fun sampleTopEdge() {
        if (!shouldSampleEdge()) { edgePending = false; return }
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastPageScrollAt < 250L) {
            edgeHandler.postDelayed(::sampleTopEdge, 250L)
            return
        }
        val page = activeWeb
        val url = page.url
        probeClearance(page)
        if (binding.root.paddingTop == 0) { edgePending = false; return }
        val xy = IntArray(2)
        page.getLocationInWindow(xy)
        val y = xy[1]
        val rect = android.graphics.Rect(xy[0], y, xy[0] + page.width, y + minOf(page.height, dp(3).coerceAtLeast(3)))
        val pixels = Bitmap.createBitmap(TopEdge.STOPS * 3, 3, Bitmap.Config.ARGB_8888)
        try {
            android.view.PixelCopy.request(window, rect, pixels, { result ->
                edgePending = false
                try {
                    if (result == android.view.PixelCopy.SUCCESS && shouldSampleEdge() &&
                        page === activeWeb && page.url == url) {
                        val stops = TopEdge.colors(pixels)
                        if (edgePage !== page || edgeUrl != url || !stops.contentEquals(edgeStops)) {
                            edgePage = page
                            edgeUrl = url
                            edgeStops = stops
                            applySystemUiMode()
                        }
                    }
                } finally { pixels.recycle() }
            }, edgeHandler)
        } catch (_: IllegalArgumentException) {
            pixels.recycle()
            edgePending = false
        }
    }

    private fun setBrowserChromeColor(color: Int) {
        val opaque = Color.rgb(Color.red(color), Color.green(color), Color.blue(color))
        browserChromeColor = opaque
        
        if (browserVisible && (!shortcutMode || BrowserPrefs.showStatusBarInShortcut(this))) applySystemUiMode()
    }

    private fun handleMainRendererGone(tab: BrowserTab, detail: RenderProcessGoneDetail): Boolean {
        val active = isActiveTab(tab)
        CrashDiagnostics.event(this, if (detail.didCrash()) "WebView 渲染进程崩溃" else "WebView 渲染进程被回收")
        if (fileChooserPage === tab) cancelWebFileChooser()
        deferredLoads.remove(tab)
        val brokenUrl = tabUrls.remove(tab)
        chromiumMetadataRequestedUrls.remove(tab)
        storageCheckTabs.remove(tab)
        tabs.remove(tab)
        val opener = removePopupState(tab)
        if (clearancePage === tab) clearancePage = null
        if (edgePage === tab) edgePage = null
        pages.forget(tab)
        bridges.remove(tab)?.let { bridge -> runCatching { bridge.close() } }
        (tab.parent as? ViewGroup)?.removeView(tab)
        runCatching { tab.destroy(rendererGone = true) }
        if (!active) {
            updateNavButtons()
            return true
        }

        mainRendererGone = true
        binding.root.post {
            if (isFinishing || isDestroyed || !isActiveTab(tab)) return@post
            if (opener != null && opener.tab in tabs) {
                returnToPopupOpener(opener)
                Toast.makeText(this, "外部网页窗口已停止，可从原网页重试。", Toast.LENGTH_LONG).show()
            } else {
                val replacement = tabs.lastOrNull() ?: runCatching { createBrowserTab(forceLegacy = true) }.getOrNull()
                if (replacement == null) {
                    Toast.makeText(this, "网页渲染进程已停止。", Toast.LENGTH_LONG).show()
                    showHome()
                    return@post
                }
                selectTab(replacement)
                if (!brokenUrl.isNullOrBlank() && UrlTools.isHttpOrHttps(brokenUrl) && replacement.url.isNullOrBlank()) {
                    tabUrls[replacement] = brokenUrl
                    showNavigationError(replacement, brokenUrl, "网页渲染进程已停止，可重新打开。")
                } else {
                    Toast.makeText(this, "网页渲染进程已停止。", Toast.LENGTH_LONG).show()
                }
            }
        }
        return true
    }

    private fun handleChromiumRendererGone(
        tab: BrowserTab,
        status: CefriumRendererTerminationStatus,
        errorCode: Int
    ) {
        if (tab !in tabs || isFinishing || isDestroyed) return
        CrashDiagnostics.event(this, "Chromium 渲染进程停止 " + status + " / " + errorCode)
        if (fileChooserPage === tab) cancelWebFileChooser()
        denyPendingCefriumPermission(tab)
        if (clearancePage === tab) clearancePage = null
        if (edgePage === tab) edgePage = null
        chromiumMetadataRequestedUrls.remove(tab)
        pages.forget(tab)
        showNavigationError(
            tab, tabUrls[tab].orEmpty(),
            "Chromium 渲染进程已停止（$status，代码 $errorCode）。重新打开会使用此页面原来的内核。"
        )
    }

    private fun showNavigationError(
        tab: BrowserTab,
        url: String,
        message: String,
        showServerPage: Boolean = false
    ) {
        if (tab !in tabs || isFinishing || isDestroyed) return
        val target = url.ifBlank { tabUrls[tab] ?: tab.url.orEmpty() }
        tab.showPageError(target, message, showServerPage)
        if (isActiveTab(tab)) {
            binding.loadingProgress.visibility = View.GONE
            if (target.isNotBlank()) binding.urlInput.setText(target)
        }
    }

    internal fun clearChromiumHttpCache(): Boolean {
        val browser = tabs.firstNotNullOfOrNull { it.chromiumBrowser?.takeUnless { browser -> browser.isClosed() } }
            ?: return false
        browser.clearCache()
        return true
    }

    private fun resolveVisiblePageIdentity(view: WebView, url: String) {
        SiteIdentityHelper.requestPageMeta(view, url) { meta ->
            if (isDestroyed || activeWeb.isChromium || view !== activeWeb.webView || view.url != url) return@requestPageMeta
            val localInfo = readLocalIdentity(url, meta.bestTitle)
            val resolvedTitle = localInfo?.title?.takeIf { it.isNotBlank() }
                ?: meta.bestTitle.ifBlank { SiteIdentityHelper.cleanDisplayName(lastPageTitle, url) }
            if (resolvedTitle.isNotBlank()) lastPageTitle = resolvedTitle

            val localSite = localSites.isLocalUrl(url) || url.startsWith("file:", true)
            siteMetadataRepository.record(
                url,
                title = resolvedTitle,
                name = localInfo?.name,
                shortName = localInfo?.shortName,
                startUrl = localInfo?.startUrl,
                scope = localInfo?.scope,
                isLocalSite = localSite,
                localRoot = localInfo?.rootPath?.let { rootPath ->
                    runCatching { File(rootPath).relativeTo(filesDir).invariantSeparatorsPath }.getOrNull()
                },
                localEntry = localInfo?.entryPath,
                metadataStatus = "metadata"
            )
            if (localSites.isLocalUrl(url) && localInfo != null) {
                val site = database.getWebsiteByUrl(url)
                val indexed = localIndex.getString(url, null)
                if (site != null && site.title == indexed && indexed != resolvedTitle) {
                    val clean = resolvedTitle.take(160)
                    database.upsertWebsite(site.copy(title = clean))
                    localIndex.edit().putString(url, clean).apply()
                }
            }

            val candidates = (localIdentityIconUrls(url, localInfo) + meta.iconUrls).distinct().take(24)
            SiteIdentityHelper.fetchBestBitmapForPage(
                webView = view,
                urls = candidates,
                referer = url
            ) { bitmap ->
                if (isDestroyed || activeWeb.isChromium || view !== activeWeb.webView || view.url != url || bitmap == null) return@fetchBestBitmapForPage
                val saved = database.getWebsiteByUrl(url)
                val quality = if (!localInfo?.iconCandidates.isNullOrEmpty()) 100 else 85
                val oldMetadata = siteMetadataRepository.get(url)
                val canReplace = quality >= (oldMetadata?.iconQuality ?: 0)
                val path = if (canReplace) saveWebsiteIcon(
                    saved?.let { "site_" + it.id } ?: "identity_" + Integer.toHexString(url.hashCode()),
                    bitmap
                ) else null
                val metadata = siteMetadataRepository.record(
                    url,
                    title = resolvedTitle,
                    name = localInfo?.name,
                    shortName = localInfo?.shortName,
                    startUrl = localInfo?.startUrl,
                    scope = localInfo?.scope,
                    iconUrl = candidates.firstOrNull(),
                    iconLocalPath = path,
                    iconSource = localInfo?.iconSource?.takeIf { it != "none" } ?: "webview_dom",
                    iconQuality = if (canReplace) quality else null,
                    isLocalSite = localSite,
                    metadataStatus = "icon"
                )
                if (saved != null) {
                    database.upsertWebsite(saved.copy(
                        title = if (localSites.isLocalUrl(url) && saved.title == localIndex.getString(url, null))
                            resolvedTitle else saved.title,
                        iconPath = if (SiteIconSources.isManuallySelected(saved.iconPath)) saved.iconPath
                            else metadata.iconLocalPath ?: saved.iconPath
                    ))
                }
                if (path != null && metadata.iconLocalPath == path) {
                    database.getAllShortcuts().filter { it.url == url }.forEach { shortcut ->
                        if (SiteIconSources.isManuallySelected(shortcut.iconPath)) return@forEach
                        val shortcutPath = saveShortcutIcon(shortcut.shortcutId, bitmap) ?: return@forEach
                        val updated = shortcut.copy(iconPath = shortcutPath)
                        database.upsertShortcut(updated)
                        if (updated.pinConfirmed) runCatching { ShortcutManagerHelper.updateShortcut(this@MainActivity, updated) }
                    }
                    val currentArea = lastFavicon?.let { it.width.toLong() * it.height.toLong() } ?: 0L
                    val newArea = bitmap.width.toLong() * bitmap.height.toLong()
                    if (newArea >= currentArea) lastFavicon = bitmap
                }
            }
        }
    }

    private fun saveShortcutIcon(shortcutId: String, bitmap: Bitmap?): String? {
        if (bitmap == null) return null
        return saveBitmapToPrivateFolder("shortcut_icons", "$shortcutId.png", bitmap)
    }

    private fun saveWebsiteIcon(key: String, bitmap: Bitmap?): String? {
        if (bitmap == null) return null
        return saveBitmapToPrivateFolder("website_icons", "$key.png", bitmap)
    }

    private fun saveBitmapToPrivateFolder(folder: String, fileName: String, bitmap: Bitmap): String? = runCatching {
        val dir = File(filesDir, folder).apply { mkdirs() }
        val file = File(dir, fileName)
        val maxSide = 256
        val longest = maxOf(bitmap.width, bitmap.height).coerceAtLeast(1)
        val output = if (longest > maxSide) {
            val ratio = maxSide.toFloat() / longest.toFloat()
            Bitmap.createScaledBitmap(
                bitmap,
                (bitmap.width * ratio).toInt().coerceAtLeast(1),
                (bitmap.height * ratio).toInt().coerceAtLeast(1),
                true
            )
        } else bitmap
        FileOutputStream(file).use { output.compress(Bitmap.CompressFormat.PNG, 100, it) }
        if (output !== bitmap) output.recycle()
        file.relativeTo(filesDir).path
    }.getOrNull()

    private fun resolveStoredIcon(path: String): File =
        File(path).let { if (it.isAbsolute) it else File(filesDir, path) }

    private fun loadStoredIconInto(imageView: ImageView, site: SavedWebsite, iconPaths: List<String>) {
        val fallbackKey = "fallback:${site.url}:${site.title}"
        val fallback = iconCache.get(fallbackKey) ?: SiteIdentityHelper.createFallbackIcon(this, site.title, site.url).also {
            iconCache.put(fallbackKey, it)
        }
        imageView.setImageBitmap(fallback)
        if (iconPaths.isEmpty()) return
        val token = Any()
        imageView.tag = token
        val size = dp(64)
        val generation = gridGeneration
        iconDecodeExecutor.execute {
            if (generation != gridGeneration) return@execute
            val bitmap = iconPaths.firstNotNullOfOrNull { path ->
                val file = resolveStoredIcon(path)
                val key = file.absolutePath + ":" + file.lastModified()
                iconCache.get(key) ?: if (file.isFile) {
                    decodeIconSampled(file, size, size)?.also { iconCache.put(key, it) }
                } else null
            } ?: return@execute
            runOnUiThread {
                if (!isFinishing && !isDestroyed && imageView.tag === token) imageView.setImageBitmap(bitmap)
            }
        }
    }

    private fun decodeIconSampled(file: File, reqWidth: Int, reqHeight: Int): Bitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
        var sample = 1
        while (bounds.outWidth / sample > 2 * reqWidth || bounds.outHeight / sample > 2 * reqHeight) {
            sample *= 2
        }
        BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        })
    }.getOrNull()

    private fun syncPinnedShortcutConfirmations(refresh: Boolean = true) {
        if (!ShortcutManagerHelper.isPinSupported(this)) return
        val pinnedIds = runCatching { ShortcutManagerHelper.pinnedIds(this) }.getOrDefault(emptySet())
        val newlyConfirmed = database.getAllShortcuts().filter { !it.pinConfirmed && it.shortcutId in pinnedIds }
        newlyConfirmed.forEach { database.markPinConfirmed(it.shortcutId) }
        if (refresh && newlyConfirmed.isNotEmpty() && !browserVisible) refreshHome()
        // 某些 Android 启动器不会可靠地把仍然可用的桌面固定图标返回给 pinnedShortcuts。
        // 因此“查不到”不再被判定为失效，避免明明能打开却反复提示快捷方式不存在。
    }

    private fun launchFileChooser(params: WebChromeClient.FileChooserParams) {
        val baseIntent = runCatching { params.createIntent() }.getOrElse {
            cancelWebFileChooser()
            Toast.makeText(this, "无法打开系统文件选择器。", Toast.LENGTH_SHORT).show(); return
        }
        val extraIntents = mutableListOf<Intent>()
        if (acceptsImages(params) && ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            createCameraIntent()?.let(extraIntents::add)
        }
        val chooser = Intent.createChooser(baseIntent, "选择文件").apply {
            if (extraIntents.isNotEmpty()) putExtra(Intent.EXTRA_INITIAL_INTENTS, extraIntents.toTypedArray())
        }
        try { fileChooserLauncher.launch(chooser) }
        catch (_: ActivityNotFoundException) {
            cancelWebFileChooser()
            Toast.makeText(this, "系统没有可用的文件选择器。", Toast.LENGTH_SHORT).show()
        }
    }

    private fun cancelWebFileChooser() {
        val callback = fileChooserCallback
        fileChooserCallback = null
        fileChooserPage = null
        pendingFileChooserParams = null
        cameraPhotoUri = null
        runCatching { callback?.onReceiveValue(null) }
    }

    private fun createCameraIntent(): Intent? {
        val intent = Intent(MediaStore.ACTION_IMAGE_CAPTURE)
        if (intent.resolveActivity(packageManager) == null) return null
        val cameraDir = File(cacheDir, "camera").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val photoFile = File(cameraDir, "IMG_$stamp.jpg")
        val uri = FileProvider.getUriForFile(this, "$packageName.files", photoFile)
        cameraPhotoUri = uri
        return intent.apply {
            putExtra(MediaStore.EXTRA_OUTPUT, uri)
            addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    private fun acceptsImages(params: WebChromeClient.FileChooserParams): Boolean {
        val types = params.acceptTypes.filter { it.isNotBlank() }
        return types.isEmpty() || types.any { it == "*/*" || it.startsWith("image/") }
    }

    private fun permissionGranted(permission: String, results: Map<String, Boolean>): Boolean =
        results[permission] == true ||
            ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun denyPendingCefriumPermission(tab: BrowserTab? = null) {
        if (tab == null || pendingCefriumPermissionTab === tab) {
            pendingCefriumPermissionRequest?.let { runCatching { it.deny() } }
            pendingCefriumPermissionRequest = null
            pendingCefriumPermissionTab = null
        }
    }

    private fun promptCefriumPermissions(tab: BrowserTab, request: CefriumPermissionRequest) {
        if (cefriumPermissionLauncherPending || pendingCefriumPermissionRequest != null) {
            runCatching { request.deny() }
            return
        }
        val wanted = request.permissions
        val offered = setOf(
            CefriumPermission.CAMERA,
            CefriumPermission.MICROPHONE,
            CefriumPermission.GEOLOCATION,
            CefriumPermission.NOTIFICATIONS
        )
        if (wanted.isEmpty() || wanted.any { it !in offered } ||
            (CefriumPermission.NOTIFICATIONS in wanted && !BrowserPrefs.webNotifications(this))
        ) {
            runCatching { request.deny() }
            return
        }
        pendingCefriumPermissionRequest = request
        pendingCefriumPermissionTab = tab
        val labels = buildList {
            if (CefriumPermission.CAMERA in wanted) add("相机")
            if (CefriumPermission.MICROPHONE in wanted) add("麦克风")
            if (CefriumPermission.GEOLOCATION in wanted) add("位置")
            if (CefriumPermission.NOTIFICATIONS in wanted) add("通知")
        }
        val origin = request.origin.orEmpty()
        val host = runCatching { Uri.parse(origin).host }.getOrNull()?.takeIf { it.isNotBlank() } ?: "当前网页"
        MalDialog(this)
            .setTitle("网页权限请求")
            .setMessage(host + " 请求使用" + labels.joinToString("、") + "。是否允许？")
            .setNegativeButton("拒绝") { _, _ ->
                runCatching { request.deny() }
                if (pendingCefriumPermissionRequest === request) {
                    pendingCefriumPermissionRequest = null
                    pendingCefriumPermissionTab = null
                }
            }
            .setOnCancelListener {
                denyPendingCefriumPermission(tab)
            }
            .setPositiveButton("允许") { _, _ ->
                if (pendingCefriumPermissionRequest !== request || !isActiveTab(tab) || !browserVisible) {
                    runCatching { request.deny() }
                    if (pendingCefriumPermissionRequest === request) {
                        pendingCefriumPermissionRequest = null
                        pendingCefriumPermissionTab = null
                    }
                    return@setPositiveButton
                }
                val androidPermissions = buildList {
                    if (CefriumPermission.CAMERA in wanted) add(Manifest.permission.CAMERA)
                    if (CefriumPermission.MICROPHONE in wanted) add(Manifest.permission.RECORD_AUDIO)
                    if (CefriumPermission.GEOLOCATION in wanted) {
                        add(Manifest.permission.ACCESS_FINE_LOCATION)
                        add(Manifest.permission.ACCESS_COARSE_LOCATION)
                    }
                    if (CefriumPermission.NOTIFICATIONS in wanted && Build.VERSION.SDK_INT >= 33) {
                        add(Manifest.permission.POST_NOTIFICATIONS)
                    }
                }.distinct()
                val missing = androidPermissions.filter {
                    ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
                }
                if (missing.isEmpty()) {
                    pendingCefriumPermissionRequest = null
                    pendingCefriumPermissionTab = null
                    runCatching { request.grant() }
                } else {
                    cefriumPermissionLauncherPending = true
                    runCatching { cefriumPermissionLauncher.launch(missing.toTypedArray()) }
                        .onFailure {
                            cefriumPermissionLauncherPending = false
                            denyPendingCefriumPermission(tab)
                        }
                }
            }
            .show()
    }

    private fun promptWebPermissions(request: PermissionRequest) {
        val requestedLabels = buildList {
            if (PermissionRequest.RESOURCE_VIDEO_CAPTURE in request.resources) add("相机")
            if (PermissionRequest.RESOURCE_AUDIO_CAPTURE in request.resources) add("麦克风")
        }
        if (requestedLabels.isEmpty()) { request.deny(); return }
        pendingWebPermissionRequest?.takeIf { it != request }?.deny()
        val page = activeWeb
        val document = page.url
        val host = request.origin?.host ?: request.origin?.toString().orEmpty().ifBlank { "当前网页" }
        MalDialog(this)
            .setTitle("网页权限请求")
            .setMessage("$host 请求使用${requestedLabels.joinToString("、")}。是否允许？")
            .setNegativeButton("拒绝") { _, _ -> request.deny() }
            .setPositiveButton("允许") { _, _ ->
                if (browserVisible && page === activeWeb && page.url == document) grantWebPermissionsAfterAndroidPermission(request) else request.deny()
            }
            .setOnCancelListener { request.deny() }
            .show()
    }

    private fun grantWebPermissionsAfterAndroidPermission(request: PermissionRequest) {
        val androidPermissions = mutableSetOf<String>()
        request.resources.forEach { resource ->
            when (resource) {
                PermissionRequest.RESOURCE_VIDEO_CAPTURE -> androidPermissions += Manifest.permission.CAMERA
                PermissionRequest.RESOURCE_AUDIO_CAPTURE -> androidPermissions += Manifest.permission.RECORD_AUDIO
            }
        }
        val missing = androidPermissions.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) {
            request.grant(request.resources.filter {
                it == PermissionRequest.RESOURCE_VIDEO_CAPTURE || it == PermissionRequest.RESOURCE_AUDIO_CAPTURE
            }.toTypedArray())
        } else {
            pendingWebPermissionRequest?.takeIf { it != request }?.deny()
            pendingWebPermissionRequest = request
            webPermissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun enqueueDownload(
        url: String,
        userAgent: String?,
        contentDisposition: String?,
        mimeType: String?,
        cookieHeader: String? = null,
        useWebViewCookies: Boolean = true
    ): Boolean {
        if (!UrlTools.isHttpOrHttps(url)) {
            runOnUiThread {
                Toast.makeText(this, "该下载链接无法直接处理。", Toast.LENGTH_LONG).show()
            }
            return false
        }
        val fileName = URLUtil.guessFileName(url, contentDisposition, mimeType)
        val request = DownloadManager.Request(Uri.parse(url)).apply {
            setTitle(fileName)
            setDescription(Uri.parse(url).host ?: "网页下载")
            mimeType?.takeIf { it.isNotBlank() }?.let { setMimeType(it) }
            setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
            userAgent?.takeIf { it.isNotBlank() }?.let { addRequestHeader("User-Agent", it) }
            val cookies = if (useWebViewCookies) CookieManager.getInstance().getCookie(url) else cookieHeader
            cookies?.takeIf { it.isNotBlank() }?.let { addRequestHeader("Cookie", it) }
        }
        val manager = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val queued = runCatching {
            manager.enqueue(request)
            true
        }.getOrDefault(false)
        runOnUiThread {
            Toast.makeText(
                this,
                if (queued) "已开始下载：$fileName" else "下载启动失败。",
                if (queued) Toast.LENGTH_SHORT else Toast.LENGTH_LONG
            ).show()
        }
        return queued
    }

    private fun canOpenPagePopup(tab: BrowserTab, userGesture: Boolean): Boolean =
        !isFinishing && !isDestroyed && browserVisible && isActiveTab(tab) &&
            (userGesture || tab.wasRecentlyTouched(5_000L))

    private fun showPopupFailure(opener: BrowserTab) {
        binding.root.post {
            if (!isFinishing && !isDestroyed && opener in tabs) {
                Toast.makeText(this, "无法打开登录窗口，请回到原网页重试。", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun removePopupState(tab: BrowserTab): PopupOpener? {
        authorizations.remove(tab)
        externalReturns.remove(tab)
        pendingWebAppLinks.remove(tab)
        continuingWebLinks.remove(tab)
        val opener = popupOpeners.remove(tab)
        popupOpeners.entries.removeAll { it.value.tab === tab }
        return opener
    }

    private fun returnToPopupOpener(opener: PopupOpener) {
        selectTab(opener.tab)
        if (opener.shortcut) applyDisplayMode(true)
        else if (opener.immersive) setFullscreen(true)
    }

    private fun observeAuthorization(tab: BrowserTab, url: String) {
        WebAuthorization.returnTarget(url)?.let {
            authorizations[tab] = Authorization(it, android.os.SystemClock.elapsedRealtime())
        }
    }

    private fun authorizationFor(tab: BrowserTab): Authorization? =
        authorizations[tab]?.takeIf {
            android.os.SystemClock.elapsedRealtime() - it.observedAt < AUTHORIZATION_WINDOW_MS
        }

    private fun externalReturnTab(url: String): BrowserTab? =
        externalReturns.entries.filter { (tab, auth) ->
            tab in tabs && android.os.SystemClock.elapsedRealtime() - auth.observedAt < AUTHORIZATION_WINDOW_MS &&
                auth.target.matches(url)
        }.singleOrNull()?.key

    internal fun isAwaitingBrowserReturn(url: String): Boolean = externalReturnTab(url) != null

    internal fun completeExternalBrowserReturn(url: String): Boolean {
        val tab = externalReturnTab(url) ?: return false
        externalReturns.remove(tab)
        CrashDiagnostics.event(this, "授权已回到原标签")
        pages.clear()
        if (!isActiveTab(tab) || !browserVisible) selectTab(tab)
        tab.loadUrl(url)
        return true
    }

    private fun handleIncomingBrowserLink(intent: Intent): Boolean {
        if (intent.action != Intent.ACTION_VIEW) return false
        val url = intent.dataString?.takeIf(UrlTools::isHttpOrHttps) ?: return false
        val uri = Uri.parse(url)
        if (uri.host.isNullOrBlank() || uri.userInfo != null) return true
        if ((application as MinimalBrowserApp).routeExternalBrowserReturn(this, url)) return true
        if (WebAuthorization.isOAuthResponse(url)) {
            Toast.makeText(this, "找不到对应的登录窗口，请回到原网页重新登录。", Toast.LENGTH_LONG).show()
            return true
        }
        if (this is ShortcutActivity || localSites.isLocalUrl(url)) return true
        newTab(url)
        return true
    }

    private fun shouldStorePageUrl(tab: BrowserTab, url: String): Boolean =
        UrlTools.isHttpOrHttps(url) && !WebAuthorization.isOAuthResponse(url) &&
            !WebAuthorization.isDiscordAuthorization(url) && WebAuthorization.returnTarget(url) == null &&
            authorizationFor(tab)?.target?.matches(url) != true

    private fun handleBrowserNavigation(
        tab: BrowserTab,
        url: String,
        mainFrame: Boolean,
        userGesture: Boolean,
        method: String
    ): Boolean {
        val isWeb = UrlTools.isHttpOrHttps(url)
        if (isWeb) {
            if (!mainFrame) return false
            observeAuthorization(tab, url)
            val continuation = continuingWebLinks.remove(tab)
            if (continuation?.url == url &&
                android.os.SystemClock.elapsedRealtime() - continuation.startedAt < 5_000L
            ) return false
            if (!method.equals("GET", true) || !isActiveTab(tab) || !browserVisible ||
                !url.startsWith("https:", true) || localSites.isLocalUrl(url) || WebAuthorization.isOAuthResponse(url)
            ) return false
            val auth = authorizationFor(tab)
            if (auth?.target?.matches(url) == true) return false
            if (WebAuthorization.isDiscordAuthorization(url)) {
                if ((!userGesture && !tab.wasRecentlyTouched(5_000L) &&
                        popupOpeners[tab]?.tab?.wasRecentlyTouched(5_000L) != true) || auth == null
                ) return false
                return queueWebAppLink(url, DISCORD_PACKAGE, tab, auth)
            }
            if (!userGesture || auth != null || tab in popupOpeners) return false
            val currentHost = tab.url?.let { Uri.parse(it).host }
            if (currentHost.equals(Uri.parse(url).host, ignoreCase = true)) return false
            return queueWebAppLink(url, null, tab, null)
        }

        val scheme = Uri.parse(url).scheme?.lowercase(Locale.ROOT)
        if (scheme in setOf("about", "data", "blob", "file", "javascript", null)) return false
        if (!mainFrame || !isActiveTab(tab) || !browserVisible) return true
        // Complete the handoff outside the engine's navigation callback.
        binding.root.post {
            if (!isFinishing && !isDestroyed && isActiveTab(tab) && browserVisible) {
                offerExternalApp(tab, url, userGesture)
            }
        }
        return true
    }

    private fun queueWebAppLink(url: String, preferredPackage: String?, tab: BrowserTab, auth: Authorization?): Boolean {
        if ((Build.VERSION.SDK_INT < 30 && preferredPackage == null) || !binding.root.isAttachedToWindow) return false
        if (pendingWebAppLinks[tab] == url) return true
        pendingWebAppLinks[tab] = url
        binding.root.post {
            if (pendingWebAppLinks[tab] != url) return@post
            pendingWebAppLinks.remove(tab)
            if (isFinishing || isDestroyed || !isActiveTab(tab) || tab !in tabs || !browserVisible) return@post
            CrashDiagnostics.event(this, "处理网页应用链接")
            if (!tryOpenWebAppLink(url, preferredPackage, tab, auth)) {
                CrashDiagnostics.event(this, "网页链接继续在原标签加载")
                continuingWebLinks[tab] = ContinuingWebLink(url, android.os.SystemClock.elapsedRealtime())
                runCatching { tab.loadUrl(url) }.onFailure { error ->
                    continuingWebLinks.remove(tab)
                    CrashDiagnostics.record(this, Thread.currentThread(), error)
                    showNavigationError(tab, url, "网页链接无法打开，可重试。")
                }
            }
        }
        return true
    }

    private fun tryOpenWebAppLink(url: String, preferredPackage: String?, tab: BrowserTab, auth: Authorization?): Boolean {
        if (Build.VERSION.SDK_INT < 30 && preferredPackage == null) return false
        val uri = Uri.parse(url)
        if (uri.host.isNullOrBlank() || uri.userInfo != null) return false
        val intent = Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE).apply {
            setPackage(preferredPackage)
            if (preferredPackage == null && Build.VERSION.SDK_INT >= 30) {
                addFlags(Intent.FLAG_ACTIVITY_REQUIRE_NON_BROWSER or Intent.FLAG_ACTIVITY_REQUIRE_DEFAULT)
            }
        }
        if (!runCatching { startActivity(intent) }.isSuccess) return false
        CrashDiagnostics.event(this, "外部应用已启动")
        val openedAt = android.os.SystemClock.elapsedRealtime()
        externalAppOpenedAt = openedAt
        if (auth != null) externalReturns[tab] = auth.copy(observedAt = openedAt)
        return true
    }

    private fun offerExternalApp(tab: BrowserTab, url: String, userGesture: Boolean) {
        val link = ExternalAppLink.parse(url)
        if (link == null || link.packageName == packageName) {
            Toast.makeText(this, "这个外部链接无法打开。", Toast.LENGTH_SHORT).show()
            return
        }
        val fallback = link.browserFallback
        val auth = WebAuthorization.returnTarget(link.address.toString())?.let {
            Authorization(it, android.os.SystemClock.elapsedRealtime())
        } ?: authorizationFor(tab) ?: popupOpeners[tab]?.tab?.let(::authorizationFor)
        fun continueInBrowser() {
            if (!fallback.isNullOrBlank() && fallback != tab.url) tab.loadUrl(fallback)
        }
        fun launch() {
            if (tab !in tabs || !isActiveTab(tab) || isFinishing || isDestroyed) return
            CrashDiagnostics.event(this, "尝试打开外部应用")
            val opened = runCatching {
                startActivity(link.viewIntent(DISCORD_PACKAGE))
            }.onFailure {
                CrashDiagnostics.event(this, "外部应用启动失败 " + it.javaClass.simpleName)
            }.isSuccess
            if (opened) {
                val openedAt = android.os.SystemClock.elapsedRealtime()
                externalAppOpenedAt = openedAt
                if (auth != null) externalReturns[tab] = auth.copy(observedAt = openedAt)
                return
            }
            if (!fallback.isNullOrBlank()) continueInBrowser()
            else Toast.makeText(this, "无法打开对应应用，当前网页已保留。", Toast.LENGTH_LONG).show()
        }

        val discord = link.address.scheme.equals("discord", true) || link.packageName == DISCORD_PACKAGE
        if (userGesture || tab.wasRecentlyTouched(3_000L)) {
            launch()
        } else if (!externalAppPrompt) {
            externalAppPrompt = true
            val dialog = MalDialog(this).setTitle(if (discord) "用 Discord 继续？" else "打开外部应用？")
                .setPositiveButton("打开") { _, _ -> externalAppPrompt = false; launch() }
                .setNegativeButton(if (fallback != null) "留在浏览器" else "取消") { _, _ ->
                    externalAppPrompt = false
                    continueInBrowser()
                }
                .setOnCancelListener { externalAppPrompt = false }
            dialog.show()
        }
    }

    private fun updateNavButtons() {
        binding.tabCount.text = tabs.size.toString()
    }

    private fun applyUserAgentSetting() {
        activeWeb.setUserAgentOverride(if (BrowserPrefs.desktopMode(this)) buildUserAgent() else null)
    }

    private fun buildUserAgent(): String = WebViewCompatibility.buildBrowserLikeUserAgent(this)

    private fun requestNotificationPermissionOnce() {
        if (Build.VERSION.SDK_INT >= 33 &&
            BrowserPrefs.webNotifications(this) &&
            !BrowserPrefs.notificationPermissionAsked(this) &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            BrowserPrefs.setNotificationPermissionAsked(this, true)
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun notifyKeepAliveUrl(url: String) {
        if (!BrowserPrefs.keepAlive(this)) return
        runCatching {
            startService(Intent(this, KeepAliveService::class.java)
                .setAction(KeepAliveService.ACTION_UPDATE_URL)
                .putExtra(KeepAliveService.EXTRA_URL, url))
        }
    }

    private fun newTab(url: String) = openSite(url, newTab = true)

    private fun selectTab(page: BrowserTab) {
        if (activeWeb !== page) {
            if (activeWeb in tabs && popupOpeners[page]?.tab !== activeWeb) {
                if (browserVisible && !mainRendererGone) pages.capture(activeWeb)
                runCatching { activeWeb.onPause() }
            }
            pendingWebPermissionRequest?.deny()
            pendingWebPermissionRequest = null
            denyPendingCefriumPermission(activeWeb)
        }
        val stayPinned = browserVisible && shortcutMode && activeWeb === page
        val stayImmersive = browserVisible && fullscreen && (pageFullscreenOwner == null || pageFullscreenOwner === page)
        if (activeWeb !== page) {
            activeWeb.onToolbarTap = null
            pageFullscreenOwner = null
        }
        activeWeb = page
        mainRendererGone = false
        for (tab in tabs) tab.visibility = if (tab === page) View.VISIBLE else View.GONE
        runCatching { page.onResume() }
        if (deferredLoads.remove(page)) tabUrls[page]?.let(page::loadUrl)
        applyDisplayMode(stayPinned, stayImmersive)
        binding.urlInput.setText(page.url ?: tabUrls[page].orEmpty())
        binding.loadingProgress.visibility = View.GONE
        lastPageTitle = page.title.orEmpty()
        lastFavicon = page.favicon
        updateNavButtons()
    }

    private fun closeTab(page: BrowserTab) = closeTab(page, browserAlreadyClosing = false)

    private fun closeTab(page: BrowserTab, browserAlreadyClosing: Boolean) {
        val index = tabs.indexOf(page)
        if (index < 0) return
        if (tabs.size == 1) {
            runCatching { createBrowserTab() }.getOrElse { error ->
                showTabCreationFailure("关闭最后一个标签", error)
                return
            }
        }
        val opener = removePopupState(page)
        if (fileChooserPage === page) cancelWebFileChooser()
        denyPendingCefriumPermission(page)
        tabs.remove(page)
        storageCheckTabs.remove(page)
        chromiumMetadataRequestedUrls.remove(page)
        if (activeWeb === page && !browserVisible) {
            // Closing a tab behind the home grid must not navigate away or load a deferred tab.
            activeWeb = tabs[index.coerceAtMost(tabs.lastIndex)]
            mainRendererGone = false
        } else if (activeWeb === page) {
            if (opener != null && opener.tab in tabs) returnToPopupOpener(opener)
            else selectTab(tabs[index.coerceAtMost(tabs.lastIndex)])
        }
        bridges.remove(page)?.close()
        cefriumBridges.remove(page)?.close()
        deferredLoads.remove(page)
        tabUrls.remove(page)
        binding.tabHost.removeView(page)
        if (!browserAlreadyClosing) runCatching { page.stopLoading() }
        if (clearancePage === page) clearancePage = null
        if (edgePage === page) edgePage = null
        pages.forget(page)
        runCatching { page.destroy(browserAlreadyClosing = browserAlreadyClosing) }
        updateNavButtons()
        if (browserVisible && tabs.size == 1 && activeWeb.url == null && activeWeb !in tabUrls) showHome()
    }

    private fun showTabs() {
        if (browserVisible && !mainRendererGone) pages.capture(activeWeb)
        pages.tabs(tabs.toList(), { activeWeb }, { it.url ?: tabUrls[it].orEmpty() },
            { if (it in tabs) selectTab(it) }, { closeTab(it) }, { addPanel() })
    }
    private fun setFullscreen(enabled: Boolean) {
        pageFullscreenOwner = null
        shortcutMode = false
        fullscreen = enabled
        setToolbarVisible(!enabled)
        applySystemUiMode()
    }

    private fun releaseAddressFocus() {
        if (!binding.urlInput.hasFocus()) return
        WindowCompat.getInsetsController(window, window.decorView).hide(WindowInsetsCompat.Type.ime())
        binding.urlInput.clearFocus()
    }

    private fun setToolbarVisible(visible: Boolean) {
        val bar = binding.browserHeader
        val overlay = fullscreen || shortcutMode
        val reserved = if (overlay) 0 else bar.layoutParams.height
        val resized = binding.browserContent.paddingBottom != reserved
        if (!visible) releaseAddressFocus()
        if (visible && bar.visibility != View.VISIBLE && !mainRendererGone) {
            binding.urlInput.setText(activeWeb.url ?: tabUrls[activeWeb].orEmpty())
        }
        bar.visibility = if (visible) View.VISIBLE else View.GONE
        binding.browserContent.setPadding(0, 0, 0, reserved)
        syncFullscreenControls()
        ViewCompat.requestApplyInsets(binding.root)
        if (resized) scheduleViewportRefresh()
    }

    private val toggleToolbar: () -> Unit = {
        if (browserVisible && !mainRendererGone && (fullscreen || shortcutMode) && pages.screen == null) {
            setToolbarVisible(binding.browserHeader.visibility != View.VISIBLE)
        }
    }

    private fun syncFullscreenControls() {
        val expanded = browserVisible && (fullscreen || shortcutMode)
        val floating = expanded && BrowserPrefs.floatingControls(this)
        // The bar already provides a menu. Hide the ball while it is open, retaining its drag position.
        binding.floatButton.visibility = if (floating && binding.browserHeader.visibility != View.VISIBLE)
            View.VISIBLE else View.GONE
        val useGesture = expanded && !floating
        activeWeb.onToolbarTap = if (useGesture) toggleToolbar else null
        if (useGesture && toolbarAction == View.NO_ID) {
            toolbarAction = ViewCompat.addAccessibilityAction(binding.browserScreen, "显示或收起全屏底栏") { _, _ ->
                toggleToolbar()
                true
            }
            val hints = getSharedPreferences("release_notices", MODE_PRIVATE)
            if (!hints.getBoolean("two_finger_toolbar", false)) {
                Toast.makeText(this, "双指同时轻点网页，可显示或收起底栏", Toast.LENGTH_LONG).show()
                hints.edit().putBoolean("two_finger_toolbar", true).apply()
            }
        } else if (!useGesture && toolbarAction != View.NO_ID) {
            ViewCompat.removeAccessibilityAction(binding.browserScreen, toolbarAction)
            toolbarAction = View.NO_ID
        }
    }

    private fun showPageZoom() {
        val page = activeWeb
        val levels = BrowserPrefs.zoomLevels
        MalDialog(this).setTitle("网页缩放").setSingleChoiceItems(
            levels.map { "$it%" }.toTypedArray(), levels.indexOf(page.pageZoom)
        ) { dialog, index ->
            page.setZoomPercent(levels[index])
            dialog.dismiss()
        }.show()
    }

    private fun configureFloatingButton() {
        val ball = binding.floatButton
        ball.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val root = binding.root
            val left = root.paddingLeft.toFloat()
            val top = root.paddingTop.toFloat()
            ball.x = ball.x.coerceIn(left, maxOf(left, (root.width - root.paddingRight - ball.width).toFloat()))
            ball.y = ball.y.coerceIn(top, maxOf(top, (root.height - root.paddingBottom - ball.height).toFloat()))
        }
        ball.setOnClickListener {
            MalDialog(this).setItems(arrayOf("退出全屏", "显示底栏", "刷新", "返回主页", "网页缩放 · ${activeWeb.pageZoom}%")) { _, i ->
                when (i) {
                    0 -> setFullscreen(false)
                    1 -> setToolbarVisible(true)
                    2 -> activeWeb.reload()
                    3 -> showHome()
                    4 -> showPageZoom()
                }
            }.show()
        }
        var downX = 0f
        var downY = 0f
        var originX = 0f
        var originY = 0f
        var moved = false
        ball.setOnTouchListener { _, e ->
            val dx = e.rawX - downX
            val dy = e.rawY - downY
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX
                    downY = e.rawY
                    originX = ball.x
                    originY = ball.y
                    moved = false
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    if (kotlin.math.abs(dx) + kotlin.math.abs(dy) > dp(6)) moved = true
                    if (moved) {
                        ball.x = (originX + dx).coerceIn(0f, (binding.root.width - ball.width).coerceAtLeast(0).toFloat())
                        ball.y = (originY + dy).coerceIn(0f, (binding.root.height - ball.height).coerceAtLeast(0).toFloat())
                    }
                }
                android.view.MotionEvent.ACTION_UP -> if (!moved) ball.performClick()
            }
            true
        }
    }

    private fun setHomeEditing(editing: Boolean) {
        if (!::homeEditBar.isInitialized || editingHome == editing) return
        homeEditBar.visibility = if (editing) View.VISIBLE else View.GONE
        binding.manageButton.contentDescription = if (editing) "完成编辑" else "编辑"
    }

    private fun manageHome() {
        MalDialog(this).setTitle("编辑首页")
            .setItems(arrayOf("批量操作", "新建分类", "管理分类", "已打开的标签页", "检测网页并自选图标")) { _, index ->
                when (index) {
                    0 -> batchSites()
                    1 -> showAddCategoryDialog()
                    2 -> showManageCategoryDialog()
                    3 -> showTabs()
                    4 -> startActivity(Intent(this, SiteTestActivity::class.java))
                }
            }.show()
    }

    private fun batchSites() {
        val sites = database.getWebsites()
        val checked = BooleanArray(sites.size)
        MalDialog(this).setTitle("选择多个网页")
            .setMultiChoiceItems(sites.map(HomeSites::label).toTypedArray(), checked) { _, i, value -> checked[i] = value }
            .setPositiveButton("下一步") { _, _ ->
                val chosen = sites.filterIndexed { i, _ -> checked[i] }
                if (chosen.isEmpty()) return@setPositiveButton
                MalDialog(this).setItems(arrayOf("打开所选标签页", "移动到分类", "从首页移除")) { _, action ->
                    when (action) {
                        0 -> chosen.forEach { newTab(it.url) }
                        1 -> pickCategory { name ->
                            database.inTransaction { chosen.forEach { database.updateWebsiteCategory(it.id, name) } }
                            refreshHome()
                        }
                        2 -> confirmSiteRemoval(chosen)
                    }
                }.show()
            }.setNegativeButton("取消", null).show()
    }

    private fun searchHome() {
        val input = EditText(this).apply { hint = "输入网页名称或网址"; isSingleLine = true }
        val list = android.widget.ListView(this)
        val sites = database.getWebsites()
        fun filter(query: String) {
            val matches = HomeSites.search(sites, query)
            list.adapter = android.widget.ArrayAdapter(this, android.R.layout.simple_list_item_1, matches.map(HomeSites::label))
            list.tag = matches
        }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; addView(input); addView(list) }
        val dialog = MalDialog(this).setTitle("搜索网页").setView(box).create()
        filter("")
        input.doAfterTextChanged { filter(it.toString()) }
        list.setOnItemClickListener { _, _, i, _ ->
            val site = (list.tag as List<*>)[i] as SavedWebsite
            dialog.dismiss()
            if (editingHome) editSite(site) else newTab(site.url)
        }
        dialog.show()
    }

    private var selectedImageCallback: ((Bitmap?) -> Unit)? = null
    private val siteImagePicker = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        val receive = selectedImageCallback ?: pages.addPage?.let { it::receiveIcon }
        selectedImageCallback = null
        if (receive != null && uri != null) {
            iconDecodeExecutor.execute {
                val bitmap = runCatching {
                    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
                    require(options.outWidth > 0 && options.outHeight > 0)
                    var sample = 1
                    while (maxOf(options.outWidth, options.outHeight) / sample > 512) sample *= 2
                    options.inJustDecodeBounds = false
                    options.inSampleSize = sample
                    contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
                }.getOrNull()
                runOnUiThread {
                    if (!isDestroyed && !isFinishing) {
                        receive(bitmap)
                        if (bitmap == null) Toast.makeText(this, "无法读取图片，请重新选择", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        } else receive?.invoke(null)
    }

    private fun addIconPicker(fields: LinearLayout, image: ImageView, choose: (Bitmap) -> Unit) {
        fields.addView(MalUi(this).action("从相册选择图标").apply {
            setOnClickListener {
                selectedImageCallback = { bitmap ->
                    if (bitmap != null && fields.isAttachedToWindow) {
                        image.setImageBitmap(bitmap)
                        choose(bitmap)
                    }
                }
                siteImagePicker.launch("image/*")
            }
        })
    }

    private fun editSite(site: SavedWebsite, iconPaths: List<String> = listOfNotNull(site.iconPath)) {
        val name = EditText(this).apply { setText(site.title); isSingleLine = true; hint = "网页名称" }
        val url = EditText(this).apply {
            setText(site.url)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
            isSingleLine = true
            hint = "网址"
        }
        val fields = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; addView(name); addView(url) }
        var chosen: Bitmap? = null
        val image = ImageView(this).apply { styleWebsiteIcon() }
        fields.addView(image, LinearLayout.LayoutParams(dp(56), dp(56)))
        loadStoredIconInto(image, site, iconPaths)
        addIconPicker(fields, image) { image.tag = null; chosen = it }
        val dialog = MalDialog(this).setTitle("编辑网页").setView(android.widget.ScrollView(this).apply { addView(fields) })
            .setPositiveButton("保存", null).setNegativeButton("取消", null).show()
        dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE)?.setOnClickListener {
            val target = UrlTools.normalize(url.text.toString())
            if (name.text.isBlank() || target == null) {
                Toast.makeText(this, "请检查名称和网址", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (!HomeSites.sameEntry(site, database.getWebsiteByUrl(site.url))) {
                Toast.makeText(this, "原网页已变更，请重新选择", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
                refreshHome()
                return@setOnClickListener
            }
            val custom = chosen?.let { saveWebsiteIcon("custom_" + UUID.randomUUID(), it) }
            if ((chosen != null && custom == null) ||
                !database.editWebsite(site, name.text.toString().trim(), target, custom)) {
                custom?.let { resolveStoredIcon(it).delete() }
                Toast.makeText(this, "图标保存失败或网址已存在", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            database.getConfirmedShortcuts().filter { it.url == target }.forEach { shortcut ->
                runCatching { ShortcutManagerHelper.updateShortcut(this, shortcut) }
            }
            dialog.dismiss()
            refreshHome()
        }
    }

    private fun pickCategory(action: (String) -> Unit) {
        val names = database.getCategories()
        MalDialog(this).setTitle("选择分类").setItems(names.toTypedArray()) { _, i -> action(names[i]) }.show()
    }

    private val retainedAdd by lazy {
        androidx.lifecycle.ViewModelProvider(this)[AddPageRetention::class.java]
    }

    private fun addPanel(fromTabs: Boolean = pages.screen == "tabs", restore: Bundle? = null) {
        val draft = retainedAdd.take() ?: AddDraft(currentCategory).apply {
            localTab = restore?.getBoolean("mal_add_local") == true
            web.name = restore?.getString("mal_web_name")
            web.category = restore?.getString("mal_web_category") ?: currentCategory
            local.category = restore?.getString("mal_local_category") ?: currentCategory
        }
        pages.add(fromTabs, ::showTabs) { panel, back ->
            AddWebsitePage(
                panel, draft, back, ::newTab, ::detectWebsitePreview,
                pickIcon = {
                    try {
                        siteImagePicker.launch("image/*")
                    } catch (_: ActivityNotFoundException) {
                        draft.pickingLocalIcon = null
                        Toast.makeText(this, "无法打开相册", Toast.LENGTH_SHORT).show()
                    }
                },
                pickCategory = ::pickCategory,
                saveWebsite = ::saveWebsitePreview,
                pickSource = ::pickLocalSource,
                selectEntry = ::switchLocalEntry,
                discard = { if (it in pendingLocalImports) discardImport(it) },
                library = ::localMenu,
                librarySize = { localIndex.all.size }
            )
        }
        draft.selection?.let {
            pendingLocalImports.add(it.site)
            finishImport(it)
        }
    }

    private fun saveWebsitePreview(preview: WebsitePreview, category: String, name: String, chosen: Bitmap?) {
        if (isDestroyed || isFinishing) return
        val old = database.getWebsiteByUrl(preview.url)
        val fallback = SiteIdentityHelper.cleanDisplayName(null, preview.url)
        val title = name.ifBlank { preview.title ?: fallback }
        val icon = if (chosen != null) saveWebsiteIcon("custom_" + UUID.randomUUID(), chosen) ?: run {
            Toast.makeText(this, "无法保存所选图标", Toast.LENGTH_SHORT).show()
            return
        } else if (SiteIconSources.isManuallySelected(old?.iconPath)) old?.iconPath else
            preview.icon?.let { saveWebsiteIcon("site_" + UUID.randomUUID(), it) } ?: old?.iconPath
        val site = old ?: SavedWebsite(title = title, url = preview.url, iconPath = null,
            category = category, createdAt = System.currentTimeMillis())
        if (database.upsertWebsite(site.copy(title = title, iconPath = icon, category = category)) < 0) {
            Toast.makeText(this, "无法保存网页。", Toast.LENGTH_SHORT).show()
            return
        }
        siteMetadataRepository.record(
            preview.url, canonicalUrl = preview.finalUrl, title = title,
            iconLocalPath = icon, iconSource = if (chosen != null) "custom" else if (preview.icon != null) "add_page" else null,
            iconQuality = if (preview.icon != null) 85 else null,
            metadataStatus = if (icon != null) "resolved" else "title-only"
        )
        currentCategory = category
        showHome()
    }

    private val localIndex by lazy { getSharedPreferences("local_site_entries", MODE_PRIVATE) }
    private val importWorker = Executors.newSingleThreadExecutor()
    private val pendingLocalImports = mutableSetOf<LocalSites.Imported>()
    private var pendingImportMode = LocalSites.ImportMode.AUTO
    private val importPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importDocument(uri, pendingImportMode)
    }
    private val importDirectoryPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) importDirectory(uri)
    }

    private fun pickLocalSource(source: ImportSourceType) {
        try {
            when (source) {
                ImportSourceType.HTML -> {
                    pendingImportMode = LocalSites.ImportMode.HTML
                    importPicker.launch(arrayOf("text/html", "application/xhtml+xml", "application/octet-stream", "text/plain"))
                }
                ImportSourceType.ZIP -> {
                    pendingImportMode = LocalSites.ImportMode.ZIP
                    importPicker.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream", "application/x-zip"))
                }
                ImportSourceType.DIRECTORY -> importDirectoryPicker.launch(null)
            }
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "未找到系统文件选择器", Toast.LENGTH_LONG).show()
        } catch (_: SecurityException) {
            Toast.makeText(this, "系统未允许访问所选文件，请重新选择", Toast.LENGTH_LONG).show()
        }
    }

    private fun importDocument(uri: Uri, mode: LocalSites.ImportMode) {
        val page = pages.addPage ?: return
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        val status = TextView(this).apply { text = "正在读取本地文件…" }
        val dialog = MalDialog(this).setTitle("导入本地网页").setView(status)
            .setNegativeButton("取消") { _, _ -> cancelled.set(true) }
            .setOnCancelListener { cancelled.set(true) }.show()
        importWorker.execute {
            val result = runCatching {
                val name = runCatching {
                    contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                        if (it.moveToFirst()) it.getString(0) else null
                    }
                }.getOrNull() ?: uri.lastPathSegment.orEmpty()
                val site = contentResolver.openInputStream(uri)?.use { stream ->
                    localSites.import(stream, name, mode) { bytes ->
                        if (cancelled.get() || isDestroyed || isFinishing) {
                            throw java.io.InterruptedIOException("导入已取消")
                        }
                        runOnUiThread {
                            if (dialog.isShowing) status.text = "已读取/解压 " + (bytes / (1024 * 1024)) + " MB"
                        }
                    }
                } ?: error("无法读取所选文件")
                site to name.ifBlank { if (mode == LocalSites.ImportMode.ZIP) "网站.zip" else "网页.html" }
            }
            if (cancelled.get() || isDestroyed || isFinishing) {
                result.getOrNull()?.first?.folder?.deleteRecursively()
                return@execute
            }
            runOnUiThread {
                if (dialog.isShowing) dialog.dismiss()
                result.onSuccess { (site, name) ->
                    if (cancelled.get() || isDestroyed || isFinishing || pages.addPage !== page) {
                        discardImport(site)
                        return@onSuccess
                    }
                    val source = if (mode == LocalSites.ImportMode.ZIP) ImportSourceType.ZIP else ImportSourceType.HTML
                    completeImportedSite(site, name, source)
                }.onFailure {
                    if (!isDestroyed && !cancelled.get()) {
                        Toast.makeText(this, "导入失败 · " + it.localizedMessage, Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    private fun importDirectory(uri: Uri) {
        val page = pages.addPage ?: return
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        val status = TextView(this).apply { text = "正在扫描网站文件夹…" }
        val dialog = MalDialog(this).setTitle("导入本地网站文件夹").setView(status)
            .setNegativeButton("取消") { _, _ -> cancelled.set(true) }
            .setOnCancelListener { cancelled.set(true) }.show()

        importWorker.execute {
            val result = runCatching {
                val rootDocument = androidx.documentfile.provider.DocumentFile.fromTreeUri(this, uri)
                    ?.takeIf { it.isDirectory } ?: error("无法读取所选文件夹")
                val folderName = rootDocument.name?.takeIf { it.isNotBlank() } ?: "本地网站"
                val sources = ArrayList<LocalSites.ImportSource>()
                fun collect(directory: androidx.documentfile.provider.DocumentFile, prefix: String, depth: Int) {
                    if (cancelled.get()) throw java.io.InterruptedIOException("导入已取消")
                    require(depth <= 64) { "文件夹层级过深" }
                    for (child in directory.listFiles()) {
                        if (cancelled.get()) throw java.io.InterruptedIOException("导入已取消")
                        val childName = child.name?.takeIf { it.isNotBlank() } ?: continue
                        val relative = if (prefix.isBlank()) childName else prefix + "/" + childName
                        when {
                            child.isDirectory -> {
                                sources += LocalSites.ImportSource(relative, isDirectory = true)
                                require(sources.size <= 8192) { "文件夹内文件数量过多（最多 8192 项）" }
                                collect(child, relative, depth + 1)
                            }
                            child.isFile -> {
                                sources += LocalSites.ImportSource(
                                    relative,
                                    isDirectory = false,
                                    openStream = {
                                        contentResolver.openInputStream(child.uri)
                                            ?: error("无法读取文件：" + relative)
                                    }
                                )
                            }
                        }
                        require(sources.size <= 8192) { "文件夹内文件数量过多（最多 8192 项）" }
                    }
                }
                collect(rootDocument, "", 0)
                val site = localSites.importDirectory(sources) { bytes ->
                    if (cancelled.get() || isDestroyed || isFinishing) {
                        throw java.io.InterruptedIOException("导入已取消")
                    }
                    runOnUiThread {
                        if (dialog.isShowing) status.text = "已复制 " + (bytes / (1024 * 1024)) + " MB"
                    }
                }
                site to folderName
            }
            if (cancelled.get() || isDestroyed || isFinishing) {
                result.getOrNull()?.first?.folder?.deleteRecursively()
                return@execute
            }
            runOnUiThread {
                if (dialog.isShowing) dialog.dismiss()
                result.onSuccess { (site, name) ->
                    if (cancelled.get() || isDestroyed || isFinishing || pages.addPage !== page) {
                        discardImport(site)
                        return@onSuccess
                    }
                    completeImportedSite(site, name, ImportSourceType.DIRECTORY)
                }.onFailure {
                    if (!isDestroyed && !cancelled.get()) {
                        Toast.makeText(this, "文件夹导入失败 · " + it.localizedMessage, Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    private fun completeImportedSite(site: LocalSites.Imported, name: String, source: ImportSourceType) {
        pendingLocalImports.add(site)
        val entry = site.preferredEntry()
        if (entry != null) {
            finishImport(LocalSelection(site, source, name, entry))
        } else {
            // Cancelling this chooser must leave any previous ready-to-save site intact.
            MalDialog(this).setTitle("选择入口 HTML")
                .setItems(site.entries.toTypedArray()) { _, index ->
                    finishImport(LocalSelection(site, source, name, site.entries[index]))
                }
                .setNegativeButton("取消") { _, _ -> discardImport(site) }
                .setOnCancelListener { discardImport(site) }
                .show()
        }
    }

    private fun switchLocalEntry(choice: LocalSelection) {
        val entries = choice.site.entries
        MalDialog(this).setTitle("选择入口 HTML")
            .setItems(entries.toTypedArray()) { _, index ->
                if (entries[index] != choice.entry && pages.addPage?.draft?.selection === choice) {
                    finishImport(choice.copy(entry = entries[index]))
                }
            }
            .setNegativeButton("取消", null).show()
    }

    private fun discardImport(site: LocalSites.Imported) {
        pendingLocalImports.remove(site)
        Thread { site.folder.deleteRecursively() }.start()
    }

    private fun collectChromiumPageMetadata(
        tab: BrowserTab,
        browser: CefriumBrowser,
        pageUrl: String
    ) {
        if (tab !in tabs || pageUrl.isBlank() || browser.isClosed()) return
        if (chromiumMetadataRequestedUrls[tab] == pageUrl) return
        chromiumMetadataRequestedUrls[tab] = pageUrl
        SiteIdentityHelper.requestChromiumPageMeta(browser, pageUrl) { meta ->
            if (isDestroyed || tab !in tabs || browser.isClosed() || browser.url != pageUrl) return@requestChromiumPageMeta
            val fallback = meta?.bestTitle ?: browser.title.orEmpty()
            val localInfo = readLocalIdentity(pageUrl, fallback)
            val title = localInfo?.title?.takeIf { it.isNotBlank() }
                ?: meta?.bestTitle?.takeIf { it.isNotBlank() }
                ?: browser.title.orEmpty()
            val localSite = localSites.isLocalUrl(pageUrl) || pageUrl.startsWith("file:", true)
            siteMetadataRepository.record(
                pageUrl,
                title = title,
                name = meta?.name ?: localInfo?.name,
                shortName = meta?.shortName ?: localInfo?.shortName,
                startUrl = meta?.startUrl ?: localInfo?.startUrl,
                scope = meta?.scope ?: localInfo?.scope,
                isLocalSite = localSite,
                localRoot = localInfo?.rootPath?.let { rootPath ->
                    runCatching { File(rootPath).relativeTo(filesDir).invariantSeparatorsPath }.getOrNull()
                },
                localEntry = localInfo?.entryPath ?: if (localSite) Uri.parse(pageUrl).path?.trimStart('/') else null,
                metadataStatus = "metadata"
            )
            val localUrls = localIdentityIconUrls(pageUrl, localInfo)
            val candidates = (localUrls + meta?.iconUrls.orEmpty()).distinct().take(24)
            if (candidates.isEmpty()) return@requestChromiumPageMeta
            val hasLocalIcon = !localInfo?.iconCandidates.isNullOrEmpty()
            val source = when {
                hasLocalIcon -> localInfo?.iconSource ?: "local_html"
                !meta?.name.isNullOrBlank() || !meta?.shortName.isNullOrBlank() -> "web_manifest"
                else -> "chromium_dom"
            }
            val quality = if (hasLocalIcon) 100 else if (source == "web_manifest") 95 else 85
            SiteIdentityHelper.fetchBestBitmapForChromium(browser, pageUrl, candidates) { bitmap ->
                if (bitmap != null) {
                    persistChromiumIdentity(
                        tab, browser, pageUrl, bitmap, candidates.firstOrNull(), source, quality, title
                    )
                }
            }
        }
    }

    private fun persistChromiumIdentity(
        tab: BrowserTab,
        browser: CefriumBrowser,
        pageUrl: String,
        bitmap: Bitmap,
        iconUrl: String?,
        iconSource: String,
        iconQuality: Int,
        title: String?
    ) {
        if (isDestroyed || browser.isClosed() || browser.url != pageUrl) return
        val saved = database.getWebsiteByUrl(pageUrl)
        val oldMetadata = siteMetadataRepository.get(pageUrl)
        val quality = iconQuality.coerceIn(0, 100)
        val canReplace = quality >= (oldMetadata?.iconQuality ?: 0)
        val path = if (canReplace) saveWebsiteIcon(
            saved?.let { "site_" + it.id } ?: "identity_" + Integer.toHexString(pageUrl.hashCode()),
            bitmap
        ) else null
        val localSite = localSites.isLocalUrl(pageUrl) || pageUrl.startsWith("file:", true)
        val metadata = siteMetadataRepository.record(
            pageUrl,
            title = title,
            iconUrl = iconUrl,
            iconLocalPath = path,
            iconSource = iconSource,
            iconQuality = if (canReplace) quality else null,
            isLocalSite = localSite,
            metadataStatus = "icon"
        )
        val accepted = path != null && metadata.iconLocalPath == path
        if (saved != null) {
            val titleToStore = if (localSites.isLocalUrl(pageUrl) &&
                saved.title == localIndex.getString(pageUrl, null) && !title.isNullOrBlank()
            ) title else saved.title
            database.upsertWebsite(saved.copy(
                title = titleToStore,
                iconPath = if (SiteIconSources.isManuallySelected(saved.iconPath)) saved.iconPath
                    else metadata.iconLocalPath ?: saved.iconPath
            ))
        }
        if (!accepted) return
        tab.setFavicon(bitmap)
        if (isActiveTab(tab)) lastFavicon = bitmap
        database.getAllShortcuts().filter { it.url == pageUrl }.forEach { shortcut ->
            if (SiteIconSources.isManuallySelected(shortcut.iconPath)) return@forEach
            val shortcutPath = saveShortcutIcon(shortcut.shortcutId, bitmap) ?: return@forEach
            val updated = shortcut.copy(
                title = if (localSite && !title.isNullOrBlank() && shortcut.title == saved?.title &&
                    shortcut.title == localIndex.getString(pageUrl, null)) title else shortcut.title,
                iconPath = shortcutPath
            )
            database.upsertShortcut(updated)
            if (updated.pinConfirmed) runCatching { ShortcutManagerHelper.updateShortcut(this, updated) }
        }
    }

    private fun readLocalIdentity(url: String, fallback: String): LocalIdentity.Info? {
        localSites.identity(url, fallback)?.let { return it }
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return null
        if (!uri.scheme.equals("file", ignoreCase = true)) return null
        val file = runCatching { File(uri.path.orEmpty()).canonicalFile }.getOrNull() ?: return null
        val root = file.parentFile ?: return null
        if (!file.isFile) return null
        return runCatching {
            LocalIdentity.read(root, file.name, fallback).copy(
                rootPath = root.absolutePath,
                entryPath = file.name
            )
        }.getOrNull()
    }

    private fun decodeLocalIdentity(info: LocalIdentity.Info?): Bitmap? {
        if (info == null) return null
        for (candidate in info.iconCandidates) {
            // SVG (especially <text>/emoji SVGs) must be rasterized by Chromium, not
            // AndroidSVG. A non-null but visually wrong AndroidSVG bitmap would otherwise
            // stop the real browser renderer from ever being tried after the page opens.
            val bitmap = candidate.file?.let { file ->
                runCatching {
                    file.takeIf { it.isFile && it.length() in 1..(2L * 1024L * 1024L) }?.let {
                        when {
                            it.extension.equals("svg", true) -> null
                            it.extension.equals("ico", true) -> SiteIdentityHelper.decodeIcoFile(it)
                            else -> decodeIconSampled(it, 192, 192)
                        }
                    }
                }.getOrNull()
            } ?: candidate.dataUri?.takeUnless {
                it.substringBefore(',').contains("image/svg", true)
            }?.let { runCatching { SiteIdentityHelper.decodeDataUrl(it) }.getOrNull() }
            if (bitmap != null) return bitmap
        }
        return null
    }

    private fun localIdentityIconUrls(url: String, info: LocalIdentity.Info?): List<String> =
        info?.iconCandidates.orEmpty().mapNotNull { candidate ->
            candidate.dataUri ?: candidate.remoteUrl ?: candidate.file?.let { file ->
                localSites.assetUrl(url, file)
                    ?: if (url.startsWith("file:", true)) Uri.fromFile(file).toString() else null
            }
        }.distinct()

    private fun isCurrentPage(tab: BrowserTab, url: String): Boolean =
        !isDestroyed && isActiveTab(tab) && (tab.url ?: tabUrls[tab]) == url

    private fun applyRefreshedIdentity(
        tab: BrowserTab,
        url: String,
        title: String,
        bitmap: Bitmap?,
        onComplete: ((String, Bitmap?) -> Unit)? = null,
        iconSource: String = "manual_refresh",
        iconQuality: Int = 80,
        iconUrl: String? = null,
        name: String? = null,
        shortName: String? = null,
        startUrl: String? = null,
        scope: String? = null
    ) {
        if (!isCurrentPage(tab, url)) return
        val resolvedTitle = title.trim().take(160).ifBlank {
            SiteIdentityHelper.cleanDisplayName(lastPageTitle, url)
        }
        if (resolvedTitle.isNotBlank()) lastPageTitle = resolvedTitle

        val saved = database.getWebsiteByUrl(url)
        val oldMetadata = siteMetadataRepository.get(url)
        val normalizedQuality = iconQuality.coerceIn(0, 100)
        val canReplaceIcon = bitmap != null && normalizedQuality >= (oldMetadata?.iconQuality ?: 0)
        val candidateIconPath = if (canReplaceIcon) bitmap?.let {
            saveWebsiteIcon(
                saved?.let { site -> "site_" + site.id } ?: "identity_" + Integer.toHexString(url.hashCode()),
                it
            )
        } else null
        val metadata = siteMetadataRepository.record(
            url,
            title = resolvedTitle,
            name = name,
            shortName = shortName,
            startUrl = startUrl,
            scope = scope,
            iconUrl = iconUrl,
            iconLocalPath = candidateIconPath,
            iconSource = iconSource,
            iconQuality = if (canReplaceIcon) normalizedQuality else null,
            isLocalSite = localSites.isLocalUrl(url) || url.startsWith("file:", true),
            metadataStatus = if (bitmap != null) "resolved" else "title-only"
        )
        val acceptedIcon = canReplaceIcon && candidateIconPath != null &&
            metadata.iconLocalPath == candidateIconPath
        if (acceptedIcon) {
            lastFavicon = bitmap
            tab.setFavicon(bitmap)
        }

        if (saved != null) {
            database.upsertWebsite(saved.copy(
                title = resolvedTitle.ifBlank { saved.title },
                iconPath = if (SiteIconSources.isManuallySelected(saved.iconPath)) saved.iconPath
                            else metadata.iconLocalPath ?: saved.iconPath
            ))
        }
        database.getAllShortcuts().filter { it.url == url }.forEach { shortcut ->
            val iconPath = if (acceptedIcon && !SiteIconSources.isManuallySelected(shortcut.iconPath))
                saveShortcutIcon(shortcut.shortcutId, bitmap) ?: shortcut.iconPath
                else shortcut.iconPath
            val updated = shortcut.copy(
                title = resolvedTitle.ifBlank { shortcut.title },
                iconPath = iconPath
            )
            database.upsertShortcut(updated)
            if (updated.pinConfirmed && acceptedIcon) {
                runCatching { ShortcutManagerHelper.updateShortcut(this, updated) }
            }
        }
        if (!browserVisible) refreshHome()
        onComplete?.invoke(resolvedTitle, if (acceptedIcon) bitmap else null)
    }

    private fun refreshCurrentPageIdentity(onComplete: ((String, Bitmap?) -> Unit)? = null) {
        if (!::activeWeb.isInitialized) return
        val tab = activeWeb
        val url = (tab.url ?: tabUrls[tab]).orEmpty()
        if (url.isBlank() || url == "about:blank") {
            Toast.makeText(this, "当前页面尚未加载，无法读取名称和图标。", Toast.LENGTH_SHORT).show()
            return
        }
        val fallback = SiteIdentityHelper.cleanDisplayName(lastPageTitle, url)
        val localInfo = readLocalIdentity(url, fallback)
        val localTitle = localInfo?.title?.takeIf { it.isNotBlank() } ?: fallback
        val localBitmap = decodeLocalIdentity(localInfo)
        val localIconUrls = localIdentityIconUrls(url, localInfo)
        val completionDelivered = java.util.concurrent.atomic.AtomicBoolean(false)
        val completeOnce: (String, Bitmap?) -> Unit = { title, bitmap ->
            if (completionDelivered.compareAndSet(false, true)) onComplete?.invoke(title, bitmap)
        }

        if (!tab.isChromium) {
            val web = tab.webView
            SiteIdentityHelper.requestPageMeta(web, url) { meta ->
                if (!isCurrentPage(tab, url)) return@requestPageMeta
                val title = meta.bestTitle.takeIf { it.isNotBlank() && it != "网页" } ?: localTitle
                val candidates = (localIconUrls + meta.iconUrls).distinct()
                SiteIdentityHelper.fetchBestBitmapForPage(web, candidates, url) { bitmap ->
                    if (!isCurrentPage(tab, url)) return@fetchBestBitmapForPage
                    val resolved = bitmap ?: localBitmap
                    applyRefreshedIdentity(
                        tab, url, title, resolved, completeOnce,
                        iconSource = localInfo?.iconSource ?: "webview_dom_manifest",
                        iconQuality = if (resolved != null) maxOf(localInfo?.iconQuality ?: 0, 80) else 0,
                        iconUrl = candidates.firstOrNull()
                    )
                    Toast.makeText(
                        this,
                        if (resolved != null) "已重新读取名称和图标" else "已读取名称；未找到可用图标，保留原图标",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
            return
        }

        val browser = tab.chromiumBrowser?.takeUnless { it.isClosed() }
        if (browser == null) {
            Toast.makeText(this, "当前 Chromium 页面已关闭，请重新打开后再试。", Toast.LENGTH_SHORT).show()
            return
        }
        SiteIdentityHelper.requestChromiumPageMeta(browser, url) { meta ->
            if (!isCurrentPage(tab, url) || browser.isClosed()) return@requestChromiumPageMeta
            val title = localInfo?.title?.takeIf { it.isNotBlank() }
                ?: meta?.bestTitle?.takeIf { it.isNotBlank() }
                ?: localTitle
            val candidates = (localIconUrls + meta?.iconUrls.orEmpty()).distinct().take(24)
            SiteIdentityHelper.fetchBestBitmapForChromium(browser, url, candidates) { bitmap ->
                if (!isCurrentPage(tab, url)) return@fetchBestBitmapForChromium
                val resolved = bitmap ?: localBitmap
                applyRefreshedIdentity(
                    tab, url, title, resolved, completeOnce,
                    iconSource = when {
                        localInfo != null -> localInfo.iconSource
                        !meta?.name.isNullOrBlank() || !meta?.shortName.isNullOrBlank() -> "web_manifest"
                        else -> "chromium_favicon"
                    },
                    iconQuality = if (resolved != null) maxOf(localInfo?.iconQuality ?: 0, if (!meta?.name.isNullOrBlank()) 95 else 85) else 0,
                    iconUrl = candidates.firstOrNull(),
                    name = meta?.name ?: localInfo?.name,
                    shortName = meta?.shortName ?: localInfo?.shortName,
                    startUrl = meta?.startUrl ?: localInfo?.startUrl,
                    scope = meta?.scope ?: localInfo?.scope
                )
                Toast.makeText(
                    this,
                    if (resolved != null) "已重新读取名称和图标" else "已读取名称；未找到可用图标，保留原图标",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private data class LocalMetadataResult(
        val title: String,
        val bitmap: Bitmap?,
        val svgDataUrl: String?,
        val info: LocalIdentity.Info?
    )

    private fun localMetadata(folder: File, entry: String, fallback: String): LocalMetadataResult {
        val info = runCatching {
            LocalIdentity.read(folder, entry, fallback).copy(
                rootPath = folder.absolutePath,
                entryPath = entry
            )
        }.getOrNull() ?: return LocalMetadataResult(fallback, null, null, null)
        val bitmap = decodeLocalIdentity(info)
        val svgCandidates = if (bitmap == null) info.iconCandidates else info.iconCandidates.take(1)
        val svg = svgCandidates.firstNotNullOfOrNull { icon ->
            icon.dataUri?.takeIf(SiteIdentityHelper::isSvgDataUri) ?: icon.file
                ?.takeIf { it.extension.equals("svg", true) && it.length() in 1..380_000 }
                ?.let { file ->
                    runCatching {
                        "data:image/svg+xml;base64," +
                            android.util.Base64.encodeToString(file.readBytes(), android.util.Base64.NO_WRAP)
                    }.getOrNull()
                }
        }
        return LocalMetadataResult(info.title, bitmap, svg, info)
    }

    private fun finishImport(choice: LocalSelection) {
        val site = choice.site
        val entry = choice.entry
        if (site !in pendingLocalImports) return
        val page = pages.addPage ?: run { discardImport(site); return }
        var identity = LocalMetadataResult(choice.fallback, null, null, null)
        var detectedIcon: Bitmap? = null
        // A changed entry in the same folder must also invalidate its old async results.
        fun current() = !isDestroyed && !isFinishing && pages.addPage === page &&
            page.draft.selection === choice && site in pendingLocalImports

        page.prepareLocal(choice) { title, category, chosen ->
            if (current()) saveImportedWebsite(site, entry, category, identity, chosen ?: detectedIcon,
                chosen != null, title.take(160).ifBlank { identity.title })
        }
        importWorker.execute {
            val detected = runCatching { localMetadata(site.folder, entry, choice.fallback) }.getOrNull() ?: return@execute
            runOnUiThread {
                if (!current()) return@runOnUiThread
                identity = detected
                detectedIcon = detected.bitmap
                page.suggestLocal(identity.title, detectedIcon)
                val complete: (Bitmap?) -> Unit = { rendered ->
                    runOnUiThread {
                        if (current() && rendered != null) {
                            detectedIcon = rendered
                            page.suggestLocal(identity.title, rendered)
                        }
                    }
                }
                val svg = detected.svgDataUrl
                val remote = detected.info?.iconCandidates?.firstOrNull()?.remoteUrl
                if (svg != null) SiteIdentityHelper.rasterizeInlineSvg(this, svg, complete)
                else if (remote != null) SiteIdentityHelper.fetchBestBitmapAsync(listOf(remote), referer = site.url(entry), onResult = complete)
            }
        }
    }

    private fun saveImportedWebsite(
        site: LocalSites.Imported,
        entry: String,
        category: String,
        identity: LocalMetadataResult,
        bitmap: Bitmap?,
        customIcon: Boolean,
        title: String
    ) {
        if (isDestroyed || isFinishing || site !in pendingLocalImports) return
        val icon = saveWebsiteIcon((if (customIcon) "custom_" else "local_") + site.folder.name, bitmap)
        if (customIcon && icon == null) {
            Toast.makeText(this, "无法保存所选图标，请重新选择", Toast.LENGTH_LONG).show()
            return
        }
        val url = site.url(entry)
        val saved = runCatching {
            val selected = database.ensureCategory(category)
            check(database.upsertWebsite(SavedWebsite(title = title, url = url, iconPath = icon,
                category = selected, createdAt = System.currentTimeMillis())) >= 0)
            selected
        }
        saved.onSuccess { selected ->
            pendingLocalImports.remove(site)
            localIndex.edit().putString(url, title).apply()
            val info = identity.info
            val firstIcon = info?.iconCandidates?.firstOrNull()
            val iconReference = firstIcon?.dataUri ?: firstIcon?.remoteUrl
                ?: firstIcon?.file?.let { runCatching { it.relativeTo(site.folder).invariantSeparatorsPath }.getOrNull() }
            runCatching {
                siteMetadataRepository.record(
                    url,
                    canonicalUrl = url,
                    startUrl = info?.startUrl,
                    scope = info?.scope,
                    title = title,
                    name = info?.name,
                    shortName = info?.shortName,
                    iconUrl = iconReference,
                    iconLocalPath = icon,
                    iconSource = if (customIcon) "custom" else info?.iconSource ?: "local_html",
                    iconQuality = if (icon != null) info?.iconQuality else null,
                    isLocalSite = true,
                    localRoot = site.folder.relativeTo(filesDir).invariantSeparatorsPath,
                    localEntry = entry,
                    metadataStatus = if (icon != null) "resolved" else "title-only"
                )
            }
            currentCategory = selected
            showHome()
        }.onFailure {
            if (icon != null) resolveStoredIcon(icon).delete()
            Toast.makeText(this, "无法保存网页，请重试。", Toast.LENGTH_LONG).show()
        }
    }

    private var exportId: String? = null
    private val exportLocal = registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { dest ->
        val id = exportId
        exportId = null
        if (id != null && dest != null) {
            importWorker.execute {
                val result = runCatching {
                    val out = contentResolver.openOutputStream(dest, "wt") ?: error("无法写入目标文件")
                    out.use { localSites.exportFolder(id, it) }
                }
                if (result.isFailure) {
                    runCatching { android.provider.DocumentsContract.deleteDocument(contentResolver, dest) }
                }
                runOnUiThread {
                    if (!isDestroyed) Toast.makeText(this, result.fold({ "网页文件已导出" },
                        { "导出未完成：" + it.localizedMessage }), Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun localMenu() {
        val urls = localIndex.all.keys.sortedBy { localIndex.getString(it, "") }
        val labels = listOf("导入本地网页") + urls.map { localIndex.getString(it, "本地网页").orEmpty() }
        MalDialog(this).setTitle("本地网页").setItems(labels.toTypedArray()) { _, i ->
            if (i == 0) pages.addPage?.showSources()
            else {
                val url = urls[i - 1]
                val title = localIndex.getString(url, "本地网页").orEmpty()
                MalDialog(this).setTitle(title).setItems(arrayOf("打开", "添加到首页", "删除本地网页", "导出网页源文件 ZIP")) { _, action ->
                    when (action) {
                        0 -> newTab(url)
                        1 -> pickCategory { category ->
                            val old = database.getWebsiteByUrl(url)
                            if (old != null) database.updateWebsiteCategory(old.id, category)
                            else database.upsertWebsite(SavedWebsite(title = title, url = url, iconPath = null, category = category, createdAt = System.currentTimeMillis()))
                            currentCategory = category
                            showHome()
                            if (old?.iconPath.isNullOrBlank()) resolveSavedIdentity(url)
                        }
                        3 -> {
                            exportId = Uri.parse(url).host?.substringBefore('.')?.removeSuffix("-mal")
                            exportLocal.launch(title.take(64).replace('/', '_') + ".zip")
                        }
                        2 -> {
                            val records = database.getWebsites().filter { siteKey(it.url) == siteKey(url) }.toMutableList()
                            val registered = localIndex.all.keys.filter { siteKey(it) == siteKey(url) }
                            registered.filter { entry -> records.none { it.url == entry } }.forEach { entry ->
                                records.add(SavedWebsite(id = -1, title = localIndex.getString(entry, title) ?: title, url = entry,
                                    iconPath = null, category = "未分类", createdAt = 0))
                            }
                            confirmSiteRemoval(records)
                        }
                    }
                }.show()
            }
        }.show()
    }

    private val probes = mutableSetOf<WebView>()
    private val savedIdentityRequests = mutableSetOf<String>()

    private fun resolveSavedIdentity(url: String) {
        val original = database.getWebsiteByUrl(url) ?: return
        val cached = siteMetadataRepository.get(url)
        val fallback = SiteIdentityHelper.cleanDisplayName(null, url)
        val host = Uri.parse(url).host
        val autoTitle = original.title == fallback || original.title == host || original.title == url ||
            original.title == cached?.title
        val rememberedIcon = cached?.iconLocalPath?.takeIf { resolveStoredIcon(it).isFile }
        val cachedTitle = cached?.title?.takeIf(String::isNotBlank)
        if (rememberedIcon != null && cachedTitle != null) {
            val updated = original.copy(
                title = if (autoTitle) cachedTitle else original.title,
                iconPath = if (SiteIconSources.isManuallySelected(original.iconPath)) original.iconPath else rememberedIcon
            )
            if (updated != original) {
                database.upsertWebsite(updated)
                if (!browserVisible) refreshHome()
            }
            return
        }

        if (!savedIdentityRequests.add(url)) return
        detectWebsitePreview(url) { result ->
            if (result.completed) {
                savedIdentityRequests.remove(url)
                val site = database.getWebsiteByUrl(url)
                if (site != null && site.id == original.id) {
                    val title = if (autoTitle && site.title == original.title) result.title ?: site.title else site.title
                    val icon = if (SiteIconSources.isManuallySelected(site.iconPath)) null else
                        result.icon?.let { saveWebsiteIcon("site_" + site.id, it) }
                    if (title != site.title || icon != null) {
                        database.upsertWebsite(site.copy(title = title, iconPath = icon ?: site.iconPath))
                        siteMetadataRepository.record(url, canonicalUrl = result.finalUrl, title = result.title,
                            iconLocalPath = icon, iconSource = if (icon != null) "add_page" else null,
                            iconQuality = if (icon != null) 85 else null)
                        if (!browserVisible) refreshHome()
                    }
                }
            }
        }
    }

    private fun detectWebsitePreview(url: String, onResult: (WebsitePreview) -> Unit): () -> Unit {
        val probe = runCatching { WebView(this) }.getOrElse {
            onResult(WebsitePreview(url, null, null, completed = true))
            return {}
        }
        probes.add(probe)
        val root = binding.root
        var title: String? = null
        var icon: Bitmap? = null
        var finalUrl = url
        var metadataSequence = 0
        var requestedUrl: String? = null
        var settled = false
        fun live() = !isDestroyed && !isFinishing && probe in probes
        fun report(completed: Boolean) {
            if (!isDestroyed && !isFinishing) {
                onResult(WebsitePreview(url, title, icon, completed, finalUrl))
            }
        }
        fun closeProbe(rendererGone: Boolean) {
            if (probes.remove(probe)) {
                if (!rendererGone) runCatching { probe.stopLoading() }
                runCatching { probe.destroy() }
            }
        }
        val finish = Runnable {
            if (live() && !settled) {
                settled = true
                closeProbe(rendererGone = false)
                report(completed = true)
            }
        }
        val timeout = Runnable { finish.run() }
        fun scheduleFinish(delay: Long) {
            root.removeCallbacks(finish)
            root.postDelayed(finish, delay)
        }
        fun updateTitle(candidate: String?) {
            title = candidate?.trim()?.take(160)?.takeIf { value ->
                value.isNotBlank() && value != android.net.Uri.parse(finalUrl).host &&
                    value != finalUrl && value != SiteIdentityHelper.cleanDisplayName(null, finalUrl)
            } ?: title
        }
        fun readDocument(view: WebView, address: String) {
            if (!live() || view.url != address || requestedUrl == address || !UrlTools.isHttpOrHttps(address)) return
            requestedUrl = address
            finalUrl = address
            SiteIdentityHelper.requestPageMeta(view, address) { meta ->
                if (live() && view.url == address) {
                    updateTitle(meta.bestTitle)
                    report(completed = false)
                    val sequence = ++metadataSequence
                    SiteIdentityHelper.fetchBestBitmapForPage(view, meta.iconUrls, address) { bitmap ->
                        if (live() && view.url == address && sequence == metadataSequence) {
                            if (bitmap != null) icon = bitmap
                            report(completed = false)
                            scheduleFinish(if (icon != null) 800L else 1_200L)
                        }
                    }
                }
            }
        }
        val started = runCatching {
            probe.settings.apply {
                allowFileAccess = false
                allowContentAccess = false
                javaScriptEnabled = true
                domStorageEnabled = true
            }
            probe.webChromeClient = object : WebChromeClient() {
                override fun onReceivedTitle(view: WebView, value: String?) {
                    if (!live()) return
                    finalUrl = view.url ?: finalUrl
                    updateTitle(value)
                    report(completed = false)
                }

                override fun onReceivedIcon(view: WebView, value: Bitmap?) {
                    if (!live() || value == null) return
                    if (icon == null) icon = value
                    report(completed = false)
                }
            }
            probe.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                    !UrlTools.isHttpOrHttps(request.url.toString())

                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest) =
                    localSites.response(request) ?: super.shouldInterceptRequest(view, request)

                override fun onPageCommitVisible(view: WebView, address: String) = readDocument(view, address)

                override fun onPageFinished(view: WebView, address: String) = readDocument(view, address)

                override fun onReceivedError(
                    view: WebView, request: WebResourceRequest, error: android.webkit.WebResourceError
                ) {
                    if (request.isForMainFrame) scheduleFinish(0L)
                }

                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                    root.removeCallbacks(finish)
                    root.removeCallbacks(timeout)
                    CrashDiagnostics.event(this@MainActivity, "网页预览渲染进程停止")
                    closeProbe(rendererGone = true)
                    settled = true
                    root.post { report(completed = true) }
                    return true
                }
            }
            probe.loadUrl(url)
        }.isSuccess
        if (started) root.postDelayed(timeout, 9_000L) else scheduleFinish(0L)
        return {
            settled = true
            root.removeCallbacks(finish)
            root.removeCallbacks(timeout)
            closeProbe(rendererGone = false)
        }
    }

    private fun notificationSettings() {
        if (!BrowserPrefs.webNotifications(this)) {
            startActivity(Intent(this, SettingsActivity::class.java))
        } else if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(this,
                Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
                shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            startActivity(Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, packageName))
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val DISCORD_PACKAGE = "com.discord"
        private const val AUTHORIZATION_WINDOW_MS = 10 * 60 * 1000L
        private const val DISPLAY_FULLSCREEN = "fullscreen"
        private const val EXTRA_RENDERER_RECOVERY_URL = "renderer_recovery_url"
        private const val STATE_CURRENT_URL = "state_current_url"
    }
}

/** Retain just the draft across rotation, without parceling icons or an entire file list. */
internal class AddPageRetention : androidx.lifecycle.ViewModel() {
    var draft: AddDraft? = null

    fun take(): AddDraft? = draft.also { draft = null }

    override fun onCleared() {
        val folder = draft?.selection?.site?.folder ?: return
        Thread { folder.deleteRecursively() }.start()
    }
}
