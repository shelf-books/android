// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.ui

import android.content.Context
import android.content.Intent
import androidx.annotation.StringRes
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.automirrored.rounded.Notes
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import dev.tn3w.shelf.R
import dev.tn3w.shelf.data.*
import kotlin.math.roundToInt

private const val WASH_ALPHA = 0.4f
private val BAR_GAP = 20.dp
private val BAR_EDGE = 12.dp
val HANDLE_TOUCH = 40.dp
private val HANDLE_DOT = 16.dp
private val OFF_SCREEN = Rect(Offset(-10_000f, -10_000f), Size.Zero)

private val HighlightColor.swatch
    get() = when (this) {
        HighlightColor.Yellow -> Color(0xFFFFD54F)
        HighlightColor.Green -> Color(0xFF81C784)
        HighlightColor.Blue -> Color(0xFF64B5F6)
        HighlightColor.Pink -> Color(0xFFF48FB1)
    }

val HighlightColor.wash
    get() = swatch.copy(alpha = WASH_ALPHA)

@get:StringRes
private val HighlightColor.label
    get() = when (this) {
        HighlightColor.Yellow -> R.string.color_yellow
        HighlightColor.Green -> R.string.color_green
        HighlightColor.Blue -> R.string.color_blue
        HighlightColor.Pink -> R.string.color_pink
    }

data class TextSelection(
    val section: Int,
    val range: TextRange,
    val settled: Boolean = false,
)

data class Editing(val created: Long, val writing: Boolean = false)

enum class NotesAction(@StringRes val label: Int, val icon: ImageVector) {
    Share(R.string.share_markdown, Icons.Rounded.IosShare),
    Markdown(R.string.save_markdown, Icons.Rounded.Description),
    Readwise(R.string.save_readwise, Icons.Rounded.TableChart),
}

fun TextLayoutResult.charAt(position: Offset): Int? {
    if (position.y !in 0f..size.height.toFloat()) return null
    val line = getLineForVerticalPosition(position.y)
    if (position.x !in getLineLeft(line)..getLineRight(line)) return null
    return getOffsetForPosition(position)
}

interface SelectableText {
    fun charAt(position: Offset): Int?

    fun wordAt(position: Offset): TextRange?

    fun edge(char: Int, start: Boolean): Rect?

    fun bounds(from: Int, to: Int): Rect?
}

internal class StackedText(
    val parts: List<TextPart>,
    val images: List<PlacedImage>,
    val height: Int,
) : SelectableText {
    private fun partAt(position: Offset) = parts.minBy { it.area.distanceTo(position) }

    private fun partOf(offset: Int) =
        parts.lastOrNull { it.start <= offset } ?: parts.first()

    override fun charAt(position: Offset): Int? {
        val part = partAt(position)
        return part.layout.charAt(part.local(position))?.plus(part.start)
            ?.takeIf { it <= part.end }
    }

    fun lineStartAt(y: Float): Int {
        val part = parts.firstOrNull { it.bottom > y } ?: parts.last()
        val line = part.layout.getLineForVerticalPosition(y - part.top)
        return part.start + part.layout.getLineStart(line)
    }

    override fun wordAt(position: Offset): TextRange {
        val part = partAt(position)
        val word = part.layout.getWordBoundary(
            part.layout.getOffsetForPosition(part.local(position)),
        )
        return TextRange(part.start + word.min, part.start + word.max)
    }

    override fun edge(char: Int, start: Boolean): Rect {
        val part = partOf(char)
        val offset = char - part.start + if (start) 0 else 1
        return part.layout.getCursorRect(offset)
            .translate(part.left.toFloat(), part.top)
    }

    override fun bounds(from: Int, to: Int) = parts
        .filter { it.start < to && it.end > from }
        .map { part ->
            val start = maxOf(from, part.start) - part.start
            val end = minOf(to, part.end) - part.start
            part.layout.getPathForRange(start, end).getBounds()
                .translate(part.left.toFloat(), part.top)
        }
        .reduceOrNull(Rect::union)
}

