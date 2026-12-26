// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

private const val CONTAINER =
    """<container><rootfiles><rootfile full-path="OPS/book.opf"/></rootfiles></container>"""
private const val PACKAGE = """
<package xmlns:dc="http://purl.org/dc/elements/1.1/"><metadata>
<dc:title>The Paper Garden</dc:title></metadata><manifest>
<item id="nav" href="nav.xhtml" properties="nav" media-type="application/xhtml+xml"/>
<item id="one" href="text/one.xhtml" media-overlay="o1" media-type="application/xhtml+xml"/>
<item id="two" href="text/two.xhtml" media-overlay="o2" media-type="application/xhtml+xml"/>
<item id="o1" href="smil/one.smil" media-type="application/smil+xml"/>
<item id="o2" href="smil/two.smil" media-type="application/smil+xml"/>
</manifest><spine><itemref idref="one"/><itemref idref="two"/></spine></package>"""
private const val NAV = """<html><body><nav epub:type="toc"><ol>
<li><a href="text/one.xhtml">Seeds</a></li><li><a href="text/two.xhtml">Leaves</a></li>
</ol></nav></body></html>"""
private const val ONE = """<html><body><section id="all"><h1 id="t1">Seeds</h1>
<p><span id="s1">Mira planted a </span><em id="s2">paper</em><span id="s3"> seed.</span>
<span id="pb" epub:type="pagebreak" title="2"></span>
<span id="s4">It rained ink<a epub:type="noteref" href="#fn">1</a>.</span></p>
<aside epub:type="footnote" id="fn"><p id="f1">Blue ink, of course.</p></aside>
<table><tr><td id="c1">Monday</td><td id="c2">Rain</td></tr></table>
</section></body></html>"""
private const val TWO = """<html><body><h1>Leaves</h1>
<p id="p1">The first leaf opened. It held a map.</p></body></html>"""
private const val FIRST_SMIL = """<smil xmlns:epub="http://www.idpf.org/2007/ops"><body>
<seq epub:textref="../text/one.xhtml" epub:type="bodymatter chapter">
<par><text src="../text/one.xhtml#t1"/><audio src="../audio/a.mp3" clipEnd="2s"/></par>
<par><text src="../text/one.xhtml#s1"/>
<audio src="../audio/a.mp3" clipBegin="0:00:02.000" clipEnd="0:00:03.500"/></par>
<par><text src="../text/one.xhtml#s2"/>
<audio src="../audio/a.mp3" clipBegin="3500ms" clipEnd="4s"/></par>
<par><text src="../text/one.xhtml#s3"/><audio src="../audio/a.mp3" clipBegin="4s"/></par>
<par epub:type="pagebreak"><text src="../text/one.xhtml#pb"/>
<audio src="../audio/a.mp3" clipBegin="5s" clipEnd="6s"/></par>
<par><text src="../text/one.xhtml#s4"/>
<audio src="../audio/a.mp3" clipBegin="00:06" clipEnd="00:08"/></par>
<seq epub:type="footnote" epub:textref="../text/one.xhtml#fn">
<par><text src="../text/one.xhtml#f1"/>
<audio src="../audio/a.mp3" clipBegin="8s" clipEnd="10s"/></par></seq>
<seq epub:type="table"><seq epub:type="table-row">
<par><text src="../text/one.xhtml#c1"/>
<audio src="../audio/a.mp3" clipBegin="10s" clipEnd="11s"/></par>
<par><text src="../text/one.xhtml#c2"/>
<audio src="../audio/a.mp3" clipBegin="11s" clipEnd="12s"/></par></seq></seq>
</seq></body></smil>"""
private const val SECOND_SMIL = """<smil><body>
<par><text src="../text/two.xhtml#p1"/><audio src="../audio/b.mp3"/></par>
<par><text src="../text/two.xhtml#p1"/></par></body></smil>"""

class OverlaysTest {
    @get:Rule val folder = TemporaryFolder()

