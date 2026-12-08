package com.shixu.minibrowser.backup

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.util.Base64
import android.util.Base64OutputStream
import android.util.JsonReader
import android.util.JsonToken
import com.shixu.minibrowser.BrowserPrefs
import com.shixu.minibrowser.BuildConfig
import com.shixu.minibrowser.data.BrowserDatabase
import com.shixu.minibrowser.data.SavedWebsite
import com.shixu.minibrowser.data.WebsiteShortcut
import com.shixu.minibrowser.shortcut.ShortcutManagerHelper
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

object BackupManager {
    private const val SCHEMA = "mal-browser-backup-v1"
    private const val MAX_GITHUB_BACKUP_BYTES = 95L * 1024L * 1024L
    private const val MAX_GITHUB_RESTORE_BYTES = 100L * 1024L * 1024L
    private const val MAX_LOCAL_RESTORE_BYTES = 1024L * 1024L * 1024L
    private val websiteFields = setOf("url", "title", "category", "iconBase64", "createdAt", "lastOpenedAt", "sortOrder")
    private val shortcutFields = setOf("shortcutId", "url", "title", "iconBase64", "displayMode", "createdAt", "pinConfirmed")
    private val settingsFields = setOf("startOnHome", "desktopMode", "webNotifications", "keepAlive", "avoidCutout",
        "showStatusBarInShortcut", "homeColumns")
    private val autoBusy = AtomicBoolean(false)

    data class Result(val ok: Boolean, val message: String, val restoredCount: Int = 0)

    fun selectedGithubUrls(context: Context, allSites: List<SavedWebsite>): Set<String> =
        if (BrowserPrefs.githubSelectionInitialized(context)) BrowserPrefs.githubSelectedUrls(context)
        else allSites.mapTo(linkedSetOf()) { it.url }

    fun selectedLocalUrls(context: Context, allSites: List<SavedWebsite>): Set<String> =
        if (BrowserPrefs.localSelectionInitialized(context)) BrowserPrefs.localSelectedUrls(context)
        else allSites.mapTo(linkedSetOf()) { it.url }

    fun maybeRunAutomaticBackups(context: Context) {
        val app = context.applicationContext
        Thread { runDueAutomaticBackupsBlocking(app) }.start()
    }

    /** Called by the periodic receiver and by the foreground fallback. */
    fun runDueAutomaticBackupsBlocking(
        context: Context,
        allowGithub: Boolean = true,
        allowLocal: Boolean = true
    ) {
        val app = context.applicationContext
        if (!autoBusy.compareAndSet(false, true)) return
        try {
            val now = System.currentTimeMillis()
            val ghInterval = BrowserPrefs.githubBackupIntervalHours(app) * 60L * 60L * 1000L
            val localInterval = BrowserPrefs.localBackupIntervalHours(app) * 60L * 60L * 1000L
            val ghDue = allowGithub && BrowserPrefs.githubAutoBackup(app) &&
                now - BrowserPrefs.lastGithubBackupAt(app) >= ghInterval && githubConfigComplete(app)
            val localDue = allowLocal && BrowserPrefs.localAutoBackup(app) &&
                now - BrowserPrefs.lastLocalBackupAt(app) >= localInterval
            if (!ghDue && !localDue) return

            val db = BrowserDatabase(app)
            try {
                val all = db.getWebsites()
                if (localDue) {
                    if (saveLocalSnapshot(app, db, selectedLocalUrls(app, all)).ok) {
                        BrowserPrefs.setLastLocalBackupAt(app, System.currentTimeMillis())
                    }
                }
                if (ghDue) {
                    val result = backupGithubSnapshot(app, db, selectedGithubUrls(app, all))
                    if (result.ok) BrowserPrefs.setLastGithubBackupAt(app, System.currentTimeMillis())
                }
            } finally {
                db.close()
            }
        } catch (_: Throwable) {
            // Automatic backups never interrupt current browsing. Manual actions surface detailed errors.
        } finally {
            autoBusy.set(false)
        }
    }

    fun backupGithub(context: Context, callback: (Result) -> Unit) {
        runAsync(callback) {
            val db = BrowserDatabase(context)
            try {
                val all = db.getWebsites()
                val result = backupGithubSnapshot(context, db, selectedGithubUrls(context, all))
                if (result.ok) BrowserPrefs.setLastGithubBackupAt(context, System.currentTimeMillis())
                result
            } finally { db.close() }
        }
    }

