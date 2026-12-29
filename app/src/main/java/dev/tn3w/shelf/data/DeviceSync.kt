// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.security.MessageDigest
import java.time.LocalDate
import kotlin.math.abs
import kotlin.random.Random

private const val MARK_ID_BYTES = 16
private const val MAX_BOOK_NUMBER = 1L + Int.MAX_VALUE
private const val MAX_NUMBER = Int.MAX_VALUE.toLong()
private const val MAX_RATING = 5
private const val HASH_DIGITS = 7
private const val HEX = 16
private const val DAY = "day:"
private const val BEFORE = "before"
private val BOOK_FLAGS = setOf("dismissed", "same")
private val REMOVED = mapOf("removed" to JsonPrimitive(true))

/**
 * Two libraries are combined, so what only one of them has removed stays. Sent as new,
 * because the removal can be younger than the book.
 */
private val KEPT = mapOf("removed" to JsonNull)
private val FLAGGED = mapOf("dismissed" to JsonPrimitive(true))
private val COVER_FIELDS = setOf("cover", "coverUrl")
private val FILE_FIELDS = setOf("file", "fileType")

// The last position and file of a book stay known when this device no longer has them.
private val LASTING_FIELDS = FILE_FIELDS + "position"
private val ENTRY_FIELDS = setOf(
    "title", "author", "language", "isbn", "shelf", "rating", "review", "notes", "added",
    "started", "finished", "page", "pages", "lentTo", "lentOn",
)
private val MARK_FIELDS = setOf(
    "book", "start", "end", "text", "note", "color", "chapter", "created", "excerpt",
)
private val WORD_FIELDS = setOf("word", "sentence", "definition", "step", "dueDay")
private val KNOWN_FIELDS = ENTRY_FIELDS + MARK_FIELDS + WORD_FIELDS + BOOK_FLAGS +
    COVER_FIELDS + "removed"

internal typealias Fields = Map<String, JsonElement>

@Serializable
internal data class SyncItem(val item: String, val fields: Fields, val time: Long? = null)

/** What was last exchanged. It belongs to this installation and never into a backup. */
@Serializable
internal data class SyncMemory(
    val device: String,
    val pairedOn: String,
    val isStarted: Boolean = false,
    val items: Map<String, Fields> = emptyMap(),
    /** The local place, file or cover each sent or received position or hash stands for. */
    val sources: Map<String, String> = emptyMap(),
    /** Items that cannot be shown yet, such as notes in a book whose file is missing. */
    val waiting: Set<String> = emptySet(),
)

internal data class SyncState(
    val library: LibraryState,
    val reading: ReadingState,
    val memory: SyncMemory,
)

internal interface BookContents {
    /** Changes whenever the file does, null without a file. */
    fun versionOf(name: String): String?

    fun hashOf(name: String): String

    fun textOf(name: String): BookText?
}

internal fun hashOf(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.forEachBlock { bytes, size -> digest.update(bytes, 0, size) }
    return digest.digest().toHexString()
}

internal class StoredContents(private val directory: File) : BookContents {
    private var opened: Pair<String, BookText?>? = null

    override fun versionOf(name: String) =
        directory.resolve(name).takeIf(File::exists)?.let(::coverCheckKey)

    override fun hashOf(name: String) = hashOf(directory.resolve(name))

    override fun textOf(name: String): BookText? {
        val version = versionOf(name) ?: return null
        opened?.let { (known, text) -> if (known == version) return text }
        val text = runCatching { bookTextOf(directory.resolve(name)) }.getOrNull()
        opened = version to text
        return text
    }
}

private fun isKnown(field: String) = field in KNOWN_FIELDS ||
    listOf("list:", "format:", "read:").any(field::startsWith)

private fun Fields.text(name: String) =
    (this[name] as? JsonPrimitive)?.contentOrNull.orEmpty()

private fun Fields.time(name: String) =
    (this[name] as? JsonPrimitive)?.longOrNull?.coerceAtLeast(0) ?: 0

private fun Fields.number(name: String) = time(name).coerceAtMost(MAX_NUMBER).toInt()

