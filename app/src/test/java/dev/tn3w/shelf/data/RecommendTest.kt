// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

private val FANTASY = listOf("fiction", "fantasy", "magic")

private fun fantasy(work: Int, series: String? = null): Fixture {
    val score = if (series == null) 1 + work % 7 else 0
    return Fixture(work, "Tale $work", "Writer $work", FANTASY, series, score = score)
}

private fun space(work: Int) =
    Fixture(work, "Orbit $work", "Pilot $work", listOf("fiction", "space"), score = 9)

private val BOOKS = listOf(1, 2, 3).map { fantasy(it, "Ember") } +
    listOf(11, 12).map { fantasy(it, "Frost") } +
    (20..29).map(::fantasy) +
    (40..45).map(::space)

private val shelfCatalogue = catalogue(BOOKS)
private val recommender = Recommender(shelfCatalogue)

private val LIBRARY = setOf(1, 11)

private fun rows(hidden: Set<Int> = emptySet()) =
    recommender.rows(LIBRARY.map { Saved(it, Shelf.Read, 0) }, seed = 7, hidden = hidden)

private fun List<HomeRow>.works() = map { row -> row.kind to row.books.map { it.work } }

class RecommendTest {
    @Test
    fun rowsSkipLibraryHiddenAndRepeats() {
        val rows = rows(hidden = setOf(21))
        val works = rows.flatMap { row -> row.books.map { it.work } }
        val personal = rows.takeWhile { it.kind != RowKind.Popular }
            .flatMap { row -> row.books.map { it.work } }
        assertTrue(rows.any { it.kind == RowKind.Because })
        assertTrue(works.none { it in LIBRARY + 21 })
        assertEquals(personal.distinct(), personal)
    }

    @Test
    fun readersKeepPopularAndStarterRowsWithoutTheirBooks() {
        val rows = recommender.rows(listOf(Saved(40, Shelf.Read, 0)), seed = 7, size = 4)
        val popular = rows.first { it.kind == RowKind.Popular }.books.map { it.work }
        assertTrue(popular.size > 1 && 40 !in popular)
        assertTrue(rows.any { it.kind == RowKind.Starters })
    }

    @Test
    fun popularRowForNewReadersSkipsHidden() {
        val popular = recommender.rows(emptyList()).first().books.map { it.work }
        val hidden = popular.take(2).toSet()
        val rows = recommender.rows(emptyList(), hidden = hidden)
        assertEquals(RowKind.Popular, rows.first().kind)
        assertTrue(rows.flatMap { it.books }.none { it.work in hidden })
    }

    @Test
    fun newReadersGetSeriesStartersAndGenreRows() {
        val rows = recommender.rows(emptyList(), size = 4)
        val starters = rows.first { it.kind == RowKind.Starters }.books.map { it.work }
        assertTrue(starters.containsAll(listOf(1, 11)))
        assertTrue(starters.none { it in listOf(2, 3, 12) })
        val genres = rows.filter { it.kind == RowKind.Genre }.map { it.tag?.slug }
        assertEquals("fiction", genres.first())
    }

    @Test
    fun showAllStartersListsOnlySeriesOpeners() {
        val starters = recommender.starters(40).map { it.work }
        assertTrue(starters.containsAll(listOf(1, 11)))
        assertTrue(starters.none { it in listOf(2, 3, 12) })
    }

    @Test
    fun seriesRowOffersNextUnreadVolume() {
        fun series(hidden: Set<Int>) =
            rows(hidden).works().first { it.first == RowKind.Series }.second
        assertEquals(listOf(2, 12, 3), series(emptySet()))
        assertEquals(listOf(3, 12), series(setOf(2)))
    }

    @Test
    fun seriesRowShowsFollowingVolumesForSingleBook() {
        val rows = recommender.rows(listOf(Saved(1, Shelf.Reading, 0)), seed = 7)
        val series = rows.works().first { it.first == RowKind.Series }.second
        assertEquals(listOf(2, 3), series)
    }

    private fun offered(vararg saved: Saved) = recommender.rows(saved.toList(), seed = 7)
        .flatMap { row -> row.books.map { it.work } }

    private fun volume(work: Int, shelf: Shelf, at: Long, rating: Int = 0) =
        Saved(work, shelf, at, rating = rating)

    @Test
    fun givenUpSeriesIsNotContinued() {
        val liked = volume(1, Shelf.Read, 1, rating = 5)
        assertTrue(3 !in offered(liked, volume(2, Shelf.Abandoned, 2)))
        assertTrue(3 !in offered(liked, volume(2, Shelf.Read, 2, rating = 1)))
        assertTrue(2 !in offered(volume(1, Shelf.Abandoned, 1), volume(3, Shelf.Want, 2)))
    }

