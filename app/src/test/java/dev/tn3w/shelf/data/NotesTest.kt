// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NotesTest {
    @Test
    fun editedReplacesOrRemovesByCreation() {
        val first = Highlight(0, 0, 4, "Moss", created = 1)
        val second = Highlight(0, 5, 9, "Lark", created = 2)
        val changed = second.copy(note = "Grey wings")

        assertEquals(listOf(first, changed), listOf(first, second).edited(changed))
        assertEquals(listOf(first), listOf(first, second).edited(second, removed = true))
    }

    private val quote = Highlight(1, 10, 20, "It was a dark night", created = 1)

    @Test
    fun rangeOnClipsHighlightToPage() {
        assertEquals(5 until 15, quote.rangeOn(1, 5, 30))
        assertEquals(0 until 5, quote.rangeOn(1, 15, 30))
        assertEquals(0 until 4, quote.rangeOn(1, 12, 4))
        assertNull(quote.rangeOn(1, 20, 30))
        assertNull(quote.rangeOn(1, 0, 10))
        assertNull(quote.rangeOn(2, 0, 30))
    }

    @Test
    fun atFindsNewestHighlightUnderOffset() {
        val newer = quote.copy(start = 15, end = 25, created = 2)
        val highlights = listOf(quote, newer)
        assertEquals(quote, highlights.at(1, 12))
        assertEquals(newer, highlights.at(1, 18))
        assertNull(highlights.at(1, 25))
        assertNull(highlights.at(0, 12))
    }

    @Test
    fun paragraphsInBreaksLinesAtParagraphStarts() {
        val text = "First one.Second one.Third."
        assertEquals("one.\nSecond", paragraphsIn(text, listOf(0, 10, 21), 6, 16))
        assertEquals("Second one.", paragraphsIn(text, listOf(0, 10, 21), 10, 21))
    }

    @Test
    fun selectedTextContinuesSentencesAcrossPages() {
        val pages = listOf(
            PageText(0, "First one. The night ", listOf(0, 11)),
            PageText(21, "went on.Second one.", listOf(8)),
            PageText(40, "Third.", listOf(0)),
        )

        assertEquals("The night went on.", selectedText(pages, 11, 29))
        assertEquals("one.\nThe night went on.\nSecond", selectedText(pages, 6, 35))
        assertEquals("Second one.\nThird.", selectedText(pages, 29, 46))
        assertEquals("night", selectedText(pages, 15, 20))
    }

    @Test
    fun selectedTextSkipsPagesOutsideTheRange() {
        val pages =
            listOf(PageText(0, "Before.", listOf(0)), PageText(10, "After.", listOf(0)))

        assertEquals("After.", selectedText(pages, 10, 16))
        assertEquals("", selectedText(pages, 7, 10))
    }

    @Test
    fun markdownGroupsByChapterInReadingOrder() {
        val later =
            Highlight(2, 0, 5, "Dawn", note = "Hope.", chapter = "Two", created = 3)
        val first = quote.copy(text = "Line one\nLine two", chapter = "One")
        val same = first.copy(start = 30, end = 35, text = "Rain", created = 4)
        val book = BookNotes("Night", "Ann Lee", listOf(later, same, first))
        val expected = """
            |# Night
            |
            |*Ann Lee*
            |
            |## One
            |
            |> Line one
            |> Line two
            |
            |> Rain
            |
            |## Two
            |
            |> Dawn
            |
            |Hope.
            |
        """.trimMargin()
        assertEquals(expected, notesMarkdown(listOf(book)))
    }

    @Test
    fun readwiseCsvQuotesFieldsAndNumbersLocations() {
        val noted = quote.copy(text = "Say \"hi\"", note = "=sum", created = 0)
        val csv = readwiseCsv(listOf(BookNotes("Night", "Ann", listOf(noted, quote))))
        val lines = csv.lines()
        val header = listOf("Highlight", "Title", "Author", "Note", "Location", "Date")
        assertEquals(header.joinToString(",") { "\"$it\"" }, lines[0])
        val first = listOf("Say \"\"hi\"\"", "Night", "Ann", "'=sum", "1", "")
        assertEquals(first.joinToString(",") { "\"$it\"" }, lines[1])
        assertTrue(lines[2].endsWith("\"2\",\"1970-01-01 00:00:00\""))
    }

    @Test
    fun bookNotesSkipsBooksMissingFromLibrary() {
        val saved = listOf(Saved(1, Shelf.Read, 0, "b"), Saved(2, Shelf.Read, 0, "A"))
        val highlights = mapOf(1 to listOf(quote), 2 to listOf(quote), 3 to listOf(quote))
        assertEquals(listOf("A", "b"), bookNotes(saved, highlights).map { it.title })
    }

    @Test
    fun bookNotesKeepTheirBookAndReadingOrder() {
        val earlier = quote.copy(section = 0, created = 5)
        val saved = listOf(Saved(4, Shelf.Read, 0, "Fen"))
        val book = bookNotes(saved, mapOf(4 to listOf(quote, earlier))).single()
        assertEquals(4, book.work)
        assertEquals(listOf(earlier, quote), book.highlights)
    }

    @Test
    fun searchFindsPassagesNotesAndWholeBooks() {
        val noted = Highlight(2, 0, 4, "Rain", note = "Like the marsh", created = 2)
        val night = BookNotes("Night", "Ann Lee", listOf(quote, noted), work = 1)
        val fen = BookNotes("The Quiet Fen", "Ida Moor", listOf(quote), work = 2)
        val books = listOf(night, fen)

        assertEquals(books, books.matching(" "))
        assertEquals(listOf(night), books.matching("ann lee"))
        assertEquals(listOf(fen), books.matching(" QUIET "))
        val onlyNoted = night.copy(highlights = listOf(noted))
        assertEquals(listOf(onlyNoted), books.matching("marsh"))
        assertEquals(listOf(onlyNoted), books.matching("rain"))
        assertEquals(emptyList<BookNotes>(), books.matching("lark"))
    }

    @Test
    fun quoteTextCitesSourceAndNote() {
        val noted = quote.copy(note = "Mood.")
        assertEquals(
            "“It was a dark night”\n— Night, Ann\n\nMood.",
            quoteText(noted, "Night", "Ann"),
        )
        assertEquals("“It was a dark night”", quoteText(quote, "", ""))
    }

    @Test
    fun changedDropsWorkWhenLastHighlightGoes() {
        val stored = mapOf(4 to listOf(quote))
        assertEquals(emptyMap<Int, List<Highlight>>(), stored.changed(4) { emptyList() })
        val added = stored.changed(5) { it + quote }
        assertEquals(mapOf(4 to listOf(quote), 5 to listOf(quote)), added)
    }

    @Test
    fun mergeAndRedirectCarryHighlights() {
        val other = quote.copy(start = 40, end = 50, created = 9)
        val current = ReadingState(highlights = mapOf(2 to listOf(quote)))
        val imported = mapOf(2 to listOf(quote.copy(note = "older"), other))
        val merged = current.merge(Backup(highlights = imported))
        assertEquals(mapOf(2 to listOf(quote, other)), merged.highlights)
        val moved = merged.redirect(mapOf(2 to 7)::get)
        assertEquals(mapOf(7 to listOf(quote, other)), moved.highlights)
    }
}
