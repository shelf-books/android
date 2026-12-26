// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.ui

import dev.tn3w.shelf.data.Tag
import dev.tn3w.shelf.data.parentGenres
import org.junit.Assert.assertEquals
import org.junit.Test

class ParentGenresTest {
    private fun tag(slug: String) = Tag(slug.length, slug, slug, "genre")

    @Test
    fun subGenresFoldIntoTheirParent() {
        val tags = listOf(
            "mystery",
            "crime",
            "thriller",
            "romance",
            "contemporary-romance",
        )
            .map(::tag)

        val parents = parentGenres(tags).map { it.slug }

        assertEquals(listOf("mystery", "romance"), parents)
    }
}