    private fun epub(vararg changes: Pair<String, String>): File {
        val files = mapOf(
            "META-INF/container.xml" to CONTAINER, "OPS/book.opf" to PACKAGE,
            "OPS/nav.xhtml" to NAV, "OPS/text/one.xhtml" to ONE,
            "OPS/text/two.xhtml" to TWO,
            "OPS/smil/one.smil" to FIRST_SMIL, "OPS/smil/two.smil" to SECOND_SMIL,
            "OPS/audio/a.mp3" to "first", "OPS/audio/b.mp3" to "second",
        ) + changes
        return zip(folder.newFile(), files.mapValues { it.value.toByteArray() })
    }

    private val audio = listOf(
        AudioFile("file:a", "a.mp3", millis = 12_000),
        AudioFile("file:b", "b.mp3", millis = 4_000),
    )

    @Test
    fun limitsTheAudioOfAllTracksTogether() {
        val overlay = checkNotNull(overlayOf(epub()))
        overlay.remainingBytes = 10
        val target = folder.newFile()
        overlay.copyAudio("OPS/audio/a.mp3", target)
        assertEquals("first", target.readText())
        assertThrows(IOException::class.java) {
            overlay.copyAudio("OPS/audio/b.mp3", target)
        }
    }

    @Test
    fun readsNestedOverlays() {
        val overlay = checkNotNull(overlayOf(epub()))
        assertEquals(listOf("OPS/audio/a.mp3", "OPS/audio/b.mp3"), overlay.audio)
        val lines = overlay.timeline(audio).lines
        val texts = lines.map { it.text.trim() to it.millis }
        assertEquals(
            listOf(
                "Seeds" to 0L, "Mira planted a" to 2000L, "paper" to 3500L,
                "seed." to 4000L, "It rained ink1." to 6000L, "Monday" to 10_000L,
                "Rain" to 11_000L, "The first leaf opened." to 12_000L,
            ),
            texts.dropLast(1),
        )
        assertEquals("It held a map.", texts.last().first)
        assertTrue(texts.last().second in 13_000..15_000)
    }

    @Test
    fun linesPointAtTheTextTheReaderShows() {
        val file = epub()
        val document = openDocument(file) as TextDocument
        val lines = checkNotNull(overlayOf(file)).timeline(audio).lines
        for (line in lines) {
            val blocks = document.sections[line.section]
            val index = blockStarts(blocks).indexOfLast { it <= line.offset }
            val start = line.offset - blockStarts(blocks)[index]
            assertTrue(line.text, blocks[index].text.startsWith(line.text, start))
        }
    }

    @Test
    fun skipsWhatTheReaderDoesNotShow() {
        val timeline = checkNotNull(overlayOf(epub())).timeline(audio)
        assertEquals(listOf(Stretch(5000, 6000), Stretch(8000, 10_000)), timeline.skipped)
        assertTrue(timeline.isComplete)
    }

    @Test
    fun namesChaptersFromTheContents() {
        val overlay = checkNotNull(overlayOf(epub()))
        assertEquals(listOf(Mark("Seeds", 0)), overlay.chaptersIn("OPS/audio/a.mp3"))
        assertEquals(listOf(Mark("Leaves", 0)), overlay.chaptersIn("OPS/audio/b.mp3"))
    }

    @Test
    fun keepsBrokenClipsInsideTheirTrack() {
        val broken = """<smil><body>
<par><text src="../text/one.xhtml#t1"/>
<audio src="../audio/a.mp3" clipBegin="4s" clipEnd="1s"/></par>
<par><text src="../text/one.xhtml#s1"/>
<audio src="../audio/a.mp3" clipBegin="1.2.3s" clipEnd="2s"/></par>
<par><text src="../text/one.xhtml#s4"/>
<audio src="../audio/a.mp3" clipBegin="90s" clipEnd="99s"/></par>
<par><text src="../text/one.xhtml#gone"/><audio src="../audio/a.mp3"/></par>
<par><text src="../text/one.xhtml#s2"/><audio src="../audio/gone.mp3"/></par>
<par><audio src="../audio/a.mp3"/></par></body></smil>"""
        val overlay = checkNotNull(overlayOf(epub("OPS/smil/one.smil" to broken)))
        val lines = overlay.timeline(audio).lines.filter { it.section == 0 }
        assertEquals(
            listOf(
                "Mira planted a" to 0L, "Seeds" to 4000L, "It rained ink1." to 12_000L,
            ),
            lines.map { it.text.trim() to it.millis },
        )
        assertTrue(lines.all { it.end in it.millis..12_000 })
    }

