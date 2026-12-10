package com.shixu.minibrowser.backup

import android.content.Context
import android.net.Uri
import android.util.Base64
import com.shixu.minibrowser.BuildConfig
import com.shixu.minibrowser.data.BrowserDatabase
import com.shixu.minibrowser.data.SavedWebsite
import com.shixu.minibrowser.data.WebsiteShortcut
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Password-protected, selective website migration.
 * Only page-script-readable cookies and localStorage are portable through this format.
 */
internal object SiteMigrationArchive {
    private const val SCHEMA = "mal-site-migration-v1"
    private const val MAX_ENTRY_BYTES = 16L * 1024L * 1024L
    private const val MAX_TOTAL_BYTES = 48L * 1024L * 1024L
    private const val MAX_SITES = 2000
    private val allowedEntries = setOf("manifest.json", "websites.json", "shortcuts.json", "states.json", "metadata.json")

    data class ImportResult(
        val urls: Set<String>,
        val preferredUrl: String?,
        val websiteCount: Int,
        val shortcutCount: Int,
        val stateCount: Int,
        val cookieCount: Int,
        val localStorageCount: Int,
        val truncatedStorageCount: Int
    )

    fun export(context: Context, selectedUrls: Set<String>, states: JSONArray, output: OutputStream, password: CharArray) {
        val selected = selectedUrls.filter(::isHttpUrl).toCollection(linkedSetOf())
        require(selected.isNotEmpty()) { "没有选择要迁移的网站" }
        require(selected.size <= MAX_SITES) { "一次最多迁移 " + MAX_SITES + " 个网站" }

        val db = BrowserDatabase(context)
        try {
            val websites = db.getWebsites().filter { it.url in selected }
            val shortcuts = db.getAllShortcuts().filter { it.url in selected }
            val manifest = JSONObject().apply {
                put("schema", SCHEMA)
                put("version", 1)
                put("createdAt", System.currentTimeMillis())
                put("appVersion", BuildConfig.VERSION_NAME)
                put("selectedUrls", JSONArray(selected))
                put("preferredUrl", db.getLastUrl()?.takeIf { it in selected }.orEmpty())
                put("note", "Selected MAL website entries, shortcut metadata, script-readable cookies and localStorage only. HttpOnly cookies, IndexedDB, sessionStorage, service workers, Cache Storage, passwords and passkeys are not included.")
            }

            val websiteJson = JSONArray()
            websites.forEach { site ->
                websiteJson.put(JSONObject().apply {
                    put("title", site.title)
                    put("url", site.url)
                    put("category", site.category)
                    put("createdAt", site.createdAt)
                    put("lastOpenedAt", site.lastOpenedAt)
                    put("sortOrder", site.sortOrder)
                    put("iconBase64", readIconBase64(context, site.iconPath))
                })
            }

            val shortcutJson = JSONArray()
            shortcuts.forEach { shortcut ->
                shortcutJson.put(JSONObject().apply {
                    put("shortcutId", shortcut.shortcutId)
                    put("title", shortcut.title)
                    put("url", shortcut.url)
                    put("displayMode", shortcut.displayMode)
                    put("createdAt", shortcut.createdAt)
                    put("pinConfirmed", shortcut.pinConfirmed)
                    put("iconBase64", readIconBase64(context, shortcut.iconPath))
                })
            }

            val safeStates = JSONArray()
            for (i in 0 until states.length()) {
                val state = states.optJSONObject(i) ?: continue
                val url = state.optString("requestedUrl").trim()
                val origin = state.optString("origin").trim()
                if (url !in selected || origin.isBlank() || originOf(url) != origin) continue
                safeStates.put(JSONObject().apply {
                    put("requestedUrl", url)
                    put("origin", origin)
                    put("cookies", state.optString("cookies").take(256 * 1024))
                    put("localStorage", state.optJSONObject("localStorage") ?: JSONObject())
                    put("localStorageTruncated", state.optBoolean("localStorageTruncated"))
                    put("capturedAt", state.optLong("capturedAt", 0L))
                })
            }

            val categories = JSONArray().apply {
                websites.map { it.category }.distinct().forEach { put(it) }
            }
            ZipOutputStream(ArchiveEncryption.writer(output, password)).use { zip ->
                writeEntry(zip, "manifest.json", manifest.toString())
                writeEntry(zip, "websites.json", websiteJson.toString())
                writeEntry(zip, "shortcuts.json", shortcutJson.toString())
                writeEntry(zip, "states.json", safeStates.toString())
                writeEntry(zip, "metadata.json", JSONObject().put("categories", categories).toString())
            }
        } finally {
            db.close()
        }
    }

