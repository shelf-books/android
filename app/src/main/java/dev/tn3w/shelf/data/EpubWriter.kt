// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import java.io.InputStream
import java.io.OutputStream
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Locale
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

const val EPUB_TYPE = "application/epub+zip"
private const val XHTML = "application/xhtml+xml"
private const val ACTIVE = "-epub-media-overlay-active"
private const val NAMESPACES = "xmlns=\"http://www.w3.org/1999/xhtml\" " +
    "xmlns:epub=\"http://www.idpf.org/2007/ops\""
private val IMAGE_TYPES = mapOf(
    "\u00FF\u00D8\u00FF" to ("image/jpeg" to "jpg"),
    "\u0089PNG" to ("image/png" to "png"),
    "GIF8" to ("image/gif" to "gif"),
    "RIFF" to ("image/webp" to "webp"),
)
const val MP3 = "audio/mpeg"
const val MP4 = "audio/mp4"
const val OPUS = "audio/ogg; codecs=opus"
private val AUDIO_TYPES = mapOf(MP3 to "mp3", MP4 to "m4a", OPUS to "opus")
private val UNPRINTABLE = Regex("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F\\uFFFE\\uFFFF]")
private val STYLE = """
    body { margin: 5%; line-height: 1.5; }
    p { margin: 0; text-indent: 1.2em; }
    .centered { text-align: center; text-indent: 0; }
    img { max-width: 100%; }
    .$ACTIVE { background-color: #ffe08a; color: #000; }
""".trimIndent()

class VoicedTrack(val type: String, val millis: Long, val open: () -> InputStream) {
    val extension get() = AUDIO_TYPES.getValue(type)
}

class VoicedBook(
    val title: String,
    val author: String,
    val language: String,
    val document: TextDocument,
    val lines: List<Line>,
    val tracks: List<VoicedTrack>,
    val cover: ByteArray? = null,
)

private class Item(
    val id: String,
    val path: String,
    val type: String,
    val extra: String = "",
)

private class Voiced(val id: String, val line: Line)

private fun escaped(text: String) = text.replace(UNPRINTABLE, "")
    .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    .replace("\"", "&quot;")

private fun clock(millis: Long) = String.format(
    Locale.ROOT, "%d:%02d:%02d.%03d",
    millis / 3_600_000, millis / 60_000 % 60, millis / 1000 % 60, millis % 1000,
)

private fun imageType(bytes: ByteArray): Pair<String, String>? {
    val head = String(bytes, 0, minOf(bytes.size, 4), Charsets.ISO_8859_1)
    return IMAGE_TYPES.entries.firstOrNull { head.startsWith(it.key) }?.value
}

private fun hexOf(color: Int) = "#%06x".format(Locale.ROOT, color)

private fun cssOf(span: Span) = buildString {
    val lines = listOfNotNull(
        "underline".takeIf { span.underline }, "line-through".takeIf { span.strike },
    )
    if (lines.isNotEmpty()) append("text-decoration:${lines.joinToString(" ")};")
    if (span.smallCaps) append("font-variant:small-caps;")
    if (span.monospace) append("font-family:monospace;")
    if (span.raised != 0) {
        append("vertical-align:${if (span.raised > 0) "super" else "sub"};")
    }
    if (span.scale != 1f) append("font-size:${span.scale}em;")
    span.color?.let { append("color:${hexOf(it)};") }
    span.background?.let { append("background-color:${hexOf(it)};") }
}

private fun cssOf(block: Block) = buildString {
    val style = block.style
    block.align?.let { append("text-align:${it.name.lowercase()};") }
    val indent = style.indent ?: if (block.align == null) null else 0f
    indent?.let { append("text-indent:${it / style.scale}em;") }
    if (style.scale != 1f) append("font-size:${style.scale}em;")
    if (style.margin != 0f) append("margin-left:${style.margin / style.scale}em;")
    if (style.gap != 0f) append("margin-top:${style.gap / style.scale}em;")
    if (style.opensPage) append("page-break-before:always;")
    style.background?.let { append("background-color:${hexOf(it)};") }
}

fun writeEpub(book: VoicedBook, output: OutputStream) =
    ZipOutputStream(output).use { EpubWriter(book, it).write() }

private class EpubWriter(private val book: VoicedBook, private val zip: ZipOutputStream) {
    private val language = escaped(book.language)
    private val items = mutableListOf<Item>()
    private val images = mutableMapOf<String, String?>()
    private val spoken = mutableMapOf<Int, Long>()
    private val trackStarts = book.tracks.runningFold(0L) { at, track ->
        at + track.millis
    }
    private val voiced = book.lines.mapIndexed { index, line -> Voiced("s$index", line) }
        .groupBy { it.line.section }

