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
import androidx.compose.ui.graphics.drawscope.clipRect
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
private const val BOX = "box"
private const val CELL = "cell"
private const val IMAGE = "image"
private const val INITIAL = "initial"
private const val CAPITALS = "capitals"
private const val SMALL_CAPITAL = 0.8f
private const val CAPITAL_LINES = 1.7f
private const val SMALLEST_TABLE = 0.7f
private const val TALLEST_ROW = 0.8f
private const val LETTER_WIDTH = 0.6f
private const val FIRST_WIDE_LETTER = '\u2E80'
private const val WIDEST_FLOAT = 0.5f
private const val NARROWEST_FLOW = 12
private const val OPAQUE = 0xFF shl 24
private const val PALE_BOX = 0.2f

private const val FIRST_RIGHT_TO_LEFT = '\u0590'
private val SMALL_LETTERS = Regex("\\p{Ll}+")

private val HeadingLines =
    LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None)

internal const val SPOKEN_ALPHA = 0.22f
internal const val NOTE = "note"
internal const val LINK = "link"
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

/** The fonts of the book if the reader chose them, or null while they load. */
@Composable
internal fun bookFonts(
    document: TextDocument,
    font: ReaderFont,
): Map<String, FontFamily>? {
    val app = shelfApp()
    val isWanted = font == ReaderFont.Book && document.fonts.isNotEmpty()
    val loaded by produceState<Map<String, FontFamily>?>(null, document, isWanted) {
        if (!isWanted) return@produceState
        value = withContext(Dispatchers.IO) { app.fonts.familiesOf(document) }
    }
    return if (isWanted) loaded else emptyMap()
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

private fun spanStyle(span: Span, fonts: Map<String, FontFamily>) = SpanStyle(
    fontWeight = FontWeight.Bold.takeIf { span.bold },
    fontStyle = FontStyle.Italic.takeIf { span.italic },
    fontFamily = fonts[span.font] ?: FontFamily.Monospace.takeIf { span.monospace },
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
    cell: Cell?,
    image: String?,
) {
    // Books often draw headings like text and rely on more space than a phone has.
    val drawn = maxOf(block.style.scale / em, HEADING_SCALE[block.heading] ?: 0f)
    val fit = cell?.let { minOf(1f, layout.width / layout.fontSize / it.needs) } ?: 1f
    val scale = drawn * fit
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
        val colors = colorsOf(block, layout)
        block.spans.forEach { span ->
            val (from, to) = start + span.start to start + span.end
            addStyle(spanStyle(span, layout.fonts).merge(colors.of(span)), from, to)
            if (span.smallCaps) addSmallCapitals(block.text, span, start)
        }
        colors.box?.let { addStringAnnotation(BOX, "$it", start, length) }
        block.links.forEach { link ->
            val (from, to) = start + link.start to start + link.end
            addStyle(SpanStyle(color = layout.noteColor), from, to)
            addStringAnnotation(LINK, link.target, from, to)
        }
        block.notes.forEach { note ->
            val (from, to) = start + note.start to start + note.end
            addStyle(SpanStyle(color = layout.noteColor), from, to)
            addStringAnnotation(NOTE, note.text, from, to)
        }
        annotateStart(block.style, start, em)
        if (block.text.isEmpty()) return@withStyle
        cell?.let { addStringAnnotation(CELL, layout.placed(it), start, start + 1) }
        image?.let { addStringAnnotation(IMAGE, it, start, start + 1) }
        initialOf(block)?.let { addStringAnnotation(INITIAL, it, start, start + 1) }
    }
}

private fun PageLayout.placed(cell: Cell): String {
    val column = cell.columnIn(width / fontSize)
    val (left, span) = (column.left * width).toInt() to (column.width * width).toInt()
    return "${cell.row};$left;$span"
}

private fun initialOf(block: Block): String? {
    val length = block.style.initial
    // Letters that join the next one, or start at the right, stay in their line.
    val isPlain = block.text.take(length + 1)
        .all { it < FIRST_RIGHT_TO_LEFT || !it.isLetterOrDigit() }
    if (length !in 1 until block.text.length || !isPlain) return null
    val scale = block.spans.firstOrNull { it.start == 0 }?.scale ?: 1f
    val lines = (scale / CAPITAL_LINES).roundToInt() + 1
    return "$length;${lines.coerceIn(2, 4)}"
}

