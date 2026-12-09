package com.shixu.minibrowser

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.view.ViewGroup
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
            LocalSites(activity).registerAllCefrium(profile)
            return BrowserTab(activity, null, CefriumBrowser.createWithSurface(activity, profile))
        }
    }

    val isChromium: Boolean get() = chromiumBrowser != null
    val webView: WebView
        get() = checkNotNull(legacy) { "This tab uses the Chromium engine, not Android WebView." }

    private val appContext = context.applicationContext
    private var chromiumFavicon: Bitmap? = null
    private var pageScrollListener: (() -> Unit)? = null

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

    fun setFavicon(bitmap: Bitmap?) {
        chromiumFavicon = bitmap
    }

    fun loadUrl(url: String) {
        if (legacy != null) {
            legacy.loadUrl(url)
            return
        }
        val browser = chromiumBrowser?.takeUnless { it.isClosed() } ?: return
        if (!LocalSites(appContext).registerCefrium(browser.profile, url)) {
            android.widget.Toast.makeText(appContext, "本地网页文件不存在或无法注册，已阻止打开。", android.widget.Toast.LENGTH_LONG).show()
            return
        }
        browser.loadUrl(url)
    }
    fun goBack() {
        if (canGoBack()) legacy?.goBack() ?: chromiumBrowser?.goBack()
    }
    fun goForward() {
        if (canGoForward()) legacy?.goForward() ?: chromiumBrowser?.goForward()
    }
    fun reload() {
        legacy?.reload() ?: chromiumBrowser?.takeUnless { it.isClosed() }?.reload()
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

    fun destroy() {
        if (legacy != null) {
            legacy.stopLoading()
            legacy.webChromeClient = null
            legacy.webViewClient = WebViewClient()
            legacy.destroy()
        } else {
            val browser = chromiumBrowser ?: return
            if (!browser.isClosed()) {
                (browser.getSurfaceContainer().parent as? ViewGroup)?.removeView(browser.getSurfaceContainer())
                browser.close()
            }
        }
        chromiumFavicon = null
        pageScrollListener = null
    }
}