private fun Fields.isSet(name: String) =
    (this[name] as? JsonPrimitive)?.booleanOrNull == true

private fun Fields.position(name: String) = this[name]?.let {
    runCatching { json.decodeFromJsonElement<Position>(it) }.getOrNull()
}?.takeIf { it != Position() }

private fun Fields.named(prefix: String) =
    filterKeys { it.startsWith(prefix) }.mapKeys { it.key.removePrefix(prefix) }

private fun fieldsOf(vararg fields: Pair<String, Any?>): Fields = buildMap {
    for ((name, value) in fields) {
        when (value) {
            is String -> if (value.isNotEmpty()) put(name, JsonPrimitive(value))
            is Number -> if (value.toLong() > 0) put(name, JsonPrimitive(value))
            is Position -> put(name, json.encodeToJsonElement(value))
        }
    }
}

internal fun bookItem(work: Int) =
    if (work > 0) "work:$work" else "book:${abs(work.toLong())}"

internal fun workOf(item: String): Int? {
    val number = item.substringAfter(':').toLongOrNull() ?: return null
    return when (item.substringBefore(':')) {
        "work" -> number.takeIf { it in 1..Int.MAX_VALUE }?.toInt()
        "book" -> number.takeIf { it in 1..MAX_BOOK_NUMBER }?.let { (-it).toInt() }
        else -> null
    }
}

internal fun markId(book: String, vararg place: Any) =
    MessageDigest.getInstance("SHA-256")
        .digest((listOf(book) + place).joinToString("\n").toByteArray())
        .copyOf(MARK_ID_BYTES)
        .toHexString()

private fun randomId() = Random.nextBytes(MARK_ID_BYTES).toHexString()

private fun Saved.fields(): Fields = fieldsOf(
    "title" to title,
    "author" to author,
    "language" to language,
    "isbn" to isbn,
    "shelf" to shelf.name,
    "rating" to rating,
    "review" to review,
    "notes" to notes,
    "added" to added,
    "started" to started,
    "finished" to if (shelf == Shelf.Read) finishedAt else finished,
    "page" to page,
    "pages" to pages,
    "lentTo" to lentTo,
    "lentOn" to lentOn,
) + lists.associate { "list:${it.lowercase()}" to JsonPrimitive(it) } +
    formats.associate { "format:${it.name}" to JsonPrimitive(true) } +
    pastReads.filter { it.finished > 0 }
        .associate { "read:${it.finished}" to JsonPrimitive(maxOf(0L, it.started)) }

/** Computers can add a book without a shelf. */
private fun Fields.shelf() = if ("title" in this && "shelf" !in this) {
    Shelf.Want
} else {
    Shelf.entries.firstOrNull { it.name == text("shelf") }
}

private fun Fields.saved(previous: Saved, shelf: Shelf) = previous.copy(
    shelf = shelf,
    title = text("title"),
    author = text("author"),
    language = text("language"),
    isbn = text("isbn"),
    rating = number("rating").coerceAtMost(MAX_RATING),
    review = text("review"),
    notes = text("notes"),
    added = time("added"),
    started = time("started"),
    finished = time("finished").takeIf { it > 0 }
        ?: if (shelf == Shelf.Read) UNKNOWN_DATE else 0,
    page = number("page"),
    pages = number("pages"),
    lentTo = text("lentTo"),
    lentOn = time("lentOn"),
    lists = named("list:").keys.map { text("list:$it") }.fold(emptyList(), ::withList),
    formats = BookFormat.entries.filter { isSet("format:${it.name}") },
    pastReads = named("read:").keys.mapNotNull(String::toLongOrNull).sorted()
        .map { PastRead(time("read:$it"), it) },
)

private fun SavedWord.fields() = fieldsOf(
    "word" to word,
    "sentence" to sentence,
    "definition" to definition,
    "book" to if (work == 0) "" else bookItem(work),
    "title" to title,
    "added" to added,
    "step" to step,
    "dueDay" to dueDay,
)

