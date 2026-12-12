package com.shixu.minibrowser

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import com.shixu.minibrowser.MalDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.shixu.minibrowser.databinding.ActivitySettingsBinding
import com.shixu.minibrowser.service.KeepAliveService
import com.shixu.minibrowser.update.UpdateManager

class SettingsActivity : AppCompatActivity() {
    private lateinit var binding: ActivitySettingsBinding

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        Toast.makeText(this, if (granted) "系统通知权限已允许。" else "系统通知权限未允许。", Toast.LENGTH_SHORT).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!browserDataAvailable()) { finish(); return }
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        configureInsets()
        bindState()
        bindActions()
    }

    private fun configureInsets() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
    }

    private fun bindState() {
        binding.startHomeSwitch.isChecked = BrowserPrefs.startOnHome(this)
        binding.showStatusBarSwitch.isChecked = BrowserPrefs.showStatusBarInShortcut(this)
        binding.homeColumnsButton.text = "首页每排网页：${BrowserPrefs.homeColumns(this)} 个"
        binding.desktopModeSwitch.isChecked = BrowserPrefs.desktopMode(this)
        binding.chromiumEngineSwitch.isChecked = BrowserPrefs.chromiumEngineEnabled(this)
        binding.webNotificationsSwitch.isChecked = BrowserPrefs.webNotifications(this)
        binding.keepAliveSwitch.isChecked = BrowserPrefs.keepAlive(this)
        binding.currentVersionText.text = "当前版本 ${BuildConfig.VERSION_NAME} · versionCode ${BuildConfig.VERSION_CODE}"
    }

    private fun bindActions() {
        val anchor = binding.backupCenterButton
        val parent = anchor.parent as android.widget.LinearLayout
        val zoom = MalUi(this).action("默认网页缩放 · ${BrowserPrefs.defaultPageZoom(this)}%")
        parent.addView(zoom, parent.indexOfChild(anchor))
        zoom.setOnClickListener {
            val levels = BrowserPrefs.zoomLevels
            MalDialog(this).setTitle("新标签页默认缩放").setSingleChoiceItems(
                levels.map { "$it%" }.toTypedArray(), levels.indexOf(BrowserPrefs.defaultPageZoom(this))
            ) { dialog, index ->
                BrowserPrefs.setDefaultPageZoom(this, levels[index])
                zoom.text = "默认网页缩放 · ${levels[index]}%"
                dialog.dismiss()
            }.show()
        }
        val cache = MalUi(this).action("清理临时缓存")
        parent.addView(cache, parent.indexOfChild(anchor) + 1, android.widget.LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = MalUi(this@SettingsActivity).dp(8)
        })
        val gap = MalUi(this).action("网页顶部留白（PWA 和浏览器内）")
        parent.addView(gap, parent.indexOfChild(cache), android.widget.LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = MalUi(this@SettingsActivity).dp(8)
        })
        val ui = MalUi(this)
        val diagnostics = ui.action("崩溃诊断").apply { setOnClickListener { CrashDiagnostics.show(this@SettingsActivity) } }
        parent.addView(diagnostics, parent.indexOfChild(cache) + 1, android.widget.LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = ui.dp(8)
        })
        val modes = android.widget.RadioGroup(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
        }
        fun option(title: String): android.widget.RadioButton {
            val button = android.widget.RadioButton(this).apply {
                id = android.view.View.generateViewId()
                text = title
                minHeight = ui.dp(48)
            }
            modes.addView(button)
            return button
        }
        val perfect = option("完美全屏 · 网页铺到屏幕顶端")
        val safe = option("避开状态栏 · 为摄像头留出空间")
        val avoid = BrowserPrefs.avoidCutout(this)
        modes.check(if (avoid) safe.id else perfect.id)
        val index = parent.indexOfChild(gap)
        parent.addView(ui.label("全屏显示方式", 15, true), index)
        parent.addView(modes, index + 1)
        parent.addView(ui.label("浏览器内网页和桌面 PWA 共用此设置。网页自带状态栏时，建议选完美全屏。避开状态栏会用网页顶边的颜色填充留白，复杂壁纸可能出现色差。", 13), index + 2)
        fun showGap(enabled: Boolean) {
            gap.visibility = if (enabled) android.view.View.VISIBLE else android.view.View.GONE
        }
        showGap(avoid)
        modes.setOnCheckedChangeListener { _, id ->
            BrowserPrefs.setAvoidCutout(this, id == safe.id)
            showGap(id == safe.id)
        }
        val floating = androidx.appcompat.widget.SwitchCompat(this).apply {
            text = "显示全屏悬浮球"
            isChecked = BrowserPrefs.floatingControls(this@SettingsActivity)
            minHeight = MalUi(this@SettingsActivity).dp(48)
            setOnCheckedChangeListener { _, enabled -> BrowserPrefs.setFloatingControls(this@SettingsActivity, enabled) }
        }
        parent.addView(floating, parent.indexOfChild(gap) + 1)
        parent.addView(MalUi(this).label("关闭后，全屏时按系统返回键可显示底栏。", 12), parent.indexOfChild(floating) + 1)
        gap.setOnClickListener { TopGap.show(this) }
        fun measureCache(clean: Boolean = false) {
            cache.isEnabled = false
            cache.text = "正在统计临时缓存…"
            Thread {
                val size = runCatching {
                    if (clean) TemporaryCache.pruneCamera(cacheDir)
                    TemporaryCache.estimate(cacheDir)
                }.getOrNull()
                runOnUiThread {
                    if (!isDestroyed) {
                        val amount = size?.let { android.text.format.Formatter.formatShortFileSize(this, it.first) }
                        cache.text = when {
                            size == null -> "清理临时缓存 · 大小未知"
                            size.second -> "清理临时缓存 · 约 $amount"
                            else -> "清理临时缓存 · 已统计 $amount"
                        }
                        cache.isEnabled = true
                    }
                }
            }.start()
        }
        measureCache()
        cache.setOnClickListener {
            MalDialog(this).setTitle("清理临时缓存？")
                .setMessage("统计值为可识别的网页资源缓存及超过 24 小时的拍照临时文件，部分内核未提供完整大小。清理后释放空间以实际结果为准。下次打开网页可能需要联网。保留登录 Cookie、网站存档、设备绑定记录和导入文件。")
                .setNegativeButton("取消", null).setPositiveButton("清理缓存") { _, _ ->
                    val webViewCache = runCatching {
                        val cacheView = android.webkit.WebView(this)
                        try {
                            cacheView.clearCache(true)
                        } finally {
                            cacheView.destroy()
                        }
                    }
                    val chromiumCache = runCatching {
                        (application as MinimalBrowserApp).clearChromiumHttpCache(this)
                    }
                    cache.postDelayed({ if (!isDestroyed) measureCache(true) }, 400)
                    val message = if (webViewCache.isSuccess && chromiumCache.isSuccess) {
                        "已请求清理两个内核的网页资源缓存"
                    } else {
                        "部分内核无法清理网页资源缓存"
                    }
                    Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
                }.show()
        }
        binding.backButton.setOnClickListener { finish() }
        binding.startHomeSwitch.setOnCheckedChangeListener { _, checked -> BrowserPrefs.setStartOnHome(this, checked) }
        binding.showStatusBarSwitch.setOnCheckedChangeListener { _, checked ->
            BrowserPrefs.setShowStatusBarInShortcut(this, checked)
            Toast.makeText(
                this,
                if (checked) "桌面网页将显示顶部状态栏。" else "桌面网页将使用所选全屏方式。",
                Toast.LENGTH_SHORT
            ).show()
        }
        binding.homeColumnsButton.setOnClickListener { showHomeColumnsDialog() }
        binding.desktopModeSwitch.setOnCheckedChangeListener { _, checked ->
            BrowserPrefs.setDesktopMode(this, checked)
            Toast.makeText(this, "重新打开网页后生效。", Toast.LENGTH_SHORT).show()
        }
        binding.chromiumEngineSwitch.setOnCheckedChangeListener { _, checked ->
            BrowserPrefs.setChromiumEngineEnabled(this, checked)
            if (checked) {
                MalDialog(this)
                    .setTitle("已启用内置 Chromium")
                    .setMessage("新打开的标签将使用 MAL 内置 Chromium。已接入普通 HTTP 下载（使用 Chromium 当前站点 Cookie）、本地导入网页资源服务，以及相机、麦克风、位置和通知权限询问。Chromium 网站数据与旧 WebView 分开，首次使用可能需要重新登录；旧数据不会被替换或删除，遇到问题可关闭此开关回退。当前仍需真机验证。")
                    .setPositiveButton("知道了", null)
                    .show()
            } else {
                Toast.makeText(this, "新标签将恢复使用系统 WebView；已打开的 Chromium 标签不会被强制关闭。", Toast.LENGTH_LONG).show()
            }
        }
        binding.webNotificationsSwitch.setOnCheckedChangeListener { _, checked ->
            BrowserPrefs.setWebNotifications(this, checked)
            if (checked) requestNotificationPermissionIfNeeded()
        }
        binding.keepAliveSwitch.setOnCheckedChangeListener { _, checked ->
            BrowserPrefs.setKeepAlive(this, checked)
            if (checked) {
                requestNotificationPermissionIfNeeded()
                runCatching { ContextCompat.startForegroundService(this, Intent(this, KeepAliveService::class.java)) }
                    .onFailure { Toast.makeText(this, "保活服务启动失败：${it.message}", Toast.LENGTH_LONG).show() }
            } else {
                stopService(Intent(this, KeepAliveService::class.java))
            }
        }
        binding.notificationPermissionButton.setOnClickListener {
            if (Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                    putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                }
                runCatching { startActivity(intent) }
            }
        }
        binding.batterySettingsButton.setOnClickListener {
            val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            runCatching { startActivity(intent) }.onFailure {
                runCatching { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) }
            }
        }
        binding.backupCenterButton.setOnClickListener {
            startActivity(Intent(this, BackupActivity::class.java))
        }
        binding.checkUpdateButton.setOnClickListener {
            binding.checkUpdateButton.isEnabled = false
            UpdateManager.checkAndPrompt(this, manual = true) { message ->
                binding.updateStatusText.text = message
                binding.checkUpdateButton.isEnabled = true
            }
        }
        binding.chromiumPreviewButton.setOnClickListener {
            startActivity(Intent(this, ChromiumPreviewActivity::class.java))
        }
        binding.chromiumMigrationButton.setOnClickListener {
            startActivity(Intent(this, SiteMigrationActivity::class.java))
        }
        binding.featureGuideButton.setOnClickListener {
            startActivity(Intent(this, InfoActivity::class.java).putExtra(InfoActivity.EXTRA_MODE, InfoActivity.MODE_FEATURES))
        }
        binding.changelogButton.setOnClickListener {
            startActivity(Intent(this, InfoActivity::class.java).putExtra(InfoActivity.EXTRA_MODE, InfoActivity.MODE_CHANGELOG))
        }
    }


    private fun showHomeColumnsDialog() {
        val values = intArrayOf(3, 4, 5, 6)
        val labels = values.map { "每排 $it 个" }.toTypedArray()
        val current = BrowserPrefs.homeColumns(this)
        val checked = values.indexOf(current).coerceAtLeast(0)
        MalDialog(this)
            .setTitle("首页每排显示数量")
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                val selected = values[which]
                BrowserPrefs.setHomeColumns(this, selected)
                binding.homeColumnsButton.text = "首页每排网页：$selected 个"
                dialog.dismiss()
                Toast.makeText(this, "已改为每排 $selected 个网页。", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    override fun onResume() {
        super.onResume()
        if (::binding.isInitialized) UpdateManager.resumePendingWork(this)
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}
