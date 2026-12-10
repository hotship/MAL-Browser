package com.shixu.minibrowser

import com.shixu.minibrowser.web.SiteManifestReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.net.ServerSocket
import java.util.Base64

class SiteManifestReaderTest {
    private val page = "https://site.example/pages/index.html"

    @Test
    fun readsInlineManifestWithoutRequestingCookiesOrOpeningANetworkConnection() {
        val manifest = "data:application/json,{%22short_name%22:%22EVE%20Chat%22," +
            "%22icons%22:[{%22src%22:%22../icon.png%22,%22sizes%22:%22192x192%22}]}"
        val info = checkNotNull(SiteManifestReader.read(manifest, page) {
            error("Inline manifests do not need HTTP cookies")
        })
        assertEquals(listOf("EVE Chat"), info.titleCandidates)
        assertEquals(listOf("https://site.example/icon.png"), info.iconUrls)
    }

    @Test
    fun readsBase64ManifestAndKeepsEmbeddedIcons() {
        val icon = "data:image/png;base64,abc="
        val manifest = """{"name":"本地应用","icons":[{"src":"$icon"}]}"""
        val uri = "data:application/manifest+json;base64," +
            Base64.getEncoder().encodeToString(manifest.toByteArray())
        val info = checkNotNull(SiteManifestReader.read(uri, page))
        assertEquals(listOf("本地应用"), info.titleCandidates)
        assertEquals(listOf(icon), info.iconUrls)
    }

    @Test
    fun rejectsUnsupportedMalformedAndUnreachableManifestAddresses() {
        val invalid = listOf(
            "blob:https://site.example/manifest",
            "file:///manifest.json",
            "https://",
            "https://site.example:99999/manifest.json",
            "data:application/json,%ZZ",
            "data:text/html,hello",
            "data:application/json,not-json",
            "http://example.com-mal.invalid/manifest.json"
        )
        invalid.forEach { assertNull(it, SiteManifestReader.read(it, page)) }
        val closedPort = ServerSocket(0).use { it.localPort }
        assertNull(SiteManifestReader.read("http://127.0.0.1:$closedPort/manifest.json", page))
    }
}
