package com.shixu.minibrowser

import org.junit.Assert.assertEquals
import org.junit.Test

class SiteStorageTest {
    @Test
    fun retainingAnotherEntryProtectsSharedDomainStorage() {
        val selected = SiteStorage.key("chat.example.com")
        val retained = SiteStorage.key("account.example.com")
        assertEquals("example.com", selected)
        assertEquals(emptySet<String>(), SiteStorage.clearableSites(setOf(selected), setOf(retained)))
        assertEquals(setOf("example.com"), SiteStorage.clearableSites(setOf(selected), emptySet()))
    }

    @Test
    fun legacyAliasesShareAnImportIdAndAreNotPurgedAcrossRetainedLocalSites() {
        val removed = SiteStorage.key("123e4567-e89b-12d3-a456-426614174000.mal.invalid")
        val retained = SiteStorage.key("123e4567-e89b-12d3-a456-426614174001-mal.invalid")
        assertEquals("123e4567-e89b-12d3-a456-426614174000-mal.invalid", removed)
        assertEquals(setOf(removed), SiteStorage.engineTargets(setOf(removed), setOf(retained)))
        assertEquals(setOf(removed, "mal.invalid"), SiteStorage.engineTargets(setOf(removed), emptySet()))
    }

    @Test
    fun removingOneSiteDoesNotClearAPublicSuffix() {
        val removed = setOf(SiteStorage.key("com"), SiteStorage.key("mal.invalid"), SiteStorage.key("site.org"))
        assertEquals(setOf("site.org"), SiteStorage.clearableSites(removed, emptySet()))
    }
}
