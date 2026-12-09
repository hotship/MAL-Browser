package com.shixu.minibrowser.engine

import android.app.Activity
import android.view.View
import android.view.ViewGroup
import android.webkit.ValueCallback
import com.cefrium.CefriumBrowser
import com.cefrium.CefriumChromeClient
import com.cefrium.CefriumNavigationClient

/** Surface-mode Cefrium adapter. Preview instances use an isolated incognito profile. */
class CefriumBrowserEngine private constructor(
    private val browser: CefriumBrowser
) : BrowserEngine {
    constructor(activity: Activity, incognito: Boolean = true) : this(
        CefriumBrowser.createWithSurface(activity, incognito)
    )

    constructor(activity: Activity, profile: com.cefrium.CefriumProfile) : this(
        CefriumBrowser.createWithSurface(activity, profile)
    )

    companion object {
        /** The persistent profile used by the full MAL browser, not by the isolated preview. */
        fun persistent(activity: Activity): CefriumBrowserEngine =
            CefriumBrowserEngine(activity, CefriumRuntime.persistentProfile())
    }

    private var listener: BrowserEngine.Listener? = null

    override val view: View get() = browser.getSurfaceContainer()
    override val url: String? get() = if (browser.isClosed()) null else browser.getUrl()
    override val title: String? get() = if (browser.isClosed()) null else browser.getTitle()
    override val progress: Int get() = if (browser.isClosed()) 0 else browser.getProgress()
    override val canGoBack: Boolean get() = !browser.isClosed() && browser.canGoBack()
    override val canGoForward: Boolean get() = !browser.isClosed() && browser.canGoForward()

    init {
        browser.setMediaPlaybackRequiresUserGesture(true)
        browser.setNavigationClient(object : CefriumNavigationClient {
            override fun onUrlChanged(browser: CefriumBrowser, url: String) {
                listener?.onUrlChanged(url)
            }

            override fun onLoadingStateChanged(
                browser: CefriumBrowser,
                loading: Boolean,
                canGoBack: Boolean,
                canGoForward: Boolean
            ) {
                listener?.onLoadingStateChanged(loading, canGoBack, canGoForward)
            }

            override fun onProgressChanged(browser: CefriumBrowser, percent: Int) {
                listener?.onProgressChanged(percent.coerceIn(0, 100))
            }
        })
        browser.setChromeClient(object : CefriumChromeClient {
            override fun onTitleChanged(browser: CefriumBrowser, title: String) {
                listener?.onTitleChanged(title)
            }
        })
    }

    override fun setListener(listener: BrowserEngine.Listener?) {
        this.listener = listener
    }

    override fun loadUrl(url: String) {
        if (!browser.isClosed()) browser.loadUrl(url)
    }

    override fun goBack() {
        if (canGoBack) browser.goBack()
    }

    override fun goForward() {
        if (canGoForward) browser.goForward()
    }

    override fun reload() {
        if (!browser.isClosed()) browser.reload()
    }

    override fun stopLoading() {
        if (!browser.isClosed()) browser.stopLoading()
    }

    override fun evaluateJavaScript(script: String, callback: ValueCallback<String>?) {
        if (!browser.isClosed()) browser.evaluateJavaScript(script, callback)
    }

    override fun onPause() {
        if (!browser.isClosed()) browser.onPause()
    }

    override fun onResume() {
        if (!browser.isClosed()) browser.onResume()
    }

    override fun close() {
        listener = null
        if (!browser.isClosed()) {
            (browser.getSurfaceContainer().parent as? ViewGroup)?.removeView(browser.getSurfaceContainer())
            browser.close()
        }
    }
}
