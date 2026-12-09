package com.shixu.minibrowser.backup

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.DocumentsContract
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.shixu.minibrowser.MainActivity
import com.shixu.minibrowser.MalDialog
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.crypto.AEADBadTagException

class FullArchiveActivity : AppCompatActivity() {
    private lateinit var status: TextView
    private lateinit var exportButton: Button
    private lateinit var restoreButton: Button
    private lateinit var returnButton: Button
    private var pendingExportPassword: CharArray? = null
    private var working = false
    private var archiveIoActive = false
    private var archiveLease: AutoCloseable? = null

    private val save = registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val password = pendingExportPassword
        pendingExportPassword = null
        if (uri != null && password != null) perform(uri, password, restoring = false)
        else {
            password?.fill('\u0000')
            if (uri != null) removeIncomplete(uri)
        }
    }
    private val open = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) passwordDialog(restoring = true) { password -> perform(uri, password, restoring = true) }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        status = TextView(this)
        exportButton = Button(this).apply {
            text = "导出完整备份"
            setOnClickListener {
                passwordDialog(restoring = false) { password ->
                    pendingExportPassword?.fill('\u0000')
                    pendingExportPassword = password
                    val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
                    try {
                        save.launch("MAL-Browser-$stamp.malbackup")
                    } catch (error: Exception) {
                        pendingExportPassword?.fill('\u0000')
                        pendingExportPassword = null
                        status.text = "无法打开文件保存界面"
                    }
                }
            }
        }
        restoreButton = Button(this).apply {
            text = "恢复完整备份"
            setOnClickListener { open.launch(arrayOf("*/*")) }
        }
        returnButton = Button(this).apply {
            text = "返回浏览器"
            setOnClickListener { returnToBrowser() }
        }
        val margin = (24 * resources.displayMetrics.density).toInt()
        val views = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(context).apply {
                text = "完整备份"
                textSize = 24f
            })
            addView(TextView(context).apply {
                text = "备份网站列表、设置、本地网页、旧 WebView 网站数据和内置 Chromium 网站数据。备份仅保存到你选择的位置，恢复需要备份密码。"
            })
            addView(exportButton)
            addView(restoreButton)
            addView(returnButton)
            addView(status)
            setPadding(margin, margin, margin, margin)
        }
        setContentView(views)
        ViewCompat.setOnApplyWindowInsetsListener(views) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left + margin, bars.top + margin, bars.right + margin, bars.bottom + margin)
            insets
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!working) returnToBrowser()
            }
        })
        enterArchive()
    }

    private fun enterArchive() {
        setWorking(true, "正在等待浏览器关闭…")
        Thread {
            val result = runCatching { waitForLease() }
            runOnUiThread {
                if (isDestroyed) {
                    result.getOrNull()?.close()
                } else {
                    archiveLease = result.getOrNull()
                    setWorking(false, result.exceptionOrNull()?.message ?: "可以导出或恢复完整备份。")
                }
            }
        }.start()
    }

    private fun passwordDialog(restoring: Boolean, accepted: (CharArray) -> Unit) {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            hint = if (restoring) "备份密码" else "备份密码，至少 10 个字符"
            isSaveEnabled = false
        }
        MalDialog(this)
            .setTitle(if (restoring) "恢复完整备份" else "设置备份密码")
            .setMessage(if (restoring) "恢复完成后，当前网站和浏览器数据将被这份备份替换。" else
                "请记住密码。它用于加密和恢复备份。")
            .setView(input)
            .setNegativeButton("取消", null)
            .setPositiveButton(if (restoring) "恢复并替换" else "选择保存位置") { _, _ ->
                val length = input.text.length
                if (length !in (if (restoring) 1 else 10)..256) {
                    status.text = "密码长度不符合要求，请重试。"
                    return@setPositiveButton
                }
                val password = CharArray(length) { input.text[it] }
                input.text.clear()
                accepted(password)
            }.show()
    }

    private fun perform(uri: Uri, password: CharArray, restoring: Boolean) {
        if (archiveLease == null || working) {
            password.fill('\u0000')
            if (!restoring) removeIncomplete(uri)
            return
        }
        archiveIoActive = true
        setWorking(true, if (restoring) "正在打开备份…" else "正在准备导出…")
        Thread {
            val message = try {
                val archive = FullBrowserArchive(dataDir, noBackupFilesDir)
                check(archive.recoverInterruptedRestore()) { "上次恢复尚未完成，请再次尝试" }
                archive.removeInactiveStaging()
                val verb = if (restoring) "恢复" else "导出"
                val report: (Long) -> Unit = { bytes ->
                    runOnUiThread { if (!isDestroyed) status.text = "正在${verb}：${bytes / (1024 * 1024)} MB" }
                }
                if (restoring) {
                    val input = contentResolver.openInputStream(uri) ?: error("无法读取备份文件")
                    input.use { archive.restore(it, password, report) }
                    "恢复完成，可以返回浏览器。"
                } else {
                    val output = contentResolver.openOutputStream(uri, "w") ?: error("无法保存备份文件")
                    output.use { archive.export(it, password, report) }
                    "完整备份已保存。"
                }
            } catch (error: Exception) {
                if (!restoring) removeIncomplete(uri)
                if (error is AEADBadTagException) "备份密码不正确，或文件内容已损坏。"
                else "操作未完成：${error.localizedMessage ?: error.javaClass.simpleName}"
            } finally {
                password.fill('\u0000')
            }
            runOnUiThread {
                archiveIoActive = false
                if (isDestroyed) releaseArchive() else setWorking(false, message)
            }
        }.start()
    }

    private fun waitForLease(): AutoCloseable {
        val deadline = SystemClock.elapsedRealtime() + 15_000L
        do {
            BrowserDataLease.tryAcquire(noBackupFilesDir)?.let { return it }
            Thread.sleep(150)
        } while (SystemClock.elapsedRealtime() < deadline)
        error("浏览器仍在运行。请关闭浏览器后重新进入完整备份。")
    }

    private fun removeIncomplete(uri: Uri) {
        runCatching { DocumentsContract.deleteDocument(contentResolver, uri) }
    }

    private fun setWorking(active: Boolean, message: String) {
        working = active
        exportButton.isEnabled = !active && archiveLease != null
        restoreButton.isEnabled = !active && archiveLease != null
        returnButton.isEnabled = !active
        status.text = message
    }

    private fun returnToBrowser() {
        releaseArchive()
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        finishAndRemoveTask()
    }

    override fun onDestroy() {
        pendingExportPassword?.fill('\u0000')
        if (!archiveIoActive) releaseArchive()
        super.onDestroy()
    }

    private fun releaseArchive() {
        runCatching { archiveLease?.close() }
        archiveLease = null
    }
}
