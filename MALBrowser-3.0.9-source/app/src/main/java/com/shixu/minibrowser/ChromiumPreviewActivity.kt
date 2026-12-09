package com.shixu.minibrowser

import android.os.Bundle
import android.view.Gravity
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import com.shixu.minibrowser.engine.BrowserEngine
import com.shixu.minibrowser.engine.CefriumBrowserEngine

/** Development-only Chromium proof screen; it does not replace MAL's production WebView. */
class ChromiumPreviewActivity : AppCompatActivity() {
    private lateinit var address: EditText
    private lateinit var status: TextView
    private lateinit var progress: ProgressBar
    private lateinit var pageHost: FrameLayout
    private lateinit var backButton: Button
    private lateinit var forwardButton: Button
    private var engine: BrowserEngine? = null

    private val defaultUrl = "https://cefrium.com/modern-web/"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!browserDataAvailable()) {
            finish()
            return
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(8))
        }
        val heading = TextView(this).apply {
            text = "Chromium 内核预览"
            textSize = 20f
            setTextColor(0xFF202124.toInt())
        }
        val note = TextView(this).apply {
            text = "独立无痕测试，不读取或覆盖原 WebView 的 Cookie、登录态和网站存储。正式浏览器暂未切换。"
            textSize = 12f
            setTextColor(0xFF666666.toInt())
            setPadding(0, dp(4), 0, dp(8))
        }
        val nav = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        backButton = Button(this).apply {
            text = "后退"
            setOnClickListener { engine?.goBack() }
        }
        forwardButton = Button(this).apply {
            text = "前进"
            setOnClickListener { engine?.goForward() }
        }
        val reload = Button(this).apply {
            text = "刷新"
            setOnClickListener { engine?.reload() }
        }
        val close = Button(this).apply {
            text = "返回"
            setOnClickListener { finish() }
        }
        nav.addView(backButton)
        nav.addView(forwardButton)
        nav.addView(reload)
        nav.addView(close)

        val addressRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        address = EditText(this).apply {
            setSingleLine(true)
            textSize = 14f
            hint = "输入完整网址"
            imeOptions = EditorInfo.IME_ACTION_GO
            setText(defaultUrl)
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_GO) {
                    navigateFromAddress()
                    true
                } else false
            }
        }
        val go = Button(this).apply {
            text = "前往"
            setOnClickListener { navigateFromAddress() }
        }
        addressRow.addView(address, LinearLayout.LayoutParams(0, dp(52), 1f))
        addressRow.addView(go)

        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
        }
        status = TextView(this).apply {
            text = "Cefrium 0.23.0 · Chromium 158.0.8127.18 · ARM64 · 无痕"
            textSize = 12f
            setTextColor(0xFF555555.toInt())
            setPadding(0, dp(4), 0, dp(6))
        }
        pageHost = FrameLayout(this)

        root.addView(heading)
        root.addView(note)
        root.addView(nav)
        root.addView(addressRow)
        root.addView(progress, LinearLayout.LayoutParams(-1, dp(3)))
        root.addView(status)
        root.addView(pageHost, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)

        val next = CefriumBrowserEngine(this, incognito = true)
        engine = next
        pageHost.addView(next.view, FrameLayout.LayoutParams(-1, -1))
        next.setListener(object : BrowserEngine.Listener {
            override fun onUrlChanged(url: String) {
                if (!address.hasFocus()) address.setText(url)
                updateNavigationButtons()
            }

            override fun onTitleChanged(title: String?) {
                if (!title.isNullOrBlank()) status.text = title
            }

            override fun onLoadingStateChanged(loading: Boolean, canGoBack: Boolean, canGoForward: Boolean) {
                progress.visibility = if (loading) android.view.View.VISIBLE else android.view.View.GONE
                backButton.isEnabled = canGoBack
                forwardButton.isEnabled = canGoForward
            }

            override fun onProgressChanged(progressValue: Int) {
                progress.progress = progressValue.coerceIn(0, 100)
            }
        })
        next.loadUrl(defaultUrl)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (engine?.canGoBack == true) engine?.goBack() else finish()
            }
        })
    }

    private fun navigateFromAddress() {
        val target = normalizeUrl(address.text.toString())
        address.setText(target)
        engine?.loadUrl(target)
    }

    private fun normalizeUrl(raw: String): String {
        val value = raw.trim()
        if (value.startsWith("https://", true) || value.startsWith("http://", true)) return value
        return "https://$value"
    }

    private fun updateNavigationButtons() {
        backButton.isEnabled = engine?.canGoBack == true
        forwardButton.isEnabled = engine?.canGoForward == true
    }

    override fun onPause() {
        engine?.onPause()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        engine?.onResume()
    }

    override fun onDestroy() {
        engine?.setListener(null)
        engine?.close()
        engine = null
        super.onDestroy()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
