// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

private val searcher = Searcher(
    catalogue(
        listOf(
            Fixture(1, "Dune", "Frank Herbert", score = 2),
            Fixture(2, "Dune Messiah", "Frank Herbert", score = 9),
            Fixture(3, "Dunk Tank", "Bea Baker", score = 9),
            Fixture(4, "Dune", "Sam Fan", subtitle = "A Guide", score = 1),
            Fixture(5, "The Silmarillion", "John Tolkien", score = 5),
            Fixture(6, "The Hobbit", "John Tolkien", score = 8),
            Fixture(7, "Sand Castles", "Bea Baker", score = 4),
        ),
    ),
)

private val trusted = Searcher(
    catalogue(
        listOf(
            Fixture(1, "Novum Organum", "Francis Bacon", score = 9),
            Fixture(2, "The Lightning Thief", "Rick Riordan", score = 5),
            Fixture(
                3,
                "Percy Jackson and the Lightning Thief",
                "Guide Press",
                subtitle = "Study Guide",
                score = 9,
            ),
            Fixture(4, "The Hobbit", "John Tolkien", score = 6),
            Fixture(5, "The Hobbit and The Lord of the Rings", "John Tolkien", score = 9),
            Fixture(6, "Gardens of the Moon", "Steven Erikson", score = 2),
            Fixture(7, "Gardens of Montgomery", "Ann Montgomery", score = 9),
            Fixture(8, "Harry Potter", "Jo Rowling", score = 5),
            Fixture(9, "Harry Potter", "Jo Rowling", subtitle = "Complete Box Set"),
        ),
    ),
)

private fun works(query: String) = searcher.search(query).map { it.work }

private fun trustedWorks(query: String) = trusted.search(query).map { it.work }

private fun isCompanion(title: String) = Book(1, title).isCompanion

private val tolkien = Searcher(
    catalogue(
        listOf(
            Fixture(1, "The Hobbit", "J.R.R. Tolkien", score = 9),
            Fixture(2, "Tolkien", "Humphrey Carpenter", score = 3),
            Fixture(3, "The History of Middle-earth", "Christopher Tolkien", score = 2),
        ),
    ),
)

class SearchTest {
    @Test
    fun findsSeriesByNameWithTheirBooks() {
        val books = listOf(
            Fixture(10, "Lamp Road One", series = "Lamp Road"),
            Fixture(20, "Lamp Road Two", series = "Lamp Road"),
            Fixture(30, "Lamp Roadside", series = "Lamp Roadside Tales"),
            Fixture(40, "Lamp Roadside Again", series = "Lamp Roadside Tales"),
            Fixture(50, "Lamp Alone", series = "Lamp Alone"),
            Fixture(60, "Camp One", series = "Camp Road"),
            Fixture(70, "Camp Two", series = "Camp Road"),
        )
        val searcher = Searcher(Catalogue("en", listOf(segment(books)), null))
        fun found(query: String): List<Pair<String, List<Int>>> {
            val lookup = searcher.lookup(query)
            return searcher.series(lookup, searcher.search(lookup, 50))
                .map { (name, members) -> name to members.map { it.work } }
        }
        val road = "Lamp Road" to listOf(10, 20)
        val tales = "Lamp Roadside Tales" to listOf(30, 40)
        assertEquals(listOf(road, tales), found("lamp road"))
        assertEquals(listOf(tales), found("lamp roadsi"))
        assertEquals(listOf(tales), found("lamp roadsied"))
        assertEquals(emptyList<Any>(), found("lamp alone"))
        assertEquals(emptyList<Any>(), found("the"))
        assertEquals(emptyList<Any>(), found("ann author"))
    }

    @Test
    fun seriesOfTwoPacksAppearOnce() {
        fun part(vararg works: Int) =
            segment(works.map { Fixture(it, "Lamp Road $it", series = "Lamp Road") })
        val parts = listOf(part(10, 20), part(20, 30, 40))
        val searcher = Searcher(Catalogue("en", parts, null))
        val lookup = searcher.lookup("lamp road")
        val series = searcher.series(lookup, searcher.search(lookup, 50))
        assertEquals(listOf(20, 30, 40), series.single().books.map { it.work })
    }

    @Test
    fun initialsFindAuthorsWithFullFirstNames() {
        val names = { query: String ->
            searcher.authors(searcher.lookup(query)).map { it.name }
        }
        assertEquals(listOf("Bea Baker"), names("B. Baker"))
        assertEquals(listOf("Bea Baker"), names("b baker"))
        assertEquals(emptyList<String>(), names("J. Baker"))
    }

    @Test
    fun gluedInitialsAndFullFirstNamesFindAuthorsWithInitials() {
        val authors = Searcher(
            catalogue(
                listOf(
                    Fixture(1, "Lamps", "J. K. Rowdon"),
                    Fixture(2, "Quiet Harbour", "T. King"),
                    Fixture(3, "Sand Castles", "JK Rowden", score = 9),
                ),
            ),
        )
        val names = { query: String ->
            authors.authors(authors.lookup(query)).map { it.name }
        }
        for (query in listOf("jk rowdon", "Jane K. Rowdon")) {
            assertEquals(query, "J. K. Rowdon", names(query).first())
        }
        for (query in listOf("jr rowdon", "Mary K. Rowdon", "the king")) {
            assertEquals(query, emptyList<String>(), names(query))
        }
    }

