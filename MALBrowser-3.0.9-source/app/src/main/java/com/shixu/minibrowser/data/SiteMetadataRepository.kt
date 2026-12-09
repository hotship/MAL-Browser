package com.shixu.minibrowser.data

/**
 * One metadata record per canonical page/site URL. Legacy saved_website and
 * website_shortcut rows remain the UI-facing indexes during the migration.
 */
class SiteMetadataRepository(private val database: BrowserDatabase) {
    fun get(url: String): SiteMetadata? = database.getSiteMetadata(siteKey(url))

    fun record(
        url: String,
        canonicalUrl: String? = null,
        startUrl: String? = null,
        scope: String? = null,
        title: String? = null,
        name: String? = null,
        shortName: String? = null,
        iconUrl: String? = null,
        iconLocalPath: String? = null,
        iconSource: String? = null,
        iconQuality: Int? = null,
        isLocalSite: Boolean? = null,
        localRoot: String? = null,
        localEntry: String? = null,
        metadataStatus: String? = null
    ): SiteMetadata {
        val key = siteKey(url)
        val old = database.getSiteMetadata(key)
        val acceptsIcon = !iconLocalPath.isNullOrBlank() &&
            (iconQuality ?: 0) >= (old?.iconQuality ?: 0)
        val result = SiteMetadata(
            siteKey = key,
            originalUrl = old?.originalUrl ?: url,
            canonicalUrl = canonicalUrl?.takeIf(String::isNotBlank) ?: old?.canonicalUrl ?: key,
            startUrl = startUrl?.takeIf(String::isNotBlank) ?: old?.startUrl,
            scope = scope?.takeIf(String::isNotBlank) ?: old?.scope,
            title = title?.takeIf(String::isNotBlank) ?: old?.title,
            name = name?.takeIf(String::isNotBlank) ?: old?.name,
            shortName = shortName?.takeIf(String::isNotBlank) ?: old?.shortName,
            iconUrl = iconUrl?.takeIf(String::isNotBlank) ?: old?.iconUrl,
            iconLocalPath = if (acceptsIcon) iconLocalPath else old?.iconLocalPath,
            iconSource = if (acceptsIcon) {
                iconSource?.takeIf(String::isNotBlank) ?: old?.iconSource
            } else {
                old?.iconSource ?: iconSource?.takeIf(String::isNotBlank)
            },
            iconQuality = if (acceptsIcon) (iconQuality ?: 0).coerceIn(0, 100) else old?.iconQuality ?: 0,
            isLocalSite = isLocalSite ?: old?.isLocalSite ?: false,
            localRoot = localRoot?.takeIf(String::isNotBlank) ?: old?.localRoot,
            localEntry = localEntry?.takeIf(String::isNotBlank) ?: old?.localEntry,
            updatedAt = System.currentTimeMillis(),
            metadataStatus = metadataStatus?.takeIf(String::isNotBlank) ?: old?.metadataStatus ?: "partial"
        )
        database.upsertSiteMetadata(result)
        return result
    }

    private fun siteKey(url: String): String = url.substringBefore('#').trim().ifBlank { url.trim() }
}
