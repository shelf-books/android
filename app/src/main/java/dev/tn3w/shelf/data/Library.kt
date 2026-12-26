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
import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataMigration
import androidx.datastore.core.DataStore
import androidx.datastore.core.Serializer
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.dataStore
import dev.tn3w.shelf.R
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.KSerializer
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

private const val RECENT_LIMIT = 8
private const val LIBRARY_FILE = "library.json"
private const val READING_FILE = "reading.json"
private const val ACCOUNTS_FILE = "accounts.json"
private const val BACKUP_ENTRY = "library.json"
private const val BOOKS_PREFIX = "books/"
private const val KEPT_BACKUPS = 7
private val SYNC_FILE = Regex("""shelf-sync-\w+\.json""")
private val AUTOMATIC_BACKUP = Regex("""shelf-\d{4}-\d{2}-\d{2}\.zip""")
private val BOOK_FILE = Regex("""(-?\d+)(\.\w+|-cover-\d+)""")
val FONT_SCALES = 0.7f..1.8f
val SPACING_RANGE = 1.35f..1.8f
val PARAGRAPH_SPACING_RANGE = 0f..1f
val MARGIN_RANGE = 16..44

fun steppedFontScale(scale: Float, change: Float) =
    (((scale + change) * 10).roundToInt() / 10f).coerceIn(FONT_SCALES)

enum class Shelf(@StringRes val label: Int) {
    Reading(R.string.reading),
    Want(R.string.want_to_read),
    Read(R.string.finished),
    Abandoned(R.string.did_not_finish),
}

enum class BookFormat(@StringRes val label: Int) {
    Paper(R.string.format_paper),
    Ebook(R.string.format_ebook),
    Audiobook(R.string.format_audiobook),
}

@Serializable
data class Saved(
    val work: Int,
    val shelf: Shelf,
    val updated: Long,
    val title: String = "",
    val author: String = "",
    val cover: Int = 0,
    val rating: Int = 0,
    val isbn: String = "",
    val added: Long = 0,
    val libraryCover: LibraryCover? = null,
    val started: Long = 0,
    val finished: Long = 0,
    val review: String = "",
    val notes: String = "",
    val lists: List<String> = emptyList(),
    val formats: List<BookFormat> = emptyList(),
    val page: Int = 0,
    val pastReads: List<PastRead> = emptyList(),
    val language: String = "",
    val lentTo: String = "",
    val lentOn: Long = 0,
)

val Saved.isLent
    get() = lentTo.isNotEmpty()

fun Saved.lent(to: String, now: Long) = copy(lentTo = to.trim(), lentOn = now)

fun Saved.returned() = copy(lentTo = "", lentOn = 0)

fun Saved.toggledFormat(toggled: BookFormat) =
    copy(formats = if (toggled in formats) formats - toggled else formats + toggled)

@Serializable
data class PastRead(val started: Long = 0, val finished: Long)

internal fun pagesTurned(before: Int, after: Int) = (after - before).coerceAtLeast(0)

fun listName(name: String) = name.replace(',', ' ').trim().replace(WHITESPACE, " ")

fun withList(lists: List<String>, name: String) =
    (lists + listName(name)).filter(String::isNotEmpty).distinctBy(String::lowercase)

fun List<String>.hasList(name: String) = any { it.equals(name, ignoreCase = true) }

private fun List<String>.without(name: String) =
    filterNot { it.equals(name, ignoreCase = true) }

fun toggledList(lists: List<String>, name: String) =
    if (lists.hasList(name)) lists.without(name) else withList(lists, name)

fun List<Saved>.listNames() = flatMap { it.lists }
    .distinctBy(String::lowercase)
    .sortedBy(String::lowercase)

data class BookList(val name: String, val books: List<Saved>)

fun List<Saved>.bookLists() =
    listNames().map { name -> BookList(name, filter { it.lists.hasList(name) }) }

fun List<Saved>.commonLists() = listNames().filter { name ->
    isNotEmpty() && all { it.lists.hasList(name) }
}

internal fun List<Saved>.toggledList(works: Collection<Int>, name: String): List<Saved> {
    val inAll = filter { it.work in works }.commonLists().hasList(name)
    return map { saved ->
        if (saved.work !in works) return@map saved
        val lists = if (inAll) saved.lists.without(name) else withList(saved.lists, name)
        saved.copy(lists = lists)
    }
}

fun listText(name: String, books: List<Saved>) = buildString {
    appendLine(name)
    books.forEach { book ->
        append("\n• ").append(book.title)
        if (book.author.isNotBlank()) append(" — ").append(book.author)
    }
}

internal fun List<Saved>.renamedList(from: String, to: String?) = map { saved ->
    if (!saved.lists.hasList(from)) return@map saved
    val others = saved.lists.without(from)
    saved.copy(lists = to?.let { withList(others, it) } ?: others)
}

val Saved.finishedAt
    get() = finished.takeIf { it > 0 } ?: updated

fun Saved.dated() = if (shelf == Shelf.Read) copy(finished = finishedAt) else this

fun Saved.reads() = pastReads.mapIndexed { index, read ->
    copy(
        shelf = Shelf.Read,
        started = read.started,
        finished = read.finished,
        pastReads = pastReads.take(index),
    )
} + this

private fun Saved.reread() = copy(
    pastReads = pastReads + PastRead(started, finished),
    started = 0,
    finished = 0,
    page = 0,
)

internal fun LibraryState.withPlaced(book: Book, shelf: Shelf?, now: Long): LibraryState {
    val previous = entries.firstOrNull { it.work == book.work }
    val others = entries.filter { it.work != book.work }
    if (shelf != null) return copy(entries = others + placed(book, shelf, previous, now))
    if (previous == null) return this
    return copy(entries = others, removed = removed + (book.work to now))
}

internal fun shelfOnRead(shelf: Shelf) = if (shelf == Shelf.Want) Shelf.Reading else shelf

internal fun placed(book: Book, shelf: Shelf, previous: Saved?, now: Long): Saved {
    val dated = previous?.dated()
    val rereading = shelf == Shelf.Reading && previous?.shelf != Shelf.Reading
    val kept = if (rereading && (dated?.finished ?: 0) > 0) dated?.reread() else dated
    val started = when {
        shelf == Shelf.Reading && kept?.shelf != Shelf.Reading -> now
        else -> kept?.started ?: 0
    }
    val finished = when {
        shelf != Shelf.Read -> kept?.finished ?: 0
        kept?.shelf == Shelf.Read -> kept.finished
        else -> now
    }
    return (kept ?: book.toSaved(shelf)).copy(
        shelf = shelf,
        updated = now,
        title = book.title,
        author = book.author,
        cover = book.cover,
        libraryCover = book.libraryCover,
        language = kept?.language?.ifEmpty { null } ?: book.language,
        added = kept?.added?.takeIf { it > 0 } ?: now,
        started = started,
        finished = finished,
    )
}

internal fun List<Saved>.edited(work: Int, now: Long, change: (Saved) -> Saved) = map {
    if (it.work == work) change(it.dated()).copy(updated = now) else it
}

const val MAX_DAILY_GOAL = 500
const val MAX_YEARLY_GOAL = 999

