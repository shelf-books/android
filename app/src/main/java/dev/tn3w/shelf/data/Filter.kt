// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import androidx.annotation.StringRes
import dev.tn3w.shelf.R
import java.io.Serializable

private const val FACET_LIMIT = 5

enum class LibrarySort(@StringRes val label: Int) {
    Added(R.string.sort_added),
    Read(R.string.sort_read),
    Title(R.string.title),
    Author(R.string.author),
    Rating(R.string.sort_rating),
    Finished(R.string.sort_finished),
}

enum class ResultSort(@StringRes val label: Int) {
    Relevance(R.string.relevance),
    Popular(R.string.popular),
    Newest(R.string.newest),
    Oldest(R.string.oldest),
}

enum class TagSort(@StringRes val label: Int) {
    Popular(R.string.popular),
    Rated(R.string.top_rated),
}

val ERAS = listOf(1..1899, 1900..1999, 2000..2019, 2020..9999)

data class SearchFilter(
    val tag: Int? = null,
    val era: IntRange? = null,
    val sort: ResultSort = ResultSort.Relevance,
) {
    val narrows
        get() = tag != null || era != null
}

data class Keywords(
    val included: List<Int> = emptyList(),
    val excluded: List<Int> = emptyList(),
) : Serializable {
    val isEmpty
        get() = included.isEmpty() && excluded.isEmpty()

    fun include(tag: Int) = Keywords(included - tag + tag, excluded - tag)

    fun exclude(tag: Int) = Keywords(included - tag, excluded - tag + tag)

    fun remove(tag: Int) = Keywords(included - tag, excluded - tag)

    fun flip(tag: Int) = if (tag in excluded) include(tag) else exclude(tag)

    fun matches(book: Book) =
        included.all { it in book.tags } && excluded.none { it in book.tags }

    fun wish(tags: List<Tag>) =
        Wish(included.mapNotNull(tags::getOrNull), excluded.mapNotNull(tags::getOrNull))
}

fun List<Book>.filtered(filter: SearchFilter) = filter { book ->
    (filter.tag == null || filter.tag in book.tags) &&
        (filter.era == null || book.year in filter.era)
}.sorted(filter.sort)

private fun sortableTitle(title: String) =
    withoutArticle(tokenize(title).joinToString(" "))

fun surname(author: String) = tokenize(author).lastOrNull().orEmpty()

fun matchesWords(text: String, query: String): Boolean {
    val words = tokenize(text)
    return tokenize(query).all { token -> words.any { it.startsWith(token) } }
}

fun List<Saved>.filtered(
    query: String,
    shelf: Shelf? = null,
    tag: Int? = null,
    readable: Set<Int>? = null,
    language: String? = null,
    lent: Boolean = false,
    format: BookFormat? = null,
    files: Map<BookFormat, Set<Int>> = emptyMap(),
    languageOf: (Saved) -> String = Saved::language,
    tagsOf: (Int) -> List<Int> = { emptyList() },
) = filter { saved ->
    (shelf == null || saved.shelf == shelf) &&
        (language == null || languageOf(saved) == language) &&
        (readable == null || saved.work in readable) &&
        (!lent || saved.isLent) &&
        (format == null || saved.isHeldAs(format, files)) &&
        (tag == null || tag in tagsOf(saved.work)) &&
        matchesWords(saved.searchText, query)
}

fun Saved.isHeldAs(format: BookFormat, files: Map<BookFormat, Set<Int>>) =
    format in formats || work in files[format].orEmpty()

private val Saved.searchText
    get() = listOf(title, author, review, notes, lentTo).plus(lists).joinToString(" ")

internal val Saved.since
    get() = added.takeIf { it > 0 } ?: updated

fun List<Saved>.sorted(sort: LibrarySort, lastRead: (Int) -> Long = { 0 }): List<Saved> {
    val byTitle = compareBy<Saved> { sortableTitle(it.title) }
    val comparator: Comparator<Saved> = when (sort) {
        LibrarySort.Added -> compareByDescending { it.since }

        LibrarySort.Read -> compareByDescending<Saved> { lastRead(it.work) }
            .thenByDescending { it.since }

        LibrarySort.Title -> byTitle

        LibrarySort.Author -> compareBy<Saved> { surname(it.author) }.then(byTitle)

        LibrarySort.Rating -> compareByDescending<Saved> { it.rating }.then(byTitle)

        LibrarySort.Finished -> compareByDescending<Saved> { it.shelf == Shelf.Read }
            .thenByDescending { it.finishedAt }
    }
    return sortedWith(comparator)
}

fun List<Book>.sorted(sort: ResultSort) = when (sort) {
    ResultSort.Relevance -> this
    ResultSort.Popular -> sortedByDescending { it.popularity?.score ?: 0.0 }
    ResultSort.Newest -> sortedByDescending { it.year }
    ResultSort.Oldest -> sortedBy { it.year.takeIf { year -> year > 0 } ?: Int.MAX_VALUE }
}

fun facets(tagLists: List<List<Int>>) = tagLists
    .flatten()
    .groupingBy { it }
    .eachCount()
    .filterValues { it >= 2 }
    .entries
    .sortedByDescending { it.value }
    .take(FACET_LIMIT)
    .map { it.key }

fun readableWorks(progress: Map<Int, Progress>, audiobooks: Map<Int, Audiobook>) =
    filesByFormat(progress, audiobooks).values.flatten().toSet()

fun filesByFormat(progress: Map<Int, Progress>, audiobooks: Map<Int, Audiobook>) = mapOf(
    BookFormat.Ebook to progress.filterValues { it.file.isNotEmpty() }.keys,
    BookFormat.Audiobook to audiobooks.keys,
)
