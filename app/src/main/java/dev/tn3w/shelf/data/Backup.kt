// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import android.Manifest.permission.INTERNET
import android.content.Context
import android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
import android.content.pm.PackageManager
import android.content.res.Resources
import android.net.Uri
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.buildChildDocumentsUriUsingTree
import android.provider.DocumentsContract.buildDocumentUriUsingTree
import android.provider.DocumentsContract.createDocument
import android.provider.DocumentsContract.deleteDocument
import android.provider.DocumentsContract.getTreeDocumentId
import android.provider.OpenableColumns
import android.provider.Settings.Secure
import android.util.Log
import android.webkit.MimeTypeMap
import androidx.annotation.StringRes
import androidx.core.net.toUri
import dev.tn3w.shelf.R
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.Serializable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.DigestInputStream
import java.security.MessageDigest
import java.time.LocalDate
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.math.roundToInt
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

internal const val BACKUP_ENTRY = "library.json"
internal const val BOOKS_PREFIX = "books/"
private const val KEPT_BACKUPS = 7
internal val SYNC_FILE = Regex("""shelf-sync-\w+\.json""")
private val AUTOMATIC_BACKUP = Regex("""shelf-\d{4}-\d{2}-\d{2}\.zip""")

@Serializable
data class Backup(
    val entries: List<Saved> = emptyList(),
    val progress: Map<Int, Progress> = emptyMap(),
    val activity: Map<String, Int> = emptyMap(),
    val dismissed: Set<Int> = emptySet(),
    val settings: Settings = Settings(),
    val bookmarks: Map<Int, List<Bookmark>> = emptyMap(),
    val highlights: Map<Int, List<Highlight>> = emptyMap(),
    val edited: Map<Int, Long> = emptyMap(),
    val removed: Map<Int, Long> = emptyMap(),
    val covers: Map<Int, ChosenCover> = emptyMap(),
    val linked: Map<Int, Int> = emptyMap(),
    val words: List<SavedWord> = emptyList(),
)

internal const val SHARED_COVER_PREFIX = "shelf-cover-"

private fun newestCovers(
    current: Map<Int, ChosenCover>,
    imported: Map<Int, ChosenCover>,
): Map<Int, ChosenCover> {
    val known = imported.filterValues { it.image.isEmpty() || isCover(it.image) }
    return (current.keys + known.keys).associateWith { work ->
        listOfNotNull(current[work], known[work]).maxBy { it.time }
    }
}

private fun <K, V : Comparable<V>> maxPerKey(first: Map<K, V>, second: Map<K, V>) =
    (first.keys + second.keys).associateWith { key ->
        listOfNotNull(first[key], second[key]).max()
    }

internal fun uploadedCovers(covers: Map<Int, ChosenCover>) = covers.values
    .map { it.image }
    .filter { BOOK_FILE.matches(it) }
    .toSet()

internal fun Context.deviceId() =
    Secure.getString(contentResolver, Secure.ANDROID_ID).orEmpty().ifEmpty { "device" }

internal fun readSyncFile(input: InputStream) =
    json.decodeFromString<Backup>(input.readAtMost(MAX_ENTRY_BYTES).decodeToString())

internal fun syncFileName(device: String) = "shelf-sync-$device.json"

internal fun automaticBackupName(day: LocalDate) = "shelf-$day.zip"

internal fun staleBackups(names: Collection<String>, kept: Int = KEPT_BACKUPS) =
    names.filter(AUTOMATIC_BACKUP::matches).sortedDescending().drop(kept)

internal fun readArchive(input: InputStream, directory: File) =
    ZipInputStream(input).use { archive ->
        if (archive.nextEntry?.name != BACKUP_ENTRY) return@use null
        val text = archive.readAtMost(MAX_ENTRY_BYTES).decodeToString()
        val backup = json.decodeFromString<Backup>(text)
        generateSequence { archive.nextEntry }
            .filter { it.name.startsWith(BOOKS_PREFIX) }
            .forEach { extractBook(directory, it.name, archive) }
        backup
    }

internal fun extractBook(
    directory: File,
    entry: String,
    input: InputStream,
    limit: Long = MAX_BOOK_BYTES,
) {
    val name = entry.removePrefix(BOOKS_PREFIX)
    if (!BOOK_FILE.matches(name)) return
    val target = directory.resolve(name).apply { parentFile?.mkdirs() }
    if (target.exists() || directory.usableSpace < limit) return
    replaceFile(target) { file ->
        file.outputStream().use { output ->
            copyWithProgress(input, output) { size ->
                check(size <= limit) { "$name is too large" }
            }
        }
    }
}

