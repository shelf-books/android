// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.select.Evaluator
import org.jsoup.select.Selector

private const val DEFAULTS = """
    b, strong, th { font-weight: bold }
    i, em, cite, dfn, var, address { font-style: italic }
    u, ins { text-decoration: underline }
    s, strike, del { text-decoration: line-through }
    code, kbd, samp, tt, pre { font-family: monospace; font-size: 90% }
    pre code, pre kbd, pre samp, pre tt { font-size: 100% }
    pre { white-space: pre; text-indent: 0 }
    small { font-size: 85% }
    big { font-size: 120% }
    sup, rt { vertical-align: super; font-size: 75% }
    sub { vertical-align: sub; font-size: 75% }
    center { text-align: center }
    blockquote, dd { margin-left: 1.5em }
    ul, ol { padding-left: 1.5em; list-style-type: disc }
    ul ul { list-style-type: circle }
    ol { list-style-type: decimal }
    li, dt, dd, tr { text-indent: 0 }
    hr { margin: 1em 0 }
    rp, [hidden] { display: none }
    mbp|pagebreak { display: block; page-break-before: always }
"""
internal const val MARKER_ATTRIBUTE = "data-marker"
internal const val NOTE_ATTRIBUTE = "data-note"
private const val IMPORTANT = "!important"
private const val DEFAULT_WEIGHT = -1
private const val IMPORTANT_WEIGHT = 1_000_000
private const val COLUMN_GAP = "\u2003"
private const val ROW_LENGTH = 80
private const val MARKER_MARGIN = 1.5f

// Drop capitals would overlap the lines above them.
private val INLINE_SCALE = 0.5f..1.3f
private val TEXT_SCALE = 0.4f..4f
private val COMMENT = Regex("/\\*.*?\\*/|<!--|-->", RegexOption.DOT_MATCHES_ALL)
private val IMPORT = Regex("@import\\s+(?:url\\()?[\"']?([^\"')\\s;]+)[^;]*;")
private val MEDIA = Regex("@media\\s+(only\\s+)?(all|screen|amzn-kf8)\\s*")
private val COMBINATOR = Regex("[\\s>+~]+")
private val SELECTOR_KEY = Regex("#[^.:]+|\\.[^.:#]+")
private val IDS = Regex("#[\\w-]+")
private val CLASSES = Regex("\\.[\\w-]+|\\[[^\\]]*]|:[\\w-]+")
private val TYPES = Regex("(^|[\\s>+~])[a-zA-Z]")
private val LENGTH = Regex("([+-]?\\d*\\.?\\d+)([a-z]+|%)?")
private val FONT_SHORTHAND = Regex("^(.*?)([\\d.]+(?:%|[a-z]+))(?:/\\S+)?\\s+(.+)$")
private const val HEADINGS = "h1, h2, h3, h4, h5, h6"
private val HEADING = Regex("h([1-6])")
private val IMAGE_TAGS = setOf("img", "image")
private val CELL_TAGS = setOf("td", "th")
private val ALIGNED_ELSEWHERE = setOf("img", "table", "hr")
private val PARAGRAPH_BREAKS = setOf("always", "page", "left", "right", "recto", "verso")
private val MONOSPACE = Regex("mono|courier|consolas")
private val IMAGE_NAME = Regex(
    "(image|img|picture|illustration)[\\s_-]*\\d*|\\S+\\.(jpe?g|png|gif|svg|webp)",
    RegexOption.IGNORE_CASE,
)
private val ALIASES = mapOf(
    "text-decoration-line" to "text-decoration",
    "font-variant-caps" to "font-variant",
    "list-style" to "list-style-type",
    "break-before" to "page-break-before",
    "break-after" to "page-break-after",
)
private val PROPERTIES = setOf(
    "display", "font-family", "font-size", "font-style", "font-variant", "font-weight",
    "list-style-type", "margin-bottom", "margin-left", "margin-top", "padding-left",
    "page-break-after", "page-break-before", "text-align", "text-decoration",
    "text-indent", "vertical-align", "white-space",
)
private val UNITS = mapOf(
    "rem" to 1f, "px" to 1 / 16f, "pt" to 1 / 12f, "pc" to 1f, "in" to 6f,
    "cm" to 2.36f, "mm" to 0.236f,
)
private val FONT_SIZES = mapOf(
    "xx-small" to 0.6f, "x-small" to 0.75f, "small" to 0.89f, "medium" to 1f,
    "large" to 1.2f, "x-large" to 1.5f, "xx-large" to 2f,
)
private val NUMBERED_SIZES = listOf(0.63f, 0.82f, 1f, 1.13f, 1.5f, 2f, 3f)
private val ROMAN = listOf(
    1000 to "m", 900 to "cm", 500 to "d", 400 to "cd", 100 to "c", 90 to "xc",
    50 to "l", 40 to "xl", 10 to "x", 9 to "ix", 5 to "v", 4 to "iv", 1 to "i",
)

