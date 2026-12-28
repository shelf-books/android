// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import bid.shlf.bookinfo.Work
import dev.tn3w.shelf.SimilarRoute

const val PAGE_BOOKS = 90
const val RESULT_PAGE = 40
private const val FAN_POOL = 24
private const val HERO_FAN = 5
private const val THEME_CHIPS = 24
private const val GENRE_TILES = 6
internal const val GENRE = "genre"
private const val TOPIC = "topic"
private val SUBGENRES = mapOf(
    "romance" to listOf("contemporary-romance", "historical-romance", "regency-romance"),
    "fantasy" to listOf("epic-fantasy", "urban-fantasy"),
    "science-fiction" to listOf("space-opera", "dystopian"),
    "mystery" to listOf("crime", "thriller", "cozy-mystery"),
)

data class BookPage(
    val book: Book,
    val description: Description,
    val tags: List<Tag>,
    val mayBeFree: Boolean,
    val details: Work? = null,
)

data class Related(
    val series: SeriesBooks?,
    val byAuthor: List<Book>,
    val similar: List<Book>,
    val whys: Map<Int, Why> = emptyMap(),
)

data class SeriesPage(
    val series: SeriesBooks,
    val tags: List<Tag>,
    val description: String,
)

data class StartedSeries(
    val name: String,
    val books: List<Book>,
    val unread: List<Book>,
) {
    val read get() = books.size - unread.size
}

fun startedSeries(
    series: List<SeriesBooks>,
    saved: List<Saved>,
    hidden: Set<Int>,
): List<StartedSeries> {
    val read = saved.filter { it.isRead }.map { it.work }.toSet()
    val dropped = saved.filter { it.shelf == Shelf.Abandoned }.map { it.work } - read
    return series
        .filter { it.books.none { book -> book.work in dropped } }
        .map { (name, volumes) ->
            val books = volumes.filter { it.work !in hidden }
            StartedSeries(name, books, books.filter { it.work !in read })
        }
        .filter { it.read > 0 && it.unread.isNotEmpty() }
        .distinctBy { it.unread.first().work }
}

typealias AuthorFacts = bid.shlf.bookinfo.Author

data class AuthorPage(
    val groups: List<AuthorGroup> = emptyList(),
    val born: Int = 0,
    val tags: List<Tag> = emptyList(),
    val isComplete: Boolean = true,
    val facts: AuthorFacts? = null,
)

data class SimilarPage(
    val name: String,
    val books: List<Book>,
    val needsConsent: Boolean = false,
)

data class Genre(
    val tag: Tag,
    val books: List<Book>,
    val count: Int,
    val parts: List<Tag> = emptyList(),
)

data class Genres(
    val tiles: List<Genre>,
    val more: List<Tag>,
    val sections: Map<String, List<Tag>>,
)

data class TagQuery(
    val tag: Tag,
    val parts: List<Tag> = emptyList(),
    val sort: TagSort = TagSort.Popular,
    val era: IntRange? = null,
)

data class SearchRequest(
    val query: String,
    val filter: SearchFilter = SearchFilter(),
    val keywords: Keywords = Keywords(),
) {
    val isEmpty get() = query.isBlank() && keywords.isEmpty
    val refines get() = filter != SearchFilter() || !keywords.isEmpty
}

data class Results(
    val completions: List<String> = emptyList(),
    val authors: List<Author> = emptyList(),
    val series: List<SeriesBooks> = emptyList(),
    val books: List<Book> = emptyList(),
    val facets: List<Tag> = emptyList(),
    val suggested: Wish = Wish(emptyList(), emptyList()),
    val hasMore: Boolean = false,
    val missingPack: Pair<String, String>? = null,
)

sealed interface Books {
    val language: String
    val isOnline: Boolean
    val isEmpty: Boolean

    suspend fun tags(): List<Tag>

    suspend fun tagsOf(works: Collection<Int>): Map<Int, List<Tag>>

    fun slugsOf(book: Book): List<String>

    fun languageOf(work: Int): String

    suspend fun books(works: Collection<Int>): List<Book>

    suspend fun find(title: String, author: String): Book?

    suspend fun match(rows: List<CsvBook>, onProgress: (Float) -> Unit): List<Book?>

    suspend fun isbnsOf(work: Int): List<String>

    suspend fun page(work: Int): BookPage?

    suspend fun related(page: BookPage): Related?

    suspend fun series(work: Int): SeriesPage?

    suspend fun seriesAmong(works: Collection<Int>): List<SeriesBooks>

    fun volumesBefore(work: Int): List<Int>

    suspend fun author(author: Author): AuthorPage

    suspend fun moreByAuthor(author: Author, page: Int): List<Book>

    suspend fun similar(route: SimilarRoute, limit: Int = 40): SimilarPage

    suspend fun count(tag: Tag, parts: List<Tag> = emptyList()): Int

    suspend fun tagged(
        query: TagQuery,
        page: Int = 0,
        limit: Int = PAGE_BOOKS,
    ): List<Book>

    suspend fun top(starters: Boolean, page: Int = 0): List<Book>

    suspend fun rows(entries: List<Saved>, hidden: Set<Int>): List<HomeRow>

    suspend fun search(request: SearchRequest): Results

    suspend fun moreResults(request: SearchRequest, page: Int): List<Book>

    fun trim()
}

internal fun Wish.without(keywords: Keywords): Wish {
    val chosen = keywords.included + keywords.excluded
    return Wish(tags.filter { it.id !in chosen }, excluded.filter { it.id !in chosen })
}

internal fun parentGenres(tags: List<Tag>): List<Tag> {
    val folded = SUBGENRES.values.flatten()
    return tags.filter { it.slug !in folded }
}

suspend fun Books.partsOf(tag: Tag): List<Tag> {
    val slugs = SUBGENRES[tag.slug] ?: return emptyList()
    val known = tags().associateBy { it.slug }
    return slugs.mapNotNull(known::get).filter { count(it) > 0 }
}

suspend fun Books.genres(): Genres {
    val counted = tags().associateWith { count(it) }.filterValues { it > 0 }
        .entries
        .sortedByDescending { it.value }
        .map { it.key }
    val themes = counted.filter { it.category == THEME }.take(THEME_CHIPS).toSet()
    val sections = counted.filter { it.category != THEME || it in themes }
        .groupBy { if (it.category == THEME) TOPIC else it.category }
    val parents = parentGenres(sections[GENRE].orEmpty())
    val tiles = tilesOf(parents.take(GENRE_TILES + 1)).filter { it.books.isNotEmpty() }
    val tiled = tiles.map { it.tag }.toSet()
    return Genres(tiles, parents.filter { it !in tiled }, sections)
}

private suspend fun Books.tilesOf(tags: List<Tag>): List<Genre> {
    val shown = mutableSetOf<Int>()
    return tags.map { tag ->
        val parts = partsOf(tag)
        val books = tagged(TagQuery(tag, parts), limit = FAN_POOL).asSequence()
            .filter { shown.add(it.work) }
            .take(HERO_FAN)
            .toList()
        Genre(tag, books, count(tag, parts), parts)
    }
}
