package com.shixu.minibrowser

import android.content.Context
import android.net.Uri
import android.webkit.MimeTypeMap
import android.util.Log
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import com.cefrium.CefriumContentRequest
import com.cefrium.CefriumContentResponse
import com.cefrium.CefriumContentServer
import com.cefrium.CefriumProfile
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.util.UUID
import java.util.zip.ZipFile

internal class LocalSites(private val root: File) {
    constructor(context: Context) : this(File(context.filesDir, "local_sites"))
    private val hostPattern = Regex("[0-9a-f-]{36}(?:\\.mal|-mal)\\.invalid")

    fun isLocalUrl(url: String): Boolean = runCatching {
        hostPattern.matches(Uri.parse(url).host.orEmpty())
    }.getOrDefault(false)

    fun hasEntry(url: String): Boolean = runCatching {
        val uri = Uri.parse(url)
        val host = uri.host.orEmpty()
        if (!hostPattern.matches(host)) return false
        val id = host.substringBefore('.').removeSuffix("-mal")
        val base = root.canonicalFile
        val folder = File(base, id).canonicalFile
        if (!folder.isDirectory || folder.parentFile != base) return false
        val relative = uri.path.orEmpty().trim('/')
        val requested = File(folder, relative).canonicalFile
        val file = if (requested.isDirectory) File(requested, "index.html").canonicalFile else requested
        file.isFile && file.path.startsWith(folder.path + File.separator)
    }.getOrDefault(false)

    fun identity(url: String, fallback: String): LocalIdentity.Info? {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return null
        val host = uri.host.orEmpty()
        if (!hostPattern.matches(host)) return null
        val id = host.substringBefore('.').removeSuffix("-mal")
        val base = runCatching { root.canonicalFile }.getOrNull() ?: return null
        val folder = runCatching { File(root, id).canonicalFile }.getOrNull() ?: return null
        if (!folder.isDirectory || !folder.path.startsWith(base.path + File.separator)) return null
        val relative = Uri.decode(uri.encodedPath.orEmpty()).trimStart('/').ifBlank { "index.html" }
        val entry = runCatching { File(folder, relative).canonicalFile }.getOrNull() ?: return null
        if (!entry.isFile || !entry.path.startsWith(folder.path + File.separator)) return null
        val relativeEntry = entry.relativeTo(folder).invariantSeparatorsPath
        return runCatching {
            LocalIdentity.read(folder, relativeEntry, fallback).copy(
                rootPath = folder.absolutePath,
                entryPath = relativeEntry
            )
        }.getOrNull()
    }

    fun assetUrl(pageUrl: String, asset: File): String? {
        val uri = runCatching { Uri.parse(pageUrl) }.getOrNull() ?: return null
        val host = uri.host.orEmpty()
        if (!hostPattern.matches(host)) return null
        val id = host.substringBefore('.').removeSuffix("-mal")
        val folder = runCatching { File(root, id).canonicalFile }.getOrNull() ?: return null
        val file = runCatching { asset.canonicalFile }.getOrNull() ?: return null
        if (!file.isFile || !file.path.startsWith(folder.path + File.separator)) return null
        val relative = file.relativeTo(folder).invariantSeparatorsPath
        return uri.buildUpon().encodedPath("/" + Uri.encode(relative, "/")).build().toString()
    }

