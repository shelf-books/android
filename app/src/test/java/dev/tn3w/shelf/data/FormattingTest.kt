// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import org.jsoup.Jsoup
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.util.zip.DeflaterOutputStream

private const val STORY = "Mira walked along the harbour until the lamps went out."

private fun html(body: String, css: String = "") =
    htmlBlocks(Jsoup.parse("<style>$css</style><body>$body</body>").body())

private fun blocksOf(file: File) = (openDocument(file) as TextDocument).sections.flatten()

private fun List<Block>.with(text: String) = first { text in it.text }

private fun Block.styleOf(words: String): Span {
    val start = text.indexOf(words)
    return spans.firstOrNull { it.start <= start && start + words.length <= it.end }
        ?.copy(start = 0, end = 0) ?: Span(0, 0)
}

class FormattingTest {
    @get:Rule val folder = TemporaryFolder()

    private fun write(name: String, text: String) =
        folder.newFile(name).apply { writeText(text) }

    private fun zipped(name: String, entries: Map<String, String>) =
        zip(folder.newFile(name), entries.mapValues { it.value.toByteArray() })

    @Test
    fun epubHeadingsMadeWithStyleSheetsStandOut() {
        val page = """
            <html><head><link rel="stylesheet" type="text/css" href="../css/book.css"/>
            </head><body><p class="title">Harbour Day</p><p class="body">$STORY</p>
            </body></html>
        """
        val file = zipped(
            "styled.epub",
            mapOf(
                "META-INF/container.xml" to
                    "<container><rootfile full-path=\"book.opf\"/></container>",
                "book.opf" to
                    "<package><manifest><item id=\"a\" href=\"text/a.xhtml\"/>" +
                    "</manifest><spine><itemref idref=\"a\"/></spine></package>",
                "text/a.xhtml" to page,
                "css/book.css" to "@import url('base.css'); .title { font-size: 200% }",
                "css/base.css" to "p.title { text-align: center; font-weight: bold }",
            ),
        )
        val (title, body) = blocksOf(file)
        assertEquals(Align.Center, title.align)
        assertEquals(2f, title.style.scale)
        assertTrue(title.styleOf("Harbour Day").bold)
        assertEquals(BlockStyle(), body.style)
        assertEquals(emptyList<Span>(), body.spans)
    }

    @Test
    fun headingsKeepTheirLevelAroundOtherElements() {
        val blocks = html("<h2><div>Part</div><span class=\"b\">One</span></h2><p>A</p>")
        assertEquals(listOf(2, 2, 0), blocks.map { it.heading })
        assertEquals(Align.Left, html("<h1>A</h1>", "h1 { text-align: left }")[0].align)
    }

    @Test
    fun laterAndMoreSpecificRulesWin() {
        val css = """
            /* .a { color: red } */ @media print { p { font-style: italic } }
            #x { font-weight: normal } p.a { font-weight: bold }
            .a { font-weight: normal } p { font-weight: normal; text-indent: 2em }
            a:hover, p::first-letter { font-size: 3em }
            .late { font-weight: normal !important }
            @media screen { .shown { font-style: italic } }
        """
        fun bold(attributes: String) =
            html("<p $attributes>Text</p>", css)[0].styleOf("Text").bold
        assertTrue(bold("class=\"a\""))
        assertEquals(false, bold("class=\"a\" id=\"x\""))
        assertEquals(false, bold("class=\"a late\""))
        assertTrue(bold("class=\"a\" id=\"x\" style=\"font-weight: 700\""))
        val shown = html("<p class=\"shown\">Text</p>", css).single()
        assertEquals(Span(0, 0, italic = true), shown.styleOf("Text"))
        assertEquals(2f, shown.style.indent)
    }

