// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import org.junit.Assert.assertEquals
import org.junit.Test

private val STORY = listOf(
    listOf(
        "The rain fell on the harbour.",
        "“Close the gate,” said Ada. “The storm is here,” said Tom.",
        "Fenn looked at the sea. “Who is there?” she asked.",
    ),
    listOf(
        "“It is late,” said Tom.",
        "Orrin Vale came at last. “Good evening,” said Orrin.",
    ),
)
private val KNOWN = listOf("Ada Fenn", "Orrin Vale", "Lena Marsh", "Rain")

class CharactersTest {
    private val passages =
        allPassages(
            TextDocument(
                STORY.map { page ->
                    page.map { Block(it) }
                },
                emptyList(),
            ),
        )

    private fun namesUntil(section: Int, offset: Int = 0, known: List<String> = KNOWN) =
        peopleIn(passages.readUntil(section, offset), known).map { it.name }

    @Test
    fun onlyNamesFromTheTextReadSoFarAreShown() {
        assertEquals(listOf("Fenn"), namesUntil(1))
        assertEquals(setOf("Fenn", "Tom", "Orrin Vale"), namesUntil(2).toSet())
        assertEquals(emptyList<String>(), namesUntil(0))
    }

    @Test
    fun aPassageEndsWhereThePageEnds() {
        val read = passages.readUntil(0, "The rain".length)
        assertEquals("The rain", read.single().text)
    }

    @Test
    fun namesAreFoundWithoutAnyList() =
        assertEquals(setOf("Tom", "Orrin"), namesUntil(2, known = emptyList()).toSet())

    @Test
    fun firstAndLatestPassagesPointIntoTheBook() {
        val ada = peopleIn(passages, KNOWN).first { it.name == "Fenn" }
        assertEquals("“Close the gate,” said Ada.", ada.first.text)
        assertEquals(listOf("Fenn looked at the sea."), ada.latest.map { it.text })
    }
}