    /** Register all previously imported origins before the first Chromium browser is created. */
    fun registerAllCefrium(profile: CefriumProfile) {
        root.listFiles()?.asSequence()
            ?.filter { it.isDirectory }
            ?.take(5000)
            ?.forEach { folder ->
                val id = folder.name
                if (runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false)) {
                    registerCefrium(profile, "https://" + id + "-mal.invalid/")
                    registerCefrium(profile, "https://" + id + ".mal.invalid/")
                }
            }
    }

    /**
     * Register an imported site as a real HTTPS origin in Cefrium's profile.
     * Subresources and service workers remain on the same origin; no localhost socket is needed.
     */
    fun registerCefrium(profile: CefriumProfile, url: String): Boolean {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return true
        val host = uri.host.orEmpty()
        if (!hostPattern.matches(host)) return true
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        val id = host.substringBefore('.').removeSuffix("-mal")
        if (runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false).not()) return false
        val base = runCatching { root.canonicalFile }.getOrNull() ?: return false
        val folder = runCatching { File(root, id).canonicalFile }.getOrNull() ?: return false
        if (!folder.isDirectory || !folder.path.startsWith(base.path + File.separator)) return false

        val origin = "https://" + host
        val key = profile.name + "|" + origin
        if (!registeredCefriumOrigins.add(key)) return true
        val registered = runCatching {
            profile.registerContentServer(origin, CefriumLocalSiteServer(folder))
        }.isSuccess
        if (!registered) registeredCefriumOrigins.remove(key)
        return registered
    }

    enum class ImportMode { AUTO, HTML, ZIP }

    data class ImportSource(
        val path: String,
        val isDirectory: Boolean = false,
        val openStream: (() -> InputStream)? = null
    )

    data class Imported(
        val folder: File,
        val entries: List<String>,
        val sourceBytes: Long = 0L
    ) {
        // Preserve relative paths. Only auto-select a nested index when unambiguous.
        fun preferredEntry(): String? {
            val indexes = entries.filter {
                val name = it.substringAfterLast('/')
                name.equals("index.html", true) || name.equals("index.htm", true)
            }
            return indexes.firstOrNull { '/' !in it } ?: indexes.singleOrNull() ?: entries.singleOrNull()
        }

        fun url(entry: String): String = Uri.Builder().scheme("https")
            .authority(folder.name + "-mal.invalid").path("/" + entry).build().toString()
    }

    fun import(input: InputStream, name: String, progress: (Long) -> Unit = {}): Imported =
        import(input, name, ImportMode.AUTO, progress)

    /**
     * Spool the selected document first, then use ZipFile so the central directory,
     * entry sizes and CRC metadata are available before a site is committed.
     */
    fun import(
        input: InputStream,
        name: String,
        mode: ImportMode,
        progress: (Long) -> Unit = {}
    ): Imported {
        check(root.mkdirs() || root.isDirectory) { "无法创建本地网站目录" }
        val staging = File(root, ".staging")
        check(staging.mkdirs() || staging.isDirectory) { "无法创建导入暂存目录" }
        val source = File(staging, UUID.randomUUID().toString() + ".source")
        try {
            var received = 0L
            source.outputStream().buffered().use { output ->
                val buffer = ByteArray(64 * 1024)
                var nextReport = 0L
                while (true) {
                    if (Thread.currentThread().isInterrupted) {
                        throw java.io.InterruptedIOException("导入已取消")
                    }
                    val count = input.read(buffer)
                    if (count < 0) break
                    received += count
                    require(received <= MAX_IMPORT_BYTES) { "单次导入上限为 1 GB" }
                    output.write(buffer, 0, count)
                    if (received >= nextReport) {
                        require(staging.usableSpace > 32L * 1024 * 1024) { "手机可用空间不足，请至少预留 32 MB" }
                        progress(received)
                        nextReport = received + 4L * 1024 * 1024
                    }
                }
            }
            require(received > 0L) { "所选文件为空" }

            val header = ByteArray(4)
            val headerCount = source.inputStream().use { it.read(header) }
            val isZip = headerCount >= 2 && header[0] == 0x50.toByte() && header[1] == 0x4b.toByte()
            when (mode) {
                ImportMode.ZIP -> require(isZip) { "所选文件不是有效 ZIP 压缩包" }
                ImportMode.HTML -> require(!isZip) { "这里需要选择单个 HTML 文件；完整网站请使用 ZIP 或文件夹导入" }
                ImportMode.AUTO -> Unit
            }

            val folder = File(root, UUID.randomUUID().toString())
            check(folder.mkdirs()) { "无法创建本地网站目录" }
            try {
                if (isZip) {
                    extractZip(source, folder, progress)
                    flattenSingleRootDirectory(folder)
                } else {
                    val prefix = ByteArray(4096)
                    val prefixCount = source.inputStream().use { it.read(prefix) }.coerceAtLeast(0)
                    val fragment = String(prefix, 0, prefixCount, Charsets.UTF_8)
                    val looksLikeHtml = name.endsWith(".html", true) ||
                        name.endsWith(".htm", true) ||
                        Regex("""(?is)<(?:!doctype\s+html|html|head|body)\b""").containsMatchIn(fragment)
                    require(mode != ImportMode.ZIP && looksLikeHtml) { "请选择 HTML 文件或完整 ZIP 网站包" }
                    source.copyTo(File(folder, "index.html"))
                    progress(File(folder, "index.html").length())
                }

                val entries = collectHtmlEntries(folder)
                require(entries.isNotEmpty()) { "没有找到 HTML 入口" }
                // Android's Log methods are not mocked in local JVM unit tests.
                runCatching {
                    Log.i("MALLocalSite", "Import staged: id=" + folder.name +
                        ", files=" + folder.walkTopDown().count { it.isFile } + ", html=" + entries.size)
                }
                return Imported(folder, entries, received)
            } catch (error: Exception) {
                folder.deleteRecursively()
                throw error
            }
        } finally {
            source.delete()
            if (staging.listFiles().isNullOrEmpty()) staging.delete()
        }
    }

    /**
     * Import an already-unpacked folder selected through the Storage Access Framework.
     * Paths are kept relative to the selected directory and validated before writing.
     */
    fun importDirectory(
        sources: List<ImportSource>,
        progress: (Long) -> Unit = {}
    ): Imported {
        check(root.mkdirs() || root.isDirectory) { "无法创建本地网站目录" }
        require(sources.size <= MAX_IMPORT_ENTRIES) { "文件夹内文件数量过多（最多 8192 项）" }
        val folder = File(root, UUID.randomUUID().toString())
        check(folder.mkdirs()) { "无法创建本地网站目录" }
        try {
            var bytes = 0L
            var nextReport = 0L
            for (source in sources) {
                if (Thread.currentThread().isInterrupted) {
                    throw java.io.InterruptedIOException("导入已取消")
                }
                val relative = safeRelativePath(source.path)
                if (relative.isBlank() || isArchiveMetadata(relative)) continue
                val target = File(folder, relative).canonicalFile
                require(target.path.startsWith(folder.canonicalPath + File.separator)) { "文件路径越界" }
                if (source.isDirectory) {
                    require(target.mkdirs() || target.isDirectory) { "无法创建文件夹：" + relative }
                } else {
                    val parent = target.parentFile ?: error("文件路径无效：" + relative)
                    require(parent.mkdirs() || parent.isDirectory) { "无法创建文件夹：" + relative }
                    require(target.createNewFile()) { "文件夹中存在重复文件：" + relative }
                    val stream = source.openStream?.invoke() ?: error("无法读取文件：" + relative)
                    stream.use { input ->
                        target.outputStream().buffered().use { output ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                if (Thread.currentThread().isInterrupted) {
                                    throw java.io.InterruptedIOException("导入已取消")
                                }
                                val count = input.read(buffer)
                                if (count < 0) break
                                bytes += count
                                require(bytes <= MAX_IMPORT_BYTES) { "单次导入上限为 1 GB" }
                                output.write(buffer, 0, count)
                                if (bytes >= nextReport) {
                                    require(folder.usableSpace > 32L * 1024 * 1024) { "手机可用空间不足，请至少预留 32 MB" }
                                    progress(bytes)
                                    nextReport = bytes + 4L * 1024 * 1024
                                }
                            }
                        }
                    }
                }
                progress(bytes)
            }
            val entries = collectHtmlEntries(folder)
            require(entries.isNotEmpty()) { "所选文件夹中没有找到 HTML 入口，请选择网站根目录" }
            // Keep diagnostics best-effort so import logic remains JVM-testable.
            runCatching {
                Log.i("MALLocalSite", "Directory import staged: id=" + folder.name +
                    ", files=" + folder.walkTopDown().count { it.isFile } + ", html=" + entries.size)
            }
            return Imported(folder, entries, bytes)
        } catch (error: Exception) {
            folder.deleteRecursively()
            throw error
        }
    }

    private fun extractZip(archiveFile: File, folder: File, progress: (Long) -> Unit) {
        var bytes = 0L
        var nextReport = 0L
        var count = 0
        ZipFile(archiveFile, Charsets.UTF_8).use { archive ->
            val entries = archive.entries()
            while (entries.hasMoreElements()) {
                if (Thread.currentThread().isInterrupted) {
                    throw java.io.InterruptedIOException("导入已取消")
                }
                val entry = entries.nextElement()
                require(++count <= MAX_IMPORT_ENTRIES) { "压缩包文件数过多（最多 8192 项）" }
                val relative = safeRelativePath(entry.name)
                if (relative.isBlank() || isArchiveMetadata(relative)) continue
                val target = File(folder, relative).canonicalFile
                require(target.path.startsWith(folder.canonicalPath + File.separator)) { "压缩包包含越界文件路径" }
                if (entry.isDirectory) {
                    require(target.mkdirs() || target.isDirectory) { "无法创建压缩包目录：" + relative }
                    continue
                }
                val parent = target.parentFile ?: error("压缩包文件路径无效：" + relative)
                require(parent.mkdirs() || parent.isDirectory) { "无法创建压缩包目录：" + relative }
                require(!target.exists() && target.createNewFile()) { "压缩包包含重复文件：" + relative }
                if (entry.size > 0L) {
                    require(entry.size <= MAX_IMPORT_BYTES && bytes + entry.size <= MAX_IMPORT_BYTES) {
                        "解压后的文件总量超过 1 GB"
                    }
                }
                archive.getInputStream(entry).use { input ->
                    target.outputStream().buffered().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            bytes += read
                            require(bytes <= MAX_IMPORT_BYTES) { "解压后的文件总量超过 1 GB" }
                            output.write(buffer, 0, read)
                            if (bytes >= nextReport) {
                                require(folder.usableSpace > 32L * 1024 * 1024) { "手机可用空间不足，请至少预留 32 MB" }
                                progress(bytes)
                                nextReport = bytes + 4L * 1024 * 1024
                            }
                        }
                    }
                }
            }
        }
        progress(bytes)
    }

    private fun safeRelativePath(raw: String): String {
        val normalized = raw.replace('\\', '/')
        require(normalized.length <= MAX_IMPORT_PATH_LENGTH) { "文件路径过长" }
        require(!normalized.startsWith("/") && !Regex("^[A-Za-z]:").containsMatchIn(normalized)) {
            "压缩包包含绝对路径"
        }
        val parts = normalized.split('/').filter { it.isNotEmpty() && it != "." }
        require(parts.none { part -> part == ".." || part.any { it.code == 0 } }) {
            "压缩包包含不安全的文件路径"
        }
        require(parts.size <= MAX_IMPORT_DEPTH) { "文件夹层级过深" }
        return parts.joinToString("/")
    }

    private fun isArchiveMetadata(path: String): Boolean =
        path == "__MACOSX" || path.startsWith("__MACOSX/") ||
            path.substringAfterLast('/') == ".DS_Store" ||
            path.substringAfterLast('/') == "Thumbs.db"

    /** A ZIP with one wrapper directory is treated as the website root. */
    private fun flattenSingleRootDirectory(folder: File) {
        val children = folder.listFiles()?.filterNot {
            it.name == "__MACOSX" || it.name == ".DS_Store" || it.name == "Thumbs.db"
        } ?: return
        if (children.size != 1 || !children.single().isDirectory) return
        val wrapper = children.single()
        wrapper.listFiles().orEmpty().forEach { child ->
            val destination = File(folder, child.name)
            require(!destination.exists()) { "ZIP 根目录中存在重复文件名" }
            val moved = child.renameTo(destination)
            if (!moved) {
                if (child.isDirectory) child.copyRecursively(destination, overwrite = false)
                else child.copyTo(destination, overwrite = false)
                child.deleteRecursively()
            }
        }
        wrapper.deleteRecursively()
    }

    private fun collectHtmlEntries(folder: File): List<String> =
        folder.walkTopDown()
            .filter { it.isFile && (it.extension.equals("html", true) || it.extension.equals("htm", true)) }
            .map { it.relativeTo(folder).invariantSeparatorsPath }
            .filterNot(::isArchiveMetadata)
            .sortedWith(
                compareBy<String> {
                    val fileName = it.substringAfterLast('/').lowercase()
                    when {
                        '/' !in it && fileName == "index.html" -> 0
                        '/' !in it && fileName == "index.htm" -> 1
                        fileName == "index.html" -> 2
                        fileName == "index.htm" -> 3
                        else -> 4
                    }
                }.thenBy { it.count { character -> character == '/' } }
                    .thenBy { it.length }
                    .thenBy { it.lowercase() }
            )
            .toList()

    fun exportFolder(id: String, output: java.io.OutputStream) {
        require(UUID.fromString(id).toString() == id)
        val folder = File(root, id)
        require(folder.isDirectory) { "本地网页文件不存在" }
        val buffer = ByteArray(64 * 1024)
        java.util.zip.ZipOutputStream(output.buffered()).use { zip ->
            zip.setLevel(java.util.zip.Deflater.BEST_SPEED)
            folder.walkTopDown().filter { it.isFile }.forEach { file ->
                zip.putNextEntry(java.util.zip.ZipEntry(file.relativeTo(folder).invariantSeparatorsPath))
                file.inputStream().use { input ->
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        zip.write(buffer, 0, count)
                    }
                }
                zip.closeEntry()
            }
        }
    }

    fun response(request: WebResourceRequest): WebResourceResponse? {
        val uri = request.url
        val host = uri.host ?: return null
        if (!hostPattern.matches(host)) return null
        fun missing() = WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", emptyMap(), null)
        val folder = File(root, host.substringBefore('.').removeSuffix("-mal"))
        val file = File(folder, uri.path.orEmpty().trimStart('/')).canonicalFile
        if (!file.path.startsWith(folder.canonicalPath + File.separator) || !file.isFile) return missing()
        val mime = when (file.extension.lowercase()) {
            "js", "mjs", "cjs" -> "application/javascript"
            "css" -> "text/css"
            "html", "htm" -> "text/html"
            "json" -> "application/json"
            "webmanifest" -> "application/manifest+json"
            "wasm" -> "application/wasm"
            "svg" -> "image/svg+xml"
            else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase()) ?: "application/octet-stream"
        }
        val size = file.length()
        val headers = mutableMapOf("Accept-Ranges" to "bytes", "Content-Length" to size.toString())
        val headOnly = request.method == "HEAD"
        val rangeHeader = request.requestHeaders.entries.firstOrNull { it.key.equals("Range", ignoreCase = true) }?.value
        val range = rangeHeader?.let(::parseRange)
        if (range == null || headOnly) {
            return runCatching {
                WebResourceResponse(mime, null, 200, "OK", headers, if (headOnly) null else file.inputStream())
            }.getOrElse { missing() }
        }
        val start = range.first ?: (size - checkNotNull(range.second)).coerceAtLeast(0)
        val end = (if (range.first == null) size - 1 else range.second ?: size - 1).coerceAtMost(size - 1)
        if (start > end || (range.first == null && range.second == 0L)) {
            headers["Content-Range"] = "bytes */$size"
            headers["Content-Length"] = "0"
            return WebResourceResponse(mime, null, 416, "Range Not Satisfiable", headers, null)
        }
        val length = end - start + 1
        headers["Content-Range"] = "bytes $start-$end/$size"
        headers["Content-Length"] = length.toString()
        return runCatching {
            val input = file.inputStream()
            try {
                input.channel.position(start)
                WebResourceResponse(mime, null, 206, "Partial Content", headers, RangeInput(input, length))
            } catch (error: Exception) {
                input.close()
                throw error
            }
        }.getOrElse { missing() }
    }

    private class CefriumLocalSiteServer(folder: File) : CefriumContentServer {
        private val base = folder.canonicalFile
        private val basePrefix = base.path + File.separator

        override fun serve(request: CefriumContentRequest): CefriumContentResponse {
            val encodedPath = request.path.orEmpty().substringBefore('?').substringBefore('#')
            val decoded = runCatching { Uri.decode(encodedPath) }.getOrNull() ?: return notFound("invalid URL encoding")
            val raw = decoded.replace('\\', '/').trimStart('/')
            val trimmed = raw.trimEnd('/')
            val relative = if (trimmed.isBlank()) "index.html" else trimmed
            val parts = relative.split('/')
            if (relative.length > 2048 || relative.any { it.code == 0 } ||
                parts.any { it.isBlank() || it == "." || it == ".." }
            ) return notFound("unsafe path: " + relative)

            val candidate = runCatching { File(base, relative).canonicalFile }.getOrNull()
                ?: return notFound("cannot resolve path: " + relative)
            val file = if (candidate.isDirectory) File(candidate, "index.html").canonicalFile else candidate
            if (!file.isFile || !file.path.startsWith(basePrefix)) return notFound("missing or out-of-root file: " + relative)

            val extension = file.extension.lowercase()
            val mime = when (extension) {
                "js", "mjs", "cjs" -> "application/javascript"
                "css" -> "text/css"
                "html", "htm" -> "text/html"
                "json" -> "application/json"
            "webmanifest" -> "application/manifest+json"
                "wasm" -> "application/wasm"
                "svg" -> "image/svg+xml"
                "mp4", "m4v" -> "video/mp4"
                "webm" -> "video/webm"
                "mp3" -> "audio/mpeg"
                "ogg", "oga" -> "audio/ogg"
                "woff" -> "font/woff"
                "woff2" -> "font/woff2"
                else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: "application/octet-stream"
            }
            val size = file.length()
            runCatching {
                Log.v("MALLocalSite", request.method + " /" + relative + " -> 200 (" + mime + ", " + size + " bytes)")
            }
            val rangeHeader = runCatching { request.getHeader("Range") }.getOrNull()?.takeIf { it.isNotBlank() }
                ?: runCatching {
                    request.headers?.entries?.firstOrNull { it.key.equals("Range", ignoreCase = true) }?.value
                }.getOrNull()
            val range = rangeHeader?.let(::parseRange)
            val headOnly = request.method.equals("HEAD", ignoreCase = true)

            if (range == null || headOnly) {
                val stream = if (headOnly) ByteArrayInputStream(ByteArray(0)) else file.inputStream()
                return contentResponse(mime, stream, size)
            }

            val start = range.first ?: (size - checkNotNull(range.second)).coerceAtLeast(0)
            val end = (if (range.first == null) size - 1 else range.second ?: size - 1).coerceAtMost(size - 1)
            if (start > end || (range.first == null && range.second == 0L)) {
                return CefriumContentResponse(mime, ByteArrayInputStream(ByteArray(0)))
                    .setStatus(416, "Range Not Satisfiable")
                    .setContentLength(0)
                    .setHeader("Accept-Ranges", "bytes")
                    .setHeader("Content-Range", "bytes */" + size)
            }

            val length = end - start + 1
            val input = file.inputStream()
            return try {
                input.channel.position(start)
                contentResponse(mime, RangeInput(input, length), length)
                    .setStatus(206, "Partial Content")
                    .setHeader("Content-Range", "bytes " + start + "-" + end + "/" + size)
            } catch (error: Exception) {
                runCatching { input.close() }
                notFound()
            }
        }

        private fun contentResponse(mime: String, input: InputStream, length: Long): CefriumContentResponse {
            val response = CefriumContentResponse(mime, input)
                .setContentLength(length)
                .setHeader("Cache-Control", "no-store")
                .setHeader("Accept-Ranges", "bytes")
            if (mime.startsWith("text/") || mime.contains("javascript") || mime.contains("json") || mime == "application/manifest+json") {
                response.setCharset("utf-8")
            }
            return response
        }

        private fun parseRange(header: String): Pair<Long?, Long?>? {
            if (!header.startsWith("bytes=", ignoreCase = true) || header.length > 64) return null
            val parts = header.substring(6).trim().split('-', limit = 2)
            if (parts.size != 2 || parts.all { it.isEmpty() }) return null
            if (parts.any { part -> part.any { it !in '0'..'9' } }) return null
            val start = parts[0].toLongOrNull() ?: if (parts[0].isEmpty()) null else Long.MAX_VALUE
            val end = parts[1].toLongOrNull() ?: if (parts[1].isEmpty()) null else Long.MAX_VALUE
            return start to end
        }

        private fun notFound(reason: String = "not found"): CefriumContentResponse {
            runCatching { Log.w("MALLocalSite", "404 " + reason) }
            return CefriumContentResponse("text/plain", ByteArrayInputStream(ByteArray(0)))
                .setStatus(404, "Not Found")
                .setCharset("utf-8")
        }
    }

    private fun parseRange(header: String): Pair<Long?, Long?>? {
        if (!header.startsWith("bytes=", ignoreCase = true) || header.length > 64) return null
        val parts = header.substring(6).trim().split('-', limit = 2)
        if (parts.size != 2 || parts.all { it.isEmpty() }) return null
        if (parts.any { part -> part.any { it !in '0'..'9' } }) return null
        val start = parts[0].toLongOrNull() ?: if (parts[0].isEmpty()) null else Long.MAX_VALUE
        val end = parts[1].toLongOrNull() ?: if (parts[1].isEmpty()) null else Long.MAX_VALUE
        return start to end
    }

    companion object {
        private const val MAX_IMPORT_BYTES = 1024L * 1024L * 1024L
        private const val MAX_IMPORT_ENTRIES = 8192
        private const val MAX_IMPORT_PATH_LENGTH = 2048
        private const val MAX_IMPORT_DEPTH = 64
        private val registeredCefriumOrigins = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    }

    private class RangeInput(input: InputStream, private var remaining: Long) : FilterInputStream(input) {
        override fun read(): Int {
            if (remaining == 0L) return -1
            return super.read().also { if (it >= 0) remaining-- }
        }

        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (remaining == 0L) return -1
            return super.read(bytes, offset, minOf(length.toLong(), remaining).toInt())
                .also { if (it > 0) remaining -= it }
        }

        override fun available(): Int = minOf(super.available().toLong(), remaining).toInt()
        override fun skip(count: Long): Long =
            super.skip(count.coerceIn(0, remaining)).also { remaining -= it }
    }
}
