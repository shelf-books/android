// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class SpeechSamplesTest {
    private fun check(name: String, first: String, last: String) {
        val document = openDocument(File("src/test/samples", name)) as TextDocument
        val text = speechOf(document).map { it.text }
        assertTrue("$name first: ${text.first()}", text.first().startsWith(first))
        assertTrue("$name last: ${text.last()}", text.last().endsWith(last))
    }

    @Test
    fun prideAndPrejudiceEveryFormat() {
        listOf("txt", "md", "html", "epub", "mobi", "docx", "odt", "rtf").forEach {
            check("pride-and-prejudice.$it", "Chapter I", "uniting them.")
        }
    }

    @Test
    fun otherSamples() {
        check("the-vampire.azw3", "Extract of a Letter", "vampire!")
        check("the-waste-land.fb2", "I. THE BURIAL", "Shantih shantih shantih")
    }
}
