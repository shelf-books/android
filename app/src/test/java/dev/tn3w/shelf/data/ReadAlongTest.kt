// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import dev.tn3w.shelf.sourceOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ShortBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

private const val WORD_MILLIS = 400L
private val SENTENCES = listOf(
    "The lighthouse keeper counted seventeen gulls before breakfast.",
    "Nobody in Harrow Bay believed that the fog could whistle.",
    "Her brother Tobin carried two lanterns and a broken compass.",
    "Every evening the tide returned a different wooden spoon.",
    "Later the baker traded cinnamon loaves for polished shells.",
    "A quiet orchestra rehearsed beneath the old customs house.",
    "When winter arrived the harbour froze into a silver plate.",
    "They skated toward the island carrying letters and marmalade.",
)

private fun passages(sentences: List<String> = SENTENCES) =
    allPassages(TextDocument(listOf(sentences.map(::Block)), emptyList()))

private fun spoken(text: String, from: Long = 0) = wordsOf(text)
    .mapIndexed { index, word -> TimedWord(word.text, from + index * WORD_MILLIS) }

private fun wordsBefore(sentence: Int) =
    wordsOf(SENTENCES.take(sentence).joinToString(" ")).size

private fun timeline(vararg lines: Line, heard: Long = 100_000) = Timeline(
    1,
    listOf("a.mp3"),
    100_000,
    lines = lines.toList(),
    heard = listOf(Stretch(0, heard)),
)

private fun line(millis: Long, offset: Int, section: Int = 0) =
    Line(millis, millis + 1000, section, offset, "x".repeat(10), offset / 100f)

class ReadAlongTest {
    private val alignment = Alignment(passages())

    private fun linesOf(words: List<TimedWord>) =
        alignment.lines(alignment.match(words, emptyList(), 0f))

    @Test
    fun placesEverySentenceWhereItIsSpoken() {
        val lines = linesOf(spoken(SENTENCES.joinToString(" ")))
        assertEquals(SENTENCES, lines.map(Line::text))
        lines.forEachIndexed { index, line ->
            assertEquals(wordsBefore(index) * WORD_MILLIS, line.millis)
        }
    }

    @Test
    fun toleratesMisheardWords() {
        val heard = SENTENCES.joinToString(" ")
            .replace("lighthouse", "lighthause").replace("Harrow", "Harro")
            .replace("spoon", "moon").replace("orchestra", "orchester")
        assertEquals(SENTENCES.size, linesOf(spoken(heard)).size)
    }

    @Test
    fun ignoresAnIntroductionThatIsNotInTheBook() {
        val intro = "This recording was made by volunteers for everyone to enjoy freely"
        val lines = linesOf(spoken("$intro ${SENTENCES.joinToString(" ")}"))
        assertEquals(wordsOf(intro).size * WORD_MILLIS, lines.first().millis)
    }

    @Test
    fun leavesOutSentencesTheNarratorSkipped() {
        val read = SENTENCES.filterIndexed { index, _ -> index !in 3..4 }
        val texts = linesOf(spoken(read.joinToString(" "))).map(Line::text)
        assertEquals(read, texts)
    }

    @Test
    fun findsNothingInUnrelatedSpeech() {
        val words = spoken("Please remember to update your billing address online today")
        assertTrue(alignment.match(words, emptyList(), 0f).isEmpty())
    }

    @Test
    fun startsInTheMiddleOfTheBook() {
        val heard = spoken(SENTENCES.drop(5).joinToString(" "), from = 50_000)
        val lines = linesOf(heard)
        assertEquals(SENTENCES.drop(5), lines.map(Line::text))
        assertEquals(50_000L, lines.first().millis)
    }

    @Test
    fun dropsAnchorsThatRunBackwards() {
        val anchors = listOf(
            Anchor(0, 0), Anchor(10, 1000), Anchor(500, 2000), Anchor(20, 3000),
            Anchor(30, 4000),
        )
        assertEquals(listOf(0, 10, 20, 30), increasing(anchors).map(Anchor::at))
    }

    @Test
    fun splitsUnspacedScriptsIntoCharacters() {
        assertEquals(listOf("東", "京", "行"), wordsOf("東京、行").map(TextWord::text))
        assertEquals(listOf("dont", "stop"), wordsOf("Don’t STOP!").map(TextWord::text))
        assertEquals(listOf("uber"), wordsOf("Ü\u00ADber").map(TextWord::text))
    }

