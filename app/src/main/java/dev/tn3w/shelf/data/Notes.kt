// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import kotlinx.serialization.Serializable

enum class HighlightColor { Yellow, Green, Blue, Pink }

@Serializable
data class Highlight(
    val section: Int,
    val start: Int,
    val end: Int,
    val text: String,
    val note: String = "",
    val color: HighlightColor = HighlightColor.Yellow,
    val chapter: String = "",
    val created: Long = 0,
    val id: String = "",
)

data class BookNotes(
    val title: String,
    val author: String,
    val highlights: List<Highlight>,
    val work: Int = 0,
)

enum class NotesFormat(val mimeType: String, val extension: String) {
    Markdown("text/markdown", "md"),
    Readwise("text/csv", "csv"),
    ;

    fun render(books: List<BookNotes>) = when (this) {
        Markdown -> notesMarkdown(books)
        Readwise -> readwiseCsv(books)
    }
}

fun List<Highlight>.edited(highlight: Highlight, removed: Boolean = false) = mapNotNull {
    when {
        it.created != highlight.created -> it
        removed -> null
        else -> highlight
    }
}

fun List<Highlight>.inReadingOrder() =
    sortedWith(compareBy(Highlight::section, Highlight::start, Highlight::end))

fun clippedRange(from: Int, to: Int, start: Int, length: Int): IntRange? {
    val first = maxOf(from, start) - start
    val last = minOf(to, start + length) - start
    return if (first < last) first until last else null
}

fun Highlight.rangeOn(section: Int, start: Int, length: Int) =
    if (section == this.section) clippedRange(this.start, end, start, length) else null

fun List<Highlight>.at(section: Int, offset: Int) =
    lastOrNull { it.section == section && offset in it.start until it.end }

fun paragraphsIn(text: String, paragraphStarts: List<Int>, start: Int, end: Int) =
    (listOf(start) + paragraphStarts.filter { it in start + 1 until end } + end)
        .zipWithNext { from, to -> text.substring(from, to).trim() }
        .filter(String::isNotEmpty)
        .joinToString("\n")

class PageText(val start: Int, val text: String, val paragraphStarts: List<Int>)

fun selectedText(pages: List<PageText>, start: Int, end: Int): String {
    val joined = StringBuilder()
    val breaks = mutableListOf<Int>()
    pages.forEach { page ->
        val from = (start - page.start).coerceIn(0, page.text.length)
        val to = (end - page.start).coerceIn(from, page.text.length)
        val shift = joined.length - from
        breaks += page.paragraphStarts.filter { it in from until to }.map { it + shift }
        joined.append(page.text, from, to)
    }
    return paragraphsIn(joined.toString(), breaks, 0, joined.length)
}

internal fun bookNotes(saved: List<Saved>, highlights: Map<Int, List<Highlight>>) = saved
    .mapNotNull { entry ->
        highlights[entry.work]?.let {
            BookNotes(entry.title, entry.author, it.inReadingOrder(), entry.work)
        }
    }
    .sortedBy { it.title.lowercase() }

fun List<BookNotes>.matching(query: String): List<BookNotes> {
    val wanted = query.trim()
    fun String.matches() = contains(wanted, ignoreCase = true)
    return mapNotNull { book ->
        if (book.title.matches() || book.author.matches()) return@mapNotNull book
        val found = book.highlights.filter { it.text.matches() || it.note.matches() }
        book.copy(highlights = found).takeIf { found.isNotEmpty() }
    }
}

fun notesMarkdown(books: List<BookNotes>) = books.joinToString("\n") { it.markdown() }

private fun BookNotes.markdown() = buildString {
    appendLine("# $title")
    if (author.isNotBlank()) appendLine().appendLine("*$author*")
    var chapter = ""
    highlights.inReadingOrder().forEach { highlight ->
        if (highlight.chapter.isNotBlank() && highlight.chapter != chapter) {
            appendLine().appendLine("## ${highlight.chapter}")
        }
        chapter = highlight.chapter
        appendLine().appendLine(blockquote(highlight.text))
        if (highlight.note.isNotBlank()) appendLine().appendLine(highlight.note.trim())
    }
}

private fun blockquote(text: String) =
    text.trim().lines().joinToString("\n") { "> $it".trimEnd() }

fun quoteText(highlight: Highlight, title: String, author: String) = buildString {
    append("“${highlight.text.trim()}”")
    val source = listOf(title, author).filter(String::isNotBlank)
    if (source.isNotEmpty()) append("\n— ").append(source.joinToString(", "))
    if (highlight.note.isNotBlank()) append("\n\n").append(highlight.note.trim())
}
