// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.sync

import bid.shlf.connect.Endpoint
import bid.shlf.connect.Neighbours
import dev.tn3w.shelf.data.SyncError
import dev.tn3w.shelf.data.SyncException
import dev.tn3w.shelf.data.SyncItem
import dev.tn3w.shelf.data.SyncLibrary
import dev.tn3w.shelf.data.hashOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random

private const val LIBRARY = "abc-1"

class DeviceEngineTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val ports = ConcurrentHashMap<String, Int>()
    private val phone by lazy { engine("Phone") }
    private val tablet by lazy { engine("Tablet") }

    /** Finds devices on this computer without the real network. */
    private inner class SameComputer : Neighbours by Neighbours.None {
        override fun announce(name: String, port: Int) {
            ports[name] = port
        }

        override fun addressesOf(name: String) = flow {
            while (!ports.containsKey(name)) delay(10)
            val here = InetAddress.getLoopbackAddress()
            emit(InetSocketAddress(here, ports.getValue(name)))
        }
    }

    private fun engine(name: String) = DeviceEngine(folder.newFolder(name), name) {
            identity,
            protocols,
        ->
        Endpoint(identity, protocols, emptyList(), SameComputer())
    }

    private fun test(work: suspend CoroutineScope.() -> Unit) = runBlocking {
        withTimeout(10_000) { work() }
    }

    private suspend fun CoroutineScope.pair(right: String?) {
        phone.start()
        tablet.start()
        val code = CompletableDeferred<String>()
        val libraries = listOfNotNull(right?.let { SyncLibrary(LIBRARY, "Home", it) })
        val offer = async { runCatching { phone.offer(code::complete) { libraries } } }
        val paired = runCatching { tablet.pair(code.await()) }
        assertEquals("Tablet".takeIf { right != null }, offer.await().getOrNull())
        assertEquals("Phone", paired.getOrThrow().device)
        assertEquals(libraries, paired.getOrThrow().libraries)
    }

    private fun item(id: String, name: String, value: String) =
        SyncItem(id, mapOf(name to JsonPrimitive(value)))

    private suspend fun DeviceEngine.waitFor(item: SyncItem) {
        var after = emptyMap<String, Long>()
        while (true) {
            val found = changes(LIBRARY, after)
            if (item in found.changes) return
            after = found.after
        }
    }

    private suspend fun DeviceEngine.fetch(sha256: String, target: File) {
        while (devices().none { it.connected }) delay(10)
        fetchFile(sha256, target)
    }

    private fun errorOf(work: () -> Unit) =
        (runCatching(work).exceptionOrNull() as? SyncException)?.error

    @After
    fun stop() = runBlocking {
        phone.stop()
        tablet.stop()
    }

    @Test
    fun changesGoBothWays() = test {
        pair("Work")
        val title = item("book:1", "title", "The Quiet Tide")
        phone.set(LIBRARY, listOf(title))
        tablet.waitFor(title)
        val note = item("book:1", "note", "Good so far")
        tablet.set(LIBRARY, listOf(note))
        phone.waitFor(note)
    }

    @Test
    fun aFileContinuesWhereItStopped() = test {
        pair("Work")
        val book = folder.newFile().apply { writeBytes(Random(1).nextBytes(500_000)) }
        phone.shareFile(book)
        val shared = item("book:1", "file", hashOf(book))
        phone.set(LIBRARY, listOf(shared))
        tablet.waitFor(shared)
        val target = File(folder.root, "copy")
        val part = File("${target.path}.part")
        part.writeBytes(book.readBytes().copyOf(200_000))
        tablet.fetch(hashOf(book), target)
        assertArrayEquals(book.readBytes(), target.readBytes())
        assertFalse(part.exists())
    }

    @Test
    fun onlyFilesOfASharedLibraryAreSent() = test {
        pair("Work")
        val secret = folder.newFile().apply { writeText("not in a library") }
        phone.shareFile(secret)
        val target = File(folder.root, "copy")
        val error = runCatching { tablet.fetch(hashOf(secret), target) }.exceptionOrNull()
        assertEquals(SyncError.NotFound, (error as SyncException).error)
        assertFalse(target.exists())
    }

    @Test
    fun aRefusedDeviceGetsNothing() = test {
        val error = runCatching { pair(null) }.exceptionOrNull()
        assertEquals(SyncError.Refused, (error as? SyncException)?.error)
        assertTrue(phone.devices().isEmpty() && tablet.devices().isEmpty())
    }

    @Test
    fun aReaderCannotChangeTheLibrary() = test {
        pair("Read")
        val title = item("book:1", "title", "The Quiet Tide")
        phone.set(LIBRARY, listOf(title))
        tablet.waitFor(title)
        assertEquals(SyncError.ReadOnly, errorOf { tablet.set(LIBRARY, listOf(title)) })
    }

    @Test
    fun aRemovedDeviceGetsNoMoreChanges() = test {
        pair("Work")
        val first = item("book:1", "title", "The Quiet Tide")
        phone.set(LIBRARY, listOf(first))
        tablet.waitFor(first)
        phone.remove(phone.devices().single().id)
        while (tablet.devices().single().connected) delay(10)
        phone.set(LIBRARY, listOf(item("book:2", "title", "Salt and Glass")))
        delay(300)
        val known = tablet.changes(LIBRARY, emptyMap()).changes.map { it.item }
        assertEquals(listOf("book:1"), known)
    }

    @Test
    fun codesGiveTheSameKeyAsOnTheDesktop() {
        val key = "d52d9f8986c10ea176e0dff39a68ca0b3210d868037201c80876674ca7d3f109"
        assertEquals(key, temporaryKey("0123456789AB").id.toHexString())
    }

    // Storage

    private fun store(device: String = "a", name: String = "store") =
        Store(File(folder.root, name), device)

    private fun valueIn(store: Store, field: String) =
        store.missing(emptyMap()).firstNotNullOf { it.set[field] }

    @Test
    fun theLatestChangeWinsInAnyOrder() {
        val one = store("a", "one").apply { set(listOf(item("x:1", "n", "old")), 1_000) }
        val two = store("b", "two").apply { set(listOf(item("x:1", "n", "new")), 2_000) }
        val ofOne = one.missing(emptyMap())
        one.merge(two.missing(emptyMap()))
        two.merge(ofOne)
        assertEquals(JsonPrimitive("new"), valueIn(one, "n"))
        assertEquals(JsonPrimitive("new"), valueIn(two, "n"))
    }

    @Test
    fun whatIsKeptWinsAgainstARemovalNotKnownYet() {
        val removed = SyncItem("x:1", mapOf("removed" to JsonPrimitive(true)))
        val kept = SyncItem("x:1", mapOf("removed" to JsonNull))
        val one = store("a", "one").apply { set(listOf(removed), 1_000) }
        val two = store("b", "two").apply { set(listOf(kept), 2_000) }
        two.merge(one.missing(emptyMap()))
        one.merge(two.missing(emptyMap()))
        assertEquals(JsonNull, valueIn(one, "removed"))
        assertEquals(JsonNull, valueIn(two, "removed"))
    }

    @Test
    fun aLineCutOffByACrashLosesOnlyItself() {
        store().set(listOf(item("x:1", "n", "kept")))
        val file = File(folder.root, "store")
        file.appendText("{\"changes\":[{\"dev")
        store().set(listOf(item("x:2", "m", "later")))
        val again = store()
        assertEquals(JsonPrimitive("kept"), valueIn(again, "n"))
        assertEquals(JsonPrimitive("later"), valueIn(again, "m"))
    }

    @Test
    fun aDeviceFromTheFutureIsNotBelieved() {
        val other = store("b", "other").apply {
            set(listOf(item("x:1", "n", "early")), now = 10_000_000)
        }
        val changes = other.missing(emptyMap())
        assertEquals(SyncError.ClockOff, errorOf { store().merge(changes, now = 1_000) })
        assertTrue(store().missing(emptyMap()).isEmpty())
    }

    @Test
    fun impossibleNumbersAreRefused() {
        val change = store("b", "other").run {
            set(listOf(item("x:1", "n", "real")), now = 1_000)
            missing(emptyMap()).single()
        }
        val store = store()
        val later = change.copy(number = Long.MAX_VALUE)
        assertEquals(SyncError.ClockOff, errorOf { store.merge(listOf(later), 2_000) })
        val broken = listOf(
            change.copy(number = 0),
            change.copy(time = listOf(1_000, Long.MAX_VALUE)),
            change.copy(time = listOf(-1, 0)),
        )
        for (wrong in broken) {
            assertThrows(IOException::class.java) { store.merge(listOf(wrong), 2_000) }
        }
        store.merge(listOf(change), 2_000)
        assertEquals(JsonPrimitive("real"), valueIn(store, "n"))
    }

    @Test
    fun aFullCounterStartsAgain() {
        val change = store("b", "other").run {
            set(listOf(item("x:1", "n", "first")), now = 1_000)
            missing(emptyMap()).single()
        }
        val store = store()
        store.merge(listOf(change.copy(time = listOf(1_000, 1_000_000))), 1_000)
        store.set(listOf(item("x:1", "n", "second")), now = 1_000)
        assertEquals(listOf(1_001L, 0L), store.missing(emptyMap()).single().time)
        assertEquals(JsonPrimitive("second"), valueIn(store, "n"))
    }
}
