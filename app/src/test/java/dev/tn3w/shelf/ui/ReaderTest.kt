// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.ParagraphStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.intl.LocaleList
import androidx.compose.ui.text.style.Hyphens
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextIndent
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import dev.tn3w.shelf.data.Block
import dev.tn3w.shelf.data.LearningWords
import dev.tn3w.shelf.data.PageText
import dev.tn3w.shelf.data.SavedWord
import dev.tn3w.shelf.data.Settings
import dev.tn3w.shelf.data.WordMark
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private val SCREEN = Size(1000f, 2000f)

class ReaderTest {
    @Test
    fun placeInsideATallPageFitsEveryScreenWidth() {
        val part = partOf(offset = 6000, height = 20_000)

        assertEquals(6000, offsetOf(part, height = 20_000))
        assertEquals(12_000, offsetOf(part, height = 40_000))
        assertEquals(20_000, offsetOf(part = 90_000, height = 20_000))
    }

    @Test
    fun placeInsideATallPageDoesNotDrift() {
        val height = 20_250
        for (offset in 0..height step 7) {
            val restored = offsetOf(partOf(offset, height), height)
            assertEquals(restored, offsetOf(partOf(restored, height), height))
        }
    }

    @Test
    fun onlySlicesNearTheScreenAreShown() {
        fun near(hidden: Int) = nearSlices(hidden, screen = 2000, 20_000, count = 20)

        assertEquals(0..3, near(hidden = 0))
        assertEquals(9..13, near(hidden = 10_000))
        assertEquals(0..1, near(hidden = -2000))
        assertEquals(19..19, near(hidden = 20_000))
    }

    @Test
    fun splitsPagesIntoParagraphs() {
        val text = buildAnnotatedString {
            append("end of a paragraph")
            withStyle(ParagraphStyle()) { append("First.") }
            withStyle(ParagraphStyle()) { append("Second.") }
        }

        assertEquals(listOf(0..17, 18..23, 24..30), paragraphRanges(text))
    }

    @Test
    fun bookmarkExcerptSkipsHeadingsAndSeparatesParagraphs() {
        val heading = ParagraphStyle(textAlign = TextAlign.Center)
        val text = buildAnnotatedString {
            withStyle(heading) { append("IV.") }
            withStyle(ParagraphStyle()) { append("Rain fell.") }
            withStyle(ParagraphStyle()) { append("Then sun.") }
        }

        assertEquals("Rain fell. Then sun.", pageExcerpt(text))
    }

    @Test
    fun scrolledPagesEndBetweenParagraphs() {
        assertEquals(30, paragraphEnd(listOf(10, 30, 50), start = 0, end = 44))
        assertEquals(50, paragraphEnd(listOf(10, 30, 50), start = 30, end = 50))
    }

    @Test
    fun scrolledPagesKeepParagraphsTallerThanTheScreenWhole() {
        assertEquals(50, paragraphEnd(listOf(10, 30, 50), start = 30, end = 44))
        assertEquals(40, paragraphEnd(listOf(10, 9000), start = 10, end = 40))
    }

    @Test
    fun smallCapitalsAreDrawnButNotWritten() {
        val text = buildAnnotatedString {
            append("Mira ß")
            addStringAnnotation("capitals", "", 1, 6)
        }

        assertEquals("MIRA ß", text.drawn().text)
        assertEquals("Mira ß", text.text)
    }

    @Test
    fun cellsOfARowStayTogether() {
        val text = buildAnnotatedString {
            listOf("3;0;40", "3;40;60", "4;0;40", null).forEach { cell ->
                withStyle(ParagraphStyle()) { append("Text") }
                cell?.let { addStringAnnotation("cell", it, length - 4, length - 3) }
            }
        }

        assertEquals(
            listOf(listOf(0..3, 4..7), listOf(8..11), listOf(12..15)),
            rowsOf(text),
        )
    }

