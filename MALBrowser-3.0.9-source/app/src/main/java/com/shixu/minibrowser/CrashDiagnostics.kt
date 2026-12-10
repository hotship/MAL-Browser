package com.shixu.minibrowser

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Process
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.util.Date
import kotlin.system.exitProcess

internal object CrashDiagnostics {
    private const val PREFS = "crash_diagnostics"
    private const val EVENTS = "recent_steps"

    fun install(context: Context) {
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            record(app, thread, error)
            if (previous != null) previous.uncaughtException(thread, error)
            else {
                Process.killProcess(Process.myPid())
                exitProcess(1)
            }
        }
    }

    fun record(context: Context, thread: Thread, error: Throwable) {
        runCatching {
            val report = buildString {
                appendLine(Date().toString())
                appendLine("线程 " + thread.name)
                generateSequence(error) { it.cause }.take(4).forEach { cause ->
                    appendLine(cause.javaClass.name)
                    cause.stackTrace.take(28).forEach { frame -> appendLine("  at $frame") }
                }
            }
            File(context.noBackupFilesDir, "mal-last-crash.txt").writeText(report)
        }
    }

    fun unhandledCrashTime(context: Context): Long? = runCatching {
        val lastJavaCrash = File(context.noBackupFilesDir, "mal-last-crash.txt").lastModified()
        val lastSystemCrash = if (Build.VERSION.SDK_INT >= 30) {
            context.getSystemService(ActivityManager::class.java)
                ?.getHistoricalProcessExitReasons(context.packageName, 0, 12).orEmpty()
                .filter { exit ->
                    exit.processName == context.packageName && when (exit.reason) {
                        ApplicationExitInfo.REASON_CRASH, ApplicationExitInfo.REASON_CRASH_NATIVE,
                        ApplicationExitInfo.REASON_ANR -> true
                        ApplicationExitInfo.REASON_SIGNALED -> exit.status in setOf(4, 6, 7, 8, 11)
                        else -> false
                    }
                }.maxOfOrNull { it.timestamp } ?: 0L
        } else 0L
        val acknowledged = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong("last_launch_crash", 0L)
        maxOf(lastJavaCrash, lastSystemCrash).takeIf { it > acknowledged }
    }.getOrNull()

    fun acknowledgeLaunchCrash(context: Context, timestamp: Long) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong("last_launch_crash", timestamp).apply()
    }

    @Synchronized
    fun event(context: Context, step: String) {
        runCatching {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val line = System.currentTimeMillis().toString() + "  " + step
            val events = prefs.getString(EVENTS, "").orEmpty().lineSequence().filter(String::isNotBlank).toList()
            prefs.edit().putString(EVENTS, (events + line).takeLast(18).joinToString("\n")).apply()
        }
    }

    private fun report(context: Context): String = buildString {
        appendLine("MAL ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
        appendLine("Android ${Build.VERSION.RELEASE} / ${Build.MANUFACTURER} ${Build.MODEL}")
        val javaCrash = runCatching {
            File(context.noBackupFilesDir, "mal-last-crash.txt").takeIf { it.isFile }?.readText()
        }.getOrNull()
        if (!javaCrash.isNullOrBlank()) {
            appendLine()
            appendLine("最近 Java 崩溃")
            appendLine(javaCrash.trim())
        }
        if (Build.VERSION.SDK_INT >= 30) {
            val exits = runCatching {
                context.getSystemService(ActivityManager::class.java)
                    ?.getHistoricalProcessExitReasons(context.packageName, 0, 15).orEmpty()
                    .filter { it.reason in setOf(ApplicationExitInfo.REASON_CRASH, ApplicationExitInfo.REASON_CRASH_NATIVE,
                        ApplicationExitInfo.REASON_ANR, ApplicationExitInfo.REASON_SIGNALED) }
                    .take(5)
            }.getOrDefault(emptyList())
            if (exits.isNotEmpty()) {
                appendLine()
                appendLine("Android 进程退出记录")
                exits.forEach { exit ->
                    val reason = when (exit.reason) {
                        ApplicationExitInfo.REASON_CRASH -> "Java 崩溃"
                        ApplicationExitInfo.REASON_CRASH_NATIVE -> "原生崩溃"
                        ApplicationExitInfo.REASON_ANR -> "无响应"
                        else -> "进程收到信号"
                    }
                    appendLine("${Date(exit.timestamp)}  ${exit.processName}  $reason  状态 ${exit.status}")
                }
            } else if (javaCrash.isNullOrBlank()) appendLine("暂未记录到崩溃。")
        } else if (javaCrash.isNullOrBlank()) appendLine("暂未记录到 Java 崩溃。")
        val events = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(EVENTS, "").orEmpty()
        if (events.isNotBlank()) {
            appendLine()
            appendLine("最近跳转步骤")
            events.lineSequence().forEach { line ->
                val time = line.substringBefore("  ").toLongOrNull()
                appendLine(if (time != null) "${Date(time)}  " + line.substringAfter("  ") else line)
            }
        }
    }

    fun show(context: Context) {
        val content = report(context)
        val body = TextView(context).apply {
            text = content
            textSize = 12f
            setTextIsSelectable(true)
            val inset = MalUi(context).dp(16)
            setPadding(inset, inset, inset, inset)
        }
        val scroll = ScrollView(context).apply { addView(body) }
        MalDialog(context).setTitle("崩溃诊断").setView(scroll)
            .setPositiveButton("复制日志") { _, _ ->
                context.getSystemService(ClipboardManager::class.java)
                    ?.setPrimaryClip(ClipData.newPlainText("MAL 崩溃诊断", content))
                Toast.makeText(context, "诊断日志已复制", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("关闭", null).show()
    }
}
