package com.shixu.minibrowser

import java.io.File
import java.net.URI
import java.nio.charset.Charset
import org.json.JSONObject

/**
 * Reads metadata from an imported local site without asking the network.
 * Every resolved file is confined to the site's own root directory.
 */
internal object LocalIdentity {
    data class IconCandidate(
        val file: File? = null,
        val dataUri: String? = null,
        val remoteUrl: String? = null,
        val source: String,
        val quality: Int
    )

    data class Info(
        val title: String,
        val name: String,
        val shortName: String,
        val startUrl: String?,
        val scope: String?,
        val iconCandidates: List<IconCandidate>,
        val rootPath: String? = null,
        val entryPath: String? = null
    ) {
        val iconSource: String get() = iconCandidates.firstOrNull()?.source ?: "none"
        val iconQuality: Int get() = iconCandidates.firstOrNull()?.quality ?: 0
    }

    private data class IconEntry(val candidate: IconCandidate, val key: String)

    private val attrRegex = Regex("""([\w:-]{1,64})\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""")
    private val titleRegex = Regex("""(?is)<title\b[^>]*>(.*?)</title\s*>""")
    private val charsetRegex = Regex("""(?i)charset\s*=\s*["']?([\w-]+)""")

    private fun readPrefix(file: File, limit: Int): ByteArray = file.inputStream().use { input ->
        val buffer = ByteArray(minOf(file.length(), limit.toLong()).toInt())
        var offset = 0
        while (offset < buffer.size) {
            val count = input.read(buffer, offset, buffer.size - offset)
            if (count < 0) break
            offset += count
        }
        if (offset == buffer.size) buffer else buffer.copyOf(offset)
    }

    private fun attrs(tag: String): Map<String, String> =
        attrRegex.findAll(tag).associate { match ->
            val value = listOf(
                match.groupValues[2], match.groupValues[3], match.groupValues[4]
            ).firstOrNull { it.isNotEmpty() }.orEmpty()
            match.groupValues[1].lowercase() to decodeEntities(value)
        }

    /**
     * Finds a tag's closing > while respecting quoted attribute values.
     * SVG data URLs commonly contain literal markup (including >) inside href.
     */
    private fun findTagEnd(source: String, from: Int): Int {
        var quote: Char? = null
        for (index in from until source.length) {
            val character = source[index]
            if (quote != null) {
                if (character == quote) quote = null
            } else {
                when (character) {
                    '"', '\'' -> quote = character
                    '>' -> return index
                }
            }
        }
        return -1
    }

    /**
     * A small quote-aware scanner for the metadata tags needed by local identity.
     * It skips comments and raw-text head elements so markup-looking text in
     * scripts/styles is never mistaken for a real favicon declaration.
     */
    private fun collectHeadTags(head: String): List<Pair<String, Map<String, String>>> {
        val result = ArrayList<Pair<String, Map<String, String>>>(32)
        var cursor = 0
        while (cursor < head.length && result.size < 512) {
            val start = head.indexOf('<', cursor)
            if (start < 0) break

            if (head.startsWith("<!--", start)) {
                val commentEnd = head.indexOf("-->", start + 4)
                cursor = if (commentEnd < 0) head.length else commentEnd + 3
                continue
            }

            var nameStart = start + 1
            if (nameStart >= head.length) break
            if (head[nameStart] == '!' || head[nameStart] == '?' || head[nameStart] == '/') {
                val end = findTagEnd(head, nameStart + 1)
                cursor = if (end < 0) head.length else end + 1
                continue
            }
            while (nameStart < head.length && head[nameStart].isWhitespace()) nameStart++
            val afterName = run {
                var index = nameStart
                while (index < head.length) {
                    val character = head[index]
                    if (character.isLetterOrDigit() || character == ':' || character == '-') index++
                    else break
                }
                index
            }
            if (afterName == nameStart) {
                cursor = start + 1
                continue
            }

            val name = head.substring(nameStart, afterName).lowercase()
            val end = findTagEnd(head, afterName)
            if (end < 0) break
            val rawTag = head.substring(start, end + 1)
            if (name == "meta" || name == "link" || name == "base") {
                result += rawTag to attrs(rawTag)
            }
            cursor = end + 1

            // HTML treats script/style/title contents as raw or RCDATA text.
            // Skip them to avoid interpreting embedded strings or CSS as tags.
            if (name == "script" || name == "style" || name == "title") {
                val closingStart = head.indexOf("</$name", cursor, ignoreCase = true)
                if (closingStart < 0) {
                    cursor = head.length
                } else {
                    val closingEnd = findTagEnd(head, closingStart + name.length + 2)
                    cursor = if (closingEnd < 0) head.length else closingEnd + 1
                }
            }
        }
        return result
    }

