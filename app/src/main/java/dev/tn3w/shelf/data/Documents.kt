// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.pdf.PdfRenderer
import android.graphics.pdf.models.selection.SelectionBoundary
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.annotation.ChecksSdkIntAtLeast
import androidx.annotation.RequiresApi
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarFile
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.parser.Parser
import org.jsoup.parser.Tag
import org.jsoup.parser.TagSet
import java.io.File
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.URI
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.file.Files
import java.util.Base64
import java.util.Locale
import java.util.concurrent.locks.ReentrantLock
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import kotlin.concurrent.withLock
import kotlin.math.roundToInt

private const val SECTION_CHARACTERS = 40_000
private const val TITLE_LENGTH = 80
private val CHAPTER_HEADINGS = 1..3
const val MAX_ENTRY_BYTES = 64L * 1024 * 1024
internal const val MAX_EXTRACTED_BYTES = 2L * 1024 * 1024 * 1024
const val EXTRACTED_PREFIX = "comic"
private const val COMIC_INFO = "ComicInfo.xml"
private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "gif", "avif", "bmp")
private val FRONT_MATTER =
    Regex("(?<!\\p{L})(copyright|colophon|imprint|toc|contents|titlepage)(?!\\p{L})")
private val PARAGRAPH_BREAK = Regex("\\n\\s*\\n")
internal val WHITESPACE = Regex("\\s+")
internal val DIGITS = Regex("\\d+")
private val CHAPTER_LABEL = Regex(
    "(?<!\\p{L})(chapter|kapitel|chapitre|cap[ií]tulo|capitolo|hoofdstuk|глава)" +
        "\\s*[0-9ivxlcdm]+(?![\\p{L}0-9])",
    RegexOption.IGNORE_CASE,
)
private val NOTE_MARK = Regex("[\\[(]?(\\d{1,3}[a-z]?|[*†‡§]+)[\\])]?")
private const val JP2_SIGNATURE = "\u0000\u0000\u0000\u000CjP  \r\n\u0087\n"
private const val CHUNK_SIZE = 1 shl 22
private const val ICC_PROFILE_METHOD: Byte = 2
private const val SRGB = 16
private const val GREYSCALE = 17
private val UTF_16_MARKS = setOf("\u00FF\u00FE", "\u00FE\u00FF")
internal val WINDOWS_1252 = Charset.forName("windows-1252")
internal val COMIC_FORMATS = setOf("cbz", "cbr", "cb7", "cbt")
private val PAGED_FORMATS = setOf("pdf", "7z", "tar", "rar")
private val COVER_IMAGES = setOf("jpg", "jpeg", "png", "gif", "webp")
private const val COVER_WIDTH = 600
private const val TALL_PAGE = 3
private const val STRIP_SAMPLES = 5

// Coil shrinks taller images to this height.
private const val MAX_IMAGE_HEIGHT = 4096

// Compose cannot lay out anything taller than 18 bits of pixels.
private const val MAX_LAYOUT_HEIGHT = 250_000L
private const val SLICE_HEIGHT = 1024
private const val CROP_WIDTH = 200
private const val CROP_SAMPLES = 12
private val MARKDOWN = setOf("md", "markdown")
private val PLAIN_TEXT = setOf("txt", "text") + MARKDOWN
private val HTML = setOf("html", "htm", "xhtml")
private val WEB_ARCHIVES = setOf("mhtml", "mht")
private val SIGNATURES = mapOf(
    0 to "PK\u0003\u0004" to "zip",
    0 to "%PDF" to "pdf",
    0 to "7z\u00BC\u00AF\u0027\u001C" to "7z",
    0 to "Rar!\u001A\u0007" to "rar",
    0 to "{\\rtf" to "rtf",
    0 to "\u00D0\u00CF\u0011\u00E0\u00A1\u00B1\u001A\u00E1" to "doc",
    60 to "BOOKMOBI" to "mobi",
    60 to "TEXtREAd" to "mobi",
    257 to "ustar" to "tar",
)
private val CONTAINERS = mapOf(
    "zip" to setOf(
        "epub", "kepub", "cbz", "cbr", "fbz", "docx", "docm", "odt", "htmlz", "txtz",
        "zip",
    ),
    "mobi" to setOf("mobi", "azw", "azw3", "kf8", "prc", "pdb"),
    "pdf" to setOf("pdf"),
    "7z" to setOf("cb7"),
    "rar" to setOf("cbr"),
    "tar" to setOf("cbt"),
    "rtf" to setOf("rtf"),
    "doc" to setOf("doc"),
)
private val OWN_ENTITIES =
    Regex("(<!DOCTYPE[^>\\[]*)\\[.*?]\\s*>", RegexOption.DOT_MATCHES_ALL)
private val CHARACTER_DATA =
    Regex("<!\\[CDATA\\[(.*?)]]>", RegexOption.DOT_MATCHES_ALL)
private val FICTION_TAGS = mapOf(
    "title" to "div", "subtitle" to "h3", "emphasis" to "i", "strikethrough" to "s",
    "style" to "span", "epigraph" to "blockquote", "annotation" to "blockquote",
    "cite" to "blockquote", "poem" to "blockquote", "stanza" to "div", "v" to "p",
    "text-author" to "p", "date" to "p", "image" to "img",
)
private val FICTION_STYLES = mapOf(
    "stanza" to "margin-top:1em", "v" to "text-indent:0",
    "text-author" to "text-align:right",
)

val BOOK_FORMATS = listOf("epub", "pdf", "fb2", "cbz", "txt")
val READABLE_EXTENSIONS =
    CONTAINERS.values.flatten() + "fb2" + "fodt" + HTML + WEB_ARCHIVES + PLAIN_TEXT

/**
 * The [scale] is relative to the block, [raised] is 1 above and -1 below the line. Without
 * a [color], text shows in the ink of the reader.
 */
data class Span(
    val start: Int,
    val end: Int,
    val bold: Boolean = false,
    val italic: Boolean = false,
    val underline: Boolean = false,
    val strike: Boolean = false,
    val smallCaps: Boolean = false,
    val monospace: Boolean = false,
    val raised: Int = 0,
    val scale: Float = 1f,
    val font: String? = null,
    val color: Int? = null,
    val background: Int? = null,
)

