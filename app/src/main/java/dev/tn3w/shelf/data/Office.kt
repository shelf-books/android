// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import org.jsoup.nodes.Element
import org.jsoup.nodes.TextNode
import java.io.File
import java.util.Base64

private const val DOCUMENT = "word/document.xml"
private const val PAGE_BREAK = "page-break-before:always;"
private val SWITCHED_OFF = setOf("0", "false", "none", "off")
private val DOCX_HEADING = Regex("heading\\s*(\\d)")
private val DOCX_TABLE = mapOf("w:tbl" to "table", "w:tr" to "tr", "w:tc" to "td")
private val DOCX_NUMERALS = mapOf(
    "lowerLetter" to "lower-alpha", "upperLetter" to "upper-alpha",
    "lowerRoman" to "lower-roman", "upperRoman" to "upper-roman",
    "bullet" to "bullet", "none" to "none",
)
private val ODT_BLOCKS = mapOf(
    "table:table" to "table", "table:table-row" to "tr", "table:table-cell" to "td",
    "text:list-item" to "li",
)
private val ODT_NUMERALS = mapOf(
    "a" to "lower-alpha", "A" to "upper-alpha", "i" to "lower-roman",
    "I" to "upper-roman", "1" to "decimal",
)
private val ODT_SKIPPED = setOf(
    "office:annotation", "text:tracked-changes", "table:covered-table-cell",
    "text:sequence-decls", "office:forms", "svg:title", "svg:desc",
)

internal fun headingTag(level: Int) = if (level > 0) "h${level.coerceAtMost(6)}" else "p"

internal fun Element.appendNote(mark: String, note: String) {
    appendElement("sup").appendElement("a").attr(NOTE_ATTRIBUTE, note).text(mark)
}

private fun Element.value(tag: String) = selectFirst("> $tag")?.attr("w:val")

internal fun readDocx(book: ZipBook): TextDocument {
    val body = DocxReader(book).read()
    return byHeadings(htmlBlocks(body) { it.takeIf(book::has) }, resources = book)
}

private class DocxReader(private val book: ZipBook) {
    private val styleSheet = book.xml("word/styles.xml")
    private val styles =
        styleSheet?.select("w|style").orEmpty().associateBy { it.attr("w:styleId") }
    private val ordinary = styles.values.firstOrNull {
        it.attr("w:type") == "paragraph" && it.isOn("w:default")
    }?.attr("w:styleId").orEmpty()
    private val numbering = book.xml("word/numbering.xml")
    private val lists = numbering?.select("w|num").orEmpty()
        .associate { it.attr("w:numId") to it.value("w|abstractNumId") }
    private val levels = numbering?.select("w|abstractNum").orEmpty()
        .associate { it.attr("w:abstractNumId") to it.select("> w|lvl") }
    private val numerals = levels.mapValues { (_, list) -> list.map(::listLevel) }
    private val markers = ListMarkers()
    private val links = book.xml("word/_rels/document.xml.rels")
        ?.select("Relationship").orEmpty()
        .associate { it.attr("Id") to linked(it) }
    private val notes = listOf("footnote", "endnote").associate { kind ->
        "w:${kind}Reference" to book.xml("word/${kind}s.xml")?.select("w|$kind").orEmpty()
            .associate { it.attr("w:id") to noteText(it) }
    }
    private val styleValues = mutableMapOf<String, String>()
    private var noteCount = 0

    fun read(): Element {
        val document = checkNotNull(book.xml(DOCUMENT)?.selectFirst("w|body"))
        document.select("mc|Fallback").remove()
        val defaults = styleSheet?.selectFirst("w|docDefaults w|rPr")
        return Element("body").attr("style", runCss(defaults))
            .also { addBlocks(document, it) }
    }

    private fun linked(relation: Element) = relation.attr("Target").let {
        if (relation.attr("TargetMode") == "External") it else resolvePath(DOCUMENT, it)
    }

    private fun listLevel(level: Element) = ListLevel(
        level.value("w|start")?.toIntOrNull() ?: 1,
        DOCX_NUMERALS[level.value("w|numFmt")] ?: "decimal",
        level.value("w|lvlText").orEmpty(),
    )

    private fun noteText(note: Element) = note.select("w|p").joinToString(" ") {
        it.select("w|t").joinToString("") { text -> text.wholeText() }.trim()
    }

