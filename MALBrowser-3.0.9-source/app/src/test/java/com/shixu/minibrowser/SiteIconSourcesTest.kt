package com.shixu.minibrowser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class SiteIconSourcesTest {
    @Test
    fun usesDesktopIconBeforeLegacyHomepagePlaceholder() {
        assertEquals(
            listOf("shortcut_icons/site.png", "website_icons/site_123.png", "website_icons/cached.png"),
            SiteIconSources.paths("website_icons/site_123.png", listOf("shortcut_icons/site.png"), "website_icons/cached.png")
        )
    }

    @Test
    fun preservesChosenIconAndSkipsDuplicatePaths() {
        assertEquals(
            listOf("website_icons/custom_123.png", "shortcut_icons/site.png"),
            SiteIconSources.paths(
                "website_icons/custom_123.png", listOf("shortcut_icons/site.png"), "shortcut_icons/site.png"
            )
        )
    }

    @Test
    fun generatedDesktopPlaceholderDoesNotHideARealHomepageIcon() {
        assertEquals(
            listOf("website_icons/real.png", "shortcut_icons/fallback_site.png"),
            SiteIconSources.paths("website_icons/real.png", listOf("shortcut_icons/fallback_site.png"), null)
        )
    }

    @Test
    fun ignoresPageAnchorsAndKeepsDistinctPathsAndQueries() {
        val page = "https://example.com/chat?profile=one"
        assertEquals(SiteIconSources.key(page), SiteIconSources.key("$page#menu"))
        assertEquals(SiteIconSources.key("https://example.com"), SiteIconSources.key("https://example.com/"))
        assertNotEquals(SiteIconSources.key(page), SiteIconSources.key("https://example.com/chat?profile=two"))
        assertNotEquals(SiteIconSources.key(page), SiteIconSources.key("https://example.com/other?profile=one"))
    }
}