/** The colors of a book, changed where they could not be read on the page. */
private class BlockColors(val ink: Int, val paper: Int, val box: Int?) {
    fun of(span: Span): SpanStyle {
        val below = box ?: paper
        val wash = span.background?.let { boxColor(it, span.color ?: ink, below) }
        val color = span.color?.let { readable(it or OPAQUE, wash ?: below) }
        return SpanStyle(
            color = color?.let(::Color) ?: Color.Unspecified,
            background = wash?.let(::Color) ?: Color.Unspecified,
        )
    }
}

private fun colorsOf(block: Block, layout: PageLayout): BlockColors {
    val (ink, paper) = layout.style.color.toArgb() to layout.paper.toArgb()
    val whole = block.spans.firstOrNull { it.start == 0 && it.end == block.text.length }
    val box = block.style.background?.let { boxColor(it, whole?.color ?: ink, paper) }
    return BlockColors(ink, paper, box)
}

private fun boxColor(color: Int, text: Int, paper: Int): Int {
    val isReadable = contrast(text or OPAQUE, color or OPAQUE) >= READABLE_CONTRAST
    return if (isReadable) color or OPAQUE else mix(paper, color or OPAQUE, PALE_BOX)
}

/** Most fonts have no small capitals, so these are small letters drawn as large ones. */
private fun AnnotatedString.Builder.addSmallCapitals(
    text: String,
    span: Span,
    offset: Int,
) {
    val small = SpanStyle(fontSize = SMALL_CAPITAL.em)
    SMALL_LETTERS.findAll(text.substring(span.start, span.end)).forEach {
        val from = offset + span.start + it.range.first
        addStyle(small, from, from + it.value.length)
        addStringAnnotation(CAPITALS, "", from, from + it.value.length)
    }
}