    @Test
    fun breaksSentencesInOtherScripts() {
        val japanese = "雨が降った。彼は「行こう。」と言った。終わり"
        assertEquals(4, sentences(japanese).size)
        assertEquals(japanese, sentences(japanese).joinToString(""))
        assertEquals(2, sentences("वह घर गया। बारिश हो रही थी।").size)
    }

    @Test
    fun joinsCharactersSplitAcrossTokens() {
        val bytes = "é né".encodeToByteArray()
        val tokens = listOf(
            bytes.copyOfRange(0, 1), bytes.copyOfRange(1, 4), bytes.copyOfRange(4, 6),
        )
        val heard = heardOf(tokens, listOf(100, 200, 300))
        assertEquals("é né", heard.text)
        assertEquals(heard.text.length, heard.millis.size)
        assertEquals(300L, heard.millis.last())
    }

    @Test
    fun cutsWindowsAtTheQuietestMoment() {
        val samples = FloatArray(40 * LISTENING_RATE) { if (it % 2 == 0) 0.3f else -0.3f }
        samples.fill(0f, 25 * LISTENING_RATE, 26 * LISTENING_RATE)
        val sounds = samples.toList().chunked(5000)
            .mapIndexed { index, part ->
                Sound(millisOf(index * 5000), part.toFloatArray())
            }
        val windows = windowsOf(sounds.asSequence()).map {
            it.millis to it.count
        }.toList()
        assertEquals(2, windows.size)
        assertTrue(windows[1].first in 25_000..26_000)
        assertEquals(samples.size, windows.sumOf { it.second })
    }

    @Test
    fun resamplesWithoutChangingPitchOrLength() {
        for (rate in listOf(8_000, 22_050, 44_100, 48_000)) {
            val input = ShortArray(rate * 2) {
                val value = sin(2 * PI * 440 * (it / 2) / rate) * 16_000
                value.toInt().toShort()
            }
            val resampler = Resampler(rate, 2)
            val output = input.toList().chunked(999 * 2)
                .flatMap {
                    resampler.resample(ShortBuffer.wrap(it.toShortArray())).toList()
                }
            assertTrue("$rate", abs(output.size - LISTENING_RATE) < 60)
            val error = output.drop(200).dropLast(200).withIndex().maxOf { (at, value) ->
                val time = (at + 200.0) / LISTENING_RATE
                abs(value - sin(2 * PI * 440 * time) * 16_000 / Short.MAX_VALUE)
            }
            assertTrue("$rate is off by $error", error < 0.02)
        }
    }

    @Test
    fun hearsTheWholeRecordingFromTheMiddleOnce() {
        val total = 200_000L
        val asked = mutableListOf<Long>()
        val readAlong = ReadAlong(
            alignment,
            listOf(Track("a", "", 80_000), Track("b", "", 120_000)),
            { track, from ->
                asked += from + track * 80_000L
                val length = if (track == 0) 80_000 else 120_000
                (from until length step 1000)
                    .map { Sound(it, FloatArray(LISTENING_RATE)) }.asSequence()
            },
            { _, _ -> Heard("", emptyList()) },
        )
        val steps = readAlong.follow(Timeline(1, listOf("a", "b"), total)) { 100_000 }
        assertTrue(steps.last().isComplete)
        assertEquals(listOf(100_000L, 0L, 80_000L), asked)
    }

    @Test
    fun finishesWhenTheAudioIsShorterThanItsLength() {
        val readAlong = ReadAlong(
            alignment,
            listOf(Track("a", "", 60_000)),
            { _, _ -> emptySequence() },
            { _, _ -> Heard("", emptyList()) },
        )
        val timeline = readAlong.follow(Timeline(1, listOf("a"), 60_000)) { 0 }.last()
        assertTrue(timeline.isComplete)
    }

    @Test
    fun givesUpOnTheWrongAudiobook() {
        val hour = 3_600_000L
        val chance = Line(5000, 9000, 0, 0, SENTENCES[0], 0f)
        val wrong = Timeline(1, listOf("a"), 40 * hour, lines = listOf(chance))
        assertFalse(wrong.hearing(0, hour / 6).isHopeless)
        assertTrue(wrong.hearing(0, hour / 2).isHopeless)
        val right = wrong.copy(lines = listOf(chance.copy(end = hour / 4)))
        assertFalse(right.hearing(0, hour / 2).isHopeless)
        assertTrue(Timeline(1, listOf("a"), 9000).hearing(0, 9000).isHopeless)
    }

