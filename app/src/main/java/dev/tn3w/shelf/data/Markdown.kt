// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

private val FENCE = Regex("^\\s{0,3}(```+|~~~+).*")
private val TITLE = Regex("^\\s{0,3}(#{1,6})\\s+(.*?)\\s*#*\\s*$")
private val UNDERLINE = Regex("^\\s{0,3}(=+|-+)\\s*$")
private val RULE = Regex("^\\s{0,3}([*_\\-])(\\s*\\1){2,}\\s*$")
private val QUOTE = Regex("^\\s{0,3}> ?")
private val ITEM = Regex("^(\\s{0,3}(?:[*+\\-]|(\\d{1,9})[.)])\\s+)(\\S.*)$")
private val TABLE_LINE = Regex("^\\s*\\|?\\s*:?-+:?\\s*(\\|\\s*:?-+:?\\s*)+\\|?\\s*$")
private const val MARKUP = "*_`~[<\\"
private val CODE = Regex("(`+)(.+?)\\1")
private val WEB_LINK = Regex("<((?:https?://|mailto:)[^>\\s]+)>")
private val LINK = Regex("(?<!!)\\[([^\\]]+)]\\(<?([^)>\\s]*)[^)]*\\)")
private val NOT_IN_ANCHORS = Regex("[^\\p{L}\\p{N} _-]")
private val ESCAPE = Regex("\\\\([\\\\`*_{}\\[\\]()#+.!~>|-])")

private fun starred(count: Int): Regex {
    val stars = "\\*{$count}"
    return Regex("(?<!\\*)$stars(?=[^\\s*])([\\s\\S]+?)(?<=[^\\s*])$stars(?!\\*)")
}

private val INLINE = listOf(
    Regex("!\\[([^\\]]*)]\\([^)]*\\)") to "$1",
    starred(3) to "<b><i>$1</i></b>",
    starred(2) to "<b>$1</b>",
    starred(1) to "<i>$1</i>",
    Regex("(?<!\\w)__(?=\\S)([\\s\\S]+?)(?<=\\S)__(?!\\w)") to "<b>$1</b>",
    Regex("(?<!\\w)_(?=\\S)([\\s\\S]+?)(?<=\\S)_(?!\\w)") to "<i>$1</i>",
    Regex("~~(?=\\S)([\\s\\S]+?)(?<=\\S)~~") to "<s>$1</s>",
)

private fun escaped(text: String) = text.replace("&", "&amp;").replace("<", "&lt;")

private fun linked(address: String, text: String) =
    "<a href=\"${reference(address)}\">$text</a>"

private fun reference(text: String) = text.map { "&#${it.code};" }.joinToString("")

/** Code and escaped characters become references, which no later pattern matches. */
private fun inline(text: String): String {
    if (text.none { it in MARKUP }) return text
    val literal = text
        .replace(CODE) { "<code>${reference(it.groupValues[2].trim())}</code>" }
        .replace(ESCAPE) { reference(it.groupValues[1]) }
        .replace(WEB_LINK) { linked(it.groupValues[1], reference(it.groupValues[1])) }
        .replace(LINK) { linked(it.groupValues[2], it.groupValues[1]) }
    return INLINE.fold(literal) { result, (pattern, markup) ->
        result.replace(pattern, markup)
    }
}

internal fun markdownHtml(text: String): String =
    buildString { MarkdownReader(text.lines(), this).read() }

