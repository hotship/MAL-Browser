package com.shixu.minibrowser.engine

import android.view.View
import android.webkit.ValueCallback

/** Shared browser surface used to migrate MAL's WebView features incrementally. */
interface BrowserEngine {
    val view: View
    val url: String?
    val title: String?
    val progress: Int
    val canGoBack: Boolean
    val canGoForward: Boolean

    fun loadUrl(url: String)
    fun goBack()
    fun goForward()
    fun reload()
    fun stopLoading()
    fun evaluateJavaScript(script: String, callback: ValueCallback<String>? = null)
    fun onPause()
    fun onResume()
    fun close()
    fun setListener(listener: Listener?)

    interface Listener {
        fun onUrlChanged(url: String) {}
        fun onTitleChanged(title: String?) {}
        fun onLoadingStateChanged(loading: Boolean, canGoBack: Boolean, canGoForward: Boolean) {}
        fun onProgressChanged(progress: Int) {}
    }
}