    fun backupLocal(context: Context, callback: (Result) -> Unit) {
        runAsync(callback) {
            val db = BrowserDatabase(context)
            try {
                val all = db.getWebsites()
                val result = saveLocalSnapshot(context, db, selectedLocalUrls(context, all))
                if (result.ok) BrowserPrefs.setLastLocalBackupAt(context, System.currentTimeMillis())
                result
            } finally { db.close() }
        }
    }

    fun restoreLocal(context: Context, uri: Uri, callback: (Result) -> Unit) {
        runAsync(callback) {
            withSnapshotFile(context) { snapshot ->
                val input = context.contentResolver.openInputStream(uri) ?: error("无法读取本地备份文件")
                input.use { copySnapshot(it, snapshot, MAX_LOCAL_RESTORE_BYTES) }
                restoreSnapshot(context, snapshot)
            }
        }
    }

    fun testGithub(context: Context, callback: (Result) -> Unit) {
        runAsync(callback) {
            val cfg = githubConfig(context) ?: return@runAsync Result(false, "请先填写 GitHub 用户名、仓库名和 Token。")
            val response = request(
                "https://api.github.com/repos/${encode(cfg.owner)}/${encode(cfg.repo)}",
                "GET",
                cfg.token
            )
            if (response.code in 200..299) Result(true, "GitHub 连接成功 · ${cfg.owner}/${cfg.repo}")
            else Result(false, githubError(response.code, response.body))
        }
    }

    fun restoreGithub(context: Context, callback: (Result) -> Unit) {
        runAsync(callback) {
            val cfg = githubConfig(context) ?: return@runAsync Result(false, "请先填写 GitHub 用户名、仓库名和 Token。")
            withSnapshotFile(context) { snapshot ->
                val result = readGithubFile(cfg, contentUrl(cfg), snapshot)
                if (result.code !in 200..299) return@withSnapshotFile Result(false, githubError(result.code, result.body))
                restoreSnapshot(context, snapshot)
            }
        }
    }

    private fun backupGithubSnapshot(context: Context, db: BrowserDatabase, urls: Set<String>): Result =
        withSnapshotFile(context) { snapshot ->
            snapshot.bufferedWriter(Charsets.UTF_8).use { writeSnapshot(context, db, urls, "github", it) }
            uploadGithub(context, snapshot)
        }

    private fun <T> withSnapshotFile(context: Context, action: (File) -> T): T {
        val snapshot = File.createTempFile("mal-backup-", ".json", context.cacheDir)
        return try { action(snapshot) } finally { snapshot.delete() }
    }

    private fun saveLocalSnapshot(context: Context, db: BrowserDatabase, urls: Set<String>): Result =
        saveToLocalDestination(context) { stream ->
            stream.bufferedWriter(Charsets.UTF_8).use { writeSnapshot(context, db, urls, "local", it) }
        }