    @Test
    fun autoScrollDistanceGrowsWithSpeedAndTime() {
        assertEquals(0.6f, scrolledDistance(speed = 4, 50_000_000).value, 0.001f)
        assertEquals(1.2f, scrolledDistance(speed = 8, 50_000_000).value, 0.001f)
    }

    @Test
    fun autoScrollDoesNotLeapAfterALongFrame() {
        val afterBreak = scrolledDistance(speed = 4, 60_000_000_000)

        assertEquals(1.2f, afterBreak.value, 0.001f)
    }

    @Test
    fun readShareCountsCharactersAcrossSections() {
        val sections = listOf(
            listOf(Block("One."), Block("Two.")),
            emptyList(),
            listOf(Block("Three.")),
        )
        assertEquals(listOf(0, 8, 8, 14), charactersBefore(sections))
    }

    @Test
    fun indentsOnlyParagraphsStartingOnThePage() {
        val indent = TextIndent(firstLine = 1.5.em)
        val text = buildAnnotatedString {
            withStyle(ParagraphStyle(textIndent = indent)) { append("First one.") }
            withStyle(ParagraphStyle(textIndent = indent)) { append("Second.") }
        }
        fun indents(start: Int) =
            pageText(text, start, text.length).paragraphStyles.map { it.item.textIndent }

        assertEquals(listOf(indent, indent), indents(0))
        assertEquals(listOf(null, indent), indents(6))
        assertEquals(listOf(indent), indents(10))
    }

    @Test
    fun movesWordsSplitAtPageEndsToTheNextPage() {
        assertEquals(118, pageEnd(100, 120, TextRange(118, 126)))
        assertEquals(120, pageEnd(100, 120, TextRange(120, 126)))
        assertEquals(120, pageEnd(100, 120, TextRange(119, 120)))
        assertEquals(120, pageEnd(100, 120, TextRange(100, 126)))
    }

    @Test
    fun keepsLineSpacingBetweenParagraphs() {
        val style = readerStyle(Settings(), Color.Black, FontFamily.Serif)

        assertEquals(LineHeightStyle.Trim.None, style.lineHeightStyle?.trim)
    }

    @Test
    fun takesTheTextDirectionFromTheText() {
        val style = readerStyle(Settings(), Color.Black, FontFamily.Serif)

        assertEquals(TextDirection.Content, style.textDirection)
    }

    @Test
    fun hyphenatesInTheBookLanguage() {
        val style = readerStyle(Settings(), Color.Black, FontFamily.Serif, "de")

        assertEquals(Hyphens.Auto, style.hyphens)
        assertEquals(LocaleList("de"), style.localeList)
    }

    @Test
    fun skipsHyphenationWhenTurnedOff() {
        val style =
            readerStyle(Settings(hyphenate = false), Color.Black, FontFamily.Serif)

        assertEquals(Hyphens.None, style.hyphens)
    }

    @Test
    fun countsPagesTurnedPastTheFurthest() {
        assertEquals(1, newPagesRead(previous = 4, settled = 5, furthest = 4))
        assertEquals(2, newPagesRead(previous = 4, settled = 6, furthest = 4))
        assertEquals(1, newPagesRead(previous = 8, settled = 10, furthest = 9))
        assertEquals(1, newPagesRead(previous = 40, settled = 41, furthest = 40))
    }

    @Test
    fun ignoresJumpsRereadingAndBackwardTurns() {
        assertEquals(0, newPagesRead(previous = 4, settled = 40, furthest = 4))
        assertEquals(0, newPagesRead(previous = 4, settled = 5, furthest = 9))
        assertEquals(0, newPagesRead(previous = 5, settled = 4, furthest = 5))
    }

    @Test
    fun countsOnlyPagesTurnedByHandDuringNarration() {
        assertEquals(1, handPagesRead(4, settled = 5, furthest = 4, spoken = 4))
        assertNull(handPagesRead(4, settled = 5, furthest = 4, spoken = 5))
        assertEquals(1, handPagesRead(4, settled = 5, furthest = 4, spoken = null))
    }

