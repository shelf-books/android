// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import org.junit.Assert.assertEquals
import org.junit.Test

private val KEEPERS = listOf("Anna", "Bruno", "Clara", "David", "Emil")

class GlyphsTest {
    private fun areaAt(index: Int) = Area(left = index.toFloat())

    private fun glyphsOf(printed: String) = printed
        .mapIndexed { index, char -> Glyph(char, areaAt(index)) }
        .filterNot { it.char.isWhitespace() }

    private fun printedBy(text: String, printed: String) =
        glyphAreas(text, glyphsOf(printed)).map { area ->
            area?.let { printed[it.left.toInt()] } ?: ' '
        }.joinToString("")

    private fun firstArea(text: String, printed: String, word: String) =
        glyphAreas(text, glyphsOf(printed))[text.indexOf(word)]

    @Test
    fun findsEveryLetterAcrossLineEnds() {
        val text = "The lamp keeper slept."
        assertEquals(text, printedBy(text, "The lamp\r\nkeeper slept."))
    }

    @Test
    fun skipsRunningHeadersAndPageNumbers() {
        val printed = "The Lamp Keeper 12\nThe lamp burned low.\n12"
        val text = "The lamp burned low."

        assertEquals(text, printedBy(text, printed))
        assertEquals(areaAt(printed.indexOf("The lamp")), firstArea(text, printed, "The"))
    }

    @Test
    fun skipsHyphensOfJoinedWordsButKeepsOthers() {
        val text = "A well-known lighthouse stood there."
        assertEquals(text, printedBy(text, "A well-known light-\r\nhouse stood there."))
    }

    @Test
    fun leavesLettersWithoutGlyphsEmpty() {
        val text = "The lamp burned low all night."
        val printed = "The lamp burned lw all night."

        assertEquals("The lamp burned l w all night.", printedBy(text, printed))
    }

    @Test
    fun endsOnPagesWithoutMatchingGlyphs() {
        assertEquals(listOf(null, null, null), glyphAreas("abc", emptyList()))
        assertEquals(emptyList<Area?>(), glyphAreas("", glyphsOf("12")))
    }

    @Test
    fun alignsWithTheFlowingTextOfAPage() {
        val pages = KEEPERS.mapIndexed { page, keeper ->
            "LAMPS AND LIGHTS $page\n$keeper walked to the light-\nhouse with $keeper.\n$page"
        }
        val section = textOf(pages).sections[2].joinToString("") { it.text }

        assertEquals("Clara walked to the lighthouse with Clara.", section)
        assertEquals(section, printedBy(section, pages[2]))
    }

    @Test
    fun wordsEndAtParagraphs() {
        val page = PageText(0, "It was over.Next day", listOf(0, 12))
        assertEquals(7..10, page.wordAround(8))
        assertEquals(12..15, page.wordAround(12))
    }
}
