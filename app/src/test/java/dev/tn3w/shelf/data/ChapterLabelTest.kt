package dev.tn3w.shelf.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ChapterLabelTest {
    @Test
    fun captionBeforeChapterHeadingIsDropped() {
        assertEquals("CHAPTER II.", chapterLabel("He rode. CHAPTER II.", "Book"))
        assertEquals("Chapter 3", chapterLabel("A note. Chapter 3", "Book"))
        assertEquals("The Return", chapterLabel("The Return", "Book"))
        assertEquals("CHAPTERXII.", chapterLabel("At the door. CHAPTERXII.", "Book"))
    }

    @Test
    fun entryNamedLikeTheBookIsNoChapter() {
        assertEquals("", chapterLabel("MOBY. and DICK", "Moby and Dick"))
    }

    @Test
    fun sampleEpubHasCleanChapters() {
        val file = File("src/test/samples/pride-and-prejudice.epub")
        val chapters = (openDocument(file) as TextDocument).chapters.map { it.title }
        val headed = chapters.filter { it.contains("chapter", ignoreCase = true) }
        assertTrue(chapters.first().startsWith("chapter", ignoreCase = true))
        assertTrue(headed.size > 1)
        assertTrue(headed.all { it.startsWith("chapter", ignoreCase = true) })
    }

    @Test
    fun sampleEpubHasOwnCover() {
        val cover = epubCover(File("src/test/samples/pride-and-prejudice.epub"))
        assertTrue(cover != null && cover.isNotEmpty())
    }
}
