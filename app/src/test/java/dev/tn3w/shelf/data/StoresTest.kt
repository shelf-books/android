// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStoreFactory
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StoresTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val file by lazy { folder.root.resolve("reading.json") }
    private val kept by lazy { folder.root.resolve("reading.json.unreadable") }
    private val reading by lazy {
        val serializer = JsonSerializer(ReadingState(), ReadingState.serializer())
        val store = DataStoreFactory.create(serializer) { file }
        StoredFile(store, file, ReadingState())
    }

    @Test
    fun unreadableDataNeverLooksLikeAnEmptyLibraryToBackups() = runBlocking {
        file.writeText("""{"progress":{"1":""")

        assertTrue(reading.isUnreadable.first())
        assertEquals(ReadingState(), reading.data.first())
        assertThrows(CorruptionException::class.java) {
            runBlocking { reading.read() }
        }
        assertEquals("""{"progress":{"1":""", file.readText())
    }

    @Test
    fun aNewStartKeepsTheUnreadableFileAndSavesAgain() = runBlocking {
        file.writeText("{")
        assertTrue(reading.isUnreadable.first())

        reading.setAsideUnreadable()
        reading.change { it.copy(activity = mapOf("2026-01-02" to 7)) }

        assertFalse(reading.isUnreadable.first())
        assertEquals(mapOf("2026-01-02" to 7), reading.read().activity)
        assertEquals(reading.read(), reading.data.first())
        assertEquals("{", kept.readText())
    }

    @Test
    fun readableDataIsNeverSetAside() = runBlocking {
        reading.change { it.copy(listening = setOf(3)) }

        reading.setAsideUnreadable()

        assertEquals(setOf(3), reading.read().listening)
        assertFalse(kept.exists())
    }

    @Test
    fun aLostLibraryKeepsOnlyFoldersThatCanStillBeOpened() {
        val imported = Settings(
            onboarded = true, backupFolder = "content://a", watchFolder = "content://b",
        )
        val settings = LibraryState().withFoldersOf(imported) {
            it == "content://a"
        }.settings

        assertEquals(Settings(onboarded = true, backupFolder = "content://a"), settings)
    }
}