    private fun addBlocks(source: Element, target: Element) {
        for (child in source.children()) {
            val tag = DOCX_TABLE[child.tagName()]
            when {
                child.tagName() == "w:p" -> addParagraph(child, target)
                tag != null -> addBlocks(child, target.appendElement(tag).spanning(child))
                else -> addBlocks(child, target)
            }
        }
    }

    private fun Element.spanning(cell: Element) = attr(
        "colspan",
        cell.selectFirst("> w|tcPr > w|gridSpan")?.attr("w:val").orEmpty(),
    )

    private fun addParagraph(paragraph: Element, target: Element) {
        val boxes = paragraph.select("w|txbxContent").onEach { it.remove() }
        val properties = paragraph.selectFirst("> w|pPr")
        val id = properties?.value("w|pStyle") ?: ordinary
        val level = headingLevel(id, properties)
        val block = target.appendElement(headingTag(level))
        val (marker, listCss) = listItem(id, properties)
        if (marker.isNotEmpty()) block.attr(MARKER_ATTRIBUTE, marker)
        block.attr("style", cssOf(id) + listCss + paragraphCss(properties))
        for (part in paragraph.select("w|r, w|bookmarkStart")) {
            if (part.tagName() == "w:r") {
                addRun(part, block)
            } else {
                block.appendElement("a").attr("name", part.attr("w:name"))
            }
        }
        boxes.forEach { addBlocks(it, target) }
    }

    private fun addRun(run: Element, block: Element) {
        val properties = run.selectFirst("> w|rPr")
        val css = cssOf(properties?.value("w|rStyle").orEmpty()) + runCss(properties)
        val target = linkAround(run, block).appendElement("span").attr("style", css)
        for (part in run.children()) {
            when (part.tagName()) {
                "w:t" -> target.appendText(part.wholeText())
                "w:tab" -> target.appendText(" ")
                "w:noBreakHyphen" -> target.appendText("\u2011")
                "w:cr" -> target.appendElement("br")
                "w:br" -> addBreak(part, target, block)
                in notes -> addNote(part, target)
            }
        }
        run.select("a|blip, v|imagedata")
            .mapNotNull { links[it.attr("r:embed").ifEmpty { it.attr("r:id") }] }
            .forEach { block.appendElement("img").attr("src", it) }
    }

    private fun linkAround(run: Element, block: Element): Element {
        val link = run.closest("w|hyperlink") ?: return block
        val anchor = link.attr("w:anchor")
        val address = links[link.attr("r:id")] ?: "#$anchor"
        return block.appendElement("a").attr("href", address)
    }

    private fun addBreak(part: Element, target: Element, block: Element) {
        if (part.attr("w:type") != "page") {
            target.appendElement("br")
            return
        }
        target.appendText(" ")
        val side = if (block.hasText()) "after" else "before"
        block.attr("style", "${block.attr("style")}page-break-$side:always;")
    }

    private fun addNote(reference: Element, target: Element) {
        val text = notes.getValue(reference.tagName())[reference.attr("w:id")] ?: return
        target.appendNote("${++noteCount}", text)
    }

    /** The marker of a list item and the indent its list gives it. */
    private fun listItem(style: String, own: Element?): Pair<String, String> {
        val sources = listOfNotNull(own) + styleChain(style).mapNotNull {
            it.selectFirst("> w|pPr")
        }
        val item = sources.firstNotNullOfOrNull { it.selectFirst("> w|numPr") }
            ?: return "" to ""
        val list = lists[item.value("w|numId")] ?: return "" to ""
        val depth = item.value("w|ilvl")?.toIntOrNull() ?: 0
        val level = levels[list]?.take(LIST_LEVELS)?.getOrNull(depth) ?: return "" to ""
        val css = paragraphCss(level.selectFirst("> w|pPr"))
        return markers.next(list, depth, numerals.getValue(list)) to css
    }

    private fun styleChain(id: String) =
        generateSequence(styles[id]) { styles[it.value("w|basedOn")] }.take(styles.size)

    private fun cssOf(style: String) = styleValues.getOrPut(style) {
        styleChain(style).toList().asReversed().joinToString("") {
            paragraphCss(it.selectFirst("> w|pPr")) + runCss(it.selectFirst("> w|rPr"))
        }
    }

    private fun headingLevel(style: String, own: Element?): Int {
        outlineLevel(own)?.let { return it }
        val named = styleChain(style).firstNotNullOfOrNull {
            val name = it.value("w|name").orEmpty().lowercase()
            outlineLevel(it.selectFirst("> w|pPr")) ?: namedLevel(name)
        }
        return named ?: namedLevel(style.lowercase()) ?: 0
    }

