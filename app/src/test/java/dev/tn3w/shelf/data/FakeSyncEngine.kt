// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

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

    @Volatile var isStarted = false
        private set

    @Volatile var wasStarted = false
        private set
    private val paired = mutableListOf<SyncDevice>()

    override fun call(request: String): String {
        val values = json.parseToJsonElement(request).jsonObject
        fun text(name: String) = values.getValue(name).jsonPrimitive.content
        val answer = when (text("call")) {
            "pair" -> pair(text("code")) ?: return """{"error":"wrong_code"}"""

            "devices" -> json.encodeToJsonElement(paired.toList())

            "remove" -> {
                paired.removeAll { it.id == text("device") }
                JsonNull
            }

            "start" -> {
                wasStarted = true
                isStarted = true
                JsonNull
            }

            "stop" -> {
                isStarted = false
                JsonNull
            }

            "share_file" -> {
                val file = File(text("path"))
                network.files[StoredContents(file.parentFile!!).hashOf(file.name)] =
                    file.readBytes()
                JsonNull
            }

            "fetch_file" -> {
                val bytes = network.files[text("sha256")]
                    ?: return """{"error":"not_found"}"""
                File(text("target")).writeBytes(bytes)
                JsonNull
            }

            "set" -> {
                if (!mayWrite) return """{"error":"read_only"}"""
                val changes = values.getValue("changes")
                set(json.decodeFromJsonElement(changes))
                JsonNull
            }

            "changes" -> {
                val after = values.getValue("after").jsonObject["all"]?.jsonPrimitive?.int
                val found = network.changes(device, after ?: 0)
                val timeout = values.getValue("timeout").jsonPrimitive.long
                if (found.changes.isEmpty()) Thread.sleep(minOf(timeout, POLL_MILLIS))
                json.encodeToJsonElement(found)
            }

            else -> return """{"error":"storage"}"""
        }
        return JsonObject(mapOf("ok" to answer)).toString()
    }

    private fun pair(code: String): JsonElement? {
        if (code != "K7QM2XRD9HTA") return null
        paired += SyncDevice("c0", "Desk", connected = true)
        val libraries = listOf(SyncLibrary("home", "Home", "Work"))
        return json.encodeToJsonElement(Paired("Desk", libraries))
    }

    private fun set(changes: List<SyncItem>) {
        sent += changes
        network.set(device, changes)
    }
}
