// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

private fun prose(subject: String) =
    "$subject walked along the river for a long time, thinking about everything " +
        "that had happened since the winter. It was a quiet evening. Nobody spoke. " +
        "The water moved slowly and the light faded behind the hills. "

private fun chapter(title: String, subject: String) = listOf(
    Block(title, heading = 1),
    Block(prose(subject).repeat(3)),
)

private fun document(vararg blocks: Block) = byHeadings(blocks.toList())

private fun spoken(vararg blocks: Block) = speechOf(document(*blocks)).map { it.text }

private fun chapters(numbers: IntRange, subject: String) =
    numbers.flatMap { chapter("Chapter $it", "$subject$it") }

private fun assertReadsToTheEnd(vararg blocks: Block) {
    val text = spoken(*blocks)
    val missing = blocks.map { sentences(it.text).first() }.filter { it !in text }
    assertEquals(emptyList<String>(), missing)
}

class SpeechTest {
    @Test
    fun readsPartsThatCountTheirChaptersFromOneAgain() = assertReadsToTheEnd(
        *chapters(1..9, "Ann").toTypedArray(),
        Block("Part Two", heading = 1),
        *chapters(1..9, "Bob").toTypedArray(),
    )

    @Test
    fun readsEveryBookOfACollection() {
        val text = spoken(
            *chapters(1..5, "Ann").toTypedArray(),
            Block("End of Book One"),
            *chapter("Acknowledgements", "Zed").toTypedArray(),
            Block("Contents", heading = 1),
            *chapters(1..4, "Bob").toTypedArray(),
        )
        assertTrue(text.any { it.startsWith("Bob4") })
    }

    @Test
    fun readsPastTheEndOfANumberedPart() {
        for (marker in listOf("End of Book One", "*** END OF PART 1 ***")) {
            assertReadsToTheEnd(
                *chapters(1..6, "Ann").toTypedArray(),
                Block(marker),
                *chapters(7..10, "Bob").toTypedArray(),
            )
        }
    }

    @Test
    fun readsPastChaptersNamedLikeBackMatter() = assertReadsToTheEnd(
        *chapters(1..6, "Ann").toTypedArray(),
        *chapter("About Time", "Cy").toTypedArray(),
        *chapters(7..10, "Bob").toTypedArray(),
    )

    @Test
    fun readsNumberedHeadingsThatAreNotCalledChapters() = assertReadsToTheEnd(
        *(1..6).flatMap { chapter("Day $it", "Ann$it") }.toTypedArray(),
        *chapter("About Time", "Cy").toTypedArray(),
        *(7..12).flatMap { chapter("Day $it", "Bob$it") }.toTypedArray(),
    )

    @Test
    fun readsChaptersOfShortDialogue() {
        val dialogue = (1..12).map { Block("“Is it $it?” Ann asked.") }.toTypedArray()
        val before = chapters(1..6, "Ann").toTypedArray()
        val title = Block("Chapter 7", heading = 1)
        assertReadsToTheEnd(*before, title, *dialogue)
        assertReadsToTheEnd(
            *before, title, *dialogue, *chapters(8..10, "Bob").toTypedArray(),
        )
    }

    @Test
    fun readsPlainWordsThatLookLikeBackMatterInTheLastChapter() {
        for (word in listOf("Notes", "Index.", "Characters", "Dedicated.")) {
            assertReadsToTheEnd(
                *chapters(1..6, "Ann").toTypedArray(),
                Block(word),
                Block(prose("Bob").repeat(3)),
            )
        }
    }

    private fun assertReadsFromTheStart(vararg opening: Block) {
        val later = arrayOf(
            Block("Part Two", 1),
            Block(prose("Bob").repeat(10)),
            Block(prose("Cleo").repeat(10)),
        )
        val text = spoken(*opening, *later)
        assertTrue(text.first(), text.first().startsWith("Ann"))
        assertTrue(text.any { it.startsWith("Cleo") })
    }

    @Test
    fun readsNamedChaptersBeforeTheFirstNumberedPart() = assertReadsFromTheStart(
        Block(prose("Ann").repeat(10)),
        Block("The Lighthouse", 2),
        Block(prose("Ann").repeat(10)),
    )

    @Test
    fun readsUntitledTextBeforeTheFirstNumberedPart() =
        assertReadsFromTheStart(Block(prose("Ann").repeat(20)))