    @Test
    fun wordsMissingFromTheRanksAreCountedInTheSegments() {
        val books = listOf(
            Fixture(1, "Quiet Harbour", "Kim Lane"),
            Fixture(2, "Lamps", "Bo Ek"),
        )
        val ranks = Ranks(ranksBuffer(books.take(1)))
        val sparse = Searcher(Catalogue("en", listOf(segment(books)), ranks))
        assertEquals(1, sparse.frequency("lamps"))
        assertEquals(0, sparse.frequency("absent"))
    }

    @Test
    fun initialsAndTheStartOfASurnameFindTheAuthor() {
        val common = (1..13).flatMap { index ->
            val word = "Ro${'a' + index}en"
            listOf(Fixture(index, word, "Kim Lane"), Fixture(100 + index, "$word Two"))
        }
        val authors = Searcher(
            catalogue(common + Fixture(50, "Lamps", "Jane K. Rowdon", score = 5)),
        )
        for (query in listOf("J. K.", "J.K. R", "J. K. Ro", "J. K. Row")) {
            val found = authors.authors(authors.lookup(query)).map { it.name }
            assertTrue("$query: $found", "Jane K. Rowdon" in found)
        }
    }

    @Test
    fun exactTitleBeatsPrefixAndTypo() {
        assertEquals(listOf(1, 2, 3), works("dune").filter { it != 4 })
    }

    @Test
    fun japaneseTitlesMatchByBigrams() {
        val japanese = Searcher(
            catalogue(
                listOf(
                    Fixture(1, "ノルウェイの森", "村上春樹", score = 9),
                    Fixture(2, "海辺のカフカ", "村上春樹", score = 5),
                    Fixture(3, "森の生活", "ソロー", score = 2),
                ),
            ),
        )
        assertEquals(1, japanese.search("ノルウェイ").first().work)
        assertEquals(2, japanese.search("カフカ").first().work)
        assertEquals(setOf(1, 2), japanese.search("村上").map { it.work }.toSet())
    }

    @Test
    fun typoStillFindsTitle() {
        assertEquals(5, works("silmarilion").first())
        assertEquals(6, works("hobit").first())
    }

    @Test
    fun authorNarrowsMultiWordQuery() {
        assertEquals("Frank Herbert", searcher.search("dune herbert").first().author)
        assertEquals(4, works("dune fan").first())
    }

    @Test
    fun findMatchesImportedTitleAndAuthor() {
        assertEquals(1, searcher.find("Dune: Deluxe Edition", "Frank Herbert")?.work)
        assertNull(searcher.find("Dune", "Nobody Known"))
        assertNull(searcher.find("Sand Castles", "Frank Herbert"))
    }

    @Test
    fun findIgnoresSubtitleAfterDash() {
        val subtitled = searcher.find("Sand Castles – Die Burg am Meer", "Bea Baker")
        assertEquals(7, subtitled?.work)
        assertEquals(1, searcher.find("Dune - Deluxe Edition", "Frank Herbert")?.work)
        assertEquals("Spider-Man", mainTitle("Spider-Man"))
    }

    @Test
    fun findMatchesTitleAfterSeriesName() {
        assertEquals(7, searcher.find("Beach Days – Sand Castles", "Bea Baker")?.work)
        assertNull(searcher.find("Beach Days – Sand Castles", ""))
    }

    @Test
    fun garbageFindsNothing() {
        listOf("", "  !!! ", "zzzzzz", "q").forEach { query ->
            assertEquals(emptyList<Int>(), works(query))
        }
    }

    @Test
    fun seriesVolumesRankBeforeBooksOnlyTitledLikeTheSeries() {
        val series = "Tom Quill"
        val catalogue = catalogue(
            listOf(
                Fixture(1, "Tom Quill and the Key", "Ida Marsh", series = series),
                Fixture(2, "Tom Quill", "Fan Press", score = 9),
            ),
        )
        assertEquals(
            listOf(1, 2),
            Searcher(catalogue).search("tom quill").map {
                it.work
            },
        )
    }

    @Test
    fun bestKnownStartOfTheSearchedSeriesComesFirst() {
        val longer = "Tom Quill and the Islands"
        val catalogue = catalogue(
            listOf(
                Fixture(1, "The Paper Boat", "Ida Marsh", series = "Tom Quill"),
                Fixture(2, "The Second Tide", "Ida Marsh", series = "Tom Quill"),
                Fixture(3, "The Glass Reef", "Ida Marsh", series = longer, score = 9),
                Fixture(4, "The Low Harbour", "Ida Marsh", series = longer),
            ),
        )
        assertEquals(3, Searcher(catalogue).search("tom quill").first().work)
    }

