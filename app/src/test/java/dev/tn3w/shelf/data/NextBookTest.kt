// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

private val DAY = LocalDate.of(2020, 5, 4)
private val SEA = listOf("fiction", "pirates", "magic", "dragons")

private val books = LocalBooks(
    catalogue(
        (1..4).map { Fixture(it, "Lantern $it", series = "Lantern Keepers") } +
            Fixture(10, "Salt Crown", tags = SEA) +
            Fixture(11, "Tidal Crown", tags = SEA) +
            Fixture(12, "Quiet Ledger", tags = listOf("fiction", "crime")) +
            (20..40).map { Fixture(it, "Harbour $it") },
    ),
) { emptyList() }

private fun wanted(work: Int, author: String = "Writer $work") =
    Saved(work, Shelf.Want, 5, "Title $work", author, added = 5)

private fun read(work: Int, rating: Int = 0, at: Long = 1, author: String = "Reader") =
    Saved(work, Shelf.Read, at, "Title $work", author, rating = rating, finished = at)

private val PLAIN = (20..25).map { wanted(it) }

private fun next(
    saved: List<Saved>,
    readable: Set<Int> = emptySet(),
    day: LocalDate = DAY,
) = runBlocking { books.nextBooks(saved, readable, day) }

private fun List<List<NextBook>>.works() = flatten().map { it.saved.work }

private fun reasonFor(work: Int, saved: List<Saved>, readable: Set<Int> = emptySet()) =
    next(saved, readable).flatten().first { it.saved.work == work }.reason

class NextBookTest {
    @Test
    fun everyBookIsShownOnceInThrees() {
        val shelf = (20..27).map { wanted(it) }
        val threes = next(shelf)
        assertEquals(listOf(3, 3, 2), threes.map { it.size })
        assertEquals(shelf.map { it.work }, threes.works().sorted())
    }

    @Test
    fun choiceStaysForTheDayAndChangesTheNext() {
        val shelf = (20..40).map { wanted(it) }
        val today = next(shelf).works()
        assertEquals(today, next(shelf.reversed()).works())
        assertEquals(today - 30, next(shelf.filter { it.work != 30 }).works())
        assertNotEquals(today, next(shelf, day = DAY.plusDays(1)).works())
    }

    @Test
    fun shortShelvesAndLentBooksOfferNothing() {
        assertTrue(next(PLAIN.drop(1)).isEmpty())
        assertTrue(next(PLAIN.drop(1) + PLAIN.first().lent("Ida", 3)).isEmpty())
        assertTrue(next(PLAIN).isNotEmpty())
    }

    @Test
    fun onlyTheFirstUnreadVolumeIsOffered() {
        val volumes = listOf(2, 3, 4).map { wanted(it) }
        assertEquals(PLAIN.map { it.work }, next(PLAIN + volumes).works().sorted())
        val started = PLAIN + volumes + read(1)
        assertTrue(2 in next(started).works())
        assertTrue(next(started).works().none { it in 3..4 })
        assertEquals(Reason.Series, reasonFor(2, started))
        assertEquals(Reason.Waiting, reasonFor(1, PLAIN + wanted(1)))
        val open = PLAIN + wanted(2) + read(1).copy(shelf = Shelf.Reading)
        assertTrue(2 !in next(open).works())
    }

    @Test
    fun badlyRatedSeriesIsNotContinued() {
        val volumes = PLAIN + wanted(3)
        val improved = volumes + read(1, rating = 1, at = 1) + read(2, rating = 5, at = 2)
        assertEquals(Reason.Series, reasonFor(3, improved))
        val worse = volumes + read(1, rating = 3, at = 1) + read(2, rating = 1, at = 2)
        assertEquals(Reason.Waiting, reasonFor(3, worse))
    }

    @Test
    fun ratingsNameAuthorsAndSimilarBooks() {
        val saved = PLAIN + wanted(11) + wanted(12) + wanted(26, "mara voss") +
            read(10, rating = 5) + read(30, rating = 4, author = "Mara Voss")
        val chosen = next(saved).flatten().associateBy { it.saved.work }
        assertEquals(Reason.Author, chosen.getValue(26).reason)
        assertEquals(Reason.Similar, chosen.getValue(11).reason)
        assertEquals("Title 10", chosen.getValue(11).loved)
        assertEquals(Reason.Waiting, chosen.getValue(12).reason)
        val mixed = saved + read(31, rating = 1, author = "Mara Voss")
        assertEquals(Reason.Waiting, reasonFor(26, mixed))
    }

    @Test
    fun rereadIsNotExplainedByItself() {
        val again = wanted(10).copy(rating = 5, pastReads = listOf(PastRead(1, 2)))
        assertEquals(Reason.Waiting, reasonFor(10, PLAIN + again))
    }

    @Test
    fun ownBooksAreOfferedWithTrueReasons() {
        val own = (-8..-1).map { wanted(it, author = "") }
        val loved = read(-20, rating = 5, author = "Mara Voss")
        val saved = own + wanted(-9, "Mara Voss") + loved
        assertEquals((-9..-1).toList(), next(saved).works().sorted())
        assertEquals(Reason.Author, reasonFor(-9, saved))
        assertEquals(Reason.Ready, reasonFor(-3, saved, readable = setOf(-3)))
        assertEquals(Reason.Waiting, reasonFor(-4, saved))
    }

    @Test
    fun threeBooksDifferInReasonAndAuthor() {
        val prolific = (30..36).map { wanted(it, "Mara Voss") }
        val saved = PLAIN + prolific + wanted(2) + read(1) +
            read(40, rating = 5, author = "Mara Voss")
        val threes = next(saved, readable = setOf(20))
        assertEquals(
            listOf(Reason.Series, Reason.Author, Reason.Ready),
            threes.first().map { it.reason },
        )
        assertTrue(
            threes.take(3).all { three ->
                three.count { it.saved in prolific } == 1
            },
        )
        assertEquals(PLAIN.size + prolific.size + 1, threes.works().distinct().size)
    }
}
