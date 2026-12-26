// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private const val TODAY = 1_000L

class WordsTest {
    private val moss = SavedWord("moss", "en", "The moss grew.", "a plant", updated = 10)

    private fun sentenceWith(word: String, text: String) =
        sentenceAt(text, text.indexOf(word))

    @Test
    fun knownWordsComeBackAfterLongerAndLongerBreaks() {
        var word = moss
        val breaks = List(6) {
            word = word.reviewed(knewIt = true, TODAY)
            word.dueDay - TODAY
        }
        assertEquals(listOf(1L, 3L, 7L, 21L, 60L, 60L), breaks)
    }

    @Test
    fun forgottenWordsStartOver() {
        val forgotten = moss.copy(step = 4).reviewed(knewIt = false, TODAY)
        assertEquals(TODAY + 1, forgotten.dueDay)
        assertEquals(TODAY + 3, forgotten.reviewed(knewIt = true, TODAY).dueDay)
    }

    @Test
    fun onlyDueWordsComeUpOldestFirst() {
        val late = moss.copy(word = "lark", dueDay = TODAY - 2)
        val now = moss.copy(word = "fern", dueDay = TODAY)
        val later = moss.copy(word = "wren", dueDay = TODAY + 1)
        assertEquals(listOf(moss, late, now), listOf(later, now, late, moss).due(TODAY))
    }

    @Test
    fun findsFirstMiddleAndLastSentence() {
        val text = "Rain fell. The moss grew! Nobody saw it"
        assertEquals("Rain fell.", sentenceWith("Rain", text))
        assertEquals("The moss grew!", sentenceWith("moss", text))
        assertEquals("Nobody saw it", sentenceWith("saw", text))
    }

    @Test
    fun abbreviationsDoNotEndSentences() {
        val english = "It rained. Mr. Fernby met J. Larkin at No. 5 Mill Lane. They left."
        val expected = "Mr. Fernby met J. Larkin at No. 5 Mill Lane."
        assertEquals(expected, sentenceWith("Larkin", english))
        val german = "Er kam. Am 3. Oktober war z. B. Moos da. Es blieb."
        assertEquals("Am 3. Oktober war z. B. Moos da.", sentenceWith("Moos", german))
    }

    @Test
    fun quotesStayWithTheirSentence() {
        val text = "“Is it moss?” asked Fern. “Yes.” She „nickte.“ Dann ging sie."
        assertEquals("“Is it moss?” asked Fern.", sentenceWith("moss", text))
        assertEquals("“Yes.”", sentenceWith("Yes", text))
        assertEquals("She „nickte.“", sentenceWith("nickte", text))
    }

    @Test
    fun splitsLanguagesWithoutSpacesOrCapitals() {
        assertEquals("苔が生えた。", sentenceWith("苔", "雨が降った。苔が生えた。誰も見ない。"))
        assertEquals("「苔だ。」", sentenceWith("苔", "雨だ。「苔だ。」彼は言う。"))
        assertEquals("काई उगी।", sentenceWith("काई", "बारिश हुई। काई उगी। सब सोए।"))
        assertEquals("نما الطحلب.", sentenceWith("الطحلب", "هطل المطر. نما الطحلب. نام."))
    }

    @Test
    fun sentencesContinueAcrossPagesButNotParagraphs() {
        val pages = listOf(
            PageText(0, "A heading", listOf(0)),
            PageText(9, "Rain fell. The old ", listOf(0)),
            PageText(28, "moss grewNext paragraph.", listOf(9)),
        )
        assertEquals("The old moss grew", sentenceAround(pages, 28))
        assertEquals("The old moss grew", sentenceAround(pages, 24))
        assertEquals("A heading", sentenceAround(pages, 2))
        assertEquals("Next paragraph.", sentenceAround(pages, 37))
    }

    @Test
    fun marksTheWholeWordInItsSentence() {
        val art = SavedWord("art", "en", "The party loved art.")
        assertEquals(16..18, art.rangeInSentence())
        assertEquals(1..1, SavedWord("苔", "ja", "青苔だ").rangeInSentence())
        assertNull(art.copy(sentence = "Nothing").rangeInSentence())
    }

    @Test
    fun savingAgainReplacesTheSameWordOfTheSameLanguage() {
        val again = moss.copy(word = "Moss", updated = 20)
        val french = moss.copy(language = "fr")
        assertEquals(listOf(french, again), listOf(moss, french).with(again))
    }

    @Test
    fun syncTakesTheNewestStateOfEachWord() {
        val removed = moss.forgotten().copy(updated = 20)
        val own = ReadingState(words = listOf(moss))
        val synced = own.synced(Backup(words = listOf(removed)))
        assertEquals(listOf(removed), synced.words)
        assertEquals("", removed.sentence)

        val savedAgain = moss.copy(updated = 30, step = 2)
        assertEquals(
            listOf(savedAgain),
            synced.synced(Backup(words = listOf(savedAgain))).words,
        )
    }

    @Test
    fun restoringBringsRemovedWordsBackWithoutDuplicates() {
        val removed = ReadingState(words = listOf(moss.forgotten().copy(updated = 20)))
        assertEquals(listOf(moss), removed.merge(Backup(words = listOf(moss))).words)

        val reviewed = moss.copy(updated = 30, step = 3)
        val current = ReadingState(words = listOf(reviewed))
        assertEquals(listOf(reviewed), current.merge(Backup(words = listOf(moss))).words)
    }

    @Test
    fun oldBackupsWithoutWordsKeepCurrentWords() {
        val old = json.decodeFromString<Backup>("""{"activity":{"2026-01-01":5}}""")
        val current = ReadingState(words = listOf(moss))
        assertEquals(listOf(moss), current.merge(old).words)
        assertEquals(listOf(moss), current.synced(old).words)
    }

    @Test
    fun backupsCarryWordsAndMovedBooks() {
        val word = moss.copy(work = -7, title = "The Quiet Fen")
        val moved = ReadingState(words = listOf(word)).redirect {
            if (it ==
                -7
            ) {
                7
            } else {
                null
            }
        }
        val text = json.encodeToString(backupOf(LibraryState(), moved))
        val restored = json.decodeFromString<Backup>(text).words
        assertEquals(listOf(word.copy(work = 7)), restored)
    }

    @Test
    fun searchLooksAtWordSentenceAndBook() {
        val lark = SavedWord("lark", "en", "A lark sang.", title = "The Quiet Fen")
        assertEquals(listOf(lark), listOf(moss, lark).matching(" quiet "))
        assertEquals(listOf(moss), listOf(moss, lark).matching("GREW"))
    }

    @Test
    fun ankiExportEscapesPlainTextAndKeepsFormattedDefinitions() {
        val plain = moss.copy(
            sentence = "Moss < 5 cm.",
            definition = "a plant\nof bogs",
            title = "Fen & \"Bog\"",
        )
        val formatted = moss.copy(word = "lark", definition = "<b>a bird</b>")
        val rows = ankiCsv(listOf(plain, formatted)).lines()
        assertTrue(rows.take(3).all { it.startsWith("#") })
        val expected = listOf(
            "moss", "Moss &lt; 5 cm.", "a plant<br>of bogs", "Fen &amp; \"\"Bog\"\"",
        )
        assertEquals(expected.joinToString(",") { "\"$it\"" }, rows[3])
        assertTrue("<b>a bird</b>" in rows[4])
    }
}
