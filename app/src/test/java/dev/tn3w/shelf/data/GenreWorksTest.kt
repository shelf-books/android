package dev.tn3w.shelf.data

import org.junit.Assert.assertEquals
import org.junit.Test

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
        assertEquals(true, recent.all { it.year in 1800..1899 })
    }
}
