package com.shixu.minibrowser

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.ValueCallback
import com.cefrium.CefriumBrowser
import com.shixu.minibrowser.engine.CefriumRuntime
import com.shixu.minibrowser.web.WebViewCompatibility

/**
 * Stable MAL tab container. The UI owns this view while the rendering backend can be
 * replaced independently. Both backends stay available so the old WebView profile can
 * remain intact as a rollback path while Chromium migration is verified.
 */
internal class BrowserTab private constructor(
    context: Context,
    private val legacy: WebView?,
    val chromiumBrowser: CefriumBrowser?
) : android.widget.FrameLayout(context) {

    constructor(context: Context, webView: WebView) : this(context, webView, null)
    constructor(activity: Activity, browser: CefriumBrowser) : this(activity, null, browser)

    companion object {
        fun chromium(activity: Activity): BrowserTab {
            val profile = CefriumRuntime.persistentProfile()
            return BrowserTab(activity, null, CefriumBrowser.createWithSurface(activity, profile))
        }
    }

    val isChromium: Boolean get() = chromiumBrowser != null
    val webView: WebView
        get() = checkNotNull(legacy) { "This tab uses the Chromium engine, not Android WebView." }

    private val appContext = context.applicationContext
    private var chromiumFavicon: Bitmap? = null
    private var pageScrollListener: (() -> Unit)? = null
    private var pageStatus: View? = null
    private var loadingUrl: String? = null
    private var failedUrl: String? = null
    private var rendererUnresponsive = false
    var onReturnHome: (() -> Unit)? = null
    val hasPageError: Boolean get() = failedUrl != null

    private val loadTimeout = Runnable {
        val target = loadingUrl ?: return@Runnable
        showPageError(target, "网站没有及时返回页面。")
        runCatching { stopLoading() }
    }

    init {
        val content = legacy ?: chromiumBrowser!!.getSurfaceContainer()
        addView(content, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        isFocusable = true
        isFocusableInTouchMode = true
    }

    val url: String?
        get() = legacy?.url ?: chromiumBrowser?.let { if (it.isClosed()) null else it.getUrl() }
    val title: String?
        get() = legacy?.title ?: chromiumBrowser?.let { if (it.isClosed()) null else it.getTitle() }
    val favicon: Bitmap?
        get() = legacy?.favicon ?: chromiumFavicon
    val progress: Int
        get() = legacy?.progress ?: chromiumBrowser?.let { if (it.isClosed()) 0 else it.getProgress() } ?: 0
    val settings: WebSettings
        get() = webView.settings

    private val contextAnchor = android.graphics.Rect()
    fun copyContextAnchor(out: android.graphics.Rect) = out.set(contextAnchor)

    private var lastTouchAt = 0L
    private val toolbarTap = TwoFingerTap(android.view.ViewConfiguration.get(context).scaledTouchSlop.toFloat())
    var onToolbarTap: (() -> Unit)? = null
        set(value) {
            if (value == null) toolbarTap.cancel()
            field = value
        }

    private fun isToolbarTap(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> toolbarTap.start(event.eventTime, event.getPointerId(0), event.x, event.y)
            MotionEvent.ACTION_POINTER_DOWN -> {
                val i = event.actionIndex
                toolbarTap.add(event.eventTime, event.getPointerId(i), event.getX(i), event.getY(i))
            }
            MotionEvent.ACTION_CANCEL -> toolbarTap.cancel()
        }
        for (i in 0 until event.pointerCount) {
            toolbarTap.track(event.getPointerId(i), event.getX(i), event.getY(i))
        }
        return event.actionMasked == MotionEvent.ACTION_UP && toolbarTap.finish(event.eventTime)
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            val x = event.x.toInt()
            val y = event.y.toInt()
            contextAnchor.set(x, y, x + 1, y + 1)
        }
        val toggle = onToolbarTap
        if (toggle != null && isToolbarTap(event)) {
            // The page has seen the pointer stream. End it without clicking a link underneath.
            val cancel = MotionEvent.obtain(event)
            cancel.action = MotionEvent.ACTION_CANCEL
            try { super.dispatchTouchEvent(cancel) } finally { cancel.recycle() }
            toggle()
            return true
        }
        if (event.actionMasked == MotionEvent.ACTION_UP) lastTouchAt = android.os.SystemClock.elapsedRealtime()
        return super.dispatchTouchEvent(event)
    }

    fun wasRecentlyTouched(windowMs: Long): Boolean =
        lastTouchAt != 0L && android.os.SystemClock.elapsedRealtime() - lastTouchAt <= windowMs

    fun setFavicon(bitmap: Bitmap?) {
        chromiumFavicon = bitmap
    }

    fun loadUrl(url: String) {
        if (!url.equals("about:blank", true)) pageLoading(url)
        runCatching {
            val localSites = LocalSites(appContext)
            if (localSites.isLocalUrl(url) && !localSites.hasEntry(url)) {
                showPageError(url, "本地网页入口文件不存在。")
                return
            }
            if (legacy != null) {
                legacy.loadUrl(url)
            } else {
                val browser = chromiumBrowser?.takeUnless { it.isClosed() }
                    ?: error("浏览器已关闭")
                if (!localSites.registerCefrium(browser.profile, url)) {
                    showPageError(url, "本地网页文件不存在或无法打开。")
                    return
                }
                browser.loadUrl(url)
            }
        }.onFailure {
            showPageError(url, "启动网页失败。")
            android.util.Log.w("MALNavigation", "Could not start main-frame navigation", it)
        }
    }

    fun pageLoading(url: String) {
        if (url.isBlank() || url == "about:blank" || loadingUrl == url) return
        removeCallbacks(loadTimeout)
        val firstPage = this.url.isNullOrBlank() || pageStatus != null || title.isNullOrBlank()
        loadingUrl = url
        failedUrl = null
        rendererUnresponsive = false
        if (firstPage) showPageStatus("正在打开网页…", null, null)
        else clearPageStatus()
        postDelayed(loadTimeout, 30_000)
    }

    var pageZoom = BrowserPrefs.defaultPageZoom(context)
        private set

    fun setZoomPercent(percent: Int) {
        pageZoom = percent
        applyReadingStyle()
    }

    private fun applyReadingStyle() {
        val scale = if (pageZoom == 100) "" else "html { zoom: ${pageZoom}% !important; }"
        evaluateJavascript("""
            (() => {
                const root = document.head || document.documentElement;
                if (!root) return;
                let style = document.querySelector('style[data-mal-reading]');
                if (!style) {
                    style = document.createElement('style');
                    style.dataset.malReading = '';
                    root.appendChild(style);
                }
                style.textContent = '$scale' +
                    ':is(body,main,article,section,div,p,span,li,td,pre,code,blockquote,h1,h2,h3,h4,h5,h6):not([role="button"]):not([draggable="true"]) { -webkit-user-select:text !important; user-select:text !important; }';
            })()
        """.trimIndent(), null)
    }

    fun pageAvailable() {
        if (failedUrl != null || rendererUnresponsive) return
        applyReadingStyle()
        loadingUrl = null
        removeCallbacks(loadTimeout)
        clearPageStatus()
    }

    fun showPageError(url: String, message: String, showServerPage: Boolean = false) {
        removeCallbacks(loadTimeout)
        loadingUrl = null
        rendererUnresponsive = false
        failedUrl = url
        showPageStatus("无法打开网页", message, { loadUrl(url) },
            if (showServerPage) {
                { failedUrl = null; clearPageStatus() }
            } else null)
    }

    fun rendererUnresponsive() {
        if (hasPageError || rendererUnresponsive) return
        rendererUnresponsive = true
        removeCallbacks(loadTimeout)
        val target = loadingUrl ?: url.orEmpty()
        showPageStatus("网页暂未响应", "网页仍在运行，你可以等待恢复或重新打开。", {
            if (target.isNotBlank()) {
                loadingUrl = null
                loadUrl(target)
            }
        })
    }

    fun rendererResponsive() {
        if (!rendererUnresponsive) return
        rendererUnresponsive = false
        if (loadingUrl != null) postDelayed(loadTimeout, 30_000)
        clearPageStatus()
    }

    private fun showPageStatus(
        title: String,
        message: String?,
        retry: (() -> Unit)?,
        showServerPage: (() -> Unit)? = null
    ) {
        clearPageStatus()
        val ui = MalUi(context)
        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(ui.dp(28), ui.dp(24), ui.dp(28), ui.dp(24))
            setBackgroundColor(androidx.core.content.ContextCompat.getColor(context, R.color.surface))
            isClickable = true
            addView(ui.label(title, 19, true).apply { gravity = Gravity.CENTER })
            if (message != null) addView(ui.label(message, 14).apply {
                gravity = Gravity.CENTER
                setPadding(0, ui.dp(8), 0, ui.dp(16))
            })
            if (retry != null) addView(ui.action("重新打开").apply { setOnClickListener { retry() } })
            if (showServerPage != null) addView(ui.action("查看网站返回的内容").apply {
                setOnClickListener { showServerPage() }
            })
            addView(ui.action("返回首页").apply { setOnClickListener { onReturnHome?.invoke() } })
        }
        pageStatus = panel
        addView(panel, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    private fun clearPageStatus() {
        pageStatus?.let(::removeView)
        pageStatus = null
    }

    fun goBack() {
        if (canGoBack()) legacy?.goBack() ?: chromiumBrowser?.goBack()
    }
    fun goForward() {
        if (canGoForward()) legacy?.goForward() ?: chromiumBrowser?.goForward()
    }
    fun reload() {
        failedUrl?.takeIf(String::isNotBlank)?.let { loadUrl(it); return }
        if (legacy != null) legacy.reload() else chromiumBrowser?.takeUnless { it.isClosed() }?.reload()
    }
    fun stopLoading() {
        legacy?.stopLoading() ?: chromiumBrowser?.takeUnless { it.isClosed() }?.stopLoading()
    }
    fun canGoBack(): Boolean =
        legacy?.canGoBack() ?: chromiumBrowser?.let { !it.isClosed() && it.canGoBack() } ?: false
    fun canGoForward(): Boolean =
        legacy?.canGoForward() ?: chromiumBrowser?.let { !it.isClosed() && it.canGoForward() } ?: false

    fun evaluateJavascript(script: String, callback: ValueCallback<String>?) {
        if (legacy != null) legacy.evaluateJavascript(script, callback)
        else chromiumBrowser?.takeUnless { it.isClosed() }?.evaluateJavaScript(script, callback)
    }

    fun onPause() {
        if (legacy != null) legacy.onPause()
        else chromiumBrowser?.takeUnless { it.isClosed() }?.onPause()
    }

    fun onResume() {
        if (legacy != null) legacy.onResume()
        else chromiumBrowser?.takeUnless { it.isClosed() }?.onResume()
    }

    fun setUserAgentOverride(userAgent: String?) {
        if (legacy != null) {
            legacy.settings.userAgentString = userAgent ?: WebViewCompatibility.buildBrowserLikeUserAgent(appContext)
        } else {
            // A null override restores Cefrium's own Chromium UA instead of advertising
            // the Android System WebView version to websites.
            chromiumBrowser?.takeUnless { it.isClosed() }?.setUserAgentOverride(userAgent)
        }
    }

    fun setPageVisible(visible: Boolean) {
        chromiumBrowser?.takeUnless { it.isClosed() }?.setPageVisible(visible)
        this.visibility = if (visible) android.view.View.VISIBLE else android.view.View.GONE
    }

    override fun setBackgroundColor(color: Int) {
        super.setBackgroundColor(color)
        if (legacy != null) legacy.setBackgroundColor(color)
        else chromiumBrowser?.takeUnless { it.isClosed() }?.setBackgroundColor(color)
    }

    fun captureBitmap(callback: (Bitmap?) -> Unit) {
        val webView = legacy
        if (webView != null) {
            if (webView.width <= 0 || webView.height <= 0) {
                callback(null)
                return
            }
            val bitmap = runCatching {
                Bitmap.createBitmap(webView.width, webView.height, Bitmap.Config.ARGB_8888).also {
                    webView.draw(android.graphics.Canvas(it))
                }
            }.getOrNull()
            callback(bitmap)
        } else {
            val browser = chromiumBrowser?.takeUnless { it.isClosed() }
            if (browser == null) callback(null)
            else browser.captureBitmap(CefriumBrowser.BitmapCallback { bitmap -> callback(bitmap) })
        }
    }

    fun setOnPageScrollChangeListener(listener: () -> Unit) {
        pageScrollListener = listener
        legacy?.setOnScrollChangeListener { _, _, _, _, _ -> listener() }
    }

    /** Called by the Cefrium query bridge when the document scrolls. */
    fun dispatchPageScrollChanged() {
        pageScrollListener?.invoke()
    }

    fun requestPageFocus() {
        if (legacy != null) legacy.requestFocus() else chromiumBrowser?.setFocus(true)
    }

    fun createPageInputConnection(outAttrs: EditorInfo): InputConnection? =
        legacy?.onCreateInputConnection(outAttrs)
            ?: chromiumBrowser?.getSurfaceContainer()?.onCreateInputConnection(outAttrs)

    fun removeJavascriptInterface(name: String) {
        legacy?.removeJavascriptInterface(name)
    }

    fun destroy(rendererGone: Boolean = false, browserAlreadyClosing: Boolean = false) {
        removeCallbacks(loadTimeout)
        clearPageStatus()
        onReturnHome = null
        onToolbarTap = null
        if (legacy != null) {
            if (!rendererGone) {
                legacy.stopLoading()
                legacy.webChromeClient = null
                legacy.webViewClient = WebViewClient()
            }
            legacy.destroy()
        } else {
            val browser = chromiumBrowser ?: return
            if (!browserAlreadyClosing && !browser.isClosed()) {
                (browser.getSurfaceContainer().parent as? ViewGroup)?.removeView(browser.getSurfaceContainer())
                browser.close()
            }
        }
        chromiumFavicon = null
        pageScrollListener = null
    }
}
