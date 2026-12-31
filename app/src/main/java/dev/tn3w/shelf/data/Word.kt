// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import org.jsoup.nodes.Element
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.TreeMap

private const val DIRECTORY_ENTRY = 128
private const val MINI_SECTOR = 64
private const val MINI_STREAM_LIMIT = 4096
private const val HEADER_ALLOCATION_SECTORS = 109
private const val WORD_97 = 193
private const val ENCRYPTED = 0x100
private const val SECOND_TABLE = 0x200
private const val PIECE_TABLE: Byte = 2
private const val SINGLE_BYTE_TEXT = 1 shl 30
private const val STYLE_PAGE = 512
private const val PARAGRAPH_FORMATS = 0x102
private const val CHARACTER_FORMATS = 0xFA
private const val TABLE_DEFINITION = 0xD608
private const val LIST = 0x460B
private const val LIST_LEVEL = 0x260A
private const val IN_TABLE = 0x2416
private const val ENDS_ROW = 0x2417
private const val TEXT_LENGTHS = 0x4C
private const val FOOTNOTES = 0xAA
private const val BOOKMARKS = 0x142
private const val ENDNOTES = 0x20A
private const val LISTS = 0x2E2
private const val LIST_USES = 0x2EA
private const val LIST_SIZE = 28
private const val LEVEL_SIZE = 28
private const val LIST_USE_SIZE = 16
private const val CELL_END = '\u0007'
private const val PAGE_END = '\u000C'
private val HEADING_STYLES = 1..9
private val LIST_NUMERALS = mapOf(
    1 to "upper-roman", 2 to "lower-roman", 3 to "upper-alpha", 4 to "lower-alpha",
    23 to "bullet", 255 to "none",
)
private val COLORS = listOf(
    "", "black", "blue", "aqua", "lime", "magenta", "red", "yellow", "white", "navy",
    "teal", "green", "purple", "maroon", "olive", "gray", "silver",
)
private val ALIGNMENTS = listOf("left", "center", "right", "justify")

// How many bytes follow a property, by the upper three bits of its code.
private val OPERAND_SIZES = listOf(1, 1, 2, 4, 2, 2, 0, 3)

private fun ByteArray.littleEndian() =
    ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN)

private fun ByteArray.integers(): List<Int> {
    val buffer = littleEndian()
    return List(size / 4) { buffer.getInt(it * 4) }
}

private fun ByteBuffer.byte(offset: Int) = get(offset).toInt() and 0xFF

private fun ByteBuffer.short(offset: Int) = getShort(offset).toInt() and 0xFFFF

private class CompoundFile(private val bytes: ByteArray) {
    private val header = bytes.littleEndian()
    private val sectorSize = 1 shl header.short(30)
    private val table = allocationSectors().flatMap { sector(it).integers() }
    private val directory = sectors(header.getInt(48)).littleEndian()
    private val miniTable = sectors(header.getInt(60)).integers()
    private val miniStream = sectors(directory.getInt(116))

    fun stream(name: String): ByteArray {
        val entry = (0 until directory.limit() step DIRECTORY_ENTRY)
            .first { nameOf(it) == name }
        val start = directory.getInt(entry + 116)
        val isMini = directory.getInt(entry + 120) < MINI_STREAM_LIMIT
        return if (isMini) chain(start, miniTable, ::miniSector) else sectors(start)
    }

    private fun nameOf(entry: Int): String {
        val length = (directory.short(entry + 64) - 2).coerceIn(0, 62)
        return String(directory.array(), entry, length, Charsets.UTF_16LE)
    }

    private fun allocationSectors(): List<Int> {
        val found = MutableList(HEADER_ALLOCATION_SECTORS) { header.getInt(76 + it * 4) }
        var next = header.getInt(68)
        repeat(header.getInt(72)) {
            if (next < 0) return@repeat
            val entries = sector(next).integers()
            found += entries.dropLast(1)
            next = entries.last()
        }
        return found.filter { it >= 0 }
    }