    private fun writeSnapshot(context: Context, db: BrowserDatabase, selectedUrls: Set<String>, mode: String, out: java.io.Writer) {
        val sites = db.getWebsites().filter { it.url in selectedUrls }
        val shortcuts = db.getAllShortcuts().filter { it.url in selectedUrls }
        val header = JSONObject().apply {
            put("schema", SCHEMA)
            put("version", 3)
            put("createdAt", System.currentTimeMillis())
            put("appVersion", BuildConfig.VERSION_NAME)
            put("mode", mode)
            put("settings", JSONObject().apply {
                put("startOnHome", BrowserPrefs.startOnHome(context))
                put("desktopMode", BrowserPrefs.desktopMode(context))
                put("webNotifications", BrowserPrefs.webNotifications(context))
                put("keepAlive", BrowserPrefs.keepAlive(context))
                put("avoidCutout", BrowserPrefs.avoidCutout(context))
                put("showStatusBarInShortcut", BrowserPrefs.showStatusBarInShortcut(context))
                put("homeColumns", BrowserPrefs.homeColumns(context))
            })
            put("note", "MAL bookmarks, categories, icons and settings only; excludes website sessions and website databases.")
            put("lastUrl", db.getLastUrl().orEmpty())
            put("categories", JSONArray().apply { db.getCategories().forEach { put(it) } })
 
        }.toString()
        out.write(header, 0, header.length - 1)
        out.write(",\"websites\":[")
        sites.forEachIndexed { i, site ->
            if (i > 0) out.write(",")
            out.write(JSONObject().apply {
                put("title", site.title)
                put("url", site.url)
                put("category", site.category)
                put("createdAt", site.createdAt)
                put("lastOpenedAt", site.lastOpenedAt)
                put("sortOrder", site.sortOrder)
                put("iconBase64", readIconBase64(context, site.iconPath))
            }.toString())
        }
        out.write("],\"shortcuts\":[")
        shortcuts.forEachIndexed { i, shortcut ->
            if (i > 0) out.write(",")
            out.write(JSONObject().apply {
                put("shortcutId", shortcut.shortcutId)
                put("title", shortcut.title)
                put("url", shortcut.url)
                put("displayMode", shortcut.displayMode)
                put("createdAt", shortcut.createdAt)
                put("pinConfirmed", shortcut.pinConfirmed)
                put("iconBase64", readIconBase64(context, shortcut.iconPath))
            }.toString())
        }
        out.write("]}")
    }
    private fun restoreSnapshot(context: Context, snapshot: File): Result {
        val json = BackupJson(snapshot)
        val db = BrowserDatabase(context)
        val icons = File(context.filesDir, "website_icons/restored_${java.util.UUID.randomUUID()}")
        var committed = false
        var restored = 0
        var shortcutRestored = 0
        var settings: JSONObject? = null
        var lastUrl = ""
        var schema = ""
        val restoredUrls = hashSetOf<String>()
        return try {
            db.inTransaction {
                json.visit { name, value ->
                    when (name) {
                        "schema" -> if (value.peek() == JsonToken.STRING) schema = value.nextString() else value.skipValue()
                        "categories" -> BackupJson.forEachItem(value) {
                            if (value.peek() == JsonToken.STRING) {
                                value.nextString().trim().takeIf { it.isNotBlank() }?.let(db::ensureCategory)
                            } else value.skipValue()
                        }
                        "settings" -> settings = BackupJson.readRecord(value, settingsFields)
                        "lastUrl" -> if (value.peek() == JsonToken.STRING) lastUrl = value.nextString() else value.skipValue()
                        "websites" -> BackupJson.forEachItem(value) {
                            val item = BackupJson.readRecord(value, websiteFields) ?: return@forEachItem
                            val url = item.optString("url").trim()
                            if (!url.startsWith("http://") && !url.startsWith("https://")) return@forEachItem
                            val title = item.optString("title").trim().ifBlank { url }
                            val category = item.optString("category").trim().ifBlank { "未分类" }
                            val iconPath = writeIconBase64(icons, item.optString("iconBase64"))
                                ?: db.getWebsiteByUrl(url)?.iconPath
                            db.upsertWebsite(
                                SavedWebsite(
                                    title = title,
                                    url = url,
                                    iconPath = iconPath,
                                    category = category,
                                    createdAt = item.optLong("createdAt", System.currentTimeMillis()),
                                    lastOpenedAt = item.optLong("lastOpenedAt", 0L),
                                    sortOrder = item.optLong("sortOrder", 0L)
                                )
                            )
                            restoredUrls += url
                            restored++
                        }
                        else -> value.skipValue()
                    }
                }
                check(schema == SCHEMA) { "这不是 MAL 浏览器的备份文件" }
                json.visit { name, value ->
                    if (name != "shortcuts") {
                        value.skipValue()
                    } else BackupJson.forEachItem(value) {
                        val item = BackupJson.readRecord(value, shortcutFields) ?: return@forEachItem
                        val shortcutId = item.optString("shortcutId").trim()
                        val url = item.optString("url").trim()
                        if (shortcutId.isBlank() || url !in restoredUrls) return@forEachItem
                        val iconPath = writeIconBase64(icons, item.optString("iconBase64"))
                        db.upsertShortcut(
                            WebsiteShortcut(
                                id = 0,
                                shortcutId = shortcutId,
                                title = item.optString("title").ifBlank { db.getWebsiteByUrl(url)?.title ?: "网页" },
                                url = url,
                                iconPath = iconPath ?: db.getWebsiteByUrl(url)?.iconPath,
                                displayMode = item.optString("displayMode").ifBlank { "fullscreen" },
                                createdAt = item.optLong("createdAt", System.currentTimeMillis()),
                                pinConfirmed = item.optBoolean("pinConfirmed", false)
                            )
                        )
                        shortcutRestored++
                    }
                }
                lastUrl.takeIf { it.startsWith("http://") || it.startsWith("https://") }?.let(db::saveLastUrl)
            }
            committed = true
            settings?.let { settings ->
                BrowserPrefs.setStartOnHome(context, settings.optBoolean("startOnHome", BrowserPrefs.startOnHome(context)))
                BrowserPrefs.setDesktopMode(context, settings.optBoolean("desktopMode", BrowserPrefs.desktopMode(context)))
                BrowserPrefs.setWebNotifications(context, settings.optBoolean("webNotifications", BrowserPrefs.webNotifications(context)))
                BrowserPrefs.setKeepAlive(context, settings.optBoolean("keepAlive", BrowserPrefs.keepAlive(context)))
                if (settings.has("avoidCutout")) BrowserPrefs.setAvoidCutout(context, settings.optBoolean("avoidCutout", BrowserPrefs.avoidCutout(context)))
                BrowserPrefs.setShowStatusBarInShortcut(context, settings.optBoolean("showStatusBarInShortcut", BrowserPrefs.showStatusBarInShortcut(context)))
                BrowserPrefs.setHomeColumns(context, settings.optInt("homeColumns", BrowserPrefs.homeColumns(context)))
            }

            // If the launcher still owns any pinned shortcuts, refresh them against the restored mappings/icons.
            // Android does not allow silently re-pinning shortcuts that the launcher has already removed.
            runCatching { ShortcutManagerHelper.republishKnownShortcuts(context) }

            Result(
                true,
                "恢复完成：$restored 个网页、$shortcutRestored 条桌面快捷方式映射。已有网页会合并更新，不会清除当前网站登录态。",
                restored
            )
        } catch (e: Throwable) {
            Result(false, "恢复失败：${e.message ?: e.javaClass.simpleName}")
        } finally {
            if (!committed) icons.deleteRecursively()
            db.close()
        }
    }

