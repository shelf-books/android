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
private const val IN_TABLE = 0x2416
private const val ENDS_ROW = 0x2417
private const val CELL_END = '\u0007'
private const val PAGE_END = '\u000C'
private val HEADING_STYLES = 1..9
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

private class TextPiece(val text: String, val offset: Int, val characterSize: Int)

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
    val body = WordReader(paragraphs, runs).read(pieces(document, table))
    return byHeadings(htmlBlocks(body))
}

private class WordParagraph(val style: Int, val properties: List<Pair<Int, Int>>) {
    val css = properties.joinToString("") { (code, value) -> paragraphCss(code, value) }

    fun has(code: Int) = properties.any { it.first == code && it.second != 0 }
}

private class WordReader(
    private val paragraphs: TreeMap<Int, WordParagraph>,
    private val runs: TreeMap<Int, String>,
) {
    private val body = Element("body")
    private var block = Element("p")
    private var row = Element("tr")
    private val text = StringBuilder()
    private var css = ""

    // Fields hold a code, which is not shown, and then its result.
    private val fields = ArrayDeque<Boolean>()

    fun read(pieces: List<TextPiece>): Element {
        for (piece in pieces) {
            piece.text.forEachIndexed { index, character ->
                add(character, piece.offset + index * piece.characterSize)
            }
        }
        endParagraph(null)
        return body
    }

    private fun add(character: Char, position: Int) {
        when (character) {
            '\u0013' -> fields.addLast(true)

            '\u0014' -> if (fields.removeLastOrNull() != null) fields.addLast(false)

            '\u0015' -> fields.removeLastOrNull()

            '\r', CELL_END, PAGE_END -> {
                val paragraph = paragraphs.floorEntry(position)?.value
                if (character == CELL_END) endCell(paragraph) else endLine(paragraph)
                if (character ==
                    PAGE_END
                ) {
                    block.attr("style", "page-break-before:always;")
                }
            }

            else -> if (true !in fields) addShown(character, position)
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
        block.appendElement("span").attr("style", css).appendText(text.toString())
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
        block.attr("style", paragraph?.css.orEmpty() + block.attr("style"))
        body.appendChild(block)
        block = Element("p")
    }

    private fun endCell(paragraph: WordParagraph?) {
        endRun()
        if (paragraph?.has(ENDS_ROW) == true) {
            body.appendElement("table").appendChild(row)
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
        0x4A43 -> "font-size:${value / 2f}pt;"
        else -> ""
    }
}

private fun pieces(document: ByteBuffer, table: ByteBuffer): List<TextPiece> {
    var start = document.getInt(0x1A2)
    while (table.get(start) != PIECE_TABLE) start += 3 + table.short(start + 1)
    val count = (table.getInt(start + 1) - 4) / 12
    val positions = start + 5
    val descriptors = positions + (count + 1) * 4
    val textLength = document.getInt(0x4C)
    return (0 until count).mapNotNull { index ->
        val from = table.getInt(positions + index * 4)
        val until = minOf(table.getInt(positions + index * 4 + 4), textLength)
        if (from >= until) return@mapNotNull null
        val location = table.getInt(descriptors + index * 8 + 2)
        val isSingleByte = location and SINGLE_BYTE_TEXT != 0
        val characterSize = if (isSingleByte) 1 else 2
        val charset = if (isSingleByte) WINDOWS_1252 else Charsets.UTF_16LE
        val address = location and SINGLE_BYTE_TEXT - 1
        val offset = if (isSingleByte) address / 2 else address
        val length = (until - from) * characterSize
        val text = String(document.array(), offset, length, charset)
        TextPiece(text, offset, characterSize)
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
        add(code to if (size == 2) document.getShort(at).toInt() else document.byte(at))
        at += when {
            size > 0 -> size
            code == TABLE_DEFINITION -> document.short(at) + 1
            else -> document.byte(at) + 1
        }
    }
}
