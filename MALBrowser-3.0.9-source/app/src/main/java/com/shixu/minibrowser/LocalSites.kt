package com.shixu.minibrowser

import android.content.Context
import android.net.Uri
import android.webkit.MimeTypeMap
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import com.cefrium.CefriumContentRequest
import com.cefrium.CefriumContentResponse
import com.cefrium.CefriumContentServer
import com.cefrium.CefriumProfile
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.util.UUID
import java.util.zip.ZipInputStream

internal class LocalSites(private val root: File) {
    constructor(context: Context) : this(File(context.filesDir, "local_sites"))
    private val hostPattern = Regex("[0-9a-f-]{36}(?:\\.mal|-mal)\\.invalid")

    fun isLocalUrl(url: String): Boolean = runCatching {
        hostPattern.matches(Uri.parse(url).host.orEmpty())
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

    data class Imported(val folder: File, val entries: List<String>) {
        fun url(entry: String): String = Uri.Builder().scheme("https")
            .authority(folder.name + "-mal.invalid").path("/" + entry).build().toString()
    }

    fun import(input: InputStream, name: String, progress: (Long) -> Unit = {}): Imported {
        val folder = File(root, UUID.randomUUID().toString())
        check(folder.mkdirs())
        val htmlEntries = mutableListOf<String>()
        var bytes = 0L
        val buffer = ByteArray(64 * 1024)
        var nextReport = 0L
        fun checkpoint() {
            if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException("导入已取消")
            if (bytes >= nextReport) {
                require(folder.usableSpace > 32L * 1024 * 1024) { "手机可用空间不足，请至少预留 32 MB" }
                nextReport = bytes + 4L * 1024 * 1024
                progress(bytes)
            }
        }
        fun copy(stream: InputStream, target: File) {
            check(target.parentFile!!.mkdirs() || target.parentFile!!.isDirectory)
            check(target.createNewFile()) { "压缩包包含重复文件" }
            if (target.extension.equals("html", true) || target.extension.equals("htm", true)) {
                val path = target.relativeTo(folder).invariantSeparatorsPath
                if (!path.startsWith("__MACOSX/")) htmlEntries.add(path)
            }
            target.outputStream().buffered().use { out ->
                checkpoint()
                while (true) {
                    val n = stream.read(buffer)
                    if (n < 0) break
                    bytes += n
                    require(bytes <= 1024L * 1024 * 1024) { "单次导入上限为 1 GB" }
                    checkpoint()
                    out.write(buffer, 0, n)
                }
            }
        }
        try {
            BufferedInputStream(input).use { stream ->
                stream.mark(4)
                val zip = stream.read() == 0x50 && stream.read() == 0x4b
                stream.reset()
                if (zip) ZipInputStream(stream).use { archive ->
                    var count = 0
                    while (true) {
                        val entry = archive.nextEntry ?: break
                        require(++count <= 8192) { "压缩包文件数过多" }
                        val path = entry.name.replace('\\', '/')
                        require(path.length <= 2048 && path.count { it == '/' } <= 64) { "文件夹层级或名称过长" }
                        require(!path.startsWith("/") && ".." !in path.split('/')) { "文件路径无效" }
                        val target = File(folder, path).canonicalFile
                        require(target.path.startsWith(folder.canonicalPath + File.separator))
                        if (entry.isDirectory) {
                            require(archive.read() == -1) { "ZIP 目录条目包含文件内容" }
                        } else copy(archive, target)
                    }
                } else {
                    stream.mark(4096)
                    val sniff = ByteArray(4096)
                    val count = stream.read(sniff)
                    stream.reset()
                    val fragment = String(sniff, 0, maxOf(count, 0), Charsets.UTF_8)
                    require(name.endsWith(".html", true) || name.endsWith(".htm", true) ||
                        listOf("<html", "<!doctype html", "<head", "<title").any { fragment.contains(it, true) }) { "请选择 HTML 或 ZIP 文件" }
                    copy(stream, File(folder, "index.html"))
                }
            }
            val entries = htmlEntries.sortedWith(compareBy<String> { !it.substringAfterLast('/').equals("index.html", true) }.thenBy { it.length }).toList()
            require(entries.isNotEmpty()) { "没有找到 HTML 入口" }
            return Imported(folder, entries)
        } catch (error: Exception) {
            folder.deleteRecursively()
            throw error
        }
    }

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
            "js", "mjs" -> "application/javascript"
            "css" -> "text/css"
            "html", "htm" -> "text/html"
            "json", "webmanifest" -> "application/json"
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
            val decoded = runCatching { Uri.decode(encodedPath) }.getOrNull() ?: return notFound()
            val raw = decoded.replace('\\', '/').trimStart('/')
            val trimmed = raw.trimEnd('/')
            val relative = if (trimmed.isBlank()) "index.html" else trimmed
            val parts = relative.split('/')
            if (relative.length > 2048 || relative.any { it.code == 0 } ||
                parts.any { it.isBlank() || it == "." || it == ".." }
            ) return notFound()

            val candidate = runCatching { File(base, relative).canonicalFile }.getOrNull() ?: return notFound()
            val file = if (candidate.isDirectory) File(candidate, "index.html").canonicalFile else candidate
            if (!file.isFile || !file.path.startsWith(basePrefix)) return notFound()

            val extension = file.extension.lowercase()
            val mime = when (extension) {
                "js", "mjs" -> "application/javascript"
                "css" -> "text/css"
                "html", "htm" -> "text/html"
                "json", "webmanifest" -> "application/json"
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

        private fun notFound(): CefriumContentResponse =
            CefriumContentResponse("text/plain", ByteArrayInputStream(ByteArray(0)))
                .setStatus(404, "Not Found")
                .setCharset("utf-8")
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
