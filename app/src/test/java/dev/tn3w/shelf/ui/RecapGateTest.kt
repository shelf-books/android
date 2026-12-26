// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.ui

import dev.tn3w.shelf.data.MonthStats
import dev.tn3w.shelf.data.Recap
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.YearMonth

class RecapGateTest {
    private val december = LocalDate.of(2001, 12, 10)

    private fun recap(pages: Int, days: Int): Recap {
        val month = MonthStats(YearMonth.from(december), pages, emptyList(), emptyList())
        val readingDays = (1..days).associate { december.withDayOfMonth(it) to 10 }
        return Recap(december.year, listOf(month), emptyList(), readingDays)
    }

    @Test
    fun recapNeedsRealReading() {
        assertFalse(recap(pages = 0, days = 0).showsRecap(december))
        assertFalse(recap(pages = 20, days = 1).showsRecap(december))
        assertTrue(recap(pages = 200, days = 5).showsRecap(december))
    }

    @Test
    fun recapOnlyAroundTheTurnOfTheYear() {
        val reading = recap(pages = 200, days = 5)

        assertTrue(reading.showsRecap(december.plusMonths(1)))
        assertFalse(reading.showsRecap(december.withMonth(6)))
    }
}
