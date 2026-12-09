package com.shixu.minibrowser.backup

import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** Both the browser and archive process must hold the same exclusive lease before opening data. */
internal object BrowserDataLease {
    fun tryAcquire(directory: File): AutoCloseable? {
        val file = RandomAccessFile(File(directory, "browser-archive.lock"), "rw")
        try {
            val channel = file.channel
            val lock = try { channel.tryLock() } catch (_: OverlappingFileLockException) { null }
            if (lock == null) {
                file.close()
                return null
            }
            // Keep both the channel and FileLock strongly reachable until the lease is closed.
            // Releasing the FileLock explicitly also makes the cross-process hand-off deterministic.
            return AutoCloseable {
                try {
                    if (lock.isValid) lock.release()
                } finally {
                    file.close()
                }
            }
        } catch (error: Exception) {
            file.close()
            throw error
        }
    }
}

internal class FullBrowserArchive(private val data: File, private val privateDir: File) {
    private val staging = File(privateDir, "mal-archive-restore")
    private val incoming = File(staging, "incoming")
    private val previous = File(staging, "previous")
    private val discarded = File(staging, "discarded")
    private val plan = File(staging, "restore.plan")
    private val committed = File(staging, "committed")

    fun export(output: OutputStream, password: CharArray, report: (Long) -> Unit = {}) {
        val progress = Progress(report)
        ZipOutputStream(ArchiveEncryption.writer(output.buffered(), password)).use { zip ->
            zip.setLevel(Deflater.BEST_SPEED)
            for ((path, isDirectory) in roots) {
                if (path == "databases/browser.db-shm") continue
                val source = File(data, path)
                val items = if (isDirectory) {
                    source.walkTopDown().maxDepth(64).onEnter { dir ->
                        !Files.isSymbolicLink(dir.toPath()) && included(dir.relativeTo(data).invariantSeparatorsPath)
                    }
                } else sequenceOf(source)
                for (file in items) {
                    val relative = file.relativeTo(data).invariantSeparatorsPath
                    if (!included(relative) || Files.isSymbolicLink(file.toPath())) continue
                    if (!file.isDirectory && !file.isFile) continue
                    progress.entry()
                    zip.putNextEntry(ZipEntry(relative + if (file.isDirectory) "/" else ""))
                    if (file.isFile) file.inputStream().use { progress.copy(it, zip) }
                    zip.closeEntry()
                }
            }
            zip.putNextEntry(ZipEntry(endEntry))
            zip.closeEntry()
        }
    }

    fun restore(input: InputStream, password: CharArray, report: (Long) -> Unit = {}) {
        check(recoverInterruptedRestore()) { "上次恢复尚未完成，现有数据已保留" }
        removeInactiveStaging()
        check(!staging.exists() && incoming.mkdirs()) { "无法创建恢复临时目录" }
        try {
            extract(input, password, report)
            val existing = roots.keys.filter { File(data, it).exists() }
            writeMarker(plan, existing.joinToString("\n"))
            for (path in roots.keys) {
                val live = File(data, path)
                val restored = File(incoming, path)
                if (live.exists()) move(live, File(previous, path))
                if (restored.exists()) move(restored, live)
            }
            writeMarker(committed, "complete")
        } catch (error: Exception) {
            if (!recoverInterruptedRestore()) {
                throw IllegalStateException("恢复中断。MAL 将在下次启动重试还原原数据。", error)
            }
            throw error
        } finally {
            removeInactiveStaging()
        }
    }

    /** Fast enough for startup: move directories back without copying or deleting their contents. */
    fun recoverInterruptedRestore(): Boolean {
        if (!plan.isFile || committed.isFile) return true
        return runCatching {
            val existing = plan.readLines().filter { it.isNotEmpty() }.toSet()
            check(roots.keys.containsAll(existing))
            for (path in roots.keys.reversed()) {
                val live = File(data, path)
                val old = File(previous, path)
                if (!old.exists() && path in existing) continue
                if (live.exists()) move(live, File(discarded, path))
                if (old.exists()) move(old, live)
            }
            check(plan.delete())
        }.isSuccess
    }

    fun removeInactiveStaging() {
        // Remove the rollback decision first. An interrupted cleanup must never undo a commit.
        if (plan.exists() && (!committed.isFile || !plan.delete())) return
        staging.deleteRecursively()
    }