@Serializable
data class Progress(
    val file: String,
    val section: Int = 0,
    val offset: Int = 0,
    val page: Int = 0,
    val pages: Int = 0,
    val rightToLeft: Boolean? = null,
    val listened: Boolean = false,
    val spoken: Int = 0,
    val read: Float? = null,
    val asText: Boolean = false,
) {
    val fraction
        get() = read ?: if (pages > 0) (page + 1f) / pages else null

    fun listenedTo(audiobook: Audiobook): Progress {
        if (pages <= 0 || audiobook.seconds <= 0) return this
        val heard = (audiobook.second.toLong() * pages / audiobook.seconds).toInt()
        val page = heard.coerceIn(0, pages - 1)
        return copy(page = page, listened = true, spoken = 0, read = null)
    }

    fun pageAt(passage: Int, start: Int, count: Int): Int {
        if (passage == start) return page
        if (passage < start) return page * passage / start
        val pagesLeft = (pages - page).coerceAtLeast(0)
        return page + pagesLeft * (passage - start) / (count - start)
    }

    fun pageIn(count: Int) = (page.toLong() * count / pages.coerceAtLeast(1)).toInt()
        .coerceIn(0, (count - 1).coerceAtLeast(0))

    fun onPage() = if (section == page) {
        copy(listened = false)
    } else {
        copy(section = page, offset = 0, listened = false, spoken = 0)
    }

    fun placedIn(document: TextDocument) = if (document.paged) onPage() else this

    fun viewedLike(other: Progress?): Progress {
        if (other == null) return this
        return copy(rightToLeft = other.rightToLeft, asText = other.asText)
    }
}

fun Audiobook.readTo(progress: Progress, timeline: Timeline? = null): Audiobook {
    timeline?.lineOf(progress)?.let { return atMillis(it.millis) }
    if (progress.pages <= 0) return this
    return at((progress.page.toLong() * seconds / progress.pages).toInt())
}

@Serializable
data class Bookmark(
    val section: Int = 0,
    val offset: Int = 0,
    val page: Int = 0,
    val excerpt: String = "",
) {
    fun placedIn(document: TextDocument) =
        if (document.paged && section != page) copy(section = page, offset = 0) else this
}

enum class ThemeMode(@StringRes val label: Int) {
    System(R.string.theme_system),
    Light(R.string.theme_light),
    Dark(R.string.theme_dark),
}

enum class PageColor(@StringRes val label: Int) {
    Theme(R.string.page_app),
    Paper(R.string.page_paper),
    Night(R.string.page_night),
}

@Serializable
data class Settings(
    val onboarded: Boolean = false,
    val language: String = "",
    val theme: ThemeMode = ThemeMode.System,
    val blackTheme: Boolean = false,
    val wallpaperColors: Boolean = true,
    val eInk: Boolean = false,
    val scanButton: Boolean = true,
    val dailyGoal: Int = 10,
    val yearlyGoal: Int = 0,
    val reminder: Boolean = false,
    val reminderTime: Int = 20 * 60,
    val fontScale: Float = 1f,
    val lineSpacing: Float = 1.55f,
    val paragraphSpacing: Float = 0f,
    val margin: Int = 28,
    val font: ReaderFont = ReaderFont.Serif,
    val justify: Boolean = false,
    val hyphenate: Boolean = true,
    val pageColor: PageColor = PageColor.Theme,
    val keepScreenOn: Boolean = true,
    val volumeKeys: Boolean = false,
    val scrollPages: Boolean = false,
    val autoScrollSpeed: Int = 4,
    val autoScrollStops: Boolean = false,
    val twoPages: Boolean = true,
    val rightToLeft: Boolean = false,
    val brightnessSwipe: Boolean = true,
    val speechRate: Float = 1f,
    val speechVoice: String = "",
    val characterVoices: Boolean = true,
    val skipSilence: Boolean = false,
    val volumeBoost: Boolean = false,
    val supportAsked: Boolean = false,
    val readerBrightness: Float? = null,
    val offline: Boolean = false,
    val bookDetails: Boolean = false,
    val onlineCatalogue: Boolean = false,
    val onlineRecommendations: Boolean = false,
    val bookApiUrl: String = "",
    val onlineCovers: Boolean = true,
    val coverProxy: Boolean = true,
    val coverProxyUrl: String = "",
    val coverProxyKey: String = "",
    val catalogueUpdates: Boolean = true,
    val checkUpdates: Boolean = true,
    val lastCatalogueCheck: Long = 0,
    val lastAppCheck: Long = 0,
    val availableUpdate: Release? = null,
    val catalogueSource: String = "",
    val providers: Set<String> = emptySet(),
    val defaultSource: String = "",
    val librarySort: LibrarySort = LibrarySort.Added,
    val libraryList: Boolean = false,
    val backupFolder: String = "",
    val watchFolder: String = "",
    val koreader: KoreaderAccount? = null,
)

@Serializable
data class Accounts(
    val coverProxyKey: String = "",
    val koreader: KoreaderAccount? = null,
)

internal val Settings.accounts get() = Accounts(coverProxyKey, koreader)

internal fun Settings.with(accounts: Accounts) =
    copy(coverProxyKey = accounts.coverProxyKey, koreader = accounts.koreader)

internal fun Settings.withoutAccounts() = with(Accounts())

fun storedLanguage(chosen: String, system: String) = if (chosen == system) "" else chosen

fun networkPermitted(context: Context) =
    context.checkSelfPermission(INTERNET) == PackageManager.PERMISSION_GRANTED

fun Settings.isOffline(context: Context) = offline || !networkPermitted(context)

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

data class Habit(
    val goal: Int,
    val today: Int,
    val streak: Int,
    val week: List<Int>,
    val day: LocalDate,
) {
    val done
        get() = today >= goal
}

internal fun Habit.messagePlural(): Pair<Int, Int> {
    val left = goal - today
    return when {
        streak == 0 -> R.plurals.start_streak to left
        today > 0 -> R.plurals.pages_left to left
        else -> R.plurals.keep_streak to goal
    }
}

fun Habit.message(resources: Resources): String {
    if (done) return resources.getString(R.string.goal_reached)
    val (plural, pages) = messagePlural()
    return resources.getQuantityString(plural, pages, pages)
}

internal fun habitOf(
    activity: Map<String, Int>,
    dailyGoal: Int,
    today: LocalDate = LocalDate.now(),
): Habit {
    val goal = dailyGoal.coerceAtLeast(1)
    fun pages(day: LocalDate) = activity[day.toString()] ?: 0
    val start = if (pages(today) >= goal) today else today.minusDays(1)
    val streak = generateSequence(start) { it.minusDays(1) }
        .takeWhile { pages(it) >= goal }
        .count()
    val week = (6 downTo 0).map { pages(today.minusDays(it.toLong())) }
    return Habit(goal, pages(today), streak, week, today)
}

internal fun dates(
    now: () -> LocalDate = LocalDate::now,
    interval: Duration = 1.minutes,
) = flow {
    while (true) {
        emit(now())
        delay(interval)
    }
}.distinctUntilChanged()

fun Book.toSaved(shelf: Shelf) = System.currentTimeMillis().let {
    Saved(work, shelf, it, title, author, cover, added = it, libraryCover = libraryCover)
}

fun Saved.toBook() = bookOf(work, title, author, cover, libraryCover)

private fun bookOf(
    work: Int,
    title: String,
    author: String,
    cover: Int = 0,
    libraryCover: LibraryCover? = null,
) = Book(
    work,
    title,
    authors = listOf(Author(0, author)),
    cover = cover,
    libraryCover = libraryCover,
)

typealias BookFinder = suspend (title: String, author: String) -> Book?

val Book.isLocal
    get() = work < 0

private fun localWork(hash: Int) = -1 - (hash and Int.MAX_VALUE)

fun ownBook(title: String, author: String) =
    bookOf(localWork((title + author).hashCode()), title, author)

private fun File.isTemporary() = extension in setOf("part", "tmp")

internal fun contentWork(input: InputStream, output: OutputStream): Int {
    val digest = MessageDigest.getInstance("SHA-256")
    DigestInputStream(input, digest).copyTo(output)
    return localWork(ByteBuffer.wrap(digest.digest()).int)
}

