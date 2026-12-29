// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.sync

import bid.shlf.connect.Identity
import bid.shlf.connect.KEY_BYTES
import bid.shlf.connect.hexBytes
import bid.shlf.connect.randomBytes
import dev.tn3w.shelf.data.SyncDevice
import dev.tn3w.shelf.data.SyncError
import dev.tn3w.shelf.data.SyncException
import dev.tn3w.shelf.data.SyncItem
import dev.tn3w.shelf.data.SyncLibrary
import dev.tn3w.shelf.data.json
import dev.tn3w.shelf.data.replaceFile
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

private const val LATEST_FROM_NOW_MILLIS = 5 * 60 * 1000L

/** Numbers follow the clock too, but adding many items at once lets them run ahead. */
private const val NUMBERS_AHEAD = 24 * 60 * 60 * 1000L
private const val HIGHEST_COUNTER = 1_000_000L

// A batch ends with the change that passes its limit, so both together have to fit into
// one message.
private const val CHANGE_LIMIT = 4 shl 20
private const val BATCH_LIMIT = 8 shl 20
private const val OLD_FIELDS = 1000
private val PAGES_BEFORE = Regex("day:.*:before")

/** The highest number known of each device. */
internal typealias Have = Map<String, Long>

/** Fields of an item one device set at once. [time] is a clock and a counter. */
@Serializable
internal data class Stamped(
    val device: String,
    val number: Long,
    val time: List<Long>,
    val item: String,
    val set: Map<String, JsonElement>,
)

internal fun Have.advanced(changes: List<Stamped>) = toMutableMap().also { have ->
    changes.forEach { have[it.device] = maxOf(it.number, have[it.device] ?: 0) }
}

/**
 * All fields of a library and who set them last. They are in memory, and the file is a
 * list of what changed, one batch per line. So half a line at the end changes nothing.
 */
internal class Store(private val file: File, private val device: String) {
    @Serializable
    private data class Batch(val changes: List<Stamped>, val have: Have = emptyMap())

    private class Field(val value: JsonElement, val from: Stamped)

    private val fields = HashMap<Pair<String, String>, Field>()
    private var have: Have = emptyMap()
    private var latest = listOf(0L, 0L)
    private var written = 0

    init {
        val lines = if (file.exists()) file.readLines() else emptyList()
        val batches = lines.map { runCatching { json.decodeFromString<Batch>(it) } }
            .takeWhile { it.isSuccess }.map { it.getOrThrow() }
        batches.forEach(::record)
        if (batches.size < lines.size) rewrite()
    }

    @Synchronized
    fun have() = have

    @Synchronized
    fun set(changes: List<SyncItem>, now: Long = System.currentTimeMillis()) {
        val (clock, counter) = latest
        val time = when {
            clock < now -> listOf(now, 0)
            counter < HIGHEST_COUNTER -> listOf(clock, counter + 1)
            else -> listOf(clock + 1, 0)
        }
        var number = have[device] ?: 0
        val stamped = changes.mapNotNull { change ->
            // Also null for what is unknown here: another device may have an older value.
            val set = change.fields.filter { (name, value) ->
                value != fields[change.item to name]?.value
            }
            if (set.isEmpty()) return@mapNotNull null
            number = maxOf(now, number + 1)
            val old = change.time?.let { listOf(minOf(it, now), 0) }
            Stamped(device, number, old ?: time, change.item, set)
        }
        write(stamped)
    }

    /** Takes over changes of another device, all or none. */
    @Synchronized
    fun merge(changes: List<Stamped>, now: Long = System.currentTimeMillis()) {
        val isValid = changes.all {
            it.number > 0 && it.time.size == 2 && it.time[0] >= 0 &&
                it.time[1] in 0..HIGHEST_COUNTER
        }
        ensure(isValid, "invalid time")
        // Real changes with lower numbers would never be asked for again.
        val isEarly = changes.any {
            it.time[0] > now + LATEST_FROM_NOW_MILLIS || it.number > now + NUMBERS_AHEAD
        }
        if (isEarly) throw SyncException(SyncError.ClockOff)
        write(changes)
    }

    /**
     * Changes another device lacks. Those of each device are in the order of their
     * numbers, so what it has stays true if only the first of them arrive. There can be
     * more than those returned.
     */
    @Synchronized
    fun missing(known: Have, limit: Int = Int.MAX_VALUE): List<Stamped> {
        val lacking = fields.entries
            .filter { (_, field) -> field.from.number > (known[field.from.device] ?: 0) }
            .groupBy { (key, field) ->
                Triple(field.from.device, field.from.number, key.first)
            }.values.map { set ->
                val changed = set.associate { (key, field) -> key.second to field.value }
                set.first().value.from.copy(set = changed)
            }
            .sortedWith(compareBy({ it.device }, { it.number }, { it.item }))
        if (limit == Int.MAX_VALUE) return lacking
        var size = 0
        val end = lacking.indexOfFirst {
            size += json.encodeToString(it).toByteArray().size
            size > BATCH_LIMIT
        }
        return lacking.take(if (end < 0) limit else minOf(limit, end + 1))
    }