    @Test
    fun inlineStylesReachTheText() {
        val body = "<p>a <u>under</u> <del>gone</del> x<sup>2</sup> H<sub>2</sub>O " +
            "<code>run</code> <span style=\"font-variant: small-caps\">caps</span></p>"
        val block = html(body).single()
        assertEquals("a under gone x2 H2O run caps", block.text)
        assertEquals(Span(0, 0, underline = true), block.styleOf("under"))
        assertEquals(Span(0, 0, strike = true), block.styleOf("gone"))
        assertEquals(1, block.styleOf("2").raised)
        assertTrue(block.styleOf("run").monospace)
        assertTrue(block.styleOf("caps").smallCaps)
    }

    @Test
    fun onlyFixedWidthFontNamesAreMonospaced() {
        fun isMonospaced(family: String) =
            html("<p style=\"font-family:$family\">Mira left.</p>").single()
                .styleOf("Mira").monospace
        assertTrue(isMonospaced("DejaVu Sans Mono, monospace"))
        assertFalse(isMonospaced("Noto Serif, serif, Monomakh Unicode"))
    }

    @Test
    fun escapedSelectorsStayWhole() {
        val css = ".box&gt;p { font-weight: bold }"
        val blocks = html("<p>Mira left.</p><div class=\"box\"><p>Alone.</p></div>", css)
        assertFalse(blocks[0].styleOf("Mira").bold)
        assertTrue(blocks[1].styleOf("Alone").bold)
    }

    @Test
    fun largeFirstLettersDoNotEnlargeTheParagraph() {
        val body = "<p><span style=\"font-size:4em\">M</span>ira left.</p>"
        val block = html(body).single()
        assertEquals(1f, block.style.scale)
        assertEquals(1.3f, block.styleOf("M").scale)
    }

    @Test
    fun runningTextInAnySizeCountsAsNormal() {
        val blocks = html("<p>$STORY</p><h1>Big</h1>", "body { font-size: 12px }")
        val document = TextDocument(listOf(blocks), emptyList())
        assertEquals(0.75f, document.textScale)
        assertEquals(1f, TextDocument(emptyList(), emptyList()).textScale)
    }

    @Test
    fun listsHaveMarkersOutsideTheirText() {
        val blocks = html(
            "<ol start=\"3\" type=\"1\"><li>Three<ul><li>Dot</li></ul></li>" +
                "<li>Four</li></ol><ol style=\"list-style: upper-roman inside\">" +
                "<li><p>One</p></li></ol>" +
                "<ul style=\"list-style-type: none\"><li>Bare</li></ul>",
        )
        val expected =
            listOf(
                "Three" to "3.", "Dot" to "•", "Four" to "4.", "One" to "I.",
                "Bare" to "",
            )
        assertEquals(expected, blocks.map { it.text to it.style.marker })
        assertEquals(3f, blocks[1].style.margin)
        assertEquals("xiv", numeral(14, "lower-roman"))
        assertEquals("ab", numeral(28, "lower-alpha"))
    }

    @Test
    fun spaceRulesAndPageBreaksBelongToTheNextText() {
        val css = "p { margin: 1em 0 } .c { break-before: page; margin-left: 10px }"
        val blocks = html("<p>A</p><hr/><p>B</p><div class=\"c\"><p>C</p></div>", css)
        assertEquals(listOf(false, true, false), blocks.map { it.style.ruled })
        assertEquals(listOf(false, false, true), blocks.map { it.style.opensPage })
        assertEquals(listOf(1f, 1f, 1f), blocks.map { it.style.gap })
        assertEquals(0.625f, blocks[2].style.margin)
    }