private val Progress.source get() = "$file $place"

private val Highlight.source get() = "$section $start $end"

/** Bookmarks in PDFs and comics have only a page, so without it all would be the same. */
private val Bookmark.place
    get() = if (section == 0 &&
        offset == 0
    ) {
        arrayOf(page, 0)
    } else {
        arrayOf(section, offset)
    }

private val Bookmark.source get() = place.joinToString(" ")

/** The part of the library other devices know, as items with fields. */
private class Projection(
    private val state: SyncState,
    private val contents: BookContents,
) {
    private val library = state.library
    private val reading = state.reading
    private val memory = state.memory
    private val counted = memory.items.entries.filter { it.key.startsWith(DAY) }
        .groupingBy { it.key.split(':')[1] }
        .fold(0) { pages, (_, fields) -> pages + fields.number("pages") }
    val items = mutableMapOf<String, Fields>()
    val sources = mutableMapOf<String, String>()
    val times = mutableMapOf<String, Long>()

    init {
        val entries = library.entries.associateBy { it.work }
        val works = entries.keys + library.dismissed + library.linked.keys +
            reading.bookmarks.keys + reading.highlights.keys
        for (work in works) {
            addBook(work, entries[work])
            reading.bookmarks[work]?.forEach { addBookmark(work, it) }
            reading.highlights[work]?.forEach { addHighlight(work, it) }
        }
        reading.words.filterNot { it.removed }.forEach { word ->
            items["word:${word.key}"] = word.fields()
            times["word:${word.key}"] = word.updated
        }
        items += memory.items.filterKeys { it.startsWith(DAY) }
        reading.activity.forEach(::addDay)
    }

    private fun textOf(work: Int) = reading.progress[work]?.takeUnless { it.isPaged }
        ?.let { contents.textOf(it.file) }

    /** Keeps what was exchanged while its [source] is unchanged: converting is slow. */
    private fun converted(
        item: String,
        field: String,
        source: String,
        convert: () -> Any?,
    ): Fields {
        val key = "$item $field"
        val known = memory.items[item]?.get(field)
        val value = if (known != null && memory.sources[key] == source) {
            mapOf(field to known)
        } else {
            fieldsOf(field to convert())
        }
        if (value.isNotEmpty()) sources[key] = source
        return value
    }

    private fun addBook(work: Int, entry: Saved?) {
        val item = bookItem(work)
        val linked = library.linked[work]?.let(::bookItem).orEmpty()
        val dismissed = if (work in library.dismissed) FLAGGED else emptyMap()
        val flags = fieldsOf("same" to linked) + dismissed
        val fields = if (entry == null) flags else flags + entryFields(item, entry)
        if (fields.isEmpty()) return
        items[item] = fields
        BOOK_FLAGS.forEach { times["$item $it"] = 0 }
        COVER_FIELDS.forEach { times["$item $it"] = library.covers[work]?.time ?: 0 }
        times["$item position"] = reading.edited[work] ?: 0
        times[item] = entry?.updated ?: 0
    }

    private fun entryFields(item: String, entry: Saved): Fields {
        val progress = reading.progress[entry.work]
        return entry.fields() + coverFields(item, entry) +
            progress?.let { positionField(item, it, entry.work) }.orEmpty() +
            progress?.let { fileField(item, it.file) }.orEmpty()
    }

    private fun coverFields(item: String, entry: Saved): Fields {
        val chosen = library.covers[entry.work]?.image.orEmpty()
        val own = coverName(entry.work, entry.cover)
            .takeIf { entry.work < 0 && entry.cover != 0 }
        val image = chosen.ifEmpty { own } ?: return emptyMap()
        if (isCoverAddress(image)) return fieldsOf("coverUrl" to image)
        if (!BOOK_FILE.matches(image)) return emptyMap()
        return converted(item, "cover", image) {
            contents.versionOf(image)?.let { contents.hashOf(image) }
        }
    }

    private fun fileField(item: String, name: String): Fields {
        val version = contents.versionOf(name) ?: return emptyMap()
        return converted(item, "file", version) { contents.hashOf(name) } +
            converted(item, "fileType", version) { File(name).extension.lowercase() }
    }

    private fun positionField(item: String, progress: Progress, work: Int): Fields {
        // A book only opened must not overwrite how far it was read elsewhere.
        if (progress.listened || progress.place == 0 to 0) return emptyMap()
        return converted(item, "position", progress.source) {
            if (progress.isPaged) return@converted progress.pagePosition(progress.page)
            textOf(work)?.positionOf(progress.section, progress.offset)
        }
    }

    private fun addBookmark(work: Int, mark: Bookmark) {
        val paged = reading.progress[work]?.takeIf { it.isPaged }
        val item = "bookmark:${mark.id}"
        val position = converted(item, "position", mark.source) {
            if (paged != null) return@converted paged.pagePosition(mark.page)
            textOf(work)?.positionOf(mark.section, mark.offset)
        }
        if (position.isEmpty()) return
        items[item] = position +
            fieldsOf("book" to bookItem(work), "excerpt" to mark.excerpt)
        times[item] = reading.edited[work] ?: 0
    }

    private fun addHighlight(work: Int, mark: Highlight) {
        val item = "highlight:${mark.id}"
        val start = converted(item, "start", mark.source) {
            textOf(work)?.positionOf(mark.section, mark.start)
        }
        val end = converted(item, "end", mark.source) {
            textOf(work)?.endPositionOf(mark.section, mark.end)
        }
        if (start.isEmpty() || end.isEmpty()) return
        items[item] = start + end + fieldsOf(
            "book" to bookItem(work),
            "text" to mark.text,
            "note" to mark.note,
            "color" to mark.color.name,
            "chapter" to mark.chapter,
            "created" to mark.created,
        )
        times[item] = mark.created.takeIf { it > 0 } ?: reading.edited[work] ?: 0
    }

    private fun addDay(day: String, pages: Int) {
        val unknown = pages - (counted[day] ?: 0)
        if (unknown <= 0) return
        val isOld = !memory.isStarted || day < memory.pairedOn
        val item = "$DAY$day:${if (isOld) BEFORE else memory.device}"
        val known = memory.items[item].orEmpty().number("pages")
        items[item] = fieldsOf("pages" to known + unknown)
    }
}

