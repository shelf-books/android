// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.Executors

class ReplaceFileTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val directory by lazy { folder.root }

    @Test
    fun parallelReplacesNeverLeaveHalfWrittenFile() {
        val target = directory.resolve("cover.webp")
        val contents = List(8) { index -> index.toString().repeat(200_000) }

        val pool = Executors.newFixedThreadPool(contents.size)
        contents.map { content ->
            pool.submit { replaceFile(target) { it.writeText(content) } }
        }.forEach { it.get() }
        pool.shutdown()

        assertTrue(target.readText() in contents)
        assertEquals(listOf("cover.webp"), directory.list()!!.toList())
    }

    @Test
    fun failedReplaceKeepsExistingFile() {
        val target = directory.resolve("1.epub").apply { writeText("book") }
        runCatching { replaceFile(target) { error("copy failed") } }
        assertEquals("book", target.readText())
        assertEquals(listOf("1.epub"), directory.list()!!.toList())
    }
}
