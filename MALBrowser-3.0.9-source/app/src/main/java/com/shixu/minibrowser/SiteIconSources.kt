package com.shixu.minibrowser

internal object SiteIconSources {
    fun key(url: String): String {
        val address = url.substringBefore('#').trim()
        val uri = runCatching { java.net.URI(address) }.getOrNull() ?: return address
        if (uri.rawAuthority == null || !uri.rawPath.isNullOrEmpty()) return address
        return address.substringBefore('?') + "/" + (uri.rawQuery?.let { "?$it" } ?: "")
    }

    fun isManuallySelected(path: String?): Boolean {
        val fileName = path?.substringAfterLast('/')?.substringAfterLast('\\') ?: return false
        // Older versions used the same prefix for preview saves and manually selected images.
        return fileName.startsWith("custom_") || fileName.startsWith("tested_")
    }

    fun paths(saved: String?, desktop: List<String>, cached: String?): List<String> {
        val (desktopIcons, placeholders) = desktop.partition { !it.substringAfterLast('/').startsWith("fallback_") }
        val candidates = if (isManuallySelected(saved)) {
            listOf(saved) + desktopIcons + cached
        } else {
            desktopIcons + listOf(saved, cached)
        } + placeholders
        return candidates.filterNotNull().filter(String::isNotBlank).distinct()
    }
}