fun Context.displayName(uri: Uri): String {
    val name = contentResolver
        .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
        ?.use { cursor -> cursor.takeIf { it.moveToFirst() }?.getString(0) }
        ?: uri.lastPathSegment.orEmpty()
    if ('.' in name) return name
    val type = contentResolver.getType(uri) ?: return name
    val extension = MimeTypeMap.getSingleton().getExtensionFromMimeType(type)
    return if (extension == null) name else "$name.$extension"
}

suspend fun <T> Context.readFrom(uri: Uri, read: (InputStream) -> T): T? =
    withContext(Dispatchers.IO) {
        runSuspendCatching { contentResolver.openInputStream(uri)?.use(read) }.getOrNull()
    }

suspend fun Context.writeTo(uri: Uri, write: (OutputStream) -> Unit) =
    withContext(Dispatchers.IO) {
        runSuspendCatching { contentResolver.openOutputStream(uri)?.use(write) != null }
            .getOrDefault(false)
    }

@Serializable
data class LibraryState(
    val entries: List<Saved> = emptyList(),
    val recent: List<String> = emptyList(),
    val dismissed: Set<Int> = emptySet(),
    val settings: Settings = Settings(),
    val watched: Set<String> = emptySet(),
    val removed: Map<Int, Long> = emptyMap(),
    val covers: Map<Int, ChosenCover> = emptyMap(),
    val linked: Map<Int, Int> = emptyMap(),
    val checkedCovers: Set<String> = emptySet(),
)

@Serializable
data class ChosenCover(val image: String = "", val time: Long = 0)

private const val SHARED_COVER_PREFIX = "shelf-cover-"

private fun coverName(work: Int, cover: Int) = "$work-cover-$cover"

private fun isCover(image: String) = BOOK_FILE.matches(image) || isCoverAddress(image)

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

@Serializable
data class ReadingState(
    val progress: Map<Int, Progress> = emptyMap(),
    val activity: Map<String, Int> = emptyMap(),
    val bookmarks: Map<Int, List<Bookmark>> = emptyMap(),
    val highlights: Map<Int, List<Highlight>> = emptyMap(),
    val audiobooks: Map<Int, Audiobook> = emptyMap(),
    val listening: Set<Int> = emptySet(),
    val edited: Map<Int, Long> = emptyMap(),
    val words: List<SavedWord> = emptyList(),
    val synced: Map<Int, Progress> = emptyMap(),
)

private fun ReadingState.touched(work: Int) =
    copy(edited = edited + (work to System.currentTimeMillis()))

internal fun ReadingState.listeningSwitched(from: Int?, to: Int?) =
    copy(listening = listening - setOfNotNull(from) + setOfNotNull(to))

internal class JsonSerializer<T>(
    override val defaultValue: T,
    private val serializer: KSerializer<T>,
) : Serializer<T> {
    override suspend fun readFrom(input: InputStream): T = try {
        json.decodeFromString(serializer, input.readBytes().decodeToString())
    } catch (error: IllegalArgumentException) {
        throw CorruptionException("unreadable library data", error)
    }

    override suspend fun writeTo(t: T, output: OutputStream) =
        output.write(json.encodeToString(serializer, t).toByteArray())
}

private val Context.libraryStore by dataStore(
    LIBRARY_FILE,
    JsonSerializer(LibraryState(), LibraryState.serializer()),
)

private val Context.readingStore by dataStore(
    READING_FILE,
    JsonSerializer(ReadingState(), ReadingState.serializer()),
)

// Kept apart because cloud backups include the library but must not include keys.
private val Context.accountsStore by dataStore(
    ACCOUNTS_FILE,
    JsonSerializer(Accounts(), Accounts.serializer()),
    ReplaceFileCorruptionHandler { Accounts() },
    produceMigrations = { listOf(AccountsMigration(it.libraryStore)) },
)

internal class AccountsMigration(private val library: DataStore<LibraryState>) :
    DataMigration<Accounts> {
    private suspend fun stored() =
        library.data.orDefault(LibraryState()).first().settings.accounts

    override suspend fun shouldMigrate(currentData: Accounts) = stored() != Accounts()

    override suspend fun migrate(currentData: Accounts) = stored()

    override suspend fun cleanUp() =
        library.change { it.copy(settings = it.settings.withoutAccounts()) }
}

private fun <T> Flow<T>.orDefault(default: T) = catch {
    if (it !is IOException) throw it
    emit(default)
}

private suspend fun <T> DataStore<T>.change(transform: suspend (T) -> T) {
    try {
        updateData { transform(it) }
    } catch (error: CorruptionException) {
        Log.w("Library", "kept unreadable data unchanged", error)
    }
}

internal fun importedProgress(progress: Map<Int, Progress>, work: Int, name: String) =
    progress + (work to (progress[work]?.copy(file = name) ?: Progress(name)))

private const val MAX_LISTENED_TURN = 3

internal fun importedName(
    known: Saved?,
    metadata: Metadata?,
    fileName: String,
    fallbackAuthor: String,
): Metadata {
    if (known != null) return Metadata(known.title, known.author)
    val title = metadata?.title ?: fileName.substringBeforeLast('.').replace('_', ' ')
    return Metadata(title, metadata?.author ?: fallbackAuthor)
}

internal fun listenedPages(before: Progress?, after: Progress): Int {
    val turned = after.page - (before?.page ?: return 0)
    return if (turned in 1..MAX_LISTENED_TURN) turned else 0
}

private fun Progress.isBefore(other: Progress) =
    compareValuesBy(this, other, Progress::section, Progress::offset) < 0

internal fun keptPosition(stored: Progress?, start: Progress, next: Progress?): Progress {
    val onPage = stored != null && stored.file == start.file && !stored.isBefore(start) &&
        (next == null || stored.isBefore(next))
    if (!onPage) return start
    return stored.copy(
        page = start.page,
        pages = start.pages,
        listened = false,
        read = start.read,
    )
}

private fun ReadingState.withProgress(work: Int, progress: Progress, pagesRead: Int) =
    touched(work).copy(
        progress = this.progress + (work to progress),
        activity = if (pagesRead > 0) activity.addedToday(pagesRead) else activity,
    )

private fun Map<String, Int>.addedToday(pages: Int): Map<String, Int> {
    val today = LocalDate.now().toString()
    return this + (today to (this[today] ?: 0) + pages)
}

internal fun deleteOtherFormats(directory: File, work: Int, keep: String) = directory
    .listFiles { file -> file.name != keep && file.nameWithoutExtension == "$work" }
    .orEmpty()
    .forEach { it.delete() }

internal fun hasOtherContent(directory: File, work: Int, file: File) = directory
    .listFiles { other -> other.nameWithoutExtension == "$work" }
    .orEmpty()
    .any { !sameContent(file, it) }

class Library(private val context: Context, private val scope: CoroutineScope) {
    private val libraryStore = context.libraryStore
    private val readingStore = context.readingStore
    private val accountsStore = context.accountsStore
    private val state = libraryStore.data.orDefault(LibraryState())
    private val reading = readingStore.data.orDefault(ReadingState())

    private fun <T> Flow<T>.shared() = distinctUntilChanged()
        .flowOn(Dispatchers.Default)
        .shareIn(scope, SharingStarted.WhileSubscribed(5_000), replay = 1)

    val saved = state.map { it.entries.sortedByDescending(Saved::updated) }.shared()

    val recentSearches = state.map { it.recent }.shared()

    val dismissed = state.map { it.dismissed }.shared()

    val covers = state.map { state ->
        state.covers.filterValues { isCover(it.image) }.mapValues { it.value.image }
    }.shared()

    val progress = reading.map { it.progress }.shared()

    val bookmarks = reading.map { it.bookmarks }.shared()

    val highlights = reading.map { it.highlights }.shared()

    val words = reading.map { state ->
        state.words.filterNot { it.removed }.sortedByDescending { it.added }
    }.shared()