    private fun sector(index: Int) =
        bytes.copyOfRange((index + 1) * sectorSize, (index + 2) * sectorSize)

    private fun miniSector(index: Int) =
        miniStream.copyOfRange(index * MINI_SECTOR, (index + 1) * MINI_SECTOR)

    private fun sectors(start: Int) = chain(start, table, ::sector)

    private fun chain(start: Int, table: List<Int>, read: (Int) -> ByteArray): ByteArray {
        val output = ByteArrayOutputStream()
        generateSequence(start) { table.getOrNull(it) }
            .takeWhile { it >= 0 }
            .take(table.size)
            .forEach { output.write(read(it)) }
        return output.toByteArray()
    }
}

private class TextPiece(
    val start: Int,
    val text: String,
    val offset: Int,
    val characterSize: Int,
)

private class WordList(val id: String, val levels: List<ListLevel>, val css: List<String>)

internal fun readWord(file: File): TextDocument {
    require(file.length() <= MAX_ENTRY_BYTES) { "document too large" }
    val compound = CompoundFile(file.readBytes())
    val document = compound.stream("WordDocument").littleEndian()
    val flags = document.short(10)
    check(document.short(2) >= WORD_97) { "older than Word 97" }
    check(flags and ENCRYPTED == 0) { "password protected" }
    val tableName = if (flags and SECOND_TABLE != 0) "1Table" else "0Table"
    val table = compound.stream(tableName).littleEndian()
    val plain = WordParagraph(0, emptyList())
    val paragraphs =
        formats(document, table, PARAGRAPH_FORMATS, 13, plain, ::paragraphAt)
    val runs = formats(document, table, CHARACTER_FORMATS, 1, "", ::charactersAt)
    val pieces = pieces(document, table)
    val lengths = List(6) { document.getInt(TEXT_LENGTHS + it * 4) }
    // The notes, page headers, macros and comments follow the text in this order.
    val notes = notes(document, table, pieces, FOOTNOTES, lengths[0]) +
        notes(document, table, pieces, ENDNOTES, lengths.take(5).sum())
    val lists = runCatching { lists(document, table) }.getOrDefault(emptyList())
    val bookmarks =
        runCatching { bookmarks(document, table) }.getOrDefault(emptyMap())
    val body = WordReader(paragraphs, runs, lists, notes, bookmarks)
        .read(pieces, lengths[0])
    return byHeadings(htmlBlocks(body))
}

private fun hasTable(document: ByteBuffer, location: Int) =
    document.getInt(location + 4) > 0

private fun textIn(pieces: List<TextPiece>, from: Int, until: Int) =
    pieces.joinToString("") {
        val length = it.text.length
        val start = (from - it.start).coerceIn(0, length)
        it.text.substring(start, (until - it.start).coerceIn(start, length))
    }

/** The notes by the place of their mark, with text that starts at [base]. */
private fun notes(
    document: ByteBuffer,
    table: ByteBuffer,
    pieces: List<TextPiece>,
    location: Int,
    base: Int,
): Map<Int, String> {
    if (!hasTable(document, location)) return emptyMap()
    val marks = document.getInt(location)
    val texts = document.getInt(location + 8)
    return (0 until (document.getInt(location + 4) - 4) / 6).associate {
        val from = base + table.getInt(texts + it * 4)
        val text = textIn(pieces, from, base + table.getInt(texts + it * 4 + 4))
        val shown = text.map { character -> if (character < ' ') ' ' else character }
        table.getInt(marks + it * 4) to
            shown.joinToString("").replace(WHITESPACE, " ").trim()
    }
}