data class Note(val start: Int, val end: Int, val text: String)

/** The [target] is a web address or one of the [Block.ids] of the book. */
data class TextLink(val start: Int, val end: Int, val target: String)

enum class Align { Left, Center, Right }

/** A share of the width of a table. */
data class Column(val left: Float, val width: Float)

/**
 * A table [needs] some ems for its longest words, which its columns share by [words].
 * What the page has beyond that they share by [lengths], so that long cells get wide.
 */
data class Cell(val row: Int, val words: Column, val lengths: Column, val needs: Float) {
    fun columnIn(ems: Float): Column {
        val needed = minOf(1f, needs / ems)
        fun mixed(share: (Column) -> Float) =
            needed * share(words) + (1 - needed) * share(lengths)
        return Column(mixed(Column::left), mixed(Column::width))
    }
}

/**
 * How a block looks without changing its text, as places in a book count characters.
 * Lengths are in ems of a text with scale 1. The first [initial] letters span some lines,
 * and an image that [floats] has text beside it.
 */
data class BlockStyle(
    val scale: Float = 1f,
    val indent: Float? = null,
    val margin: Float = 0f,
    val gap: Float = 0f,
    val marker: String = "",
    val ruled: Boolean = false,
    val opensPage: Boolean = false,
    val background: Int? = null,
    val initial: Int = 0,
    val cell: Cell? = null,
    val floats: Align? = null,
    val width: String = "",
)

class Block(
    val text: String,
    val heading: Int = 0,
    val align: Align? = if (heading > 0) Align.Center else null,
    val spans: List<Span> = emptyList(),
    val image: String? = null,
    val notes: List<Note> = emptyList(),
    val imageTitle: String = "",
    val style: BlockStyle = BlockStyle(),
    val links: List<TextLink> = emptyList(),
    val ids: List<String> = emptyList(),
) {
    val centered get() = align == Align.Center
}

data class Chapter(val title: String, val section: Int)

sealed interface Document : AutoCloseable {
    override fun close() {}
}

fun interface Resources : AutoCloseable {
    fun bytes(path: String): ByteArray?

    fun image(path: String): Any? = bytes(path)

    fun open(path: String): InputStream? = bytes(path)?.inputStream()

    override fun close() {}
}

class TextDocument(
    val sections: List<List<Block>>,
    val chapters: List<Chapter>,
    private val resources: Resources = Resources { null },
    val rightToLeft: Boolean = false,
    val paged: Boolean = false,
    val hasPages: Boolean = paged,
    val fonts: List<FontFace> = emptyList(),
) : Document {
    private val places by lazy {
        blockPlaces().flatMap { (block, place) -> block.ids.map { it to place } }
            .asReversed().toMap()
    }

    /** The section and offset that a link leads to. */
    fun placeOf(target: String) = places[target]

    /** The scale of the running text, which books set to all kinds of sizes. */
    val textScale by lazy {
        sections.flatten().filter { it.heading == 0 && it.image == null }
            .map { Span(0, it.text.length, scale = it.style.scale) }
            .let(::mainScale)
    }

    fun image(path: String) = bytes(path)

    fun bytes(path: String) = runCatching { resources.bytes(path) }.getOrNull()

    override fun close() = resources.close()
}

interface PagedDocument : Document {
    val pageCount: Int

    /** Books with a text beside their pages count places in its sections. */
    fun sectionOf(page: Int) = page

    fun pageOf(section: Int) = section

    fun pageOf(progress: Progress) = progress.page

    val rightToLeft: Boolean
        get() = false

    fun page(index: Int, width: Int, height: Int, whole: Boolean = false): Any

    fun isWide(index: Int): Boolean
}

class PdfDocument(file: File) : PagedDocument {
    private val descriptor =
        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    private val renderer = runCatching { PdfRenderer(descriptor) }
        .onFailure { descriptor.close() }
        .getOrThrow()
    private val lock = ReentrantLock(true)
    override val pageCount = renderer.pageCount

    @get:ChecksSdkIntAtLeast(Build.VERSION_CODES.VANILLA_ICE_CREAM)
    val hasTexts get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM

    private val areas = mutableMapOf<Int, Area?>()
    private val commonArea by lazy {
        val count = minOf(pageCount, CROP_SAMPLES)
        val samples = List(count) { (2 * it + 1) * pageCount / (2 * count) }
        commonArea(samples.mapNotNull { runCatching { printed(it) }.getOrNull() })
    }

    private fun printed(index: Int) = areas.getOrPut(index) {
        renderer.openPage(index).use { page ->
            val height = CROP_WIDTH * page.height / page.width
            val bitmap = blankPage(CROP_WIDTH, height.coerceIn(1, 4 * CROP_WIDTH))
            page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            val pixels = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            printedArea(pixels, bitmap.width)?.padded()
        }
    }

    private fun cropped(index: Int) = printed(index)?.union(commonArea) ?: commonArea

    private fun PdfRenderer.Page.rect(area: Area) = RectF(
        area.left * width, area.top * height, area.right * width, area.bottom * height,
    )

    private fun blankPage(width: Int, height: Int) =
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            .apply { eraseColor(Color.WHITE) }

    override fun page(index: Int, width: Int, height: Int, whole: Boolean): Bitmap =
        lock.withLock {
            val area = if (whole) Area() else cropped(index)
            renderer.openPage(index).use { page ->
                val source = page.rect(area)
                val (fitWidth, fitHeight) =
                    fit(source.width(), source.height(), width, height)
                val target = RectF(0f, 0f, fitWidth.toFloat(), fitHeight.toFloat())
                val matrix = Matrix().apply {
                    setRectToRect(source, target, Matrix.ScaleToFit.FILL)
                }
                val mode = PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY
                blankPage(fitWidth, fitHeight).also {
                    page.render(it, null, matrix, mode)
                }
            }
        }

    override fun isWide(index: Int) = lock.withLock {
        renderer.openPage(index).use { it.width > it.height }
    }