    fun write() {
        writeMimetype()
        text("META-INF/container.xml", CONTAINER)
        add(Item("css", "style.css", "text/css"), STYLE)
        book.document.sections.forEachIndexed(::writeSection)
        writeCover()
        writeNavigation()
        book.tracks.forEachIndexed { index, track ->
            val path = "audio/$index.${track.extension}"
            items += Item("audio$index", path, track.type)
            zip.setLevel(Deflater.NO_COMPRESSION)
            entry("EPUB/$path") { track.open().use { it.copyTo(zip) } }
            zip.setLevel(Deflater.DEFAULT_COMPRESSION)
        }
        text("EPUB/package.opf", packageDocument())
    }

    private fun writeMimetype() {
        val bytes = EPUB_TYPE.encodeToByteArray()
        val entry = ZipEntry("mimetype").apply {
            method = ZipEntry.STORED
            size = bytes.size.toLong()
            crc = CRC32().apply { update(bytes) }.value
        }
        zip.putNextEntry(entry)
        zip.write(bytes)
        zip.closeEntry()
    }

    private fun entry(path: String, write: () -> Unit) {
        zip.putNextEntry(ZipEntry(path))
        write()
        zip.closeEntry()
    }

    private fun text(path: String, content: String) =
        entry(path) { zip.write(content.trim().encodeToByteArray()) }

    private fun add(item: Item, content: String) {
        items += item
        text("EPUB/${item.path}", content)
    }

    private fun writeSection(section: Int, blocks: List<Block>) {
        val lines = voiced[section].orEmpty()
        val notes = mutableListOf<String>()
        val starts = blockStarts(blocks)
        val body = blocks.mapIndexed { index, block ->
            blockMarkup(block, starts[index], lines, notes)
        }.joinToString("\n")
        val asides = notes.mapIndexed { index, note ->
            "<aside epub:type=\"footnote\" id=\"n$index\"><p>${escaped(note)}</p></aside>"
        }.joinToString("\n")
        val overlay = if (lines.isEmpty()) "" else "media-overlay=\"smil$section\""
        val page = page(book.title, "$body\n$asides", "../")
        add(Item("text$section", "text/$section.xhtml", XHTML, overlay), page)
        if (lines.isNotEmpty()) writeOverlay(section, lines)
    }

    private fun page(title: String, body: String, root: String = "") = """
<?xml version="1.0" encoding="UTF-8"?>
<html $NAMESPACES lang="$language" xml:lang="$language">
<head><title>${escaped(title).ifBlank { "-" }}</title>
<link rel="stylesheet" type="text/css" href="${root}style.css"/></head>
<body>
$body
</body>
</html>
"""

    private fun blockMarkup(
        block: Block,
        start: Int,
        lines: List<Voiced>,
        notes: MutableList<String>,
    ): String {
        block.image?.let { return imageMarkup(it) }
        val tag = if (block.heading > 0) "h${block.heading.coerceAtMost(6)}" else "p"
        val style = " style=\"${cssOf(block)}\""
        val ends = start + block.text.length
        val inside = lines.filter { it.line.offset in start until ends }
        val content = StringBuilder()
        var at = 0
        for (line in inside) {
            val from = (line.line.offset - start).coerceAtLeast(at)
            val until = (from + line.line.text.length).coerceAtMost(block.text.length)
            content.append(inline(block, at, from, notes))
            content.append("<span id=\"${line.id}\">")
                .append(inline(block, from, until, notes)).append("</span>")
            at = until
        }
        content.append(inline(block, at, block.text.length, notes))
        return "<$tag$style dir=\"auto\">$content</$tag>"
    }

    private fun inline(
        block: Block,
        from: Int,
        until: Int,
        notes: MutableList<String>,
    ): String {
        val edges = block.spans.flatMap { listOf(it.start, it.end) } +
            block.notes.flatMap { listOf(it.start, it.end) }
        val cuts = (edges.filter { it in from + 1 until until } + from + until)
            .distinct().sorted()
        return cuts.zipWithNext().joinToString("") { (start, end) ->
            val spans = block.spans.filter { it.start <= start && end <= it.end }
            var text = escaped(block.text.substring(start, end)).replace("\n", "<br/>")
            val css = spans.joinToString("", transform = ::cssOf)
            if (css.isNotEmpty()) text = "<span style=\"$css\">$text</span>"
            if (spans.any(Span::italic)) text = "<i>$text</i>"
            if (spans.any(Span::bold)) text = "<b>$text</b>"
            val note = block.notes.firstOrNull { it.start <= start && end <= it.end }
                ?: return@joinToString text
            if (note.start == start) notes += note.text
            "<a epub:type=\"noteref\" href=\"#n${notes.lastIndex}\">$text</a>"
        }
    }

