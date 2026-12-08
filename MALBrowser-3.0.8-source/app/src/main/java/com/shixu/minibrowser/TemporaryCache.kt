package com.shixu.minibrowser

import java.io.File

internal object TemporaryCache {
    private const val DAY = 24L * 60 * 60 * 1000
    private fun expiredCamera(cache: File): List<File> {
        val folder = File(cache, "camera")
        val cutoff = System.currentTimeMillis() - DAY
        return folder.listFiles().orEmpty().filter { it.isFile && it.canonicalFile.parentFile == folder.canonicalFile &&
            it.lastModified() in 1 until cutoff }
    }
    fun pruneCamera(cache: File) { expiredCamera(cache).forEach { it.delete() } }

    // WebView offers a clear operation but no portable byte-count API.
    fun estimate(cache: File): Pair<Long, Boolean> {
        val profile = File(cache, "org.chromium.android_webview")
        val dirs = listOf(File(profile,"Default/HTTP Cache"), File(profile,"Default/Cache"),
            File(profile,"HTTP Cache"), File(profile,"Cache")).filter { it.isDirectory }
        val bytes = dirs.sumOf { root -> root.walkTopDown().onEnter {
            it.canonicalPath == it.absolutePath
        }.filter { it.isFile }.sumOf { it.length() } }
        return (bytes + expiredCamera(cache).sumOf { it.length() }) to dirs.isNotEmpty()
    }
}