    fun zoomedPage(
        index: Int,
        width: Int,
        height: Int,
        spine: Float,
        scale: Float,
        left: Float,
        top: Float,
    ) = lock.withLock {
        val area = cropped(index)
        renderer.openPage(index).use { page ->
            val slot = if (spine == 0f) width else width / 2
            val source = page.rect(area)
            val (fitWidth, fitHeight) = fit(source.width(), source.height(), slot, height)
            val x = (width - fitWidth - spine * fitWidth) / 2
            val y = (height - fitHeight) / 2f
            val target = RectF(x, y, x + fitWidth, y + fitHeight)
            val matrix = Matrix().apply {
                setRectToRect(source, target, Matrix.ScaleToFit.FILL)
                postScale(scale, scale)
                postTranslate(left, top)
            }
            val visible = Rect()
            matrix.mapRect(source)
            source.round(visible)
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also {
                if (!visible.intersect(0, 0, width, height)) return@also
                Canvas(it).drawRect(visible, Paint().apply { color = Color.WHITE })
                page.render(it, visible, matrix, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            }
        }
    }

    fun texts(): List<String>? {
        if (!hasTexts) return null
        return runCatching {
            List(pageCount) { index ->
                lock.withLock {
                    renderer.openPage(index).use { page ->
                        page.textContents.joinToString("\n") { it.text }
                    }
                }
            }
        }.getOrNull()
    }

    internal fun glyphs(index: Int): PageGlyphs? {
        if (!hasTexts) return null
        return lock.withLock {
            val area = cropped(index)
            renderer.openPage(index).use { page ->
                val source = page.rect(area)
                val length = page.textContents.sumOf { it.text.length }
                val glyphs = (0 until length).flatMap { page.glyphsAt(it, source) }
                PageGlyphs(source.width(), source.height(), glyphs)
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.VANILLA_ICE_CREAM)
    private fun PdfRenderer.Page.glyphsAt(index: Int, source: RectF): List<Glyph> {
        val selection =
            selectContent(SelectionBoundary(index), SelectionBoundary(index + 1))
        return selection?.selectedTextContents.orEmpty().flatMap { content ->
            val area = content.bounds.firstOrNull()?.within(source)
                ?: return@flatMap emptyList()
            content.text.filterNot(Char::isWhitespace).map { Glyph(it, area) }
        }
    }

    private fun RectF.within(source: RectF) = Area(
        (left - source.left) / source.width(),
        (top - source.top) / source.height(),
        (right - source.left) / source.width(),
        (bottom - source.top) / source.height(),
    )

    override fun close() = lock.withLock {
        renderer.close()
        descriptor.close()
    }
}

private class Box(val type: String, val start: Int, val end: Int)

internal fun replaceJpegIccProfiles(file: File) = runCatching {
    RandomAccessFile(file, "rw").use { access ->
        val mode = FileChannel.MapMode.READ_WRITE
        val buffer = access.channel.map(mode, 0, access.length())
        val chunk = ByteArray(CHUNK_SIZE)
        for (offset in 0 until buffer.limit() step CHUNK_SIZE - JP2_SIGNATURE.length) {
            val size = minOf(CHUNK_SIZE, buffer.limit() - offset)
            buffer.position(offset)
            buffer.get(chunk, 0, size)
            val text = String(chunk, 0, size, Charsets.ISO_8859_1)
            var index = text.indexOf(JP2_SIGNATURE)
            while (index >= 0) {
                replaceIccProfile(buffer, offset + index + JP2_SIGNATURE.length)
                index = text.indexOf(JP2_SIGNATURE, index + 1)
            }
        }
    }
}

private fun replaceIccProfile(buffer: ByteBuffer, start: Int) {
    val header = boxes(buffer, start, buffer.limit()).firstOrNull { it.type == "jp2h" }
        ?: return
    val children = boxes(buffer, header.start + 8, header.end).toList()
    val image = children.firstOrNull { it.type == "ihdr" } ?: return
    val color = children.firstOrNull { it.type == "colr" } ?: return
    val isIccProfile = buffer.get(color.start + 8) == ICC_PROFILE_METHOD
    if (!isIccProfile || color.end - color.start < 23) return
    val colorSpace = if (buffer.getShort(image.start + 16) >= 3) SRGB else GREYSCALE
    buffer.position(color.start)
    buffer.putInt(15).put("colr".toByteArray())
    buffer.put(byteArrayOf(1, 0, 0)).putInt(colorSpace)
    buffer.putInt(color.end - buffer.position()).put("free".toByteArray())
}

private fun boxes(buffer: ByteBuffer, start: Int, end: Int) =
    generateSequence(start) { it + buffer.getInt(it) }
        .takeWhile { it + 8 <= end && buffer.getInt(it) in 8..end - it }
        .map {
            val type = ByteArray(4) { index -> buffer.get(it + 4 + index) }
            Box(String(type), it, it + buffer.getInt(it))
        }

data class ImageSize(val width: Int, val height: Int) {
    val isTall get() = height > width * TALL_PAGE
    val needsSlices get() = height > MAX_IMAGE_HEIGHT

    fun heightAt(shownWidth: Int) = (shownWidth.toLong() * height / width)
        .coerceIn(1, MAX_LAYOUT_HEIGHT).toInt()
}

internal fun imageSize(image: ByteArray): ImageSize? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(image, 0, image.size, bounds)
    return ImageSize(bounds.outWidth, bounds.outHeight)
        .takeIf { it.width > 0 && it.height > 0 }
}

internal fun isStrip(samples: List<ImageSize?>) =
    samples.count { it?.isTall == true } * 2 >= maxOf(1, samples.size)

internal fun sampleSize(width: Int, shownWidth: Int) =
    (width / shownWidth.coerceAtLeast(1)).coerceAtLeast(1).takeHighestOneBit()

class PageSlices(image: ByteArray) {
    @Suppress("DEPRECATION")
    private val decoder =
        checkNotNull(BitmapRegionDecoder.newInstance(image, 0, image.size, false))
    val count = (decoder.height + SLICE_HEIGHT - 1) / SLICE_HEIGHT

    fun slice(index: Int, shownWidth: Int): Bitmap? {
        val top = decoder.height * index / count
        val bottom = decoder.height * (index + 1) / count
        val options = BitmapFactory.Options().apply {
            inSampleSize = sampleSize(decoder.width, shownWidth)
        }
        return decoder.decodeRegion(Rect(0, top, decoder.width, bottom), options)
    }
}

class ComicDocument(names: List<String>, private val resources: Resources) :
    PagedDocument {
    private val pages = names.filter(::isComicPage).sortedBy(::naturalSortKey)
    override val pageCount = pages.size
    override val rightToLeft =
        names.firstOrNull { File(it).name.equals(COMIC_INFO, true) }
            ?.let { runCatching { resources.bytes(it) }.getOrNull() }
            ?.let(::readsRightToLeft) == true

    override fun page(index: Int, width: Int, height: Int, whole: Boolean) =
        checkNotNull(resources.image(pages[index])) { "missing page" }

    fun sizeOf(index: Int) = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resources.open(pages[index])?.use { BitmapFactory.decodeStream(it, null, bounds) }
        ImageSize(bounds.outWidth, bounds.outHeight)
            .takeIf { it.width > 0 && it.height > 0 }
    }.getOrNull()

    override fun isWide(index: Int) = sizeOf(index)?.let { it.width > it.height } == true

    fun isStrip() = isStrip(List(minOf(pageCount, STRIP_SAMPLES), ::sizeOf))

    fun slices(index: Int) =
        PageSlices(checkNotNull(resources.bytes(pages[index])) { "missing page" })

    override fun close() = resources.close()
}

private class ExtractedPages<T>(
    private val archive: AutoCloseable,
    entries: List<T>,
    private val nameOf: (T) -> String,
    private val write: (T, OutputStream) -> Unit,
) : Resources {
    private val directory = Files.createTempDirectory(EXTRACTED_PREFIX).toFile()
    private val pending = entries.filter { isComicPage(nameOf(it)) }.iterator()
    private val files = mutableMapOf<String, File>()
    private var remaining = MAX_EXTRACTED_BYTES

    override fun bytes(path: String) =
        image(path)?.takeIf { it.length() <= MAX_ENTRY_BYTES }?.readBytes()

    override fun open(path: String) = image(path)?.inputStream()

    @Synchronized
    override fun image(path: String): File? {
        if (!isComicPage(path)) return null
        while (path !in files && pending.hasNext()) extract(pending.next())
        return files[path]
    }

    private fun extract(entry: T) {
        val file = directory.resolve("${files.size}")
        file.outputStream().use { write(entry, Limited(it)) }
        files[nameOf(entry)] = file
    }

    @Synchronized
    override fun close() {
        archive.close()
        directory.deleteRecursively()
    }

    private inner class Limited(output: OutputStream) : FilterOutputStream(output) {
        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            remaining -= length
            if (remaining < 0) throw IOException("comic too large")
            out.write(bytes, offset, length)
        }

        override fun write(byte: Int) = write(byteArrayOf(byte.toByte()), 0, 1)
    }
}

