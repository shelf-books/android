// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.ui

import android.Manifest.permission.POST_NOTIFICATIONS
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.icu.text.MeasureFormat
import android.icu.util.Measure
import android.icu.util.MeasureUnit
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.view.Window
import android.view.WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.CreateDocument
import androidx.activity.result.contract.ActivityResultContracts.OpenDocument
import androidx.annotation.StringRes
import androidx.compose.animation.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.ScrollScope
import androidx.compose.foundation.gestures.ScrollableDefaults
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.foundation.gestures.TargetedFlingBehavior
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.pager.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Toc
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.*
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.*
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.intl.LocaleList
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import coil3.compose.AsyncImage
import coil3.compose.LocalPlatformContext
import coil3.request.ImageRequest
import dev.tn3w.shelf.Navigator
import dev.tn3w.shelf.R
import dev.tn3w.shelf.ShelfApp
import dev.tn3w.shelf.Source
import dev.tn3w.shelf.data.*
import dev.tn3w.shelf.sourceOf
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt
import android.provider.Settings.System as SystemSettings

internal val PARAGRAPH_INDENT = 1.5.em
private val HEADING_SCALE = mapOf(
    1 to 1.6f, 2 to 1.4f, 3 to 1.25f, 4 to 1.1f, 5 to 1f, 6 to 1f,
)
private const val HEADING_LEADING = 1.3f
private const val MAX_MARGIN = 5f
private const val MAX_GAP = 3f
private const val RULE_GAP = 1.5f
private const val MARKER = "marker"
private const val GAP = "gap"
private const val RULE = "rule"

private val HeadingLines =
    LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None)

internal const val SPOKEN_ALPHA = 0.22f
internal const val NOTE = "note"
internal val SEARCH_MATCH = Color(0x669575CD)

internal data class TextPage(
    val section: Int,
    val start: Int,
    val text: AnnotatedString = AnnotatedString(""),
    val image: String? = null,
    val continued: Boolean = false,
)

@Composable
fun readerFontFamily(font: ReaderFont): FontFamily {
    val app = shelfApp()
    val installed by app.models.installed.collectAsStateWithLifecycle()
    val own by app.fonts.own.collectAsStateWithLifecycle()
    return remember(font, installed, own) { app.fonts.familyOf(font) }
}

fun readerStyle(
    settings: Settings,
    color: Color,
    family: FontFamily,
    language: String = "",
) = TextStyle(
    fontFamily = family,
    fontSize = (19 * settings.fontScale).sp,
    lineHeight = settings.lineSpacing.em,
    lineHeightStyle = LineHeightStyle(
        LineHeightStyle.Alignment.Proportional,
        LineHeightStyle.Trim.None,
    ),
    textAlign = if (settings.justify) TextAlign.Justify else TextAlign.Start,
    textDirection = TextDirection.Content,
    color = color,
    lineBreak = LineBreak.Paragraph,
    hyphens = if (settings.hyphenate) Hyphens.Auto else Hyphens.None,
    localeList = language.ifEmpty { null }?.let(::LocaleList),
)

@Composable
internal fun paragraphGap(style: TextStyle, settings: Settings) =
    with(LocalDensity.current) { (style.fontSize * settings.paragraphSpacing).toDp() }

private const val LONGEST_PARAGRAPH = 50
private val PAGINATION = Dispatchers.Default.limitedParallelism(4)

private fun paragraphStyle(block: Block, layout: PageLayout, scale: Float, em: Float) =
    ParagraphStyle(
        textAlign = when (block.align) {
            Align.Left -> TextAlign.Left
            Align.Center -> TextAlign.Center
            Align.Right -> TextAlign.Right
            null -> TextAlign.Unspecified
        },
        textIndent = if (block.align == null) indentOf(block.style, em) else null,
        lineHeight = when {
            block.heading > 0 -> layout.style.lineHeight * scale * HEADING_LEADING
            scale == 1f -> TextUnit.Unspecified
            else -> layout.style.lineHeight * scale
        },
        lineHeightStyle = HeadingLines.takeIf { block.heading > 0 || scale > 1 },
    )

