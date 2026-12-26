// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

private val TRACK_FORMATS = listOf("64Kbps MP3", "128Kbps MP3", "VBR MP3")
private val TRACK_NUMBER = Regex("""^\d+\s*[-.:]\s*(?=\D)""")
private val ALTERNATIVE_TITLE = Regex("""[,;] or\b,?""", RegexOption.IGNORE_CASE)
private val READER = Regex(
    """\bread (?:in [\w ]+? )?by:?\s+(?:<a[^>]*>)?\s*([^<\n]+?)""" +
        """\s*(?:<|\n|$|(?<=\w{3})\.(?:\s|$))""",
    RegexOption.IGNORE_CASE,
)
private val EDITION = Regex(
    """\s*[(\[][^)\]]*(vers|dramatic reading|solo|translation)[^)\]]*[)\]]""",
    RegexOption.IGNORE_CASE,
)
private val PARTIAL = Regex(
    """[(\[](?!\d{4}[)\]])|""" +
        """\b(\d{1,3}|[ivx]+|abridged|parte?|teil|band|vol\w*|book|buch|tom[eo]?)\b""",
    RegexOption.IGNORE_CASE,
)

private fun titlesOf(title: String): Set<List<String>> {
    val plain = title.replace(EDITION, "").replace(ALTERNATIVE_TITLE, ": ")
    val main = mainTitle(plain)
    val isPart = PARTIAL.containsMatchIn(plain.removePrefix(main))
    return listOfNotNull(plain, main.takeUnless { isPart })
        .map { name -> tokenize(name).filterNot { it in ARTICLES } }
        .filter { it.isNotEmpty() }
        .toSet()
}

fun Query.matchesRecording(otherTitle: String, otherAuthor: String) =
    surname(author) in tokenize(otherAuthor) &&
        titlesOf(title).any { it in titlesOf(otherTitle) }

data class Recording(val reader: String, val tracks: List<AudioFile>)

fun parseRecording(text: String, folder: String): Recording? {
    val item = json.parseToJsonElement(text).jsonObject
    val tracks = tracksOf(item, folder)
    if (tracks.isEmpty() || tracks.any { it.millis <= 0 }) return null
    val description = (item["metadata"] as? JsonObject)?.text("description").orEmpty()
    val reader = READER.find(description)?.groupValues?.get(1).orEmpty()
    return Recording(reader.trim(' ', '.', ';'), tracks)
}

private fun tracksOf(item: JsonObject, folder: String): List<AudioFile> {
    val all = item["files"].objects()
        .filter { it.text("private") != "true" }
    val originals = all.associateBy { it.text("name") }
    return TRACK_FORMATS.map { format -> all.filter { it.text("format") == format } }
        .maxBy { it.size }
        .sortedBy { naturalSortKey(it.text("name")) }
        .mapIndexed { index, file ->
            val original = originals[file.text("original")] ?: file
            AudioFile(
                folder + encode(file.text("name")),
                file.text("name"),
                repairedText(original.text("title")).replace(TRACK_NUMBER, ""),
                track = index + 1,
                millis = maxOf(millis(file), millis(original)),
                bytes = file.text("size").toLongOrNull() ?: 0,
            )
        }
}

private fun millis(file: JsonObject): Long {
    val seconds = file.text("length").split(':')
        .fold(0.0) { total, part -> total * 60 + (part.toDoubleOrNull() ?: 0.0) }
    return (seconds * 1000).toLong()
}