internal class GlyphText(val text: PageText, private val areas: List<Rect?>) :
    SelectableText {
    private fun nearest(position: Offset) = areas.indices
        .filter { areas[it] != null }
        .minByOrNull { areas[it]!!.distanceTo(position) }

    override fun charAt(position: Offset) = nearest(position)?.takeIf {
        val area = areas[it]!!
        area.distanceTo(position) <= area.maxDimension
    }

    override fun wordAt(position: Offset): TextRange? {
        val word = text.wordAround(nearest(position) ?: return null)
        return TextRange(word.first, word.last + 1)
    }

    override fun edge(char: Int, start: Boolean): Rect? {
        val area = areas[char] ?: return null
        val x = if (start) area.left else area.right
        return Rect(x, area.top, x, area.bottom)
    }

    override fun bounds(from: Int, to: Int) = lines(from, to).reduceOrNull(Rect::union)

    fun lines(from: Int, to: Int): List<Rect> {
        val lines = mutableListOf<Rect>()
        areas.subList(from, to).filterNotNull().forEach { area ->
            val line = lines.lastOrNull()
            if (line == null || !line.continuesWith(area)) {
                lines += area
            } else {
                lines[lines.lastIndex] = line.union(area)
            }
        }
        return lines
    }
}

private fun Rect.distanceTo(point: Offset): Float {
    val x = point.x.coerceIn(left, right)
    val y = point.y.coerceIn(top, bottom)
    return (point - Offset(x, y)).getDistance()
}

private fun Rect.continuesWith(next: Rect) =
    minOf(bottom, next.bottom) - maxOf(top, next.top) >= minOf(height, next.height) / 2

fun Rect.union(other: Rect) = Rect(
    minOf(left, other.left),
    minOf(top, other.top),
    maxOf(right, other.right),
    maxOf(bottom, other.bottom),
)

fun movedEdge(range: TextRange, start: Boolean, word: TextRange) = if (start) {
    TextRange(minOf(word.min, range.max - 1), range.max)
} else {
    TextRange(range.min, maxOf(word.max, range.min + 1))
}

private val WORD = Regex("\\S+")

fun edgeWord(text: String, first: Boolean): TextRange? {
    val words = WORD.findAll(text)
    val word = if (first) words.firstOrNull() else words.lastOrNull()
    return word?.range?.let { TextRange(it.first, it.last + 1) }
}

fun turnStep(position: Float, top: Float, bottom: Float) = when {
    position < top -> -1
    position > bottom -> 1
    else -> 0
}

fun Modifier.wordSelection(
    wordAt: (Offset) -> TextRange?,
    onStart: (TextRange) -> Unit,
    onDrag: (Offset) -> Unit,
    onEnd: () -> Unit,
) = pointerInput(Unit) {
    detectDragGesturesAfterLongPress(
        onDragStart = { wordAt(it)?.let(onStart) },
        onDragEnd = onEnd,
        onDragCancel = onEnd,
    ) { change, _ ->
        change.consume()
        onDrag(change.position)
    }
}

internal fun Modifier.floating(anchor: Rect, gap: Float, edge: Float) =
    layout { measurable, limits ->
        val bar = measurable.measure(limits.copy(minWidth = 0, minHeight = 0))
        val above = anchor.top - gap - bar.height
        val top = if (above >= 0) above else anchor.bottom + gap
        val y = top.coerceIn(0f, maxOf(0, limits.maxHeight - bar.height).toFloat())
        val x = (anchor.center.x - bar.width / 2)
            .coerceIn(edge, maxOf(edge, limits.maxWidth - bar.width - edge))
        layout(limits.maxWidth, limits.maxHeight) {
            bar.place(x.roundToInt(), y.roundToInt())
        }
    }

@Composable
fun SelectionHandle(cursor: Rect?, onMove: (Offset) -> Unit, onDrop: () -> Unit) {
    val current by rememberUpdatedState(cursor ?: OFF_SCREEN)
    val move by rememberUpdatedState(onMove)
    val drop by rememberUpdatedState(onDrop)
    val half = with(LocalDensity.current) { (HANDLE_TOUCH / 2).toPx() }
    Box(
        Modifier
            .offset {
                val left = current.center.x - half
                IntOffset(left.roundToInt(), current.bottom.roundToInt())
            }
            .size(HANDLE_TOUCH)
            .pointerInput(Unit) {
                var point = Offset.Zero
                detectDragGestures(
                    onDragStart = { point = current.center },
                    onDragEnd = { drop() },
                    onDragCancel = { drop() },
                ) { change, drag ->
                    change.consume()
                    point += drag
                    move(point)
                }
            },
        contentAlignment = Alignment.TopCenter,
    ) { Box(Modifier.size(HANDLE_DOT).clip(CircleShape).background(Look.colors.accent)) }
}