private fun <T> extractedComic(
    archive: AutoCloseable,
    entries: () -> List<T>,
    nameOf: (T) -> String,
    write: (T, OutputStream) -> Unit,
) = runCatching {
    val found = entries()
    ComicDocument(found.map(nameOf), ExtractedPages(archive, found, nameOf, write))
}.onFailure { archive.close() }.getOrThrow()

private fun sevenZipComic(file: File): ComicDocument {
    val archive = SevenZFile.builder().setFile(file).get()
    return extractedComic(
        archive,
        { archive.entries.filterNot { it.isDirectory } },
        SevenZArchiveEntry::getName,
    ) { entry, output -> archive.getInputStream(entry).use { it.copyTo(output) } }
}

private fun tarComic(file: File): ComicDocument {
    val archive = TarFile(file)
    return extractedComic(
        archive,
        { archive.entries.filter { it.isFile } },
        TarArchiveEntry::getName,
    ) { entry, output -> archive.getInputStream(entry).use { it.copyTo(output) } }
}

private fun rarComic(file: File): ComicDocument {
    val archive = RarArchive(file)
    return extractedComic(
        archive,
        { RarArchive(file).use { listing -> generateSequence(listing::next).toList() } },
        { it },
    ) { name, output ->
        check(generateSequence(archive::next).any { it == name }) { "missing page" }
        archive.copyTo(output)
    }
}

private fun isComicPage(name: String): Boolean {
    val file = File(name)
    if (name.startsWith("__MACOSX/") || file.name.startsWith(".")) return false
    return file.extension.lowercase() in IMAGE_EXTENSIONS
}

internal fun readsRightToLeft(comicInfo: ByteArray) =
    Jsoup.parse(String(comicInfo), "", Parser.xmlParser())
        .selectFirst("Manga")?.text() == "YesAndRightToLeft"

internal fun naturalSortKey(name: String) =
    name.lowercase().replace(DIGITS) { it.value.padStart(20, '0') }

private fun fit(
    width: Float,
    height: Float,
    maxWidth: Int,
    maxHeight: Int,
): Pair<Int, Int> {
    require(width > 0 && height > 0) { "Empty page" }
    val scale = minOf(maxWidth / width, maxHeight / height)
    return (width * scale).roundToInt().coerceAtLeast(1) to
        (height * scale).roundToInt().coerceAtLeast(1)
}

data class Metadata(val title: String, val author: String, val language: String = "")

private val ISO3_LANGUAGES by lazy {
    Locale.getISOLanguages().associateBy { Locale.forLanguageTag(it).isO3Language }
}

fun languageCode(tag: String): String {
    val code = tag.trim().split('-', '_').first().lowercase()
    if (code.isEmpty() || !code.all { it in 'a'..'z' }) return ""
    return when (code.length) {
        2 -> code
        3 -> ISO3_LANGUAGES[code].orEmpty()
        else -> ""
    }
}

private fun signatureOf(file: File) = file.inputStream().use(::signatureOf)

private fun signatureOf(input: InputStream): String? {
    val header = ByteArray(512).let { it.copyOf(input.read(it).coerceAtLeast(0)) }
    val text = String(header, Charsets.ISO_8859_1)
    return SIGNATURES.entries.firstOrNull { (signature, _) ->
        text.startsWith(signature.second, signature.first)
    }?.value
}

