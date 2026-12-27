// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

private val books = LocalBooks(
    catalogue(
        (1..3).map { Fixture(it, "Lantern $it", series = "Lantern Keepers") } +
            (4..5).map { Fixture(it, "Harbour $it", series = "Harbour Lights") } +
            Fixture(6, "Alone"),
    ),
) { emptyList() }

private fun started(vararg saved: Saved, hidden: Set<Int> = emptySet()) = runBlocking {
    startedSeries(books.seriesAmong(saved.map { it.work }), saved.toList(), hidden)
        .map { series -> Triple(series.name, series.read, series.unread.map { it.work }) }
}

class SeriesTest {
    @Test
    fun startedSeriesKeepLibraryOrderAndListUnreadVolumes() {
        val series = started(
            Saved(4, Shelf.Read, 9),
            Saved(6, Shelf.Read, 8),
            Saved(2, Shelf.Read, 7),
            Saved(1, Shelf.Read, 6),
            Saved(3, Shelf.Want, 5),
        )
        val expected = listOf(
            Triple("Harbour Lights", 1, listOf(5)),
            Triple("Lantern Keepers", 2, listOf(3)),
        )
        assertEquals(expected, series)
    }

    @Test
    fun rereadVolumeStaysRead() {
        val rereading = Saved(1, Shelf.Reading, 9, pastReads = listOf(PastRead(1, 2)))
        val expected = listOf(Triple("Lantern Keepers", 1, listOf(2, 3)))
        assertEquals(expected, started(rereading))
        assertEquals(expected, started(rereading.copy(shelf = Shelf.Abandoned)))
    }

    @Test
    fun unstartedFinishedAndDroppedSeriesAreLeftOut() {
        val read = Saved(4, Shelf.Read, 9)
        assertEquals(emptyList<Any>(), started(Saved(4, Shelf.Reading, 9)))
        assertEquals(emptyList<Any>(), started(read, Saved(5, Shelf.Read, 8)))
        assertEquals(emptyList<Any>(), started(read, Saved(5, Shelf.Abandoned, 8)))
    }

    @Test
    fun hiddenVolumesDoNotCount() {
        val read = Saved(1, Shelf.Read, 9)
        val expected = listOf(Triple("Lantern Keepers", 1, listOf(3)))
        assertEquals(expected, started(read, hidden = setOf(2)))
        assertEquals(emptyList<Any>(), started(read, hidden = setOf(2, 3)))
    }
}