    @Test
    fun readsAStoryWithoutTitlesAfterFrontMatter() {
        val story = List(20) { Block(prose("Ann")) }
        val text = spoken(
            Block("Dedication", 1),
            *story.toTypedArray(),
            Block("Epilogue", 1),
            Block(prose("Bob").repeat(3)),
        )
        assertTrue(text.any { it.startsWith("Ann") })
        assertTrue(text.any { it.startsWith("Bob") })
    }

    @Test
    fun keepsTextBeforeABannerInTheMiddle() {
        val story = List(20) { Block(prose("Ann")) }.toTypedArray()
        val rest = List(30) { Block(prose("Bob")) }.toTypedArray()
        val text = spoken(*story, Block("*** A new beginning ***"), *rest)
        assertTrue(text.first(), text.first().startsWith("Ann"))
    }

    @Test
    fun skipsPreviewsOfOtherBooks() {
        for (title in listOf("Excerpt", "An Excerpt from The Lake", "The Lake")) {
            val text = spoken(
                *chapters(1..12, "Ann").toTypedArray(),
                Block(title, heading = 1),
                *chapter("Chapter 1", "Zed").toTypedArray(),
            )
            assertTrue(title, text.any { it.startsWith("Ann12") })
            assertFalse(title, text.any { it.startsWith("Zed") })
        }
    }

    @Test
    fun skipsCapitalizedBackMatterWithoutHeadingMarkup() {
        val text = spoken(
            *chapters(1..6, "Ann").toTypedArray(),
            Block("NOTES"),
            Block(prose("Zed")),
        )
        assertFalse(text.any { it.startsWith("Zed") })
    }

    @Test
    fun skipsFrontAndBackMatterAroundNumberedChapters() {
        val text = spoken(
            Block("Copyright 2020. All rights reserved. ISBN 123", heading = 1),
            Block("Contents", heading = 1),
            Block("Chapter 1", heading = 2),
            Block("Chapter 2", heading = 2),
            *chapter("Chapter 1", "Anna").toTypedArray(),
            *chapter("Chapter 2", "Ben").toTypedArray(),
            Block("Acknowledgements", heading = 1),
            Block("Thanks to everybody who helped me write this book."),
            Block("About the author", heading = 1),
            Block(prose("Zed").repeat(2)),
        )
        assertEquals("Chapter 1", text.first())
        assertTrue(text.any { it.contains("Ben") })
        assertFalse(text.any { it.contains("Zed") || it.contains("ISBN") })
    }

    @Test
    fun readsChapterReferencesInPlace() {
        val references = listOf(
            "chapter 5 for goodwill-boosting techniques).",
            "Chapter 5 explains how to build rapport.",
            "Part 15, subsection A applies here.",
            "Kapitel 3 beschreibt das genauer.",
        )
        for (reference in references) {
            val text = spoken(
                Block(prose("Ann").repeat(3)),
                Block(reference),
                Block(prose("Bob").repeat(3)),
            )
            assertTrue(reference, text.first().startsWith("Ann"))
            assertTrue(reference, text.contains(reference))
        }
    }

    @Test
    fun startsAtChapterTitlesWithoutHeadingMarkup() {
        val titles = listOf(
            "Chapter 5",
            "Chapter 5: The Storm",
            "Chapter V. The River",
            "Kapitel 3 Die Reise",
            "Part Two",
        )
        for (title in titles) {
            val text = spoken(
                Block("A short note from the publisher."),
                Block(title),
                Block(prose("Bob").repeat(3)),
            )
            assertTrue(title, text.first().startsWith(title.substringBefore('.')))
        }
    }

    @Test
    fun readsChapterReferenceOpeningASection() {
        val sections = listOf(
            listOf(Block(prose("Ann").repeat(3) + "You can refer back to")),
            listOf(
                Block("chapter 5 for goodwill-boosting techniques)."),
                Block(prose("Bob").repeat(3)),
            ),
        )
        val text = speechOf(TextDocument(sections, emptyList())).map { it.text }
        assertTrue(text.first().startsWith("Ann"))
    }

    @Test
    fun keepsPdfSentencesWithChapterShapedLinesTogether() {
        val lines = mapOf(
            "You can refer back to" to "chapter 5 for goodwill techniques). Then",
            "He is an excellent" to "parti, being handsome, well off, and of good birth.",
        )
        for ((before, line) in lines) {
            val page = listOf(prose("Ann").trim(), "${prose("Ann").trim()} $before", line)
            val text = speechOf(textOf(listOf(page.joinToString("\n")))).map { it.text }
            val joined = "$before ${line.substringBefore(',').substringBefore(')')}"
            assertTrue(text.toString(), text.any { it.contains(joined) })
        }
    }