/** Lengths are in ems of a text with scale 1. */
internal data class Style(
    val text: Span = Span(0, 0),
    val align: Align? = null,
    val indent: Float? = null,
    val margin: Float = 0f,
    val bullet: String = "disc",
    val preserved: Boolean = false,
    val display: String? = null,
    val above: Float = 0f,
    val below: Float = 0f,
    val breaksBefore: Boolean = false,
    val breaksAfter: Boolean = false,
)

internal class Rule(
    val evaluator: Evaluator,
    val key: String,
    val weight: Int,
    val values: Map<String, String>,
)

private val DEFAULT_RULES by lazy {
    rulesIn(DEFAULTS).map { Rule(it.evaluator, it.key, DEFAULT_WEIGHT, it.values) }
}

private fun statements(css: String) = buildList {
    var depth = 0
    var start = 0
    var open = 0
    css.forEachIndexed { index, character ->
        if (character == '{' && depth++ == 0) open = index
        if (character != '}' || depth == 0 || --depth > 0) return@forEachIndexed
        val name = css.substring(start, open).substringAfterLast(';').trim()
        add(name to css.substring(open + 1, index))
        start = index + 1
    }
}

private fun rulesIn(css: String): List<Rule> = statements(css).flatMap { (name, body) ->
    if (MEDIA.matches(name.lowercase())) return@flatMap rulesIn(body)
    if (name.startsWith("@")) return@flatMap emptyList()
    val (important, normal) = body.split(';').partition { IMPORTANT in it }
    listOf(0 to normal, IMPORTANT_WEIGHT to important).flatMap { (weight, lines) ->
        val values = declarations(lines)
        if (values.isEmpty()) return@flatMap emptyList()
        name.split(',').mapNotNull { ruleOf(it.trim(), weight, values) }
    }
}

private fun ruleOf(selector: String, weight: Int, values: Map<String, String>): Rule? {
    // Selectors like :hover never match in a book and are refused by jsoup.
    val evaluator = runCatching { Selector.evaluatorOf(selector) }.getOrNull()
        ?: return null
    val specificity = IDS.findAll(selector).count() * 10_000 +
        CLASSES.findAll(selector).count() * 100 + TYPES.findAll(selector).count()
    return Rule(evaluator, keyOf(selector), weight + specificity, values)
}

/** An id, class or tag that every element matching the [selector] has. */
private fun keyOf(selector: String): String {
    if ('(' in selector || '[' in selector) return "*"
    val last = selector.split(COMBINATOR).last().lowercase()
    SELECTOR_KEY.find(last)?.let { return it.value }
    return last.substringBefore(':').replace('|', ':').ifEmpty { "*" }
}

private fun declarations(lines: List<String>) = buildMap {
    for (line in lines) {
        val name = line.substringBefore(':').trim().lowercase()
        val value = line.substringAfter(':', "").substringBefore('!').trim().lowercase()
        if (value.isEmpty()) continue
        when (name) {
            "margin", "padding" -> putAll(sides(name, value))
            "font" -> putAll(fontValues(value))
            else -> put(ALIASES[name] ?: name, value)
        }
    }
}.filterKeys { it in PROPERTIES }

private fun sides(name: String, value: String): Map<String, String> {
    val sides = value.split(WHITESPACE)
    val top = sides.first()
    val right = sides.getOrElse(1) { top }
    return mapOf(
        "$name-top" to top,
        "$name-bottom" to sides.getOrElse(2) { top },
        "$name-left" to sides.getOrElse(3) { right },
    )
}

private fun fontValues(value: String): Map<String, String> {
    val (words, size, family) = FONT_SHORTHAND.find(value)?.destructured
        ?: return emptyMap()
    val italic = "italic" in words || "oblique" in words
    val weight = words.split(WHITESPACE)
        .firstOrNull { it == "bold" || it.toIntOrNull() != null }
    return mapOf(
        "font-style" to if (italic) "italic" else "normal",
        "font-variant" to if ("small-caps" in words) "small-caps" else "normal",
        "font-weight" to (weight ?: "normal"),
        "font-size" to size,
        "font-family" to family,
    )
}