    @Test
    fun booksOfASearchedTitleRankBeforeAuthorsWithThatName() {
        val series = "Quarry"
        val catalogue = catalogue(
            listOf(
                Fixture(1, "Quarry", "Ida Marsh", series = series, score = 5),
                Fixture(2, "Quarry Children", "Ida Marsh", series = series, score = 5),
                Fixture(3, "Night Trains", "Ann Quarry", score = 5),
            ),
        )
        assertEquals(
            listOf(1, 2),
            Searcher(catalogue).search("quarry").take(2).map { it.work },
        )
    }

    @Test
    fun wholeWordsAreNotStretchedIntoLongerWords() {
        val catalogue = catalogue(
            listOf(
                Fixture(1, "The Silent Wood", "Ann Weller", score = 9),
                Fixture(2, "Woodland Tales", "Ann Weller", score = 9),
                Fixture(3, "Woodpecker", "Bo Lind", score = 9),
            ),
        )
        val local = Searcher(catalogue)
        assertEquals(emptyList<String>(), local.complete(local.lookup("silent wood")))
        val started = local.complete(local.lookup("woo"))
        assertEquals(listOf("wood", "woodland", "woodpecker"), started)
    }

    @Test
    fun lookupSharesTokenMatchesAcrossSearchCompleteAndAuthors() {
        val lookup = searcher.lookup("dun")
        assertEquals(
            searcher.search("dun").map {
                it.work
            },
            searcher.search(lookup).map { it.work },
        )
        assertEquals(listOf("dune", "dunk"), searcher.complete(lookup).sorted().take(2))
        assertEquals(emptyList<Author>(), searcher.authors(searcher.lookup("")))
        assertEquals(
            listOf("Bea Baker"),
            searcher.authors(searcher.lookup("bea")).map {
                it.name
            },
        )
    }

    @Test
    fun unanchoredMatchesFindNothing() {
        assertEquals(emptyList<Int>(), trustedWorks("katja brandis seawalkers"))
    }

    @Test
    fun knownItemsComeFirstWithoutCompanions() {
        mapOf(
            "percy jackson the lightning thief" to 2,
            "lightning thief" to 2,
            "the hobbit" to 4,
            "hobit" to 4,
            "hobit tolkein" to 4,
            "gardens of the moon" to 6,
        ).forEach { (query, work) ->
            val found = trustedWorks(query)
            assertEquals(query, work, found.first())
            assertFalse(query, found.any { it == 3 || it == 5 })
        }
        assertEquals(5, trustedWorks("the hobbit and the lord of the rings").first())
        assertFalse(9 in trustedWorks("harry potter"))
        assertTrue(9 in trustedWorks("harry potter box set"))
    }

    @Test
    fun twoPartOmnibusIsCompanion() {
        assertTrue(isCompanion("The Hobbit and The Lord of the Rings"))
        assertTrue(isCompanion("The Hobbit / The Lord of the Rings"))
        assertTrue(isCompanion("Die Firma / Die Akte"))
        assertTrue(isCompanion("Der Zauberlehrling ; Die Doppelganger"))
        assertFalse(isCompanion("The Lion, the Witch and the Wardrobe"))
        assertFalse(isCompanion("The Old Man and the Sea"))
        assertFalse(isCompanion("Pride & Prejudice"))
        assertFalse(isCompanion("The City & The City"))
        assertFalse(isCompanion("El poder / The Power"))
        assertFalse(isCompanion("La Bella y La Bestia"))
    }

    @Test
    fun seriesNameFindsEveryVolume() {
        fun volume(work: Int, title: String, series: String? = "Gregs Tagebuch") =
            Fixture(work, title, "Jeff Kinney", series = series, score = 2)
        val volumes = Searcher(
            catalogue(
                listOf(
                    volume(1, "Von Idioten umzingelt!"),
                    volume(2, "Gregs Tagebuch 2. Gibt's Probleme?", series = null),
                    volume(3, "Jetzt reicht's!"),
                    Fixture(4, "Tagebuch einer Reise", score = 2),
                ),
            ),
        )
        val found = volumes.search("gregs tagebuch").map { it.work }
        assertEquals(listOf(1, 2, 3), found.sorted())
    }

    @Test
    fun didYouMeanFixesTruncatedLastWord() {
        val lookup = trusted.lookup("gardens of the mon")
        val suggestions = trusted.complete(lookup, trusted.search(lookup))
        assertEquals("gardens of the moon", suggestions.first())
    }

    @Test
    fun cancelledJobStopsLookupSearchAndAuthors() {
        val cancelled = Job().apply { cancel() }
        val lookup = searcher.lookup("dune")
        assertThrows(CancellationException::class.java) {
            searcher.lookup("dune", cancelled)
        }
        assertThrows(CancellationException::class.java) {
            searcher.search(lookup, job = cancelled)
        }
        assertThrows(CancellationException::class.java) {
            searcher.authors(lookup, job = cancelled)
        }
    }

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
