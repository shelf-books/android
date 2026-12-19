package dev.tn3w.shelf.data

import org.junit.Assert.assertEquals
import org.junit.Test

class ShelfOnReadTest {
    @Test
    fun wantedBookBecomesReadingOnceRead() {
        assertEquals(Shelf.Reading, shelfOnRead(Shelf.Want))
    }

    @Test
    fun otherShelvesStay() {
        listOf(Shelf.Reading, Shelf.Read, Shelf.Abandoned).forEach {
            assertEquals(it, shelfOnRead(it))
        }
    }
}
