// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

private val CRIME_TAGS = listOf("fiction", "crime")
private val MAGIC_TAGS = listOf("fiction", "fantasy", "magic")

private fun fixture(work: Int, tags: List<String>, score: Int = 5) =
    Fixture(work, "Tale $work", "Writer $work", tags, score = score)

private fun language(
    code: String,
    books: List<Fixture>,
    table: List<String> = TAGS,
): Catalogue {
    val segment = Segment(segmentBuffer(books, tagTable = table))
    return Catalogue(code, listOf(segment), Ranks(ranksBuffer(books)))
}

private fun damage(buffer: ByteBuffer, section: String) {
    val bytes = buffer.array()
    val entry = String(bytes, Charsets.ISO_8859_1).indexOf(section + "\u0000")
    val start = buffer.getInt(entry + 16)
    bytes.fill(0x7F, start, start + buffer.getInt(entry + 20))
}

private val PRIMARY = (1..10).map { fixture(it, MAGIC_TAGS, score = 50) } +
    (11..20).map { fixture(it, CRIME_TAGS) } +
    (900..939).map { fixture(it, listOf("nonfiction"), score = 1) }
private val OTHER = (101..106).map { fixture(it, CRIME_TAGS) } +
    (950..979).map { fixture(it, listOf("nonfiction"), score = 1) }

class MultiCatalogueTest {
    private val primary = language("de", PRIMARY)
    private val other = language("en", OTHER, TAGS.reversed())
    private val loaded = LocalBooks(primary) { listOf(other) }
    private val library = (101..104).map {
        Saved(it, Shelf.Read, it.toLong(), added = it.toLong())
    }

    @Test
    fun adoptMapsTagsBySlug() {
        val book = other.book(101)!!
        val slugs = { catalogue: Catalogue, tags: List<Int> ->
            tags.map { id -> catalogue.tags.first { it.id == id }.slug }.toSet()
        }
        assertEquals(CRIME_TAGS.toSet(), slugs(other, book.tags))
        assertEquals(CRIME_TAGS.toSet(), slugs(primary, primary.adopt(book, other).tags))
    }

    @Test
    fun librarySavedUnderAnotherLanguageStillShapesTheList() {
        val blind = Recommender(primary).recommend(RecommendSeed.Library(library), 5)
        assertTrue(blind.all { it.book.work in 1..10 })
        val found = loaded.recommender.recommend(RecommendSeed.Library(library), 5)
        assertTrue(found.isNotEmpty())
        assertTrue(found.all { it.book.work in 11..20 })
    }

    @Test
    fun foreignBookSeedsTheCurrentCatalogue() {
        val seed = loaded.seedBook(101)!!
        val similar = loaded.recommender.recommended(RecommendSeed.Work(seed), 5)
            .map { it.work }
        assertTrue(similar.isNotEmpty())
        assertTrue(similar.all { it in 11..20 })
        assertEquals(primary.book(3)?.work, loaded.seedBook(3)?.work)
    }

    @Test
    fun booksOutsideTheCatalogueDoNotLoadOtherLanguages() {
        val books = LocalBooks(primary) { error("loaded every language") }
        val imported = Saved(-7, Shelf.Reading, 1, added = 1)

        assertNull(books.book(-7))
        assertNull(books.seedBook(-7))
        assertNotNull(books.recommender.rows(listOf(imported), 1))
        assertEquals(3, books.book(3)?.work)
    }

    @Test
    fun lookingUpBooksReadsNoSearchIndex() {
        val buffer = segmentBuffer(OTHER).order(ByteOrder.LITTLE_ENDIAN)
        listOf("terms", "completions", "grams").forEach { damage(buffer, it) }
        val unsearchable = Segment(buffer)
        // More segments than can be indexed, so indexing all their books would fail.
        val english = Catalogue("en", List(256) { unsearchable }, null)
        val books = LocalBooks(primary) { listOf(english) }

        assertEquals("Tale 101", books.book(101)?.title)
        assertEquals("Tale 101", books.seedBook(101)?.title)
        assertNull(books.book(100))
    }

    @Test
    fun popularWorksFollowScores() {
        val top = primary.popularWorks(12)
        assertEquals(top.sortedByDescending(primary::score), top)
        assertTrue(top.take(10).all { it in 1..10 })
    }
}
