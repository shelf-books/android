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
            score =
            99 - it,
        )
    }

    @Test
    fun nextLaunchShowsTheRowsItWillCompute() {
        val recommender = Recommender(catalogue(stories))
        val saved = listOf(Saved(1, Shelf.Read, 0))
        HomeCache(file).write(HomeRows(7, recommender.rows(saved, 7)))

        val cached = HomeCache(file).read()
        val computed = recommender.rows(saved, cached.seed)

        assertTrue(cached.rows.isNotEmpty())
        assertEquals(computed.map { it.key }, cached.rows.map { it.key })
        assertEquals(computed.map { it.books }, cached.rows.map { it.books })
        assertEquals(computed.map { it.tag }, cached.rows.map { it.tag })
    }

    @Test
    fun missingOrBrokenCacheHasNoRows() {
        assertTrue(HomeCache(file).read().rows.isEmpty())
        file.writeText("{broken")
        assertTrue(HomeCache(file).read().rows.isEmpty())
    }
}
