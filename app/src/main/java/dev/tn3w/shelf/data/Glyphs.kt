// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import java.text.BreakIterator

private const val ALIKE = 6

internal data class Glyph(val char: Char, val area: Area)

internal class PageGlyphs(val width: Float, val height: Float, val glyphs: List<Glyph>)

internal fun glyphAreas(text: String, glyphs: List<Glyph>): List<Area?> {
    val areas = arrayOfNulls<Area>(text.length)
    val letters = text.indices.filterNot { text[it].isWhitespace() }

    fun alike(letter: Int, glyph: Int): Boolean {
        val length = minOf(ALIKE, letters.size - letter, glyphs.size - glyph)
        return (0 until length).all {
            text[letters[letter + it]] == glyphs[glyph + it].char
        }
    }

    fun nextAlike(letter: Int, glyph: Int) = generateSequence(0) { it + 1 }
        .flatMap { skipped ->
            (0..skipped).asSequence().map { letter + it to glyph + skipped - it }
        }
        .first { alike(it.first, it.second) }

    var (letter, glyph) = nextAlike(0, 0)
    while (letter < letters.size && glyph < glyphs.size) {
        if (text[letters[letter]] == glyphs[glyph].char) {
            areas[letters[letter++]] = glyphs[glyph++].area
            continue
        }
        val next = nextAlike(letter, glyph)
        letter = next.first
        glyph = next.second
    }
    return areas.asList()
}

internal fun PageText.wordAround(char: Int): IntRange {
    val from = paragraphStarts.lastOrNull { it <= char } ?: 0
    val to = paragraphStarts.firstOrNull { it > char } ?: text.length
    val words = BreakIterator.getWordInstance()
    words.setText(text.substring(from, to))
    val end = words.following(char - from)
    return from + words.previous() until from + end
}
