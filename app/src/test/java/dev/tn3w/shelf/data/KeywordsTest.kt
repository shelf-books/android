package dev.tn3w.shelf.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KeywordsTest {

    @Test
    fun removingOneKeywordLeavesTheOthersAsTheyWere() {
        val keywords = Keywords().include(1).include(2).include(3)

        val removed = keywords.remove(2)

        assertEquals(listOf(1, 3), removed.included)
        assertTrue(removed.excluded.isEmpty())
    }

    @Test
    fun selectingAgainKeepsEveryKeywordOnce() {
        val keywords = Keywords().include(1).include(2).include(1)

        assertEquals(listOf(2, 1), keywords.included)
    }

    @Test
    fun flippingMovesAKeywordBetweenIncludedAndExcluded() {
        val excluded = Keywords().include(1).include(2).flip(1)

        assertEquals(listOf(2), excluded.included)
        assertEquals(listOf(1), excluded.excluded)
        assertEquals(listOf(2, 1), excluded.flip(1).included)
        assertTrue(excluded.flip(1).excluded.isEmpty())
    }

    @Test
    fun booksNeedEveryIncludedAndNoExcludedKeyword() {
        val keywords = Keywords().include(1).include(2).exclude(3)

        assertTrue(keywords.matches(Book(1, "Both", tags = listOf(1, 2, 4))))
        assertFalse(keywords.matches(Book(2, "One", tags = listOf(1))))
        assertFalse(keywords.matches(Book(3, "Excluded", tags = listOf(1, 2, 3))))
    }

    @Test
    fun keywordWishKeepsIncludedAndExcludedTags() {
        val tags = (0..3).map { Tag(it, "tag-$it", "Tag $it", "genre") }

        val wish = Keywords().include(1).exclude(3).wish(tags)

        assertEquals(listOf(1), wish.tags.map { it.id })
        assertEquals(listOf(3), wish.excluded.map { it.id })
    }

    @Test
    fun resultFilterKeepsGenreAndEra() {
        val books = listOf(
            Book(1, "Old", year = 1850, tags = listOf(5)),
            Book(2, "New", year = 2021, tags = listOf(5)),
            Book(3, "Other", year = 2022),
        )

        val shown = books.filtered(SearchFilter(5, 2020..9999))

        assertEquals(listOf(2), shown.map { it.work })
    }
}