    @Test
    fun estimatesTimeLeftFromPageTurns() {
        val pace = listOf(30L, 60L, 90L, 60L, 60L).fold(Pace()) { pace, seconds ->
            pace.turned(seconds)
        }

        assertEquals(600L, pace.secondsFor(10))
    }

    @Test
    fun waitsForEnoughTurnsAndIgnoresSkimmingAndBreaks() {
        val pace = listOf(60L, 3L, 3600L, 60L, 60L, 60L).fold(Pace()) { pace, seconds ->
            pace.turned(seconds)
        }

        assertNull(pace.secondsFor(10))
        assertEquals(600L, pace.turned(60).secondsFor(10))
    }

    @Test
    fun flippingPastTitlePagesSetsNoPace() {
        val flipped = (1..8).fold(Pace()) { pace, _ -> pace.turned(3) }
        assertNull(flipped.secondsFor(160))
    }

    @Test
    fun twoPagesTurnedTogetherCountTwice() {
        assertEquals(Pace(seconds = 80, pages = 2), Pace().turned(80, count = 2))
        assertEquals(Pace(), Pace().turned(12, count = 2))
    }

    @Test
    fun twoPagesNeedAWideScreen() {
        assertTrue(fitsTwoPages(width = 850.dp, height = 390.dp))
        assertTrue(fitsTwoPages(width = 690.dp, height = 780.dp))
        assertFalse(fitsTwoPages(width = 800.dp, height = 1230.dp))
        assertFalse(fitsTwoPages(width = 390.dp, height = 850.dp))
    }

    @Test
    fun textPagesPairFromTheStart() {
        assertEquals(listOf(0..1, 2..3, 4..4), spreadsOf(5, twoPages = true))
        assertEquals(listOf(0..0, 1..1), spreadsOf(2, twoPages = false))
        assertEquals(emptyList<IntRange>(), spreadsOf(0, twoPages = true))
    }

    @Test
    fun coversAndDoublePagesStandAlone() {
        val spreads = spreadsOf(8, twoPages = true, alone = setOf(0, 4))

        assertEquals(listOf(0..0, 1..2, 3..3, 4..4, 5..6, 7..7), spreads)
    }

    @Test
    fun findsTheSpreadOfAPage() {
        val spreads = listOf(0..0, 1..2, 3..4)

        val found = listOf(-1, 0, 1, 2, 4, 5).map(spreads::indexOfPage)

        assertEquals(listOf(0, 0, 1, 1, 2, 2), found)
    }

    @Test
    fun pagesMeetAtTheSpineInReadingOrder() {
        fun sides(rightToLeft: Boolean) = (1..2).map { spineSide(it, 1..2, rightToLeft) }

        assertEquals(listOf(1f, -1f), sides(rightToLeft = false))
        assertEquals(listOf(-1f, 1f), sides(rightToLeft = true))
        assertEquals(0f, spineSide(0, 0..0, rightToLeft = true))
    }

    @Test
    fun chapterEndsAtNextChapterOrBookEnd() {
        assertEquals(20, chapterEnd(listOf(0, 20, 40), page = 5, count = 60))
        assertEquals(60, chapterEnd(listOf(0, 20, 40), page = 45, count = 60))
    }

    @Test
    fun jumpsRememberWhereReadingLeftOff() {
        val first = null.then(from = 12, to = 80)
        assertEquals(Jump(12, 80), first)
        assertEquals(Jump(12, 3), first.then(from = 80, to = 3))
        assertEquals(Jump(85, 3), first.then(from = 85, to = 3))
        assertEquals(first, first.then(from = 80, to = 80))
    }

    @Test
    fun wideMiddleOpensMenuAndEdgesTurnPages() {
        assertEquals(TapAction.Previous, tapAction(50f, 1000, menuShown = false))
        assertEquals(TapAction.Menu, tapAction(300f, 1000, menuShown = false))
        assertEquals(TapAction.Menu, tapAction(700f, 1000, menuShown = false))
        assertEquals(TapAction.Next, tapAction(950f, 1000, menuShown = false))
    }

