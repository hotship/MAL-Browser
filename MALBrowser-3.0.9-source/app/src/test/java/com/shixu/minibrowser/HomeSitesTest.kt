package com.shixu.minibrowser

import com.shixu.minibrowser.data.SavedWebsite
import org.junit.Assert.*
import org.junit.Test

class HomeSitesTest {
    private val a = SavedWebsite(1, "小手机", "https://example.org/app?profile=A", null, "常用", 1)
    private val b = a.copy(id = 2, url = "https://example.org/app?profile=B")

    @Test fun duplicateNamesRemainDistinctAndSearchReturnsOriginalEntry() {
        val sites = listOf(a, b)
        assertNotEquals(HomeSites.label(a), HomeSites.label(b))
        assertEquals(sites, HomeSites.search(sites, "小手机"))
        assertSame(b, HomeSites.search(sites, " profile=b ").single())
    }

    @Test fun staleEditCannotModifyAnotherRecord() {
        assertTrue(HomeSites.sameEntry(b, b.copy(lastOpenedAt = 8)))
        assertFalse(HomeSites.sameEntry(b, a))
        assertFalse(HomeSites.sameEntry(b, null))
        assertFalse(HomeSites.sameEntry(b, b.copy(id = 3)))
        assertFalse(HomeSites.sameEntry(b, b.copy(url = a.url)))
    }
}
