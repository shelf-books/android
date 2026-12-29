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
    val pages: Int = 0,
)

val Saved.isLent
    get() = lentTo.isNotEmpty()

fun Saved.lent(to: String, now: Long) = copy(lentTo = to.trim(), lentOn = now)

fun Saved.returned() = copy(lentTo = "", lentOn = 0)

fun Saved.toggledFormat(toggled: BookFormat) =
    copy(formats = if (toggled in formats) formats - toggled else formats + toggled)

@Serializable
data class PastRead(val started: Long = 0, val finished: Long)

val Saved.isPaper
    get() = BookFormat.Paper in formats

val Saved.paperFraction: Float?
    get() {
        if (!isPaper || page == 0 || pages == 0) return null
        return minOf(1f, page.toFloat() / pages)
    }

fun Saved.fraction(file: Progress?) =
    listOfNotNull(file?.fraction, paperFraction).maxOrNull()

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

val Saved.isRead
    get() = shelf == Shelf.Read || pastReads.isNotEmpty()

// Books saved before finish dates existed have 0 and count from their last change.
const val UNKNOWN_DATE = -1L

val Saved.finishedAt
    get() = if (finished == 0L) updated else finished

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

internal fun LibraryState.withPlaced(
    book: Book,
    shelf: Shelf?,
    now: Long,
    finished: Long = now,
): LibraryState {
    val previous = entries.firstOrNull { it.work == book.work }
    val others = entries.filter { it.work != book.work }
    if (shelf != null) {
        return copy(entries = others + placed(book, shelf, previous, now, finished))
    }
    if (previous == null) return this
    return copy(entries = others, removed = removed + (book.work to now))
}

internal fun LibraryState.withPaper(book: Book, shelf: Shelf, now: Long): LibraryState {
    val isSaved = entries.any { it.work == book.work }
    val placed = if (isSaved) this else withPlaced(book, shelf, now, UNKNOWN_DATE)
    val entries = placed.entries.edited(book.work, now) {
        it.copy(formats = (it.formats + BookFormat.Paper).distinct())
    }
    return placed.copy(entries = entries)
}

private fun Saved.lacksCover() = work > 0 && cover == 0 && libraryCover == null

internal fun LibraryState.withoutCover() =
    entries.filter(Saved::lacksCover).map { it.work }.toSet()

internal fun LibraryState.withCovers(books: List<Book>): LibraryState {
    val found = books.associateBy { it.work }
    return copy(
        entries = entries.map {
            val book = found[it.work]
            if (book == null || !it.lacksCover()) return@map it
            it.copy(cover = book.cover, libraryCover = book.libraryCover)
        },
    )
}

internal fun shelfOnRead(shelf: Shelf) = if (shelf == Shelf.Want) Shelf.Reading else shelf

internal fun placed(
    book: Book,
    shelf: Shelf,
    previous: Saved?,
    now: Long,
    finishedNow: Long = now,
): Saved {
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
        else -> finishedNow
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

fun Book.toSaved(shelf: Shelf) = System.currentTimeMillis().let {
    Saved(work, shelf, it, title, author, cover, added = it, libraryCover = libraryCover)
}

fun Saved.toBook() = bookOf(work, title, author, cover, libraryCover)

internal fun bookOf(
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

internal fun newestPerWork(entries: List<Saved>) =
    entries.groupBy { it.work }.map { (_, saved) -> saved.maxBy { it.updated } }
