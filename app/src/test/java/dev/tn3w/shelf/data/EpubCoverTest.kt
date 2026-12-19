package dev.tn3w.shelf.data

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class EpubCoverTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val image = byteArrayOf(1, 2, 3)

    private fun epub(opf: String, vararg files: Pair<String, ByteArray>): File {
        val container = """<container><rootfiles>
            <rootfile full-path="OEBPS/content.opf"/></rootfiles></container>"""
        val entries = mapOf(
            "META-INF/container.xml" to container.toByteArray(),
            "OEBPS/content.opf" to "<package>$opf</package>".toByteArray(),
        ) + files
        val file = folder.newFile()
        ZipOutputStream(file.outputStream()).use { zip ->
            entries.forEach { (name, bytes) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
            }
        }
        return file
    }

    @Test
    fun coverFromMetaName() {
        val file = epub(
            """<metadata><meta name="cover" content="art"/></metadata>
            <manifest><item id="art" href="images/front.jpg"/></manifest>""",
            "OEBPS/images/front.jpg" to image,
        )
        assertArrayEquals(image, epubCover(file))
    }

    @Test
    fun coverFromCoverImageProperty() {
        val file = epub(
            """<manifest><item id="a" href="text.xhtml"/>
            <item id="b" properties="svg cover-image" href="c.png"/></manifest>""",
            "OEBPS/c.png" to image,
        )
        assertArrayEquals(image, epubCover(file))
    }

    @Test
    fun coverFromGuidePage() {
        val page = """<html><svg><image xlink:href="../img/c.jpg"/></svg></html>"""
        val file = epub(
            """<guide><reference type="cover" href="text/cover.xhtml#top"/></guide>""",
            "OEBPS/text/cover.xhtml" to page.toByteArray(),
            "OEBPS/img/c.jpg" to image,
        )
        assertArrayEquals(image, epubCover(file))
    }

    @Test
    fun noCoverWithoutReference() {
        val file = epub("<manifest><item id=\"a\" href=\"text.xhtml\"/></manifest>")
        assertNull(epubCover(file))
    }
}