    fun importArchive(context: Context, input: InputStream, password: CharArray): ImportResult {
        val entries = linkedMapOf<String, String>()
        var totalBytes = 0L
        var entryCount = 0
        ArchiveEncryption.reader(input.buffered(), password).use { decrypted ->
            val zip = ZipInputStream(decrypted)
            try {
                while (true) {
                    val entry = zip.nextEntry ?: break
                    require(!entry.isDirectory && entry.name in allowedEntries) {
                        "迁移包包含不支持的文件：" + entry.name.take(80)
                    }
                    require(++entryCount <= allowedEntries.size) { "迁移包文件数量异常" }
                    require(entry.name !in entries) { "迁移包包含重复文件" }
                    val bytes = ByteArrayOutputStream()
                    val buffer = ByteArray(32 * 1024)
                    var entryBytes = 0L
                    while (true) {
                        val count = zip.read(buffer)
                        if (count < 0) break
                        entryBytes += count
                        totalBytes += count
                        require(entryBytes <= MAX_ENTRY_BYTES && totalBytes <= MAX_TOTAL_BYTES) {
                            "迁移包过大，已停止读取"
                        }
                        bytes.write(buffer, 0, count)
                    }
                    entries[entry.name] = bytes.toString(Charsets.UTF_8.name())
                    zip.closeEntry()
                }
                // ZIP stops at its central directory. Consume the GCM terminator before import.
                val tail = ByteArray(64 * 1024)
                while (decrypted.read(tail) >= 0) Unit
            } finally {
                zip.close()
            }
        }

        require(entries.keys.containsAll(allowedEntries)) { "迁移包内容不完整" }
        val manifest = JSONObject(entries["manifest.json"] ?: error("迁移包缺少清单"))
        check(manifest.optString("schema") == SCHEMA) { "这不是受支持的 MAL 网站迁移包" }
        check(manifest.optInt("version") == 1) { "迁移包版本暂不受支持" }

        val urls = linkedSetOf<String>()
        val urlArray = manifest.optJSONArray("selectedUrls") ?: JSONArray()
        require(urlArray.length() <= MAX_SITES) { "迁移包包含过多网站" }
        for (i in 0 until urlArray.length()) {
            val url = urlArray.optString(i).trim()
            if (isHttpUrl(url)) urls += url
        }
        require(urls.isNotEmpty()) { "迁移包没有可迁移的网站地址" }
        val preferredUrl = manifest.optString("preferredUrl").takeIf { it in urls } ?: urls.firstOrNull()

        val websites = JSONArray(entries["websites.json"] ?: "[]")
        val shortcuts = JSONArray(entries["shortcuts.json"] ?: "[]")
        val states = JSONArray(entries["states.json"] ?: "[]")
        require(websites.length() <= MAX_SITES && shortcuts.length() <= MAX_SITES && states.length() <= MAX_SITES) {
            "迁移包中的网站数量异常"
        }

        val db = BrowserDatabase(context)
        var websiteCount = 0
        var shortcutCount = 0
        var stateCount = 0
        var cookieCount = 0
        var storageCount = 0
        var truncatedStorageCount = 0
        try {
            db.inTransaction {
                val categories = JSONObject(entries["metadata.json"] ?: "{}").optJSONArray("categories") ?: JSONArray()
                for (i in 0 until categories.length()) {
                    categories.optString(i).trim().takeIf { it.isNotBlank() }?.let(db::ensureCategory)
                }
                for (i in 0 until websites.length()) {
                    val item = websites.optJSONObject(i) ?: continue
                    val url = item.optString("url").trim()
                    if (url !in urls) continue
                    val existing = db.getWebsiteByUrl(url)
                    val importedCategory = item.optString("category").trim().ifBlank { "未分类" }
                    val importedIcon = if (existing?.iconPath == null) {
                        writeIconBase64(context, item.optString("iconBase64"), "website_icons")
                    } else null
                    db.upsertWebsite(
                        SavedWebsite(
                            id = existing?.id ?: 0L,
                            title = existing?.title?.takeIf { it.isNotBlank() }
                                ?: item.optString("title").trim().ifBlank { url },
                            url = url,
                            iconPath = existing?.iconPath ?: importedIcon,
                            category = existing?.category?.takeIf { it.isNotBlank() } ?: importedCategory,
                            createdAt = existing?.createdAt ?: item.optLong("createdAt", System.currentTimeMillis()),
                            lastOpenedAt = maxOf(existing?.lastOpenedAt ?: 0L, item.optLong("lastOpenedAt", 0L)),
                            sortOrder = existing?.sortOrder?.takeIf { it > 0L } ?: item.optLong("sortOrder", 0L)
                        )
                    )
                    websiteCount++
                }
            }

            val shortcutsByUrl = db.getAllShortcuts().associateBy { it.url }.toMutableMap()
            for (i in 0 until shortcuts.length()) {
                val item = shortcuts.optJSONObject(i) ?: continue
                val sourceId = item.optString("shortcutId").trim()
                val url = item.optString("url").trim()
                if (sourceId.isBlank() || url !in urls) continue
                val existingByUrl = shortcutsByUrl[url]
                val idCollision = db.getShortcut(sourceId)
                val targetId = when {
                    existingByUrl != null -> existingByUrl.shortcutId
                    idCollision != null && idCollision.url != url -> UUID.randomUUID().toString()
                    else -> sourceId
                }
                val existing = existingByUrl ?: idCollision?.takeIf { it.url == url }
                val importedIcon = if (existing?.iconPath == null) {
                    writeIconBase64(context, item.optString("iconBase64"), "shortcut_icons")
                } else null
                val merged = WebsiteShortcut(
                    id = existing?.id ?: 0L,
                    shortcutId = targetId,
                    title = existing?.title?.takeIf { it.isNotBlank() }
                        ?: item.optString("title").trim().ifBlank { url },
                    url = url,
                    iconPath = existing?.iconPath ?: importedIcon,
                    displayMode = existing?.displayMode ?: item.optString("displayMode").ifBlank { "normal" },
                    createdAt = existing?.createdAt ?: item.optLong("createdAt", System.currentTimeMillis()),
                    // Android launcher pins are device-specific; newly imported records are not pinned.
                    pinConfirmed = existing?.pinConfirmed ?: false
                )
                db.upsertShortcut(merged)
                shortcutsByUrl[url] = merged
                shortcutCount++
            }

            val seenOrigins = mutableSetOf<String>()
            for (i in 0 until states.length()) {
                val state = states.optJSONObject(i) ?: continue
                val url = state.optString("requestedUrl").trim()
                val origin = state.optString("origin").trim()
                if (!isHttpUrl(url) || url !in urls || origin.isBlank() || originOf(url) != origin) continue
                if (!seenOrigins.add(origin)) continue
                val newCookies = state.optString("cookies").take(256 * 1024)
                val newStorage = state.optJSONObject("localStorage") ?: JSONObject()
                val previous = pendingState(context, url)
                val mergedStorage = JSONObject(previous?.optJSONObject("localStorage")?.toString() ?: "{}")
                for (key in newStorage.keys()) mergedStorage.put(key, newStorage.optString(key))
                val mergedState = JSONObject().apply {
                    put("url", url)
                    put("origin", origin)
                    put("cookies", mergeCookies(previous?.optString("cookies").orEmpty(), newCookies))
                    put("localStorage", mergedStorage)
                    put(
                        "localStorageTruncated",
                        state.optBoolean("localStorageTruncated") ||
                            previous?.optBoolean("localStorageTruncated", false).orFalse()
                    )
                    put("cookiesApplied", false)
                    put("localStorageApplied", false)
                    put("capturedAt", state.optLong("capturedAt", 0L))
                }
                val directory = File(context.filesDir, "cefrium_migration_pending")
                check(directory.mkdirs() || directory.isDirectory) { "无法创建迁移暂存目录" }
                val file = pendingFile(context, origin)
                val temporary = File(file.parentFile, file.name + "." + UUID.randomUUID() + ".tmp")
                temporary.writeText(mergedState.toString(), Charsets.UTF_8)
                if (file.exists()) check(file.delete()) { "无法更新网站迁移暂存数据" }
                check(temporary.renameTo(file)) { "无法保存网站迁移数据" }
                stateCount++
                cookieCount += countCookies(newCookies)
                storageCount += newStorage.length()
                if (state.optBoolean("localStorageTruncated")) truncatedStorageCount++
            }
        } finally {
            db.close()
        }

        return ImportResult(
            urls = urls,
            preferredUrl = preferredUrl,
            websiteCount = websiteCount,
            shortcutCount = shortcutCount,
            stateCount = stateCount,
            cookieCount = cookieCount,
            localStorageCount = storageCount,
            truncatedStorageCount = truncatedStorageCount
        )
    }

