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
        assertTrue(info.iconCandidates.contains(svg.canonicalFile))
        assertTrue(info.iconCandidates.contains(png.canonicalFile))
        assertTrue(info.iconCandidates.first() == png.canonicalFile)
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

        assertTrue(info.iconCandidates.contains(rootIcon.canonicalFile))
        assertTrue(info.iconCandidates.contains(absoluteIcon.canonicalFile))
        assertFalse(info.iconCandidates.any { it.path.contains("external.example") })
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

        assertTrue(info.iconCandidates.contains(png.canonicalFile))
        assertTrue(info.iconCandidates.contains(ico.canonicalFile))
    }

    @Test
    fun traversalAndRemoteIconsAreNeverResolvedAsLocalFiles() {
        val html = write("index.html", """
            <html><head>
              <link rel="icon" href="../outside.png">
              <link rel="icon" href="https://evil.example/favicon.png">
            </head></html>
        """.trimIndent())

        val info = LocalIdentity.read(root, html.relativeTo(root).invariantSeparatorsPath, "fallback")

        assertTrue(info.iconCandidates.isEmpty())
    }

    private fun write(path: String, value: String): File {
        val file = File(root, path)
        file.parentFile?.mkdirs()
        file.writeText(value)
        return file
    }
}