@Composable
fun SelectionBar(
    anchor: Rect,
    onHighlight: (HighlightColor) -> Unit,
    onNote: () -> Unit,
    onCopy: () -> Unit,
    onShare: () -> Unit,
    onDefine: (() -> Unit)?,
    onTranslate: (() -> Unit)?,
) {
    val (gap, edge) = with(LocalDensity.current) { BAR_GAP.toPx() to BAR_EDGE.toPx() }
    val lift = if (Look.colors.plain) 0.dp else 12.dp
    Box(Modifier.fillMaxSize().floating(anchor, gap, edge)) {
        Row(
            Modifier.shadow(lift, CircleShape)
                .surface(CircleShape)
                .blockTouches()
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SelectionButtons(onHighlight, onNote, onCopy, onShare, onDefine, onTranslate)
        }
    }
}

@Composable
private fun SelectionButtons(
    onHighlight: (HighlightColor) -> Unit,
    onNote: () -> Unit,
    onCopy: () -> Unit,
    onShare: () -> Unit,
    onDefine: (() -> Unit)?,
    onTranslate: (() -> Unit)?,
) {
    HighlightColor.entries.forEach { color ->
        ColorDot(color, selected = false, size = 40) { onHighlight(color) }
    }
    val divider = Modifier.padding(horizontal = 4.dp).size(1.dp, 24.dp)
    Box(divider.background(Look.colors.line))
    val note = stringResource(R.string.add_note)
    IconAction(Icons.Rounded.EditNote, note, onClick = onNote)
    IconAction(Icons.Rounded.ContentCopy, stringResource(R.string.copy), onClick = onCopy)
    val share = onDefine == null
    IconAction(
        if (share) Icons.Rounded.IosShare else Icons.AutoMirrored.Rounded.MenuBook,
        stringResource(if (share) R.string.share else R.string.define),
        onClick = onDefine ?: onShare,
    )
    onTranslate?.let {
        val translate = stringResource(R.string.translate)
        IconAction(Icons.Rounded.Translate, translate, onClick = it)
    }
}

@Composable
private fun ColorDot(
    color: HighlightColor,
    selected: Boolean,
    size: Int,
    onClick: () -> Unit,
) {
    val label = stringResource(color.label)
    Box(
        Modifier.size(size.dp)
            .clip(CircleShape)
            .clickable(onClick = onClick)
            .semantics {
                contentDescription = label
                this.selected = selected
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(26.dp)
                .clip(CircleShape)
                .background(color.swatch)
                .border(1.dp, Look.colors.line, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            if (selected) {
                val tick = Color.Black.copy(0.7f)
                Icon(Icons.Rounded.Check, null, Modifier.size(16.dp), tick)
            }
        }
    }
}

@Composable
fun HighlightSheet(
    highlight: Highlight,
    writing: Boolean,
    onSave: (Highlight) -> Unit,
    onDelete: () -> Unit,
    onShare: (Highlight) -> Unit,
    onDismiss: () -> Unit,
) {
    var color by rememberSaveable(highlight.created) { mutableStateOf(highlight.color) }
    var note by rememberSaveable(highlight.created) { mutableStateOf(highlight.note) }
    val draft = highlight.copy(color = color, note = note.trim())
    val focus = remember { FocusRequester() }
    fun close() {
        if (draft != highlight) onSave(draft)
        onDismiss()
    }
    LaunchedEffect(Unit) { if (writing) focus.requestFocus() }
    Sheet(::close) {
        Quote(highlight.text, highlight.chapter, color)
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            HighlightColor.entries.forEach {
                ColorDot(it, selected = it == color, size = 48) { color = it }
            }
        }
        Field(
            note,
            { note = it },
            Modifier.focusRequester(focus),
            label = stringResource(R.string.note),
            hint = stringResource(R.string.note_hint),
            lines = 3..8,
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Pill(
                stringResource(R.string.remove),
                icon = Icons.Rounded.DeleteOutline,
                kind = PillKind.Bare,
                danger = true,
                onClick = onDelete,
            )
            Spacer(Modifier.weight(1f))
            IconAction(Icons.Rounded.IosShare, stringResource(R.string.share)) {
                onShare(draft)
            }
            Pill(stringResource(R.string.done), onClick = ::close)
        }
    }
}