    @Test
    fun tableCellsKnowTheirColumns() {
        val blocks = html(
            "<table><tr><th rowspan=\"2\">Port</th><th><p>Tide</p></th>" +
                "<td>Low</td></tr>" +
                "<tr><td colspan=\"2\">$STORY</td></tr></table><p>End</p>" +
                "<table><tr><td>Alone</td></tr></table>",
        )
        assertEquals(
            listOf("Port", "Tide", "Low", STORY, "End", "Alone"),
            blocks.map { it.text },
        )
        val cells = blocks.map { it.style.cell }
        assertEquals(listOf(0, 0, 0, 1, null, null), cells.map { it?.row })
        val (narrow, wide) = listOf(1f, 100f).map { ems ->
            cells.filterNotNull().map { it.columnIn(ems) }
        }
        for (columns in listOf(narrow, wide)) {
            assertEquals(0f, columns[0].left)
            assertEquals(columns[1].left, columns[3].left)
            assertEquals(1f, columns[2].left + columns[2].width, 0.001f)
            assertEquals(1f, columns[3].left + columns[3].width, 0.001f)
        }
        assertTrue(blocks[1].styleOf("Tide").bold)
    }

    @Test
    fun colorsAreKeptUnlessTheyAreTheOrdinaryOnes() {
        val css = ".note { background: #eef url(paper.png) }" +
            "b { color: rgb(200, 0, 50%) }"
        val (first, second) = html(
            "<div class=\"note\"><p style=\"color:#111\">Red <b>sky</b></p></div>" +
                "<p style=\"background:white\">A <mark>word</mark></p>",
            css,
        )
        assertEquals(0xEEEEFF, first.style.background)
        assertEquals(null, first.styleOf("Red").color)
        assertEquals(0xC8007F, first.styleOf("sky").color)
        assertEquals(null, second.style.background)
        assertEquals(0xFFEE88, second.styleOf("word").background)
        assertEquals(null, colorOf("rgba(9, 9, 9, 0)"))
        assertEquals(0xAABBCC, colorOf("#abc"))
    }

    @Test
    fun floatsAndInitialsBelongToTheirText() {
        val css = ".box { float: right; width: 30% } .box img { width: 100% }" +
            ".cap { float: left; font-size: 3em } .first::first-letter {" +
            "font-size: 4em; float: left }"
        val body = "<div class=\"box\"><img src=\"a.png\"/></div>" +
            "<p><span class=\"cap\">M</span>ira left.</p>" +
            "<p class=\"first\">“She came.</p>" +
            "<p><img src=\"b.png\"/></p>"
        val root = Jsoup.parse("<style>$css</style><body>$body</body>").body()
        val (image, cap, quoted, plain) = htmlBlocks(root, imagePath = { it })
        assertEquals(Align.Right to "30%", image.style.floats to image.style.width)
        assertEquals("Mira left.", cap.text)
        assertEquals(1 to 3f, cap.style.initial to cap.styleOf("M").scale)
        assertEquals(1f, cap.style.scale)
        assertEquals(2, quoted.style.initial)
        assertEquals(4f, quoted.styleOf("“S").scale)
        assertEquals(null, plain.style.floats)
    }

    private fun epub(name: String, meta: String, pages: Map<String, String>) = zipped(
        name,
        mapOf(
            "META-INF/container.xml" to
                "<container><rootfile full-path=\"book.opf\"/></container>",
            "book.opf" to "<package><metadata>$meta</metadata><manifest>" +
                pages.keys.joinToString("") {
                    "<item id=\"$it\" href=\"$it\" media-type=\"application/xhtml+xml\"/>"
                } + "</manifest><spine>" +
                pages.keys.joinToString("") { "<itemref idref=\"$it\"/>" } +
                "</spine></package>",
        ) + pages,
    )

    @Test
    fun linksLeadToPlacesInOtherFiles() {
        val pages = mapOf(
            "a.xhtml" to "<body><p>See <a href=\"b.xhtml#pier\">the pier</a>, " +
                "<a href=\"b.xhtml\">more</a> or " +
                "<a href=\"https://example.com/x\">web</a>" +
                "<a href=\"javascript:x()\"> no</a></p></body>",
            "b.xhtml" to "<body><p>First</p><p>Then <i id=\"pier\">here</i></p></body>",
        )
        val document = openDocument(epub("links.epub", "", pages)) as TextDocument
        val links = document.sections[0].single().links
        assertEquals(
            listOf("b.xhtml#pier", "b.xhtml", "https://example.com/x"),
            links.map { it.target },
        )
        assertEquals("the pier", "See the pier".substring(links[0].start, links[0].end))
        assertEquals(1 to 5, document.placeOf(links[0].target))
        assertEquals(1 to 0, document.placeOf(links[1].target))
        assertEquals(null, document.placeOf(links[2].target))
    }