private fun bookmarks(document: ByteBuffer, table: ByteBuffer): Map<Int, List<String>> {
    if (!hasTable(document, BOOKMARKS)) return emptyMap()
    val names = document.getInt(BOOKMARKS)
    val places = document.getInt(BOOKMARKS + 8)
    var at = names + 6
    return List(table.short(names + 2)) {
        val length = table.short(at) * 2
        val name = String(table.array(), at + 2, length, Charsets.UTF_16LE)
        at += 2 + length
        table.getInt(places + it * 4) to name
    }.groupBy({ it.first }, { it.second })
}

/** The lists in the order in which paragraphs refer to them, starting at one. */
private fun lists(document: ByteBuffer, table: ByteBuffer): List<WordList?> {
    if (!hasTable(document, LISTS)) return emptyList()
    val start = document.getInt(LISTS)
    val count = table.short(start)
    var at = start + 2 + count * LIST_SIZE
    val lists = List(count) { index ->
        val list = start + 2 + index * LIST_SIZE
        val isSimple = table.byte(list + 26) and 1 != 0
        val levels = List(if (isSimple) 1 else LIST_LEVELS) {
            listLevel(table, at).also { (_, _, end) -> at = end }
        }
        WordList(
            "${table.getInt(list)}",
            levels.map {
                it.first
            },
            levels.map { it.second },
        )
    }.associateBy { it.id }
    val uses = document.getInt(LIST_USES)
    return List(table.getInt(uses)) {
        lists["${table.getInt(uses + 4 + it * LIST_USE_SIZE)}"]
    }
}

private fun listLevel(table: ByteBuffer, start: Int): Triple<ListLevel, String, Int> {
    val characters = table.byte(start + 24)
    val paragraph = table.byte(start + 25)
    val format = start + LEVEL_SIZE
    val text = format + paragraph + characters
    val length = table.short(text) * 2
    // The places of numbers in the text are characters with the number of their level.
    val pattern = String(table.array(), text + 2, length, Charsets.UTF_16LE)
        .map { if (it.code < LIST_LEVELS) "%${it.code + 1}" else "$it" }.joinToString("")
    val css = properties(table, format, format + paragraph)
        .joinToString("") { (code, value) -> paragraphCss(code, value) }
    val numeral = LIST_NUMERALS[table.byte(start + 4)] ?: "decimal"
    val level = ListLevel(table.getInt(start), numeral, pattern)
    return Triple(level, css, text + 2 + length)
}

private class WordParagraph(val style: Int, val properties: List<Pair<Int, Int>>) {
    val css = properties.joinToString("") { (code, value) -> paragraphCss(code, value) }

    fun has(code: Int) = valueOf(code) != 0

    fun valueOf(code: Int) = properties.lastOrNull { it.first == code }?.second ?: 0
}