/** The extension for a book without a usable name. Of zip files, only EPUBs count. */
internal fun extensionFor(input: InputStream): String? {
    val content = input.buffered().apply { mark(512) }
    val signature = signatureOf(content) ?: return null
    content.reset()
    if (signature == "zip" && !isEpub(ZipInputStream(content))) return null
    return CONTAINERS.getValue(signature).first()
}

private fun isEpub(zip: ZipInputStream) =
    generateSequence(zip::getNextEntry).any { it.name == "META-INF/container.xml" }

internal fun formatOf(file: File) = signatureOf(file) ?: file.extension.lowercase()

internal fun isFormat(file: File, format: String): Boolean {
    val containers = CONTAINERS.filterValues { format in it }.keys
    return containers.isEmpty() || signatureOf(file) in containers
}

/** The first of the [hints] that fits the file, or what its content shows. */
internal fun detectedFormat(file: File, hints: List<String>): String {
    hints.firstOrNull { it in READABLE_EXTENSIONS && isFormat(file, it) }
        ?.let { return it }
    val signature = signatureOf(file)
    val isEpub = signature == "zip" && ZipBook(file).use { it.opfPath != null }
    val start = file.bufferedReader().use { reader ->
        CharArray(512).let { String(it, 0, reader.read(it).coerceAtLeast(0)) }
    }
    return when {
        isEpub -> "epub"
        signature == "7z" -> "cb7"
        signature == "rar" -> "cbr"
        signature == "tar" -> "cbt"
        signature != null -> signature
        "<FictionBook" in start -> "fb2"
        else -> throw IOException("unknown format")
    }
}

fun readMetadata(file: File): Metadata? = runCatching {
    when (formatOf(file)) {
        "zip" -> ZipBook(file).use(::zipMetadata)
        "mobi" -> mobiMetadata(file)
        "fb2" -> fictionBookMetadata(file.inputStream())
        "fodt" -> documentMetadata(parseXml(file.inputStream()))
        else -> null
    }
}.getOrNull()?.takeIf { it.title.isNotBlank() }

fun epubCover(file: File): ByteArray? = runCatching {
    ZipBook(file).use { book ->
        val opfPath = book.opfPath ?: return null
        val opf = book.xml(opfPath) ?: return null
        epubCoverPath(opf, opfPath, book::xml)?.let(book::bytes)
    }
}.getOrNull()

private fun epubCoverPath(
    opf: Element,
    opfPath: String,
    page: (String) -> Element?,
): String? {
    val coverId = opf.selectFirst("meta[name=cover]")?.attr("content")
    val item = opf.select("manifest > item").firstOrNull {
        "cover-image" in it.attr("properties").split(" ") || it.id() == coverId
    }
    if (item != null) return resolvePath(opfPath, item.attr("href"))
    val reference = opf.selectFirst("guide > reference[type=cover]") ?: return null
    val path = resolvePath(opfPath, reference.attr("href").substringBefore('#'))
    if (isImage(path)) return path
    val image = page(path)?.selectFirst("img[src], image") ?: return null
    val source = image.attr("src").ifEmpty { image.attr("xlink:href") }
    return resolvePath(path, source).takeIf(::isImage)
}

private fun isImage(path: String) = File(path).extension.lowercase() in COVER_IMAGES

fun writeCover(book: File, target: File): Boolean = runCatching {
    epubCover(book)?.let {
        target.writeBytes(it)
        return true
    }
    val format = formatOf(book)
    val comic = format == "zip" && book.extension.lowercase() in COMIC_FORMATS
    if (!comic && format !in PAGED_FORMATS) return false
    (openDocument(book) as PagedDocument).use { document ->
        if (document.pageCount == 0) return false
        when (val page = document.page(0, COVER_WIDTH, COVER_WIDTH * 3 / 2, true)) {
            is Bitmap -> target.outputStream().use {
                page.compress(Bitmap.CompressFormat.JPEG, 90, it)
            }

            is ByteArray -> target.writeBytes(page)

            is File -> page.copyTo(target, overwrite = true)

            else -> return false
        }
    }
    true
}.getOrDefault(false)

private fun zipMetadata(book: ZipBook): Metadata? {
    book.find("fb2")?.let { return book.stream(it)?.let(::fictionBookMetadata) }
    val path = book.opfPath
        ?: book.find("opf")
        ?: listOf("docProps/core.xml", "meta.xml").firstOrNull(book::has)
        ?: return null
    return book.xml(path)?.let(::documentMetadata)
}

private fun documentMetadata(xml: Element) = Metadata(
    xml.selectFirst("dc|title")?.text().orEmpty(),
    xml.selectFirst("dc|creator")?.text().orEmpty(),
    languageCode(xml.selectFirst("dc|language")?.text().orEmpty()),
)

internal fun parseXml(input: InputStream) =
    input.use { Jsoup.parse(it, null, "", Parser.xmlParser()) }

private fun fictionBookMetadata(input: InputStream): Metadata? {
    val document = parseXml(input)
    val info = document.selectFirst("title-info") ?: return null
    val author = info.selectFirst("author")?.let { author ->
        author.select("> first-name, > last-name").joinToString(" ") { it.text() }
    }
    return Metadata(
        info.selectFirst("book-title")?.text().orEmpty(),
        author.orEmpty(),
        languageCode(info.selectFirst("lang")?.text().orEmpty()),
    )
}

fun opens(file: File) = runCatching { openDocument(file).close() }.isSuccess

fun openDocument(file: File): Document = when (val format = formatOf(file)) {
    "zip" -> openZip(file)
    "pdf" -> PdfDocument(file.also(::replaceJpegIccProfiles))
    "mobi" -> readMobi(file)
    "7z" -> sevenZipComic(file)
    "tar" -> tarComic(file)
    "rar" -> rarComic(file)
    "rtf" -> readRtf(file.readText(Charsets.ISO_8859_1))
    "doc" -> readWord(file)
    "fb2" -> readFictionBook(file.inputStream())
    "fodt" -> readFlatOpenDocument(file)
    in WEB_ARCHIVES -> readWebArchive(file)
    in HTML -> byHeadings(htmlBlocks(Jsoup.parse(file).body()))
    in PLAIN_TEXT -> readText(file.readBytes(), format)
    else -> error("unsupported format $format")
}