@Composable
private fun Quote(text: String, chapter: String, color: HighlightColor) {
    Row(
        Modifier.height(IntrinsicSize.Min),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        ColorStrip(color)
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (chapter.isNotBlank()) Eyebrow(chapter, color = Look.colors.accent)
            Text(
                text,
                style = Look.type.heading,
                fontStyle = FontStyle.Italic,
                maxLines = 6,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun ColorStrip(color: HighlightColor) {
    Box(
        Modifier.width(4.dp)
            .fillMaxHeight()
            .clip(RoundedCornerShape(2.dp))
            .background(color.swatch),
    )
}

@Composable
fun NotesList(
    notes: List<Pair<Highlight, Int>>,
    onSelect: (Int) -> Unit,
    onEdit: (Highlight) -> Unit,
    onExport: (NotesAction) -> Unit,
) {
    if (notes.isEmpty()) {
        val empty = stringResource(R.string.no_highlights)
        return EmptyState(Icons.Rounded.BorderColor, empty)
    }
    var exporting by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().padding(start = ScreenPadding, end = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Eyebrow(
            pluralStringResource(R.plurals.highlights, notes.size, notes.size),
            Modifier.weight(1f),
        )
        IconAction(Icons.Rounded.IosShare, stringResource(R.string.export_notes)) {
            exporting = true
        }
    }
    LazyColumn {
        items(notes, key = { it.first.created }) { (highlight, page) ->
            NoteRow(highlight, page, { onEdit(highlight) }) { onSelect(page) }
        }
    }
    if (!exporting) return
    Sheet({ exporting = false }, stringResource(R.string.export_notes), padded = false) {
        Column {
            NotesAction.entries.forEach { action ->
                OptionRow(stringResource(action.label), action.icon) {
                    exporting = false
                    onExport(action)
                }
            }
        }
    }
}

@Composable
private fun NoteRow(
    highlight: Highlight,
    page: Int,
    onEdit: () -> Unit,
    onClick: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(start = ScreenPadding, end = 10.dp)
            .padding(vertical = 12.dp)
            .height(IntrinsicSize.Min),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        ColorStrip(highlight.color)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Eyebrow(highlight.chapter, Modifier.weight(1f), Look.colors.accent)
                PageNumber(page)
            }
            HighlightText(highlight)
        }
        val noted = highlight.note.isNotEmpty()
        val label = if (noted) R.string.edit_note else R.string.add_note
        IconAction(
            Icons.Rounded.EditNote, stringResource(label),
            tint = Look.colors.soft, onClick = onEdit,
        )
    }
}

@Composable
fun BookHighlights(
    highlights: List<Highlight>,
    onSave: (Highlight) -> Unit,
    onRemove: (Highlight) -> Unit,
    onShare: (Highlight) -> Unit,
) {
    var open by remember { mutableStateOf<Highlight?>(null) }
    Column(
        Modifier.fillMaxWidth()
            .padding(horizontal = ScreenPadding)
            .surface()
            .padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        highlights.forEach { highlight ->
            HighlightRow(highlight) { open = highlight }
        }
    }
    val highlight = open ?: return
    HighlightSheet(
        highlight,
        writing = false,
        onSave = onSave,
        onDelete = {
            open = null
            onRemove(highlight)
        },
        onShare = onShare,
        onDismiss = { open = null },
    )
}

@Composable
fun HighlightRow(
    highlight: Highlight,
    padding: PaddingValues = PaddingValues(),
    onClick: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(padding)
            .height(IntrinsicSize.Min),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        ColorStrip(highlight.color)
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (highlight.chapter.isNotBlank()) {
                Eyebrow(highlight.chapter, color = Look.colors.accent)
            }
            HighlightText(highlight)
        }
    }
}

@Composable
private fun HighlightText(highlight: Highlight) {
    Text(
        highlight.text,
        style = Look.type.body,
        maxLines = 4,
        overflow = TextOverflow.Ellipsis,
    )
    if (highlight.note.isNotBlank()) NoteLine(highlight.note)
}

@Composable
private fun NoteLine(note: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Icon(
            Icons.AutoMirrored.Rounded.Notes,
            null,
            Modifier.padding(top = 2.dp).size(16.dp),
            Look.colors.faint,
        )
        Text(
            note,
            color = Look.colors.soft,
            style = Look.type.note,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

fun Context.shareText(text: String, subject: String? = null) {
    val send = Intent(Intent.ACTION_SEND)
        .setType("text/plain")
        .putExtra(Intent.EXTRA_TEXT, text)
    subject?.let { send.putExtra(Intent.EXTRA_SUBJECT, it) }
    startActivity(Intent.createChooser(send, null))
}

fun notesFileName(title: String, format: NotesFormat) =
    "${title.ifBlank { "shelf" }.replace('/', '-')} notes.${format.extension}"
