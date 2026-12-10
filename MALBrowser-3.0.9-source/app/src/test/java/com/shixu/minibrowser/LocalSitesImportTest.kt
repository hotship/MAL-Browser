package com.shixu.minibrowser

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class LocalSitesImportTest {
    private val root = Files.createTempDirectory("mal-local-sites").toFile()

    @After
    fun cleanup() {
        root.deleteRecursively()
    }

    @Test
    fun zipWithOneWrapperFolderBecomesWebsiteRootAndKeepsAssets() {
        val archive = zip(
            "demo/index.html" to "<html><head><title>Demo</title></head></html>",
            "demo/assets/site.css" to "body{color:#333}",
            "demo/assets/app.js" to "window.demoLoaded=true",
            "demo/icons/app.svg" to "<svg xmlns=\"http://www.w3.org/2000/svg\"/>",
            "__MACOSX/._index.html" to "metadata"
        )
        val imported = LocalSites(root).import(
            ByteArrayInputStream(archive),
            "demo.zip",
            LocalSites.ImportMode.ZIP
        )

        assertEquals(listOf("index.html"), imported.entries)
        assertEquals("index.html", imported.defaultEntry(chooseEntry = true))
        assertTrue(File(imported.folder, "index.html").isFile)
        assertEquals("body{color:#333}", File(imported.folder, "assets/site.css").readText())
        assertEquals("window.demoLoaded=true", File(imported.folder, "assets/app.js").readText())
        assertTrue(File(imported.folder, "icons/app.svg").isFile)
        assertFalse(File(imported.folder, "__MACOSX").exists())
    }

    @Test
    fun zipWithoutSingleWrapperKeepsRelativeDirectoryStructure() {
        val archive = zip(
            "index.html" to "<html><body>root</body></html>",
            "pages/help.html" to "<html><body>help</body></html>",
            "assets/app.js" to "window.ready=true"
        )
        val imported = LocalSites(root).import(
            ByteArrayInputStream(archive),
            "site.zip",
            LocalSites.ImportMode.ZIP
        )

        assertEquals("index.html", imported.entries.first())
        assertTrue(imported.entries.contains("pages/help.html"))
        assertEquals("window.ready=true", File(imported.folder, "assets/app.js").readText())
    }

    @Test
    fun zipEntrySelectionKeepsNestedPagesAndSharedAssetsOnTheSameSite() {
        val archive = zip(
            "site/index.html" to "<html><title>Landing page</title></html>",
            "site/pages/入口/index.htm" to """
                <html><link rel="stylesheet" href="../../assets/site.css">
                <script type="module" src="/assets/app.mjs"></script></html>
            """.trimIndent(),
            "site/assets/site.css" to "body{margin:0}",
            "site/assets/app.mjs" to "window.zipLoaded=true"
        )
        val imported = LocalSites(root).import(ByteArrayInputStream(archive), "site.zip", LocalSites.ImportMode.ZIP)

        assertNull(imported.defaultEntry(chooseEntry = true))
        assertEquals("index.html", imported.defaultEntry(chooseEntry = false))
        assertTrue(imported.entries.contains("pages/入口/index.htm"))
        assertEquals("index.htm", LocalSites.resolveSiteFile(imported.folder, "/pages/入口/")?.name)
        assertEquals("body{margin:0}", LocalSites.resolveSiteFile(imported.folder, "/assets/site.css")?.readText())
        assertEquals("window.zipLoaded=true", LocalSites.resolveSiteFile(imported.folder, "/assets/app.mjs")?.readText())
        assertNull(LocalSites.resolveSiteFile(imported.folder, "/../assets/app.mjs"))
    }

    @Test
    fun directoryImportCopiesHtmlAndAllSiblingResources() {
        val sources = listOf(
            LocalSites.ImportSource("index.html", openStream = {
                ByteArrayInputStream("<html><link rel=\"stylesheet\" href=\"css/app.css\"></html>".toByteArray())
            }),
            LocalSites.ImportSource("css", isDirectory = true),
            LocalSites.ImportSource("css/app.css", openStream = {
                ByteArrayInputStream("body{margin:0}".toByteArray())
            }),
            LocalSites.ImportSource("js/app.js", openStream = {
                ByteArrayInputStream("window.loaded=true".toByteArray())
            })
        )
        val imported = LocalSites(root).importDirectory(sources)

        assertEquals(listOf("index.html"), imported.entries)
        assertEquals("body{margin:0}", File(imported.folder, "css/app.css").readText())
        assertEquals("window.loaded=true", File(imported.folder, "js/app.js").readText())
    }

    @Test
    fun zipTraversalIsRejectedAndTemporarySiteIsRemoved() {
        val archive = zip(
            "site/index.html" to "<html></html>",
            "../escaped.txt" to "must not escape"
        )
        try {
            LocalSites(root).import(
                ByteArrayInputStream(archive),
                "unsafe.zip",
                LocalSites.ImportMode.ZIP
            )
            fail("ZIP path traversal should be rejected")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message.orEmpty().contains("路径"))
        }
        assertTrue(root.listFiles().isNullOrEmpty())
        assertFalse(File(root.parentFile, "escaped.txt").exists())
    }

    @Test
    fun explicitHtmlModeRejectsZipInput() {
        val archive = zip("index.html" to "<html></html>")
        try {
            LocalSites(root).import(
                ByteArrayInputStream(archive),
                "site.zip",
                LocalSites.ImportMode.HTML
            )
            fail("HTML mode must not silently import a ZIP archive")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message.orEmpty().contains("HTML"))
        }
    }

    private fun zip(vararg entries: Pair<String, String>): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { archive ->
            entries.forEach { (path, content) ->
                archive.putNextEntry(ZipEntry(path))
                archive.write(content.toByteArray())
                archive.closeEntry()
            }
        }
        return output.toByteArray()
    }
}
