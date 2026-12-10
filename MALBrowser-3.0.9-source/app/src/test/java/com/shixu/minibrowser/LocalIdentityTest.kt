package com.shixu.minibrowser

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class LocalIdentityTest {
    private val root = Files.createTempDirectory("mal-local-identity").toFile()

    @After
    fun cleanup() {
        root.deleteRecursively()
    }

    @Test
    fun readsTitleAndCollectsAllRelativeIconCandidates() {
        val html = write("pages/index.html", """
            <html><head>
              <title>本地测试页面</title>
              <link rel="icon" href="../icons/app.svg" type="image/svg+xml">
              <link rel="icon" sizes="32x32" href="../icons/app.png" type="image/png">
            </head><body></body></html>
        """.trimIndent())
        val svg = write("icons/app.svg", "<svg/>")
        val png = write("icons/app.png", "png-placeholder")

        val info = LocalIdentity.read(root, html.relativeTo(root).invariantSeparatorsPath, "fallback")

        assertEquals("本地测试页面", info.title)
        val files = info.iconCandidates.mapNotNull { it.file }
        assertTrue(files.contains(svg.canonicalFile))
        assertTrue(files.contains(png.canonicalFile))
        assertTrue(info.iconCandidates.first().file == png.canonicalFile)
    }

    @Test
    fun rootRelativeAndSameOriginAbsoluteIconsResolveInsideLocalSite() {
        val id = root.name
        val htmlText = """
            <html><head>
              <title>Root page</title>
              <link rel="icon" href="/icons/root.png">
              <link rel="icon" href="https://__LOCAL_HOST__/icons/absolute.png">
              <link rel="icon" href="https://external.example/icon.png">
            </head></html>
        """.trimIndent().replace("__LOCAL_HOST__", id + "-mal.invalid")
        val html = write("index.html", htmlText)
        val rootIcon = write("icons/root.png", "png")
        val absoluteIcon = write("icons/absolute.png", "png")

        val info = LocalIdentity.read(root, html.relativeTo(root).invariantSeparatorsPath, "fallback")

        val files = info.iconCandidates.mapNotNull { it.file }
        assertTrue(files.contains(rootIcon.canonicalFile))
        assertTrue(files.contains(absoluteIcon.canonicalFile))
        assertFalse(files.any { it.path.contains("external.example") })
    }

    @Test
    fun fallbackIconFilesAreCheckedEvenWhenHtmlDeclaresSvgFirst() {
        val html = write("index.html", """
            <html><head>
              <link rel="icon" href="missing.svg">
            </head></html>
        """.trimIndent())
        val png = write("favicon.png", "png")
        val ico = write("favicon.ico", "ico")

        val info = LocalIdentity.read(root, html.relativeTo(root).invariantSeparatorsPath, "fallback")

        val files = info.iconCandidates.mapNotNull { it.file }
        assertTrue(files.contains(png.canonicalFile))
        assertTrue(files.contains(ico.canonicalFile))
    }

    @Test
    fun traversalIsRejectedButExplicitRemoteIconsAreRetainedAsUrls() {
        val html = write("index.html", """
            <html><head>
              <link rel="icon" href="../outside.png">
              <link rel="icon" href="https://evil.example/favicon.png">
            </head></html>
        """.trimIndent())

        val info = LocalIdentity.read(root, html.relativeTo(root).invariantSeparatorsPath, "fallback")

        assertFalse(info.iconCandidates.any { it.file != null })
        assertEquals("https://evil.example/favicon.png", info.iconCandidates.single().remoteUrl)
    }

    @Test
    fun readsInlineSvgDataUriWhenSvgMarkupContainsGreaterThanSigns() {
        // Regression fixture copied from the EVEChat.html upload: the SVG is raw
        // inside a quoted data URI, so its own > characters must not terminate <link>.
        val dataUri = "data:image/svg+xml,<svg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 100 100'><text y='.9em' font-size='90'>💬</text></svg>"
        val html = write("index.html", """
            <!doctype html>
            <html><head>
              <title>EVE Chat</title>
              <script>const fake = '<link rel="icon" href="script-fake.png">';</script>
              <!-- <link rel="icon" href="comment-fake.png"> -->
              <link rel="icon" href="$dataUri">
              <link rel="shortcut icon" href="$dataUri">
            </head><body></body></html>
        """.trimIndent())

        val info = LocalIdentity.read(root, html.relativeTo(root).invariantSeparatorsPath, "fallback")

        assertEquals("EVE Chat", info.title)
        assertEquals(1, info.iconCandidates.size)
        assertEquals(dataUri, info.iconCandidates.single().dataUri)
        assertEquals("html_shortcut_icon", info.iconCandidates.single().source)
    }

    @Test
    fun preservesPercentEncodedInlineSvgDataUri() {
        val dataUri = "data:image/svg+xml,%3Csvg%20xmlns%3D%22http%3A%2F%2Fwww.w3.org%2F2000%2Fsvg%22%3E%3Ctext%3E%E8%81%8A%E5%A4%A9%3C%2Ftext%3E%3C%2Fsvg%3E"
        val html = write("encoded/index.html", """
            <html><head><link rel="icon" href="$dataUri"></head></html>
        """.trimIndent())

        val info = LocalIdentity.read(root, html.relativeTo(root).invariantSeparatorsPath, "fallback")

        assertEquals(dataUri, info.iconCandidates.single().dataUri)
    }

    @Test
    fun manifestRemoteCdnIconIsKeptAndPwaShortNameWins() {
        val iconUrl = "https://tc-new.z.wiki/autoupload/Lps16m1XQxemt1c-RRKmtdiO_OyvX7mIgxFBfDMDErs/20260319/uejv/247X247/IMG_8042.jpeg"
        val html = write("pwa/index.html", """
            <html><head>
              <title>景叙·iPhone</title>
              <link rel="manifest" href="manifest.json">
            </head></html>
        """.trimIndent())
        write("pwa/manifest.json", """
            {
              "name": "景叙·iPhone",
              "short_name": "景叙",
              "display": "standalone",
              "icons": [
                {"src": "$iconUrl", "sizes": "192x192", "type": "image/png"}
              ]
            }
        """.trimIndent())

        val info = LocalIdentity.read(root, html.relativeTo(root).invariantSeparatorsPath, "fallback")

        assertEquals("景叙", info.title)
        assertEquals("景叙·iPhone", info.name)
        assertEquals("manifest", info.iconSource)
        assertEquals(iconUrl, info.iconCandidates.first().remoteUrl)
    }

    @Test
    fun readsInlineDataManifestAndUsesItsAppLabel() {
        val html = write("eve/index.html", """
            <html><head>
              <title>EVE Chat</title>
              <link rel="manifest" href="data:application/json,{%22name%22:%22EVE%20Chat%22,%22short_name%22:%22EVE%20Chat%22,%22description%22:%22%E4%BD%A0%E7%9A%84%E4%B8%93%E5%B1%9E%E8%99%9A%E6%8B%9F%E8%81%8A%E5%A4%A9%E5%99%A8%E5%BA%94%E7%94%A8%22,%22start_url%22:%22index.html%22,%22display%22:%22fullscreen%22,%22background_color%22:%22%23ffffffff%22,%22theme_color%22:%22%23ffffffff%22}">
            </head></html>
        """.trimIndent())

        val info = LocalIdentity.read(root, html.relativeTo(root).invariantSeparatorsPath, "fallback")

        assertEquals("EVE Chat", info.title)
        assertEquals("EVE Chat", info.name)
        assertEquals("EVE Chat", info.shortName)
    }

    @Test
    fun scansMetadataAfterLargeInlineScriptInsideHead() {
        val padding = "x".repeat(600 * 1024)
        val html = write("large/index.html", """
            <html><head>
              <script>const largeInlinePayload = "$padding";</script>
              <title>Large local app</title>
              <link rel="icon" href="icons/app.png" type="image/png">
            </head><body></body></html>
        """.trimIndent())
        val icon = write("large/icons/app.png", "png-placeholder")

        val info = LocalIdentity.read(root, html.relativeTo(root).invariantSeparatorsPath, "fallback")

        assertEquals("Large local app", info.title)
        assertEquals(icon.canonicalFile, info.iconCandidates.first().file)
    }

    private fun write(path: String, value: String): File {
        val file = File(root, path)
        file.parentFile?.mkdirs()
        file.writeText(value)
        return file
    }

    @Test
    fun manifestIconsResolveRelativeToManifestDirectoryNotHtmlEntry() {
        val html = write("pages/index.html", """
            <html><head>
              <title>本地 PWA</title>
              <link rel="manifest" href="../pwa/manifest.webmanifest">
            </head></html>
        """.trimIndent())
        val manifest = write("pwa/manifest.webmanifest", """
            {
              "name": "完整应用名称",
              "short_name": "短名称",
              "start_url": "../pages/index.html",
              "scope": "../",
              "icons": [
                {"src":"icons/app-192.png","sizes":"192x192","type":"image/png","purpose":"any"}
              ]
            }
        """.trimIndent())
        val icon = write("pwa/icons/app-192.png", "png-placeholder")

        assertTrue(manifest.readText().contains("完整应用名称"))
        val info = LocalIdentity.read(root, html.relativeTo(root).invariantSeparatorsPath, "fallback")

        assertEquals("本地 PWA", info.title)
        assertEquals("manifest parse diagnostic: $info", "完整应用名称", info.name)
        assertEquals("短名称", info.shortName)
        assertEquals("../pages/index.html", info.startUrl)
        assertEquals("../", info.scope)
        assertEquals(icon.canonicalFile, info.iconCandidates.first().file)
        assertEquals("manifest", info.iconCandidates.first().source)
    }

    @Test
    fun htmlBaseHrefAndDataUriIconsArePreserved() {
        val dataUri = "data:image/png;base64,iVBORw0KGgo="
        val html = write("site/index.html", """
            <html><head>
              <base href="./assets/">
              <title>Base page</title>
              <link rel="icon" href="inline.png">
              <link rel="apple-touch-icon" href="$dataUri">
            </head></html>
        """.trimIndent())
        val inline = write("site/assets/inline.png", "png-placeholder")

        val info = LocalIdentity.read(root, html.relativeTo(root).invariantSeparatorsPath, "fallback")

        assertTrue(info.iconCandidates.any { it.file == inline.canonicalFile })
        assertTrue(info.iconCandidates.any { it.dataUri == dataUri })
    }
}