private fun indentOf(style: BlockStyle, em: Float): TextIndent {
    val margin = (style.margin / em).coerceIn(0f, MAX_MARGIN)
    val first = style.indent?.div(em) ?: PARAGRAPH_INDENT.value
    return TextIndent((margin + first).coerceIn(0f, 2 * MAX_MARGIN).em, margin.em)
}

private fun spanStyle(span: Span) = SpanStyle(
    fontWeight = FontWeight.Bold.takeIf { span.bold },
    fontStyle = FontStyle.Italic.takeIf { span.italic },
    fontFamily = FontFamily.Monospace.takeIf { span.monospace },
    fontFeatureSettings = "smcp".takeIf { span.smallCaps },
    fontSize = if (span.scale == 1f) TextUnit.Unspecified else span.scale.em,
    baselineShift = when {
        span.raised > 0 -> BaselineShift.Superscript
        span.raised < 0 -> BaselineShift.Subscript
        else -> null
    },
    textDecoration = listOfNotNull(
        TextDecoration.Underline.takeIf { span.underline },
        TextDecoration.LineThrough.takeIf { span.strike },
    ).ifEmpty { null }?.let(TextDecoration::combine),
)

/** An [em] is the scale of the running text, which shows in the size the reader chose. */
private fun AnnotatedString.Builder.appendBlock(
    block: Block,
    layout: PageLayout,
    em: Float,
) {
    // Books often draw headings like text and rely on more space than a phone has.
    val scale = maxOf(block.style.scale / em, HEADING_SCALE[block.heading] ?: 0f)
    val size = SpanStyle(
        fontSize = (layout.style.fontSize.value * scale).sp,
        fontWeight = FontWeight.Bold.takeIf { block.heading > 0 },
    )
    withStyle(paragraphStyle(block, layout, scale, em)) {
        val start = length
        if (scale == 1f && block.heading == 0) {
            append(block.text)
        } else {
            withStyle(size) { append(block.text) }
        }
        block.spans.forEach {
            addStyle(spanStyle(it), start + it.start, start + it.end)
        }
        block.notes.forEach { note ->
            val (from, to) = start + note.start to start + note.end
            addStyle(SpanStyle(color = layout.noteColor), from, to)
            addStringAnnotation(NOTE, note.text, from, to)
        }
        annotateStart(block.style, start, em)
    }
}

/** Kept on the first character, so that a paragraph continued on a page has none. */
private fun AnnotatedString.Builder.annotateStart(
    style: BlockStyle,
    start: Int,
    em: Float,
) {
    if (length == start) return
    val gap = maxOf(style.gap / em, if (style.ruled) RULE_GAP else 0f)
    if (gap > 0) addStringAnnotation(GAP, "${minOf(gap, MAX_GAP)}", start, start + 1)
    if (style.ruled) addStringAnnotation(RULE, "", start, start + 1)
    if (style.marker.isEmpty()) return
    addStringAnnotation(MARKER, style.marker, start, start + 1)
}

private fun AnnotatedString.annotation(name: String, start: Int) =
    getStringAnnotations(name, start, start + 1).firstOrNull { it.start == start }?.item

internal fun AnnotatedString.markerAt(start: Int) = annotation(MARKER, start)

internal fun AnnotatedString.isRuledAt(start: Int) = annotation(RULE, start) != null

/** The space above a paragraph, the larger of what the reader and the book ask for. */
internal fun AnnotatedString.gapAt(start: Int, gap: Int, fontSize: Float) =
    maxOf(gap, ((annotation(GAP, start)?.toFloat() ?: 0f) * fontSize).roundToInt())

internal class PageLayout(
    val measurer: TextMeasurer,
    val style: TextStyle,
    val noteColor: Color,
    val width: Int,
    val height: Int,
    val gap: Int,
    val fontSize: Float,
    val scroll: Boolean,
)

