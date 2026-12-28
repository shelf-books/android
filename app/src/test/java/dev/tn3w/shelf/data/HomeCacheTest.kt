// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HomeCacheTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val file by lazy { folder.root.resolve("home.json") }
    private val stories = (1..40).map {
        Fixture(
            it, "Story $it", "Writer $it", listOf("fiction", "fantasy"),
            score = 99 - it,
        )
    }

    @Test
    fun nextLaunchShowsTheSameRows() {
        val saved = listOf(Saved(1, Shelf.Read, 0))
        val rows = Recommender(catalogue(stories)).rows(saved)
        HomeCache(file).write(rows)

        val cached = HomeCache(file).read()

        assertTrue(cached.isNotEmpty())
        assertEquals(rows.map { it.key }, cached.map { it.key })
        assertEquals(rows.map { it.books }, cached.map { it.books })
        assertEquals(rows.map { it.tag }, cached.map { it.tag })
        assertEquals(rows.map { it.whys }, cached.map { it.whys })
    }

    @Test
    fun missingOrBrokenCacheHasNoRows() {
        assertTrue(HomeCache(file).read().isEmpty())
        file.writeText("{broken")
        assertTrue(HomeCache(file).read().isEmpty())
    }
}
