package com.shixu.minibrowser

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.webkit.CookieManager
import android.webkit.WebView
import com.shixu.minibrowser.engine.CefriumRuntime
import com.shixu.minibrowser.backup.BrowserDataLease
import com.shixu.minibrowser.backup.FullBrowserArchive
import com.shixu.minibrowser.service.KeepAliveService

class MinimalBrowserApp : Application() {
    private val activities = mutableSetOf<Activity>()
    private var browserLease: AutoCloseable? = null

    @Volatile
    var closingForArchive = false
        private set

    override fun onCreate() {
        super.onCreate()
        if (getProcessName() != packageName) {
            WebView.disableWebView()
            return
        }
        CrashDiagnostics.install(this)
        // Must be configured before the first CefriumBrowser is created.
        CefriumRuntime.configure(this)
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, state: Bundle?) { activities.add(activity) }
            override fun onActivityDestroyed(activity: Activity) {
                activities.remove(activity)
                finishArchiveHandoff()
            }
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
        })
    }

    @Synchronized
    fun prepareBrowserData(): Boolean {
        if (closingForArchive || getProcessName() != packageName) return false
        if (browserLease != null) return true
        val lease = runCatching { BrowserDataLease.tryAcquire(noBackupFilesDir) }.getOrNull() ?: return false
        if (!FullBrowserArchive(dataDir, noBackupFilesDir).recoverInterruptedRestore()) {
            lease.close()
            return false
        }
        browserLease = lease
        return true
    }

    fun routeExternalBrowserReturn(receiver: MainActivity, url: String): Boolean {
        val owners = (activities.filterIsInstance<MainActivity>() + receiver).distinct()
            .filter { !it.isFinishing && !it.isDestroyed && it.isAwaitingBrowserReturn(url) }
        val owner = owners.singleOrNull() ?: return false
        if (owner === receiver) return receiver.completeExternalBrowserReturn(url)
        return runCatching {
            receiver.startActivity(Intent(receiver, owner.javaClass).apply {
                action = Intent.ACTION_VIEW
                data = android.net.Uri.parse(url)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            })
        }.isSuccess
    }

    fun closeTabsForRemovedSites(matches: (String) -> Boolean) {
        activities.filterIsInstance<MainActivity>().forEach { it.closeTabsForRemovedSites(matches) }
    }

    fun clearChromiumHttpCache(activity: Activity) {
        if (activities.filterIsInstance<MainActivity>().any { it.clearChromiumHttpCache() }) return
        val browser = com.cefrium.CefriumBrowser.createWithSurface(activity, CefriumRuntime.persistentProfile())
        try {
            browser.clearCache()
        } finally {
            Handler(Looper.getMainLooper()).post {
                if (!browser.isClosed()) browser.close()
            }
        }
    }

    fun closeForArchive() {
        closingForArchive = true
        activities.filterIsInstance<MainActivity>().firstOrNull { it !is ShortcutActivity }?.saveArchiveSession()
        stopService(Intent(this, KeepAliveService::class.java))
        activities.toList().forEach(Activity::finish)
        finishArchiveHandoff()
    }

    private var exitScheduled = false

    private fun finishArchiveHandoff() {
        if (!closingForArchive || exitScheduled || activities.isNotEmpty()) return
        exitScheduled = true
        Handler(Looper.getMainLooper()).post {
            Thread {
                runCatching { CookieManager.getInstance().flush() }
                Process.killProcess(Process.myPid())
            }.start()
        }
    }
}

internal fun Context.browserDataAvailable(): Boolean =
    (applicationContext as MinimalBrowserApp).prepareBrowserData()
