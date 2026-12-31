// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import org.jsoup.nodes.Element

private const val APPLE_OPTIONS = "META-INF/com.apple.ibooks.display-options.xml"
private const val DRAWING = "image/svg+xml"
private val PAGE_WIDTH = Regex("width\\s*=\\s*(\\d+)")
private val PAGE_HEIGHT = Regex("height\\s*=\\s*(\\d+)")
private val SEPARATOR = Regex("[\\s,]+")
private val DEFAULT_PAGE = ImageSize(600, 800)

class PageFile(val type: String, val bytes: ByteArray)

/** A book whose pages are drawn as they are, with their [text] for all that reads it. */
class FixedDocument internal constructor(
    private val book: ZipBook,
    opfPath: String,
    val text: TextDocument,
) : PagedDocument {
    private val opf = checkNotNull(book.xml(opfPath))
    private val types = opf.select("manifest > item").associate {
        resolvePath(opfPath, it.attr("href")) to it.attr("media-type")
    }
    private val pages = spineOf(opf, opfPath)
    private val own = pages.map { text.placeOf(it)?.first }
    private val sections = own.runningFold(0) { last, section -> section ?: last }.drop(1)
    private val sizes = mutableMapOf<Int, ImageSize>()
    override val pageCount = pages.size
    override val rightToLeft = text.rightToLeft

    override fun sectionOf(page: Int) = sections.getOrElse(page) { 0 }

    override fun pageOf(section: Int) = own.indexOf(section).coerceAtLeast(0)

    // Text views and other devices only change the section.
    override fun pageOf(progress: Progress) = progress.page
        .takeIf { sectionOf(it) == progress.section } ?: pageOf(progress.section)

    override fun page(index: Int, width: Int, height: Int, whole: Boolean) =
        error("a web view draws these pages")

    override fun isWide(index: Int) = sizeOf(index).let { it.width > it.height }

    fun pathOf(index: Int) = pages[index]

    fun fileOf(path: String) =
        book.bytes(path)?.let { PageFile(types[path] ?: "application/octet-stream", it) }

    /** Puts a drawing into a page, as only pages fit the screen by themselves. */
    fun pageFileOf(path: String): PageFile? {
        val file = fileOf(path)?.takeIf { it.type == DRAWING } ?: return fileOf(path)
        val drawing = "<svg" + decodeText(file.bytes).substringAfter("<svg")
        val width = sizeOf(pages.indexOf(path)).width
        val head = "<!DOCTYPE html><meta name=\"viewport\" content=\"width=$width\">" +
            "<style>body { margin: 0 }" +
            "svg { display: block; width: 100%; height: auto }</style>"
        return PageFile("text/html", (head + drawing).toByteArray())
    }

    fun sizeOf(index: Int) = synchronized(sizes) {
        sizes.getOrPut(index) { book.xml(pages[index])?.let(::sizeOf) ?: DEFAULT_PAGE }
    }

    private fun sizeOf(page: Element): ImageSize? {
        val viewport = page.selectFirst("meta[name=viewport]")?.attr("content")
            ?: opf.selectFirst("meta[property=rendition:viewport]")?.text()
        val sides = viewport?.let {
            listOf(PAGE_WIDTH, PAGE_HEIGHT).map { side ->
                side.find(it)?.groupValues?.get(1)
            }
        } ?: page.selectFirst("svg[viewBox]")?.attr("viewBox")?.trim()
            ?.split(SEPARATOR)?.drop(2)
        val (width, height) = sides?.mapNotNull { it?.toFloatOrNull()?.toInt() }
            ?.takeIf { size -> size.size == 2 && size.all { it > 0 } } ?: return null
        return ImageSize(width, height)
    }

    override fun close() = text.close()
}

internal fun hasFixedLayout(book: ZipBook, opf: Element): Boolean {
    val layout = opf.selectFirst("meta[property=rendition:layout]")?.text()?.trim()
    if (layout != null) return layout == "pre-paginated"
    val kindle = opf.selectFirst("meta[name=fixed-layout]")?.attr("content")
    val apple = book.xml(APPLE_OPTIONS)?.selectFirst("option[name=fixed-layout]")?.text()
    return kindle == "true" || apple?.trim() == "true"
}