    @Test
    fun fixedLayoutBooksShowTheirPages() {
        fun page(body: String) = "<html><head><meta name=\"viewport\" " +
            "content=\"width=900, height=600\"/></head><body>$body</body></html>"
        val pages = mapOf(
            "a.xhtml" to page("<p>One</p>"), "b.xhtml" to page(""),
            "c.xhtml" to page("<p>Three</p>"),
        )
        val meta = "<meta property=\"rendition:layout\">pre-paginated</meta>"
        val document = openDocument(epub("fixed.epub", meta, pages)) as FixedDocument
        assertEquals(3, document.pageCount)
        assertEquals(ImageSize(900, 600), document.sizeOf(0))
        assertTrue(document.isWide(1))
        assertEquals(listOf(0, 0, 1), List(3, document::sectionOf))
        assertEquals(listOf(0, 2), List(2, document::pageOf))
        val opened = Progress("fixed.epub", section = 1, offset = 0)
        assertEquals(2, document.pageOf(opened.copy(page = 40)))
        assertEquals(1, document.pageOf(opened.copy(section = 0, page = 1)))
        val comic = ComicDocument(listOf("1.png", "2.png", "3.png")) { null }
        assertEquals(2, comic.pageOf(opened.copy(section = 0, page = 2)))
        assertEquals("application/xhtml+xml", document.fileOf("c.xhtml")?.type)
        assertEquals("Three", textOf(document)!!.sections[1].single().text)
    }

    @Test
    fun embeddedFontsAreFoundAndMadeReadable() {
        val css = "@font-face { font-family: 'Sea Type'; font-weight: bold; " +
            "src: url(Sea.woff2), url(\"Fonts/Sea.OTF\") }" +
            "p { font-family: Unknown, \"sea type\", serif }"
        val sheets = StyleSheets()
        val page = Jsoup.parse("<style>$css</style><p>Text</p>").body()
        val block = htmlBlocks(page, sheets, "text/a.html").single()
        val face = FontFace("sea type", "text/Fonts/Sea.OTF", bold = true, italic = false)
        assertEquals(listOf(face), sheets.fonts)
        assertEquals("sea type", block.styleOf("Text").font)

        val font = ByteArray(2000) { it.toByte() }
        val hidden = listOf(
            "http://www.idpf.org/2008/embedding" to "urn:x: 1",
            "http://ns.adobe.com/pdf/enc#RC" to
                "urn:uuid:00112233-4455-6677-8899-aabbccddeeff",
        )
        for ((method, name) in hidden) {
            val key = fontKey(method, listOf(name))!!
            val covered = key.shown(font)
            assertEquals(false, covered.contentEquals(font))
            assertArrayEquals(font, key.shown(covered))
            assertEquals(font.last(), covered.last())
        }
        assertEquals(null, fontKey("other", listOf("x")))

        val covered = fontKey(hidden[0].first, listOf("urn:y"))!!.shown(font)
        val encryption = """<encryption xmlns:enc="e"><enc:EncryptedData>
            <enc:EncryptionMethod Algorithm="${hidden[0].first}"/><enc:CipherData>
            <enc:CipherReference URI="fonts/sea.ttf"/></enc:CipherData>
            </enc:EncryptedData></encryption>"""
        val entries = mapOf(
            "META-INF/container.xml" to
                "<container><rootfile full-path=\"book.opf\"/></container>",
            "META-INF/encryption.xml" to encryption,
            "book.opf" to "<package unique-identifier=\"id\"><metadata>" +
                "<dc:identifier>other</dc:identifier><dc:identifier id=\"id\">urn:y" +
                "</dc:identifier></metadata></package>",
        ).mapValues { it.value.toByteArray() } + ("fonts/sea.ttf" to covered)
        ZipBook(zip(folder.newFile("fonts.epub"), entries)).use {
            assertArrayEquals(font, it.bytes("fonts/sea.ttf"))
        }
    }