private fun Progress.pagePosition(page: Int) = Position(page = page, pages = pages)

private fun SyncState.withMarkIds(newId: () -> String): SyncState {
    fun idOf(
        kind: String,
        work: Int,
        source: String,
        text: String,
        place: Array<out Any>,
    ) = memory.sources.entries.firstNotNullOfOrNull { (key, known) ->
        val item = key.substringBefore(' ')
        val fields = memory.items[item].orEmpty()
        val isSame = known == source && item.startsWith("$kind:") &&
            fields.text("book") == bookItem(work) && fields.text("text") == text
        item.substringAfter(':').takeIf { isSame }
    } ?: if (memory.isStarted) newId() else markId(bookItem(work), *place)

    val bookmarks = reading.bookmarks.mapValues { (work, marks) ->
        marks.map {
            val id = it.id.ifEmpty { idOf("bookmark", work, it.source, "", it.place) }
            it.copy(id = id)
        }.distinctBy { it.id }
    }
    val highlights = reading.highlights.mapValues { (work, marks) ->
        marks.map {
            val place = arrayOf<Any>(it.section, it.start, it.end, it.text)
            val id = it.id.ifEmpty { idOf("highlight", work, it.source, it.text, place) }
            it.copy(id = id)
        }.distinctBy { it.id }
    }
    return copy(reading = reading.copy(bookmarks = bookmarks, highlights = highlights))
}

private fun currentFields(known: Fields, local: Fields, isWaiting: Boolean): Fields {
    if (isWaiting) return known - BOOK_FLAGS + local
    val isHere = local.keys.any { it !in BOOK_FLAGS }
    if (isHere) return known.filterKeys { !isKnown(it) } + local
    val kept = known - BOOK_FLAGS
    val isGone = kept.isNotEmpty() && "same" !in local
    return kept + local + if (isGone) REMOVED else emptyMap()
}