internal fun paragraphEnd(ends: Collection<Int>, start: Int, end: Int): Int {
    ends.filter { it in start + 1..end }.maxOrNull()?.let { return it }
    val longest = start + (end - start) * LONGEST_PARAGRAPH
    return ends.filter { it in end..longest }.minOrNull() ?: end
}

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

private class SectionText(val text: AnnotatedString, val layout: PageLayout) {
    val measured = measure(text)
    val paragraphs = text.paragraphStyles.associate { it.start to it.end }
    private val gaps = paragraphs.mapValues { (start) ->
        text.gapAt(start, layout.gap, layout.fontSize)
    }

    private fun measure(text: AnnotatedString) = layout.measurer.measure(
        text, layout.style, constraints = Constraints(maxWidth = layout.width),
    )

    fun lastLine(first: Int): Int {
        val top = measured.getLineTop(first)
        var space = 0
        for (next in first + 1 until measured.lineCount) {
            space += gaps[measured.getLineStart(next)] ?: 0
            val height = measured.getLineBottom(next) - top + space
            if (height > layout.height) return next - 1
        }
        return measured.lineCount - 1
    }

    fun endOf(start: Int, line: Int): Int {
        val end = measured.getLineEnd(line)
        val lineStart = maxOf(start, measured.getLineStart(line))
        return pageEnd(lineStart, end, measured.getWordBoundary(end))
    }

    fun fits(start: Int, page: AnnotatedString): Boolean {
        val height = paragraphRanges(page).sumOf { range ->
            val from = start + range.first
            val end = start + range.last + 1
            val gap = if (range.first == 0) 0 else gaps[from] ?: 0
            if (paragraphs[from] == end) return@sumOf gap + wholeHeight(from, end)
            gap + measure(page.subSequence(range.first, range.last + 1)).size.height
        }
        return height <= layout.height
    }

    private fun wholeHeight(start: Int, end: Int): Int {
        val top = measured.getLineTop(measured.getLineForOffset(start))
        val bottom = measured.getLineBottom(measured.getLineForOffset(end - 1))
        return ceil(bottom - top).toInt()
    }
}

private fun textPages(
    section: Int,
    blocks: List<Block>,
    offset: Int,
    layout: PageLayout,
    em: Float,
) = buildList {
    val text = buildAnnotatedString {
        blocks.forEach { appendBlock(it, layout, em) }
    }
    val content = SectionText(text, layout)

    var start = 0
    while (start < text.length) {
        val line = content.measured.getLineForOffset(start)
        val choices = (content.lastLine(line) downTo line).asSequence()
            .map { pageText(text, start, content.endOf(start, it)) }
        val fitting = choices.firstOrNull { content.fits(start, it) } ?: choices.last()
        val page = if (layout.scroll) {
            val ends = content.paragraphs.values
            pageText(text, start, paragraphEnd(ends, start, start + fitting.length))
        } else {
            fitting
        }
        if (page.isNotBlank()) {
            val continued = start !in content.paragraphs
            add(TextPage(section, offset + start, page, continued = continued))
        }
        start += page.length
    }
}

internal fun sectionPages(
    document: TextDocument,
    section: Int,
    layout: PageLayout,
): List<TextPage> {
    val blocks = document.sections.getOrNull(section) ?: return emptyList()
    val starts = blockStarts(blocks)
    val pages = mutableListOf<TextPage>()
    var run = 0
    fun flush(end: Int) {
        if (end > run) {
            val shown = blocks.subList(run, end)
            pages += textPages(section, shown, starts[run], layout, document.textScale)
        }
        run = end
    }
    blocks.forEachIndexed { index, block ->
        if (block.image != null || block.style.opensPage) flush(index)
        if (block.image == null) return@forEachIndexed
        pages += TextPage(section, starts[index], image = block.image)
        run = index + 1
    }
    flush(blocks.size)
    return pages
}

internal suspend fun paginate(
    document: TextDocument,
    layout: PageLayout,
    known: Pair<Int, List<TextPage>>,
) = withContext(PAGINATION) {
    document.sections.indices
        .map { section ->
            if (section == known.first) return@map CompletableDeferred(known.second)
            async { sectionPages(document, section, layout) }
        }
        .awaitAll()
        .flatten()
}

