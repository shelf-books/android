// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.ui

import dev.tn3w.shelf.data.Author
import dev.tn3w.shelf.data.SYNTHETIC
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PageWebsiteTest {
    @Test
    fun linksCatalogueAuthorSeriesAndBook() {
        assertEquals("https://shlf.bid/a/42", authorWebsite(Author(42, "Ada")))
        assertEquals("https://shlf.bid/series/7", seriesWebsite(7))
        assertEquals("https://shlf.bid/b/3/de", bookWebsite(3, "de"))
    }

    @Test
    fun linksTheEditorForAPage() {
        val expected = "https://shlf.bid/edit#page=/author/42/de"
        assertEquals(expected, editWebsite("author/42", "de"))
    }

    @Test
    fun skipsSyntheticAuthor() {
        assertNull(authorWebsite(Author(SYNTHETIC + 1, "Local")))
    }
}