    @Test
    fun seriesTakenUpAgainIsContinued() {
        val dropped = volume(1, Shelf.Abandoned, 2)
        assertTrue(3 in offered(dropped, volume(2, Shelf.Read, 3)))
        assertTrue(3 in offered(dropped, volume(2, Shelf.Reading, 1)))
        assertTrue(3 !in offered(dropped, volume(2, Shelf.Read, 1)))
        val reread = dropped.copy(pastReads = listOf(PastRead(1, 2)))
        assertTrue(2 in offered(reread))
    }

    @Test
    fun laterVolumeDecidesWithoutFinishDates() {
        fun undated(work: Int, rating: Int) =
            volume(work, Shelf.Read, 1, rating).copy(finished = UNKNOWN_DATE)
        assertTrue(3 !in offered(undated(2, 1), undated(1, 5)))
        assertTrue(3 in offered(undated(2, 5), undated(1, 1)))
    }

    @Test
    fun sameSeedSameRows() {
        assertEquals(rows().works(), rows().works())
        val book = shelfCatalogue.book(20)!!
        val seed = RecommendSeed.Work(book)
        val similar = recommender.recommended(seed).map { it.work }
        assertEquals(similar, recommender.recommended(seed).map { it.work })
        assertTrue(similar.isNotEmpty() && 20 !in similar)
    }
}

class FictionRuleTest {
    @Test
    fun untaggedCountsAsFiction() {
        assertTrue(isFiction(emptySet()))
        assertTrue(isFiction(setOf("fantasy")))
        assertTrue(isFiction(setOf("fiction", "nonfiction")))
    }

    @Test
    fun nonfictionTagCountsAsNonfiction() {
        assertTrue(!isFiction(setOf("nonfiction", "history")))
    }
}

class GenreWorksTest {
    private val fantasy = TAGS.indexOf("fantasy")
    private val dragons = TAGS.indexOf("dragons")

    private val books = (1..12).map { work ->
        val tags = listOf("fantasy")
        Fixture(work, "Tale $work", "Ann $work", tags, year = 1850, score = 100 - work)
    } + listOf(
        Fixture(50, "New Wings", tags = TAGS.slice(2..4), year = 2021, score = 1),
        Fixture(60, "Scale Song", tags = listOf("dragons"), year = 2022, score = 2),
    )

    private val recommender = Recommender(catalogue(books))

    @Test
    fun periodFilterReachesBeyondTheLoadedSlice() {
        val recent = recommender.popular(3, fantasy, era = ERAS.last())

        assertEquals(listOf(50), recent.map { it.work })
    }

    @Test
    fun parentGenreIncludesSubGenresOnce() {
        val catalogue = catalogue(books)
        val parts = listOf(dragons)

        val recent = recommender.popular(20, fantasy, parts = parts, era = ERAS.last())

        assertEquals(listOf(60, 50), recent.map { it.work })
        assertEquals(14, catalogue.genreWorks(listOf(fantasy, dragons)).size)
    }

    @Test
    fun ratedSortKeepsThePeriodFilter() {
        val recent = recommender.popular(20, fantasy, TagSort.Rated, era = 1800..1899)

        assertEquals(12, recent.size)
        assertTrue(recent.all { it.year in 1800..1899 })
    }

    @Test
    fun popularPrefersTitlesInTheCatalogueLanguage() {
        val tags = listOf("fantasy")
        val mixed = listOf(
            Fixture(1, "Um casamento arranjado", "Ana Autora", tags, score = 9),
            Fixture(2, "The Arranged Marriage", "Bea Writer", tags, score = 1),
        )

        val popular = Recommender(catalogue(mixed)).popular(2, fantasy)

        assertEquals(listOf(2, 1), popular.map { it.work })
    }
}

private const val ROW_SIZE = 6

private fun story(work: Int, vararg tags: String) =
    Fixture(work, "Story $work", "Writer $work", tags.toList(), score = 200 - work)

private val STORIES = (1..60).map { story(it, "fiction", "fantasy") } +
    (61..100).map { story(it, "fiction", "space") }

class HomeRowRepeatsTest {
    private val recommender = Recommender(catalogue(STORIES))

    private fun assertFullDistinctRows(rows: List<HomeRow>) {
        val works = rows.flatMap { row -> row.books.map { it.work } }
        assertEquals(works.distinct(), works)
        assertTrue(rows.count { it.kind == RowKind.Genre } >= 2)
        assertTrue(rows.all { it.books.size == ROW_SIZE })
    }

    @Test
    fun rowsForNewReadersStayFullWithoutRepeats() {
        assertFullDistinctRows(recommender.rows(emptyList(), size = ROW_SIZE))
    }

    @Test
    fun rowsForReadersStayFullWithoutRepeatsOrSavedBooks() {
        val saved = (1..40).map { Saved(it, Shelf.Want, 0) } + Saved(41, Shelf.Read, 0)
        val rows = recommender.rows(saved, seed = 7, size = ROW_SIZE)

        assertFullDistinctRows(rows)
        assertTrue(rows.flatMap { it.books }.none { it.work <= 41 })
    }
}
