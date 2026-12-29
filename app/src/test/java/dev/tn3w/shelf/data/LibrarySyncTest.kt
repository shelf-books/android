// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

private const val CODE = "K7QM2XRD9HTA"
private const val PATIENCE_MILLIS = 20_000L

private class MemoryLibrary(private val directory: File) : SyncedLibrary {
    override val edits = MutableStateFlow(LibraryState() to ReadingState())
    val entries get() = edits.value.first.entries

    init {
        directory.mkdirs()
    }

    override fun bookFile(name: String) = directory.resolve(name)

    override suspend fun exchange(change: (LibraryState, ReadingState) -> SyncState) =
        edits.update { (library, reading) ->
            change(library, reading).let { it.library to it.reading }
        }

    override suspend fun receive(work: Int, file: File, type: String): String {
        val name = "$work.$type"
        // Like a PDF that is repaired when it is opened.
        bookFile(name).writeBytes(file.readBytes() + 0)
        read(work, name)
        return name
    }

    var arrivedCovers = 0

    override fun coverArrived() {
        arrivedCovers++
    }

    fun read(work: Int, name: String) = edits.update { (library, reading) ->
        library to reading.copy(progress = reading.progress + (work to Progress(name)))
    }

    fun change(change: LibraryState.() -> LibraryState) =
        edits.update { (library, reading) -> library.change() to reading }
}

class LibrarySyncTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val network = FakeNetwork()

    private inner class Device(private val name: String, mayWrite: Boolean = true) {
        private val directory = folder.root.resolve(name)
        val engine = FakeSyncEngine(network, name, mayWrite)
        val library = MemoryLibrary(directory.resolve("books"))
        val sync = open()

        fun open() = LibrarySync(
            lazyOf(engine),
            library,
            StoredContents(directory.resolve("books")),
            directory.resolve("sync/library.json"),
        )
    }

    private suspend fun until(condition: () -> Boolean) = withTimeout(PATIENCE_MILLIS) {
        while (!condition()) delay(20)
    }

    private fun whileRunning(vararg syncs: LibrarySync, check: suspend () -> Unit) =
        runBlocking(Dispatchers.Default) {
            val jobs: List<Job> = syncs.map { launch { it.run() } }
            check()
            jobs.forEach { it.cancelAndJoin() }
        }

    private fun book(work: Int, title: String) =
        Saved(work, Shelf.Want, updated = 1_000, title = title, author = "Ida Example")

    @Test
    fun booksAndCoversArriveOnTheOtherDevice() {
        val phone = Device("a")
        val computer = Device("b")
        phone.library.bookFile("7-cover-1").writeBytes(byteArrayOf(1, 2, 3))
        phone.library.change {
            copy(
                entries = listOf(book(7, "The Grey Water")),
                covers = mapOf(7 to ChosenCover("7-cover-1", 1_000)),
            )
        }
        whileRunning(phone.sync, computer.sync) {
            phone.sync.pair(CODE)
            computer.sync.pair(CODE)
            until { computer.library.entries.isNotEmpty() }
            assertEquals("The Grey Water", computer.library.entries.single().title)

            val cover = computer.library.edits.value.first.covers.getValue(7).image
            val copy = computer.library.bookFile(cover)
            until { copy.exists() && copy.length() == 3L }
            assertArrayEquals(byteArrayOf(1, 2, 3), copy.readBytes())
            until { computer.library.arrivedCovers == 1 }

            computer.library.change {
                copy(entries = entries.map { it.copy(rating = 5) })
            }
            until { phone.library.entries.single().rating == 5 }
        }
    }

    @Test
    fun bookFilesArriveOnceAndOnlyWhereTheyNeverWere() {
        val phone = Device("a")
        val computer = Device("b")
        whileRunning(phone.sync, computer.sync) {
            phone.sync.pair(CODE)
            computer.sync.pair(CODE)
            phone.library.bookFile("7.pdf").writeBytes(byteArrayOf(4, 5))
            phone.library.read(7, "7.pdf")
            phone.library.change { copy(entries = listOf(book(7, "The Grey Water"))) }

            val copy = computer.library.bookFile("7.pdf")
            until { computer.library.edits.value.second.progress.isNotEmpty() }
            assertArrayEquals(byteArrayOf(4, 5, 0), copy.readBytes())
            delay(1_000)
            assertTrue(computer.engine.sent.none { "file" in it.fields })

            copy.delete()
            computer.library.change {
                copy(entries = entries.map { it.copy(rating = 5) })
            }
            until { phone.library.entries.single().rating == 5 }
            delay(500)
            assertFalse(copy.exists())
        }
    }

    @Test
    fun aFileIsReadyBeforeOthersHearOfIt() {
        val phone = Device("a")
        phone.engine.onSet = { items ->
            val hashes = items.mapNotNull { it.fields["file"]?.jsonPrimitive?.content }
            assertTrue(network.files.keys.containsAll(hashes))
        }
        phone.library.bookFile("7.pdf").writeBytes(byteArrayOf(4, 5))
        phone.library.read(7, "7.pdf")
        phone.library.change { copy(entries = listOf(book(7, "The Grey Water"))) }
        whileRunning(phone.sync) {
            phone.sync.pair(CODE)
            until { phone.engine.sent.any { "file" in it.fields } }
        }
    }

    @Test
    fun aPhoneSharesItsLibraryWithTheDeviceItAllows() {
        val phone = Device("a")
        phone.library.change { copy(entries = listOf(book(7, "The Grey Water"))) }
        whileRunning(phone.sync) {
            val refused = runCatching { phone.sync.offer({}) { false } }.exceptionOrNull()
            assertEquals(SyncError.Refused, (refused as SyncException).error)
            assertFalse(phone.engine.wasStarted)

            var code = ""
            phone.sync.offer({ code = it }) { it == "Tablet" }
            assertEquals(CODE, code)
            until { phone.engine.sent.isNotEmpty() }
        }
    }

    @Test
    fun whatChangedWhileClosedIsSentAfterwards() {
        val phone = Device("a")
        val computer = Device("b")
        phone.library.change { copy(entries = listOf(book(7, "The Grey Water"))) }
        whileRunning(phone.sync, computer.sync) {
            phone.sync.pair(CODE)
            computer.sync.pair(CODE)
            until { computer.library.entries.isNotEmpty() }
        }

        phone.library.change { copy(entries = emptyList()) }
        computer.library.change { copy(entries = entries + book(8, "Low Tide")) }
        whileRunning(phone.open(), computer.open()) {
            until { phone.library.entries.map { it.work } == listOf(8) }
            until { computer.library.entries.map { it.work } == listOf(8) }
        }
    }

    @Test
    fun deviceThatMayOnlyReadStillReceives() {
        val phone = Device("a", mayWrite = false)
        val computer = Device("b")
        phone.library.change { copy(entries = listOf(book(7, "The Grey Water"))) }
        computer.library.change { copy(entries = listOf(book(8, "Low Tide"))) }
        whileRunning(phone.sync, computer.sync) {
            phone.sync.pair(CODE)
            computer.sync.pair(CODE)
            until { phone.library.entries.map { it.work }.toSet() == setOf(7, 8) }
        }
        assertEquals(listOf(8), computer.library.entries.map { it.work })
    }

    @Test
    fun nothingIsSentBeforePairing() {
        val phone = Device("a")
        phone.library.change { copy(entries = listOf(book(7, "The Grey Water"))) }
        whileRunning(phone.sync) { delay(1_500) }
        assertEquals(emptyList<SyncItem>(), network.changes("b", 0).changes)
        assertFalse(phone.engine.wasStarted)
    }

    @Test
    fun removingTheLastDeviceEndsSync() {
        val phone = Device("a")
        whileRunning(phone.sync) {
            phone.sync.pair(CODE)
            until { phone.engine.isStarted }
            phone.sync.remove(phone.sync.devices().single())
            until { !phone.engine.isStarted }
        }
    }
}