    /** Whether a book or cover of this library has this hash. */
    @Synchronized
    fun hasFile(sha256: String): Boolean {
        val value = JsonPrimitive(sha256)
        return fields.any { (key, field) ->
            key.second in setOf("file", "cover") && field.value == value
        }
    }

    private fun write(changes: List<Stamped>) {
        if (changes.isEmpty()) return
        val isSmall = changes.all { json.encodeToString(it).length <= CHANGE_LIMIT }
        if (!isSmall) throw IOException("a change is too large")
        val batch = Batch(changes)
        FileOutputStream(file, true).use {
            it.write("${json.encodeToString(batch)}\n".toByteArray())
            it.fd.sync()
        }
        record(batch)
        if (written > 2 * fields.size + OLD_FIELDS) rewrite()
    }

    private fun record(batch: Batch) {
        for (change in batch.changes) {
            for ((name, value) in change.set) {
                val key = change.item to name
                val known = fields[key]
                if (known == null || wins(change, name, value, known)) {
                    fields[key] = Field(value, change)
                }
            }
            written += change.set.size
            latest = maxOf(latest, change.time, compareBy({ it[0] }, { it[1] }))
        }
        val seen = have.advanced(batch.changes)
        batch.have.forEach { (id, number) -> seen[id] = maxOf(number, seen[id] ?: 0) }
        have = seen
    }

    private fun wins(
        new: Stamped,
        name: String,
        value: JsonElement,
        old: Field,
    ): Boolean {
        // Pages from before pairing were counted on several devices: the highest wins.
        if (name == "pages" && PAGES_BEFORE.matches(new.item)) {
            val more = number(value) - number(old.value)
            if (more != 0L) return more > 0
        }
        val order = compareBy<Stamped>({ it.time[0] }, { it.time[1] }, { it.device })
            .thenBy { it.number }
        return order.compare(new, old.from) > 0
    }

    private fun number(value: JsonElement) = (value as? JsonPrimitive)?.longOrNull ?: 0

    private fun rewrite() {
        val batch = Batch(missing(emptyMap()), have)
        replaceFile(file) { it.writeText("${json.encodeToString(batch)}\n") }
        written = fields.size
    }
}

/** The key of this device, the devices paired with it and what they share. */
internal class Devices(private val file: File) {
    @Serializable
    private data class Shared(val right: String, val isReceived: Boolean)

    @Serializable
    private data class Device(
        val id: String,
        val name: String,
        val seen: Long,
        val libraries: Map<String, Shared>,
    )

    @Serializable
    private data class Content(
        val secret: String,
        val devices: List<Device> = emptyList(),
        val files: Map<String, String> = emptyMap(),
    )

    private var content = if (file.exists()) {
        json.decodeFromString<Content>(file.readText())
    } else {
        Content(randomBytes(KEY_BYTES).toHexString()).also(::write)
    }
    val identity = Identity(hexBytes(content.secret))

    private fun write(next: Content) {
        replaceFile(file) { it.writeText(json.encodeToString(next)) }
        content = next
    }

    private fun find(id: String) = content.devices.find { it.id == id }

    @Synchronized
    fun add(id: String, name: String, libraries: List<SyncLibrary>, isReceived: Boolean) {
        val known = find(id)?.libraries.orEmpty()
        // Otherwise a device that may only read could offer the library back to get more
        // rights.
        val added = libraries.filter {
            known[it.id]?.isReceived in setOf(null, isReceived)
        }
            .associate { it.id to Shared(it.right, isReceived) }
        val device = Device(id, name, System.currentTimeMillis(), known + added)
        write(content.copy(devices = content.devices.filter { it.id != id } + device))
    }

    @Synchronized
    fun remove(id: String) =
        write(content.copy(devices = content.devices.filter { it.id != id }))

    @Synchronized
    fun list() = content.devices.sortedBy { it.name }
        .map { SyncDevice(it.id, it.name, seen = it.seen) }

    @Synchronized
    fun saw(id: String) {
        val now = System.currentTimeMillis()
        val devices = content.devices.map { if (it.id == id) it.copy(seen = now) else it }
        write(content.copy(devices = devices))
    }

    @Synchronized
    fun isPaired(id: String) = find(id) != null

    /** The libraries shared with a device. */
    @Synchronized
    fun libraries(id: String) = find(id)?.libraries.orEmpty().keys

    /** The libraries whose changes are taken from a device. */
    @Synchronized
    fun sources(id: String) = find(id)?.libraries.orEmpty()
        .filterValues { it.isReceived || it.right != "Read" }.keys

    /** The devices that must not change a library. */
    @Synchronized
    fun readers(library: String) = content.devices
        .filter { it.libraries[library] == Shared("Read", false) }.map { it.id }.toSet()

    @Synchronized
    fun isReadOnly(library: String): Boolean {
        val rights = content.devices.mapNotNull { it.libraries[library] }
            .filter { it.isReceived }
        return rights.isNotEmpty() && rights.all { it.right == "Read" }
    }

    @Synchronized
    fun addFile(sha256: String, path: String) =
        write(content.copy(files = content.files + (sha256 to path)))

    @Synchronized
    fun file(sha256: String) = content.files[sha256]?.let(::File)
}
