package dev.tn3w.shelf.data

import org.junit.Assert.assertEquals
import org.junit.Test

private val tolkien = Searcher(
    catalogue(
        listOf(
            Fixture(1, "The Hobbit", "J.R.R. Tolkien", score = 9),
            Fixture(2, "Tolkien", "Humphrey Carpenter", score = 3),
            Fixture(3, "The History of Middle-earth", "Christopher Tolkien", score = 2),
        ),
    ),
)

class SearchRankingTest {
    @Test
    fun popularAuthorComesBeforeLongerKnownName() {
        val authors = tolkien.authors(tolkien.lookup("tolkien")).map { it.name }

        assertEquals("J.R.R. Tolkien", authors.first())
    }

    @Test
    fun popularBookByAuthorBeatsLesserTitleMatch() {
        assertEquals(1, tolkien.search("tolkien").first().work)
    }
}
