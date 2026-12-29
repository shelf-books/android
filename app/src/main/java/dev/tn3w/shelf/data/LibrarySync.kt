// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import java.io.File
import java.io.IOException
import java.time.LocalDate
import java.util.UUID

private const val RETRY_MILLIS = 30_000L
private const val SETTLE_MILLIS = 300L

@Serializable
internal data class SyncRecord(
    val library: String,
    val memory: SyncMemory,
    val after: Map<String, Long> = emptyMap(),
    val shared: Set<String> = emptySet(),
    /** Files that were on this device at any time. */
    val seen: Set<String> = emptySet(),
)

internal interface SyncedLibrary {
    val edits: Flow<Any>

    fun bookFile(name: String): File

    /** Replaces the library with what [change] makes of it. It can be called repeatedly. */
    suspend fun exchange(change: (LibraryState, ReadingState) -> SyncState)

    /** Makes a file that arrived the one of its book. Null if it cannot be read. */
    suspend fun receive(work: Int, file: File, type: String): String?

    fun coverArrived()
}

/** Keeps the library the same as on the paired devices. */
class LibrarySync internal constructor(
    openEngine: Lazy<SyncEngine>,
    private val library: SyncedLibrary,
    private val contents: BookContents,
    private val file: File,
) {
    private val engine by openEngine
    private val running = Mutex()
    private val exchanging = Mutex()

    @Volatile private var sendings = 0
    private val missing = MutableStateFlow(emptyList<MissingFile>())
    private val record = MutableStateFlow(
        runCatching { json.decodeFromString<SyncRecord>(file.readText()) }.getOrNull(),
    )

    fun devices() = engine.devices()

    suspend fun remove(device: SyncDevice) = exchanging.withLock {
        engine.remove(device.id)
        if (engine.devices().isNotEmpty()) return@withLock
        file.delete()
        record.value = null
    }

    suspend fun pair(code: String) = withContext(Dispatchers.IO) {
        val shared = engine.pair(code).libraries.firstOrNull()
            ?: throw SyncException(SyncError.Refused)
        follow(shared)
    }

    /**
     * Shares this library with the device that uses the code [show] gets, if [allow] agrees
     * to its name.
     */
    suspend fun offer(show: (String) -> Unit, allow: suspend (String) -> Boolean) =
        withContext(Dispatchers.IO) {
            val id = record.value?.library ?: UUID.randomUUID().toString()
            val shared = SyncLibrary(id, "Shelf", "Work")
            engine.offer(show) { name -> listOf(shared).filter { allow(name) } }
            follow(shared)
        }

    private suspend fun follow(shared: SyncLibrary) = exchanging.withLock {
        if (record.value?.library == shared.id) return@withLock
        val today = LocalDate.now().toString()
        write(SyncRecord(shared.id, SyncMemory(UUID.randomUUID().toString(), today)))
    }

    /** Stays connected until it is cancelled. Never goes online without a paired device. */
    suspend fun run() = running.withLock {
        record.map { it?.library }.distinctUntilChanged()
            .collectLatest { if (it != null) connected(it) }
    }

    private suspend fun connected(id: String) = withContext(Dispatchers.IO) {
        retried { engine.start() }
        try {
            follow(id)
        } finally {
            withContext(NonCancellable) { engine.stop() }
        }
    }

    @OptIn(FlowPreview::class)
    private suspend fun follow(id: String) = coroutineScope {
        launch {
            library.edits.debounce(SETTLE_MILLIS).collectLatest {
                retried { exchange(id, null) }
            }
        }
        launch { missing.collectLatest { fetchBooks(id, it) } }
        while (isActive) {
            retried {
                val after = record.value?.after.orEmpty()
                val known = sendings
                exchange(id, engine.changes(id, after), known)
            }
        }
    }

    private suspend fun retried(work: suspend () -> Unit) {
        while (true) {
            try {
                return work()
            } catch (error: IOException) {
                Log.w("LibrarySync", "Trying again later", error)
                delay(RETRY_MILLIS)
            }
        }
    }

    private suspend fun exchange(id: String, found: SyncChanges?, known: Int = 0) =
        withContext(NonCancellable) {
            exchanging.withLock {
                // What was sent meanwhile can have won against what was found before.
                if (found != null && known != sendings) return@withLock
                val known = record.value?.takeIf { it.library == id } ?: return@withLock
                var result: Pair<SyncState, List<SyncItem>>? = null
                library.exchange { library, reading ->
                    SyncState(library, reading, known.memory)
                        .exchanged(found?.changes.orEmpty(), contents)
                        .also { result = it }
                        .first
                }
                val (state, changes) = checkNotNull(result)
                // Shared first: other devices ask for a file as soon as they know of it.
                val files = state.sharedFiles()
                val shared = share(files, known.shared)
                val seen = known.seen + shared
                // Written last: after a crash the same changes are found and sent again.
                if (changes.isNotEmpty()) send(id, changes)
                val after = found?.after ?: known.after
                write(SyncRecord(id, state.memory, after, shared, seen))
                missing.value = state.missingFiles(seen) { library.bookFile(it).exists() }
                fetchCovers(files)
            }
        }

    private fun send(id: String, changes: List<SyncItem>) = try {
        sendings++
        engine.set(id, changes)
    } catch (error: SyncException) {
        if (error.error != SyncError.ReadOnly) throw error
        Log.i("LibrarySync", "This device may only read")
    }

    private fun share(files: Map<String, String>, known: Set<String>): Set<String> {
        val here = files.filterValues { library.bookFile(it).exists() }
        (here - known).values.forEach { engine.shareFile(library.bookFile(it)) }
        return here.keys
    }

    private suspend fun fetchCovers(files: Map<String, String>) = files
        .filterValues { "-cover-" in it && !library.bookFile(it).exists() }
        .forEach { (hash, name) ->
            runSuspendCatching { engine.fetchFile(hash, library.bookFile(name)) }
                .onSuccess { library.coverArrived() }
                .onFailure { Log.i("LibrarySync", "A cover is not available yet") }
        }

    private suspend fun fetchBooks(id: String, files: List<MissingFile>) {
        var left = files
        while (left.isNotEmpty()) {
            left = left.filterNot { file ->
                runSuspendCatching { fetchBook(id, file) }
                    .onFailure { Log.i("LibrarySync", "A book is not available yet") }
                    .isSuccess
            }
            if (left.isNotEmpty()) delay(RETRY_MILLIS)
        }
    }

    private suspend fun fetchBook(id: String, file: MissingFile) {
        val arrived = library.bookFile("arriving-${file.hash}")
        arrived.parentFile?.mkdirs()
        if (!arrived.exists()) engine.fetchFile(file.hash, arrived)
        // Otherwise the new book would start this again before it is remembered.
        withContext(NonCancellable) { exchanging.withLock { receive(id, file, arrived) } }
    }

    private suspend fun receive(id: String, file: MissingFile, arrived: File) {
        val name = library.receive(file.work, arrived, file.type)
        arrived.delete()
        val known = record.value?.takeIf { it.library == id } ?: return
        val version = name?.let(contents::versionOf)
        val memory = version?.let { known.memory.received(file, it) } ?: known.memory
        write(known.copy(memory = memory, seen = known.seen + file.hash))
    }

    private fun write(next: SyncRecord) {
        file.parentFile?.mkdirs()
        replaceFile(file) { it.writeText(json.encodeToString(next)) }
        record.value = next
    }
}
