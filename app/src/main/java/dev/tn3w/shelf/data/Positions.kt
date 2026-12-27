// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import kotlinx.serialization.Serializable
import org.jsoup.nodes.TextNode
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt

private const val QUOTE_LENGTH = 32
private val HALF_CHARACTER = Regex("\\p{Cs}")
private val UNREAD_TAGS = setOf("script", "style")

/** A place in a book that does not depend on how a device lays out its text. */
@Serializable
data class Position(
    val file: String? = null,
    val offset: Int? = null,
    val quote: String? = null,
    val part: Double? = null,
    val page: Int? = null,
    val pages: Int? = null,
)

internal fun Char.isCounted() = when (this) {
    in '\t'..'\r', ' ', '\u0085', '\u00A0', '\u00AD', '\u1680', in '\u2000'..'\u200B',
    '\u2028', '\u2029', '\u202F', '\u205F', '\u2060', '\u3000', '\uFEFF',
    -> false

    else -> true
}

internal class SourceText(
    val source: String,
    val shown: String = source,
    val place: Pair<Int, Int>? = null,
)

internal class FileText(val path: String?, val size: Long, val pieces: List<SourceText>)

/** A file with where it [start]s in the characters and its [share] of the whole book. */
private class SourceFile(
    val path: String?,
    val start: Int,
    val text: String,
    val before: Double,
    val share: Double,
) {
    val end = start + text.length
    private val length = text.codePointCount(0, text.length)

    fun offsetOf(index: Int) = text.codePointCount(0, index - start)

    fun indexOf(offset: Int) =
        start + text.offsetByCodePoints(0, offset.coerceIn(0, length))

    fun partOf(index: Int) = before + share * offsetOf(index) / maxOf(1, length)

    fun indexOf(part: Double): Int {
        if (length == 0) return start
        return indexOf(((part - before) / share * length).roundToInt())
    }

    /** The start of the [quote] closest to [wanted], the earlier one of two. */
    fun nearest(quote: String, wanted: Int): Int? {
        val from = wanted - start
        return setOf(text.lastIndexOf(quote, from), text.indexOf(quote, from))
            .filter { it >= 0 }
            .minByOrNull { text.codePointCount(minOf(it, from), maxOf(it, from)) }
            ?.plus(start)
    }
}

private class Run(
    val file: SourceFile,
    val start: Int,
    val end: Int,
    val section: Int,
    val offset: Int,
    val text: String,
) {
    fun indexAt(place: Int): Int {
        val inside = (place - offset).coerceIn(0, text.length)
        return start + text.substring(0, inside).count(Char::isCounted)
    }

    fun placeAt(index: Int): Int {
        val inside = text.indices.filter { text[it].isCounted() }
        return offset + (inside.getOrNull(maxOf(0, index - start)) ?: text.length)
    }
}

/** The counted characters of a book and where the reader shows them. */
internal class BookText(sources: List<FileText>) {
    private val files = mutableListOf<SourceFile>()
    private val runs = mutableListOf<Run>()

    init {
        val total = sources.sumOf { it.size }.coerceAtLeast(1).toDouble()
        var before = 0L
        for (source in sources) {
            val counted = StringBuilder()
            val first = files.lastOrNull()?.end ?: 0
            val ends = source.pieces.runningFold(first) { _, piece ->
                first + counted.append(piece.source.filter(Char::isCounted)).length
            }
            val share = source.size / total
            val text = counted.replace(HALF_CHARACTER, "\uFFFD")
            val file = SourceFile(source.path, first, text, before / total, share)
            files += file
            before += source.size
            source.pieces.forEachIndexed { index, piece ->
                val (section, offset) = piece.place ?: return@forEachIndexed
                val start = ends[index]
                val end = ends[index + 1]
                if (start == end) return@forEachIndexed
                runs += Run(file, start, end, section, offset, piece.shown)
            }
        }
    }

