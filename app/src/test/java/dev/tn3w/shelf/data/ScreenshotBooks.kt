// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File

private fun pack(folder: File, language: String, kind: String) = folder.listFiles()
    .orEmpty()
    .first { it.name.startsWith("$language-$kind-") && it.extension == "bin" }

private fun catalogue(folder: File, language: String) = Catalogue(
    language,
    listOf(Segment(mapFile(pack(folder, language, "core")))),
    Ranks(mapFile(pack(folder, language, "ranks"))),
)

private fun Book.row() = buildJsonArray {
    add(work)
    add(title)
    add(author)
    add(cover)
    add(authors.firstOrNull()?.number ?: 0)
}

private const val PAGE_CHARACTERS = 1500
private const val PARAGRAPH_CHARACTERS = 45
private const val DESCRIPTION_CHARACTERS = 90
private val HIGHLIGHT_LENGTH = 60..150
private val PAGE_HEADER = Regex("→|Автор:")
private val SENTENCE = Regex("[^.!?。।]+[.!?。।]")

private class Sample(epub: File, private val request: JsonObject, catalogue: Catalogue) {
    private val document = openDocument(epub) as TextDocument
    private val hint = request.getValue("chapter").jsonPrimitive.int
    private val book = request.getValue("reader").jsonArray.let { (work, title, author) ->
        catalogue.book(work.jsonPrimitive.int)
            ?: Searcher(catalogue).find(title.string, author.string)
    }
    private val lengths = document.sections.map { blocks ->
        val text = blocks.joinToString("") { it.text }
        if ("wikisource" in text.lowercase()) 0 else text.length
    }
    private val section = lengths.indices
        .drop(document.chapters.dropLast(1).getOrNull(hint)?.section ?: hint)
        .firstOrNull { lengths[it] >= PAGE_CHARACTERS }
        ?: lengths.indices.firstOrNull { lengths[it] >= PAGE_CHARACTERS }
        ?: lengths.indices.maxBy { lengths[it] }
    private val index =
        document.chapters.indexOfLast { it.section <= section }.coerceAtLeast(0)

    private val blocks = document.sections[section]
    private val opening = opening()

    private fun opening(): Int {
        val prose = blocks.indexOfFirst {
            it.heading == 0 && !it.centered && !PAGE_HEADER.containsMatchIn(it.text) &&
                it.text.length >= PARAGRAPH_CHARACTERS
        }.let { if (blocks.getOrNull(it - 1)?.image == null) it else it + 1 }
        val hasTitle = blocks.getOrNull(prose - 1)?.let { it.heading > 0 } == true
        return if (hasTitle) prose - 1 else prose.coerceAtLeast(0)
    }

    private fun offsetOf(block: Int) = blocks.take(block).sumOf { it.text.length }

    private fun highlight(): Highlight? {
        for (index in opening..blocks.lastIndex) {
            val block = blocks[index]
            val start = offsetOf(index)
            val isBody = block.heading == 0 && !block.centered
            val sentence = SENTENCE.findAll(block.text).drop(1)
                .firstOrNull { isBody && it.value.trim().length in HIGHLIGHT_LENGTH }
            if (sentence != null) {
                val text = sentence.value.trim()
                val from = start + sentence.range.last + 1 - text.length
                return Highlight(section, from, from + text.length, text, created = 1)
            }
        }
        return null
    }

    fun json() = buildJsonObject {
        book?.let { put("book", it.row()) }
        put("chapter", index)
        put("section", section)
        put("offset", offsetOf(opening))
        put("text", blocks.drop(opening).joinToString(" ") { it.text }.take(120))
        val titles = document.chapters.map { it.title }.toMutableList()
        if (document.chapters[index].section < section) {
            titles[index] = request.getValue("reader").jsonArray[1].string
        }
        put("chapters", buildJsonArray { titles.forEach { add(it) } })
        highlight()?.let { put("highlight", Json.encodeToJsonElement(it)) }
    }
}

private val JsonElement.string get() = jsonPrimitive.content

private fun books(catalogue: Catalogue, request: JsonObject) = buildJsonObject {
    val works = request.getValue("works").jsonArray.map { it.jsonPrimitive.int }
    val books = works.mapNotNull(catalogue::book)
    put("books", buildJsonArray { books.forEach { add(it.row()) } })
    val described = books.map { it.work }
        .filter { catalogue.description(it).text.length >= DESCRIPTION_CHARACTERS }
    put("described", buildJsonArray { described.forEach { add(it) } })
    val epub = File(request.getValue("epub").string)
    put("reading", Sample(epub, request, catalogue).json())
}

fun main(arguments: Array<String>) {
    val (folder, requests, output) = arguments.map(::File)
    val locales = Json.parseToJsonElement(requests.readText()).jsonObject
    val answers = locales.entries.parallelStream().map { (locale, value) ->
        val request = value.jsonObject
        val language = request.getValue("catalogue").string
        locale to books(catalogue(folder, language), request)
    }.toList()
    output.writeText(JsonObject(answers.toMap()).toString())
}