    @Test
    fun compressedFontsAreUnpacked() {
        val table = ByteArray(301) { 7 }
        val packed = ByteArrayOutputStream()
            .also { DeflaterOutputStream(it).use { output -> output.write(table) } }
            .toByteArray()
        val woff = ByteBuffer.allocate(64 + packed.size).put("wOFF".toByteArray())
            .putInt(0x00010000).putInt(0).putShort(1).put(ByteArray(30))
            .put("cmap".toByteArray()).putInt(64).putInt(packed.size).putInt(301)
            .putInt(5).put(packed).array()
        val font = ByteBuffer.wrap(plainFont(woff))
        assertEquals(0x00010000 to 1, font.getInt(0) to font.getShort(4).toInt())
        assertEquals(28 to 301, font.getInt(20) to font.getInt(24))
        assertArrayEquals(table, font.array().copyOfRange(28, 329))
        assertEquals(0, font.capacity() % 4)

        val record = ByteBuffer.allocate(24 + packed.size).put("FONT".toByteArray())
            .putInt(301).putInt(1).putInt(24).putInt(0).putInt(24).put(packed).array()
        assertArrayEquals(table, plainFont(record))
    }

    @Test
    fun linksAndColorsOfOtherFormats() {
        val rtf = """{\rtf1{\colortbl;\red255\green0\blue0;}{\*\bkmkstart top}Top\par
            |{\field{\*\fldinst HYPERLINK "https://example.com"}{\fldrslt Web}}\par
            |{\field{\*\fldinst HYPERLINK \\l "top"}{\fldrslt Up}} {\cf1 red}\par}
        """.trimMargin()
        val written = openDocument(write("links.rtf", rtf)) as TextDocument
        val (_, web, up) = written.sections.flatten()
        assertEquals("https://example.com", web.links.single().target)
        assertEquals(0 to 0, written.placeOf(up.links.single().target))
        assertEquals("Up red", up.text)
        assertEquals(0xFF0000, up.styleOf("red").color)

        val markdown = "# The Old Pier\n\n[up](#the-old-pier) <https://example.com/a_b_c>"
        val marked = openDocument(write("links.md", markdown)) as TextDocument
        val links = marked.sections.flatten()[1].links
        assertEquals(0 to 0, marked.placeOf(links[0].target))
        assertEquals("https://example.com/a_b_c", links[1].target)

        val document = """<w:document><w:body><w:p><w:bookmarkStart w:name="x"/><w:r>
            <w:rPr><w:color w:val="00FF00"/><w:highlight w:val="yellow"/></w:rPr>
            <w:t>Green</w:t></w:r></w:p><w:p><w:hyperlink w:anchor="x"><w:r><w:t>In</w:t>
            </w:r></w:hyperlink><w:hyperlink r:id="r1"><w:r><w:t>Out</w:t></w:r>
            </w:hyperlink></w:p></w:body></w:document>"""
        val relations =
            "<Relationships><Relationship Id=\"r1\" TargetMode=\"External\" " +
                "Target=\"https://example.com/\"/></Relationships>"
        val file = zipped(
            "links.docx",
            mapOf(
                "word/document.xml" to document,
                "word/_rels/document.xml.rels" to relations,
            ),
        )
        val (green, both) = blocksOf(file)
        assertEquals(
            0x00FF00 to 0xFFFF00,
            green.styleOf("Green").run { color to background },
        )
        assertEquals(listOf("#x", "https://example.com/"), both.links.map { it.target })
        assertEquals(listOf("", "#x"), green.ids)

        val odt = """<office:document><office:text><text:p><text:bookmark text:name="x"/>One
            </text:p><text:p><text:a xlink:href="#x">Back</text:a></text:p></office:text>
            </office:document>"""
        val flat = openDocument(write("links.fodt", odt)) as TextDocument
        val back = flat.sections.flatten()[1].links.single()
        assertEquals(0 to 0, flat.placeOf(back.target))
    }

