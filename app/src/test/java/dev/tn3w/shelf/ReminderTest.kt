// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf

import dev.tn3w.shelf.data.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.LocalTime

class ReminderTest {
    private val evening = 20 * 60

    @Test
    fun remindsLaterTodayBeforeTheChosenTime() {
        val now = LocalDateTime.of(2024, 3, 9, 19, 59)
        assertEquals(LocalDateTime.of(2024, 3, 9, 20, 0), nextReminder(now, evening))
    }

    @Test
    fun remindsTomorrowOnceTheChosenTimeHasCome() {
        val now = LocalDateTime.of(2024, 12, 31, 20, 0)
        assertEquals(LocalDateTime.of(2025, 1, 1, 20, 0), nextReminder(now, evening))
    }

    @Test
    fun outOfRangeTimesStayWithinTheDay() {
        assertEquals(LocalTime.MIDNIGHT, reminderTime(-5))
        assertEquals(LocalTime.of(23, 59), reminderTime(DAY_MINUTES + 30))
    }

    @Test
    fun remindsOnlyWithADailyGoal() {
        assertFalse(Settings().reminds)
        assertTrue(Settings(reminder = true).reminds)
        assertFalse(Settings(reminder = true, dailyGoal = 0).reminds)
    }
}
