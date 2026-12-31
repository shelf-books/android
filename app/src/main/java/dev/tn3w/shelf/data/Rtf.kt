// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import org.jsoup.nodes.Element
import java.io.ByteArrayOutputStream
import java.nio.charset.Charset

private val TOKEN = Regex(
    """\\([a-zA-Z]+)(-?\d+)? ?|\\'([0-9a-fA-F]{2})|\\([^a-zA-Z])""" +
        """|([{}])|([\r\n]+)|[^\\{}\r\n]+""",
)
private val FONT = Regex("""\{\\f(\d+)[^{};]*?\\fcharset(\d+)""")
private val HEADING_STYLE = Regex("""\{\\s(\d+)[^{};]*?\\outlinelevel([0-8])(?!\d)""")
private val CODE_PAGE = Regex("""\\ansicpg(\d+)""")
private val CODE_PAGES = mapOf(
    128 to 932, 134 to 936, 129 to 949, 136 to 950, 161 to 1253, 162 to 1254,
    163 to 1258, 177 to 1255, 178 to 1256, 186 to 1257, 204 to 1251, 222 to 874,
    238 to 1250,
)
private val SKIPPED = setOf(
    "fonttbl", "colortbl", "stylesheet", "info", "header", "headerl", "headerr",
    "headerf", "footer", "footerl", "footerr", "footerf", "object", "themedata",
    "datastore", "listtable", "listoverridetable", "rsidtbl", "xmlnstbl",
    "latentstyles", "fldinst", "generator", "nonshppict", "ftnsep", "ftnsepc",
)
private val OPTIONAL_GROUPS = setOf("shppict", "footnote", "pntext")
private val WORDS = mapOf(
    "tab" to " ", "emdash" to "\u2014", "endash" to "\u2013", "bullet" to "\u2022",
    "lquote" to "\u2018", "rquote" to "\u2019", "ldblquote" to "\u201C",
    "rdblquote" to "\u201D", "emspace" to "\u2003", "enspace" to "\u2002",
)
private val SYMBOLS = mapOf("~" to "\u00A0", "-" to "", "_" to "\u2011")
private val ALIGNMENTS = mapOf(
    "qc" to "center", "qr" to "right", "ql" to "left", "qj" to "justify",
)

private enum class Target { Text, Skipped, Picture, Note, Marker }

private data class Paragraph(
    val align: String = "",
    val left: Int = 0,
    val first: Int? = null,
    val above: Int = 0,
    val below: Int = 0,
    val heading: Int = 0,
    val inTable: Boolean = false,
    val opensPage: Boolean = false,
) {
    val css
        get() = buildString {
            if (align.isNotEmpty()) append("text-align:$align;")
            if (first != null) append("text-indent:${first / 20f}pt;")
            append("margin:${above / 20f}pt 0 ${below / 20f}pt ${left / 20f}pt;")
            if (opensPage) append("page-break-before:always;")
        }
}

private data class Characters(
    val bold: Boolean = false,
    val italic: Boolean = false,
    val underline: Boolean = false,
    val strike: Boolean = false,
    val smallCaps: Boolean = false,
    val hidden: Boolean = false,
    val raised: String = "",
    val size: Int = 24,
) {
    val css
        get() = buildString {
            if (bold) append("font-weight:bold;")
            if (italic) append("font-style:italic;")
            val lines = listOfNotNull(
                "underline".takeIf { underline }, "line-through".takeIf { strike },
            )
            if (lines.isNotEmpty()) append("text-decoration:${lines.joinToString(" ")};")
            if (smallCaps) append("font-variant:small-caps;")
            if (hidden) append("display:none;")
            if (size != 24) append("font-size:${size / 2f}pt;")
            if (raised.isNotEmpty()) append("vertical-align:$raised;font-size:75%;")
        }
}

private data class State(
    val target: Target = Target.Text,
    val paragraph: Paragraph = Paragraph(),
    val characters: Characters = Characters(),
    val fallback: Int = 1,
    val font: Int = -1,
)

private fun codePage(number: Int) =
    listOf("windows-$number", "x-windows-$number", "ms$number")
        .firstNotNullOfOrNull { runCatching { Charset.forName(it) }.getOrNull() }

internal fun readRtf(source: String): TextDocument {
    val reader = RtfReader(source)
    val blocks = htmlBlocks(reader.read()) { it.takeIf(reader.images::containsKey) }
    return byHeadings(blocks) { reader.images[it] }
}

private class RtfReader(private val source: String) {
    val images = mutableMapOf<String, ByteArray>()
    private val body = Element("body")
    private val charset = CODE_PAGE.find(source)
        ?.let { codePage(it.groupValues[1].toInt()) } ?: WINDOWS_1252
    private val charsets = FONT.findAll(source).associate {
        val (font, set) = it.destructured
        font.toInt() to CODE_PAGES[set.toInt()]?.let(::codePage)
    }
    private val headings = HEADING_STYLE.findAll(source).associate {
        it.groupValues[1].toInt() to it.groupValues[2].toInt() + 1
    }
    private val groups = ArrayDeque<State>()
    private var state = State()
    private var block = Element("p")
    private val row = Element("tr")
    private val bytes = ByteArrayOutputStream()
    private val aside = StringBuilder()
    private var optional = false
    private var ignored = 0
    private var notes = 0

    fun read(): Element {
        for (match in TOKEN.scan(source)) {
            val hex = match.group(3)
            if (hex == null) flushBytes()
            when {
                match.group(1) != null ->
                    onWord(match.group(1), match.group(2)?.toIntOrNull())

                hex != null -> onByte(hex.toInt(16))

                match.group(4) != null -> onSymbol(match.group(4))

                match.group(5) == "{" -> groups.addLast(state)

                match.group(5) == "}" -> closeGroup()

                match.group(6) == null -> onText(match.group())
            }
        }
        flushBytes()
        endParagraph()
        return body
    }