/** Reads each style sheet of a book once, as its chapters mostly share them. */
internal class StyleSheets(
    private val resolve: (String, String) -> String = ::resolvePath,
    private val read: (String) -> String? = { null },
) {
    private val files = mutableMapOf<String, List<Rule>>()

    fun of(body: Element, path: String = ""): StyleSheet {
        val sources = body.ownerDocument()?.select("link[rel][href], style").orEmpty()
        val rules = sources
            .filter { MEDIA.matches("@media ${it.attr("media").ifBlank { "all" }}") }
            .flatMap {
                if (it.normalName() == "style") return@flatMap parsed(it.data(), path)
                if (!it.attr("rel").equals("stylesheet", true)) return@flatMap emptyList()
                file(resolve(path, it.attr("href")))
            }
        return StyleSheet(rules)
    }

    private fun file(path: String): List<Rule> {
        files[path]?.let { return it }
        // Files that import each other must not load forever.
        files[path] = emptyList()
        val css = runCatching { read(path) }.getOrNull().orEmpty()
        return parsed(css, path).also { files[path] = it }
    }

    private fun parsed(source: String, path: String): List<Rule> {
        val css = source.replace(COMMENT, " ")
        val imported = IMPORT.findAll(css)
            .flatMap { file(resolve(path, it.groupValues[1])) }.toList()
        return imported + rulesIn(css.replace(IMPORT, ""))
    }
}

internal class StyleSheet(private val own: List<Rule>) {
    private val byKey = (DEFAULT_RULES + own).sortedBy { it.weight }.withIndex()
        .groupBy { it.value.key }
    private val inline = mutableMapOf<String, Map<String, String>>()

    fun styleOf(element: Element, parent: Style): Style {
        val keys = element.classNames().map { ".${it.lowercase()}" } +
            "#${element.id().lowercase()}" + element.normalName() + "*"
        val (defaults, rules) = keys.flatMap { byKey[it].orEmpty() }
            .filter { element.`is`(it.value.evaluator) }
            .sortedBy { it.index }
            .map { it.value }
            .partition { it.weight == DEFAULT_WEIGHT }
        val values = buildMap {
            defaults.forEach { putAll(it.values) }
            putAll(attributeValues(element))
            rules.forEach { putAll(it.values) }
            val style = element.attr("style")
            if (style.isNotEmpty()) putAll(inlineValues(style))
        }
        return styleOf(values, parent)
    }

    private fun inlineValues(style: String) =
        inline.getOrPut(style) { declarations(style.split(';')) }

    private fun attributeValues(element: Element) = buildMap {
        val tag = element.normalName()
        val isCentered = own.isEmpty() && tag != "body" && "center" in element.className()
        if (isCentered) put("text-align", "center")
        val align = element.attr("align")
        if (align.isNotEmpty() && tag !in ALIGNED_ELSEWHERE) {
            put("text-align", align.lowercase())
        }
        if (tag == "font") fontSize(element.attr("size"))?.let { put("font-size", it) }
        // Old Kindle books keep the first line indent and the space above here.
        if (tag == "p" && element.hasAttr("width")) {
            put("text-indent", element.attr("width"))
        }
        if (tag == "p" && element.hasAttr("height")) {
            put("margin-top", element.attr("height"))
        }
    }
}

private fun fontSize(size: String): String? {
    val number = size.toIntOrNull() ?: return null
    val isRelative = size.startsWith("+") || size.startsWith("-")
    val index = if (isRelative) number + 2 else number - 1
    return "${NUMBERED_SIZES[index.coerceIn(NUMBERED_SIZES.indices)]}rem"
}