    private fun inside(root: File, file: File): Boolean {
        val rootPath = root.canonicalFile.path
        val filePath = file.canonicalFile.path
        return filePath == rootPath || filePath.startsWith(rootPath + File.separator)
    }

    private fun parseUri(value: String): URI? =
        runCatching { URI(value.trim().replace(" ", "%20")) }.getOrNull()

    private fun localHosts(root: File): Set<String> = setOf(
        root.name.lowercase() + "-mal.invalid",
        root.name.lowercase() + ".mal.invalid"
    )

    private fun resolveFile(
        root: File,
        baseDirectory: File,
        reference: String,
        allowedHosts: Set<String>
    ): File? = runCatching {
        val value = reference.trim()
        if (value.isBlank() || value.startsWith("#") ||
            value.startsWith("data:", true) || value.startsWith("javascript:", true)
        ) return null
        val uri = parseUri(value) ?: return null
        val path = uri.path.orEmpty()
        if (path.isBlank()) return null
        val candidate = when {
            uri.scheme.equals("file", true) -> File(uri)
            uri.scheme != null -> {
                if ((!uri.scheme.equals("http", true) && !uri.scheme.equals("https", true)) ||
                    uri.host.orEmpty().lowercase() !in allowedHosts
                ) return null
                File(root, path.trimStart('/'))
            }
            uri.rawAuthority != null -> return null
            path.startsWith('/') -> File(root, path.trimStart('/'))
            else -> File(baseDirectory, path)
        }.canonicalFile
        candidate.takeIf { it.isFile && inside(root, it) }
    }.getOrNull()

    private fun resolveBaseDirectory(
        root: File,
        html: File,
        reference: String?,
        allowedHosts: Set<String>
    ): File {
        val default = html.parentFile ?: root
        val value = reference?.trim().orEmpty()
        if (value.isBlank()) return default
        return runCatching {
            val uri = parseUri(value) ?: return default
            val path = uri.path.orEmpty()
            if (path.isBlank()) return default
            val candidate = when {
                uri.scheme.equals("file", true) -> File(uri)
                uri.scheme != null -> {
                    if ((!uri.scheme.equals("http", true) && !uri.scheme.equals("https", true)) ||
                        uri.host.orEmpty().lowercase() !in allowedHosts
                    ) return default
                    File(root, path.trimStart('/'))
                }
                uri.rawAuthority != null -> return default
                path.startsWith('/') -> File(root, path.trimStart('/'))
                else -> File(default, path)
            }.canonicalFile
            if (!inside(root, candidate)) return default
            val directory = if (path.endsWith('/') || candidate.isDirectory) candidate else candidate.parentFile
            directory?.takeIf { inside(root, it) } ?: default
        }.getOrDefault(default)
    }

    private fun decodeDataUriBytes(value: String): ByteArray? = runCatching {
        val comma = value.indexOf(',')
        require(value.startsWith("data:", true) && comma > 0)
        val header = value.substring(0, comma).lowercase()
        val body = value.substring(comma + 1)
        if (header.contains(";base64")) {
            java.util.Base64.getMimeDecoder().decode(body)
        } else {
            val output = java.io.ByteArrayOutputStream(body.length)
            var index = 0
            while (index < body.length) {
                if (body[index] == '%') {
                    require(index + 2 < body.length) { "Invalid data URI escape" }
                    val high = Character.digit(body[index + 1], 16)
                    val low = Character.digit(body[index + 2], 16)
                    require(high >= 0 && low >= 0) { "Invalid data URI escape" }
                    output.write((high shl 4) or low)
                    index += 3
                } else {
                    val codePoint = body.codePointAt(index)
                    output.write(String(Character.toChars(codePoint)).toByteArray(Charsets.UTF_8))
                    index += Character.charCount(codePoint)
                }
            }
            output.toByteArray()
        }
    }.getOrNull()