    @Test
    fun rightToLeftSettingOrBookDirectionMirrorsPages() {
        assertFalse(pagesRightToLeft(setting = false, book = false))
        assertTrue(pagesRightToLeft(setting = true, book = false))
        assertTrue(pagesRightToLeft(setting = false, book = true))
    }

    @Test
    fun rightToLeftSwapsTurnZones() {
        assertEquals(TapAction.Next, tapAction(50f, 1000, false, rightToLeft = true))
        assertEquals(TapAction.Previous, tapAction(950f, 1000, false, rightToLeft = true))
    }

    @Test
    fun pinchKeepsThePointUnderTheFingers() {
        val centroid = Offset(300f, 800f)
        val zoom = Zoom().by(centroid, 2f, Offset.Zero, SCREEN)

        assertEquals(2f, zoom.scale)
        assertEquals(centroid, centroid * zoom.scale + zoom.offset)
    }

    @Test
    fun zoomStaysWithinLimitsAndPageEdges() {
        val zoom = Zoom().by(Offset.Zero, 100f, Offset(500f, 500f), SCREEN)
        val panned = zoom.by(Offset.Zero, 1f, Offset(-99_999f, -99_999f), SCREEN)

        assertEquals(Zoom(5f, Offset.Zero), zoom)
        assertEquals(Offset(-4000f, -8000f), panned.offset)
        assertEquals(Zoom(), panned.by(Offset.Zero, 0.01f, Offset.Zero, SCREEN))
    }

    @Test
    fun doubleTapZoomsInAndBackOut() {
        val zoomed = Zoom().toggled(Offset(500f, 1000f), SCREEN)

        assertTrue(zoomed.zoomed)
        assertEquals(Zoom(), zoomed.toggled(Offset.Zero, SCREEN))
    }

    @Test
    fun zoomedTapLandsOnTheContentUnderTheFinger() {
        val finger = Offset(300f, 800f)
        val zoom = Zoom().by(finger, 2f, Offset(40f, -60f), SCREEN)

        assertEquals(finger, Zoom().content(finger))
        assertEquals(finger, zoom.content(finger) * zoom.scale + zoom.offset)
    }

    @Test
    fun anyTapClosesOpenMenu() {
        assertEquals(TapAction.Menu, tapAction(50f, 1000, menuShown = true))
        assertEquals(TapAction.Menu, tapAction(950f, 1000, menuShown = true))
    }

    @Test
    fun keepsMarginOnPhones() {
        assertEquals(28.dp, sideMargin(width = 400.dp, margin = 28.dp))
    }

    @Test
    fun capsLineWidthOnTablets() {
        val width = 1200.dp
        val side = sideMargin(width, margin = 28.dp)
        assertTrue(side > 28.dp)
        assertEquals(sideMargin(width + 200.dp, 28.dp) - 100.dp, side)
    }

    @Test
    fun brightnessFollowsFingerBackToStart() {
        val moves = listOf(-300f, -400f, 200f, 500f)
        val totals = moves.runningReduce(Float::plus)
        val levels = totals.map { swipedBrightness(0.5f, it, height = 1000) }
        listOf(0.8f, 1f, 1f, 0.5f).zip(levels).forEach { (expected, level) ->
            assertEquals(expected, level, 0.001f)
        }
    }

    @Test
    fun keepsBrightnessInRange() {
        assertEquals(1f, swipedBrightness(0.9f, dragged = -500f, height = 1000))
        assertEquals(0.05f, swipedBrightness(0.1f, dragged = 500f, height = 1000), 0.001f)
    }

    @Test
    fun snapsMovedSelectionEdgesToWholeWords() {
        val selected = TextRange(10, 15)

        val before = TextRange(4, 9)
        val after = TextRange(20, 24)

        assertEquals(TextRange(4, 15), movedEdge(selected, start = true, before))
        assertEquals(TextRange(10, 24), movedEdge(selected, start = false, after))
        assertEquals(TextRange(14, 15), movedEdge(selected, start = true, after))
    }