private fun styleOf(values: Map<String, String>, parent: Style): Style {
    val text = textStyle(values, parent.text)
    fun length(name: String) = values[name]?.let { lengthOf(it, text.scale, 0.2f) } ?: 0f
    val indent = values["text-indent"]?.substringBefore(' ')
    val isBlock = values["display"] != "inline"
    return Style(
        text = text,
        align = alignOf(values["text-align"], parent.align),
        indent = indent?.let { lengthOf(it, text.scale, 0.2f) } ?: parent.indent,
        margin = if (isBlock) {
            parent.margin + length("margin-left") + length("padding-left")
        } else {
            parent.margin
        },
        bullet = values["list-style-type"] ?: parent.bullet,
        preserved = values["white-space"]?.startsWith("pre") ?: parent.preserved,
        display = values["display"],
        above = length("margin-top"),
        below = length("margin-bottom"),
        breaksBefore = values["page-break-before"] in PARAGRAPH_BREAKS,
        breaksAfter = values["page-break-after"] in PARAGRAPH_BREAKS,
    )
}

private fun textStyle(values: Map<String, String>, parent: Span): Span {
    val weight = values["font-weight"].orEmpty()
    val slant = values["font-style"].orEmpty()
    val lines = values["text-decoration"].orEmpty()
    val family = values["font-family"]?.takeUnless { it == "inherit" }
    val size = values["font-size"]?.let { fontScale(it, parent.scale) }
    return parent.copy(
        bold = when {
            weight.startsWith("bold") -> true
            weight == "normal" || weight == "lighter" -> false
            else -> weight.toIntOrNull()?.let { it >= 600 } ?: parent.bold
        },
        italic = when {
            slant.startsWith("italic") || slant.startsWith("oblique") -> true
            slant == "normal" -> false
            else -> parent.italic
        },
        underline = parent.underline || "underline" in lines,
        strike = parent.strike || "line-through" in lines,
        smallCaps = values["font-variant"]?.let { "small-caps" in it }
            ?: parent.smallCaps,
        monospace = family?.let(MONOSPACE::containsMatchIn) ?: parent.monospace,
        raised = when (values["vertical-align"]) {
            "super" -> 1
            "sub" -> -1
            "baseline" -> 0
            else -> parent.raised
        },
        scale = (size ?: parent.scale).coerceIn(TEXT_SCALE),
    )
}

private fun fontScale(value: String, parent: Float) = when (value) {
    "smaller" -> parent / 1.2f
    "larger" -> parent * 1.2f
    else -> FONT_SIZES[value] ?: lengthOf(value, parent, parent / 100)
}?.takeIf { it > 0 }

private fun lengthOf(value: String, em: Float, percent: Float): Float? {
    val (number, unit) = LENGTH.matchEntire(value)?.destructured ?: return null
    val factor = when (unit) {
        "" -> UNITS.getValue("px")
        "em" -> em
        "ex", "ch" -> em / 2
        "%" -> percent
        else -> UNITS[unit] ?: return null
    }
    return number.toFloat() * factor
}

private fun alignOf(value: String?, parent: Align?) = when {
    value == null || value == "inherit" -> parent
    value.endsWith("center") -> Align.Center
    value == "right" || value == "end" -> Align.Right
    value == "left" || value == "start" -> Align.Left
    else -> null
}

private fun markerOf(item: Element, bullet: String): String {
    val style = bullet.split(' ').firstOrNull { it != "inside" && it != "outside" }
    return when (style) {
        "none" -> ""
        "circle" -> "\u25E6"
        "square" -> "\u25AA"
        "disc", null -> "\u2022"
        else -> "${numeral(numberOf(item), style)}."
    }
}

private fun numberOf(item: Element): Int {
    val list = item.parent() ?: return 1
    val first = (list.attr("start").toIntOrNull() ?: 1) - 1
    val before = list.children().takeWhile { it !== item }
        .filter { it.normalName() == "li" }
        .fold(first, ::numberAfter)
    return numberAfter(before, item)
}

private fun numberAfter(last: Int, item: Element) =
    item.attr("value").toIntOrNull() ?: (last + 1)

internal fun numeral(number: Int, style: String): String = when {
    number !in 1..3999 -> "$number"
    style.startsWith("lower-roman") -> roman(number)
    style.startsWith("upper-roman") -> roman(number).uppercase()
    style == "lower-alpha" || style == "lower-latin" -> letters(number)
    style == "upper-alpha" || style == "upper-latin" -> letters(number).uppercase()
    else -> "$number"
}

private fun roman(number: Int): String {
    val (value, letters) = ROMAN.firstOrNull { it.first <= number } ?: return ""
    return letters + roman(number - value)
}

private fun letters(number: Int): String =
    if (number == 0) "" else letters((number - 1) / 26) + ('a' + (number - 1) % 26)

