// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.ParagraphStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextIndent
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp
import dev.tn3w.shelf.data.Align
import kotlin.math.ceil
import kotlin.math.roundToInt

private const val CAPITAL_HEIGHT = 0.7f
private const val FLOAT_GAP = 0.6f
private const val COLUMN_GAP = 0.8f
private const val CAPITAL_GAP = 0.15f
private const val NARROW = 13
private const val ROW_GAP = 0.35f
private const val SHORTEST_LETTER = 0.2f

internal class PageLayout(
    val measurer: TextMeasurer,
    val style: TextStyle,
    val paper: Color,
    val noteColor: Color,
    val width: Int,
    val height: Int,
    val gap: Int,
    val fontSize: Float,
    val scroll: Boolean,
    val fonts: Map<String, FontFamily> = emptyMap(),
) {
    val lineHeight = style.lineHeight.value * fontSize
}

/** Some text at its place on a page, of whose [layout] only the first [lines] belong. */
internal class TextPart(
    val start: Int,
    val end: Int,
    val left: Int,
    val top: Float,
    val layout: TextLayoutResult,
    val lines: Int = layout.lineCount,
    val rule: Int = 0,
) {
    val bottom = when (lines) {
        layout.lineCount -> top + layout.size.height
        else -> top + layout.getLineBottom(lines - 1)
    }
    val area = Rect(left.toFloat(), top, left + layout.size.width.toFloat(), bottom)

    fun local(position: Offset) = position - Offset(left.toFloat(), top)
}

internal class PlacedImage(val path: String, val area: IntRect)

/** Text goes beside this area until it ends. */
private class Beside(val align: Align, val width: Int, val bottom: Float)

private class Arranged(
    val parts: List<TextPart> = emptyList(),
    val images: List<PlacedImage> = emptyList(),
    val textBottom: Float = 0f,
    val beside: Beside? = null,
) {
    val height = ceil(maxOf(textBottom, beside?.bottom ?: 0f)).toInt()
}

internal fun PageLayout.arrange(text: AnnotatedString): StackedText {
    val page = rowsOf(text).fold(Arranged()) { page, row -> place(text, row, page) }
    return StackedText(page.parts, page.images, page.height)
}

/** Paragraphs one by one, but the cells of a table row together. */
internal fun rowsOf(text: AnnotatedString): List<List<IntRange>> {
    val rows = mutableListOf<MutableList<IntRange>>()
    var last: Int? = null
    for (range in paragraphRanges(text)) {
        val row = text.cellAt(range.first)?.row
        if (row == null || row != last) rows += mutableListOf<IntRange>()
        rows.last() += range
        last = row
    }
    return rows
}

private fun PageLayout.measure(text: AnnotatedString, width: Int): TextLayoutResult {
    // Few words on a line would stand far apart if they had to fill it.
    val isNarrow = width < NARROW * fontSize && style.textAlign == TextAlign.Justify
    val look = if (isNarrow) style.copy(textAlign = TextAlign.Start) else style
    val constraints = Constraints.fixedWidth(maxOf(1, width))
    return measurer.measure(text.drawn(), look, constraints = constraints)
}

private fun PageLayout.place(
    text: AnnotatedString,
    row: List<IntRange>,
    page: Arranged,
): Arranged {
    val start = row.first().first
    val above = if (start == 0) 0 else text.gapAt(start, gap, fontSize)
    if (text.cellAt(start) != null) return placeCells(text, row, page, above)
    val end = row.first().last + 1
    val top = page.textBottom + above
    val rule = if (text.isRuledAt(start)) above else 0
    val image = text.imageAt(start)
    val initial = text.initialAt(start)
    if (image == null && initial == null) {
        val parts = flow(text, start, end, top, page.beside, rule)
        return Arranged(page.parts + parts, page.images, parts.last().bottom, page.beside)
    }
    val free = maxOf(top, page.beside?.bottom ?: 0f)
    if (image == null) return placeInitial(text, start, end, page, free, initial!!)
    val space = (FLOAT_GAP * fontSize).toInt()
    val left = if (image.align == Align.Left) 0 else width - image.width
    val y = free.roundToInt()
    val area = IntRect(left, y, left + image.width, y + image.height)
    val beside = Beside(image.align, image.width + space, area.bottom + space / 2f)
    val parts = flow(text, start, end, free, beside, rule)
    val images = page.images + PlacedImage(image.path, area)
    return Arranged(page.parts + parts, images, parts.last().bottom, beside)
}

/** Lays text out beside an area first and in the whole width below it. */
private fun PageLayout.flow(
    text: AnnotatedString,
    start: Int,
    end: Int,
    top: Float,
    beside: Beside?,
    rule: Int = 0,
): List<TextPart> {
    val content = pageText(text, start, end)
    if (beside == null || beside.bottom <= top) {
        return listOf(TextPart(start, end, 0, top, measure(content, width), rule = rule))
    }
    val narrow = measure(content, width - beside.width)
    val left = if (beside.align == Align.Left) beside.width else 0
    val lines = (0 until narrow.lineCount)
        .count { top + narrow.getLineTop(it) < beside.bottom }
    if (lines == narrow.lineCount) {
        return listOf(TextPart(start, end, left, top, narrow, rule = rule))
    }
    val cut = start + narrow.getLineEnd(lines - 1)
    val first = TextPart(start, cut, left, top, narrow, lines, rule)
    return listOf(first) + flow(text, cut, end, first.bottom, beside = null)
}

