package com.shixu.minibrowser

import android.content.Context
import android.net.Uri
import android.webkit.MimeTypeMap
import android.webkit.WebResourceResponse
import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream
import java.util.UUID
import java.util.zip.ZipInputStream

internal class LocalSites(private val root: File) {
    constructor(context: Context) : this(File(context.filesDir, "local_sites"))
    private val hostPattern = Regex("[0-9a-f-]{36}\\.mal\\.invalid")
    data class Imported(val folder: File, val entries: List<String>) {
        fun url(entry: String): String = Uri.Builder().scheme("https")
            .authority(folder.name + ".mal.invalid").path("/" + entry).build().toString()
    }

    fun import(input: InputStream, name: String): Imported {
        val folder = File(root, UUID.randomUUID().toString())
        check(folder.mkdirs())
        var bytes = 0L
        fun copy(stream: InputStream, target: File) {
            check(target.parentFile!!.mkdirs() || target.parentFile!!.isDirectory)
            check(target.createNewFile()) { "压缩包包含重复文件" }
            target.outputStream().use { out ->
                val buffer = ByteArray(32768)
                while (true) {
                    val n = stream.read(buffer)
                    if (n < 0) break
                    bytes += n
                    require(bytes <= 256L * 1024 * 1024) { "解压后超过 256 MB" }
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
                        require(!path.startsWith("/") && ".." !in path.split('/')) { "文件路径无效" }
                        val target = File(folder, path).canonicalFile
                        require(target.path.startsWith(folder.canonicalPath + File.separator))
                        if (!entry.isDirectory) copy(archive, target)
                    }
                } else {
                    require(name.endsWith(".html", true) || name.endsWith(".htm", true)) { "请选择 HTML 或 ZIP 文件" }
                    copy(stream, File(folder, "index.html"))
                }
            }
            val entries = folder.walkTopDown().filter { it.isFile && it.extension.lowercase() in setOf("html", "htm") }
                .map { it.relativeTo(folder).invariantSeparatorsPath }.filterNot { it.startsWith("__MACOSX/") }
                .sortedWith(compareBy<String> { !it.substringAfterLast('/').equals("index.html", true) }.thenBy { it.length }).toList()
            require(entries.isNotEmpty()) { "没有找到 HTML 入口" }
            return Imported(folder, entries)
        } catch (error: Exception) {
            folder.deleteRecursively()
            throw error
        }
    }

    fun response(uri: Uri): WebResourceResponse? {
        val host = uri.host ?: return null
        if (!hostPattern.matches(host)) return null
        fun missing() = WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", emptyMap(), null)
        val folder = File(root, host.substringBefore('.'))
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
        return runCatching { WebResourceResponse(mime, null, file.inputStream()) }.getOrElse { missing() }
    }
}