    val audiobooks = reading.map { it.audiobooks }.shared()

    val activity = reading.map { it.activity }.shared()

    val lastRead = reading.map { it.edited }.shared()

    val settings = state.map { it.settings }
        .combine(accountsStore.data.orDefault(Accounts()), Settings::with)
        .shared()

    val habit = combine(activity, settings, dates()) { activity, settings, today ->
        habitOf(activity, settings.dailyGoal, today)
    }.shared()

    private val _synced = MutableStateFlow<Pair<Int, Progress>?>(null)
    val synced = _synced.asStateFlow()

    private val started = System.currentTimeMillis()

    private val booksDir
        get() = context.filesDir.resolve("books")

    val timelines = Timelines(context.filesDir.resolve("timelines"))

    fun bookFile(name: String) = booksDir.resolve(name)

    private fun newBookFile(name: String) = bookFile(name).apply { parentFile?.mkdirs() }

    private suspend fun entryOf(work: Int) = saved.first().firstOrNull { it.work == work }

    private suspend fun backupTree() =
        settings.first().backupFolder.ifEmpty { null }?.toUri()

    suspend fun deleteTemporaryFiles() = withContext(Dispatchers.IO) {
        val unfinished = listOf(booksDir, audioDir)
            .flatMap { it.listFiles(File::isTemporary).orEmpty().toList() }
        val extracted = context.cacheDir.listFiles { file ->
            file.name.startsWith(EXTRACTED_PREFIX)
        }
        (unfinished + extracted.orEmpty())
            .filter { it.lastModified() < started }
            .forEach(File::deleteRecursively)
    }

    suspend fun progressOf(work: Int) = reading.first().progress[work]

    suspend fun hasFile(progress: Progress?) = withContext(Dispatchers.IO) {
        progress != null && bookFile(progress.file).exists()
    }

    suspend fun hasText(work: Int) = progressOf(work)?.let {
        extensionOf(it.file) !in COMIC_FORMATS && hasFile(it)
    } == true

    suspend fun importBook(book: Book, uri: Uri): Boolean {
        val fileName = withContext(Dispatchers.IO) { context.displayName(uri) }
        if (!isReadable(fileName)) return false
        val name = "${book.work}.${extensionOf(fileName)}"
        if (!attach(book, name) { checkNotNull(copy(uri, it)) }) return false
        useEmbeddedCover(book.work, bookFile(name))
        return true
    }

    suspend fun download(
        book: Book,
        offer: Offer,
        onProgress: (Float) -> Unit,
    ): Boolean {
        val tracks = offer.recording?.tracks
        if (tracks != null) return downloadAudio(book, offer, tracks, onProgress)
        val name = "${book.work}.${offer.format}"
        return attach(book, name) { fetchBook(offer, it, onProgress) }
    }

    private suspend fun downloadAudio(
        book: Book,
        offer: Offer,
        tracks: List<AudioFile>,
        onProgress: (Float) -> Unit,
    ): Boolean {
        if (context.filesDir.usableSpace < offer.bytes) throw NoSpaceException()
        val files = savedAudio(tracks) { file, target ->
            val index = tracks.indexOf(file)
            fetchBook(offer.copy(link = file.uri), target) {
                onProgress((index + it) / tracks.size)
            }
            checkNotNull(context.audioFile(Uri.fromFile(target))) { "no audio" }
        }
        if (saved.first().none { it.work == book.work }) place(book, Shelf.Reading)
        storeAudio(book.work, files)
        return true
    }

    suspend fun download(
        book: Book,
        client: CatalogClient,
        file: Acquisition,
        onProgress: (Float) -> Unit,
    ) = attach(book, "${book.work}.${file.format}") {
        client.download(file, it, onProgress)
    }

    private suspend fun attach(
        book: Book,
        name: String,
        write: suspend (File) -> Unit,
    ): Boolean {
        val written = withContext(Dispatchers.IO) {
            val target = newBookFile(name)
            val checked = bookFile("checking-$name")
            try {
                runSuspendCatching {
                    write(checked)
                    check(opens(checked)) { "cannot open $name" }
                    check(checked.renameTo(target)) { "cannot replace $name" }
                }.isSuccess
            } finally {
                checked.delete()
            }
        }
        if (!written) return false
        withContext(Dispatchers.IO) {
            deleteOtherFormats(booksDir, book.work, keep = name)
        }
        val previous = progress.first()[book.work]?.takeIf { it.file == name }
        if (previous == null) forgetMarks(book.work)
        saveProgress(book.work, previous ?: Progress(name))
        place(book, Shelf.Reading)
        useOverlay(book.work, imported = true)
        return true
    }

    suspend fun importFile(uri: Uri, find: BookFinder): Int? =
        withContext(Dispatchers.IO) {
            val fileName = runSuspendCatching { context.displayName(uri) }.getOrNull()
            if (fileName != null && extensionOf(fileName) in AUDIO_EXTENSIONS) {
                return@withContext importAudio(uri, find)
            }
            if (fileName == null || !isReadable(fileName)) return@withContext null
            importBook(fileName, find = find) { output ->
                context.readFrom(uri) { input -> contentWork(input, output) }
            }
        }

    suspend fun importDownload(
        file: File,
        title: String,
        author: String,
        find: BookFinder,
    ) = withContext(Dispatchers.IO) {
        importBook("$title.${file.extension}", author, find, replaces = true) { output ->
            file.inputStream().use { contentWork(it, output) }
        }
    }

    private suspend fun importBook(
        fileName: String,
        fallbackAuthor: String = "",
        find: BookFinder,
        replaces: Boolean = false,
        write: suspend (OutputStream) -> Int?,
    ): Int? {
        val temporary = File.createTempFile("import", ".tmp", booksDir.apply { mkdirs() })
        val hashed = temporary.outputStream().use { write(it) }
        val extension = extensionOf(fileName)
        val written = bookFile("$hashed.$extension")
        if (hashed == null || !temporary.renameTo(written)) {
            temporary.delete()
            return null
        }
        if (!opens(written)) {
            written.delete()
            return null
        }
        val entries = saved.first()
        val known = entries.firstOrNull { it.work == hashed }
        val metadata = readMetadata(written)
        val (title, author) = importedName(known, metadata, fileName, fallbackAuthor)
        val cover = known?.cover?.takeIf { it != 0 }
        val match = find(title, author)
            ?.takeIf { replaces || !hasOtherContent(booksDir, it.work, written) }
        val book = match
            ?: bookOf(hashed, title, author, cover ?: embeddedCover(hashed, written))
        val name = "${book.work}.$extension"
        if (book.work != hashed && !written.renameTo(bookFile(name))) {
            written.delete()
            return null
        }
        if (book.work != hashed && known != null) link(mapOf(hashed to book))
        deleteOtherFormats(booksDir, book.work, keep = name)
        readingStore.change {
            it.copy(progress = importedProgress(it.progress, book.work, name))
        }
        val shelf = entries.firstOrNull { it.work == book.work }?.shelf ?: known?.shelf
        place(book, shelf ?: Shelf.Reading)
        if (!book.isLocal) useEmbeddedCover(book.work, bookFile(name))
        val language = metadata?.language.orEmpty()
        if (language.isNotEmpty()) edit(book.work) { it.copy(language = language) }
        useOverlay(book.work, imported = true)
        return book.work
    }

    suspend fun importFromFolder(find: BookFinder): Int = withContext(Dispatchers.IO) {
        val folder = settings.first().watchFolder.ifEmpty { return@withContext 0 }
        val files = runCatching { context.filesIn(folder.toUri()) }
            .getOrElse { return@withContext 0 }
        val groups = folderImports(files, state.first().watched)
        val imported = groups.count { importGroup(it, find) != null }
        val seen = groups.flatten().map(FolderFile::uri)
        libraryStore.change { it.copy(watched = it.watched + seen) }
        imported
    }