    @Test
    fun keepsShortParagraphsThatLookLikeBackMatterMidChapter() {
        val text = spoken(
            *chapter("Chapter 1", "Ann").toTypedArray(),
            Block("Chapter 2", heading = 1),
            Block(prose("Bob").repeat(3)),
            Block("About thirty minutes later…"),
            Block(prose("Cy").repeat(3)),
        )
        assertTrue(text.contains("About thirty minutes later…"))
        assertTrue(text.last().startsWith("The water"))
        assertTrue(text.any { it.startsWith("Cy") })
    }

    @Test
    fun skipsBackMatterTitledByItsOpeningParagraph() {
        val sections = listOf(
            chapter("Chapter 1", "Ann"),
            chapter("Chapter 2", "Bob"),
            listOf(Block("About the author"), Block(prose("Zed").repeat(2))),
        )
        val text = speechOf(TextDocument(sections, emptyList())).map { it.text }
        assertTrue(text.any { it.startsWith("Bob") })
        assertFalse(text.any { it.contains("Zed") })
    }

    @Test
    fun keepsPrologueAndEpilogue() {
        val text = spoken(
            *chapter("Prologue", "Ann").toTypedArray(),
            *chapter("Chapter 1", "Bob").toTypedArray(),
            *chapter("Epilogue", "Cy").toTypedArray(),
        )
        assertEquals("Prologue", text.first())
        assertTrue(text.any { it.startsWith("Cy") })
    }

    @Test
    fun cutsAtAnyStartAndEndBanner() {
        val text = spoken(
            Block("Some licence text from a site."),
            Block("=== BEGIN OF TEXT ==="),
            *chapter("Chapter 1", "Dee").toTypedArray(),
            Block("*** END OF THIS EBOOK ***"),
            Block("Donate to keep this site running."),
        )
        assertEquals("Chapter 1", text.first())
        assertFalse(
            text.toString(),
            text.any {
                it.contains("Donate") || it.contains("licence")
            },
        )
    }

    @Test
    fun keepsBannerLookalikesInProse() {
        val text = spoken(
            *chapter("Chapter 1", "Eve").toTypedArray(),
            Block("End of Chapter 1 was near, and the end of the road too."),
        )
        assertTrue(text.last().startsWith("End of Chapter 1"))
    }

    @Test
    fun dropsRunningHeadersAndNotes() {
        val blocks = (1..6).flatMap {
            listOf(Block("MY BOOK $it"), Block(prose("Fay") + "[3]"))
        }
        val text = speechOf(
            textDocument(
                blocks.joinToString("\n\n") {
                    it.text
                },
            ),
        ).map { it.text }
        assertFalse(text.any { it.contains("MY BOOK") || it.contains("[3]") })
    }

    @Test
    fun splitsSentencesButNotAbbreviations() {
        assertEquals(
            listOf("Mr. Bennet said hello.", "“Why?” asked J. K. Rowling.", "Fine!"),
            sentences("Mr. Bennet said hello. “Why?” asked J. K. Rowling. Fine!"),
        )
    }

    @Test
    fun splitsHugeSentences() {
        assertTrue(sentences("a".repeat(8000)).all { it.length <= 3500 })
    }

    @Test
    fun passagesKnowTheirPlace() {
        val passages = speechOf(document(*chapter("Chapter 1", "Gus").toTypedArray()))
        assertEquals(0, passages.first().section)
        assertTrue(passages.map { it.offset }.zipWithNext().all { (a, b) -> a <= b })
    }

    @Test
    fun readsPdfPagesWithoutHeadersAndPageNumbers() {
        val pages = (1..8).map { page ->
            "BOOK TITLE\n${prose("Hal${'a' + page}").trim()}\n$page"
        }
        val text = speechOf(textOf(pages)).map { it.text }
        assertFalse(text.any { it.contains("BOOK TITLE") })
        assertTrue(text.none { it.trim().all(Char::isDigit) })
        assertTrue(text.toString(), text.isNotEmpty())
    }

    @Test
    fun detectsLanguage() {
        fun language(text: String) = languageOf(listOf(Passage(text.repeat(5), 0, 0)))
        assertEquals("en", language("It was the best of times and the girl had to go. "))
        assertEquals("de", language("Der Mann ist nicht da und die Frau sagt ein Wort. "))
        assertEquals("ru", language("Он был здесь и она тоже была здесь. "))
        assertEquals("ja", language("これは日本語の文章です。私は本を読みます。"))
    }
}
