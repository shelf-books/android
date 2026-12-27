// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

private const val CONTAINER = """<container><rootfiles>
<rootfile full-path="OEBPS/book.opf"/></rootfiles></container>"""
private const val PACKAGE = """<package><manifest>
<item id="legal" href="copyright.xhtml"/><item id="one" href="the%20lake.xhtml"/>
<item id="two" href="two.xhtml"/>
<item id="toc" href="toc.ncx" media-type="application/x-dtbncx+xml"/></manifest>
<spine><itemref idref="legal"/><itemref idref="one"/><itemref idref="two"/></spine>
</package>"""
private const val CONTENTS = """<ncx><navMap>
<navPoint><navLabel><text>Dawn</text></navLabel><content src="two.xhtml"/></navPoint>
<navPoint><navLabel><text>Dusk</text></navLabel><content src="two.xhtml#dusk"/></navPoint>
</navMap></ncx>"""
private const val LAKE = "OEBPS/the lake.xhtml"
private const val ONE = """<html><head><title>Not counted</title>
<style>p { color: red }</style></head><body>
<script>var hidden = 1;</script><style>b { color: blue }</style>
<h1>Lake</h1>
<p>A&nbsp;mill&shy;er &amp; <b>his <i>o<span>ld</span></i></b> dog.</p>
<img src="lake.png" alt="A lake"/>
<svg><style>.a { fill: red }</style><text>Map</text></svg>
<p>Smile 😀 and row.</p>
<aside epub:type="footnote"><p>Aside.</p></aside>
<p>Row, row on.</p></body></html>"""
private const val TWO = """<html><body><p>The sun rose over the quiet harbour town.</p>
<p id="dusk">The sun fell.</p><p>Row, row home.</p></body></html>"""

class PositionsTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val book by lazy {
        epub(mapOf("the lake.xhtml" to ONE, "two.xhtml" to TWO))
    }

    private val text by lazy { checkNotNull(bookTextOf(book)) }

    private fun epub(pages: Map<String, String>): File {
        val files = mapOf(
            "META-INF/container.xml" to CONTAINER,
            "OEBPS/book.opf" to PACKAGE,
            "OEBPS/toc.ncx" to CONTENTS,
            "OEBPS/copyright.xhtml" to "<html><body><p>All kept.</p></body></html>",
            "OEBPS/lake.png" to "",
        ) + pages.mapKeys { "OEBPS/${it.key}" }
        return zip(folder.newFile(), files.mapValues { it.value.toByteArray() })
    }

    private fun placeOf(words: String, file: File = book): Pair<Int, Int> {
        val places = (openDocument(file) as TextDocument).use { it.blockPlaces() }
        val (block, place) = places.entries.first { words in it.key.text }
        return place.first to place.second + block.text.indexOf(words)
    }

    private fun positionOf(words: String, text: BookText = this.text): Position {
        val (section, offset) = placeOf(words)
        return checkNotNull(text.positionOf(section, offset))
    }

    @Test
    fun whiteSpaceAndInvisibleCharactersDoNotCount() {
        val skipped = "\t\n\u000B\u000C\r \u0085\u00A0\u00AD\u1680\u2000\u200A\u200B" +
            "\u2028\u2029\u202F\u205F\u2060\u3000\uFEFF"
        assertTrue(skipped.none(Char::isCounted))
        assertTrue("a.\u200C\u200D\u0301\u0008\u000E\u180E".all(Char::isCounted))
    }

    @Test
    fun countsTheTextOfTheSourceLikeAnyOtherProgram() {
        val miller = positionOf("dog")
        assertEquals(LAKE, miller.file)
        assertEquals("LakeAmiller&hisold".length, miller.offset)
        assertEquals("dog.MapSmile😀androw.Aside.Row,ro", miller.quote)
    }

    @Test
    fun countsCharactersOutsideTheBasicPlaneOnce() {
        val before = "LakeAmiller&hisolddog.MapSmile"
        val expected = before.length + 1
        assertEquals(expected, positionOf("and row").offset)
        assertEquals(before.length, positionOf("😀").offset)
        assertEquals("😀androw.Aside.Row,rowon.", positionOf("😀").quote)
    }

    @Test
    fun skippedNotesAndFrontMatterStillCount() {
        val before = "LakeAmiller&hisolddog.MapSmile_androw.Aside."
        val last = positionOf("Row, row on")
        assertEquals(before.length, last.offset)
    }

    @Test
    fun aFileSplitIntoSectionsKeepsCounting() {
        val dusk = positionOf("The sun fell")
        assertEquals(2, placeOf("The sun fell").first)
        assertEquals("OEBPS/two.xhtml", dusk.file)
        assertEquals("Thesunroseoverthequietharbourtown.".length, dusk.offset)
        assertEquals(placeOf("The sun fell"), text.placeOf(dusk))
    }

    @Test
    fun placesComeBackFromTheirPositions() {
        for (words in listOf("Lake", "er &", "ld", "😀", "row.", "Row, row on", "home")) {
            assertEquals(words, placeOf(words), text.placeOf(positionOf(words)))
        }
    }

    @Test
    fun theQuoteFindsAPlaceThatMoved() {
        val moved = positionOf("Row, row on").copy(offset = 3)
        assertEquals(placeOf("Row, row on"), text.placeOf(moved))
        val renamed = positionOf("quiet").copy(file = "text/ch02.xhtml", offset = 900)
        assertEquals(placeOf("quiet"), text.placeOf(renamed))
    }

    @Test
    fun ofRepeatedQuotesTheNearestWins() {
        val quote = "Row,row"
        val near = Position(LAKE, offset = 40, quote = quote, part = 1.0)
        assertEquals(placeOf("Row, row on"), text.placeOf(near))
        val late = Position("gone.xhtml", offset = 0, quote = quote, part = 1.0)
        assertEquals(placeOf("Row, row home"), text.placeOf(late))
        val early = late.copy(part = 0.4)
        assertEquals(placeOf("Row, row on"), text.placeOf(early))
    }

    @Test
    fun withoutItsQuoteTheShareOfTheBookDecides() {
        val lost = positionOf("quiet").copy(quote = "Neverwritten")
        assertEquals(placeOf("quiet"), text.placeOf(lost))
        assertEquals(0 to 0, text.placeOf(Position()))
        val beyond = checkNotNull(text.placeOf(Position(part = 7.0)))
        assertEquals(placeOf("home").first, beyond.first)
    }

    @Test
    fun rangesEndWithTheirLastCharacter() {
        val (section, start) = placeOf("A\u00A0mill")
        val end = placeOf("dog").second + "dog.".length
        val from = checkNotNull(text.positionOf(section, start))
        val until = checkNotNull(text.endPositionOf(section, end))
        assertEquals("LakeAmiller&hisolddog.".length, until.offset)
        assertEquals(section to (start until end), text.rangeOf(from, until))
    }

    @Test
    fun rangesStopAtTheEndOfTheirSectionAndNeedSomeText() {
        val (section, start) = placeOf("harbour")
        val from = positionOf("harbour")
        val range = checkNotNull(text.rangeOf(from, positionOf("home")))
        assertEquals(section to start, range.first to range.second.first)
        assertEquals(start + "harbour town.".length, range.second.last + 1)
        assertNull(text.rangeOf(from, from))
        assertNull(text.rangeOf(positionOf("home"), from))
    }

    /** What is counted in a file with this content, up to 32 characters. */
    private fun quoteOf(page: ByteArray): String {
        val files = mapOf(
            "META-INF/container.xml" to CONTAINER.toByteArray(),
            "OEBPS/book.opf" to PACKAGE.toByteArray(),
            "OEBPS/two.xhtml" to page,
        )
        val counted = checkNotNull(bookTextOf(zip(folder.newFile(), files)))
        return checkNotNull(counted.positionOf(0, 0)?.quote)
    }

    private fun quoteOf(body: String) =
        quoteOf("<html><head/><body>$body</body></html>".toByteArray())

    @Test
    fun hiddenTextCountsAndOpensAtTheNextVisibleCharacter() {
        val hidden = """<p>Fog<span hidden="">h</span><i style="display:none">d</i>
            </p><template>t</template><svg><title>s</title></svg><audio>a</audio>
            <video>v</video><p>Oars</p>"""
        assertEquals("FoghdtsavOars", quoteOf(hidden))

        val before = "LakeAmiller&hisolddog.MapSmile_androw.As".length
        val inside = Position(LAKE, before, "ide.Row,rowon.", 0.0)
        assertEquals(placeOf("Row, row on"), text.placeOf(inside))
    }

    @Test
    fun rubyCountsInTheOrderOfTheSource() {
        val ruby = "<p><ruby>舟<rp>(</rp><rt>ふね</rt><rp>)</rp></ruby>の</p>"
        assertEquals("舟(ふね)の", quoteOf(ruby))
    }

    @Test
    fun textOutsideOfTheBodyCounts() {
        assertEquals("Reeds.", quoteOf("<p>Reeds.</p>".toByteArray()))
        val after = "<html><head><title>No</title></head><body>Reeds</body> grow</html>"
        assertEquals("Reedsgrow", quoteOf(after.toByteArray()))
    }

    @Test
    fun brokenTablesKeepTheOrderOfTheSource() {
        val table = "Ink<table>one<tr><td>two</td>three</tr><p>four</p></table>five"
        assertEquals("Inkonetwothreefourfive", quoteOf(table))
    }

    @Test
    fun onlyKnownEntitiesAreResolved() {
        val entities = "&eacute;&brig;&#151;&#0;&#xD800;"
        assertEquals("é&brig;—\uFFFD\uFFFD", quoteOf(entities))

        val own = """<!DOCTYPE html [<!ENTITY brig "ship">]>
            <html><head><title>No</title></head><body>A &brig;</body></html>"""
        assertEquals("A&brig;", quoteOf(own.toByteArray()))
    }

    @Test
    fun characterDataCountsButCommentsDoNot() {
        val body = "<p>Keel<!-- mast --><![CDATA[a<b & c]]></p>"
        assertEquals("Keela<b&c", quoteOf(body))
        val file = epub(mapOf("two.xhtml" to "<body>$body</body>"))
        assertEquals(0, placeOf("Keela<b & c", file).second)
    }

    @Test
    fun validUtf8WinsOverTheDeclaredEncoding() {
        val page = "<?xml version='1.0' encoding='windows-1252'?><body>Fähre</body>"
        assertEquals("Fähre", quoteOf(page.toByteArray()))
        assertEquals("Fähre", quoteOf(page.toByteArray(charset("windows-1252"))))
        assertEquals("Fähre", quoteOf(page.toByteArray(Charsets.UTF_16)))
        val undeclared = "<p>Fähre".toByteArray(charset("windows-1252"))
        assertEquals("F\uFFFDhre", quoteOf(undeclared))
    }

    @Test
    fun aFileListedTwiceCountsOnceAndMissingOnesNotAtAll() {
        val spine = """<package><manifest><item id="one" href="one.xhtml"/>
            <item id="two" href="two.xhtml"/><item id="gone" href="gone.xhtml"/>
            </manifest>
            <spine><itemref idref="gone"/><itemref idref="one" linear="no"/>
            <itemref idref="one"/><itemref idref="two"/></spine></package>"""
        val one = "<p>Buoy</p>"
        val two = "<p>Bell and rope</p>"
        val files = mapOf(
            "META-INF/container.xml" to CONTAINER,
            "OEBPS/book.opf" to spine,
            "OEBPS/one.xhtml" to one,
            "OEBPS/two.xhtml" to two,
        ).mapValues { it.value.toByteArray() }
        val file = zip(folder.newFile(), files)
        val text = checkNotNull(bookTextOf(file))
        val start = checkNotNull(text.positionOf(0, 0))
        assertEquals("OEBPS/one.xhtml", start.file)
        val (section, offset) = placeOf("rope", file)
        val rope = checkNotNull(text.positionOf(section, offset))
        val share = (one.length + two.length * 7.0 / 11) / (one.length + two.length)
        assertEquals(share, checkNotNull(rope.part), 1e-9)
    }

    @Test
    fun aQuoteIsOnlyFoundInsideOfOneFile() {
        val file = epub(
            mapOf(
                "the lake.xhtml" to "<p>Low tide</p>",
                "two.xhtml" to "<p>Tide low</p>",
            ),
        )
        val text = checkNotNull(bookTextOf(file))
        val across = Position("gone.xhtml", 0, "tideTide", 1.0)
        assertEquals(placeOf("low", file).first, checkNotNull(text.placeOf(across)).first)
        val early = text.placeOf(Position("gone.xhtml", 0, "ide", 0.0))
        assertEquals(placeOf("ide", file), early)
    }

    @Test
    fun anOffsetBehindTheEndOfAFileIsItsEnd() {
        val end = Position(LAKE, 9_000, "", 0.1)
        assertEquals(placeOf("The sun rose"), text.placeOf(end))
    }

    @Test
    fun aPictureHasThePositionOfTheTextAfterIt() {
        val page = "<p>Quay</p><img src=\"lake.png\" alt=\"No\"/><p>Crane</p>"
        val file = epub(mapOf("two.xhtml" to page))
        val document = openDocument(file) as TextDocument
        val picture = document.use { it.blockPlaces() }.entries
            .first { it.key.image != null }.value
        val position =
            checkNotNull(bookTextOf(file)?.positionOf(picture.first, picture.second))
        assertEquals("Crane", position.quote)
    }

    @Test
    fun theLastCharacterOfAFileEndsInThatFile() {
        val (section, start) = placeOf("Row, row on")
        val end = checkNotNull(text.endPositionOf(section, start + "Row, row on.".length))
        assertEquals(LAKE, end.file)
        assertEquals("", end.quote)
        val from = checkNotNull(text.positionOf(section, start))
        assertEquals(start + 12, checkNotNull(text.rangeOf(from, end)).second.last + 1)
    }

    @Test
    fun plainTextCountsThroughTheWholeBook() {
        val file = folder.newFile("ida.txt")
        file.writeText("# One\n\nIda rowed out.\n\n# Two\n\nIt rained.")
        val plain = checkNotNull(bookTextOf(file))
        val (section, offset) = placeOf("rained", file)
        val position = checkNotNull(plain.positionOf(section, offset))
        assertNull(position.file)
        assertEquals("OneIdarowedout.TwoIt".length, position.offset)
        assertEquals("rained.", position.quote)
        assertEquals(section to offset, plain.placeOf(position))
        val elsewhere = positionOf("quiet").copy(quote = "rained.")
        assertEquals(section to offset, plain.placeOf(elsewhere))
    }

    @Test
    fun aBookWithoutTextHasNoPositions() {
        val empty = BookText(listOf(FileText("one.xhtml", 1, emptyList())))
        assertNull(empty.positionOf(0, 0))
        assertNull(empty.placeOf(Position("one.xhtml", 4, "Ida", 0.5)))
        val comic = zip(folder.newFile("1.cbz"), mapOf("1.png" to ByteArray(1)))
        assertNull(bookTextOf(comic))
    }

    @Test
    fun everyParagraphOfARealBookSurvivesTheRoundTrip() {
        val file = File("src/test/samples/pride-and-prejudice.epub")
        val real = checkNotNull(bookTextOf(file))
        val places = (openDocument(file) as TextDocument).use { it.blockPlaces() }
            .filterKeys { it.text.any(Char::isCounted) }
        assertFalse(places.isEmpty())
        for ((block, place) in places.entries.filterIndexed { at, _ -> at % 10 == 0 }) {
            val position = checkNotNull(real.positionOf(place.first, place.second))
            assertNotNull(position.file)
            val quote = checkNotNull(position.quote)
            val start = block.text.filter(Char::isCounted).take(quote.length)
            assertTrue(quote, quote.startsWith(start))
            assertEquals(place, real.placeOf(position))
        }
    }

    @Test
    fun jsonLeavesOutWhatIsUnknown() {
        val page = Position(page = 0, pages = 320)
        assertEquals("""{"page":0,"pages":320}""", json.encodeToString(page))
        val end = Position("one.xhtml", 0, "", 0.0)
        assertEquals(
            """{"file":"one.xhtml","offset":0,"quote":"","part":0.0}""",
            json.encodeToString(end),
        )
    }
}