    fun positionOf(section: Int, offset: Int): Position? {
        val run = runs.firstOrNull {
            it.section > section ||
                (it.section == section && it.indexAt(offset) < it.end)
        }
        if (run == null) return runs.lastOrNull()?.let { positionAt(it.file, it.end) }
        val index = if (run.section == section) run.indexAt(offset) else run.start
        return positionAt(run.file, index)
    }

    /** Stays in the file of the last character, unlike a position that starts something. */
    fun endPositionOf(section: Int, offset: Int): Position? {
        val run = runs.lastOrNull { it.section == section && it.offset < offset }
        return run?.let { positionAt(it.file, it.indexAt(offset)) }
    }

    private fun positionAt(file: SourceFile, index: Int): Position {
        val offset = file.offsetOf(index)
        val end = file.indexOf(offset + QUOTE_LENGTH)
        return Position(
            file = file.path,
            offset = offset,
            quote = file.text.substring(index - file.start, end - file.start),
            part = file.partOf(index),
        )
    }

    fun placeOf(position: Position): Pair<Int, Int>? {
        val index = indexOf(position)
        val run = runs.firstOrNull { index < it.end } ?: runs.lastOrNull() ?: return null
        return run.section to run.placeAt(index)
    }

    /** The section and range between two positions, cut off where the section ends. */
    fun rangeOf(start: Position, end: Position): Pair<Int, IntRange>? {
        val (section, from) = placeOf(start) ?: return null
        val index = indexOf(end)
        val run = runs.lastOrNull { it.section <= section && it.start < index }
        if (run?.section != section) return null
        val until = run.placeAt(minOf(index, run.end) - 1) + 1
        return if (from < until) section to (from until until) else null
    }

    private fun indexOf(position: Position): Int {
        val quote = position.quote.orEmpty()
        val part = (position.part ?: 0.0).coerceIn(0.0, 1.0)
        val file = files.firstOrNull { it.path == position.file }
        return file?.nearest(quote, file.indexOf(position.offset ?: 0))
            ?: nearest(quote, part)
            ?: nearest("", part)
            ?: 0
    }

    private fun nearest(quote: String, part: Double) = files
        .mapNotNull { file ->
            file.nearest(quote, file.indexOf(part))?.let { it to file.partOf(it) }
        }
        .minByOrNull { (_, found) -> abs(found - part) }?.first
}

internal fun bookTextOf(book: File): BookText? {
    if (formatOf(book) == "zip") {
        ZipBook(book).use { zip -> zip.opfPath?.let { return epubTextOf(zip, it) } }
    }
    return openDocument(book).use { document ->
        if (document !is TextDocument || document.paged) return null
        val pieces = document.blockPlaces().map { (block, place) ->
            SourceText(block.text, place = place)
        }
        BookText(listOf(FileText(null, 1, pieces)))
    }
}

private fun epubTextOf(zip: ZipBook, opfPath: String): BookText? {
    val opf = zip.xml(opfPath) ?: return null
    val texts = mutableListOf<Pair<String, Extent>>()
    val places = readEpub(zip, opfPath, texts = texts).blockPlaces()
    val extents = texts.toMap()
    fun pieceOf(node: TextNode, path: String): SourceText {
        val extent = extents[path] ?: return SourceText(node.wholeText)
        val (section, start) = places.getValue(extent.block)
        val shown = extent.block.text.substring(extent.start, extent.end)
        return SourceText(node.wholeText, shown, section to start + extent.start)
    }
    val sources = spineOf(opf, opfPath).withIndex().distinctBy { it.value }
        .mapNotNull { (index, path) ->
            val body = zip.trackedBody(path) ?: return@mapNotNull null
            val pieces = textPaths(body, fragmentPath(index)).entries
                .filter { it.key.parent()?.normalName() !in UNREAD_TAGS }
                .sortedBy { it.key.sourceRange().startPos() }
                .map { (node, textPath) -> pieceOf(node, textPath) }
            FileText(path, zip.sizeOf(path), pieces)
        }
    return BookText(sources)
}
