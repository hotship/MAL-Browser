package com.shixu.minibrowser.web

import com.shixu.minibrowser.LocalIdentity
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

internal object SiteManifestReader {
    data class Metadata(val titleCandidates: List<String>, val iconUrls: List<String>)

    fun read(
        manifestUrl: String,
        pageUrl: String,
        userAgent: String? = null,
        cookiesFor: (String) -> String? = { null }
    ): Metadata? = runCatching {
        val document = if (manifestUrl.startsWith("data:", ignoreCase = true)) {
            val inline = LocalIdentity.decodeDataUriManifest(manifestUrl) ?: return null
            inline to pageUrl
        } else {
            val remote = httpAddress(manifestUrl) ?: return null
            download(remote, userAgent, cookiesFor(manifestUrl), pageUrl) ?: return null
        }

        val (text, baseUrl) = document
        val json = JSONObject(text)
        val titles = listOf(json.optString("short_name"), json.optString("name")).filter(String::isNotBlank)
        val icons = mutableListOf<Pair<Int, String>>()
        val array = json.optJSONArray("icons")
        if (array != null) {
            for (index in 0 until minOf(array.length(), 64)) {
                val item = array.optJSONObject(index) ?: continue
                val src = item.optString("src").trim().takeIf(String::isNotBlank) ?: continue
                val url = if (src.startsWith("data:image/", true)) src else
                    runCatching { URL(URL(baseUrl), src).toString() }.getOrNull() ?: continue
                val size = iconSizeScore(item.optString("sizes"))
                val maskable = if (item.optString("purpose").contains("maskable", ignoreCase = true)) 500 else 0
                icons += size + maskable to url
            }
        }
        Metadata(titles, icons.sortedByDescending { it.first }.map { it.second }.distinct())
    }.getOrNull()

    fun httpAddress(address: String): URL? = runCatching {
        val uri = URI(address)
        val host = uri.host?.lowercase() ?: return null
        if ((!uri.scheme.equals("http", true) && !uri.scheme.equals("https", true)) ||
            uri.userInfo != null || uri.port !in -1..65535 ||
            host.endsWith(".mal.invalid") || host.endsWith("-mal.invalid")
        ) return null
        uri.toURL()
    }.getOrNull()

    private fun download(url: URL, userAgent: String?, cookie: String?, referer: String): Pair<String, String>? {
        val connection = url.openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = true
            connection.connectTimeout = 2500
            connection.readTimeout = 3500
            connection.setRequestProperty("User-Agent", userAgent?.takeIf(String::isNotBlank) ?: "Mozilla/5.0")
            connection.setRequestProperty("Accept", "application/manifest+json,application/json,text/plain,*/*;q=0.5")
            if (!cookie.isNullOrBlank()) connection.setRequestProperty("Cookie", cookie)
            if (referer.isNotBlank()) connection.setRequestProperty("Referer", referer)

            if (connection.responseCode !in 200..299) return null
            val text = connection.inputStream.use {
                SmallImage.limited(it, 256 * 1024)?.toString(Charsets.UTF_8)
            } ?: return null
            return text to connection.url.toString()
        } finally {
            connection.disconnect()
        }
    }

    private val iconSize = Regex("""(\d+)x(\d+)""", RegexOption.IGNORE_CASE)

    private fun iconSizeScore(sizes: String): Int = iconSize.findAll(sizes).maxOfOrNull { match ->
        maxOf(match.groupValues[1].toIntOrNull() ?: 0, match.groupValues[2].toIntOrNull() ?: 0)
            .coerceAtMost(4096)
    } ?: 0
}