    @Test
    fun preformattedTextKeepsItsLinesAndHiddenTextIsLeftOut() {
        val blocks = html(
            "<pre>if a:\n    b()</pre><p>Seen<span class=\"h\"> never</span></p>",
            ".h { display: none }",
        )
        assertEquals(listOf("if a:\n    b()", "Seen"), blocks.map { it.text })
        val heading = html("<h2 class=\"h\">Colophon</h2>", ".h { display: none }")
        assertEquals("Colophon", heading.single().text)
    }

    @Test
    fun styleSheetsThatImportEachOtherLoadOnce() {
        val files = mapOf(
            "a.css" to "@import 'b.css'; p { font-style: italic }",
            "b.css" to "@import 'a.css'; p { font-weight: bold }",
        )
        val sheets = StyleSheets(read = files::get)
        val page = "<link rel=\"stylesheet\" href=\"a.css\"><p>Text</p>"
        val block = htmlBlocks(Jsoup.parse(page).body(), sheets, "page.html").single()
        assertEquals(Span(0, 0, bold = true, italic = true), block.styleOf("Text"))
    }

    @Test
    fun docxFormattingComesFromStylesListsTablesAndNotes() {
        val styles = """<w:styles>
            <w:style w:type="paragraph" w:styleId="Base"><w:rPr><w:b/></w:rPr></w:style>
            <w:style w:type="paragraph" w:styleId="Quote"><w:basedOn w:val="Base"/>
              <w:pPr><w:jc w:val="right"/></w:pPr><w:rPr><w:sz w:val="48"/></w:rPr></w:style>
            </w:styles>"""
        val numbering = """<w:numbering><w:abstractNum w:abstractNumId="7">
            <w:lvl w:ilvl="0"><w:start w:val="1"/><w:numFmt w:val="decimal"/>
              <w:lvlText w:val="%1."/><w:pPr><w:ind w:left="720"/></w:pPr></w:lvl>
            <w:lvl w:ilvl="1"><w:numFmt w:val="lowerLetter"/><w:lvlText w:val="%1%2)"/>
            </w:lvl></w:abstractNum>
            <w:num w:numId="1"><w:abstractNumId w:val="7"/></w:num></w:numbering>"""
        fun item(level: Int, text: String) =
            "<w:p><w:pPr><w:numPr><w:ilvl w:val=\"$level\"/><w:numId w:val=\"1\"/>" +
                "</w:numPr></w:pPr><w:r><w:t>$text</w:t></w:r></w:p>"

        fun cell(text: String) = "<w:tc><w:p><w:r><w:t>$text</w:t></w:r></w:p></w:tc>"
        val document = """<w:document><w:body>
            <w:p><w:pPr><w:pStyle w:val="Quote"/></w:pPr><w:r><w:t>Said</w:t></w:r></w:p>
            ${item(0, "First")}${item(1, "Inner")}${item(0, "Second")}
            <w:tbl><w:tr>${cell("Left")}${cell("Right")}</w:tr></w:tbl>
            <w:p><w:r><w:t>Word</w:t></w:r><w:r><w:footnoteReference w:id="2"/></w:r></w:p>
            <w:p><w:r><w:rPr><w:u w:val="single"/></w:rPr><w:t>Line</w:t></w:r></w:p>
            </w:body></w:document>"""
        val notes =
            "<w:footnotes><w:footnote w:id=\"2\"><w:p><w:r><w:t>A note</w:t></w:r>" +
                "</w:p></w:footnote></w:footnotes>"
        val file = zipped(
            "paper.docx",
            mapOf(
                "word/document.xml" to document, "word/styles.xml" to styles,
                "word/numbering.xml" to numbering, "word/footnotes.xml" to notes,
            ),
        )
        val blocks = blocksOf(file)
        assertEquals(Align.Right, blocks[0].align)
        assertEquals(2f, blocks[0].style.scale)
        assertTrue(blocks[0].styleOf("Said").bold)
        assertEquals(
            listOf("1.", "1a)", "2."),
            blocks.subList(1, 4).map {
                it.style.marker
            },
        )
        assertEquals(3f, blocks[1].style.margin)
        assertEquals(listOf("Left", "Right"), blocks.subList(4, 6).map { it.text })
        assertEquals(blocks[4].style.cell?.row, blocks[5].style.cell?.row)
        assertEquals(listOf(Note(4, 5, "A note")), blocks.with("Word").notes)
        assertTrue(blocks.with("Line").styleOf("Line").underline)
    }

