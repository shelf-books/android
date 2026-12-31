// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.parser.Parser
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
    mark { background-color: #ffee88 }
    mbp|pagebreak { display: block; page-break-before: always }
"""
internal const val MARKER_ATTRIBUTE = "data-marker"
internal const val NOTE_ATTRIBUTE = "data-note"
private const val IMPORTANT = "!important"
private const val DEFAULT_WEIGHT = -1
private const val IMPORTANT_WEIGHT = 1_000_000
internal const val LIST_LEVELS = 9
private val LEVEL_NUMBER = Regex("%([1-9])")
private const val MARKER_MARGIN = 1.5f
private const val MAX_SPAN = 100
private const val LONGEST_WORD = 14
private const val LONGEST_CELL = 40
private const val LETTER_WIDTH = 0.62f

// Capitals in the line would overlap the lines above them.
private val INLINE_SCALE = 0.5f..1.3f
private val TEXT_SCALE = 0.4f..4f
private val COMMENT = Regex("/\\*.*?\\*/|<!--|-->", RegexOption.DOT_MATCHES_ALL)
private val IMPORT = Regex("@import\\s+(?:url\\()?[\"']?([^\"')\\s;]+)[^;]*;")
private val MEDIA = Regex("@media\\s+(only\\s+)?(all|screen|amzn-kf8)\\s*")
private val COMBINATOR = Regex("[\\s>+~]+")
private val FIRST_LETTER = Regex("::?first-letter$")
private val EXTERNAL = Regex("^(https?://|mailto:)", RegexOption.IGNORE_CASE)
private val SCHEME = Regex("^[a-zA-Z][a-zA-Z0-9+.-]+:")
private val COLOR = Regex("url\\([^)]*\\)|#[0-9a-f]+|rgba?\\([^)]*\\)|[a-z]+")
private val NUMBER = Regex("[\\d.]+%?")
private val COLORS = mapOf(
    "black" to 0x000000, "silver" to 0xC0C0C0, "gray" to 0x808080, "grey" to 0x808080,
    "white" to 0xFFFFFF, "maroon" to 0x800000, "red" to 0xFF0000, "purple" to 0x800080,
    "fuchsia" to 0xFF00FF, "magenta" to 0xFF00FF, "green" to 0x008000,
    "lime" to 0x00FF00, "olive" to 0x808000, "yellow" to 0xFFFF00, "navy" to 0x000080,
    "blue" to 0x0000FF, "teal" to 0x008080, "aqua" to 0x00FFFF, "cyan" to 0x00FFFF,
    "orange" to 0xFFA500, "brown" to 0xA52A2A, "gold" to 0xFFD700, "pink" to 0xFFC0CB,
    "crimson" to 0xDC143C, "indigo" to 0x4B0082, "violet" to 0xEE82EE,
    "darkred" to 0x8B0000, "darkgreen" to 0x006400, "darkblue" to 0x00008B,
    "darkgray" to 0xA9A9A9, "darkgrey" to 0xA9A9A9, "dimgray" to 0x696969,
    "dimgrey" to 0x696969, "lightgray" to 0xD3D3D3, "lightgrey" to 0xD3D3D3,
    "lightblue" to 0xADD8E6, "lightyellow" to 0xFFFFE0, "steelblue" to 0x4682B4,
    "royalblue" to 0x4169E1, "firebrick" to 0xB22222, "chocolate" to 0xD2691E,
    "beige" to 0xF5F5DC, "tan" to 0xD2B48C, "sienna" to 0xA0522D,
    "darkorange" to 0xFF8C00, "slategray" to 0x708090, "whitesmoke" to 0xF5F5F5,
)
private const val DARKEST = 0x40
private const val LIGHTEST = 0xF8
private val SELECTOR_KEY = Regex("#[^.:]+|\\.[^.:#]+")
private val IDS = Regex("#[\\w-]+")
private val CLASSES = Regex("\\.[\\w-]+|\\[[^\\]]*]|:[\\w-]+")
private val TYPES = Regex("(^|[\\s>+~])[a-zA-Z]")
private val LENGTH = Regex("([+-]?\\d*\\.?\\d+)([a-z]+|%)?")
private val FONT_SHORTHAND = Regex("^(.*?)([\\d.]+(?:%|[a-z]+))(?:/\\S+)?\\s+(.+)$")
private val COLOR_ATTRIBUTES =
    mapOf("color" to "color", "bgcolor" to "background-color")
private const val HEADINGS = "h1, h2, h3, h4, h5, h6"
private val HEADING = Regex("h([1-6])")
private val IMAGE_TAGS = setOf("img", "image")

// Kindle links lead to bytes, where a named span cannot end a link around it.
private val NAMED_TAGS = setOf("a", "span")
private val CELL_TAGS = setOf("td", "th")
private val ALIGNED_ELSEWHERE = setOf("img", "table", "hr")
private val PARAGRAPH_BREAKS = setOf("always", "page", "left", "right", "recto", "verso")
private val INITIAL = 1..3
private val MONOSPACE = Regex("mono(space)?\\b|courier|consolas")
private val IMAGE_NAME = Regex(
    "(image|img|picture|illustration)[\\s_-]*\\d*|\\S+\\.(jpe?g|png|gif|svg|webp)",
    RegexOption.IGNORE_CASE,
)
private val ALIASES = mapOf(
    "text-decoration-line" to "text-decoration",
    "font-variant-caps" to "font-variant",
    "list-style" to "list-style-type",
    "background" to "background-color",
    "break-before" to "page-break-before",
    "break-after" to "page-break-after",
)
private val PROPERTIES = setOf(
    "background-color", "color", "display", "float", "font-family", "font-size",
    "font-style", "font-variant", "font-weight", "list-style-type",
    "margin-bottom", "margin-left", "margin-top", "padding-left",
    "page-break-after", "page-break-before", "text-align", "text-decoration",
    "text-indent", "vertical-align", "white-space", "width",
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
    val background: Int? = null,
    val floats: Align? = null,
    val width: String = "",
)

internal class Rule(
    val evaluator: Evaluator,
    val isInitial: Boolean,
    val key: String,
    val weight: Int,
    val values: Map<String, String>,
)

private val DEFAULT_RULES by lazy {
    rulesIn(DEFAULTS).map { Rule(it.evaluator, false, it.key, DEFAULT_WEIGHT, it.values) }
}

internal fun statements(css: String) = buildList {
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

private fun ruleOf(name: String, weight: Int, values: Map<String, String>): Rule? {
    val selector = name.replace(FIRST_LETTER, "")
    // Selectors like :hover never match in a book and are refused by jsoup.
    val evaluator = runCatching { Selector.evaluatorOf(selector) }.getOrNull()
        ?: return null
    val specificity = IDS.findAll(selector).count() * 10_000 +
        CLASSES.findAll(selector).count() * 100 + TYPES.findAll(selector).count()
    val isInitial = selector != name
    return Rule(evaluator, isInitial, keyOf(selector), weight + specificity, values)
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
    private val faces = mutableSetOf<FontFace>()
    val fonts get() = faces.toList()

    fun of(body: Element, path: String = ""): StyleSheet {
        val sources = body.ownerDocument()?.select("link[rel][href], style").orEmpty()
        val rules = sources
            .filter { MEDIA.matches("@media ${it.attr("media").ifBlank { "all" }}") }
            .flatMap {
                // XHTML may escape the > of selectors, which jsoup keeps as it is.
                val css = Parser.unescapeEntities(it.data(), false)
                if (it.normalName() == "style") return@flatMap parsed(css, path)
                if (!it.attr("rel").equals("stylesheet", true)) return@flatMap emptyList()
                file(resolve(path, it.attr("href")))
            }
        return StyleSheet(rules, faces.mapTo(mutableSetOf()) { it.family })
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
        faces += fontFaces(css) { resolve(path, it) }
        return imported + rulesIn(css.replace(IMPORT, ""))
    }
}

internal class StyleSheet(
    private val own: List<Rule>,
    private val families: Set<String> = emptySet(),
) {
    private val byKey = (DEFAULT_RULES + own).filterNot { it.isInitial }
        .sortedBy { it.weight }.withIndex().groupBy { it.value.key }
    private val initials = own.filter { it.isInitial }.sortedBy { it.weight }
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
        return styleOf(values, parent, families)
    }

    /** The style of the first letter of an [element], if text flows around it. */
    fun initialOf(element: Element, parent: Style): Style? {
        val rules = initials.filter { element.`is`(it.evaluator) }.ifEmpty { return null }
        val values = buildMap { rules.forEach { putAll(it.values) } }
        return styleOf(values, parent, families).takeIf { it.floats == Align.Left }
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
        if (tag in IMAGE_TAGS) put("float", align.lowercase())
        for ((attribute, name) in COLOR_ATTRIBUTES) {
            if (element.hasAttr(attribute)) put(name, element.attr(attribute).lowercase())
        }
        if (tag in IMAGE_TAGS && element.hasAttr("width")) {
            put("width", element.attr("width"))
        }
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

/** The color of a [value], or null if it has none that this reader knows. */
internal fun colorOf(value: String): Int? =
    COLOR.findAll(value).firstNotNullOfOrNull { colorNamed(it.value) }

private fun colorNamed(name: String): Int? {
    val digits = name.removePrefix("#")
    return when {
        name.startsWith("rgb") -> {
            val parts = NUMBER.findAll(name).map { it.value }.toList()
            if (parts.size < 3 ||
                parts.getOrNull(3)?.trim('0', '.', '%') == ""
            ) {
                return null
            }
            parts.take(3).fold(0) { color, part -> color shl 8 or channelOf(part) }
        }

        digits == name -> COLORS[name]

        digits.length in 3..4 ->
            digits.take(3).map { "$it$it" }.joinToString("").toIntOrNull(16)

        else -> digits.take(6).takeIf { it.length == 6 }?.toIntOrNull(16)
    }
}

private fun channelOf(part: String): Int {
    val number = part.removeSuffix("%").toFloatOrNull() ?: 0f
    val value = if (part.endsWith("%")) number * 2.55f else number
    return value.toInt().coerceIn(0, 255)
}

private fun channels(color: Int) = listOf(color shr 16, color shr 8, color)
    .map { it and 0xFF }

// Black on white is what books call normal, and the reader has own colors for that.
private fun textColor(value: String) =
    colorOf(value)?.takeIf { color -> channels(color).any { it > DARKEST } }

private fun backgroundColor(value: String) =
    colorOf(value)?.takeIf { color -> channels(color).any { it < LIGHTEST } }

private fun styleOf(
    values: Map<String, String>,
    parent: Style,
    families: Set<String>,
): Style {
    val text = textStyle(values, parent.text, families)
    val floats = when (values["float"]) {
        "left" -> Align.Left
        "right" -> Align.Right
        "none" -> null
        else -> parent.floats
    }
    val inherited = parent.width.takeIf { parent.floats != null }.orEmpty()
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
        background = parent.background,
        floats = floats,
        // An image fills a share of its box, and only the box has a share of the page.
        width = values["width"]?.takeUnless { inherited.isNotEmpty() && it.endsWith("%") }
            ?: inherited,
    )
}

private fun textStyle(
    values: Map<String, String>,
    parent: Span,
    families: Set<String>,
): Span {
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
        font = if (family ==
            null
        ) {
            parent.font
        } else {
            fontNames(family).find(families::contains)
        },
        color = values["color"]?.takeUnless { it == "inherit" }.let {
            if (it == null) parent.color else textColor(it)
        },
        background = values["background-color"]?.let(::backgroundColor)
            ?: parent.background,
    )
}

private fun fontScale(value: String, parent: Float) = when (value) {
    "smaller" -> parent / 1.2f
    "larger" -> parent * 1.2f
    else -> FONT_SIZES[value] ?: lengthOf(value, parent, parent / 100)
}?.takeIf { it > 0 }

internal fun lengthOf(value: String, em: Float, percent: Float): Float? {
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

internal class ListLevel(val start: Int, val numeral: String, val text: String)

/** Counts the items of lists that say how a number looks but not which it is. */
internal class ListMarkers {
    private val counts = mutableMapOf<String, IntArray>()

    fun next(list: String, depth: Int, levels: List<ListLevel>): String {
        val counted = counts.getOrPut(list) { IntArray(LIST_LEVELS) }
        counted[depth]++
        counted.fill(0, depth + 1)
        val level = levels[depth]
        if (level.numeral == "bullet") return "\u2022"
        if (level.numeral == "none") return ""
        return level.text.replace(LEVEL_NUMBER) {
            val place = it.groupValues[1].toInt() - 1
            val shown = levels.getOrNull(place) ?: return@replace ""
            val count = counted[place].coerceAtLeast(1)
            numeral(shown.start + count - 1, shown.numeral)
        }.trim()
    }
}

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

private fun spanOf(cell: Element, name: String) =
    (cell.attr(name).toIntOrNull() ?: 1).coerceIn(1, MAX_SPAN)

/** The columns that each cell of a [table] covers, with the number of its row. */
private fun gridOf(table: Element) = buildMap {
    val taken = mutableSetOf<Pair<Int, Int>>()
    val rows = table.select("tr").filter { it.closest("table") === table }
    rows.forEachIndexed { row, line ->
        for (cell in line.children().filter { it.normalName() in CELL_TAGS }) {
            val first = generateSequence(0) { it + 1 }.first { row to it !in taken }
            val columns = first until first + spanOf(cell, "colspan")
            repeat(spanOf(cell, "rowspan")) { below ->
                taken += columns.map { row + below to it }
            }
            put(cell, row to columns)
        }
    }
}

private fun cellsOf(table: Element, firstRow: Int): Map<Element, Cell> {
    val grid = gridOf(table)
    val count = grid.values.maxOfOrNull { (_, columns) -> columns.last + 1 } ?: 0
    if (count < 2) return emptyMap()
    val words = FloatArray(count) { 1f }
    val lengths = FloatArray(count) { 1f }
    for ((cell, place) in grid.entries.filter { it.value.second.count() == 1 }) {
        val column = place.second.first
        val text = cell.text()
        val word = text.split(' ').maxOf { it.length }.coerceAtMost(LONGEST_WORD)
        words[column] = maxOf(words[column], word.toFloat())
        lengths[column] =
            maxOf(lengths[column], text.length.coerceAtMost(LONGEST_CELL).toFloat())
    }
    val spaced = words.map { it + 2 }
    val needs = spaced.sum() * LETTER_WIDTH
    return grid.mapValues { (_, place) ->
        val (row, columns) = place
        val shares = shareOf(spaced, columns)
        Cell(firstRow + row, shares, shareOf(lengths.toList(), columns), needs)
    }
}

private fun shareOf(widths: List<Float>, columns: IntRange) = Column(
    widths.take(columns.first).sum() / widths.sum(),
    widths.slice(columns).sum() / widths.sum(),
)

class Extent(val block: Block, val start: Int, val end: Int)

internal class HtmlReader(
    private val imagePath: (String) -> String?,
    private val styles: StyleSheet = StyleSheet(emptyList()),
    private val anchors: Set<String> = emptySet(),
    private val voiced: Set<String> = emptySet(),
    private val path: String = "",
    private val noteOf: (Element) -> String? = { null },
) {
    val blocks = mutableListOf<Block>()
    val marks = mutableMapOf<String, Int>()
    private val ranges = mutableMapOf<String, Pair<Place, Place>>()
    private val text = StringBuilder()
    private val spans = mutableListOf<Span>()
    private val notes = mutableListOf<Note>()
    private val links = mutableListOf<TextLink>()
    private var ids = mutableListOf(path)
    private var lastIds = ids
    private val textRanges = mutableListOf<Triple<TextNode, Place, Place>>()
    private var next = BlockStyle()
    private var initial: Span? = null
    private val cells = mutableMapOf<Element, Cell>()
    private var cell: Cell? = null
    private var rows = 0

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
        val whole = styles.styleOf(root, Style())
        val style = whole.copy(margin = 0f, text = whole.text.copy(background = null))
        val parent = Parent(root, style, heading = 0)
        root.childNodes().forEach { visit(it, parent, style) }
        flush(parent)
        lastIds.addAll(ids)
    }

    private fun takeIds() = ids.also {
        lastIds = it
        ids = mutableListOf()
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
        if (node.isBlock) flush(parent)
        val start = here
        visitElement(node, parent, style)
        ranges.putIfAbsent(node.id(), start to here)
    }

    private fun visitElement(node: Element, parent: Parent, inherited: Style) {
        val style = styles.styleOf(node, inherited)
        val tag = node.normalName()
        val hidden = isHidden(node, style)
        val marked = if (hidden) node.select("[id]") else listOf(node)
        marked.map { it.id() }.filter { it in anchors }
            .forEach { marks.putIfAbsent(it, blocks.size) }
        if (hidden) return marked.forEach(::mark)
        if (isBlock(node, style)) flush(parent)
        mark(node)
        when {
            tag == "br" -> if (text.isNotEmpty()) text.append('\n')

            tag in IMAGE_TAGS -> addImage(node, parent, style)

            tag == "aside" && "footnote" in node.attr("epub:type") -> Unit

            tag == "hr" -> {
                flush(parent)
                next = next.copy(ruled = true, gap = maxOf(next.gap, style.above))
            }

            isBlock(node, style) -> readBlock(node, parent, boxed(style))

            else -> readInline(node, parent, style, inherited.floats == null)
        }
    }

    /** Fills the whole box of a block, not only its letters. */
    private fun boxed(style: Style) = style.copy(
        background = style.text.background ?: style.background,
        text = style.text.copy(background = null),
    )

    // Kindle books hide headings that only name the chapter.
    private fun isHidden(node: Element, style: Style) =
        style.display == "none" && node.select(HEADINGS).isEmpty()

    private fun mark(node: Element) {
        val id = node.id()
            .ifEmpty { if (node.normalName() in NAMED_TAGS) node.attr("name") else "" }
        if (id.isNotEmpty()) ids += "$path#$id"
    }

    private fun isBlock(node: Element, style: Style) = when (style.display) {
        "inline" -> false

        "block", "list-item" ->
            node.isBlock || (node.normalName() != "a" && style.floats == null)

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
        if (tag == "table" && cell == null) {
            cells += cellsOf(node, rows)
            rows += node.select("tr").size
        }
        val outer = cell
        cell = cells[node] ?: outer
        styles.initialOf(node, style)?.let { initial = it.text }
        node.childNodes().forEach { visit(it, inner, style) }
        flush(inner)
        initial = null
        cell = outer
        next = next.copy(
            gap = maxOf(next.gap, style.below),
            opensPage = next.opensPage || style.breaksAfter,
            marker = if (marker.isEmpty()) next.marker else "",
        )
    }

    private fun readInline(
        node: Element,
        parent: Parent,
        style: Style,
        startsFloat: Boolean,
    ) {
        val start = text.length
        node.childNodes().forEach { visit(it, parent, style) }
        val end = text.length
        if (start == 0 && startsFloat && style.floats == Align.Left && end in INITIAL) {
            next = next.copy(initial = end)
        }
        if (node.normalName() != "a" || end <= start) return
        val note = noteOf(node)
        if (note != null) {
            notes += Note(start, end, note)
        } else {
            linkOf(node)?.let { links += TextLink(start, end, it) }
        }
    }

    private fun linkOf(node: Element): String? {
        val address = node.attr("href").trim()
        return when {
            address.isEmpty() -> null
            EXTERNAL.containsMatchIn(address) -> address
            SCHEME.containsMatchIn(address) -> null
            address.startsWith("#") -> path + address
            else -> target(path, address)
        }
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
        val atBreak = text.isEmpty() || text.last() in " \n"
        return if (atBreak) collapsed.trimStart() else collapsed
    }

    private fun addImage(element: Element, parent: Parent, style: Style) {
        val source = element.attr("src")
            .ifEmpty { element.attr("xlink:href").ifEmpty { element.attr("href") } }
        val path = imagePath(source) ?: return
        flush(parent)
        blocks += Block(
            "",
            image = path,
            imageTitle = imageTitle(element, parent),
            style = BlockStyle(cell = cell, floats = style.floats, width = style.width),
            ids = takeIds(),
        )
        next = BlockStyle()
    }

    /** Marks the first letter, together with the quotation marks before it. */
    private fun startWithInitial(content: String) {
        val look = initial ?: return
        val length = content.indexOfFirst(Char::isLetterOrDigit) + 1
        initial = null
        if (length !in INITIAL) return
        next = next.copy(initial = length)
        val rest = spans.map { it.copy(start = maxOf(it.start, length)) }
            .filter { it.start < it.end }
        spans.clear()
        spans += look.copy(start = 0, end = length)
        spans += rest
    }

    private fun imageTitle(image: Element, parent: Parent): String {
        if (parent.heading == 0 || parent.element.hasText()) return ""
        return image.attr("alt").trim().takeUnless(IMAGE_NAME::matches).orEmpty()
    }

    private fun flush(parent: Parent) {
        val content = text.trimEnd().toString()
        startWithInitial(content)
        val kept = spans.filter { it.start < content.length }
            .map { it.copy(end = minOf(it.end, content.length)) }
        val linked = notes.filter { it.start < content.length }
            .map { it.copy(end = minOf(it.end, content.length)) }
        val linking = links.filter { it.start < content.length }
            .map { it.copy(end = minOf(it.end, content.length)) }
        text.clear()
        spans.clear()
        notes.clear()
        links.clear()
        if (content.isEmpty()) return
        val scale = mainScale(kept)
        val style = parent.style
        val align = style.align.takeUnless { parent.heading == 0 && it == Align.Left }
        blocks += Block(
            content,
            parent.heading,
            align = align ?: Align.Center.takeIf { parent.heading > 0 },
            spans = kept
                .map {
                    val range = if (it.end <= next.initial) TEXT_SCALE else INLINE_SCALE
                    it.copy(scale = (it.scale / scale).coerceIn(range))
                }
                .filter { it != Span(it.start, it.end) },
            notes = linked,
            style = next.copy(
                scale = scale,
                indent = style.indent,
                margin = maxOf(
                    style.margin,
                    if (next.marker.isEmpty()) 0f else MARKER_MARGIN,
                ),
                background = style.background,
                cell = cell,
            ),
            links = linking,
            ids = takeIds(),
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
    return HtmlReader(imagePath, sheets.of(root, path), path = path, noteOf = notes)
        .apply { read(root) }.blocks
        .ifEmpty { plainBlocks(root.wholeText()) }
}