    private fun outlineLevel(properties: Element?) =
        properties?.value("w|outlineLvl")?.toIntOrNull()
            ?.let { if (it < LIST_LEVELS) it + 1 else 0 }

    private fun namedLevel(name: String) =
        if (name == "title") 1 else DOCX_HEADING.find(name)?.groupValues?.get(1)?.toInt()
}

private fun Element.isOn(attribute: String) = attr(attribute) !in SWITCHED_OFF + ""

private fun points(value: String, parts: Int = 20) =
    value.toFloatOrNull()?.let { "${it / parts}pt" } ?: "0"

private fun paragraphCss(properties: Element?) = buildString {
    for (property in properties?.children().orEmpty()) {
        when (property.tagName()) {
            "w:jc" -> append("text-align:${alignment(property.attr("w:val"))};")

            "w:pageBreakBefore" ->
                if (property.attr("w:val") !in SWITCHED_OFF) append(PAGE_BREAK)

            "w:ind" -> append(indentCss(property))

            "w:spacing" -> for ((name, side) in listOf(
                "before" to "top",
                "after" to "bottom",
            )) {
                val space = property.attr("w:$name")
                if (space.isNotEmpty()) append("margin-$side:${points(space)};")
            }
        }
    }
}

private fun alignment(value: String) = if (value == "both") "justify" else value

private fun indentCss(indent: Element) = buildString {
    val left = indent.attr("w:left").ifEmpty { indent.attr("w:start") }
    if (left.isNotEmpty()) append("margin-left:${points(left)};")
    val first = indent.attr("w:firstLine")
    val hanging = indent.attr("w:hanging")
    if (first.isNotEmpty()) append("text-indent:${points(first)};")
    if (hanging.isNotEmpty()) append("text-indent:${points("-$hanging")};")
}

private fun runCss(properties: Element?) = buildString {
    for (property in properties?.children().orEmpty()) {
        val value = property.attr("w:val")
        val isOn = value !in SWITCHED_OFF
        when (property.tagName()) {
            "w:b" -> append(if (isOn) "font-weight:bold;" else "font-weight:normal;")
            "w:i" -> append(if (isOn) "font-style:italic;" else "font-style:normal;")
            "w:u" -> if (isOn) append("text-decoration:underline;")
            "w:strike", "w:dstrike" -> if (isOn) append("text-decoration:line-through;")
            "w:smallCaps" -> if (isOn) append("font-variant:small-caps;")
            "w:vanish" -> if (isOn) append("display:none;")
            "w:sz" -> append("font-size:${points(value, 2)};")
            "w:rFonts" -> append(fontCss(property.attr("w:ascii")))
            "w:color" -> append(colorCss("color", value))
            "w:highlight" -> append("background-color:$value;")
            "w:shd" -> append(colorCss("background-color", property.attr("w:fill")))
            "w:vertAlign" -> append(raisedCss(value.removeSuffix("script")))
        }
    }
}

private fun colorCss(property: String, value: String) =
    if (value.length == 6) "$property:#$value;" else ""

private fun fontCss(name: String) = if (name.isEmpty()) "" else "font-family:$name;"

internal fun raisedCss(side: String) =
    if (side == "super" || side == "sub") "vertical-align:$side;font-size:75%;" else ""

internal fun readOpenDocument(book: ZipBook): TextDocument {
    val content = checkNotNull(book.xml("content.xml"))
    val body = OdtReader(listOfNotNull(book.xml("styles.xml"), content)).read(content)
    return byHeadings(htmlBlocks(body) { it.takeIf(book::has) }, resources = book)
}

internal fun readFlatOpenDocument(file: File): TextDocument {
    val document = parseXml(file.inputStream())
    val images = document.select("draw|image > office|binary-data")
        .mapIndexed { index, data ->
            data.parent()?.attr("xlink:href", "$index")
            data.remove()
            "$index" to data.text()
        }.toMap()
    val body = OdtReader(listOf(document)).read(document)
    val blocks = htmlBlocks(body) { it.takeIf(images::containsKey) }
    return byHeadings(blocks) { images[it]?.let(Base64.getMimeDecoder()::decode) }
}

