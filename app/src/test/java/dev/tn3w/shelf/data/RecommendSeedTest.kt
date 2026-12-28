// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

private val MAGIC = listOf("fiction", "fantasy", "magic")
private val CRIME = listOf("fiction", "crime")

private fun book(
    work: Int,
    tags: List<String> = MAGIC,
    author: String = "Writer $work",
    title: String = "Tale $work",
    series: String? = null,
    year: Int = 0,
    score: Int = 5,
    rating: Double = 4.0,
) = Fixture(
    work,
    title,
    author,
    tags,
    series,
    year = year,
    score = score,
    rating = rating,
)

private val FILLER = (1000..1039).map { book(it, listOf("nonfiction"), score = 1) }

private fun shelf(books: List<Fixture>, language: String = "en") = (books + FILLER).let {
    Catalogue(language, listOf(segment(it)), Ranks(ranksBuffer(it)))
}

private fun Catalogue.similar(vararg works: Int) =
    Recommender(this).similar(books(works.toList()), 10).keys.map { it.work }

private fun saved(work: Int, at: Long, stars: Int = 0) =
    Saved(work, Shelf.Read, updated = at, rating = stars, added = at)

private fun Catalogue.forReaderOf(vararg saved: Saved, hidden: Set<Int> = emptySet()) =
    Recommender(this).rows(saved.toList(), hidden)
        .filter { it.kind == RowKind.Because }
        .flatMap { it.books }
        .map { it.work }

private fun author(name: String) = Author(numberOf(name), name)

class SimilarTest {
    @Test
    fun authorSeedRecommendsOtherAuthors() {
        val books = (1..4).map { book(it, CRIME, author = "Ann Sleuth") } +
            (10..19).map { book(it, CRIME) }
        val found = Recommender(shelf(books)).similarToAuthor(author("Ann Sleuth")).keys
        assertTrue(found.isNotEmpty())
        assertTrue(found.none { it.author == "Ann Sleuth" })
    }

    @Test
    fun ownSeriesAndAuthorStayOut() {
        val books = (1..3).map { book(it, author = "Saga Smith", series = "Ember") } +
            book(4, author = "Saga Smith", title = "Ember Rising") +
            (10..19).map { book(it) }
        val found = shelf(books).similar(1)
        assertTrue(found.isNotEmpty())
        assertTrue(found.none { it in 1..4 })
    }

    @Test
    fun oneAuthorCannotFloodTheList() {
        val books = (1..12).map { book(it, author = "Prolific", score = 40) } +
            (20..32).map { book(it) }
        val found = shelf(books).similar(20)
        assertEquals(10, found.size)
        assertEquals(1, found.count { it in 1..12 })
    }

    @Test
    fun severalBooksAllShapeTheList() {
        val books = (1..10).map { book(it, MAGIC) } + (11..20).map { book(it, CRIME) }
        val found = shelf(books).similar(1, 11)
        assertTrue(found.any { it in 2..10 } && found.any { it in 12..20 })
        assertTrue(found.none { it == 1 || it == 11 })
    }

    @Test
    fun onlyBooksSharingATellingTagAreSimilar() {
        val books = listOf(book(1), book(2)) + (10..14).map { book(it, CRIME) }
        assertEquals(listOf(2), shelf(books).similar(1).filter { it !in 10..14 })
    }

    @Test
    fun reasonsNameTopicsAndOnlyBooksThatWereRead() {
        val books = (1..9).map { book(it) } + (10..19).map { book(it, CRIME) }
        val recommender = Recommender(shelf(books))
        fun whys(saved: Saved) = recommender.rows(listOf(saved))
            .first { it.kind == RowKind.Because }.whys.values
        val wanted = whys(Saved(1, Shelf.Want, 0))
        assertTrue(wanted.all { it.books.isEmpty() && it.topics.isNotEmpty() })
        val read = whys(saved(1, 1))
        assertTrue(read.all { it.books == listOf("Tale 1") && it.topics.isNotEmpty() })
    }

    @Test
    fun titleLanguageHeuristic() {
        assertTrue(isLocalTitle("Die Therapie", "de"))
        assertTrue(isLocalTitle("Sakrileg", "de"))
        assertFalse(isLocalTitle("The Silent Patient", "de"))
        assertTrue(isLocalTitle("채식주의자", "ko"))
        assertFalse(isLocalTitle("Catching Fire", "ko"))
        assertTrue(isLocalTitle("The Hobbit", "en"))
        assertFalse(isLocalTitle("Le petit prince", "en"))
        assertTrue(isLocalTitle("L'étranger", "fr"))
    }

    @Test
    fun tagBooksSortByPopularityOrRating() {
        val books = listOf(
            book(1, CRIME, score = 30, rating = 3.5),
            book(2, CRIME, score = 20, rating = 4.8),
            book(3, CRIME, score = 10, rating = 4.2),
        )
        val catalogue = shelf(books)
        val crime = catalogue.tagBySlug.getValue("crime").id
        fun order(sort: TagSort) =
            Recommender(catalogue).popular(3, crime, sort).map { it.work }
        assertEquals(listOf(1, 2, 3), order(TagSort.Popular))
        assertEquals(listOf(2, 3, 1), order(TagSort.Rated))
    }
}

class ReaderRowsTest {
    @Test
    fun ownedHiddenAndOtherEditionsStayOut() {
        val books = (1..20).map { book(it) } +
            listOf(30, 31).map { book(it, title = "The Dragon Road") }
        val library = ((1..5) + 30).map { saved(it, it.toLong()) }.toTypedArray()
        val found = shelf(books).forReaderOf(*library, hidden = setOf(6, 7))
        assertTrue(found.isNotEmpty())
        assertTrue(found.none { it in 1..7 || it in 30..31 })
    }

    @Test
    fun lowRatedBooksDoNotShapeTheRows() {
        val books = (1..10).map { book(it, MAGIC) } + (11..20).map { book(it, CRIME) }
        val found = shelf(books)
            .forReaderOf(saved(11, 1, stars = 4), saved(1, 100, stars = 1))
        assertEquals(found.filter { it in 12..20 }.take(5), found.take(5))
    }

    @Test
    fun rowsAreTheSameEveryTime() {
        val catalogue = shelf((1..30).map { book(it) })
        val library = arrayOf(saved(1, 1), saved(2, 2, stars = 5))
        val found = catalogue.forReaderOf(*library)
        assertEquals(found, catalogue.forReaderOf(*library))
        assertEquals(found.distinct(), found)
    }
}

class CatalogueSignalTest {
    @Test
    fun indexesOfHandlesRunsAndMisses() {
        val first = (1..9 step 2).map { book(it) }
        val second = (2..10 step 2).map { book(it) }
        val all = first + second
        val catalogue = Catalogue(
            "en",
            listOf(segment(first), segment(second, pack = "fantasy")),
            Ranks(ranksBuffer(all)),
        )
        val items = intArrayOf(1, 5, 9, 2, 4, 10, 7, 99, 3)
        val found = catalogue.indexesOf(items)
        items.zip(found.toList()).forEach { (work, index) ->
            if (work == 99) {
                assertEquals(-1, index)
            } else {
                assertEquals(work, catalogue.workAt(index))
            }
        }
    }

    @Test
    fun authorWorksIgnoresNamesakes() {
        val books = (1..3).map { book(it, author = "Ann Jones") } +
            (4..9).map { book(it, author = "Ann Smith $it") }
        val catalogue = shelf(books)
        assertEquals(listOf(1, 2, 3), catalogue.authorWorks(author("Ann Jones")).sorted())
    }
}