    @Test
    fun findsTheWordsAtBothEndsOfAPage() {
        val page = "  rest of a sentence.  "

        assertEquals(TextRange(2, 6), edgeWord(page, first = true))
        assertEquals(TextRange(12, 21), edgeWord(page, first = false))
        assertNull(edgeWord("   ", first = true))
    }

    @Test
    fun turnsOnlyWhenDraggedPastThePageEdges() {
        assertEquals(-1, turnStep(90f, top = 100f, bottom = 900f))
        assertEquals(1, turnStep(910f, top = 100f, bottom = 900f))
        assertEquals(0, turnStep(100f, top = 100f, bottom = 900f))
        assertEquals(0, turnStep(500f, top = 100f, bottom = 900f))
    }

    private fun glyphText(): GlyphText {
        val letters = List(4) { Rect(10f * it, 0f, 10f * it + 8, 10f) }
        val below = List(2) { Rect(10f * it, 20f, 10f * it + 8, 30f) }
        val text = PageText(0, "ab cdef", listOf(0))
        return GlyphText(text, letters.take(2) + null + letters.drop(2) + below)
    }

    @Test
    fun glyphsFormOneAreaPerLine() {
        val lines = listOf(Rect(0f, 0f, 38f, 10f), Rect(0f, 20f, 18f, 30f))
        assertEquals(lines, glyphText().lines(0, 7))
        assertEquals(Rect(0f, 0f, 38f, 30f), glyphText().bounds(0, 7))
        assertEquals(emptyList<Rect>(), glyphText().lines(2, 3))
    }

    @Test
    fun glyphsFindWordsAndEdgesAtAPosition() {
        val text = glyphText()
        assertEquals(TextRange(0, 2), text.wordAt(Offset(12f, 5f)))
        assertEquals(TextRange(3, 7), text.wordAt(Offset(12f, 90f)))
        assertEquals(1, text.charAt(Offset(12f, 5f)))
        assertNull(text.charAt(Offset(12f, 90f)))
        assertEquals(Rect(18f, 0f, 18f, 10f), text.edge(1, start = false))
        assertNull(text.edge(2, start = true))
    }

    @Test
    fun pagesOfASpreadFitTheirSlot() {
        val slot = IntSize(100, 200)
        assertEquals(Rect(0f, 50f, 100f, 150f), fittedPage(10f, 10f, slot, spine = 0f))
        assertEquals(Rect(50f, 0f, 100f, 200f), fittedPage(5f, 20f, slot, spine = 1f))
        assertEquals(Rect(0f, 0f, 50f, 200f), fittedPage(5f, 20f, slot, spine = -1f))
    }

    @Test
    fun tapsFindThePageOfASpread() {
        val left = Offset(30f, 5f)
        val right = Offset(130f, 5f)
        assertEquals(4 to left, placeIn(4..5, left, 100, rightToLeft = false))
        assertEquals(5 to left, placeIn(4..5, right, 100, rightToLeft = false))
        assertEquals(4 to left, placeIn(4..5, right, 100, rightToLeft = true))
        assertEquals(4 to right, placeIn(4..4, right, 200, rightToLeft = true))
    }

    @Test
    fun savedWordsAreMarkedOncePerPageAndNotAcrossParagraphs() {
        val text = buildAnnotatedString {
            listOf("Old mo", "ss and fern.", "Moss, moss.").forEach {
                withStyle(ParagraphStyle()) { append(it) }
            }
        }
        val saved = listOf("moss", "fern").map { SavedWord(it, "en") }
        val learning = LearningWords(saved, "en")
        val marks = TextPage(section = 0, start = 0, text).wordMarks(learning)
        assertEquals(listOf(WordMark("fern", 13..16), WordMark("moss", 18..21)), marks)
    }
}