private fun isKept(item: String, fields: Fields) =
    !item.startsWith(DAY) && fields.keys.any { it !in BOOK_FLAGS }

private fun changedFields(known: Fields, current: Fields): Fields {
    val changed = (known.keys + current.keys).filter { known[it] != current[it] }
    val together = listOf(COVER_FIELDS, FILE_FIELDS).filter { changed.any(it::contains) }
    return (changed + together.flatten()).associateWith { current[it] ?: JsonNull }
}

/** Returns what to tell other devices and the state after applying what they [received]. */
internal fun SyncState.exchanged(
    received: List<SyncItem>,
    contents: BookContents,
    now: Long = System.currentTimeMillis(),
    newId: () -> String = ::randomId,
): Pair<SyncState, List<SyncItem>> {
    val identified = withMarkIds(newId)
    val local = Projection(identified, contents)
    val items = (memory.items.keys + local.items.keys).associateWith {
        val known = memory.items[it].orEmpty()
        currentFields(known, local.items[it].orEmpty(), it in memory.waiting)
    }
    val changes = items.flatMap { (item, fields) ->
        val changed = changedFields(memory.items[item].orEmpty(), fields)
        if (memory.isStarted) return@flatMap listOf(SyncItem(item, changed))
        changed.entries
            .groupBy({ local.times["$item ${it.key}"] ?: local.times[item] ?: 0 }) {
                it.toPair()
            }
            .map { (time, group) -> SyncItem(item, group.toMap(), minOf(time, now)) } +
            listOf(SyncItem(item, KEPT)).filter { isKept(item, fields) }
    }.filter { it.fields.isNotEmpty() }

    val sources = (memory.sources + local.sources).filterKeys {
        items[it.substringBefore(' ')]?.isSet("removed") == false
    }
    val sent = identified.copy(
        memory = memory.copy(isStarted = true, items = items, sources = sources),
    )
    return Receiver(sent, contents, now).apply(received, changes) to changes
}

/** The names of book files and chosen covers by the hash other devices know them by. */
internal fun SyncState.sharedFiles() = buildMap {
    for (entry in library.entries) {
        val item = bookItem(entry.work)
        val fields = memory.items[item].orEmpty()
        reading.progress[entry.work]?.let { put(fields.text("file"), it.file) }
        memory.sources["$item cover"]?.let { put(fields.text("cover"), it) }
    }
} - ""

internal data class MissingFile(val work: Int, val hash: String, val type: String)

/** Books whose file was [never here][seen]. One that was deleted here stays deleted. */
internal fun SyncState.missingFiles(seen: Set<String>, isHere: (String) -> Boolean) =
    library.entries.mapNotNull { entry ->
        val fields = memory.items[bookItem(entry.work)].orEmpty()
        val file = MissingFile(entry.work, fields.text("file"), fields.text("fileType"))
        val isWanted = SHA256.matches(file.hash) && file.type in READABLE_EXTENSIONS &&
            file.hash !in seen
        val hasOther = reading.progress[entry.work]?.let { isHere(it.file) } == true
        file.takeIf { isWanted && !hasOther }
    }

/** Remembers a file under the hash it came with, as opening a PDF can change it. */
internal fun SyncMemory.received(file: MissingFile, version: String): SyncMemory {
    val item = bookItem(file.work)
    return copy(
        sources =
        sources + listOf("file", "fileType").map { "$item $it" to version },
    )
}

