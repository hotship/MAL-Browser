package com.shixu.minibrowser

import java.io.File
import java.net.URI
import java.nio.charset.Charset
import org.json.JSONObject

internal object LocalIdentity {
    data class Info(val title: String, val icon: File?, val dataIcon: String?)
    private val tag = Regex("""<(?:meta|link)\b[^>]{0,196608}>""", RegexOption.IGNORE_CASE)
    private val attr = Regex("""([\w:-]{1,64})\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""")
    private val titleTag = Regex("""(?is)<title\b[^>]*>([^<]{1,1024})</title\s*>""")
    private val encoding = Regex("""(?i)charset\s*=\s*["']?([\w-]+)""")

    private fun prefix(file: File, limit: Int): ByteArray = file.inputStream().use { stream ->
        val buffer = ByteArray(minOf(file.length(), limit.toLong()).toInt())
        var offset = 0
        while (offset < buffer.size) {
            val read = stream.read(buffer, offset, buffer.size - offset)
            if (read < 0) break
            offset += read
        }
        if (offset == buffer.size) buffer else buffer.copyOf(offset)
    }

    private fun asset(root: File, base: File, ref: String): File? = runCatching {
        val parsed = URI(ref.trim().replace(" ", "%20"))
        if (parsed.isAbsolute || parsed.rawAuthority != null) return null
        val path = parsed.path ?: return null
        val file = if (path.startsWith('/')) File(root, path.trimStart('/')) else File(base.parentFile, path)
        file.canonicalFile.takeIf { it.path.startsWith(root.canonicalPath + File.separator) && it.isFile }
    }.getOrNull()

    fun read(root: File, entry: String, fallback: String): Info {
        val html = File(root, entry)
        val bytes = prefix(html, 256 * 1024)
        val declared = encoding.find(String(bytes, 0, minOf(4096, bytes.size), Charsets.ISO_8859_1))?.groupValues?.get(1)
        val charset = when {
            bytes.size >= 2 && bytes[0] == 0xff.toByte() && bytes[1] == 0xfe.toByte() -> Charsets.UTF_16LE
            bytes.size >= 2 && bytes[0] == 0xfe.toByte() && bytes[1] == 0xff.toByte() -> Charsets.UTF_16BE
            else -> runCatching { Charset.forName(declared ?: "UTF-8") }.getOrDefault(Charsets.UTF_8)
        }
        val head = String(bytes, charset).substringBefore("</head>")
        var title = titleTag.find(head)?.groupValues?.get(1)?.trim().orEmpty()
        var icon: File? = null
        var data: String? = null
        var manifest: File? = null
        for (match in tag.findAll(head).take(256)) {
            val attrs = attr.findAll(match.value).associate { it.groupValues[1].lowercase() to it.groupValues.drop(2).firstOrNull(String::isNotEmpty).orEmpty() }
            if (title.isEmpty() && attrs["name"] in listOf("application-name", "apple-mobile-web-app-title"))
                title = attrs["content"].orEmpty()
            val href = attrs["href"] ?: continue
            val rel = attrs["rel"].orEmpty().lowercase()
            if ("icon" in rel && icon == null && data == null) {
                if (href.startsWith("data:image/", true)) data = href
                else icon = asset(root, html, href)
            }
            if (rel == "manifest") manifest = asset(root, html, href)
        }
        manifest?.takeIf { it.length() <= 256 * 1024 }?.let { file ->
            runCatching {
                val json = JSONObject(String(prefix(file, 256 * 1024), Charsets.UTF_8))
                if (title.isBlank()) title = json.optString("name").ifBlank { json.optString("short_name") }
                val icons = json.optJSONArray("icons")
                if (icons != null && icon == null) for (i in 0 until minOf(icons.length(), 64)) {
                    icon = asset(root, file, icons.optJSONObject(i)?.optString("src").orEmpty())
                    if (icon != null) break
                }
            }
        }
        if (icon == null) icon = listOf("apple-touch-icon.png", "favicon.png", "favicon.ico", "favicon.svg")
            .firstNotNullOfOrNull { asset(root, html, it) ?: asset(root, html, "/" + it) }
        title = title.replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
        return Info(title.trim().ifBlank { fallback }.take(160), icon, data)
    }
}
