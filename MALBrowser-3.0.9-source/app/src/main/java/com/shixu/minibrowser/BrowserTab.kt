package com.shixu.minibrowser

import android.content.Context
import android.graphics.Bitmap
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.ValueCallback

/**
 * Stable MAL tab container. The UI owns this view while the rendering backend is migrated.
 * The legacy WebView implementation is retained here as a compatibility baseline.
 */
internal class BrowserTab(
    context: Context,
    val webView: WebView
) : android.widget.FrameLayout(context) {

    init {
        addView(webView, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        isFocusable = true
        isFocusableInTouchMode = true
    }

    val url: String? get() = webView.url
    val title: String? get() = webView.title
    val favicon: Bitmap? get() = webView.favicon
    val progress: Int get() = webView.progress
    val settings: WebSettings get() = webView.settings

    fun loadUrl(url: String) = webView.loadUrl(url)
    fun goBack() = webView.goBack()
    fun goForward() = webView.goForward()
    fun reload() = webView.reload()
    fun stopLoading() = webView.stopLoading()
    fun canGoBack() = webView.canGoBack()
    fun canGoForward() = webView.canGoForward()
    fun evaluateJavascript(script: String, callback: ValueCallback<String>?) =
        webView.evaluateJavascript(script, callback)
    fun onPause() = webView.onPause()
    fun onResume() = webView.onResume()
    fun destroy() {
        webView.stopLoading()
        webView.webChromeClient = null
        webView.webViewClient = WebViewClient()
        webView.destroy()
    }
    fun setOnPageScrollChangeListener(listener: () -> Unit) {
        webView.setOnScrollChangeListener { _, _, _, _, _ -> listener() }
    }
    fun requestPageFocus() = webView.requestFocus()
    fun createPageInputConnection(outAttrs: EditorInfo): InputConnection? = webView.onCreateInputConnection(outAttrs)
}
