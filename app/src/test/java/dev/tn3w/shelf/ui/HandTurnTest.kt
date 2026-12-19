package dev.tn3w.shelf.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HandTurnTest {
    @Test
    fun pageTurnedByHandDuringNarrationCounts() {
        assertEquals(1, handPagesRead(4, settled = 5, furthest = 4, spoken = 4))
    }

    @Test
    fun pageFollowingNarrationIsNotSaved() {
        assertNull(handPagesRead(4, settled = 5, furthest = 4, spoken = 5))
    }

    @Test
    fun pageTurnWithoutNarrationCounts() {
        assertEquals(1, handPagesRead(4, settled = 5, furthest = 4, spoken = null))
    }
}