    private fun imageMarkup(source: String): String {
        val path = images.getOrPut(source) { writeImage(source) } ?: return ""
        return "<p class=\"centered\"><img src=\"../$path\" alt=\"\"/></p>"
    }

    private fun writeImage(source: String): String? {
        val bytes = book.document.image(source) ?: return null
        val (type, extension) = imageType(bytes) ?: return null
        val path = "images/${images.size}.$extension"
        items += Item("image${images.size}", path, type)
        entry("EPUB/$path") { zip.write(bytes) }
        return path
    }

    private fun writeCover() {
        val bytes = book.cover ?: return
        val (type, extension) = imageType(bytes) ?: return
        val path = "images/cover.$extension"
        items += Item("cover", path, type, "properties=\"cover-image\"")
        entry("EPUB/$path") { zip.write(bytes) }
    }

    private fun writeOverlay(section: Int, lines: List<Voiced>) {
        val pars = lines.map { parallel(section, it) }
        spoken[section] = lines.sumOf { lengthOf(it.line) }
        val smil = """
<?xml version="1.0" encoding="UTF-8"?>
<smil xmlns="http://www.w3.org/ns/SMIL" version="3.0">
<body>
${pars.joinToString("\n")}
</body>
</smil>
"""
        add(Item("smil$section", "smil/$section.smil", "application/smil+xml"), smil)
    }

    private fun trackAt(millis: Long) =
        trackStarts.indexOfLast { it <= millis }.coerceIn(book.tracks.indices)

    private fun endOf(line: Line): Long {
        val track = trackAt(line.millis)
        return minOf(line.end, trackStarts[track + 1]).coerceAtLeast(line.millis + 1)
    }

    private fun lengthOf(line: Line) = endOf(line) - line.millis

    private fun parallel(section: Int, voiced: Voiced): String {
        val line = voiced.line
        val track = trackAt(line.millis)
        val begin = clock(line.millis - trackStarts[track])
        val end = clock(endOf(line) - trackStarts[track])
        val audio = "../audio/$track.${book.tracks[track].extension}"
        return "<par><text src=\"../text/$section.xhtml#${voiced.id}\"/>" +
            "<audio src=\"$audio\" clipBegin=\"$begin\" clipEnd=\"$end\"/></par>"
    }

    private fun writeNavigation() {
        val chapters = book.document.chapters.ifEmpty { listOf(Chapter(book.title, 0)) }
        val links = chapters.joinToString("\n") { chapter ->
            val label = escaped(chapter.title).ifBlank { "${chapter.section + 1}" }
            "<li><a href=\"text/${chapter.section}.xhtml\">$label</a></li>"
        }
        val body = "<nav epub:type=\"toc\"><ol>\n$links\n</ol></nav>"
        val item = Item("nav", "nav.xhtml", XHTML, "properties=\"nav\"")
        add(item, page(book.title, body))
    }

    private fun packageDocument(): String {
        val manifest = items.joinToString("\n") {
            "<item id=\"${it.id}\" href=\"${it.path}\" " +
                "media-type=\"${it.type}\" ${it.extra}/>"
        }
        val spine = book.document.sections.indices.joinToString("\n") {
            "<itemref idref=\"text$it\"/>"
        }
        val durations = spoken.entries.joinToString("\n") { (section, millis) ->
            "<meta property=\"media:duration\" refines=\"#smil$section\">" +
                "${clock(millis)}</meta>"
        }
        val creator = book.author.takeIf(String::isNotBlank)
            ?.let { "<dc:creator>${escaped(it)}</dc:creator>" }.orEmpty()
        val direction = if (book.document.rightToLeft) {
            " page-progression-direction=\"rtl\""
        } else {
            ""
        }
        return """
<?xml version="1.0" encoding="UTF-8"?>
<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="id">
<metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
<dc:identifier id="id">urn:uuid:${UUID.randomUUID()}</dc:identifier>
<dc:title>${escaped(book.title)}</dc:title>
<dc:language>$language</dc:language>
$creator
<meta property="dcterms:modified">${Instant.now().truncatedTo(ChronoUnit.SECONDS)}</meta>
$durations
<meta property="media:duration">${clock(spoken.values.sum())}</meta>
<meta property="media:active-class">$ACTIVE</meta>
</metadata>
<manifest>
$manifest
</manifest>
<spine$direction>
$spine
</spine>
</package>
"""
    }
}

private val CONTAINER = """
<?xml version="1.0" encoding="UTF-8"?>
<container xmlns="urn:oasis:names:tc:opendocument:xmlns:container" version="1.0">
<rootfiles>
<rootfile full-path="EPUB/package.opf" media-type="application/oebps-package+xml"/>
</rootfiles>
</container>
"""