    @Test
    fun openDocumentFormattingComesFromParentStylesListsAndNotes() {
        val content = """<office:document><office:automatic-styles>
            <style:style style:name="Base" style:family="paragraph">
              <style:paragraph-properties fo:text-align="center"/></style:style>
            <style:style style:name="P1" style:family="paragraph"
              style:parent-style-name="Base">
              <style:text-properties fo:font-size="24pt"/></style:style>
            <style:style style:name="T1" style:family="text"><style:text-properties
              fo:font-style="italic" style:text-underline-style="solid"/></style:style>
            <text:list-style style:name="L1"><text:list-level-style-number text:level="1"
              style:num-format="a"/></text:list-style></office:automatic-styles>
            <office:body><office:text><text:p text:style-name="P1">Title</text:p>
            <text:p>Some <text:span text:style-name="T1">words</text:span><text:note>
              <text:note-citation>1</text:note-citation><text:note-body><text:p>Aside
              </text:p></text:note-body></text:note></text:p>
            <text:list text:style-name="L1"><text:list-item><text:p>Item</text:p>
            </text:list-item></text:list></office:text></office:body></office:document>"""
        val (title, words, item) = blocksOf(write("essay.fodt", content))
        assertEquals(Align.Center to 2f, title.align to title.style.scale)
        assertEquals("Some words1", words.text)
        assertEquals(Span(0, 0, italic = true, underline = true), words.styleOf("words"))
        assertEquals("Aside", words.notes.single().text)
        assertEquals("a.", item.style.marker)
    }