    private fun saveToLocalDestination(context: Context, write: (java.io.OutputStream) -> Unit): Result {
        val tree = BrowserPrefs.localBackupTreeUri(context)
        return if (tree.isNotBlank()) saveToChosenFolder(context, Uri.parse(tree), write) else saveToDownloads(context, write)
    }

    private fun saveToChosenFolder(context: Context, treeUri: Uri, write: (java.io.OutputStream) -> Unit): Result {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val name = "MAL_Backup_$stamp.json"
        return runCatching {
            val resolver = context.contentResolver
            val treeId = DocumentsContract.getTreeDocumentId(treeUri)
            val parent = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeId)
            val fileUri = DocumentsContract.createDocument(resolver, parent, "application/json", name)
                ?: error("系统未允许在所选文件夹创建文件")
            try {
                resolver.openOutputStream(fileUri, "w")?.use(write)
                    ?: error("无法写入所选文件夹")
            } catch (error: Exception) {
                runCatching { DocumentsContract.deleteDocument(resolver, fileUri) }
                throw error
            }
            val label = BrowserPrefs.localBackupTreeLabel(context).ifBlank { "自选文件夹" }
            Result(true, "备份已保存到 $label/$name")
        }.getOrElse {
            Result(false, "保存到自选文件夹失败：${it.message ?: it.javaClass.simpleName}。可重新选择备份位置。")
        }
    }

    private fun saveToDownloads(context: Context, write: (java.io.OutputStream) -> Unit): Result {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val name = "MAL_Backup_$stamp.json"
        return runCatching {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, "application/json")
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/MAL/Backups")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: error("无法创建下载文件")
            try {
                context.contentResolver.openOutputStream(uri)?.use(write)
                    ?: error("无法写入下载文件")
                context.contentResolver.update(
                    uri,
                    ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) },
                    null,
                    null
                )
            } catch (t: Throwable) {
                runCatching { context.contentResolver.delete(uri, null, null) }
                throw t
            }
            Result(true, "备份已保存到 下载/MAL/Backups/$name")
        }.getOrElse { Result(false, "本地备份失败：${it.message ?: it.javaClass.simpleName}") }
    }

    private data class GithubConfig(
        val owner: String,
        val repo: String,
        val branch: String,
        val path: String,
        val token: String
    )

    private fun githubConfigComplete(context: Context): Boolean = githubConfig(context) != null

    private fun githubConfig(context: Context): GithubConfig? {
        val owner = BrowserPrefs.githubOwner(context).trim()
        val repo = BrowserPrefs.githubRepo(context).trim()
        val branch = BrowserPrefs.githubBranch(context).trim().ifBlank { "main" }
        val path = BrowserPrefs.githubPath(context).trim().ifBlank { "mal-backup.json" }
        val token = SecretStore.getGithubToken(context).trim()
        if (owner.isBlank() || repo.isBlank() || token.isBlank()) return null
        return GithubConfig(owner, repo, branch, path, token)
    }

    private fun uploadGithub(context: Context, snapshot: File): Result {
        val cfg = githubConfig(context) ?: return Result(false, "GitHub 配置不完整")
        val size = snapshot.length()
        if (size > MAX_GITHUB_BACKUP_BYTES) return Result(false, "GitHub 备份文件超过 95 MB")

        val endpoint = contentUrl(cfg)
        var sha = ""
        val old = request("$endpoint?ref=${encode(cfg.branch)}", "GET", cfg.token,
            accept = "application/vnd.github.object+json", readSuccess = { input ->
                JsonReader(input.bufferedReader(Charsets.UTF_8)).use { json ->
                    json.beginObject()
                    while (json.hasNext()) {
                        if (json.nextName() == "sha" && json.peek() == JsonToken.STRING) sha = json.nextString()
                        else json.skipValue()
                    }
                    json.endObject()
                }
            })
        if (old.code !in 200..299 && old.code != 404) return Result(false, githubError(old.code, old.body))
        if (old.code in 200..299 && sha.isBlank()) return Result(false, "GitHub 未返回旧备份的 SHA")

        val metadata = JSONObject().apply {
            put("message", "chore: backup MAL browser")
            put("branch", cfg.branch)
            if (sha.isNotBlank()) put("sha", sha)
        }
        val prefix = (metadata.toString().dropLast(1) + ",\"content\":\"").toByteArray(Charsets.UTF_8)
        val suffix = "\"}".toByteArray(Charsets.UTF_8)
        val encodedSize = ((size + 2L) / 3L) * 4L
        val put = request(endpoint, "PUT", cfg.token, bodyLength = prefix.size + encodedSize + suffix.size,
            writeBody = { output ->
                output.write(prefix)
                Base64OutputStream(output, Base64.NO_WRAP or Base64.NO_CLOSE).use { encoded ->
                    snapshot.inputStream().use { input -> input.copyTo(encoded, 64 * 1024) }
                }
                output.write(suffix)
            }, readSuccess = {})
        if (put.code !in 200..299) return Result(false, githubError(put.code, put.body))

        return withSnapshotFile(context) { downloaded ->
            val verify = readGithubFile(cfg, endpoint, downloaded)
            when {
                verify.code !in 200..299 -> Result(false, "GitHub 已写入，但回读校验失败：${githubError(verify.code, verify.body)}")
                !MessageDigest.isEqual(sha256(snapshot), sha256(downloaded)) -> Result(false, "GitHub 回读校验失败，文件摘要不一致")
                else -> Result(true, "GitHub 备份完成，已回读校验 SHA-256 · ${cfg.path}")
            }
        }
    }

    private fun readGithubFile(cfg: GithubConfig, endpoint: String, file: File): HttpResult =
        request("$endpoint?ref=${encode(cfg.branch)}", "GET", cfg.token,
            accept = "application/vnd.github.raw+json",
            readSuccess = { input -> copySnapshot(input, file, MAX_GITHUB_RESTORE_BYTES) })

    private fun contentUrl(cfg: GithubConfig): String {
        val encodedPath = cfg.path.split('/').filter { it.isNotBlank() }.joinToString("/") { encode(it) }
        return "https://api.github.com/repos/${encode(cfg.owner)}/${encode(cfg.repo)}/contents/$encodedPath"
    }

    private data class HttpResult(val code: Int, val body: String)

    private fun request(
        url: String,
        method: String,
        token: String,
        accept: String = "application/vnd.github+json",
        bodyLength: Long = 0,
        writeBody: ((OutputStream) -> Unit)? = null,
        readSuccess: ((InputStream) -> Unit)? = null
    ): HttpResult {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 15000
            readTimeout = 30000
            setRequestProperty("Accept", accept)
            setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            setRequestProperty("User-Agent", "MAL-Browser/${BuildConfig.VERSION_NAME}")
            if (writeBody != null) {
                doOutput = true
                setFixedLengthStreamingMode(bodyLength)
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
        }
        return try {
            if (writeBody != null) connection.outputStream.buffered().use(writeBody)
            val code = connection.responseCode
            val success = code in 200..299
            val stream = if (success) connection.inputStream else connection.errorStream
            val text = stream?.use { input ->
                if (success && readSuccess != null) {
                    readSuccess(input)
                    ""
                } else input.bufferedReader(Charsets.UTF_8).use { reader ->
                    val buffer = CharArray(4096)
                    val count = reader.read(buffer)
                    if (count > 0) String(buffer, 0, count) else ""
                }
            }.orEmpty()
            HttpResult(code, text)
        } finally {
            connection.disconnect()
        }
    }

    private fun githubError(code: Int, body: String): String {
        val message = runCatching { JSONObject(body).optString("message") }.getOrDefault("").ifBlank { "HTTP $code" }
        return when (code) {
            401 -> "GitHub Token 无效或已过期。"
            403 -> "GitHub 拒绝访问：请检查 Token 是否有该仓库 Contents 读写权限。"
            404 -> "找不到仓库/分支/备份文件；若是私有仓库，请检查 Token 权限。"
            409 -> "GitHub 仓库尚未初始化或分支状态冲突。建议先在仓库创建 README。"
            413 -> "GitHub 拒绝上传：备份文件过大。"
            else -> "GitHub $code：$message"
        }
    }

    private fun readIconBase64(context: Context, path: String?): String {
        if (path.isNullOrBlank()) return ""
        val file = File(path).let { if (it.isAbsolute) it else File(context.filesDir, path) }
        if (!file.isFile || file.length() > 2L * 1024L * 1024L) return ""
        return runCatching { Base64.encodeToString(file.readBytes(), Base64.NO_WRAP) }.getOrDefault("")
    }

    private fun writeIconBase64(dir: File, encoded: String): String? {
        if (encoded.isBlank() || encoded.length > 3 * 1024 * 1024) return null
        val bytes = try { Base64.decode(encoded, Base64.DEFAULT) } catch (_: IllegalArgumentException) { return null }
        if (bytes.isEmpty() || bytes.size > 2 * 1024 * 1024) return null
        check(dir.mkdirs() || dir.isDirectory)
        val file = File.createTempFile("icon-", ".png", dir)
        FileOutputStream(file).use { it.write(bytes) }
        return "website_icons/${dir.name}/${file.name}"
    }

    private fun copySnapshot(input: InputStream, file: File, limit: Long) {
        file.outputStream().buffered().use { output ->
            val buffer = ByteArray(64 * 1024)
            var total = 0L
            var nextSpaceCheck = 0L
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                check(total <= limit) { "备份文件超过 ${limit / 1024 / 1024} MB" }
                if (total >= nextSpaceCheck) {
                    check(file.usableSpace > 32L * 1024 * 1024) { "存储空间不足，至少需预留 32 MB" }
                    nextSpaceCheck = total + 4L * 1024 * 1024
                }
                output.write(buffer, 0, read)
            }
        }
    }

    private fun sha256(file: File): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest()
    }

    private fun encode(value: String): String = Uri.encode(value)

    private fun runAsync(callback: (Result) -> Unit, block: () -> Result) {
        Thread {
            val result = runCatching(block).getOrElse { Result(false, it.message ?: it.javaClass.simpleName) }
            android.os.Handler(android.os.Looper.getMainLooper()).post { callback(result) }
        }.start()
    }
}
