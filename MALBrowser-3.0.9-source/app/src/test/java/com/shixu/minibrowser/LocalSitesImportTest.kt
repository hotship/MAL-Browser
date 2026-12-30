package com.shixu.minibrowser

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        assertEquals(archive.size.toLong(), imported.sourceBytes)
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

    @Test
    fun htmlKeepsTheSourceSizeAndUsesTheStagedEntry() {
        val html = "<html>时序</html>".toByteArray()
        val site = LocalSites(root).import(html.inputStream(), "时序.html", LocalSites.ImportMode.HTML)
        assertEquals(html.size.toLong(), site.sourceBytes)
        assertEquals("index.html", site.preferredEntry())
    }

    @Test
    fun directoryPreviewCountsBytesAndCanChooseTheOnlyNestedIndex() {
        val content = "<html>hello</html>".toByteArray()
        val site = LocalSites(root).importDirectory(
            listOf("help.htm", "www/Index.HTML", "www/script.js").map { path ->
                LocalSites.ImportSource(path, openStream = { content.inputStream() })
            }
        )
        assertEquals(content.size * 3L, site.sourceBytes)
        assertEquals("www/Index.HTML", site.preferredEntry())
    }

    @Test
    fun entryChoicePrefersRootAndDefersAmbiguousSitesToTheUser() {
        fun preferred(vararg files: String) = LocalSites.Imported(root, files.toList()).preferredEntry()
        assertEquals("INDEX.htm", preferred("dir/index.html", "INDEX.htm", "a.html"))
        assertEquals("start.html", preferred("start.html"))
        assertEquals(null, preferred("a.html", "b.html"))
        assertEquals(null, preferred("a/index.html", "b/index.htm"))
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