/** What to draw for a text, whose own letters stay as they are to select and search. */
internal fun AnnotatedString.drawn(): AnnotatedString {
    val ranges = getStringAnnotations(CAPITALS, 0, length).ifEmpty { return this }
    val letters = text.toCharArray()
    ranges.forEach { range ->
        for (index in range.start until range.end) {
            letters[index] = letters[index].uppercaseChar()
        }
    }
    return AnnotatedString(String(letters), spanStyles, paragraphStyles)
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

internal fun AnnotatedString.boxAt(start: Int) =
    getStringAnnotations(BOX, start, start + 1).firstOrNull()?.item?.toInt()

internal class CellPlace(val row: Int, val left: Int, val width: Int)

internal fun AnnotatedString.cellAt(start: Int) = annotation(CELL, start)?.let {
    val (row, left, width) = it.split(';').map(String::toInt)
    CellPlace(row, left, width)
}

internal class ImagePlace(
    val align: Align,
    val width: Int,
    val height: Int,
    val path: String,
)

internal fun AnnotatedString.imageAt(start: Int) = annotation(IMAGE, start)?.let {
    val (align, width, height, path) = it.split(';', limit = 4)
    ImagePlace(Align.valueOf(align), width.toInt(), height.toInt(), path)
}

internal class Initial(val length: Int, val lines: Int)

internal fun AnnotatedString.initialAt(start: Int) = annotation(INITIAL, start)?.let {
    val (length, lines) = it.split(';').map(String::toInt)
    Initial(length, lines)
}

internal fun AnnotatedString.isRuledAt(start: Int) = annotation(RULE, start) != null

/** The space above a paragraph, the larger of what the reader and the book ask for. */
internal fun AnnotatedString.gapAt(start: Int, gap: Int, fontSize: Float) =
    maxOf(gap, ((annotation(GAP, start)?.toFloat() ?: 0f) * fontSize).roundToInt())

internal fun paragraphEnd(ends: Collection<Int>, start: Int, end: Int): Int {
    ends.filter { it in start + 1..end }.maxOrNull()?.let { return it }
    val longest = start + (end - start) * LONGEST_PARAGRAPH
    return ends.filter { it in end..longest }.minOrNull() ?: end
}

private fun textPages(
    section: Int,
    blocks: List<Pair<Block, String?>>,
    offset: Int,
    layout: PageLayout,
    em: Float,
) = buildList {
    val columns = layout.rowsInColumns(blocks.map { it.first })
    val text = buildAnnotatedString {
        blocks.forEach { (block, image) ->
            val shown = block.style.cell?.takeIf { it.row in columns }
            appendBlock(block, layout, em, shown, image)
        }
    }
    val ends = rowsOf(text).map { it.last().last + 1 }

    var start = 0
    while (start < text.length) {
        val limit = ends.firstOrNull { it >= start + layout.capacity() } ?: text.length
        var end = start + layout.fitting(pageText(text, start, limit))
        if (layout.scroll) end = paragraphEnd(ends, start, end)
        val page = pageText(text, start, end)
        if (page.isNotBlank()) {
            val continued = text.paragraphStyles.none { it.start == start }
            add(TextPage(section, offset + start, page, continued = continued))
        }
        start = end
    }
}

/** The table rows that have room for their columns; the cells of others are stacked. */
private fun PageLayout.rowsInColumns(blocks: List<Block>): Set<Int> {
    val ems = width / fontSize
    fun linesOf(block: Block, cell: Cell): Int {
        val wide = block.text.count { it >= FIRST_WIDE_LETTER }
        val length = wide + (block.text.length - wide) * LETTER_WIDTH
        return ceil(length / (cell.columnIn(ems).width * ems)).toInt() + 1
    }
    return blocks.filter { it.style.cell != null }.groupBy { it.style.cell!!.row }
        .filterValues { row ->
            val columns = row.groupBy { it.style.cell!! }
            columns.keys.all { it.needs * SMALLEST_TABLE <= ems } &&
                columns.maxOf { (cell, content) -> content.sumOf { linesOf(it, cell) } } *
                lineHeight <= height * TALLEST_ROW
        }.keys
}

/** An image that text flows around, as its place in the text notes it. */
private fun PageLayout.floating(document: TextDocument, block: Block): String? {
    val path = block.image ?: return null
    val align = block.style.floats ?: return null
    if (width < NARROWEST_FLOW * fontSize) return null
    val size = document.image(path)?.let(::imageSize) ?: return null
    val ems = width / fontSize
    val wanted = lengthOf(block.style.width, 1f, ems / 100)?.times(fontSize)
    if (wanted != null && wanted > width * WIDEST_FLOAT) return null
    val shown = wanted ?: minOf(size.width / 16f * fontSize, width * WIDEST_FLOAT)
    val tall = shown * size.height / size.width
    if (tall > height * WIDEST_FLOAT || shown < 1 || tall < 1) return null
    return "$align;${shown.toInt()};${tall.toInt()};$path"
}

internal fun sectionPages(
    document: TextDocument,
    section: Int,
    layout: PageLayout,
): List<TextPage> {
    val blocks = document.sections.getOrNull(section) ?: return emptyList()
    val starts = blockStarts(blocks)
    val pages = mutableListOf<TextPage>()
    val run = mutableListOf<Pair<Block, String?>>()
    var first = 0
    var beside: String? = null
    fun flush() {
        if (run.isNotEmpty()) {
            pages += textPages(section, run.toList(), first, layout, document.textScale)
        }
        run.clear()
    }
    blocks.forEachIndexed { index, block ->
        val flows = blocks.getOrNull(index + 1)?.let {
            it.image == null && it.style.cell == null && !it.style.opensPage
        }
        val floating = if (flows == true) layout.floating(document, block) else null
        if (floating != null) {
            beside = floating
            return@forEachIndexed
        }
        if (block.image != null || block.style.opensPage) flush()
        if (block.image != null) {
            pages += TextPage(section, starts[index], image = block.image)
            return@forEachIndexed
        }
        if (run.isEmpty()) first = starts[index]
        run += block to beside
        beside = null
    }
    flush()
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

/** Boxes of paragraphs that follow each other join, as they mostly are one in a book. */
internal fun DrawScope.boxes(text: AnnotatedString, page: StackedText) {
    val reach = 6.dp.toPx()
    var last: Pair<Int, Float>? = null
    for (part in page.parts) {
        val box = text.boxAt(part.start)
        val top = last?.takeIf { it.first == box }?.second ?: part.top
        last = box?.let { it to part.bottom }
        if (box == null) continue
        val area = Size(part.area.width + 2 * reach, part.bottom - top)
        drawRect(Color(box), Offset(part.left - reach, top), area)
    }
}

internal fun DrawScope.rule(y: Float, color: Color) {
    val (left, right) = size.width / 3 to size.width * 2 / 3
    drawLine(color.copy(alpha = 0.4f), Offset(left, y), Offset(right, y), 1.dp.toPx())
}

/** A part beside a float has laid out more lines than belong to it. */
internal fun DrawScope.letters(part: TextPart) {
    if (part.lines == part.layout.lineCount) return drawText(part.layout)
    clipRect(-size.width, 0f, 2 * size.width, part.layout.getLineBottom(part.lines - 1)) {
        drawText(part.layout)
    }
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
        translate(part.left.toFloat(), part.top) {
            eachLine(part.layout, first..last, draw)
        }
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