private fun openZip(file: File): Document {
    val book = ZipBook(file)
    val extension = file.extension.lowercase()
    return runCatching { readZip(book, extension) }
        .onFailure { book.close() }
        .getOrThrow()
}

private fun readZip(book: ZipBook, extension: String): Document {
    if (extension in COMIC_FORMATS) return ComicDocument(book.names, book)
    book.opfPath?.let { path ->
        val text = readEpub(book, path)
        return if (text.hasPages) FixedDocument(book, path, text) else text
    }
    if (book.has("word/document.xml")) return readDocx(book)
    if (book.has("content.xml")) return readOpenDocument(book)
    book.find("fb2")?.let { path ->
        return book.use { readFictionBook(checkNotNull(it.stream(path))) }
    }
    book.find(*HTML.toTypedArray())?.let { return readHtml(book, it) }
    if (book.names.any(::isComicPage)) return ComicDocument(book.names, book)
    book.find(*PLAIN_TEXT.toTypedArray())?.let { path ->
        return book.use { readText(checkNotNull(it.bytes(path)), File(path).extension) }
    }
    error("no book in archive")
}

internal fun Regex.scan(input: CharSequence) = sequence {
    val matcher = toPattern().matcher(input)
    while (matcher.find()) yield(matcher.toMatchResult())
}

private fun readText(bytes: ByteArray, extension: String): TextDocument {
    val text = decodeText(bytes)
    if (extension.lowercase() !in MARKDOWN) return textDocument(text)
    return byHeadings(htmlBlocks(Jsoup.parse(markdownHtml(text)).body()))
}

internal fun textDocument(text: String) = byHeadings(plainBlocks(text))

internal fun decodeText(bytes: ByteArray): String = try {
    val start = String(bytes, 0, minOf(2, bytes.size), Charsets.ISO_8859_1)
    if (start in UTF_16_MARKS) return String(bytes, Charsets.UTF_16)
    val text = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
    text.removePrefix("\uFEFF")
} catch (_: CharacterCodingException) {
    String(bytes, WINDOWS_1252)
}

internal fun assemble(
    parts: List<Pair<String?, List<Block>>>,
    resources: Resources = Resources { null },
    rightToLeft: Boolean = false,
    hasPages: Boolean = false,
    fonts: List<FontFace> = emptyList(),
): TextDocument {
    val sections = mutableListOf<List<Block>>()
    val chapters = mutableListOf<Chapter>()
    for ((title, blocks) in parts.filter { it.second.isNotEmpty() }) {
        title?.takeIf { it.isNotBlank() }?.let { chapters += Chapter(it, sections.size) }
        sections += split(blocks)
    }
    return TextDocument(
        sections, chapters, resources, rightToLeft, hasPages = hasPages, fonts = fonts,
    )
}

private fun split(blocks: List<Block>): List<List<Block>> {
    val parts = mutableListOf(mutableListOf<Block>())
    var size = 0
    for (block in blocks) {
        if (size > SECTION_CHARACTERS) {
            parts += mutableListOf<Block>()
            size = 0
        }
        parts.last() += block
        size += block.text.length
    }
    return parts
}

internal fun titled(blocks: List<Block>): Pair<String?, List<Block>> {
    val heading = blocks.firstOrNull { it.heading in CHAPTER_HEADINGS }?.text
    val first = blocks.firstOrNull { it.text.isNotBlank() }
    val centered = first?.takeIf { it.centered && it.text.length <= TITLE_LENGTH }?.text
    return (heading ?: centered)?.replace(WHITESPACE, " ") to blocks
}

internal fun byHeadings(
    blocks: List<Block>,
    fonts: List<FontFace> = emptyList(),
    resources: Resources = Resources { null },
) = assemble(headingParts(blocks), resources, fonts = fonts)

internal fun headingParts(blocks: List<Block>): List<Pair<String?, List<Block>>> {
    val parts = mutableListOf<Pair<String?, List<Block>>>()
    var current = mutableListOf<Block>()
    for (block in blocks) {
        val starts = block.heading in CHAPTER_HEADINGS && current.any { it.heading == 0 }
        if (starts) {
            parts += titled(current)
            current = mutableListOf()
        }
        current += block
    }
    parts += titled(current)
    return parts
}

internal fun plainBlocks(text: String) = text
    .split(PARAGRAPH_BREAK)
    .map { it.replace(WHITESPACE, " ").trim() }
    .filter { it.isNotEmpty() }
    .map {
        val level = it.takeWhile { character -> character == '#' }.length.coerceAtMost(6)
        Block(it.drop(level).trim(), heading = level)
    }

private fun ZipFile.bytes(entry: ZipEntry): ByteArray {
    if (entry.size > MAX_ENTRY_BYTES) throw IOException("${entry.name} is too large")
    return getInputStream(entry).use { it.readAtMost(MAX_ENTRY_BYTES) }
}

internal fun resolvePath(base: String, href: String): String {
    val link = href.substringBefore('#')
    val decoded = runCatching { URI(link).path }.getOrNull() ?: link
    val path = File(base).resolveSibling(decoded).normalize().invariantSeparatorsPath
    return path.removePrefix("/")
}

internal class ZipBook(file: File) : Resources {
    private val zip = ZipFile(file)
    val names = zip.entries().toList().filterNot { it.isDirectory }.map { it.name }

    val opfPath
        get() = xml("META-INF/container.xml")?.selectFirst("rootfile")?.attr("full-path")

    fun sizeOf(path: String) = zip.getEntry(path)?.size ?: 0

    fun has(path: String) = zip.getEntry(path) != null

    fun find(vararg extensions: String) =
        names.firstOrNull { File(it).extension.lowercase() in extensions }

    private val hidden by lazy { runCatching { hiddenFonts() }.getOrDefault(emptyMap()) }

    override fun bytes(path: String): ByteArray? {
        val bytes = zip.getEntry(path)?.let(zip::bytes) ?: return null
        if (File(path).extension.lowercase() !in FONT_EXTENSIONS) return bytes
        return hidden[path]?.shown(bytes) ?: bytes
    }