private class MarkdownReader(
    private val lines: List<String>,
    private val html: StringBuilder,
) {
    private var at = 0
    private val paragraph = mutableListOf<String>()

    fun read() {
        while (at < lines.size) {
            readBlock(lines[at])
            at++
        }
        endParagraph()
    }

    private fun readBlock(line: String) {
        val title = TITLE.matchEntire(line)
        val item = ITEM.matchEntire(line)
        // A number inside a paragraph is rarely a list, unless it starts at one.
        val startsList = item != null &&
            (paragraph.isEmpty() || item.groupValues[2] in setOf("", "1"))
        when {
            line.isBlank() -> endParagraph()
            FENCE.matches(line) -> readCode(line)
            title != null -> addTitle(title.groupValues[1].length, title.groupValues[2])
            paragraph.isNotEmpty() && UNDERLINE.matches(line) -> endTitle(line)
            RULE.matches(line) -> addMarkup("<hr>")
            QUOTE.containsMatchIn(line) -> readQuote()
            startsList -> readList(ordered = item.groupValues[2])
            startsTable(line) -> readTable()
            else -> paragraph += line
        }
    }

    private fun startsTable(line: String) =
        '|' in line && TABLE_LINE.matches(lines.getOrElse(at + 1) { "" })

    private fun addMarkup(markup: String) {
        endParagraph()
        html.append(markup)
    }

    private fun addTitle(level: Int, text: String) {
        val name = text.replace(NOT_IN_ANCHORS, "").trim().lowercase().replace(' ', '-')
        addMarkup("<h$level id=\"$name\">${inline(text)}</h$level>")
    }

    private fun endTitle(line: String) {
        val text = paragraph.joinToString(" ")
        paragraph.clear()
        addTitle(if ('=' in line) 1 else 2, text)
    }

    private fun endParagraph() {
        if (paragraph.isEmpty()) return
        val text = paragraph.joinToString("\n") {
            if (it.endsWith("  ") || it.endsWith("\\")) it.trimEnd('\\') + "<br>" else it
        }
        paragraph.clear()
        html.append("<p>${inline(text)}</p>")
    }

    /** The lines from here on that satisfy [belongs], leaving [at] on the last one. */
    private fun take(belongs: (String) -> Boolean): List<String> {
        val taken = lines.drop(at).takeWhile(belongs)
        at += taken.size - 1
        return taken
    }

    private fun readCode(fence: String) {
        val mark = FENCE.matchEntire(fence)!!.groupValues[1]
        at++
        val code = lines.drop(at).takeWhile { !it.trim().startsWith(mark) }
        at += code.size
        addMarkup("<pre>${escaped(code.joinToString("\n"))}</pre>")
    }

    private fun readQuote() {
        val quoted = take(QUOTE::containsMatchIn).map { it.replaceFirst(QUOTE, "") }
        addMarkup("<blockquote>${markdownHtml(quoted.joinToString("\n"))}</blockquote>")
    }

    private fun readList(ordered: String) {
        val tag = if (ordered.isEmpty()) "ul" else "ol"
        addMarkup("<$tag${if (ordered.isEmpty()) "" else " start=\"$ordered\""}>")
        while (at < lines.size) {
            val item = ITEM.matchEntire(lines[at])
                ?.takeIf { it.groupValues[2].isEmpty() == ordered.isEmpty() } ?: break
            readItem(item.groupValues[1].length, item.groupValues[3])
        }
        at--
        html.append("</$tag>")
    }

    private fun readItem(indent: Int, first: String) {
        val content = mutableListOf(first)
        at++
        while (at < lines.size) {
            val line = lines[at]
            val isInside = line.takeWhile(Char::isWhitespace).length >= minOf(indent, 2)
            val continues = content.last().isNotBlank() && !ITEM.matches(line)
            if (line.isNotBlank() && !isInside && !continues) break
            content +=
                if (isInside) line.drop(indent.coerceAtMost(leading(line))) else line
            at++
        }
        html.append("<li>${markdownHtml(content.joinToString("\n"))}</li>")
    }

    private fun leading(line: String) = line.takeWhile(Char::isWhitespace).length

    private fun readTable() {
        val rows = take { '|' in it }
        val markup = rows.filterIndexed { index, _ -> index != 1 }
            .mapIndexed { index, row -> rowMarkup(row, if (index == 0) "th" else "td") }
        addMarkup("<table>${markup.joinToString("")}</table>")
    }

    private fun rowMarkup(row: String, tag: String) = row.trim().removeSurrounding("|")
        .split('|')
        .joinToString("", "<tr>", "</tr>") { "<$tag>${inline(it.trim())}</$tag>" }
}
