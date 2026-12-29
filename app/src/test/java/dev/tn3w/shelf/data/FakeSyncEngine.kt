// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.io.File
import java.util.concurrent.ConcurrentHashMap

private const val POLL_MILLIS = 20L

private class Won(val value: JsonElement, val time: Long, val device: String, val at: Int)

/** Devices that are always connected and share one library in memory. */
class FakeNetwork {
    private val fields = mutableMapOf<Pair<String, String>, Won>()
    private var count = 0
    val files = ConcurrentHashMap<String, ByteArray>()

    @Synchronized
    internal fun set(device: String, items: List<SyncItem>) {
        for (change in items) {
            for ((field, value) in change.fields) {
                val key = change.item to field
                val known = fields[key]
                val time = change.time ?: (CLOCK + count)
                if (known?.value == value) continue
                if (known != null && !wins(change.item, value, time, known)) continue
                fields[key] = Won(value, time, device, ++count)
            }
        }
    }

    private fun wins(item: String, value: JsonElement, time: Long, known: Won): Boolean {
        if (!item.endsWith(":before")) return time >= known.time
        return value.jsonPrimitive.int > known.value.jsonPrimitive.int
    }

    @Synchronized
    internal fun changes(device: String, after: Int): SyncChanges {
        val items = fields.entries
            .filter { it.value.at > after && it.value.device != device }
            .groupBy({ it.key.first }) { it.key.second to it.value.value }
            .map { (item, changed) -> SyncItem(item, changed.toMap()) }
        return SyncChanges(items, mapOf("all" to count.toLong()))
    }

    private companion object {
        const val CLOCK = 1_000_000_000_000_000L
    }
}

internal class FakeSyncEngine(
    private val network: FakeNetwork,
    private val device: String,
    private val mayWrite: Boolean = true,
) : SyncEngine {
    val sent = mutableListOf<SyncItem>()
    var onSet: (List<SyncItem>) -> Unit = {}

    @Volatile var isStarted = false
        private set

    @Volatile var wasStarted = false
        private set
    private val paired = mutableListOf<SyncDevice>()

    override suspend fun start() {
        wasStarted = true
        isStarted = true
    }

    override suspend fun stop() {
        isStarted = false
    }

    override suspend fun pair(code: String): Paired {
        if (code != "K7QM2XRD9HTA") throw SyncException(SyncError.WrongCode)
        paired += SyncDevice("c0", "Desk", connected = true)
        return Paired("Desk", listOf(SyncLibrary("home", "Home", "Work")))
    }

    override suspend fun offer(
        show: (String) -> Unit,
        choose: suspend (String) -> List<SyncLibrary>,
    ): String {
        show("K7QM2XRD9HTA")
        val libraries = choose("Tablet")
        if (libraries.isEmpty()) throw SyncException(SyncError.Refused)
        paired += SyncDevice("c1", "Tablet", connected = true)
        return "Tablet"
    }

    override fun devices() = paired.toList()

    override fun remove(device: String) {
        paired.removeAll { it.id == device }
    }

    override fun shareFile(file: File) {
        network.files[hashOf(file)] = file.readBytes()
    }

    override suspend fun fetchFile(sha256: String, target: File) {
        val bytes = network.files[sha256] ?: throw SyncException(SyncError.NotFound)
        target.writeBytes(bytes)
    }

    override fun set(library: String, changes: List<SyncItem>) {
        if (!mayWrite) throw SyncException(SyncError.ReadOnly)
        set(changes)
    }

    override suspend fun changes(library: String, after: Map<String, Long>): SyncChanges {
        while (true) {
            val found = changesNow(after)
            if (found.changes.isNotEmpty()) return found
            delay(POLL_MILLIS)
        }
    }

    fun changesNow(after: Map<String, Long>) =
        network.changes(device, after["all"]?.toInt() ?: 0)

    private fun set(changes: List<SyncItem>) {
        onSet(changes)
        sent += changes
        network.set(device, changes)
    }
}