internal class Pagination(val pages: List<TextPage>, val complete: Boolean)

internal fun List<TextPage>.indexAt(section: Int, offset: Int) =
    indexOfLast { it.section < section || (it.section == section && it.start <= offset) }
        .coerceAtLeast(0)

internal fun TextPage.marked(
    highlights: List<Highlight>,
    query: String,
    selected: IntRange?,
    selectionColor: Color,
): AnnotatedString {
    val matches = matchRanges(text.text, query)
    val marks = highlights.mapNotNull { highlight ->
        highlight.rangeOn(section, start, text.length)?.let { highlight to it }
    }
    if (matches.isEmpty() && marks.isEmpty() && selected == null) return text
    return buildAnnotatedString {
        append(text)
        marks.forEach { (highlight, range) ->
            val underline = TextDecoration.Underline.takeIf {
                highlight.note.isNotBlank()
            }
            val style =
                SpanStyle(background = highlight.color.wash, textDecoration = underline)
            addStyle(style, range.first, range.last + 1)
        }
        matches.forEach {
            addStyle(SpanStyle(background = SEARCH_MATCH), it.first, it.last + 1)
        }
        selected?.let {
            addStyle(SpanStyle(background = selectionColor), it.first, it.last + 1)
        }
    }
}

// Paragraphs follow each other without a break: words must not join across them.
internal fun TextPage.wordMarks(learning: LearningWords) = paragraphRanges(text)
    .flatMap { paragraph ->
        learning.marksIn(text.text.substring(paragraph)).map { (word, range) ->
            WordMark(word, paragraph.first + range.first..paragraph.first + range.last)
        }
    }
    .distinctBy { it.word }

internal fun TextPage.spokenRange(section: Int, offset: Int, length: Int): IntRange? {
    if (section != this.section) return null
    val from = offset - start
    val end = minOf(from + length, text.length)
    return if (from in 0 until end) from until end else null
}

internal fun DrawScope.spokenMarks(text: StackedText, range: IntRange, color: Color) {
    val reach = 4.dp.toPx()
    val corner = CornerRadius(6.dp.toPx())
    eachLine(text, range) { layout, line, left, right ->
        val top = layout.getLineTop(line)
        val size = Size(right - left + 2 * reach, layout.getLineBottom(line) - top)
        drawRoundRect(color, Offset(left - reach, top), size, corner)
    }
}

internal fun DrawScope.wordMark(text: StackedText, range: IntRange, color: Color) {
    val dots = PathEffect.dashPathEffect(floatArrayOf(2.dp.toPx(), 2.dp.toPx()))
    eachLine(text, range) { layout, line, left, right ->
        val y = layout.getLineBaseline(line) + 4.dp.toPx()
        val thickness = 1.5.dp.toPx()
        drawLine(color, Offset(left, y), Offset(right, y), thickness, pathEffect = dots)
    }
}

internal fun DrawScope.rule(y: Float, color: Color) {
    val (left, right) = size.width / 3 to size.width * 2 / 3
    drawLine(color.copy(alpha = 0.4f), Offset(left, y), Offset(right, y), 1.dp.toPx())
}

/** Drawn beside the text and not part of it, so that it moves no place in the book. */
internal fun DrawScope.marker(marker: TextLayoutResult, text: TextLayoutResult) {
    val first = text.getBoundingBox(0)
    val space = 6.dp.toPx()
    val rightToLeft = text.getParagraphDirection(0) == ResolvedTextDirection.Rtl
    val width = marker.getLineRight(0) - marker.getLineLeft(0)
    val x = if (rightToLeft) first.right + space else first.left - space - width
    val y = text.firstBaseline - marker.firstBaseline
    drawText(marker, topLeft = Offset(x - marker.getLineLeft(0), y))
}

