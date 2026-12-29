// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import kotlinx.serialization.Serializable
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
internal interface SyncEngine {
    /** Stays connected to all paired devices until [stop]. */
    suspend fun start()

    suspend fun stop()

    suspend fun pair(code: String): Paired

    /**
     * Gives [show] a code and waits for one device that uses it. [choose] gets its name
     * and returns the libraries it may use, or none to refuse it. Returns the name.
     */
    suspend fun offer(
        show: (String) -> Unit,
        choose: suspend (String) -> List<SyncLibrary>,
    ): String

    fun devices(): List<SyncDevice>

    /** Ends all access of a device. */
    fun remove(device: String)

    /** Offers a book or cover to the devices that share its library. */
    fun shareFile(file: File)

    /** Continues where an earlier try stopped. */
    suspend fun fetchFile(sha256: String, target: File)

    /** Records changes made on this device, all or none. */
    fun set(library: String, changes: List<SyncItem>)

    /** Waits until others changed something [after] what is known, and returns it all. */
    suspend fun changes(library: String, after: Map<String, Long>): SyncChanges
}

enum class SyncError { WrongCode, Refused, Offline, ClockOff, ReadOnly, NotFound }

class SyncException(val error: SyncError) : IOException(error.name)

data class SyncDevice(
    val id: String,
    val name: String,
    val connected: Boolean = false,
    val seen: Long = 0,
    val clockOff: Boolean = false,
)

@Serializable
data class SyncLibrary(val id: String, val name: String, val right: String)

data class Paired(val device: String, val libraries: List<SyncLibrary>)

internal data class SyncChanges(val changes: List<SyncItem>, val after: Map<String, Long>)