    fun pendingState(context: Context, url: String): JSONObject? {
        val origin = originOf(url)
        if (origin.isBlank()) return null
        val file = pendingFile(context, origin)
        if (!file.isFile) return null
        return runCatching { JSONObject(file.readText(Charsets.UTF_8)) }.getOrNull()
    }

    fun removePendingState(context: Context, url: String): Boolean {
        val origin = originOf(url)
        if (origin.isBlank()) return true
        val file = pendingFile(context, origin)
        val temporary = File(file.parentFile, file.name + ".tmp")
        return listOf(file, temporary).count { it.exists() && !it.delete() } == 0
    }

    fun markCookiesApplied(context: Context, url: String) = updatePending(context, url, "cookiesApplied")
    fun markLocalStorageApplied(context: Context, url: String) = updatePending(context, url, "localStorageApplied")

    fun originOf(url: String): String {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return ""
        val scheme = uri.scheme?.lowercase() ?: return ""
        val host = uri.host?.lowercase().orEmpty()
        if ((scheme != "http" && scheme != "https") || host.isBlank()) return ""
        val port = uri.port
        val includePort = port >= 0 && !((scheme == "http" && port == 80) || (scheme == "https" && port == 443))
        val authorityHost = if (host.contains(':') && !host.startsWith("[")) "[" + host + "]" else host
        return scheme + "://" + authorityHost + if (includePort) ":" + port else ""
    }