    /** Publishers hide fonts behind the name of the book, so that they work only in it. */
    private fun hiddenFonts(): Map<String, FontKey> {
        val files = xml("META-INF/encryption.xml")?.select("*|EncryptedData").orEmpty()
        val opf = opfPath?.takeIf { files.isNotEmpty() }?.let(::xml) ?: return emptyMap()
        val id = opf.selectFirst("package")?.attr("unique-identifier").orEmpty()
        val names = opf.select("dc|identifier").sortedBy {
            it.id() != id
        }.map { it.text() }
        return files.mapNotNull { file ->
            val method =
                file.selectFirst("*|EncryptionMethod")?.attr("Algorithm").orEmpty()
            val path = file.selectFirst("*|CipherReference")?.attr("URI").orEmpty()
            fontKey(method, names)?.let { resolvePath("mimetype", path) to it }
        }.toMap()
    }

    override fun open(path: String) = zip.getEntry(path)?.let(zip::getInputStream)

    fun stream(path: String) = bytes(path)?.inputStream()

    fun copy(path: String, output: OutputStream, limit: Long) =
        zip.getInputStream(zip.getEntry(path)).use { input ->
            copyWithProgress(input, output) { bytes ->
                if (bytes > limit) throw IOException("$path is too large")
            }
        }

    fun xml(path: String) = stream(path)?.let(::parseXml)

    fun tableOfContents(
        items: List<Element>,
        opfPath: String,
    ): List<Pair<String, String>> {
        val nav = items.firstOrNull { "nav" in it.attr("properties").split(" ") }
        val navPath = nav?.let { resolvePath(opfPath, it.attr("href")) }
        val navs = navPath?.let { xml(it) }?.select("nav").orEmpty()
        val toc = navs.firstOrNull { it.attr("epub:type") == "toc" } ?: navs.firstOrNull()
        val links = toc?.select("a[href]").orEmpty()
        if (navPath != null && links.isNotEmpty()) {
            return links.map { target(navPath, it.attr("href")) to it.text() }
        }
        val ncx =
            items.firstOrNull { it.attr("media-type") == "application/x-dtbncx+xml" }
                ?: return emptyList()
        val ncxPath = resolvePath(opfPath, ncx.attr("href"))
        return xml(ncxPath)?.select("navPoint").orEmpty().map { point ->
            val source = point.selectFirst("content")?.attr("src").orEmpty()
            target(ncxPath, source) to
                point.selectFirst("navLabel text")?.text().orEmpty()
        }
    }

    override fun close() = zip.close()
}

internal fun target(base: String, href: String): String {
    val fragment = href.substringAfter('#', "")
    return resolvePath(base, href) + if (fragment.isEmpty()) "" else "#$fragment"
}

private fun isNoteReference(link: Element) = "noteref" in link.attr("epub:type") ||
    link.attr("role") == "doc-noteref" ||
    NOTE_MARK.matches(link.text().trim())

internal fun noteOf(link: Element, path: String, page: (String) -> Element?): String? {
    val href = link.attr("href")
    val id = href.substringAfter('#', "")
    if (id.isEmpty() || !isNoteReference(link)) return null
    val file = if (href.startsWith("#")) path else resolvePath(path, href)
    val target = page(file)?.getElementById(id) ?: return null
    val block = generateSequence(target) { it.parent() }.firstOrNull { it.isBlock }
    val note = (block ?: target).clone()
    note.select("a[href]")
        .filter {
            "backlink" in it.attr("epub:type") ||
                it.attr("href").endsWith("#${link.id()}")
        }
        .forEach(Element::remove)
    return note.text().trim().ifEmpty { null }
}

private fun xhtmlParser() = Parser.htmlParser()
    .tagSet(TagSet.Html().onNewTag { it.set(Tag.SelfClose) })

private fun isUtf8(bytes: ByteArray) =
    runCatching { Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)) }.isSuccess

/** An HTML parser drops character data and takes own entities for text. */
private fun xmlAsHtml(source: String) = source
    .replaceFirst(OWN_ENTITIES, "$1>")
    .replace(CHARACTER_DATA) {
        it.groupValues[1].replace("&", "&amp;").replace("<", "&lt;")
    }

/** Many books declare an encoding they do not use, so valid UTF-8 comes first. */
internal fun ZipBook.body(path: String, parser: Parser = xhtmlParser()): Element? {
    val bytes = bytes(path) ?: return null
    val charset = if (isUtf8(bytes)) "UTF-8" else null
    val html = xmlAsHtml(String(bytes, Charsets.ISO_8859_1))
        .toByteArray(Charsets.ISO_8859_1)
    return Jsoup.parse(html.inputStream(), charset, "", parser).body()
}

/** Tables with mistakes are repaired by moving text, so this also tells where it was. */
internal fun ZipBook.trackedBody(path: String) =
    body(path, xhtmlParser().setTrackPosition(true))

internal fun spineOf(opf: Element, opfPath: String): List<String> {
    val manifest = opf.select("manifest > item").associateBy { it.attr("id") }
    return opf.select("spine > itemref")
        .mapNotNull { manifest[it.attr("idref")] }
        .map { resolvePath(opfPath, it.attr("href")) }
}

internal fun fragmentPath(index: Int) = "/body/DocFragment[${index + 1}]/body"

internal fun textPaths(parent: Element, path: String): Map<TextNode, String> = buildMap {
    val counts = mutableMapOf<String, Int>()
    for (node in parent.childNodes()) {
        val isText = node is TextNode
        if (!isText && node !is Element) continue
        if (isText && counts.isEmpty() && parent.isBlock && node.isBlank) continue
        val name = if (isText) "text()" else node.nodeName()
        val index = counts.merge(name, 1, Int::plus)
        val step = "$path/$name[$index]"
        if (node is Element) putAll(textPaths(node, step))
        if (node is TextNode) put(node, step)
    }
}

