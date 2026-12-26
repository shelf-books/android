// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.ui

import dev.tn3w.shelf.data.Saved
import dev.tn3w.shelf.data.Shelf
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SupportTest {
    private val day = 86_400_000L
    private val now = 100 * day

    private fun saved(work: Int, shelf: Shelf, addedDaysAgo: Int) =
        Saved(work, shelf, updated = now, added = now - addedDaysAgo * day)

    private fun finished(count: Int, addedDaysAgo: Int) =
        (1..count).map { saved(it, Shelf.Read, addedDaysAgo) }

    @Test
    fun asksAfterThreeFinishedBooksAndAWeek() {
        assertTrue(askForSupport(finished(3, 8), now, asked = false))
    }

    @Test
    fun neverAsksTwice() {
        assertFalse(askForSupport(finished(5, 30), now, asked = true))
    }

    @Test
    fun waitsForEnoughFinishedBooks() {
        val books = finished(2, 30) + saved(9, Shelf.Reading, 30)
        assertFalse(askForSupport(books, now, asked = false))
    }

    @Test
    fun waitsAWeekOfUse() {
        assertFalse(askForSupport(finished(4, 3), now, asked = false))
    }
}