    internal fun decodeDataUriManifest(value: String): String? {
        if (value.length > 512 * 1024) return null
        val comma = value.indexOf(',')
        if (comma <= 0) return null
        val header = value.substring(0, comma).lowercase()
        if (!header.startsWith("data:application/json") &&
            !header.startsWith("data:application/manifest+json") &&
            !header.startsWith("data:text/json")
        ) return null
        return decodeDataUriBytes(value)?.toString(Charsets.UTF_8)
    }

    private fun normalizeRemoteUrl(value: String): String? = runCatching {
        val parsed = URI(value.trim())
        val resolved = if (parsed.scheme == null && parsed.rawAuthority != null) {
            URI("https:" + value.trim())
        } else {
            parsed
        }
        if (!resolved.scheme.equals("https", true) && !resolved.scheme.equals("http", true)) return null
        if (resolved.host.isNullOrBlank() || resolved.rawUserInfo != null) return null
        resolved.normalize().toASCIIString()
    }.getOrNull()

    private fun decodeEntities(value: String): String {
        var result = value
            .replace("&amp;", "&", true)
            .replace("&lt;", "<", true)
            .replace("&gt;", ">", true)
            .replace("&quot;", "\"", true)
            .replace("&#39;", "'", true)
            .replace("&apos;", "'", true)
        val numeric = Regex("&#(x[0-9a-fA-F]+|[0-9]+);")
        result = numeric.replace(result) { match ->
            val token = match.groupValues[1]
            val code = if (token.startsWith("x", true)) token.drop(1).toIntOrNull(16) else token.toIntOrNull()
            code?.takeIf { it in 0..0x10ffff }?.let { String(Character.toChars(it)) } ?: match.value
        }
        return result
    }

    private fun sizeScore(value: String): Int =
        Regex("""(\d+)x(\d+)""", RegexOption.IGNORE_CASE).findAll(value)
            .map { maxOf(it.groupValues[1].toIntOrNull() ?: 0, it.groupValues[2].toIntOrNull() ?: 0) }
            .maxOrNull()?.coerceAtMost(4096) ?: 0