private class OdtReader(sources: List<Element>) {
    private val styles = sources.flatMap { it.select("style|style") }
        .associateBy { it.attr("style:family") to it.attr("style:name") }
    private val lists = sources.flatMap { it.select("text|list-style") }
        .associateBy { it.attr("style:name") }
    private val styleValues = mutableMapOf<Pair<String, String>, String>()

    fun read(document: Element): Element {
        val content = document.selectFirst("office|text") ?: document
        return Element("body").also { addAll(content, it, "", 0) }
    }

    private fun addAll(source: Element, target: Element, list: String, depth: Int) {
        for (node in source.childNodes()) {
            if (node is TextNode && target.normalName() != "body") {
                target.appendText(node.wholeText)
            }
            if (node is Element) add(node, target, list, depth)
        }
    }

    private fun add(source: Element, target: Element, list: String, depth: Int) {
        when (source.tagName()) {
            in ODT_SKIPPED -> Unit

            "text:s", "text:tab" -> target.appendText(" ")

            "text:line-break" -> target.appendElement("br")

            "text:note" -> addNote(source, target)

            "text:list" -> addList(source, target, list, depth)

            "text:bookmark", "text:bookmark-start" ->
                target.appendElement("a").attr("name", source.attr("text:name"))

            "draw:image" ->
                target.appendElement("img").attr("src", source.attr("xlink:href"))

            else -> addAll(source, innerOf(source, target), list, depth)
        }
    }

    private fun innerOf(source: Element, target: Element) = when (source.tagName()) {
        "text:p" -> styled(target, "p", "paragraph", source)

        "text:h" -> styled(target, headingTag(outlineLevel(source)), "paragraph", source)

        "text:span" -> styled(target, "span", "text", source)

        "text:a" -> target.appendElement("a").attr("href", source.attr("xlink:href"))

        else -> ODT_BLOCKS[source.tagName()]?.let(target::appendElement)
            ?.attr("colspan", source.attr("table:number-columns-spanned")) ?: target
    }

    private fun outlineLevel(heading: Element) =
        heading.attr("text:outline-level").toIntOrNull() ?: 1

    private fun styled(target: Element, tag: String, family: String, source: Element) =
        target.appendElement(tag)
            .attr("style", cssOf(family to source.attr("text:style-name")))

    private fun addNote(note: Element, target: Element) {
        val text = note.selectFirst("text|note-body")?.text().orEmpty()
        target.appendNote(note.selectFirst("text|note-citation")?.text().orEmpty(), text)
    }

    private fun addList(source: Element, target: Element, outer: String, depth: Int) {
        val list = source.attr("text:style-name").ifEmpty { outer }
        val level = lists[list]?.children()
            ?.firstOrNull { it.attr("text:level") == "${depth + 1}" }
        val bullet = when (level?.tagName()) {
            "text:list-level-style-bullet" -> "disc"

            "text:list-level-style-number" ->
                ODT_NUMERALS[level.attr("style:num-format")] ?: "none"

            else -> "none"
        }
        val inner = target.appendElement("ol").attr("style", "list-style-type:$bullet")
        val start = level?.attr("text:start-value").orEmpty()
        if (start.isNotEmpty()) inner.attr("start", start)
        addAll(source, inner, list, depth + 1)
    }

    private fun cssOf(style: Pair<String, String>): String = styleValues.getOrPut(style) {
        generateSequence(styles[style]) {
            styles[style.first to it.attr("style:parent-style-name")]
        }.take(styles.size).toList().asReversed().joinToString("", transform = ::ownCss)
    }

    private fun ownCss(style: Element) =
        style.select("> style|text-properties, > style|paragraph-properties")
            .flatMap { it.attributes() }
            .joinToString("") { (name, value) -> openDocumentCss(name, value) }
}

private fun openDocumentCss(name: String, value: String) = when (name) {
    "style:text-underline-style" -> lineCss("underline", value)

    "style:text-line-through-style" -> lineCss("line-through", value)

    "style:font-name" -> fontCss(value)

    "style:text-position" -> {
        val side = value.substringBefore(' ')
        val share = side.removeSuffix("%").toFloatOrNull() ?: 0f
        raisedCss(
            if (share > 0) {
                "super"
            } else if (share < 0) {
                "sub"
            } else {
                side
            },
        )
    }

    "text:display" -> if (value == "none") "display:none;" else ""

    else -> if (name.startsWith("fo:")) "${name.removePrefix("fo:")}:$value;" else ""
}

private fun lineCss(line: String, value: String) =
    if (value == "none") "" else "text-decoration:$line;"