    private fun extract(input: InputStream, password: CharArray, report: (Long) -> Unit) {
        val progress = Progress(report, incoming)
        val seen = hashSetOf<String>()
        ArchiveEncryption.reader(input.buffered(), password).use { decrypted ->
            // Keep the delegate open until the authenticated final GCM record has been consumed.
            val zip = ZipInputStream(decrypted)
            try {
                var ended = false
                while (true) {
                    val entry = zip.nextEntry ?: break
                    check(!ended) { "备份结束标记后出现多余内容" }
                    val path = entry.name.removeSuffix("/")
                    if (path == endEntry) {
                        check(!entry.isDirectory && zip.read() == -1)
                        ended = true
                        continue
                    }
                    progress.entry()
                    check(isAllowed(path, entry.isDirectory) && seen.add(path)) { "备份包含无效或重复路径" }
                    val target = File(incoming, path)
                    if (entry.isDirectory) {
                        check(target.mkdirs() || target.isDirectory)
                        check(zip.read() == -1)
                    } else {
                        check(target.parentFile?.let { it.mkdirs() || it.isDirectory } == true)
                        check(target.createNewFile())
                        target.outputStream().buffered().use { progress.copy(zip, it) }
                    }
                }
                check(ended && seen.isNotEmpty()) { "备份内容不完整" }
                // ZIP stops at the central directory. Drain the underlying stream while it is
                // still open so every encrypted record, including the authenticated terminator,
                // is checked before the restore is allowed to commit.
                val tail = ByteArray(64 * 1024)
                while (decrypted.read(tail) >= 0) Unit
            } finally {
                zip.close()
            }
        }
    }

    private fun isAllowed(path: String, directory: Boolean): Boolean {
        if (path.length !in 1..2048 || path.indexOf('\\') >= 0 || '\u0000' in path) return false
        val components = path.split('/')
        if (components.size > 65 || components.any { it.isEmpty() || it == "." || it == ".." }) return false
        val declared = roots[path]
        if (declared != null) return declared == directory
        return included(path) && roots.any { (root, isDirectory) -> isDirectory && path.startsWith("$root/") }
    }

    private fun included(path: String): Boolean {
        val engineData = path.startsWith("app_webview/") || path.startsWith("cefrium/")
        if (!engineData) return true
        return path.split('/').none { it in temporaryWebViewPaths }
    }

    private fun move(from: File, to: File) {
        check(to.parentFile?.let { it.mkdirs() || it.isDirectory } == true)
        check(!to.exists() && from.renameTo(to)) { "无法切换浏览器数据" }
    }

    private fun writeMarker(file: File, value: String) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        FileOutputStream(tmp).use { output ->
            output.write(value.toByteArray(Charsets.UTF_8))
            output.fd.sync()
        }
        move(tmp, file)
    }

    private class Progress(private val report: (Long) -> Unit, private val target: File? = null) {
        private val buffer = ByteArray(64 * 1024)
        private var entries = 0
        private var bytes = 0L
        private var nextReport = 0L

        fun entry() {
            check(++entries <= 250_000) { "备份文件数过多" }
        }

        fun copy(input: InputStream, output: OutputStream) {
            while (true) {
                val count = input.read(buffer)
                if (count < 0) return
                bytes += count
                if (bytes >= nextReport) {
                    check(target == null || target.usableSpace > 32L * 1024 * 1024) { "剩余存储空间不足" }
                    nextReport = bytes + 4L * 1024 * 1024
                    report(bytes)
                }
                output.write(buffer, 0, count)
            }
        }
    }

    companion object {
        private const val endEntry = "MAL-archive-complete-v1"
        private val roots = linkedMapOf(
            "databases/browser.db" to false,
            "databases/browser.db-wal" to false,
            "databases/browser.db-shm" to false,
            "databases/browser.db-journal" to false,
            "shared_prefs/mal_browser_settings.xml" to false,
            "shared_prefs/mal_browser_settings.xml.bak" to false,
            "shared_prefs/local_site_entries.xml" to false,
            "shared_prefs/local_site_entries.xml.bak" to false,
            "shared_prefs/mal_archive_session.xml" to false,
            "shared_prefs/mal_archive_session.xml.bak" to false,
            "files/local_sites" to true,
            "files/website_icons" to true,
            "files/shortcut_icons" to true,
            // Pending old-WebView cookies/localStorage must survive full-device backups too.
            "files/cefrium_migration_pending" to true,
            "app_webview" to true,
            // Cefrium's persistent profile must be included in encrypted full backups.
            "cefrium" to true
        )
        private val temporaryWebViewPaths = setOf(
            "webview_data.lock", "SingletonLock", "SingletonCookie", "SingletonSocket", "LOCK",
            "Cache", "Code Cache", "GPUCache", "ShaderCache", "Crashpad"
        )
    }
}