    fun read(rootDirectory: File, entry: String, fallback: String): Info {
        val root = rootDirectory.canonicalFile
        val html = File(root, entry).canonicalFile
        require(html.isFile && inside(root, html)) { "本地网页入口不在网站目录内" }

        // Large single-file apps may place substantial inline JS/CSS inside <head>.
        // Read enough of the document to reach the real closing tag before parsing metadata.
        val bytes = readPrefix(html, 2 * 1024 * 1024)
        val declaredCharset = charsetRegex.find(
            String(bytes, 0, minOf(4096, bytes.size), Charsets.ISO_8859_1)
        )?.groupValues?.get(1)
        val charset = when {
            bytes.size >= 2 && bytes[0] == 0xff.toByte() && bytes[1] == 0xfe.toByte() -> Charsets.UTF_16LE
            bytes.size >= 2 && bytes[0] == 0xfe.toByte() && bytes[1] == 0xff.toByte() -> Charsets.UTF_16BE
            else -> runCatching { Charset.forName(declaredCharset ?: "UTF-8") }.getOrDefault(Charsets.UTF_8)
        }
        val document = String(bytes, charset)
        val headEnd = document.indexOf("</head>", ignoreCase = true)
        val head = if (headEnd >= 0) document.substring(0, headEnd) else document
        val allowedHosts = localHosts(root)
        val tagMatches = collectHeadTags(head)

        val titleFromHtml = titleRegex.find(head)?.groupValues?.get(1)
            ?.replace(Regex("<[^>]+>"), "")
            ?.let(::decodeEntities)
            ?.trim().orEmpty()
        val meta = tagMatches.map { it.second }
        val appName = meta.firstNotNullOfOrNull { values ->
            values["content"]?.takeIf {
                it.isNotBlank() && values["name"]?.lowercase() in
                    setOf("application-name", "apple-mobile-web-app-title")
            }
        }.orEmpty()

        val baseHref = tagMatches.firstOrNull { (tag, values) ->
            tag.startsWith("<base", true) && values["href"] != null
        }?.second?.get("href")
        val htmlBaseDirectory = resolveBaseDirectory(root, html, baseHref, allowedHosts)

        val files = linkedMapOf<String, IconEntry>()
        val dataIcons = linkedMapOf<String, IconEntry>()
        val remoteIcons = linkedMapOf<String, IconEntry>()
        var manifestFile: File? = null
        var inlineManifestJson: String? = null

        fun addIcon(reference: String, baseDirectory: File, quality: Int, source: String) {
            val value = reference.trim()
            if (value.startsWith("data:image/", true)) {
                if (value.length <= 512_000) {
                    val candidate = IconCandidate(dataUri = value, source = source, quality = quality)
                    val previous = dataIcons[value]
                    if (previous == null || quality > previous.candidate.quality) {
                        dataIcons[value] = IconEntry(candidate, value)
                    }
                }
                return
            }
            val file = resolveFile(root, baseDirectory, value, allowedHosts)
            if (file != null) {
                val key = file.canonicalPath
                val candidate = IconCandidate(file = file, source = source, quality = quality)
                val previous = files[key]
                if (previous == null || quality > previous.candidate.quality) {
                    files[key] = IconEntry(candidate, key)
                }
                return
            }

            // A PWA manifest may point to a CDN-hosted icon. Keep the declared URL so
            // Chromium (or the native image loader) can fetch it after the local page opens.
            val remoteUrl = normalizeRemoteUrl(value) ?: return
            val candidate = IconCandidate(remoteUrl = remoteUrl, source = source, quality = quality)
            val previous = remoteIcons[remoteUrl]
            if (previous == null || quality > previous.candidate.quality) {
                remoteIcons[remoteUrl] = IconEntry(candidate, remoteUrl)
            }
        }

        for ((tag, values) in tagMatches) {
            if (!tag.startsWith("<link", true)) continue
            val rel = values["rel"].orEmpty().lowercase().split(Regex("\\s+")).filter(String::isNotBlank)
            val href = values["href"]?.takeIf(String::isNotBlank) ?: continue
            if (rel.any { it == "manifest" }) {
                if (manifestFile == null && inlineManifestJson == null) {
                    if (href.startsWith("data:", true)) {
                        inlineManifestJson = decodeDataUriManifest(href)
                    } else {
                        manifestFile = resolveFile(root, htmlBaseDirectory, href, allowedHosts)
                    }
                }
                continue
            }
            if (rel.any { it.contains("icon") }) {
                val source = when {
                    rel.any { it.contains("apple-touch-icon") } -> "html_apple_touch_icon"
                    rel.any { it == "shortcut" } -> "html_shortcut_icon"
                    else -> "html_icon"
                }
                val baseScore = when (source) {
                    "html_apple_touch_icon" -> 20_000
                    "html_shortcut_icon" -> 12_000
                    else -> 10_000
                }
                val typeScore = when {
                    values["type"].orEmpty().contains("png", true) -> 900
                    values["type"].orEmpty().contains("webp", true) -> 850
                    values["type"].orEmpty().contains("jpeg", true) -> 800
                    values["type"].orEmpty().contains("icon", true) -> 700
                    values["type"].orEmpty().contains("svg", true) -> 600
                    else -> 500
                }
                addIcon(href, htmlBaseDirectory, baseScore + sizeScore(values["sizes"].orEmpty()) + typeScore, source)
            }
        }

        if (manifestFile == null && inlineManifestJson == null) {
            // Re-scan manifest links with a separate attribute parser; do not rely on the
            // favicon tag parser to discover PWA metadata in older/exported HTML.
            val manifestHref = Regex("""(?is)<link\b[^>]*>""").findAll(head).mapNotNull { match ->
                val tag = match.value
                val rel = Regex("""(?i)\brel\s*=\s*(['"])(.*?)\1""")
                    .find(tag)?.groupValues?.get(2).orEmpty().lowercase()
                val href = Regex("""(?i)\bhref\s*=\s*(['"])(.*?)\1""")
                    .find(tag)?.groupValues?.get(2)
                href?.takeIf { it.isNotBlank() && rel.split(Regex("\\s+")).contains("manifest") }
            }.firstOrNull()
            if (!manifestHref.isNullOrBlank()) {
                if (manifestHref.startsWith("data:", true)) {
                    inlineManifestJson = decodeDataUriManifest(manifestHref)
                } else {
                    manifestFile = resolveFile(root, htmlBaseDirectory, manifestHref, allowedHosts)
                    ?: runCatching {
                        val uri = parseUri(manifestHref) ?: return@runCatching null
                        val path = uri.path.orEmpty()
                        if (path.isBlank()) return@runCatching null
                        val candidate = when {
                            uri.scheme.equals("file", true) -> File(uri)
                            uri.scheme != null && uri.host.orEmpty().lowercase() in allowedHosts ->
                                File(root, path.trimStart('/'))
                            uri.scheme != null || uri.rawAuthority != null -> return@runCatching null
                            path.startsWith('/') -> File(root, path.trimStart('/'))
                            else -> File(htmlBaseDirectory, path)
                        }.canonicalFile
                        candidate.takeIf { it.isFile && inside(root, it) }
                    }.getOrNull()
                }
            }
        }

        var manifestName = ""
        var manifestShortName = ""
        var manifestDisplay = ""
        var manifestStartUrl: String? = null
        var manifestScope: String? = null
        val manifestText = inlineManifestJson ?: manifestFile
            ?.takeIf { it.length() <= 512 * 1024 }
            ?.let { String(readPrefix(it, 512 * 1024), Charsets.UTF_8) }
        manifestText?.let { rawManifest ->
            runCatching {
                val json = JSONObject(rawManifest)
                manifestName = json.optString("name").trim()
                manifestShortName = json.optString("short_name").trim()
                manifestDisplay = json.optString("display").trim().lowercase()
                manifestStartUrl = json.optString("start_url").trim().takeIf(String::isNotBlank)
                manifestScope = json.optString("scope").trim().takeIf(String::isNotBlank)
                val icons = json.optJSONArray("icons")
                val manifestDirectory = manifestFile?.parentFile ?: htmlBaseDirectory
                if (icons != null) {
                    for (index in 0 until minOf(icons.length(), 64)) {
                        val item = icons.optJSONObject(index) ?: continue
                        val src = item.optString("src").trim()
                        if (src.isBlank()) continue
                        val purpose = item.optString("purpose", "any").lowercase().split(Regex("\\s+"))
                        val purposeScore = when {
                            "any" in purpose -> 300
                            "maskable" in purpose -> 200
                            else -> 100
                        }
                        val score = 30_000 + sizeScore(item.optString("sizes")) + purposeScore
                        addIcon(src, manifestDirectory, score, "manifest")
                    }
                }
            }
        }

        // Browser-compatible fallback: a root favicon belongs to the origin, not to a nested entry.
        listOf(
            "apple-touch-icon.png",
            "android-chrome-512x512.png",
            "android-chrome-192x192.png",
            "favicon-192.png",
            "favicon-96.png",
            "favicon-32x32.png",
            "favicon.png",
            "favicon.ico",
            "favicon.svg"
        ).forEachIndexed { index, name ->
            addIcon(name, root, 1_000 - index, "fallback_file")
        }

        val candidates = (files.values + dataIcons.values + remoteIcons.values)
            .sortedByDescending { it.candidate.quality }
            .map { it.candidate }

        val shortName = decodeEntities(manifestShortName).trim()
        val name = decodeEntities(manifestName).trim()
        val htmlTitle = decodeEntities(titleFromHtml).trim()
        val manifestAppLabel = shortName.ifBlank {
            name.ifBlank { decodeEntities(appName).trim() }
        }
        // Use the manifest's app label for installed-style PWAs, but keep the page title
        // for ordinary browser-mode sites that merely happen to publish a manifest.
        val standalonePwa = manifestDisplay in setOf("standalone", "fullscreen", "minimal-ui")
        val title = if (standalonePwa) {
            manifestAppLabel.ifBlank { htmlTitle.ifBlank { fallback } }
        } else {
            htmlTitle.ifBlank { manifestAppLabel.ifBlank { fallback } }
        }.take(160)

        return Info(
            title = title,
            name = name,
            shortName = shortName,
            startUrl = manifestStartUrl,
            scope = manifestScope,
            iconCandidates = candidates
        )
    }
}