    private fun onByte(value: Int) {
        if (ignored > 0) ignored-- else bytes.write(value)
    }

    /** Characters of East Asian code pages take two bytes, so they decode together. */
    private fun flushBytes() {
        if (bytes.size() == 0) return
        val text = String(bytes.toByteArray(), charsets[state.font] ?: charset)
        bytes.reset()
        write(text)
    }

    private fun onText(text: String) {
        val skipped = minOf(ignored, text.length)
        ignored = 0
        write(text.drop(skipped))
    }

    private fun onSymbol(symbol: String) {
        when (symbol) {
            "*" -> optional = true
            "\n", "\r" -> endParagraph()
            else -> write(SYMBOLS[symbol] ?: symbol)
        }
    }

    private fun write(text: String) {
        when (state.target) {
            Target.Skipped -> Unit

            Target.Text -> {
                val css = state.characters.css
                block.appendElement("span").attr("style", css).appendText(text)
            }

            else -> aside.append(text)
        }
    }

    private fun onWord(word: String, value: Int?) {
        val isOptional = optional && word !in OPTIONAL_GROUPS
        optional = false
        when {
            state.target == Target.Skipped -> Unit

            isOptional || word in SKIPPED -> state = state.copy(target = Target.Skipped)

            word == "pict" -> state = state.copy(target = Target.Picture)

            word == "footnote" -> state = state.copy(target = Target.Note)

            word == "listtext" || word == "pntext" ->
                state = state.copy(target = Target.Marker)

            word == "u" -> {
                write((value ?: 0).toChar().toString())
                ignored = state.fallback
            }

            word == "uc" -> state = state.copy(fallback = value ?: 1)

            word == "f" -> state = state.copy(font = value ?: -1)

            word in WORDS -> write(WORDS.getValue(word))

            else -> onFormat(word, value)
        }
    }

    private fun onFormat(word: String, value: Int?) {
        val paragraph = state.paragraph
        if (state.target == Target.Text) onStructure(word)
        if (state.target == Target.Note && word == "par") aside.append(" ")
        state = state.copy(
            paragraph = when (word) {
                "pard" -> Paragraph()
                in ALIGNMENTS -> paragraph.copy(align = ALIGNMENTS.getValue(word))
                "li" -> paragraph.copy(left = value ?: 0)
                "fi" -> paragraph.copy(first = value ?: 0)
                "sb" -> paragraph.copy(above = value ?: 0)
                "sa" -> paragraph.copy(below = value ?: 0)
                "s" -> paragraph.copy(heading = headings[value] ?: paragraph.heading)
                "outlinelevel" -> paragraph.copy(heading = headingOf(value))
                "intbl" -> paragraph.copy(inTable = true)
                "pagebb" -> paragraph.copy(opensPage = value != 0)
                else -> state.paragraph
            },
            characters = formatted(state.characters, word, value),
        )
    }

    private fun headingOf(level: Int?) = if (level in 0..8) level!! + 1 else 0

    private fun onStructure(word: String) {
        when (word) {
            "par", "sect" -> if (state.paragraph.inTable) breakLine() else endParagraph()

            "line" -> breakLine()

            "cell" -> {
                row.appendElement("td").appendChildren(block.childNodesCopy())
                block = Element("p")
            }

            "row" -> endRow()

            "page" -> {
                endParagraph()
                block.attr("style", "page-break-before:always;")
            }
        }
    }

    private fun breakLine() {
        block.appendElement("br")
    }

    private fun endRow() {
        if (row.childrenSize() == 0) return
        body.appendElement("table").appendChild(row.clone())
        row.empty()
    }

    private fun endParagraph() {
        val paragraph = state.paragraph
        block.tagName(headingTag(paragraph.heading))
        block.attr("style", paragraph.css + block.attr("style"))
        body.appendChild(block)
        block = Element("p")
    }

    private fun closeGroup() {
        val target = state.target
        state = groups.removeLastOrNull() ?: State()
        ignored = 0
        optional = false
        if (target == Target.Text || target == state.target) return
        val content = aside.toString().trim()
        if (target != Target.Skipped) aside.clear()
        when (target) {
            Target.Picture -> addImage(content)
            Target.Note -> block.appendNote("${++notes}", content)
            Target.Marker -> block.attr(MARKER_ATTRIBUTE, content)
            else -> Unit
        }
    }

    private fun addImage(hex: String) {
        val digits = hex.filter { it in '0'..'9' || it.lowercaseChar() in 'a'..'f' }
        // Only the formats that Android shows, not the metafiles of old Windows.
        if (!digits.startsWith("89504e47", true) &&
            !digits.startsWith("ffd8", true)
        ) {
            return
        }
        val name = "${images.size}"
        images[name] = digits.chunked(2) { "$it".toInt(16).toByte() }.toByteArray()
        block.appendElement("img").attr("src", name)
    }
}

private fun formatted(characters: Characters, word: String, value: Int?): Characters {
    val isOn = value != 0
    return when (word) {
        "plain" -> Characters()
        "b" -> characters.copy(bold = isOn)
        "i" -> characters.copy(italic = isOn)
        "ul", "uld", "uldb", "ulw" -> characters.copy(underline = isOn)
        "ulnone" -> characters.copy(underline = false)
        "strike", "striked" -> characters.copy(strike = isOn)
        "scaps" -> characters.copy(smallCaps = isOn)
        "v" -> characters.copy(hidden = isOn)
        "super", "sub" -> characters.copy(raised = if (isOn) word else "")
        "nosupersub" -> characters.copy(raised = "")
        "fs" -> characters.copy(size = value ?: 24)
        else -> characters
    }
}
