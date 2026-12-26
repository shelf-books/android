// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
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
private const val PARAGRAPH_ENDS = "\r\u0007\u000C"
private val HEADING_STYLES = 1..9
private val FIELD_CODE = Regex("\u0013[^\u0013-\u0015]*\u0014?")
private val CONTROL_CHARACTERS = Regex("[\u0000-\u0008\u000E-\u001F]")
private val WINDOWS_1252 = Charset.forName("windows-1252")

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
    val styles = paragraphStyles(document, table)
    return byHeadings(wordBlocks(pieces(document, table), styles))
}

private fun wordBlocks(pieces: List<TextPiece>, styles: TreeMap<Int, Int>): List<Block> {
    val blocks = mutableListOf<Block>()
    val paragraph = StringBuilder()
    for (piece in pieces) {
        piece.text.forEachIndexed { index, character ->
            if (character !in PARAGRAPH_ENDS) {
                paragraph.append(character)
                return@forEachIndexed
            }
            val position = piece.offset + index * piece.characterSize
            val style = styles.floorEntry(position)?.value
            val level = style?.takeIf { it in HEADING_STYLES }?.coerceAtMost(6) ?: 0
            blocks += Block(wordText(paragraph), level, centered = level > 0)
            paragraph.clear()
        }
    }
    blocks += Block(wordText(paragraph))
    return blocks.filter { it.text.isNotEmpty() }
}

private fun wordText(paragraph: CharSequence) = paragraph.replace(FIELD_CODE, "")
    .replace('\u000B', '\n')
    .replace('\u001E', '-')
    .replace('\t', ' ')
    .replace(CONTROL_CHARACTERS, "")
    .trim()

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

private fun paragraphStyles(document: ByteBuffer, table: ByteBuffer): TreeMap<Int, Int> {
    val start = document.getInt(0x102)
    val count = (document.getInt(0x106) - 4) / 8
    val styles = TreeMap<Int, Int>()
    for (index in 0 until count) {
        val page = table.getInt(start + (count + 1 + index) * 4) * STYLE_PAGE
        val runs = document.byte(page + STYLE_PAGE - 1)
        for (run in 0 until runs) {
            val offset = document.byte(page + (runs + 1) * 4 + run * 13) * 2
            val properties = page + offset
            val style = when {
                offset == 0 -> 0
                document.byte(properties) == 0 -> document.short(properties + 2)
                else -> document.short(properties + 1)
            }
            styles[document.getInt(page + run * 4)] = style
        }
    }
    return styles
}