private class WordReader(
    private val paragraphs: TreeMap<Int, WordParagraph>,
    private val runs: TreeMap<Int, String>,
    private val lists: List<WordList?>,
    private val notes: Map<Int, String>,
    private val bookmarks: Map<Int, List<String>>,
) {
    private val markers = ListMarkers()
    private var noteCount = 0
    private val code = StringBuilder()
    private var link = ""
    private val body = Element("body")
    private var block = Element("p")
    private var row = Element("tr")
    private val text = StringBuilder()
    private var css = ""

    // Fields hold a code, which is not shown, and then its result.
    private val fields = ArrayDeque<Boolean>()

    fun read(pieces: List<TextPiece>, length: Int): Element {
        for (piece in pieces.filter { it.start < length }) {
            piece.text.take(length - piece.start).forEachIndexed { index, character ->
                val place = piece.start + index
                bookmarks[place]?.forEach(::addBookmark)
                val note = notes[place]
                if (note == null) {
                    add(character, piece.offset + index * piece.characterSize)
                } else {
                    endRun()
                    block.appendNote("${++noteCount}", note)
                }
            }
        }
        endParagraph(null)
        return body
    }

    private fun addBookmark(name: String) {
        endRun()
        block.appendElement("a").attr("name", name)
    }

    private fun startLink(address: String) {
        endRun()
        link = address
    }

    private fun add(character: Char, position: Int) {
        when (character) {
            '\u0013' -> {
                fields.addLast(true)
                code.clear()
            }

            '\u0014' -> if (fields.removeLastOrNull() != null) {
                fields.addLast(false)
                startLink(fieldLink("$code"))
            }

            '\u0015' -> {
                fields.removeLastOrNull()
                startLink("")
            }

            '\r', CELL_END, PAGE_END -> {
                val paragraph = paragraphs.floorEntry(position)?.value
                if (character == CELL_END) endCell(paragraph) else endLine(paragraph)
                if (character == PAGE_END) {
                    block.attr("style", "page-break-before:always;")
                }
            }

            else -> if (true in
                fields
            ) {
                code.append(character)
            } else {
                addShown(character, position)
            }
        }
    }

    private fun addShown(character: Char, position: Int) {
        val style = runs.floorEntry(position)?.value.orEmpty()
        if (style != css) endRun()
        css = style
        when (character) {
            '\u000B' -> {
                endRun()
                block.appendElement("br")
            }

            '\u001E' -> text.append('-')

            '\t' -> text.append(' ')

            else -> if (character >= ' ') text.append(character)
        }
    }

    private fun endRun() {
        if (text.isEmpty()) return
        val target =
            if (link.isEmpty()) block else block.appendElement("a").attr("href", link)
        target.appendElement("span").attr("style", css).appendText(text.toString())
        text.clear()
    }

    private fun endLine(paragraph: WordParagraph?) {
        if (paragraph?.has(IN_TABLE) != true) return endParagraph(paragraph)
        endRun()
        block.appendElement("br")
    }

    private fun endParagraph(paragraph: WordParagraph?) {
        endRun()
        val level = paragraph?.style?.takeIf { it in HEADING_STYLES } ?: 0
        block.tagName(headingTag(level))
        val list = lists.getOrNull((paragraph?.valueOf(LIST) ?: 0) - 1)
        val depth = paragraph?.valueOf(LIST_LEVEL) ?: 0
        if (list != null && depth in list.levels.indices && block.hasText()) {
            block.attr(MARKER_ATTRIBUTE, markers.next(list.id, depth, list.levels))
        }
        val listCss = list?.css?.getOrNull(depth).orEmpty()
        val css = listCss + paragraph?.css.orEmpty() + block.attr("style")
        block.attr("style", css)
        body.appendChild(block)
        block = Element("p")
    }

    private fun endCell(paragraph: WordParagraph?) {
        endRun()
        if (paragraph?.has(ENDS_ROW) == true) {
            val last = body.lastElementChild()?.takeIf { it.normalName() == "table" }
            (last ?: body.appendElement("table")).appendChild(row)
            row = Element("tr")
        } else {
            row.appendElement("td").appendChild(block)
        }
        block = Element("p")
    }
}

private fun paragraphCss(code: Int, value: Int) = when (code) {
    0x2403, 0x2461 -> ALIGNMENTS.getOrNull(value)?.let { "text-align:$it;" }.orEmpty()
    0x840F, 0x845E -> "margin-left:${value / 20f}pt;"
    0x8411, 0x8460 -> "text-indent:${value / 20f}pt;"
    0xA413 -> "margin-top:${value / 20f}pt;"
    0xA414 -> "margin-bottom:${value / 20f}pt;"
    0x2407 -> if (value != 0) "page-break-before:always;" else ""
    else -> ""
}

private fun characterCss(code: Int, value: Int): String {
    // Bit 7 refers to the style of the paragraph, which is plain for these.
    val isOn = value and 1 != 0
    return when (code) {
        0x0835 -> if (isOn) "font-weight:bold;" else ""
        0x0836 -> if (isOn) "font-style:italic;" else ""
        0x0837 -> if (isOn) "text-decoration:line-through;" else ""
        0x083A -> if (isOn) "font-variant:small-caps;" else ""
        0x083C -> if (isOn) "display:none;" else ""
        0x2A3E -> if (value != 0) "text-decoration:underline;" else ""
        0x2A48 -> listOf("", "super", "sub").getOrNull(value)?.let(::raisedCss).orEmpty()
        0x2A42 -> COLORS.getOrNull(value)?.let { "color:$it;" }.orEmpty()
        0x2A0C -> COLORS.getOrNull(value)?.let { "background-color:$it;" }.orEmpty()
        0x6870 -> colorCss(value)
        0x4A43 -> "font-size:${value / 2f}pt;"
        else -> ""
    }
}