    @Test
    fun rtfKeepsFormattingHeadingsImagesTablesAndNotes() {
        val source = """{\rtf1\ansi{\fonttbl{\f0 Times;}{\f1\fcharset204 Times;}}
            |{\stylesheet{\s1\outlinelevel0 heading 1;}}
            |\pard\s1\qc Title\par\pard\plain Plain {\b bold} {\i\ul both} x{\super 2}\par
            |\pard\qr\li720\fs48 Large\par\pard\plain\f1 \'cc\'e8\'f0\f0\par
            |{\*\shppict{\pict\pngblip 89504e47
            |0d}}\par\trowd\intbl One\cell Two\cell\row
            |\pard Word{\super\chftn}{\footnote \pard A note}\par
            |{\listtext \bullet\tab}Item\par}
        """.trimMargin()
        val document = openDocument(write("story.rtf", source)) as TextDocument
        val blocks = document.sections.flatten()
        assertEquals(1, blocks.with("Title").heading)
        val plain = blocks.with("Plain")
        assertTrue(plain.styleOf("bold").bold)
        assertEquals(Span(0, 0, italic = true, underline = true), plain.styleOf("both"))
        assertEquals(1, plain.styleOf("2").raised)
        val large = blocks.with("Large")
        assertEquals(Align.Right to 2f, large.align to large.style.scale)
        assertNotNull(blocks.with("Мир"))
        val image = document.image(blocks.first { it.image != null }.image!!)
        assertArrayEquals(byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d), image)
        assertEquals(0f, blocks.with("One").style.cell?.words?.left)
        assertNotNull(blocks.with("Two").style.cell)
        assertEquals("A note", blocks.with("Word").notes.single().text)
        assertEquals("•", blocks.with("Item").style.marker)
    }

    @Test
    fun fictionBookKeepsStylesVersesTablesAndNotes() {
        val source = """<FictionBook><body><section><title><p>One</p></title>
            <epigraph><p>Motto</p><text-author>Ann Author</text-author></epigraph>
            <p>A <emphasis>soft</emphasis> <style name="x">word</style><a l:href="#n1"
            type="note">1</a></p><empty-line/><poem><stanza><v>Verse</v></stanza></poem>
            <table><tr><td>Left</td><td>Right</td></tr></table></section></body>
            <body name="notes"><section id="n1"><title><p>1</p></title><p>Far away</p>
            </section></body></FictionBook>"""
        val blocks = blocksOf(write("story.fb2", source))
        val expected =
            listOf(
                "One", "Motto", "Ann Author", "A soft word1", "Verse",
                "Left", "Right",
            )
        assertEquals(expected, blocks.map { it.text })
        assertEquals(1, blocks[0].heading)
        assertEquals(Align.Right, blocks[2].align)
        assertTrue(blocks[3].styleOf("soft").italic)
        assertEquals("Far away", blocks[3].notes.single().text)
        assertEquals(1f, blocks[4].style.gap)
    }

    @Test
    fun markdownBecomesFormattedText() {
        val source = """
            |Harbour Day
            |===========
            |
            |A **bold** and _soft
            |word_, `a*b*c`, \*plain\* and [a link](https://example.com).
            |
            |- One
            |  1. Inner
            |- Two
            |
            |> *** Quoted ***
            |
            |---
            |
            || Name | Age |
            ||---|---|
            || Mira | 9 |
            |
            |```
            |x  = 1
            |```
        """.trimMargin()
        val blocks = blocksOf(write("notes.md", source))
        val expected = listOf(
            "Harbour Day", "A bold and soft word, a*b*c, *plain* and a link.", "One",
            "Inner", "Two", "*** Quoted ***", "Name", "Age", "Mira", "9", "x  = 1",
        )
        assertEquals(expected, blocks.map { it.text })
        assertEquals(1, blocks[0].heading)
        assertTrue(blocks[1].styleOf("bold").bold)
        assertTrue(blocks[1].styleOf("soft word").italic)
        assertEquals(listOf("•", "1.", "•"), blocks.subList(2, 5).map { it.style.marker })
        assertTrue(blocks[6].style.ruled)
    }

    @Test
    fun exportedBooksKeepTheirFormatting() {
        val css = ".t { font-size: 2em; text-align: right } p { margin: 1em }"
        val body = "<h2>Day</h2><p class=\"t\">Large</p>" +
            "<p>$STORY x<sup>2</sup> <u>u</u></p>"
        val blocks = html(body, css)
        val document = TextDocument(listOf(blocks), listOf(Chapter("Day", 0)))
        val book =
            VoicedBook("Paper", "Ann Author", "en", document, emptyList(), emptyList())
        val file = folder.newFile("export.epub")
        file.outputStream().use { writeEpub(book, it) }
        val read = blocksOf(file)
        assertEquals(blocks.map { it.text }, read.map { it.text })
        assertEquals(blocks.map { it.align }, read.map { it.align })
        assertEquals(blocks.map { it.spans }, read.map { it.spans })
        assertEquals(blocks.map { it.style.scale }, read.map { it.style.scale })
    }
}