    @Test
    fun followsWholePagesAndEncodedPaths() {
        val page = """<html><body id="page"><p>Ink fell all night.</p></body></html>"""
        val overlay = """<smil><body><par><text src="../text/two.xhtml#page"/>
<audio src="../audio/b%20%C3%BC.mp3"/></par></body></smil>"""
        val file = epub(
            "OPS/text/two.xhtml" to page, "OPS/smil/two.smil" to overlay,
            "OPS/audio/b ü.mp3" to "second",
        )
        val read = checkNotNull(overlayOf(file))
        assertEquals("OPS/audio/b ü.mp3", read.audio.last())
        assertEquals("Ink fell all night.", read.timeline(audio).lines.last().text)
    }

    @Test
    fun ignoresBooksWithoutOverlays() {
        val plain = PACKAGE.replace(Regex("media-overlay=\"\\w+\""), "")
        assertNull(overlayOf(epub("OPS/book.opf" to plain)))
    }

    @Test
    fun readsEveryClockFormat() {
        val clocks = mapOf(
            "5:34:31.396" to 20_071_396L, "124:59:36" to 449_976_000L,
            "0:05:01.2" to 301_200L, "00:56.78" to 56_780L, "09.5s" to 9500L,
            "76.2s" to 76_200L, "7.75h" to 27_900_000L, "13min" to 780_000L,
            "2345ms" to 2345L, "12.345" to 12_345L, "npt=3s" to 3000L,
        )
        clocks.forEach { (clock, millis) ->
            assertEquals(clock, millis, clockMillis(clock))
        }
        assertNull(clockMillis(""))
        assertNull(clockMillis("soon"))
        assertNull(clockMillis("1.2.3s"))
    }

    @Test
    fun writtenBooksReadBackWithTheSameTimes() {
        val notes = listOf(Note(14, 15, "Blue & <green>"))
        val words = "It rained ink.1 Then <it> stopped\nat last."
        val spans = listOf(Span(4, 30, bold = true, italic = false))
        val blocks = listOf(
            Block("Ink & Rain", heading = 1),
            Block(words, spans = spans, notes = notes),
        )
        val document = TextDocument(
            listOf(blocks, listOf(Block("Nothing here is read."))),
            listOf(Chapter("Ink & Rain", 0), Chapter("Silent", 1)),
        )
        val passages = allPassages(document).filter { it.section == 0 }
        val lines = passages.mapIndexed { index, passage ->
            val start = index * 3000L
            Line(start, start + 3000, passage.section, passage.offset, passage.text, 0f)
        }
        val tracks = listOf(
            VoicedTrack(MP3, 4000) { "one".byteInputStream() },
            VoicedTrack(MP4, 9000) { "two".byteInputStream() },
        )
        val file = folder.newFile("written.epub")
        val book =
            VoicedBook("Weather & Paper", "Ann Author", "\"en\"", document, lines, tracks)
        file.outputStream().use { writeEpub(book, it) }

        ZipFile(file).use { zip ->
            val first = zip.entries().nextElement()
            assertEquals("mimetype" to ZipEntry.STORED, first.name to first.method)
            val opf = zip.getInputStream(zip.getEntry("EPUB/package.opf")).reader()
            assertTrue("&quot;en&quot;" in opf.readText())
        }
        val read = checkNotNull(overlayOf(file))
        assertEquals(document.chapters, read.document.chapters)
        val files = tracks.map { AudioFile("", "", millis = it.millis) }
        val timed = read.timeline(files).lines
        assertEquals(
            lines.map {
                it.text to it.millis
            },
            timed.map { it.text to it.millis },
        )
        assertEquals(lines.map(Line::offset), timed.map(Line::offset))
        assertEquals(notes, read.document.sections[0][1].notes)
    }
}