    private fun updatePending(context: Context, url: String, field: String) {
        val origin = originOf(url)
        if (origin.isBlank()) return
        val file = pendingFile(context, origin)
        if (!file.isFile) return
        runCatching {
            val state = JSONObject(file.readText(Charsets.UTF_8))
            state.put(field, true)
            if (state.optBoolean("cookiesApplied") && state.optBoolean("localStorageApplied")) {
                file.delete()
            } else {
                val temporary = File(file.parentFile, file.name + ".tmp")
                temporary.writeText(state.toString(), Charsets.UTF_8)
                if (file.exists()) file.delete()
                temporary.renameTo(file)
            }
        }
    }

    private fun pendingFile(context: Context, origin: String): File {
        val digest = MessageDigest.getInstance("SHA-256").digest(origin.toByteArray(Charsets.UTF_8))
        val name = digest.joinToString("") { "%02x".format(it) } + ".json"
        return File(File(context.filesDir, "cefrium_migration_pending"), name)
    }

    private fun isHttpUrl(url: String): Boolean = runCatching {
        val uri = Uri.parse(url)
        (uri.scheme.equals("http", true) || uri.scheme.equals("https", true)) &&
            !uri.host.isNullOrBlank() && uri.encodedAuthority?.contains('@') != true
    }.getOrDefault(false)

    private fun countCookies(value: String): Int =
        value.split(';').count { it.substringBefore('=').trim().isNotBlank() }

    private fun mergeCookies(first: String, second: String): String {
        val values = linkedMapOf<String, String>()
        (first + ";" + second).split(';').forEach { part ->
            val clean = part.trim()
            val separator = clean.indexOf('=')
            if (separator > 0) {
                val name = clean.substring(0, separator).trim()
                if (name.isNotBlank()) values[name] = clean.substring(separator + 1).trim()
            }
        }
        return values.entries.joinToString("; ") { it.key + "=" + it.value }
    }

    private fun Boolean?.orFalse(): Boolean = this ?: false

    private fun writeEntry(zip: ZipOutputStream, name: String, value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        require(bytes.size <= MAX_ENTRY_BYTES) { "迁移数据过大：" + name }
        zip.putNextEntry(ZipEntry(name))
        zip.write(bytes)
        zip.closeEntry()
    }

    private fun readIconBase64(context: Context, path: String?): String {
        if (path.isNullOrBlank()) return ""
        val file = File(path).let { if (it.isAbsolute) it else File(context.filesDir, path) }
        if (!file.isFile || file.length() > 2L * 1024L * 1024L) return ""
        return runCatching { Base64.encodeToString(file.readBytes(), Base64.NO_WRAP) }.getOrDefault("")
    }

    private fun writeIconBase64(context: Context, encoded: String, folder: String): String? {
        if (encoded.isBlank() || encoded.length > 3 * 1024 * 1024) return null
        val bytes = try { Base64.decode(encoded, Base64.DEFAULT) } catch (_: IllegalArgumentException) { return null }
        if (bytes.isEmpty() || bytes.size > 2 * 1024 * 1024) return null
        val directory = File(context.filesDir, folder)
        if (!directory.mkdirs() && !directory.isDirectory) return null
        val file = File(directory, "migration_" + UUID.randomUUID() + ".png")
        return runCatching {
            FileOutputStream(file).use { it.write(bytes) }
            file.relativeTo(context.filesDir).path
        }.getOrNull()
    }
}
