// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import org.jsoup.Jsoup
import java.io.File
import java.util.Base64

private val BLANK_LINE = Regex("\r?\n\r?\n")
private val FOLDED_LINE = Regex("\r?\n[ \t]+")
private val BOUNDARY = Regex("boundary=\"?([^\";\\s]+)", RegexOption.IGNORE_CASE)
private val CHARSET = Regex("charset=\"?([^\";\\s]+)", RegexOption.IGNORE_CASE)
private val SOFT_LINE_BREAK = Regex("=[ \t]*\r?\n")
private val ESCAPED_BYTE = Regex("=([0-9A-Fa-f]{2})")

private class MimePart(source: String) {
    private val sections = source.trimStart().split(BLANK_LINE, limit = 2)
    private val headers = sections.first().replace(FOLDED_LINE, " ").lines().associate {
        it.substringBefore(':').trim().lowercase() to it.substringAfter(':').trim()
    }
    val body = sections.getOrElse(1) { "" }
    val type = headers["content-type"].orEmpty()
    val names = listOfNotNull(
        headers["content-location"],
        headers["content-id"]?.let { "cid:" + it.removeSurrounding("<", ">") },
    )

    fun bytes(): ByteArray = when (headers["content-transfer-encoding"]?.lowercase()) {
        "base64" -> Base64.getMimeDecoder().decode(body)
        "quoted-printable" -> unquote(body).toByteArray(Charsets.ISO_8859_1)
        else -> body.toByteArray(Charsets.ISO_8859_1)
    }
}

private fun unquote(text: String) = text.replace(SOFT_LINE_BREAK, "")
    .replace(ESCAPED_BYTE) { it.groupValues[1].toInt(16).toChar().toString() }

internal fun readWebArchive(file: File): TextDocument {
    require(file.length() <= MAX_ENTRY_BYTES) { "page too large" }
    val archive = MimePart(file.readText(Charsets.ISO_8859_1))
    val boundary = checkNotNull(BOUNDARY.find(archive.type)) { "no parts" }.groupValues[1]
    val parts = "\n${archive.body}".split("\n--$boundary").drop(1).map(::MimePart)
    val page = parts.first { it.type.startsWith("text/html", ignoreCase = true) }
    val charset = CHARSET.find(page.type)?.groupValues?.get(1)
    val named = parts.flatMap { part -> part.names.map { it to part } }.toMap()
    val images = named.filterValues { it.type.startsWith("image/", ignoreCase = true) }
    val sheets =
        StyleSheets({ _, link -> link }) { named[it]?.bytes()?.let(::decodeText) }
    val body = Jsoup.parse(page.bytes().inputStream(), charset, "").body()
    val blocks = htmlBlocks(body, sheets) { it.takeIf(images::containsKey) }
    return byHeadings(blocks) { images[it]?.bytes() }
}