// The color comes as blue, green and red, below a byte that is set for none.
private fun colorCss(value: Int) = if (value ushr 24 != 0) {
    ""
} else {
    "color:rgb(${value and 0xFF},${value shr 8 and 0xFF},${value shr 16});"
}

private fun pieces(document: ByteBuffer, table: ByteBuffer): List<TextPiece> {
    var start = document.getInt(0x1A2)
    while (table.get(start) != PIECE_TABLE) start += 3 + table.short(start + 1)
    val count = (table.getInt(start + 1) - 4) / 12
    val positions = start + 5
    val descriptors = positions + (count + 1) * 4
    return (0 until count).mapNotNull { index ->
        val from = table.getInt(positions + index * 4)
        val until = table.getInt(positions + index * 4 + 4)
        if (from >= until) return@mapNotNull null
        val location = table.getInt(descriptors + index * 8 + 2)
        val isSingleByte = location and SINGLE_BYTE_TEXT != 0
        val characterSize = if (isSingleByte) 1 else 2
        val charset = if (isSingleByte) WINDOWS_1252 else Charsets.UTF_16LE
        val address = location and SINGLE_BYTE_TEXT - 1
        val offset = if (isSingleByte) address / 2 else address
        val length = (until - from) * characterSize
        val text = String(document.array(), offset, length, charset)
        TextPiece(from, text, offset, characterSize)
    }
}

/** The formats of all paragraphs or characters by where in the file they start. */
private fun <T> formats(
    document: ByteBuffer,
    table: ByteBuffer,
    location: Int,
    entrySize: Int,
    plain: T,
    read: (ByteBuffer, Int) -> T,
): TreeMap<Int, T> {
    val start = document.getInt(location)
    val count = (document.getInt(location + 4) - 4) / 8
    val formats = TreeMap<Int, T>()
    for (index in 0 until count) {
        val page = table.getInt(start + (count + 1 + index) * 4) * STYLE_PAGE
        val runs = document.byte(page + STYLE_PAGE - 1)
        for (run in 0 until runs) {
            val offset = document.byte(page + (runs + 1) * 4 + run * entrySize) * 2
            val position = document.getInt(page + run * 4)
            formats[position] = if (offset == 0) plain else read(document, page + offset)
        }
    }
    return formats
}

private fun paragraphAt(document: ByteBuffer, start: Int): WordParagraph {
    val isLong = document.byte(start) == 0
    val from = if (isLong) start + 2 else start + 1
    val size = if (isLong) document.byte(start + 1) * 2 else document.byte(start) * 2 - 1
    val properties = properties(document, from + 2, from + size)
    return WordParagraph(document.short(from), properties)
}

private fun charactersAt(document: ByteBuffer, start: Int) =
    properties(document, start + 1, start + 1 + document.byte(start))
        .joinToString("") { (code, value) -> characterCss(code, value) }

private fun properties(document: ByteBuffer, start: Int, end: Int) = buildList {
    var at = start
    while (at + 2 < end) {
        val code = document.short(at)
        at += 2
        val size = OPERAND_SIZES[code ushr 13]
        val value = when (size) {
            2 -> document.getShort(at).toInt()
            4 -> document.getInt(at)
            else -> document.byte(at)
        }
        add(code to value)
        at += when {
            size > 0 -> size
            code == TABLE_DEFINITION -> document.short(at) + 1
            else -> document.byte(at) + 1
        }
    }
}