    private suspend fun importGroup(group: List<FolderFile>, find: BookFinder): Int? {
        val first = group.first()
        val audio = first.extension in AUDIO_EXTENSIONS
        if (!audio) return importFile(first.uri.toUri(), find)
        val files = group.mapNotNull { context.audioFile(it.uri.toUri()) }
        return if (files.isEmpty()) null else importAudio(files, find)
    }

    private suspend fun importAudio(uri: Uri, find: BookFinder) =
        keptAudio(uri)?.let { importAudio(listOf(it), find) }

    suspend fun downloadAudio(
        files: List<AudioFile>,
        find: BookFinder,
        fetch: suspend (AudioFile, File) -> Unit,
    ): Int = importAudio(savedAudio(files, fetch), find)

    private suspend fun savedAudio(
        files: List<AudioFile>,
        fetch: suspend (AudioFile, File) -> Unit,
    ): List<AudioFile> = withContext(Dispatchers.IO) {
        val folder = audioDir.resolve(UUID.randomUUID().toString())
        val partial = audioDir.resolve("${folder.name}.part").apply { mkdirs() }
        try {
            val local = files.mapIndexed { index, file ->
                val name = "$index-${file.name.replace('/', '_')}"
                fetch(file, partial.resolve(name))
                file.copy(uri = Uri.fromFile(folder.resolve(name)).toString())
            }
            check(partial.renameTo(folder)) { "cannot keep the audio" }
            local
        } finally {
            partial.deleteRecursively()
        }
    }

    suspend fun importAudio(files: List<AudioFile>, find: BookFinder): Int {
        val title = titleOf(files)
        val author = authorOf(files)
        val match = matchingBook(saved.first(), title, author)
        val book = match?.toBook() ?: find(title, author) ?: ownBook(title, author)
        if (match == null) place(book, Shelf.Reading)
        storeAudio(book.work, files)
        return book.work
    }

    suspend fun attachAudio(work: Int, uris: List<Uri>): Boolean {
        val files = withContext(Dispatchers.IO) { uris.mapNotNull(::keptAudio) }
        if (files.isEmpty()) return false
        storeAudio(work, files)
        return true
    }

    private suspend fun storeAudio(work: Int, files: List<AudioFile>) {
        val previous = audiobooks.first()[work]
        release(previous?.tracks.orEmpty().map { it.uri } - files.map { it.uri }.toSet())
        val audiobook = audiobookOf(files).keepingBookmarks(previous)
        readingStore.change { it.copy(audiobooks = it.audiobooks + (work to audiobook)) }
    }

    suspend fun useOverlay(work: Int, imported: Boolean = false) =
        withContext(Dispatchers.IO) {
            if (imported && timelineOf(work) == null) timelines.remove(work)
            val known = timelines.of(work) != null || work in audiobooks.first()
            if (known) return@withContext
            val file = progressOf(work)?.let { bookFile(it.file) }
            val overlay = file?.let(::overlayOf) ?: return@withContext
            runSuspendCatching { storeOverlay(work, overlay) }
                .onFailure { Log.w("Library", "cannot use the overlay", it) }
        }

    private suspend fun storeOverlay(work: Int, overlay: Overlay) {
        val inside = overlay.audio.mapIndexed { index, path ->
            AudioFile(path, path.substringAfterLast('/'), track = index + 1)
        }
        val lengths = mutableListOf<Long>()
        val copies = savedAudio(inside) { file, target ->
            overlay.copyAudio(file.uri, target)
            val audio = context.audioFile(Uri.fromFile(target))
            lengths += checkNotNull(audio) { "no audio" }.millis
        }
        val book = entryOf(work)?.title.orEmpty()
        val files = copies.mapIndexed { index, copy ->
            val chapters = overlay.chaptersIn(overlay.audio[index])
            val title = chapters.firstOrNull()?.title ?: book
            copy.copy(title = title, millis = lengths[index], chapters = chapters)
        }
        timelines.keep(work, overlay.timeline(files))
        storeAudio(work, files)
    }

    suspend fun detachAudio(work: Int) {
        release(audiobooks.first()[work]?.tracks.orEmpty().map { it.uri })
        withContext(Dispatchers.IO) { timelines.decline(work) }
        readingStore.change { it.copy(audiobooks = it.audiobooks - work) }
    }

    suspend fun fits(work: Int, timeline: Timeline) = withContext(Dispatchers.IO) {
        val audiobook = audiobooks.first()[work]
        val file = progressOf(work)?.let { bookFile(it.file) }
        audiobook != null && file != null && timeline.fits(file.length(), audiobook)
    }

    suspend fun timelineOf(work: Int) = withContext(Dispatchers.IO) {
        timelines.of(work)?.takeIf { fits(work, it) }
    }

    fun watchTimeline(work: Int): Flow<Timeline?> {
        val tracks = audiobooks.map { it[work]?.tracks }.distinctUntilChanged()
        return combine(timelines.watch(work), tracks) { _, _ -> timelineOf(work) }
    }

    suspend fun saveAudioPosition(work: Int, track: Int, millis: Long) {
        val timeline = timelineOf(work)
        readingStore.change { state ->
            val book = state.audiobooks[work] ?: return@change state
            val heard = book.copy(track = track, millis = millis)
            val read = state.progress[work]?.listenedTo(heard, timeline)
            val progress = read?.let { state.progress + (work to it) } ?: state.progress
            state.copy(
                audiobooks = state.audiobooks + (work to heard),
                progress = progress,
            )
        }
    }

    suspend fun syncAudioTo(work: Int, progress: Progress) {
        val timeline = timelineOf(work)
        changeAudiobook(work) { it.readTo(progress, timeline) }
    }

    suspend fun changeAudiobook(work: Int, change: (Audiobook) -> Audiobook) =
        readingStore.change { state ->
            val book = state.audiobooks[work] ?: return@change state
            state.copy(audiobooks = state.audiobooks + (work to change(book)))
        }

    private val audioDir get() = context.filesDir.resolve("audio")

    private fun keptAudio(uri: Uri): AudioFile? {
        val kept = runCatching {
            context.contentResolver.takePersistableUriPermission(
                uri,
                FLAG_GRANT_READ_URI_PERMISSION,
            )
        }.isSuccess
        val playable = if (kept) uri else copiedAudio(uri) ?: return null
        val file = context.audioFile(playable)
        if (file == null) release(listOf(playable.toString()))
        return file
    }

    private fun copiedAudio(uri: Uri): Uri? {
        val name = context.displayName(uri).replace('/', '_')
        val target = audioDir.resolve(UUID.randomUUID().toString()).resolve(name)
        target.parentFile?.mkdirs()
        val copied = runCatching {
            context.contentResolver.openInputStream(uri)!!.use { input ->
                target.outputStream().use(input::copyTo)
            }
        }
        if (copied.isSuccess) return Uri.fromFile(target)
        target.parentFile?.deleteRecursively()
        return null
    }

