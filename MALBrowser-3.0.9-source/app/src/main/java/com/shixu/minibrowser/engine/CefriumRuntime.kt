package com.shixu.minibrowser.engine

import android.content.Context
import com.cefrium.Cefrium
import com.cefrium.CefriumProfile
import java.io.File

/**
 * Configures one durable MAL Chromium data directory before Cefrium's first startup.
 *
 * The legacy Android WebView profile is intentionally left in app_webview. It is not
 * overwritten or deleted by this migration, so a later rollback can still use it.
 */
internal object CefriumRuntime {
    private const val DATA_DIRECTORY = "cefrium"
    private const val PROFILE_NAME = "mal"

    @Volatile
    private var configuredDirectory: String? = null

    @Synchronized
    fun configure(context: Context) {
        val directory = File(context.applicationContext.dataDir, DATA_DIRECTORY)
        check(directory.exists() || directory.mkdirs()) {
            "无法创建 MAL Chromium 数据目录"
        }
        val path = directory.canonicalPath
        val previous = configuredDirectory
        check(previous == null || previous == path) {
            "Cefrium 数据目录已在本次进程中初始化，不能更改"
        }
        Cefrium.setDataDirectory(directory)
        configuredDirectory = path
    }

    fun persistentProfile(): CefriumProfile {
        check(configuredDirectory != null) {
            "CefriumRuntime.configure 必须先于创建浏览器调用"
        }
        return CefriumProfile.get(PROFILE_NAME)
    }

    fun dataDirectory(context: Context): File =
        File(context.applicationContext.dataDir, DATA_DIRECTORY)
}
