// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.zip.Inflater
import kotlin.experimental.xor

private val FONT_URL = Regex("url\\(\\s*[\"']?([^\"')]+)[\"']?\\s*\\)")
private val WOFF_2 = Regex("\\.woff2|format\\([\"']?woff2")
private const val IDPF = "http://www.idpf.org/2008/embedding"
private const val ADOBE = "http://ns.adobe.com/pdf/enc#RC"
private const val WOFF = "wOFF"
private const val KINDLE_FONT = "FONT"
private const val KINDLE_COMPRESSED = 1
private const val KINDLE_HIDDEN = 2
private const val KINDLE_HIDDEN_BYTES = 1040
private const val MAX_FONT_BYTES = 32 shl 20
internal val FONT_EXTENSIONS = setOf("ttf", "otf", "woff")

data class FontFace(
    val family: String,
    val path: String,
    val bold: Boolean,
    val italic: Boolean,
)

internal fun fontNames(value: String) =
    value.lowercase().split(',').map { it.trim().trim('"', '\'') }

internal fun fontFaces(css: String, resolve: (String) -> String) = statements(css)
    .filter { (name) -> name.equals("@font-face", ignoreCase = true) }
    .mapNotNull { (_, body) ->
        val values = body.split(';').associate {
            it.substringBefore(':').trim().lowercase() to it.substringAfter(':').trim()
        }
        val source = values["src"].orEmpty().split(',')
            .firstOrNull { "url(" in it && !WOFF_2.containsMatchIn(it) }
        val path = source?.let(FONT_URL::find)?.groupValues?.get(1)
        val family = values["font-family"]?.let(::fontNames)?.first()
        if (path == null || family == null) return@mapNotNull null
        val weight = values["font-weight"].orEmpty().lowercase()
        val isBold = weight == "bold" || (weight.toIntOrNull() ?: 0) >= 600
        val slant = values["font-style"].orEmpty().lowercase()
        val isItalic = slant == "italic" || slant == "oblique"
        FontFace(family, resolve(path), isBold, isItalic)
    }

/** Covers the first [length] bytes of a font. */
internal class FontKey(private val key: ByteArray, private val length: Int) {
    fun shown(font: ByteArray) = ByteArray(font.size) {
        if (it < length) font[it] xor key[it % key.size] else font[it]
    }
}

/** The key comes from the [names] of a book, its main one first. */
internal fun fontKey(method: String, names: List<String>): FontKey? = when (method) {
    IDPF -> {
        val name = names.firstOrNull().orEmpty().replace(WHITESPACE, "")
        // The EPUB standard asks for this hash, which protects nothing here.
        val digest = MessageDigest.getInstance("SHA-1").digest(name.toByteArray())
        FontKey(digest, 1040)
    }

    ADOBE -> names.map { it.substringAfterLast(':').replace("-", "").trim() }
        .firstOrNull { it.length == 32 }
        ?.let { runCatching { it.hexToByteArray() }.getOrNull() }
        ?.let { FontKey(it, 1024) }

    else -> null
}

/** A font that Android can load, out of the containers that books keep fonts in. */
internal fun plainFont(font: ByteArray): ByteArray = when (tagOf(font)) {
    WOFF -> unpackWoff(ByteBuffer.wrap(font))
    KINDLE_FONT -> unpackKindleFont(ByteBuffer.wrap(font))
    else -> font
}

private fun tagOf(bytes: ByteArray) =
    String(bytes, 0, minOf(4, bytes.size), Charsets.ISO_8859_1)

private fun inflate(bytes: ByteArray, size: Int): ByteArray {
    require(size in 0..MAX_FONT_BYTES) { "font too large" }
    val inflater = Inflater()
    return try {
        inflater.setInput(bytes)
        ByteArray(size).also { check(inflater.inflate(it) == size) { "bad font" } }
    } finally {
        inflater.end()
    }
}

/** The tables of a font, each compressed, behind a directory with other fields. */
private fun unpackWoff(font: ByteBuffer): ByteArray {
    val count = font.getShort(12).toInt()
    val directory = ByteBuffer.allocate(12 + count * 16)
    val power = count.takeHighestOneBit()
    directory.putInt(font.getInt(4)).putShort(count.toShort())
        .putShort((power * 16).toShort())
        .putShort(power.countTrailingZeroBits().toShort())
        .putShort(((count - power) * 16).toShort())
    val tables = ByteArrayOutputStream()
    for (entry in List(count) { 44 + it * 20 }) {
        val (offset, packed, size) = List(3) { font.getInt(entry + 4 + it * 4) }
        val bytes = font.array().copyOfRange(offset, offset + packed)
        val table = if (packed < size) inflate(bytes, size) else bytes
        directory.putInt(font.getInt(entry)).putInt(font.getInt(entry + 16))
            .putInt(directory.capacity() + tables.size()).putInt(size)
        tables.write(table)
        // Tables start at multiples of four.
        tables.write(ByteArray(-size and 3))
    }
    return directory.array() + tables.toByteArray()
}

private fun unpackKindleFont(record: ByteBuffer): ByteArray {
    val size = record.getInt(4)
    val flags = record.getInt(8)
    val start = record.getInt(12)
    val bytes = record.array().copyOfRange(start, record.capacity())
    val keyStart = record.getInt(20)
    val key = record.array().copyOfRange(keyStart, keyStart + record.getInt(16))
    val isHidden = flags and KINDLE_HIDDEN != 0 && key.isNotEmpty()
    val shown = if (isHidden) FontKey(key, KINDLE_HIDDEN_BYTES).shown(bytes) else bytes
    return if (flags and KINDLE_COMPRESSED != 0) inflate(shown, size) else shown
}