    private fun release(uris: Collection<String>) =
        uris.map(String::toUri).forEach { uri ->
            val copy = uri.path?.let(::File)?.takeIf { uri.scheme == "file" }
            if (copy != null && copy.startsWith(audioDir)) {
                copy.parentFile?.deleteRecursively()
                return@forEach
            }
            runCatching {
                context.contentResolver.releasePersistableUriPermission(
                    uri,
                    FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
        }

    private fun extensionOf(fileName: String) = File(fileName).extension.lowercase()

    private fun isReadable(fileName: String) =
        extensionOf(fileName) in READABLE_EXTENSIONS

    fun coverFile(book: Book) = bookFile(coverName(book.work, book.cover))

    private fun embeddedCover(work: Int, book: File): Int {
        val cover = Random.nextInt(1, Int.MAX_VALUE)
        val target = bookFile(coverName(work, cover))
        if (writeCover(book, target)) return cover
        target.delete()
        return 0
    }

    private suspend fun useEmbeddedCover(work: Int, book: File) {
        val chosen = state.first().covers[work]?.image.orEmpty()
        if (chosen.isNotEmpty()) return
        val cover = withContext(Dispatchers.IO) { embeddedCover(work, book) }
        if (cover != 0) chooseCover(work, coverName(work, cover))
    }

    suspend fun addEmbeddedCovers() = withContext(Dispatchers.IO) {
        val files = progress.first()
        val candidates = saved.first()
            .filter { it.work < 0 && it.cover == 0 }
            .mapNotNull { entry ->
                val file = files[entry.work]?.let { bookFile(it.file) }
                file?.takeIf(File::exists)?.let { entry.work to coverCheckKey(it) }
            }
        val checked = state.first().checkedCovers
        val keys = candidates.map { it.second }.toSet()
        if (keys == checked) return@withContext
        val covers = candidates
            .filter { it.second !in checked }
            .mapNotNull { (work, key) ->
                val file = bookFile(key.substringBefore(':'))
                embeddedCover(work, file).takeIf { it != 0 }?.let { work to it }
            }
            .toMap()
        libraryStore.change { state ->
            val entries = state.entries.map {
                it.copy(cover = covers[it.work] ?: it.cover)
            }
            state.copy(entries = entries, checkedCovers = keys)
        }
    }

    suspend fun saveCover(work: Int, uri: Uri): Int? = withContext(Dispatchers.IO) {
        val cover = Random.nextInt(1, Int.MAX_VALUE)
        val name = coverName(work, cover)
        val target = newBookFile(name)
        if (copy(uri, target) == null) {
            target.delete()
            return@withContext null
        }
        deleteCovers(work, keep = name)
        cover
    }

    fun coverModel(choice: String, onlineCovers: Boolean): Any? {
        if (!choice.startsWith("https://")) return bookFile(choice)
        return choice.takeIf { onlineCovers }
    }

    suspend fun chooseCover(work: Int, choice: String?) {
        withContext(Dispatchers.IO) { deleteCovers(work, keep = choice.orEmpty()) }
        val chosen = ChosenCover(choice.orEmpty(), System.currentTimeMillis())
        libraryStore.change { it.copy(covers = it.covers + (work to chosen)) }
    }

    suspend fun uploadCover(work: Int, uri: Uri) {
        val cover = saveCover(work, uri) ?: return
        chooseCover(work, coverName(work, cover))
    }

    private fun deleteCovers(work: Int, keep: String) = booksDir
        .listFiles { file -> file.name.startsWith("$work-cover-") && file.name != keep }
        .orEmpty()
        .forEach { it.delete() }

    private suspend fun copy(uri: Uri, target: File) =
        context.readFrom(uri) { input -> target.outputStream().use(input::copyTo) }

    fun voiceCache(work: Int) = context.filesDir.resolve("voices/$work.json")

    suspend fun deleteBook(work: Int, keepShelves: Boolean = false) =
        withContext(Dispatchers.IO) {
            progress.first()[work]?.let { bookFile(it.file).delete() }
            detachAudio(work)
            voiceCache(work).delete()
            timelines.remove(work)
            readingStore.change {
                it.touched(work).copy(
                    progress = it.progress - work,
                    bookmarks = it.bookmarks - work,
                    highlights = it.highlights - work,
                    listening = it.listening - work,
                )
            }
            if (keepShelves) return@withContext
            chooseCover(work, null)
            libraryStore.change { library ->
                library.copy(
                    entries = library.entries.filter { it.work != work },
                    removed = library.removed + (work to System.currentTimeMillis()),
                )
            }
        }

    suspend fun place(book: Book, shelf: Shelf?) = libraryStore.change {
        it.withPlaced(book, shelf, System.currentTimeMillis())
    }

    suspend fun edit(work: Int, change: (Saved) -> Saved) = libraryStore.change {
        it.copy(entries = it.entries.edited(work, System.currentTimeMillis(), change))
    }

    suspend fun logPage(work: Int, page: Int) {
        val before = entryOf(work)?.page ?: return
        edit(work) { it.copy(page = page) }
        val turned = pagesTurned(before, page)
        if (turned > 0) addPagesRead(turned)
    }

    suspend fun toggleList(works: Collection<Int>, name: String) = libraryStore.change {
        it.copy(entries = it.entries.toggledList(works, name))
    }

    suspend fun renameList(from: String, to: String?) = libraryStore.change {
        it.copy(entries = it.entries.renamedList(from, to))
    }

    suspend fun importCsv(
        uri: Uri,
        catalogue: Books?,
        onProgress: (Float) -> Unit,
    ): CsvReport? {
        val text =
            context.readFrom(uri) { it.readBytes().decodeToString() } ?: return null
        val books = csvBooks(text).ifEmpty { return null }
        val missing = mutableListOf<String>()
        val entries = withContext(Dispatchers.Default) {
            val matches = catalogue?.match(books, onProgress).orEmpty()
            books.mapIndexed { index, row ->
                val match = matches.getOrNull(index)
                if (match == null) missing += row.title
                val book = match ?: ownBook(row.title, row.author)
                book.toSaved(row.shelf)
                    .copy(
                        updated = row.date,
                        rating = row.rating,
                        isbn = row.isbn,
                        added = row.date,
                        review = row.review,
                        notes = row.notes,
                        lists = row.lists,
                    )
            }
        }
        libraryStore.change { it.copy(entries = newestPerWork(it.entries + entries)) }
        return CsvReport(books.size, missing)
    }

    suspend fun exportCsv(uri: Uri): Boolean {
        val entries = saved.first()
        return context.writeTo(uri) { it.write(csvOf(entries).toByteArray()) }
    }

    suspend fun saveProgress(work: Int, progress: Progress, pagesRead: Int = 0) =
        readingStore.change { it.withProgress(work, progress, pagesRead) }

    suspend fun isListening(work: Int) = work in reading.first().listening

    suspend fun ownCover(work: Int) = withContext(Dispatchers.IO) {
        progressOf(work)?.let { epubCover(bookFile(it.file)) }
    }

    suspend fun startReading(work: Int) {
        val entry = entryOf(work) ?: return
        val shelf = shelfOnRead(entry.shelf)
        if (shelf != entry.shelf) place(entry.toBook(), shelf)
    }

    suspend fun switchListening(from: Int?, to: Int?) =
        readingStore.change { it.listeningSwitched(from, to) }

    suspend fun addPagesRead(pages: Int) = readingStore.change {
        it.copy(activity = it.activity.addedToday(pages))
    }

    suspend fun saveListened(work: Int, progress: Progress) = readingStore.change {
        val before = it.progress[work]
        val pagesRead = listenedPages(before, progress)
        it.withProgress(work, progress.viewedLike(before), pagesRead)
    }

    suspend fun changeBookmarks(work: Int, change: (List<Bookmark>) -> List<Bookmark>) =
        readingStore.change {
            it.touched(work).copy(bookmarks = it.bookmarks.changed(work, change))
        }

    suspend fun changeHighlights(
        work: Int,
        change: (List<Highlight>) -> List<Highlight>,
    ) = readingStore.change {
        it.touched(work).copy(highlights = it.highlights.changed(work, change))
    }

    suspend fun saveWord(word: SavedWord) = readingStore.change {
        it.copy(words = it.words.with(word.copy(updated = System.currentTimeMillis())))
    }

    suspend fun removeWord(word: SavedWord) = saveWord(word.forgotten())

    suspend fun exportWords(uri: Uri): Boolean {
        val saved = words.first()
        return context.writeTo(uri) { it.write(ankiCsv(saved).toByteArray()) }
    }

    private suspend fun forgetMarks(work: Int) = readingStore.change {
        it.touched(work).copy(
            bookmarks = it.bookmarks - work,
            highlights = it.highlights - work,
        )
    }

    suspend fun exportNotes(uri: Uri, format: NotesFormat, work: Int? = null): Boolean {
        val marks = highlights.first().filterKeys { work == null || it == work }
        val books = bookNotes(saved.first(), marks)
        return context.writeTo(uri) { it.write(format.render(books).toByteArray()) }
    }

    suspend fun updateSettings(change: (Settings) -> Settings) =
        accountsStore.change { accounts ->
            var updated = accounts
            libraryStore.change { library ->
                val settings = change(library.settings.with(accounts))
                updated = settings.accounts
                library.copy(settings = settings.withoutAccounts())
            }
            updated
        }

    suspend fun remember(query: String) = libraryStore.change { library ->
        val trimmed = query.trim()
        val recent = listOf(trimmed) + library.recent.filter { it != trimmed }
        library.copy(recent = recent.take(RECENT_LIMIT))
    }

    suspend fun clearSearches() = libraryStore.change { it.copy(recent = emptyList()) }

    suspend fun redirect(alias: (Int) -> Int?) {
        val works =
            saved.first().map { it.work } + progress.first().keys + dismissed.first()
        if (works.none { alias(it) != null }) return
        withContext(Dispatchers.IO) { moveFiles(alias) }
        libraryStore.change { it.redirect(alias = alias) }
        readingStore.change { it.redirect(alias) }
    }

    private fun moveFiles(alias: (Int) -> Int?) {
        moveBookFiles(booksDir, alias)
        timelines.move(alias)
    }

    suspend fun linkToCatalogue(find: BookFinder) {
        val files = progress.first()
        val audio = audiobooks.first()
        val imported = saved.first().filter { it.work in files || it.work in audio }
        val found = catalogueMatches(imported, find)
            .filterNot { (work, book) -> work in audio && book.work in audio }
        val matches = linkableMatches(found, files) { imported, existing ->
            sameContent(bookFile(imported), bookFile(existing))
        }
        if (matches.isNotEmpty()) link(matches)
    }

    private suspend fun link(matches: Map<Int, Book>) {
        val alias = { work: Int -> matches[work]?.work }
        withContext(Dispatchers.IO) { moveFiles(alias) }
        libraryStore.change { it.linked(matches, System.currentTimeMillis()) }
        readingStore.change { it.redirect(alias) }
    }

    suspend fun dismiss(work: Int) =
        libraryStore.change { it.copy(dismissed = it.dismissed + work) }

    suspend fun undismiss(works: Set<Int>) =
        libraryStore.change { it.copy(dismissed = it.dismissed - works) }

    suspend fun exportTo(uri: Uri): Boolean {
        val backup = backupOf(state.first(), reading.first())
        return context.writeTo(uri) { writeArchive(it, backup) }
    }

    suspend fun backUpToFolder() = withContext(Dispatchers.IO) {
        val tree = backupTree() ?: return@withContext
        val resolver = context.contentResolver
        val backups = context.documentsIn(tree)
        val name = automaticBackupName(LocalDate.now())
        if (name in backups) return@withContext
        val created = createDocument(resolver, rootOf(tree), "application/zip", name)
            ?: return@withContext
        if (!exportTo(created)) {
            deleteDocument(resolver, created)
            return@withContext
        }
        staleBackups(backups.keys + name).forEach {
            deleteDocument(resolver, backups.getValue(it))
        }
    }

    suspend fun syncFromFolder() = withContext(Dispatchers.IO) {
        val tree = backupTree() ?: return@withContext
        val own = syncFileName(context.deviceId())
        val peers = context.documentsIn(tree)
            .filterKeys { SYNC_FILE.matches(it) && it != own }
            .values
            .mapNotNull { uri -> context.readFrom(uri, ::readSyncFile) }
        if (peers.isEmpty()) return@withContext
        libraryStore.change { peers.fold(it, LibraryState::synced) }
        readingStore.change { peers.fold(it, ReadingState::synced) }
        redirect(state.first().linked::get)
        fetchSharedCovers(tree)
    }

    private suspend fun fetchSharedCovers(tree: Uri) {
        val documents = context.documentsIn(tree)
        val missing = uploadedCovers(state.first().covers).filterNot {
            bookFile(it).exists()
        }
        missing.forEach { name ->
            val source = documents["$SHARED_COVER_PREFIX$name"] ?: return@forEach
            val target = newBookFile(name)
            copy(source, target)
        }
    }

    private suspend fun shareCovers(tree: Uri) {
        val resolver = context.contentResolver
        val documents = context.documentsIn(tree)
        val wanted = uploadedCovers(state.first().covers)
        val stale = documents.filterKeys {
            it.startsWith(SHARED_COVER_PREFIX) &&
                it.removePrefix(SHARED_COVER_PREFIX) !in wanted
        }
        stale.values.forEach { runCatching { deleteDocument(resolver, it) } }
        val unshared = wanted.filter {
            "$SHARED_COVER_PREFIX$it" !in documents && bookFile(it).exists()
        }
        unshared.forEach { name ->
            val type = "application/octet-stream"
            val title = "$SHARED_COVER_PREFIX$name"
            val created = createDocument(resolver, rootOf(tree), type, title)
                ?: return@forEach
            context.writeTo(created) { output ->
                bookFile(name).inputStream().use { it.copyTo(output) }
            }
        }
    }

    suspend fun syncToFolder() = withContext(Dispatchers.IO) {
        val tree = backupTree() ?: return@withContext
        val resolver = context.contentResolver
        val name = syncFileName(context.deviceId())
        val file = context.documentsIn(tree)[name]
            ?: createDocument(resolver, rootOf(tree), "application/json", name)
            ?: return@withContext
        val text = json.encodeToString(backupOf(state.first(), reading.first()))
        runCatching {
            resolver.openOutputStream(file, "wt")?.use { it.write(text.toByteArray()) }
        }
        shareCovers(tree)
    }

    suspend fun syncWithKoreader(opened: Int?) = withContext(Dispatchers.IO) {
        val account = settings.first().koreader ?: return@withContext
        val works = setOfNotNull(opened) + reading.first().unsynced(account.since)
        works.forEach { syncWithKoreader(it, Koreader(account)) }
    }

    private suspend fun syncWithKoreader(work: Int, server: Koreader) {
        val state = reading.first()
        val progress = state.progress[work] ?: return
        val book = bookFile(progress.file)
        if (!book.exists()) return
        val document = koreaderDigest(book)
        val remote = server.pull(document)
        if (remote != null && state.follows(work, remote)) {
            return progress.movedTo(remote, book)?.let { follow(work, progress, it) }
                ?: Unit
        }
        if (!state.isUnsynced(work)) return
        val pointer = progress.koreaderPointer(book) ?: return
        server.push(document, pointer, progress.fraction ?: 0f)
        readingStore.change { it.copy(synced = it.synced + (work to progress)) }
    }

    private suspend fun follow(work: Int, from: Progress, to: Progress) {
        readingStore.change {
            if (it.progress[work]?.place != from.place) return@change it
            it.withProgress(work, to, 0).copy(synced = it.synced + (work to to))
        }
        if (from.place != to.place && progressOf(work) == to) _synced.value = work to to
    }

    fun consumeSynced() {
        _synced.value = null
    }

    private fun writeArchive(output: OutputStream, backup: Backup) =
        ZipOutputStream(output).use { archive ->
            archive.putNextEntry(ZipEntry(BACKUP_ENTRY))
            archive.write(json.encodeToString(backup).toByteArray())
            archive.closeEntry()
            val files = booksDir.listFiles().orEmpty().filterNot(File::isTemporary)
            files.forEach { file ->
                archive.putNextEntry(ZipEntry("$BOOKS_PREFIX${file.name}"))
                file.inputStream().use { it.copyTo(archive) }
                archive.closeEntry()
            }
        }

    suspend fun importFrom(uri: Uri): Boolean {
        val backup = context.readFrom(uri) { readArchive(it, booksDir) } ?: return false
        libraryStore.change { it.merge(backup) }
        readingStore.change { it.merge(backup) }
        return true
    }
}

private fun rootOf(tree: Uri) = buildDocumentUriUsingTree(tree, getTreeDocumentId(tree))

private fun Context.childrenOf(
    tree: Uri,
    parent: String,
): List<Triple<String, String, String>> {
    val children = buildChildDocumentsUriUsingTree(tree, parent)
    val columns = arrayOf(
        Document.COLUMN_DOCUMENT_ID,
        Document.COLUMN_DISPLAY_NAME,
        Document.COLUMN_MIME_TYPE,
    )
    return contentResolver.query(children, columns, null, null, null)?.use { cursor ->
        generateSequence { cursor.takeIf { it.moveToNext() } }
            .map { Triple(it.getString(0), it.getString(1), it.getString(2)) }
            .toList()
    }.orEmpty()
}

private fun Context.documentsIn(tree: Uri): Map<String, Uri> =
    childrenOf(tree, getTreeDocumentId(tree)).associate { (id, name) ->
        name to buildDocumentUriUsingTree(tree, id)
    }

data class FolderFile(val uri: String, val name: String, val folder: String) {
    val extension get() = name.substringAfterLast('.', "").lowercase()
}

private fun Context.filesIn(
    tree: Uri,
    parent: String = getTreeDocumentId(tree),
    folder: String = "",
): List<FolderFile> {
    val visible = childrenOf(tree, parent)
        .filterNot { (_, name) -> name.startsWith('.') }
    return visible.flatMap { (id, name, type) ->
        val isFolder = type == Document.MIME_TYPE_DIR
        if (isFolder) return@flatMap filesIn(tree, id, "$folder/$name")
        listOf(FolderFile(buildDocumentUriUsingTree(tree, id).toString(), name, folder))
    }
}

private fun audiobookKey(file: FolderFile) =
    if (file.folder.isEmpty() || file.extension == "m4b") file.uri else file.folder

internal fun folderImports(
    files: List<FolderFile>,
    known: Set<String>,
): List<List<FolderFile>> {
    val books = files.filter { it.uri !in known && it.extension in READABLE_EXTENSIONS }
    val audiobooks = files
        .filter { it.extension in AUDIO_EXTENSIONS }
        .groupBy(::audiobookKey)
        .values
        .filter { tracks -> tracks.any { it.uri !in known } }
    return books.map(::listOf) + audiobooks
}

private fun Context.deviceId() =
    Secure.getString(contentResolver, Secure.ANDROID_ID).orEmpty().ifEmpty { "device" }

private fun readSyncFile(input: InputStream) =
    json.decodeFromString<Backup>(input.readAtMost(MAX_ENTRY_BYTES).decodeToString())

private fun syncFileName(device: String) = "shelf-sync-$device.json"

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

private fun movedFile(name: String, alias: (Int) -> Int?): String {
    val (work, rest) = BOOK_FILE.matchEntire(name)?.destructured ?: return name
    val target = work.toIntOrNull()?.let(alias) ?: return name
    return "$target$rest"
}

internal fun moveBookFiles(directory: File, alias: (Int) -> Int?) =
    directory.listFiles().orEmpty().forEach { file ->
        val target = directory.resolve(movedFile(file.name, alias))
        if (target == file) return@forEach
        if (!target.exists()) file.renameTo(target)
        if (file.exists() && sameContent(file, target)) file.delete()
    }

private fun sameContent(first: File, second: File): Boolean {
    if (!first.exists() || first.length() != second.length()) return false
    return first.inputStream().buffered().use { left ->
        second.inputStream().buffered().use { right -> sameBytes(left, right) }
    }
}

private fun sameBytes(left: InputStream, right: InputStream): Boolean {
    while (true) {
        val byte = left.read()
        if (byte != right.read()) return false
        if (byte < 0) return true
    }
}

internal fun linkableMatches(
    matches: Map<Int, Book>,
    files: Map<Int, Progress>,
    same: (String, String) -> Boolean,
) = matches.filter { (work, book) ->
    val existing = files[book.work] ?: return@filter true
    val imported = files[work] ?: return@filter true
    same(imported.file, existing.file)
}

internal fun coverCheckKey(file: File) =
    "${file.name}:${file.length()}:${file.lastModified()}"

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

internal fun <T> Map<Int, List<T>>.changed(
    work: Int,
    change: (List<T>) -> List<T>,
): Map<Int, List<T>> {
    val marks = change(this[work].orEmpty())
    return if (marks.isEmpty()) this - work else this + (work to marks)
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

private fun Int.moved(alias: (Int) -> Int?) = alias(this) ?: this

internal fun LibraryState.redirect(
    now: Long = System.currentTimeMillis(),
    alias: (Int) -> Int?,
): LibraryState {
    val moved = entries.mapNotNull { entry ->
        alias(entry.work)?.let { entry.work to it }
    }
    val ownCovers = entries
        .filter { it.work < 0 && it.cover != 0 && alias(it.work) != null }
        .associate { it.work to ChosenCover(coverName(it.work, it.cover), now) }
    val allCovers = ownCovers + (covers - ownCovers.keys)
    return copy(
        entries = newestPerWork(entries.map { it.copy(work = it.work.moved(alias)) }),
        dismissed = dismissed.mapTo(HashSet()) { it.moved(alias) },
        removed = removed.mapKeys { it.key.moved(alias) } + moved.map { it.first to now },
        covers = allCovers.entries.associate { (work, chosen) ->
            work.moved(alias) to chosen.copy(image = movedFile(chosen.image, alias))
        },
        linked = linked + moved,
    )
}

internal fun ReadingState.redirect(alias: (Int) -> Int?) = copy(
    progress = progress.entries
        .groupBy({ it.key.moved(alias) }, { it.value })
        .mapValues { (_, same) ->
            val furthest = same.maxBy { it.fraction ?: 0f }
            furthest.copy(file = movedFile(furthest.file, alias))
        },
    bookmarks = bookmarks.moved(alias),
    highlights = highlights.moved(alias),
    audiobooks = audiobooks.mapKeys { it.key.moved(alias) },
    listening = listening.mapTo(HashSet()) { it.moved(alias) },
    edited = edited.mapKeys { it.key.moved(alias) },
    words = words.map { it.copy(work = it.work.moved(alias)) },
    synced = synced.mapKeys { it.key.moved(alias) },
)

internal suspend fun catalogueMatches(entries: List<Saved>, find: BookFinder) = entries
    .filter { it.work < 0 }
    .mapNotNull { entry ->
        val book = find(entry.title, entry.author)?.takeIf { !it.isLocal }
        book?.let { entry.work to it }
    }
    .toMap()

internal fun LibraryState.linked(matches: Map<Int, Book>, now: Long) = matches.values
    .fold(redirect(now) { matches[it]?.work }) { state, book ->
        val shelf = state.entries.firstOrNull { it.work == book.work }?.shelf
        if (shelf == null) state else state.withPlaced(book, shelf, now)
    }

private fun <T> Map<Int, List<T>>.moved(alias: (Int) -> Int?) = entries
    .groupBy({ it.key.moved(alias) }, { it.value })
    .mapValues { (_, marks) -> marks.flatten() }

private fun newestPerWork(entries: List<Saved>) =
    entries.groupBy { it.work }.map { (_, saved) -> saved.maxBy { it.updated } }