private class Receiver(
    private var state: SyncState,
    private val contents: BookContents,
    private val now: Long,
) {
    private val before = state.memory

    /** Changes made here since the last exchange are newer than what was [received]. */
    fun apply(received: List<SyncItem>, changes: List<SyncItem>): SyncState {
        val own = changes.groupBy({ it.item }, { it.fields.keys })
            .mapValues { it.value.flatten().toSet() }
        val waiting = before.waiting.map { SyncItem(it.substringBefore(' '), emptyMap()) }
        val incoming = (waiting + received).map {
            if (it.item.startsWith(DAY)) return@map it
            it.copy(fields = it.fields - own[it.item].orEmpty())
        }
        if (incoming.isEmpty()) return state
        incoming.sortedBy { "same" !in it.fields }.forEach(::applyItem)
        settle(incoming)
        return state
    }

    private fun applyItem(change: SyncItem) {
        val item = change.item
        if (item.startsWith(DAY)) return applyDay(item, change.fields)
        val apply = when (item.substringBefore(':')) {
            "work", "book" -> if (workOf(item) == null) return else ::applyBook
            "bookmark" -> ::applyBookmark
            "highlight" -> ::applyHighlight
            "word" -> ::applyWord
            else -> return
        }
        val raw = (state.memory.items[item].orEmpty() + change.fields)
            .filterValues { it !is JsonNull }
        remember { copy(items = items + (item to raw)) }
        val isNew =
            item in before.waiting || before.items[item]?.isSet("removed") != false
        apply(item, raw, if (isNew) raw.keys else change.fields.keys)
    }

    private fun remember(change: SyncMemory.() -> SyncMemory) {
        state = state.copy(memory = state.memory.change())
    }

    private fun changeLibrary(change: LibraryState.() -> LibraryState) {
        state = state.copy(library = state.library.change())
    }

    private fun changeReading(work: Int, change: ReadingState.() -> ReadingState) {
        val changed = state.reading.change()
        state =
            state.copy(reading = changed.copy(edited = changed.edited + (work to now)))
    }

    private fun wait(key: String) = remember { copy(waiting = waiting + key) }

    private fun arrive(key: String, source: String? = null, vararg fields: String) {
        val added = if (source ==
            null
        ) {
            emptyMap()
        } else {
            fields.associate { "$key $it" to source }
        }
        remember { copy(waiting = waiting - key, sources = sources + added) }
    }

    private fun workIn(raw: Fields) =
        workOf(raw.text("book"))?.let { state.library.linked[it] ?: it }

    private fun textOf(work: Int) = state.reading.progress[work]
        ?.takeUnless { it.isPaged }?.let { contents.textOf(it.file) }

    private fun applyBook(item: String, raw: Fields, touched: Set<String>) {
        val work = workOf(item) ?: return
        if ("dismissed" in touched) {
            changeLibrary {
                val isDismissed = raw.isSet("dismissed")
                copy(dismissed = if (isDismissed) dismissed + work else dismissed - work)
            }
        }
        if ("same" in raw) return merge(work, workOf(raw.text("same")))
        if (raw.isSet("removed")) return remove(item, work)
        val shelf = raw.shelf() ?: return wait(item)
        arrive(item)
        val previous = state.library.entries.firstOrNull { it.work == work }
        val fields = if (previous == null) raw.keys else touched
        val isEntry = { field: String ->
            isKnown(field) &&
                field !in COVER_FIELDS + BOOK_FLAGS
        }
        if (fields.any(isEntry)) save(work, raw, shelf, previous)
        if (fields.any(COVER_FIELDS::contains)) applyCover(item, work, raw)
        val isWaiting = "$item position" in state.memory.waiting
        if ("position" in fields || isWaiting) applyPosition(item, work, raw)
    }

    private fun merge(work: Int, target: Int?) {
        val linked = state.library.linked
        if (target == null || target == work || target == linked[work]) return
        if (linked[target] == work) return
        val alias = { from: Int -> target.takeIf { from == work } }
        val library = state.library.redirect(now, alias)
        state = state.copy(
            library = library.copy(linked = library.linked + (work to target)),
            reading = state.reading.redirect(alias),
        )
    }

    private fun remove(item: String, work: Int) {
        arrive(item)
        arrive("$item position")
        if (state.library.entries.none { it.work == work }) return
        changeLibrary {
            copy(
                entries = entries.filter { it.work != work },
                removed = removed + (work to now),
            )
        }
    }

    private fun save(work: Int, raw: Fields, shelf: Shelf, previous: Saved?) =
        changeLibrary {
            val saved = raw.saved(previous ?: Saved(work, shelf, 0), shelf)
            val dates = maxOf(saved.added, saved.started, saved.finished)
            // Folder sync drops entries that are older than their removal.
            val first = maxOf(dates, (removed[work] ?: 0) + 1)
            val updated = if (previous == null) first else now
            copy(
                entries =
                entries.filter { it.work != work } + saved.copy(updated = updated),
            )
        }

    private fun applyCover(item: String, work: Int, raw: Fields) {
        val hash = raw.text("cover").takeIf(SHA256::matches)
        val number = hash?.take(HASH_DIGITS)?.toInt(HEX)?.plus(1)
        val address = raw.text("coverUrl").takeIf(::isCoverAddress).orEmpty()
        val image = number?.let { coverName(work, it) } ?: address
        if (image == state.library.covers[work]?.image.orEmpty()) return
        changeLibrary { copy(covers = covers + (work to ChosenCover(image, now))) }
        if (hash != null) remember { copy(sources = sources + ("$item cover" to image)) }
    }

    private fun applyPosition(item: String, work: Int, raw: Fields) {
        val key = "$item position"
        val position = raw.position("position") ?: return arrive(key)
        val progress = state.reading.progress[work] ?: return wait(key)
        val moved = progress.movedTo(position, textOf(work)) ?: return wait(key)
        remember {
            copy(waiting = waiting - key, sources = sources + (key to moved.source))
        }
        if (moved == progress) return
        changeReading(work) { copy(progress = this.progress + (work to moved)) }
    }

    private fun applyBookmark(item: String, raw: Fields, touched: Set<String>) {
        val id = item.substringAfter(':')
        val marks = state.reading.bookmarks
        val current = marks.entries.firstNotNullOfOrNull { (work, list) ->
            list.firstOrNull { it.id == id }?.let { work to it }
        }
        if (raw.isSet("removed")) {
            arrive(item)
            val work = current?.first ?: return
            return changeReading(work) {
                copy(bookmarks = marks.without(id, Bookmark::id))
            }
        }
        val work = workIn(raw) ?: return wait(item)
        val excerpt = raw.text("excerpt")
        val isMoved = current?.first != work || "position" in touched
        val mark = if (isMoved) bookmarkOf(work, raw) else current.second
        if (mark == null) return wait(item)
        val placed = mark.copy(excerpt = excerpt, id = id)
        arrive(item, placed.source, "position")
        changeReading(work) { copy(bookmarks = marks.with(work, placed, Bookmark::id)) }
    }

    private fun bookmarkOf(work: Int, raw: Fields): Bookmark? {
        val position = raw.position("position") ?: return null
        val moved = state.reading.progress[work]?.movedTo(position, textOf(work))
        return moved?.let { Bookmark(it.section, it.offset, it.page) }
    }

    private fun applyHighlight(item: String, raw: Fields, touched: Set<String>) {
        val id = item.substringAfter(':')
        val marks = state.reading.highlights
        val current = marks.entries.firstNotNullOfOrNull { (work, list) ->
            list.firstOrNull { it.id == id }?.let { work to it }
        }
        if (raw.isSet("removed")) {
            arrive(item)
            val work = current?.first ?: return
            return changeReading(work) {
                copy(highlights = marks.without(id, Highlight::id))
            }
        }
        val work = workIn(raw) ?: return wait(item)
        val isMoved = current?.first != work || "start" in touched || "end" in touched
        val mark = if (isMoved) highlightOf(work, raw) else current.second
        if (mark == null) return wait(item)
        val color = HighlightColor.entries.firstOrNull { it.name == raw.text("color") }
        val placed = mark.copy(
            text = raw.text("text"),
            note = raw.text("note"),
            color = color ?: HighlightColor.Yellow,
            chapter = raw.text("chapter"),
            created = raw.time("created").takeIf { it > 0 } ?: now,
            id = id,
        )
        arrive(item, placed.source, "start", "end")
        changeReading(work) { copy(highlights = marks.with(work, placed, Highlight::id)) }
    }

    private fun highlightOf(work: Int, raw: Fields): Highlight? {
        val start = raw.position("start") ?: return null
        val end = raw.position("end") ?: return null
        val (section, range) = textOf(work)?.rangeOf(start, end) ?: return null
        return Highlight(section, range.first, range.last + 1, "")
    }

    private fun applyWord(item: String, raw: Fields, touched: Set<String>) {
        if (touched.isEmpty()) return
        val (language, key) = item.split(':', limit = 3).drop(1).takeIf { it.size == 2 }
            ?: return
        val word = SavedWord(
            word = raw.text("word").ifEmpty { key },
            language = language,
            sentence = raw.text("sentence"),
            definition = raw.text("definition"),
            work = workIn(raw) ?: 0,
            title = raw.text("title"),
            added = raw.time("added"),
            updated = now,
            step = raw.number("step"),
            dueDay = raw.time("dueDay"),
        )
        if ("word:${word.key}" != item) return wait(item)
        val isRemoved = raw.isSet("removed")
        val kept = if (isRemoved) word.forgotten().copy(updated = now) else word
        val reading = state.reading
        state = state.copy(reading = reading.copy(words = reading.words.with(kept)))
    }

    private fun applyDay(item: String, fields: Fields) {
        val (day, device) = item.removePrefix(DAY).split(':', limit = 2)
            .takeIf { it.size == 2 } ?: return
        val isDay = runCatching { LocalDate.parse(day) }.getOrNull()?.toString() == day
        if (!isDay || device == state.memory.device) return
        val known = state.memory.items[item].orEmpty().number("pages")
        val pages = fields.number("pages")
        val counted = if (device == BEFORE) maxOf(known, pages) else pages
        remember { copy(items = items + (item to fieldsOf("pages" to counted))) }
        val activity = state.reading.activity
        val total = (activity[day] ?: 0) - known + counted
        val reading = state.reading.copy(activity = activity + (day to total))
        state = state.copy(reading = reading)
    }

    /** Remembers received values as they are stored here, so they never look changed. */
    private fun settle(incoming: List<SyncItem>) {
        val local = Projection(state, contents).items
        val settled = incoming.filterNot {
            it.item.startsWith(DAY)
        }.mapNotNull { change ->
            val item = change.item
            val raw = state.memory.items[item] ?: return@mapNotNull null
            val fields = local[item].orEmpty()
            if (fields.keys.all(BOOK_FLAGS::contains)) return@mapNotNull null
            val isNew = item in before.waiting ||
                before.items[item]?.isSet("removed") != false
            val touched = { field: String -> isNew || field in change.fields }
            val kept = raw.filterKeys { !touched(it) || !isKnown(it) }
            item to kept + fields.filterKeys { touched(it) && it !in LASTING_FIELDS }
        }
        remember { copy(items = items + settled) }
    }
}

private fun Progress.movedTo(position: Position, text: BookText?): Progress? {
    if (isPaged) {
        // A file that just arrived was never opened, so its pages are not counted yet.
        val count = if (pages > 0) pages else position.pages ?: return null
        val target = position.page?.coerceIn(0, maxOf(0, count - 1)) ?: return null
        if (target == page) return this
        return copy(page = target, pages = count, read = null).onPage()
    }
    val (section, offset) = text?.placeOf(position) ?: return null
    if (section == this.section && offset == this.offset) return this
    val share = position.part?.toFloat() ?: 0f
    return copy(
        section = section,
        offset = offset,
        page = (share * pages).toInt().coerceIn(0, maxOf(0, pages - 1)),
        listened = false,
        spoken = 0,
        read = share,
    )
}

private fun <T> Map<Int, List<T>>.without(id: String, idOf: (T) -> String) =
    mapValues { (_, marks) ->
        marks.filter { idOf(it) != id }
    }.filterValues { it.isNotEmpty() }

private fun <T> Map<Int, List<T>>.with(work: Int, mark: T, idOf: (T) -> String) =
    without(idOf(mark), idOf).let { it + (work to it[work].orEmpty() + mark) }
