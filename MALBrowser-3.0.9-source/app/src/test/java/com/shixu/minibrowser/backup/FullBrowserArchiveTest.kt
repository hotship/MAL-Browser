package com.shixu.minibrowser.backup

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files

class FullBrowserArchiveTest {
    private val root = Files.createTempDirectory("mal-full-archive-test").toFile()
    private val data = File(root, "data").apply { mkdirs() }
    private val privateDir = File(root, "private").apply { mkdirs() }
    private val password = "mal-archive-test-password".toCharArray()

    @After
    fun cleanUp() {
        password.fill('\u0000')
        root.deleteRecursively()
    }

    @Test
    fun exportAndRestoreRoundTripPreservesBrowserDataAndExcludesCaches() {
        write("databases/browser.db", "db-original")
        write("databases/browser.db-wal", "wal-original")
        write("shared_prefs/mal_browser_settings.xml", "settings-original")
        write("files/local_sites/index.html", "<h1>local-original</h1>")
        write("app_webview/Default/Cookies", "cookies-original")
        write("app_webview/Default/Cache/transient", "do-not-back-up")

        val bytes = export()
        write("databases/browser.db", "db-mutated")
        write("shared_prefs/mal_browser_settings.xml", "settings-mutated")
        write("files/local_sites/index.html", "local-mutated")
        write("app_webview/Default/Cookies", "cookies-mutated")

        archive().restore(ByteArrayInputStream(bytes), password)

        assertEquals("db-original", read("databases/browser.db"))
        assertEquals("wal-original", read("databases/browser.db-wal"))
        assertEquals("settings-original", read("shared_prefs/mal_browser_settings.xml"))
        assertEquals("<h1>local-original</h1>", read("files/local_sites/index.html"))
        assertEquals("cookies-original", read("app_webview/Default/Cookies"))
        assertFalse(File(data, "app_webview/Default/Cache/transient").exists())
    }

    @Test
    fun cefriumPersistentProfileIsBackedUpButTransientCachesAreExcluded() {
        write("cefrium/profile-mal/Default/Cookies", "cefrium-cookie-db")
        write("cefrium/profile-mal/Default/Local Storage/leveldb/000001.log", "cefrium-local-storage")
        write("cefrium/profile-mal/Default/Cache/transient", "do-not-back-up")

        val bytes = export()
        File(data, "cefrium").deleteRecursively()

        archive().restore(ByteArrayInputStream(bytes), password)

        assertEquals("cefrium-cookie-db", read("cefrium/profile-mal/Default/Cookies"))
        assertEquals("cefrium-local-storage", read("cefrium/profile-mal/Default/Local Storage/leveldb/000001.log"))
        assertFalse(File(data, "cefrium/profile-mal/Default/Cache/transient").exists())
    }

    @Test
    fun pendingChromiumMigrationStateSurvivesFullBackupAndRestore() {
        write(
            "files/cefrium_migration_pending/origin-state.json",
            """{"origin":"https://example.com","cookies":"session=preserved","localStorage":{"token":"preserved"}}"""
        )

        val bytes = export()
        write("files/cefrium_migration_pending/origin-state.json", "mutated")
        archive().restore(ByteArrayInputStream(bytes), password)

        assertEquals(
            """{"origin":"https://example.com","cookies":"session=preserved","localStorage":{"token":"preserved"}}""",
            read("files/cefrium_migration_pending/origin-state.json")
        )
    }

    @Test
    fun wrongPasswordAndTamperingNeverReplaceLiveData() {
        write("databases/browser.db", "known-good-live-data")
        val bytes = export()
        write("databases/browser.db", "must-survive-failed-restore")

        assertTrue(runCatching {
            archive().restore(ByteArrayInputStream(bytes), "incorrect-password".toCharArray())
        }.isFailure)
        assertEquals("must-survive-failed-restore", read("databases/browser.db"))

        val tampered = bytes.copyOf()
        val index = tampered.size - 20
        tampered[index] = (tampered[index].toInt() xor 0x55).toByte()
        assertTrue(runCatching {
            archive().restore(ByteArrayInputStream(tampered), password)
        }.isFailure)
        assertEquals("must-survive-failed-restore", read("databases/browser.db"))
    }

    @Test
    fun interruptedRestoreRollsBackToPreviousData() {
        write("databases/browser.db", "partially-restored")
        val staging = File(privateDir, "mal-archive-restore")
        val previous = File(staging, "previous/databases/browser.db")
        previous.parentFile?.mkdirs()
        previous.writeText("previous-good-data")
        File(staging, "restore.plan").apply {
            parentFile?.mkdirs()
            writeText("databases/browser.db")
        }

        assertTrue(archive().recoverInterruptedRestore())
        assertEquals("previous-good-data", read("databases/browser.db"))
    }

    @Test
    fun browserDataLeaseIsExclusiveAndCanBeReacquired() {
        val leaseDirectory = File(root, "lease").apply { mkdirs() }
        val first = BrowserDataLease.tryAcquire(leaseDirectory)
        assertTrue(first != null)
        assertNull(BrowserDataLease.tryAcquire(leaseDirectory))
        first!!.close()
        val afterRelease = BrowserDataLease.tryAcquire(leaseDirectory)
        assertTrue(afterRelease != null)
        afterRelease!!.close()
    }

    private fun archive() = FullBrowserArchive(data, privateDir)

    private fun export(): ByteArray {
        val output = ByteArrayOutputStream()
        archive().export(output, password)
        return output.toByteArray()
    }

    private fun write(path: String, value: String) {
        val file = File(data, path)
        file.parentFile?.mkdirs()
        file.writeText(value)
    }

    private fun read(path: String) = File(data, path).readText()
}
