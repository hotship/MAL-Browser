package com.shixu.minibrowser.data

data class SiteMetadata(
    val siteKey: String,
    val originalUrl: String,
    val canonicalUrl: String,
    val startUrl: String?,
    val scope: String?,
    val title: String?,
    val name: String?,
    val shortName: String?,
    val iconUrl: String?,
    val iconLocalPath: String?,
    val iconSource: String?,
    val iconQuality: Int,
    val isLocalSite: Boolean,
    val localRoot: String?,
    val localEntry: String?,
    val updatedAt: Long,
    val metadataStatus: String
)