/** Draws the first letters as high as some lines, with their foot on the last of them. */
private fun PageLayout.placeInitial(
    text: AnnotatedString,
    start: Int,
    end: Int,
    page: Arranged,
    top: Float,
    initial: Initial,
): Arranged {
    val lines = initial.lines
    val size = ((lines - 1) * lineHeight / CAPITAL_HEIGHT + fontSize) / fontSize
    val body = start + initial.length
    val letters = text.subSequence(start, body).drawn()
    val look = style.copy(
        fontSize = style.fontSize * size,
        lineHeight = TextUnit.Unspecified,
        textAlign = TextAlign.Left,
    )
    val spans = letters.spanStyles.map {
        it.copy(item = it.item.copy(fontSize = TextUnit.Unspecified))
    }
    val capital = measurer.measure(AnnotatedString(letters.text, spans), look)
    val space = (fontSize * CAPITAL_GAP).toInt()
    val beside = Beside(
        Align.Left, capital.size.width + space, top + lines * lineHeight - 1,
    )
    val parts = flow(text, body, end, top, beside)
    val first = parts.first().layout
    val last = minOf(lines, first.lineCount) - 1
    val foot = top + first.getLineBaseline(last) + (lines - 1 - last) * lineHeight
    val placed = TextPart(start, body, 0, foot - capital.firstBaseline, capital)
    return Arranged(
        page.parts + placed + parts, page.images, parts.last().bottom, beside,
    )
}

private fun PageLayout.placeCells(
    text: AnnotatedString,
    row: List<IntRange>,
    page: Arranged,
    above: Int,
): Arranged {
    val space = if (row.first().first ==
        0
    ) {
        0f
    } else {
        maxOf(above.toFloat(), ROW_GAP * fontSize)
    }
    val top = maxOf(page.textBottom + space, page.beside?.bottom ?: 0f)
    val columns = row.groupBy { text.cellAt(it.first)?.left ?: 0 }
    val parts = columns.flatMap { (left, ranges) ->
        val cellWidth = text.cellAt(ranges.first().first)?.width ?: width
        ranges.runningFold(null as TextPart?) { last, range ->
            val between = if (last == null) 0 else text.gapAt(range.first, gap, fontSize)
            val y = (last?.bottom ?: top) + between
            val cell = text.subSequence(range.first, range.last + 1)
            val layout = measure(cell, cellWidth - (COLUMN_GAP * fontSize).toInt())
            TextPart(range.first, range.last + 1, left, y, layout)
        }.filterNotNull()
    }
    return Arranged(page.parts + parts, page.images, parts.maxOf { it.bottom })
}

/** Where a page may end inside its last paragraph, the last place first. */
private fun Arranged.breaks(row: List<IntRange>, limit: Int): Sequence<Int> {
    val lines = parts.asReversed().asSequence().filter { it.start >= row.first().first }
        .flatMap { part -> (part.lines - 1 downTo 0).asSequence().map { part to it } }
    return lines
        .filter { (part, line) -> part.top + part.layout.getLineBottom(line) <= limit }
        .map { (part, line) ->
            val end = part.layout.getLineEnd(line)
            val word = part.layout.getWordBoundary(end)
            part.start + pageEnd(part.layout.getLineStart(line), end, word)
        }
}

/** How much of a [text] that starts a page fits on it. */
internal fun PageLayout.fitting(text: AnnotatedString): Int {
    var page = Arranged()
    for (row in rowsOf(text)) {
        val start = row.first().first
        val next = place(text, row, page)
        if (next.height <= height) {
            page = next
            continue
        }
        if (text.cellAt(start) != null) {
            return if (page.parts.isEmpty()) row.last().last + 1 else start
        }
        val initial = text.initialAt(start)?.length ?: 0
        val cut = next.breaks(row, height)
            .filter { it > start + initial }
            .firstOrNull {
                val shorter = text.subSequence(0, it)
                place(shorter, listOf(start until it), page).height <= height
            }
        if (cut != null) return cut
        return if (page.parts.isEmpty()) firstLine(next, row, initial) else start
    }
    return text.length
}

private fun firstLine(page: Arranged, row: List<IntRange>, initial: Int) =
    page.breaks(row, Int.MAX_VALUE).last { it > row.first().first + initial }

/** More characters than fit on a page, so that not a whole section is laid out for it. */
internal fun PageLayout.capacity() =
    (width / fontSize / SHORTEST_LETTER * (height / fontSize + 1)).toInt()

internal fun pageText(text: AnnotatedString, start: Int, end: Int): AnnotatedString {
    val page = text.subSequence(start, end)
    if (text.paragraphStyles.any { it.start == start }) return page
    return page.mapAnnotations {
        val style = it.item as? ParagraphStyle
        if (style == null || it.start > 0) return@mapAnnotations it
        val indent = style.textIndent?.restLine?.takeIf { it.value > 0 }
            ?.let { TextIndent(it, it) }
        AnnotatedString.Range(style.copy(textIndent = indent), it.start, it.end)
    }
}

internal fun pageEnd(lineStart: Int, lineEnd: Int, word: TextRange) =
    if (word.min > lineStart && word.max > lineEnd) word.min else lineEnd
