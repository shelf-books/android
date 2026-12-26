// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

private const val FOLDER = "https://example.org/download/lamp/"

private fun file(
    name: String,
    format: String,
    title: String = "",
    length: String = "60",
    original: String = "",
) = """{"name":"$name","format":"$format","title":"$title",
    "length":"$length","original":"$original","size":"100"}"""

private fun tracks(vararg files: String) =
    parseRecording("""{"files":[${files.joinToString()}]}""", FOLDER)?.tracks.orEmpty()

private fun reader(description: String): String? {
    val item = """{"metadata":{"description":"$description"},
        "files":[${file("a.mp3", "VBR MP3")}]}"""
    return parseRecording(item, FOLDER)?.reader
}

private fun matches(
    recording: String,
    title: String = "The Lamp Keeper",
    author: String = "Mira Quill",
) = Query(title, "Mira Quill", "en").matchesRecording(recording, author)

class RecordingsTest {
    @Test
    fun matchesEditionsOfTheSameBook() {
        assertTrue(matches("The Lamp Keeper"))
        assertTrue(matches("Lamp Keeper (Version 3)"))
        assertTrue(matches("The Lamp Keeper (version 6, dramatic reading)"))
        assertTrue(matches("The Lamp Keeper (1818)"))
        assertTrue(matches("The Lamp Keeper: A Story of the Coast"))
        assertTrue(matches("The Lamp Keeper, or the Long Night"))
        assertTrue(matches("The Lamp Keeper", title = "The Lamp Keeper; or, The Night"))
    }

    @Test
    fun rejectsOtherBooksPartsAndAuthors() {
        assertFalse(matches("Songs from The Lamp Keeper"))
        assertFalse(matches("The Lamp Keeper Returns"))
        assertFalse(matches("The Lamp Keeper (Drama)"))
        assertFalse(matches("The Lamp Keeper (Abridged)"))
        assertFalse(matches("The Lamp Keeper, Book 2"))
        assertFalse(matches("The Lamp Keeper: Volume IV"))
        assertFalse(matches("The Lamp Keeper (1818) - Part 3"))
        assertFalse(matches("The Lamp", title = "The Lamp or Keeper"))
        assertFalse(matches("The Lamp Keeper", author = "Tom Reed"))
        assertFalse(matches("The Lamp Keeper", author = ""))
        assertFalse(matches("The", title = "The"))
    }

    @Test
    fun matchesOnlyTheSamePart() {
        val second = "The Lamp Keeper: Volume 2"
        assertTrue(matches("The Lamp Keeper: Volume 2 (version 2)", title = second))
        assertFalse(matches("The Lamp Keeper: Volume 1", title = second))
        assertFalse(matches("The Lamp Keeper", title = second))
    }

    @Test
    fun picksOneSetInNaturalOrderWithTitlesOfTheOriginals() {
        val found = tracks(
            file("lamp_10_64kb.mp3", "64Kbps MP3", "bad", "18:28", "lamp_10.mp3"),
            file("lamp_2_64kb.mp3", "64Kbps MP3", "bad", "1:00:01", "lamp_2.mp3"),
            file("lamp_10.mp3", "VBR MP3", "10 - Der Käfer", "1108.5"),
            file("lamp_2.mp3", "VBR MP3", "02 - Chapter 2", "3601.25"),
            file("lamp.m4b", "Audiobook"),
        )
        assertEquals(listOf("Chapter 2", "Der Käfer"), found.map { it.title })
        assertEquals(listOf(3601250L, 1108500L), found.map { it.millis })
        assertEquals(listOf(1, 2), found.map { it.track })
        assertEquals("${FOLDER}lamp_2_64kb.mp3", found.first().uri)
        assertEquals(200L, found.sumOf { it.bytes })
    }

    @Test
    fun prefersTheCompleteSet() {
        val found = tracks(
            file("a_1_64kb.mp3", "64Kbps MP3"),
            file("a_1.mp3", "128Kbps MP3"),
            file("a 2.mp3", "128Kbps MP3"),
        )
        assertEquals(setOf("a_1.mp3", "a 2.mp3"), found.map { it.name }.toSet())
        assertTrue(found.any { it.uri == "${FOLDER}a%202.mp3" })
    }

    @Test
    fun findsTheReader() {
        assertEquals("Ada Finch", reader("Read by Ada Finch. A story of the coast."))
        assertEquals("Ada Finch", reader("Read in English by <a href='x'>Ada Finch</a>."))
        assertEquals("A. Finch; Tom Reed", reader("Read by A. Finch; Tom Reed<br />More"))
        assertEquals("", reader("A story of the coast."))
    }

    @Test
    fun offersNothingWithoutPlayableTracks() {
        assertTrue(tracks().isEmpty())
        assertTrue(tracks(file("a.pdf", "Text PDF")).isEmpty())
        assertTrue(tracks(file("a.mp3", "VBR MP3", length = "")).isEmpty())
        assertTrue(parseRecording("{}", FOLDER) == null)
    }
}