private fun collapseSpaces(text: String): String {
    val result = StringBuilder(text.length)
    var spaced = false
    for (character in text) {
        val space = character == ' ' || character in '\t'..'\r'
        if (!space) {
            result.append(character)
        } else if (!spaced) {
            result.append(' ')
        }
        spaced = space
    }
    return result.toString()
}

private fun isRow(row: Element) = row.childrenSize() > 1 &&
    row.text().length <= ROW_LENGTH &&
    row.select("img, image, br, hr").isEmpty() &&
    row.children().all { cell ->
        cell.normalName() in CELL_TAGS &&
            cell.select("*").count { it !== cell && it.isBlock } <= 1
    }

class Extent(val block: Block, val start: Int, val end: Int)

internal class HtmlReader(
    private val imagePath: (String) -> String?,
    private val styles: StyleSheet = StyleSheet(emptyList()),
    private val anchors: Set<String> = emptySet(),
    private val voiced: Set<String> = emptySet(),
    private val noteOf: (Element) -> String? = { null },
) {
    val blocks = mutableListOf<Block>()
    val marks = mutableMapOf<String, Int>()
    private val ranges = mutableMapOf<String, Pair<Place, Place>>()
    private val text = StringBuilder()
    private val spans = mutableListOf<Span>()
    private val notes = mutableListOf<Note>()
    private val textRanges = mutableListOf<Triple<TextNode, Place, Place>>()
    private var next = BlockStyle()
    private var inRow = false

    private class Place(val block: Int, val offset: Int)

    private class Parent(val element: Element, val style: Style, val heading: Int)

    private val here get() = Place(blocks.size, text.length)

    val extents
        get() = ranges.mapValues { (_, range) -> extentsOf(range.first, range.second) } +
            ("" to extentsOf(Place(0, 0), Place(blocks.size, 0)))

    val texts
        get() = textRanges.flatMap { (node, start, end) ->
            extentsOf(start, end).map { node to it }
        }

    fun read(root: Element) {
        val style = styles.styleOf(root, Style()).copy(margin = 0f)
        val parent = Parent(root, style, heading = 0)
        root.childNodes().forEach { visit(it, parent, style) }
        flush(parent)
    }

    private fun extentsOf(start: Place, end: Place) =
        (start.block..minOf(end.block, blocks.lastIndex)).map { index ->
            val length = blocks[index].text.length
            val from = if (index == start.block) start.offset else 0
            val until = if (index == end.block) end.offset else length
            Extent(blocks[index], from, minOf(until, length))
        }.filter { it.start < it.end }

    private fun visit(node: Node, parent: Parent, style: Style) {
        if (node is TextNode) return addText(node, style)
        if (node !is Element) return
        val known = node.id().isNotEmpty() && node.id() in voiced
        if (!known) return visitElement(node, parent, style)
        if (node.isBlock && !inRow) flush(parent)
        val start = here
        visitElement(node, parent, style)
        ranges.putIfAbsent(node.id(), start to here)
    }

    private fun visitElement(node: Element, parent: Parent, inherited: Style) {
        val style = styles.styleOf(node, inherited)
        val tag = node.normalName()
        if (isHidden(node, style)) return node.select("[id]").forEach(::mark)
        mark(node)
        when {
            tag == "br" -> if (text.isNotEmpty()) text.append('\n')

            tag in IMAGE_TAGS -> addImage(node, parent)

            tag == "aside" && "footnote" in node.attr("epub:type") -> Unit

            tag == "hr" -> {
                flush(parent)
                next = next.copy(ruled = true, gap = maxOf(next.gap, style.above))
            }

            isBlock(node, style) -> {
                flush(parent)
                readBlock(node, parent, style)
            }

            else -> readInline(node, parent, style)
        }
    }

    // Kindle books hide headings that only name the chapter.
    private fun isHidden(node: Element, style: Style) =
        style.display == "none" && node.select(HEADINGS).isEmpty()

    private fun mark(node: Element) {
        if (node.id() in anchors) marks.putIfAbsent(node.id(), blocks.size)
    }

    private fun isBlock(node: Element, style: Style) = !inRow && when (style.display) {
        "inline" -> false
        "block", "list-item" -> node.normalName() != "a"
        else -> node.isBlock
    }

    private fun readBlock(node: Element, parent: Parent, style: Style) {
        val tag = node.normalName()
        val level = HEADING.matchEntire(tag)?.groupValues?.get(1)?.toInt()
        val inner = Parent(node, style, level ?: parent.heading)
        next = next.copy(
            gap = maxOf(next.gap, style.above),
            opensPage = next.opensPage || style.breaksBefore,
        )
        val marker = node.attr(MARKER_ATTRIBUTE)
            .ifEmpty { if (tag == "li") markerOf(node, style.bullet) else "" }
        if (marker.isNotEmpty()) next = next.copy(marker = marker)
        if (tag == "tr" && isRow(node)) {
            inRow = true
            node.children().forEach { visit(it, inner, style) }
            inRow = false
        } else {
            node.childNodes().forEach { visit(it, inner, style) }
        }
        flush(inner)
        next = next.copy(
            gap = maxOf(next.gap, style.below),
            opensPage = next.opensPage || style.breaksAfter,
            marker = if (marker.isEmpty()) next.marker else "",
        )
    }

    private fun readInline(node: Element, parent: Parent, style: Style) {
        val tag = node.normalName()
        if (inRow && tag in CELL_TAGS && text.isNotEmpty()) text.append(COLUMN_GAP)
        val start = text.length
        node.childNodes().forEach { visit(it, parent, style) }
        if (tag != "a" || text.length <= start) return
        noteOf(node)?.let { notes += Note(start, text.length, it) }
    }

    private fun addText(node: TextNode, style: Style) {
        val start = here
        val from = text.length
        text.append(if (style.preserved) node.wholeText else normalized(node.wholeText))
        if (text.length > from) spans += style.text.copy(start = from, end = text.length)
        textRanges += Triple(node, start, here)
    }

    private fun normalized(words: String): String {
        val collapsed = collapseSpaces(words)
        val atBreak = text.isEmpty() || text.last() in " \n$COLUMN_GAP"
        return if (atBreak) collapsed.trimStart() else collapsed
    }

    private fun addImage(element: Element, parent: Parent) {
        val source = element.attr("src")
            .ifEmpty { element.attr("xlink:href").ifEmpty { element.attr("href") } }
        val path = imagePath(source) ?: return
        flush(parent)
        blocks += Block("", image = path, imageTitle = imageTitle(element, parent))
        next = BlockStyle()
    }

    private fun imageTitle(image: Element, parent: Parent): String {
        if (parent.heading == 0 || parent.element.hasText()) return ""
        return image.attr("alt").trim().takeUnless(IMAGE_NAME::matches).orEmpty()
    }

    private fun flush(parent: Parent) {
        val content = text.trimEnd().toString()
        val kept = spans.filter { it.start < content.length }
            .map { it.copy(end = minOf(it.end, content.length)) }
        val linked = notes.filter { it.start < content.length }
            .map { it.copy(end = minOf(it.end, content.length)) }
        text.clear()
        spans.clear()
        notes.clear()
        if (content.isEmpty()) return
        val scale = mainScale(kept)
        val style = parent.style
        val align = style.align.takeUnless { parent.heading == 0 && it == Align.Left }
        blocks += Block(
            content,
            parent.heading,
            align = align ?: Align.Center.takeIf { parent.heading > 0 },
            spans = kept
                .map { it.copy(scale = (it.scale / scale).coerceIn(INLINE_SCALE)) }
                .filter { it != Span(it.start, it.end) },
            notes = linked,
            style = next.copy(
                scale = scale,
                indent = style.indent,
                margin = maxOf(
                    style.margin,
                    if (next.marker.isEmpty()) 0f else MARKER_MARGIN,
                ),
            ),
        )
        next = BlockStyle()
    }
}

/** The scale of most of the text, so that a few large letters do not count. */
internal fun mainScale(spans: List<Span>) = spans.groupBy { it.scale }
    .maxByOrNull { (_, same) -> same.sumOf { it.end - it.start } }?.key ?: 1f

internal fun htmlBlocks(
    root: Element,
    sheets: StyleSheets = StyleSheets(),
    path: String = "",
    imagePath: (String) -> String? = { null },
): List<Block> {
    val notes = { link: Element ->
        link.attr(NOTE_ATTRIBUTE).ifEmpty { null }
            ?: noteOf(link, "") { file -> root.takeIf { file.isEmpty() } }
    }
    return HtmlReader(imagePath, sheets.of(root, path), noteOf = notes)
        .apply { read(root) }.blocks
        .ifEmpty { plainBlocks(root.wholeText()) }
}
