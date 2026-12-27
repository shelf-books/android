// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import org.junit.Assert.assertEquals
import org.junit.Test

private val entries = listOf(
    Saved(1, Shelf.Read, 30, "The Hobbit", "John Tolkien"),
    Saved(2, Shelf.Want, 40, "Émile", "Jean Rousseau"),
    Saved(3, Shelf.Read, 10, "A Dance", "Ann Austen", rating = 5),
    Saved(4, Shelf.Reading, 20, "Dune", "Frank Herbert", added = 50),
)

private fun dragon(work: Int, title: String, year: Int, score: Int, vararg tags: String) =
    Fixture(work, "Dragon $title", tags = tags.toList(), year = year, score = score)

private val catalogue = catalogue(
    listOf(
        dragon(1, "Tales", 1950, 3, "fantasy", "dragons"),
        dragon(2, "Rider", 2004, 9, "fantasy"),
        dragon(3, "Facts", 2021, 5, "nonfiction"),
        dragon(4, "Hunt", 0, 1, "crime", "dragons"),
    ),
)

private val searcher = Searcher(catalogue)

private fun List<Saved>.works() = map { it.work }

private fun tagId(slug: String) = catalogue.tagBySlug.getValue(slug).id

private fun search(filter: SearchFilter) =
    searcher.search(searcher.lookup("dragon"), filter = filter).map { it.work }

class FilterTest {
    @Test
    fun titleSortIgnoresArticlesAndAccents() {
        assertEquals(listOf(3, 4, 2, 1), entries.sorted(LibrarySort.Title).works())
    }

    @Test
    fun authorSortUsesSurname() {
        assertEquals(listOf(3, 4, 2, 1), entries.sorted(LibrarySort.Author).works())
    }

    @Test
    fun ratingSortPutsUnratedLast() {
        assertEquals(3, entries.sorted(LibrarySort.Rating).first().work)
    }

    @Test
    fun finishedSortListsReadBooksNewestFirst() {
        assertEquals(listOf(1, 3), entries.sorted(LibrarySort.Finished).works().take(2))
    }

    @Test
    fun readSortListsLastReadFirstThenRecentlyAdded() {
        val lastRead = mapOf(3 to 100L, 1 to 200L)
        val sorted = entries.sorted(LibrarySort.Read) { lastRead[it] ?: 0 }
        assertEquals(listOf(1, 3, 4, 2), sorted.works())
    }

    @Test
    fun lentFilterKeepsLentBooksAndSearchFindsBorrower() {
        val lent = entries.map { if (it.work == 4) it.lent("Anna", now = 60) else it }
        assertEquals(listOf(4), lent.filtered("", lent = true).works())
        assertEquals(listOf(4), lent.filtered("anna").works())
        assertEquals(entries.works(), lent.filtered("").works())
    }

    @Test
    fun formatFilterKeepsMarkedBooksAndBooksWithAFile() {
        val marked = entries.map {
            if (it.work == 4) it.copy(formats = listOf(BookFormat.Paper)) else it
        }
        val files = filesByFormat(
            mapOf(1 to Progress("1.epub"), 2 to Progress("")),
            mapOf(3 to Audiobook(emptyList())),
        )
        val shown = BookFormat.entries.map {
            marked.filtered("", format = it, files = files).works()
        }
        assertEquals(listOf(listOf(4), listOf(1), listOf(3)), shown)
    }

    @Test
    fun addedSortFallsBackToUpdated() {
        assertEquals(listOf(4, 2, 1, 3), entries.sorted(LibrarySort.Added).works())
    }

    @Test
    fun filterMatchesWordPrefixesWithoutAccents() {
        assertEquals(listOf(2), entries.filtered("emi").works())
        assertEquals(listOf(1), entries.filtered("tolk hob").works())
        assertEquals(emptyList<Int>(), entries.filtered("hobbit herbert").works())
    }

    @Test
    fun filterCombinesShelfAndTag() {
        val tags = mapOf(1 to listOf(7), 3 to listOf(7, 8))
        val read = entries.filtered("", Shelf.Read, 8) { tags[it].orEmpty() }
        assertEquals(listOf(3), read.works())
    }

    @Test
    fun facetsKeepRepeatedTagsByCount() {
        val tags = listOf(listOf(1, 2), listOf(2), listOf(1, 2, 3))
        assertEquals(listOf(2, 1), facets(tags))
    }

    @Test
    fun searchFiltersByTagAndEra() {
        assertEquals(setOf(1, 2), search(SearchFilter(tag = tagId("fantasy"))).toSet())
        assertEquals(listOf(3), search(SearchFilter(era = ERAS.last())))
        assertEquals(listOf(1), search(SearchFilter(tagId("dragons"), ERAS[1])))
    }

    @Test
    fun searchSortsResults() {
        assertEquals(listOf(3, 2, 1, 4), search(SearchFilter(sort = ResultSort.Newest)))
        assertEquals(listOf(1, 2, 3, 4), search(SearchFilter(sort = ResultSort.Oldest)))
        assertEquals(2, search(SearchFilter(sort = ResultSort.Popular)).first())
    }

    @Test
    fun searchMatchesNotesAndLists() {
        val noted = entries.mapIndexed { index, saved ->
            if (index == 0) {
                saved.copy(notes = "Lent to Anna", lists = listOf("Gifts"))
            } else {
                saved
            }
        }
        assertEquals(listOf(1), noted.filtered("anna").works())
        assertEquals(listOf(1), noted.filtered("gift").works())
    }

    @Test
    fun readyToReadKeepsBooksWithAFileOrAudiobook() {
        val readable = readableWorks(
            mapOf(1 to Progress("1.epub"), 2 to Progress("")),
            mapOf(3 to Audiobook(emptyList())),
        )
        assertEquals(setOf(1, 3), readable)
        val saved = (1..4).map { Saved(it, Shelf.Want, 0, "Book $it") }
        val shown = saved.filtered("", Shelf.Want, readable = readable).map { it.work }
        assertEquals(listOf(1, 3), shown)
        assertEquals(4, saved.filtered("").size)
    }

    @Test
    fun filtersByLanguageWithFallback() {
        val stored = entries.map { if (it.work == 2) it.copy(language = "fr") else it }
        val fallback = mapOf(1 to "en", 2 to "en", 3 to "de", 4 to "en")
        val french = stored.filtered("", language = "fr").works()
        val german = stored.filtered(
            "",
            language = "de",
            languageOf = { it.language.ifEmpty { fallback.getValue(it.work) } },
        )
        assertEquals(listOf(2), french)
        assertEquals(listOf(3), german.works())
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
