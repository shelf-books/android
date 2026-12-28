// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.io.IOException
import java.util.Locale

internal const val PAIRING_LINK = "https://app.shlf.bid/pair#"
private val PAIRING_CODE = Regex("[0-9A-HJKMNP-TV-Z]{12}")

/** Reads what was typed or scanned. A link that names a relay stays a link. */
fun pairingCodeIn(text: String): String? {
    val parts = text.trim().removePrefix(PAIRING_LINK).split('&', limit = 2)
    val code = parts[0].uppercase(Locale.ROOT)
        .filterNot { it == '-' || it.isWhitespace() }
        .replace('O', '0')
        .replace('I', '1')
        .replace('L', '1')
    if (!PAIRING_CODE.matches(code)) return null
    return if (parts.size == 1) code else "$PAIRING_LINK$code&${parts[1]}"
}

/** Connects to other devices and merges what they change. */
fun interface SyncEngine {
    /** Takes and returns JSON. Blocks, so it needs a thread of its own. */
    fun call(request: String): String
}

enum class SyncError(val word: String) {
    WrongCode("wrong_code"),
    Refused("refused"),
    Offline("offline"),
    ClockOff("clock_off"),
    ReadOnly("read_only"),
    Cancelled("cancelled"),
    NotFound("not_found"),
    Storage("storage"),
}

class SyncException(word: String) : IOException(word) {
    val error = SyncError.entries.firstOrNull { it.word == word }
}

@Serializable
data class SyncDevice(
    val id: String,
    val name: String,
    val connected: Boolean = false,
    val seen: Long = 0,
    @SerialName("clock_off") val clockOff: Boolean = false,
)

@Serializable
data class SyncLibrary(val id: String, val name: String, val right: String)

@Serializable
data class Paired(val device: String, val libraries: List<SyncLibrary>)

@Serializable
internal data class SyncChanges(val changes: List<SyncItem>, val after: Map<String, Long>)

fun SyncEngine.start() {
    ask("start")
}

fun SyncEngine.stop() {
    ask("stop")
}

fun SyncEngine.pair(code: String): Paired =
    json.decodeFromJsonElement(ask("pair", "code" to JsonPrimitive(code)))

fun SyncEngine.devices(): List<SyncDevice> = json.decodeFromJsonElement(ask("devices"))

fun SyncEngine.remove(device: String) {
    ask("remove", "device" to JsonPrimitive(device))
}

fun SyncEngine.shareFile(file: File) {
    ask("share_file", "path" to JsonPrimitive(file.path))
}

fun SyncEngine.fetchFile(sha256: String, target: File) {
    val path = JsonPrimitive(target.path)
    ask("fetch_file", "sha256" to JsonPrimitive(sha256), "target" to path)
}

internal fun SyncEngine.set(library: String, changes: List<SyncItem>) {
    val list = json.encodeToJsonElement(changes)
    ask("set", "library" to JsonPrimitive(library), "changes" to list)
}

/** Waits for changes [after] those already known and returns all there are. */
internal fun SyncEngine.changes(
    library: String,
    after: Map<String, Long>,
    timeoutMillis: Long,
): SyncChanges {
    val answer = ask(
        "changes",
        "library" to JsonPrimitive(library),
        "after" to json.encodeToJsonElement(after),
        "timeout" to JsonPrimitive(timeoutMillis),
    )
    val first = json.decodeFromJsonElement<SyncChanges>(answer)
    if (first.changes.isEmpty()) return first
    val rest = changes(library, first.after, 0)
    return SyncChanges(first.changes + rest.changes, rest.after)
}

private fun SyncEngine.ask(
    call: String,
    vararg values: Pair<String, JsonElement>,
): JsonElement {
    val request = JsonObject(mapOf("call" to JsonPrimitive(call)) + values)
    val answer = json.parseToJsonElement(call(request.toString())).jsonObject
    answer["error"]?.let { throw SyncException(it.jsonPrimitive.content) }
    return answer.getValue("ok")
}
