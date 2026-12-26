package com.shixu.minibrowser

import com.shixu.minibrowser.data.SavedWebsite

/** Titles and even hosts can be identical for different small-phone entries. */
internal object HomeSites {
    fun label(site: SavedWebsite) = "${site.title} · ${site.category}\n${site.url}"

    fun search(sites: List<SavedWebsite>, input: String): List<SavedWebsite> {
        val query = input.trim()
        return sites.filter { it.title.contains(query, ignoreCase = true) || it.url.contains(query, ignoreCase = true) }
    }

    fun sameEntry(selected: SavedWebsite, current: SavedWebsite?): Boolean =
        current != null && current.id == selected.id && current.url == selected.url
}