internal fun backupOf(library: LibraryState, reading: ReadingState) = Backup(
    library.entries,
    reading.progress,
    reading.activity,
    library.dismissed,
    library.settings.withoutAccounts(),
    reading.bookmarks,
    reading.highlights,
    reading.edited,
    library.removed,
    library.covers,
    library.linked,
    reading.words,
)

internal fun LibraryState.merge(imported: Backup) = copy(
    entries = newestPerWork(entries + imported.entries),
    dismissed = dismissed + imported.dismissed,
    covers = newestCovers(covers, imported.covers),
    settings = restoredSettings(imported.settings, settings),
)

internal fun LibraryState.withFoldersOf(
    imported: Settings,
    hasAccess: (String) -> Boolean,
) = copy(
    settings = settings.copy(
        onboarded = imported.onboarded,
        backupFolder = imported.backupFolder.takeIf(hasAccess).orEmpty(),
        watchFolder = imported.watchFolder.takeIf(hasAccess).orEmpty(),
    ),
)

internal fun ReadingState.merge(imported: Backup) = copy(
    progress = imported.progress.filterValues { BOOK_FILE.matches(it.file) } + progress,
    activity = maxPerKey(imported.activity, activity),
    bookmarks = joined(bookmarks, imported.bookmarks) {
        Triple(it.section, it.offset, it.page)
    },
    highlights = joined(highlights, imported.highlights) {
        Triple(it.section, it.start, it.end)
    },
    words = restoredWords(words, imported.words),
)

private fun <T> joined(
    current: Map<Int, List<T>>,
    imported: Map<Int, List<T>>,
    key: (T) -> Any,
) = (imported.keys + current.keys).associateWith { work ->
    (current[work].orEmpty() + imported[work].orEmpty()).distinctBy(key)
}

private fun restoredSettings(imported: Settings, current: Settings) = imported.copy(
    onboarded = current.onboarded,
    dailyGoal = imported.dailyGoal.coerceIn(0, MAX_DAILY_GOAL),
    yearlyGoal = imported.yearlyGoal.coerceIn(0, MAX_YEARLY_GOAL),
    reminder = current.reminder,
    reminderTime = current.reminderTime,
    language = imported.language.takeIf { it.isEmpty() || it in LANGUAGES }
        ?: current.language,
    fontScale = imported.fontScale.coerceIn(FONT_SCALES),
    lineSpacing = imported.lineSpacing.coerceIn(SPACING_RANGE),
    paragraphSpacing = imported.paragraphSpacing.coerceIn(PARAGRAPH_SPACING_RANGE),
    margin = imported.margin.coerceIn(MARGIN_RANGE),
    offline = current.offline,
    bookDetails = current.bookDetails,
    onlineCatalogue = current.onlineCatalogue,
    onlineRecommendations = current.onlineRecommendations,
    bookApiUrl = current.bookApiUrl,
    onlineCovers = current.onlineCovers,
    coverProxy = current.coverProxy,
    coverProxyUrl = current.coverProxyUrl,
    coverProxyKey = current.coverProxyKey,
    catalogueUpdates = current.catalogueUpdates,
    checkUpdates = current.checkUpdates,
    lastCatalogueCheck = current.lastCatalogueCheck,
    lastAppCheck = current.lastAppCheck,
    availableUpdate = current.availableUpdate,
    catalogueSource = current.catalogueSource,
    providers = current.providers,
    backupFolder = current.backupFolder,
    watchFolder = current.watchFolder,
    koreader = current.koreader,
)

internal fun LibraryState.synced(peer: Backup): LibraryState {
    val linked = linked + peer.linked
    val removed = maxPerKey(removed, peer.removed)
    val moved = { work: Int -> work.moved(linked::get) }
    val merged = (entries + peer.entries).map { it.copy(work = moved(it.work)) }
    val kept = newestPerWork(merged).filter { it.updated > (removed[it.work] ?: 0) }
    return copy(
        entries = kept,
        dismissed = dismissed + peer.dismissed.map(moved),
        removed = removed,
        covers = newestCovers(covers, peer.covers),
        linked = linked,
    )
}

internal fun ReadingState.synced(peer: Backup): ReadingState {
    val newer = peer.edited.filter { (work, time) -> time > (edited[work] ?: 0) }.keys
    fun <T> taken(current: Map<Int, T>, theirs: Map<Int, T>) =
        current - newer + theirs.filterKeys { it in newer }
    val peerProgress = peer.progress.filterValues { BOOK_FILE.matches(it.file) }
    return copy(
        progress = taken(progress, peerProgress),
        activity = maxPerKey(peer.activity, activity),
        bookmarks = taken(bookmarks, peer.bookmarks),
        highlights = taken(highlights, peer.highlights),
        edited = maxPerKey(edited, peer.edited),
        words = syncedWords(words, peer.words),
    )
}