    @Test
    fun joinsHeardStretches() {
        val timeline = Timeline(1, emptyList(), 100).hearing(50, 60).hearing(0, 20)
            .hearing(20, 50)
        assertEquals(listOf(Stretch(0, 60)), timeline.heard)
        assertEquals(listOf(Stretch(60, 100)), timeline.unheard())
        assertEquals(0.6f, timeline.share)
        assertFalse(timeline.isComplete)
    }

    @Test
    fun listeningMovesTheReaderToTheSpokenSentence() {
        val audiobook = Audiobook(listOf(Track("a.mp3", "", 100_000)), 0, 5_500)
        val progress = Progress("1.epub", pages = 50)
        val read = progress.listenedTo(audiobook, timeline(line(0, 0), line(5000, 40)))
        assertEquals(40, read.offset)
        assertEquals(20, read.page)
        assertFalse(read.listened)
        val pause = audiobook.copy(millis = 50_000)
        assertEquals(progress, progress.listenedTo(pause, timeline(line(0, 0))))
        val unheard = progress.listenedTo(pause, timeline(line(0, 0), heard = 10_000))
        assertTrue(unheard.listened)
        assertEquals(25, unheard.page)
    }

    @Test
    fun readingMovesTheAudioToTheSentence() {
        val audiobook =
            Audiobook(listOf(Track("a.mp3", "", 4_000), Track("b", "", 96_000)))
        val timeline = timeline(line(0, 0), line(5000, 40), line(9000, 5, section = 1))
        val reading = Progress("1.epub", section = 0, offset = 45, pages = 9)
        val moved = audiobook.readTo(reading, timeline)
        assertEquals(1 to 1000L, moved.track to moved.millis)
        val next = reading.copy(section = 1, offset = 0)
        assertEquals(9000L, timeline.lineOf(next)?.millis)
        assertNull(timeline.lineOf(reading.copy(section = 2)))
    }

    @Test
    fun timelineBelongsToItsBookAndAudio() {
        val audiobook = Audiobook(listOf(Track("a.mp3", "", 1)))
        assertTrue(timeline().fits(1, audiobook))
        assertFalse(timeline().fits(2, audiobook))
        assertFalse(timeline().fits(1, Audiobook(listOf(Track("b.mp3", "", 1)))))
    }

    @Test
    fun followsPagesOfAPdf() {
        val document = textOf(listOf(SENTENCES[0], SENTENCES[1]))
        assertEquals(2, document.sections.size)
        val progress = Progress("1.pdf", page = 0, pages = 2)
        assertEquals(1, progress.following(line(0, 0, section = 1), paged = true).page)
        assertEquals(listOf(0, 1), allPassages(document).map(Passage::section))
    }

    @Test
    fun pdfPositionsStayOnTheirPageInTheTextView() {
        val document = textOf(listOf(SENTENCES[0], SENTENCES[1]))
        val turned = Progress("1.pdf", section = 0, offset = 7, page = 1, spoken = 3)
        val expected = turned.copy(section = 1, offset = 0, spoken = 0)

        assertEquals(expected, turned.placedIn(document))
        assertEquals(expected.copy(offset = 5), expected.copy(offset = 5).onPage())
        assertEquals(turned, turned.placedIn(TextDocument(emptyList(), emptyList())))
        assertEquals(Bookmark(1, 0, 1), Bookmark(page = 1).placedIn(document))
    }

    @Test
    fun readingAPdfAloudKeepsPageAndSentence() {
        val document = textOf(listOf(SENTENCES[0], SENTENCES[1]))
        val source = sourceOf(document, Progress("1.pdf", page = 1, pages = 2))!!
        val spoken = source.progressAt(source.start)

        assertEquals(1, source.passages[source.start].section)
        assertEquals(1 to 1, spoken.section to spoken.page)
    }

    @Test
    fun listeningKeepsTheChosenView() {
        val viewed = Progress("1.pdf", rightToLeft = true, asText = true)
        val heard = Progress("1.pdf", page = 4).viewedLike(viewed)

        assertEquals(viewed.copy(page = 4), heard)
    }
}
