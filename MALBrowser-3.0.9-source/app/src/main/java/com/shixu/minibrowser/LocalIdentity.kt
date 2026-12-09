package com.shixu.minibrowser

import java.io.File
import java.net.URI
import java.nio.charset.Charset
import org.json.JSONObject

internal object LocalIdentity {
    data class Info(
        val title: String,
        val iconCandidates: List<File>,
        val dataIcons: List<String>
    ) {
        val icon: File? get() = iconCandidates.firstOrNull()
        val dataIcon: String? get() = dataIcons.firstOrNull()
    }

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
        val value = ref.trim()
        if (value.isBlank() || value.startsWith("data:", true) || value.startsWith("javascript:", true)) return null
        val parsed = URI(value.replace(" ", "%20"))
        val path = when {
            parsed.scheme.equals("file", true) -> {
                val file = File(parsed).canonicalFile
                return file.takeIf { it.isFile && it.path.startsWith(root.canonicalPath + File.separator) }
            }
            parsed.isAbsolute -> {
                val host = parsed.host.orEmpty().lowercase()
                val localHosts = setOf(root.name.lowercase() + "-mal.invalid", root.name.lowercase() + ".mal.invalid")
                if (!parsed.scheme.equals("https", true) && !parsed.scheme.equals("http", true)) return null
                if (host !in localHosts) return null
                parsed.path ?: return null
            }
            parsed.rawAuthority != null -> return null
            else -> parsed.path ?: return null
        }
        if (path.isBlank()) return null
        val file = if (path.startsWith('/')) File(root, path.trimStart('/')) else File(base.parentFile, path)
        file.canonicalFile.takeIf {
            it.isFile && it.path.startsWith(root.canonicalPath + File.separator)
        }
    }.getOrNull()

    fun read(root: File, entry: String, fallback: String): Info {
        val html = File(root, entry).canonicalFile
        require(html.isFile && html.path.startsWith(root.canonicalPath + File.separator))
        val bytes = prefix(html, 256 * 1024)
        val declared = encoding.find(String(bytes, 0, minOf(4096, bytes.size), Charsets.ISO_8859_1))?.groupValues?.get(1)
        val charset = when {
            bytes.size >= 2 && bytes[0] == 0xff.toByte() && bytes[1] == 0xfe.toByte() -> Charsets.UTF_16LE
            bytes.size >= 2 && bytes[0] == 0xfe.toByte() && bytes[1] == 0xff.toByte() -> Charsets.UTF_16BE
            else -> runCatching { Charset.forName(declared ?: "UTF-8") }.getOrDefault(Charsets.UTF_8)
        }
        val head = String(bytes, charset).substringBefore("</head>")
        var title = titleTag.find(head)?.groupValues?.get(1)?.trim().orEmpty()
        val files = linkedMapOf<String, Pair<File, Int>>()
        val dataIcons = linkedSetOf<String>()
        var manifest: File? = null

        fun addIcon(ref: String, score: Int) {
            if (ref.startsWith("data:image/", true)) {
                if (ref.length <= 512_000) dataIcons.add(ref)
                return
            }
            asset(root, html, ref)?.let { file ->
                val key = file.canonicalPath
                val previous = files[key]
                if (previous == null || score > previous.second) files[key] = file to score
            }
        }

        for (match in tag.findAll(head).take(256)) {
            val attrs = attr.findAll(match.value).associate {
                it.groupValues[1].lowercase() to it.groupValues.drop(2).firstOrNull(String::isNotEmpty).orEmpty()
            }
            val relTokens = attrs["rel"].orEmpty().lowercase().split(Regex("\\s+")).filter(String::isNotBlank)
            if (title.isEmpty() && attrs["name"] in listOf("application-name", "apple-mobile-web-app-title")) {
                title = attrs["content"].orEmpty()
            }
            val href = attrs["href"]
            if (href != null && relTokens.any { it.contains("icon") }) {
                val sizes = Regex("(\\d+)x(\\d+)", RegexOption.IGNORE_CASE).findAll(attrs["sizes"].orEmpty())
                    .map { maxOf(it.groupValues[1].toIntOrNull() ?: 0, it.groupValues[2].toIntOrNull() ?: 0) }
                    .maxOrNull() ?: 0
                val relScore = when {
                    relTokens.any { it.contains("apple-touch-icon") } -> 20_000
                    relTokens.any { it == "shortcut" } -> 12_000
                    else -> 10_000
                }
                val typeScore = when {
                    href.endsWith(".png", true) || href.endsWith(".webp", true) -> 900
                    href.endsWith(".jpg", true) || href.endsWith(".jpeg", true) -> 800
                    href.endsWith(".ico", true) -> 700
                    href.endsWith(".svg", true) || href.startsWith("data:image/svg", true) -> 100
                    else -> 500
                }
                addIcon(href, relScore + sizes.coerceAtMost(4096) + typeScore)
            }
            if (href != null && relTokens.any { it == "manifest" }) manifest = asset(root, html, href)
        }

        manifest?.takeIf { it.length() <= 256 * 1024 }?.let { file ->
            runCatching {
                val json = JSONObject(String(prefix(file, 256 * 1024), Charsets.UTF_8))
                if (title.isBlank()) title = json.optString("name").ifBlank { json.optString("short_name") }
                val icons = json.optJSONArray("icons")
                if (icons != null) for (i in 0 until minOf(icons.length(), 64)) {
                    val item = icons.optJSONObject(i) ?: continue
                    val src = item.optString("src").trim()
                    if (src.isBlank()) continue
                    val sizes = Regex("(\\d+)x(\\d+)", RegexOption.IGNORE_CASE).findAll(item.optString("sizes"))
                        .map { maxOf(it.groupValues[1].toIntOrNull() ?: 0, it.groupValues[2].toIntOrNull() ?: 0) }
                        .maxOrNull() ?: 0
                    addIcon(src, 8_000 + sizes.coerceAtMost(4096))
                }
            }
        }

        listOf(
            "apple-touch-icon.png",
            "apple-touch-icon-precomposed.png",
            "android-chrome-512x512.png",
            "android-chrome-192x192.png",
            "favicon-192.png",
            "favicon-96.png",
            "favicon-32x32.png",
            "favicon-16x16.png",
            "favicon.png",
            "favicon.ico",
            "favicon.svg"
        ).forEachIndexed { index, name ->
            addIcon(name, 1000 - index)
            addIcon("/" + name, 900 - index)
        }

        title = title.replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
            .replace("&quot;", "\"").replace("&#39;", "'")
        return Info(
            title = title.trim().ifBlank { fallback }.take(160),
            iconCandidates = files.values.sortedByDescending { it.second }.map { it.first },
            dataIcons = dataIcons.toList()
        )
    }
}