internal fun readEpub(
    epub: ZipBook,
    opfPath: String,
    voiced: Set<String> = emptySet(),
    extents: MutableMap<String, List<Extent>> = mutableMapOf(),
    texts: MutableList<Pair<String, Extent>>? = null,
): TextDocument {
    val opf = epub.xml(opfPath) ?: return assemble(emptyList(), epub)
    val items = opf.select("manifest > item")
    val bookTitle = opf.selectFirst("dc|title")?.text().orEmpty()
    val contents = epub.tableOfContents(items, opfPath)
        .map { (target, label) -> target to chapterLabel(label, bookTitle) }
    val sheets = StyleSheets { path -> epub.bytes(path)?.let(::decodeText) }
    val noteFiles = mutableMapOf<String, Element?>()
    val parts = spineOf(opf, opfPath).flatMapIndexed { index, path ->
        val body = epub.body(path) ?: return@flatMapIndexed emptyList()
        val entries = contents.filter { it.first.substringBefore('#') == path }
            .map { it.first.substringAfter('#', "") to it.second }
        val title = entries.firstOrNull()?.second.orEmpty()
        val hints = "$title ${path.substringAfterLast('/')}".lowercase()
        val isFrontMatter =
            FRONT_MATTER.containsMatchIn(hints) && body.text().length < 3000
        if (isFrontMatter) return@flatMapIndexed emptyList()
        val prefix = "$path#"
        val ids = voiced.filter { it.startsWith(prefix) }.map { it.removePrefix(prefix) }
        anchoredParts(
            body,
            sheets.of(body, path),
            entries,
            ids.toSet(),
            path,
            { found ->
                val whole = body.id() to found.getValue("")
                (found + whole).forEach { (id, extent) -> extents[prefix + id] = extent }
            },
            onTexts = texts?.let { all ->
                { found ->
                    val paths = textPaths(body, fragmentPath(index))
                    all += found.map { (node, extent) -> paths.getValue(node) to extent }
                }
            },
            imagePath = { resolvePath(path, it).takeIf(epub::has) },
            noteOf = { link ->
                noteOf(link, path) { file ->
                    if (file == path) return@noteOf body
                    noteFiles.getOrPut(file) { epub.body(file) }
                }
            },
        )
    }
    return assemble(
        parts,
        epub,
        progressesRightToLeft(opf),
        hasFixedLayout(epub, opf),
        sheets.fonts,
    )
}

private fun progressesRightToLeft(opf: Element) =
    opf.selectFirst("spine")?.attr("page-progression-direction") == "rtl"

private fun letters(text: String) = text.filter(Char::isLetterOrDigit).lowercase()

internal fun chapterLabel(label: String, bookTitle: String): String {
    if (letters(label) == letters(bookTitle)) return ""
    val heading = CHAPTER_LABEL.find(label)?.range?.first ?: return label
    return label.substring(heading)
}

private fun anchoredParts(
    body: Element,
    styles: StyleSheet,
    entries: List<Pair<String, String>>,
    voiced: Set<String>,
    path: String,
    onExtents: (Map<String, List<Extent>>) -> Unit,
    onTexts: ((List<Pair<TextNode, Extent>>) -> Unit)?,
    imagePath: (String) -> String?,
    noteOf: (Element) -> String?,
): List<Pair<String?, List<Block>>> {
    val anchors = entries.map { it.first }.filter { it.isNotEmpty() }.toSet()
    val reader = HtmlReader(imagePath, styles, anchors, voiced, path, noteOf)
        .apply { read(body) }
    if (voiced.isNotEmpty()) onExtents(reader.extents)
    onTexts?.invoke(reader.texts)
    val starts = entries
        .map { (anchor, title) -> (reader.marks[anchor] ?: 0) to title }
        .plus(0 to null)
        .sortedBy { it.first }
        .distinctBy { it.first }
    return starts.mapIndexed { index, (start, title) ->
        val end = starts.getOrNull(index + 1)?.first ?: reader.blocks.size
        title to reader.blocks.subList(start, end)
    }
}

private fun readHtml(book: ZipBook, path: String): TextDocument {
    val body = Jsoup.parse(checkNotNull(book.stream(path)), null, "").body()
    val sheets = StyleSheets { book.bytes(it)?.let(::decodeText) }
    val blocks =
        htmlBlocks(body, sheets, path) { resolvePath(path, it).takeIf(book::has) }
    return byHeadings(blocks, sheets.fonts, book)
}

private fun readFictionBook(input: InputStream): TextDocument {
    val document = parseXml(input)
    document.outputSettings().prettyPrint(false)
    val binaries = document.select("binary").associate { it.id() to it.text() }
    val images =
        Resources { path -> binaries[path]?.let { Base64.getMimeDecoder().decode(it) } }
    val bodies = document.select("body")
    val body = bodies.firstOrNull() ?: return assemble(emptyList())
    val notes = bodies.drop(1).flatMap { it.select("section[id]") }.associate { note ->
        note.id() to note.children().filter { it.tagName() != "title" }
            .joinToString(" ") { it.text() }
    }
    val sections =
        body.children().filter { it.tagName() == "section" }.ifEmpty { listOf(body) }
    val parts = sections.map { section ->
        val title = section.selectFirst("> title")?.text()
        title to
            htmlBlocks(fictionHtml(section, notes)) { it.takeIf(binaries::containsKey) }
    }
    return assemble(parts, images)
}

private fun fictionHtml(section: Element, notes: Map<String, String>): Element {
    section.prependElement("a").attr("name", section.id())
    section.select("title").forEach { title ->
        val depth = title.parents().count { it.tagName() == "section" }
        title.select("p").forEach { it.tagName(headingTag(maxOf(1, depth))) }
    }
    section.select("a").forEach { link ->
        val target = linked(link)
        val note = notes[target]
        if (note != null) link.attr(NOTE_ATTRIBUTE, note)
        link.attr("href", if (':' in target) target else "#$target")
    }
    section.select("image").forEach { it.attr("src", linked(it)) }
    section.select("empty-line").forEach {
        it.nextElementSibling()?.attr("style", "margin-top:1em")
        it.remove()
    }
    for (element in section.select("*").drop(1)) {
        FICTION_STYLES[element.tagName()]
            ?.let { element.attr("style", "${element.attr("style")};$it") }
        FICTION_TAGS[element.tagName()]?.let(element::tagName)
    }
    return Jsoup.parse(section.html(), "", xhtmlParser()).body()
}

private fun linked(element: Element) = element.attributes()
    .firstOrNull { it.key.endsWith("href") }?.value.orEmpty().removePrefix("#")
