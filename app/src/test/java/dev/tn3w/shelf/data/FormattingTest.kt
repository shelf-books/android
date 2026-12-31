// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import org.jsoup.Jsoup
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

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
    fun shortTableRowsStayOnOneLine() {
        val long = STORY.repeat(3)
        val blocks = html(
            "<table><tr><th>Name</th><th><p>Age</p></th></tr>" +
                "<tr><td>$long</td><td>Other</td></tr></table>",
        )
        assertEquals(listOf("Name\u2003Age", long, "Other"), blocks.map { it.text })
        assertTrue(blocks[0].styleOf("Age").bold)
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
        assertEquals("Left\u2003Right", blocks[4].text)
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
        assertNotNull(blocks.with("One\u2003Two"))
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
                "Left\u2003Right",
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
            "Inner", "Two", "*** Quoted ***", "Name\u2003Age", "Mira\u20039", "x  = 1",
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
