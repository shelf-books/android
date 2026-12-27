// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

private val FIRST_IMAGE = byteArrayOf(1, 2, 3)
private val SECOND_IMAGE = byteArrayOf(4, 5, 6)

private fun epubOf(file: File, opf: String, files: Map<String, ByteArray>) = zip(
    file,
    mapOf(
        "META-INF/container.xml" to """
            <container><rootfiles>
              <rootfile full-path="OEBPS/content.opf"/>
            </rootfiles></container>
        """.toByteArray(),
        "OEBPS/content.opf" to "<package>$opf</package>".toByteArray(),
    ) + files.mapKeys { "OEBPS/${it.key}" },
)

private fun epub(file: File, body: String, chapter: String = "chapter") = epubOf(
    file,
    """
        <manifest><item id="one" href="text/$chapter.xhtml"/></manifest>
        <spine><itemref idref="one"/></spine>
    """,
    mapOf(
        "text/$chapter.xhtml" to "<html><body>$body</body></html>".toByteArray(),
        "images/first.png" to FIRST_IMAGE,
        "images/second.png" to SECOND_IMAGE,
    ),
)

private fun chapters(file: File, tableOfContents: Pair<String, String>) = epubOf(
    file,
    """
        <manifest>
          ${tableOfContents.first}
          <item id="a" href="a.xhtml"/>
          <item id="b" href="text/b.xhtml"/>
          <item id="lost" href="lost.xhtml"/>
        </manifest>
        <spine>
          <itemref idref="a"/><itemref idref="ghost"/>
          <itemref idref="lost"/><itemref idref="b"/>
        </spine>
    """,
    mapOf(
        "toc" to tableOfContents.second.toByteArray(),
        "a.xhtml" to "<html><body><p>First part</p></body></html>".toByteArray(),
        "text/b.xhtml" to "<html><body><p>Second part</p></body></html>".toByteArray(),
    ),
)

private fun blocks(document: Document) = (document as TextDocument).sections.flatten()

class DocumentTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun rejectsFilesThatCannotBeOpened() {
        val broken = folder.newFile("broken.epub").apply { writeText("not a zip") }
        val unknown = folder.newFile("book.xyz").apply { writeText("text") }
        val readable = epub(folder.newFile("book.epub"), "<p>Hello</p>")
        assertFalse(opens(broken))
        assertFalse(opens(unknown))
        assertTrue(opens(readable))
    }

    @Test
    fun epubKeepsImagesBesideAndInsideParagraphs() {
        val body = """
            <h1>Chapter One</h1>
            <p>Before</p>
            <img src="../images/first.png"/>
            <p>Middle <img src="../images/second.png"/> after</p>
            <p>End</p>
        """
        val document = openDocument(epub(folder.newFile("book.epub"), body))
        val blocks = blocks(document)
        assertEquals(
            listOf("Chapter One", "Before", "", "Middle", "", "after", "End"),
            blocks.map { it.text },
        )
        assertEquals(1, blocks[0].heading)
        assertNull(blocks[1].image)
        assertEquals("OEBPS/images/first.png", blocks[2].image)
        assertEquals("OEBPS/images/second.png", blocks[4].image)
        val text = document as TextDocument
        assertArrayEquals(FIRST_IMAGE, text.image(blocks[2].image!!))
        assertArrayEquals(SECOND_IMAGE, text.image(blocks[4].image!!))
        document.close()
        assertNull(text.image("OEBPS/images/first.png"))
    }

    @Test
    fun picturesInsteadOfChapterTitlesAreReadAloud() {
        val image = "<a id=\"c\"></a><img src=\"../images/first.png\""
        val story = "Ann walked along the river until the light had faded. ".repeat(20)
        val body = """
            <p>Copyright 1967 by Mira Oldenkamp. All rights reserved.</p>
            <h2>$image alt="One: Harbour Day. Dawn"/></h2><p>$story</p>
            <h2>$image alt="Ornament"/>Two: The Quiet Fen</h2><p>$story</p>
            <h2>$image alt="00004.jpeg"/></h2><p>$story</p>
            <p>$image alt="A map"/></p><p>$story</p>
        """
        val document = openDocument(epub(folder.newFile("titles.epub"), body))
        val spoken = speechOf(document as TextDocument)
        val titles = spoken.map { it.text }.filterNot { it.startsWith("Ann") }

        assertEquals("One: Harbour Day. Dawn", spoken.first().text)
        assertEquals(listOf(spoken.first().text, "Two: The Quiet Fen"), titles)
        assertEquals(spoken[0].offset + 1, spoken[1].offset)
        assertFalse(allPassages(document).any { "Harbour" in it.text })
    }

    @Test
    fun epubKeepsInlineStyles() {
        val body = "<p>Plain <b>bold</b> and <em>soft</em></p>"
        val file = epub(folder.newFile("styled.epub"), body)
        val block = blocks(openDocument(file)).single()
        assertEquals("Plain bold and soft", block.text)
        assertEquals(
            listOf(Span(6, 10, bold = true, italic = false), Span(15, 19, false, true)),
            block.spans,
        )
    }

    @Test
    fun epubLinksFootnoteMarksToTheirNoteText() {
        val body = """
            <p>Call me<a id="ref1" href="#note1">[1]</a> Ishmael.</p>
            <p><a href="https://example.org/">2</a> and <a href="#gone">3</a></p>
            <div><p id="note1"><a href="#ref1">[1]</a> A sailor's name.</p></div>
        """
        val blocks = blocks(openDocument(epub(folder.newFile("notes.epub"), body)))
        assertEquals("Call me[1] Ishmael.", blocks[0].text)
        assertEquals(listOf(Note(7, 10, "A sailor's name.")), blocks[0].notes)
        assertEquals(emptyList<Note>(), blocks[1].notes)
    }

    @Test
    fun epubReadsEndnotesFromOtherFilesAndHidesFootnoteAsides() {
        val opf = """
            <manifest>
              <item id="text" href="text.xhtml"/><item id="end" href="end.xhtml"/>
            </manifest>
            <spine><itemref idref="text"/></spine>
        """
        val text = """
            <p>Word<a href="end.xhtml#n1" epub:type="noteref">a</a></p>
            <aside epub:type="footnote"><p>Hidden</p></aside>
        """
        val end = """
            <ol><li id="n1">
              <p>Far note <a href="text.xhtml" epub:type="backlink">↩</a></p>
            </li></ol>
        """
        val files = mapOf(
            "text.xhtml" to "<html><body>$text</body></html>".toByteArray(),
            "end.xhtml" to "<html><body>$end</body></html>".toByteArray(),
        )
        val blocks = blocks(openDocument(epubOf(folder.newFile("end.epub"), opf, files)))
        assertEquals(listOf("Worda"), blocks.map { it.text })
        assertEquals(listOf(Note(4, 5, "Far note")), blocks.single().notes)
    }

    @Test
    fun epubSkipsFrontMatterByWholeWordOnly() {
        val body = "<p>Short</p>"
        val skipped = epub(folder.newFile("toc.epub"), body, chapter = "toc")
        val kept = epub(folder.newFile("stockholm.epub"), body, chapter = "stockholm")
        assertEquals(emptyList<Block>(), blocks(openDocument(skipped)))
        assertEquals(listOf("Short"), blocks(openDocument(kept)).map { it.text })
    }

    @Test
    fun epubSkipsFrontMatterJoinedByUnderscoreOrDigit() {
        val body = "<p>Short</p>"
        val joined = epub(folder.newFile("joined.epub"), body, chapter = "part1_toc_2")
        assertEquals(emptyList<Block>(), blocks(openDocument(joined)))
    }

    @Test
    fun plainTextSplitsParagraphsAndHeadings() {
        val file = folder.newFile("notes.txt")
        file.writeText("# Title\n\nFirst   line\nwraps.\n\n\nSecond.")
        val document = openDocument(file) as TextDocument
        assertEquals(
            listOf("Title", "First line wraps.", "Second."),
            blocks(document).map { it.text },
        )
        assertEquals(listOf(Chapter("Title", 0)), document.chapters)
    }

    @Test
    fun plainTextFallsBackToLatinWhenNotUtf8() {
        val file = folder.newFile("latin.txt")
        file.writeText("Café über", Charsets.ISO_8859_1)
        assertEquals("Café über", blocks(openDocument(file)).single().text)
    }

    @Test
    fun plainTextDropsUtf8ByteOrderMark() {
        val file = folder.newFile("marked.txt")
        file.writeText("\uFEFFCafé")
        assertEquals("Café", blocks(openDocument(file)).single().text)
    }

    @Test
    fun fictionBookHonoursDeclaredEncoding() {
        val file = folder.newFile("russian.fb2")
        val xml = """
            <?xml version="1.0" encoding="windows-1251"?>
            <FictionBook><body><section><p>Привет мир</p></section></body></FictionBook>
        """.trimIndent()
        file.writeText(xml, charset("windows-1251"))
        assertEquals("Привет мир", blocks(openDocument(file)).single().text)
    }

    @Test
    fun comicSkipsMacMetadataAndHiddenFiles() {
        val image = byteArrayOf(0)
        val file = zip(
            folder.newFile("comic.cbz"),
            mapOf(
                "page1.jpg" to image,
                "page2.png" to image,
                "__MACOSX/._page1.jpg" to image,
                ".hidden.jpg" to image,
                "notes.txt" to image,
            ),
        )
        (openDocument(file) as PagedDocument).use { assertEquals(2, it.pageCount) }
    }

    @Test
    fun comicsWithMostlyTallPagesAreStrips() {
        val cover = ImageSize(800, 1200)
        val tall = ImageSize(800, 15_000)

        assertTrue(isStrip(listOf(cover, tall)))
        assertTrue(isStrip(listOf(cover, null, tall, tall, tall)))
        assertFalse(isStrip(listOf(cover, cover, cover, tall, cover)))
        assertFalse(isStrip(listOf(null)))
        assertFalse(isStrip(emptyList()))
    }

    @Test
    fun pagesKeepTheirShapeAtFullWidthWithinTheLayoutLimit() {
        assertEquals(20_250, ImageSize(800, 15_000).heightAt(1080))
        assertEquals(1, ImageSize(5000, 1).heightAt(1080))
        assertEquals(250_000, ImageSize(1, 60_000).heightAt(1080))
    }

    @Test
    fun wideImagesAreSampledWithoutLosingScreenDetail() {
        assertEquals(1, sampleSize(width = 800, shownWidth = 1080))
        assertEquals(2, sampleSize(width = 4000, shownWidth = 1080))
        assertEquals(4, sampleSize(width = 4320, shownWidth = 1080))
    }

    @Test
    fun mangaComicInfoTurnsPagesRightToLeft() {
        fun readsRightToLeft(manga: String) = ComicDocument(
            listOf("page1.jpg", "ComicInfo.xml"),
            Resources { "<ComicInfo><Manga>$manga</Manga></ComicInfo>".toByteArray() },
        ).rightToLeft

        assertTrue(readsRightToLeft("YesAndRightToLeft"))
        assertFalse(readsRightToLeft("Yes"))
        assertFalse(ComicDocument(listOf("page1.jpg"), Resources { null }).rightToLeft)
    }

    @Test
    fun epubSpineProgressionSetsRightToLeft() {
        fun opens(direction: String) = epubOf(
            folder.newFile("${direction.hashCode()}.epub"),
            """
                <manifest><item id="one" href="one.xhtml"/></manifest>
                <spine $direction><itemref idref="one"/></spine>
            """,
            mapOf("one.xhtml" to "<html><body><p>Text</p></body></html>".toByteArray()),
        ).let { (openDocument(it) as TextDocument).rightToLeft }

        assertTrue(opens("page-progression-direction=\"rtl\""))
        assertFalse(opens("page-progression-direction=\"ltr\""))
        assertFalse(opens(""))
    }

    @Test
    fun comicPagesSortNaturally() {
        val names = listOf("page10.jpg", "Page2.jpg", "page1.jpg", "b/page1.jpg")
        assertEquals(
            listOf("b/page1.jpg", "page1.jpg", "Page2.jpg", "page10.jpg"),
            names.sortedBy(::naturalSortKey),
        )
    }

    @Test
    fun epubChaptersFollowNavAndSkipMissingParts() {
        val nav = """
            <html><body><nav><ol>
              <li><a href="a.xhtml">Opening</a></li>
              <li><a href="text/b.xhtml#start">Ending</a></li>
            </ol></nav></body></html>
        """
        val item = """<item id="nav" href="toc" properties="nav"/>"""
        val document = openDocument(chapters(folder.newFile("nav.epub"), item to nav))
        assertEquals(
            listOf("First part", "Second part"),
            blocks(document).map {
                it.text
            },
        )
        val expected = listOf(Chapter("Opening", 0), Chapter("Ending", 1))
        assertEquals(expected, (document as TextDocument).chapters)
    }

    @Test
    fun epubChaptersSplitOneFileAtNavAnchorsAndIgnorePageList() {
        val nav = """
            <html><body>
              <nav epub:type="toc"><ol>
                <li><a href="book.xhtml#one">One</a></li>
                <li><a href="book.xhtml#two">Two</a></li>
              </ol></nav>
              <nav epub:type="page-list"><ol><li><a href="book.xhtml#page">7</a></li></ol></nav>
            </body></html>
        """
        val body = """<html><body><p>Front</p><h2 id="one">One</h2><p id="page">A</p>
            <div id="two"><h2>Two</h2><p>B</p></div></body></html>"""
        val opf = """
            <manifest><item id="nav" href="nav.xhtml" properties="nav"/>
              <item id="book" href="book.xhtml"/></manifest>
            <spine><itemref idref="book"/></spine>
        """
        val files = mapOf("nav.xhtml" to nav, "book.xhtml" to body)
            .mapValues { it.value.toByteArray() }
        val document = openDocument(epubOf(folder.newFile("one.epub"), opf, files))
        val expected = listOf(Chapter("One", 1), Chapter("Two", 2))
        assertEquals(expected, (document as TextDocument).chapters)
        assertEquals(
            listOf("Front", "One", "A", "Two", "B"),
            blocks(document).map {
                it.text
            },
        )
    }

    @Test
    fun epubChaptersFallBackToNcx() {
        val ncx = """
            <ncx><navMap>
              <navPoint><navLabel><text>Opening</text></navLabel>
                <content src="a.xhtml"/></navPoint>
              <navPoint><navLabel><text>Ending</text></navLabel>
                <content src="text/b.xhtml"/></navPoint>
            </navMap></ncx>
        """
        val item = """<item id="ncx" href="toc" media-type="application/x-dtbncx+xml"/>"""
        val document = openDocument(chapters(folder.newFile("ncx.epub"), item to ncx))
        val expected = listOf(Chapter("Opening", 0), Chapter("Ending", 1))
        assertEquals(expected, (document as TextDocument).chapters)
    }

    @Test
    fun readsImportMetadata() {
        val opf = "<metadata><dc:title>Night Train</dc:title><dc:creator>Ann Author" +
            "</dc:creator><dc:language>en-GB</dc:language></metadata>"
        val book = epubOf(folder.newFile("meta.epub"), opf, emptyMap())
        val fictionBook = folder.newFile("meta.fb2").apply {
            writeText(
                """
                <FictionBook><description><title-info>
                  <author>
                    <first-name>Ann</first-name><last-name>Author</last-name>
                  </author>
                  <book-title>Night Train</book-title>
                  <lang>eng</lang>
                </title-info></description></FictionBook>
                """.trimIndent(),
            )
        }
        val garbage = folder.newFile("garbage.epub").apply { writeBytes(FIRST_IMAGE) }
        val expected = Metadata("Night Train", "Ann Author", "en")
        assertEquals(expected, readMetadata(book))
        assertEquals(expected, readMetadata(fictionBook))
        assertNull(readMetadata(garbage))
    }

    @Test
    fun epubHonoursDeclaredEncoding() {
        val opf = """
            <?xml version="1.0" encoding="windows-1251"?>
            <package><metadata><dc:title>Привет мир</dc:title></metadata></package>
        """.trimIndent()
        val container = """
            <container><rootfiles><rootfile full-path="content.opf"/></rootfiles></container>
        """
        val entries = mapOf(
            "META-INF/container.xml" to container.toByteArray(),
            "content.opf" to opf.toByteArray(charset("windows-1251")),
        )
        val book = zip(folder.newFile("russian.epub"), entries)
        assertEquals("Привет мир", readMetadata(book)?.title)
    }

    @Test
    fun emptyFilesOpenWithoutContent() {
        listOf("empty.txt", "empty.html", "empty.fb2").forEach { name ->
            val document = openDocument(folder.newFile(name)) as TextDocument
            assertEquals(emptyList<List<Block>>(), document.sections)
        }
    }

    @Test
    fun epubHrefWithSpecialCharactersOpens() {
        val file = epub(folder.newFile("odd.epub"), "<p>Body</p>", "a[1]|{b}^ c")
        val texts = blocks(openDocument(file)).map { it.text }
        assertEquals(listOf("Body"), texts)
    }

    @Test
    fun hrefWithLiteralPercentResolves() {
        val opf = "OEBPS/content.opf"
        assertEquals("OEBPS/100%.xhtml", resolvePath(opf, "100%.xhtml#top"))
        assertEquals("images/a b.png", resolvePath(opf, "../images/a%20b.png"))
        assertEquals("images/1%.png", resolvePath(opf, "../images/1%.png"))
        assertEquals("cover.xhtml", resolvePath("content.opf", "./cover.xhtml"))
    }

    @Test
    fun normalizesLanguageTags() {
        assertEquals("de", languageCode(" de-AT "))
        assertEquals("fr", languageCode("fra"))
        assertEquals("pt", languageCode("pt_BR"))
        assertEquals("", languageCode("und-x"))
        assertEquals("", languageCode("English"))
    }
}