private fun DrawScope.eachLine(
    text: StackedText,
    range: IntRange,
    draw: DrawScope.(TextLayoutResult, line: Int, left: Float, right: Float) -> Unit,
) {
    text.parts.filter { it.start <= range.last && it.end > range.first }.forEach { part ->
        val first = maxOf(range.first, part.start) - part.start
        val last = minOf(range.last, part.end - 1) - part.start
        translate(top = part.top) { eachLine(part.layout, first..last, draw) }
    }
}

private fun DrawScope.eachLine(
    layout: TextLayoutResult,
    range: IntRange,
    draw: DrawScope.(TextLayoutResult, line: Int, left: Float, right: Float) -> Unit,
) {
    val first = layout.getLineForOffset(range.first)
    val last = layout.getLineForOffset(range.last)
    for (line in first..last) {
        val start = if (line == first) range.first else layout.getLineStart(line)
        val end = if (line == last) range.last else layout.getLineEnd(line, true) - 1
        if (end < start) continue
        val edges = listOf(layout.getBoundingBox(start), layout.getBoundingBox(end))
        draw(layout, line, edges.minOf { it.left }, edges.maxOf { it.right })
    }
}

internal fun TextPage.part(chosen: TextSelection?) = chosen
    ?.takeIf { it.section == section }
    ?.let { clippedRange(it.range.min, it.range.max, start, text.length) }

internal fun TextPage.plain(): PageText {
    val paragraphs = text.paragraphStyles.map { it.start }
    return PageText(start, text.text, paragraphs.filter { it > 0 || !continued })
}

internal fun pageText(pages: List<TextPage>, shown: IntRange) = shown
    .mapNotNull { pages.getOrNull(it)?.plain() }
    .joinToString("\n") { page ->
        selectedText(listOf(page), page.start, page.start + page.text.length)
    }

internal class PageMarks(
    val placed: List<Pair<Bookmark, Int>>,
    val create: (Int) -> Bookmark,
) {
    fun on(pages: IntRange) = placed.filter { it.second in pages }.map { it.first }
}

internal fun textMarks(
    bookmarks: List<Bookmark>,
    pages: List<TextPage>,
    document: TextDocument,
) = PageMarks(
    bookmarks.map {
        val place = it.placedIn(document)
        it to pages.indexAt(place.section, place.offset)
    },
) { index ->
    val page = pages[index]
    val number = if (document.paged) page.section else index
    Bookmark(page.section, page.start, number, pageExcerpt(page.text))
}

internal fun placeIn(
    spread: IntRange,
    point: Offset,
    pageWidth: Int,
    rightToLeft: Boolean,
): Pair<Int, Offset> {
    if (spread.first == spread.last) return spread.first to point
    val onRight = point.x >= pageWidth
    val index = if (onRight != rightToLeft) spread.last else spread.first
    return index to if (onRight) point - Offset(pageWidth.toFloat(), 0f) else point
}

internal fun charactersBefore(sections: List<List<Block>>) =
    sections.runningFold(0) { total, blocks ->
        val last = blockStarts(blocks).lastOrNull() ?: 0
        total + last + blocks.lastOrNull()?.text.orEmpty().length
    }

internal fun shareRead(before: List<Int>, next: TextPage?): Float {
    if (next == null) return 1f
    val read = before[next.section] + next.start
    return (read.toFloat() / maxOf(1, before.last())).coerceIn(0f, 1f)
}

internal fun pageExcerpt(text: AnnotatedString): String {
    val body = text.paragraphStyles
        .filter {
            it.item.lineHeightStyle == null && it.item.textAlign != TextAlign.Center
        }
        .map { text.substring(it.start, it.end) }
    val parts = body.ifEmpty { paragraphRanges(text).map(text::substring) }
    return excerptOf(parts.joinToString(" "))
}

internal fun paragraphRanges(text: AnnotatedString): List<IntRange> {
    val starts = (listOf(0) + text.paragraphStyles.map { it.start }).distinct().sorted()
    return starts.zip(starts.drop(1) + text.length) { start, end -> start until end }
        .filterNot { it.isEmpty() }
}
