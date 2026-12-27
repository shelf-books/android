// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import bid.shlf.bookinfo.BookEntry
import bid.shlf.bookinfo.Filters
import bid.shlf.bookinfo.Series
import bid.shlf.bookinfo.Sort
import bid.shlf.bookinfo.Work
import dev.tn3w.shelf.SimilarKind
import dev.tn3w.shelf.SimilarRoute
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

private const val SORTED_RESULTS = 250
private const val SHELF_BOOKS = 12
private const val ROW_POOL = 60
private const val RECOMMENDED_FROM = 10
private const val WRITER_SEEDS = 5
private const val SERIES_SEEDS = 5
private const val MATCH_LIMIT = 10
private const val BATCH = 100
private const val MAX_DEPTH = 2500
private const val MIN_SERIES_QUERY = 3
private const val FOUND_AUTHORS = 3
private const val FACETS = 5
private const val EDITION_SCORE = 5
private const val DISLIKED = 2
private const val MAX_VOLUMES = 100

class OnlineBooks(
    private val api: BookApi,
    override val language: String,
    private val mayRecommend: Boolean,
) : Books {
    override val isOnline = true
    override val isEmpty = false

    @Volatile
    private var counted = emptyList<CountedTag>()

    private suspend fun countedTags(): List<CountedTag> {
        if (counted.isEmpty()) counted = askTags()
        return counted
    }

    private suspend fun askTags(): List<CountedTag> {
        val answer = runSuspendCatching { api.info.tags(language) }.getOrElse { error ->
            return api.known.tags(language).ifEmpty { throw error }
        }
        return answer.sortedBy { it.slug }
            .mapIndexed { id, tag ->
                CountedTag(Tag(id, tag.slug, tag.label, tag.category), tag.workCount)
            }
            .also { api.known.remember(language, it) }
    }

    override suspend fun tags() = countedTags().map { it.tag }

    override suspend fun tagsOf(works: Collection<Int>): Map<Int, List<Tag>> {
        val known = tagsBySlug()
        return works.associateWith { work ->
            api.known.of(work)?.tags.orEmpty().mapNotNull(known::get)
        }
    }

    private suspend fun tagsBySlug() =
        runSuspendCatching { tags() }.getOrDefault(emptyList()).associateBy { it.slug }

    private suspend fun shownTagsOf(details: Work): List<Tag> {
        val known = tagsBySlug()
        return shownTags(details.tags.mapNotNull { known[it.slug] })
    }

    override fun slugsOf(book: Book) = api.known.of(book.work)?.tags.orEmpty()

    override fun languageOf(work: Int) = api.known.of(work)?.language.orEmpty()

    override suspend fun books(works: Collection<Int>) = works.filter { it > 0 }
        .chunked(BATCH)
        .flatMap { api.info.works(it, language) }
        .map { it.toBook() }

    override suspend fun find(title: String, author: String): Book? {
        for (part in titleParts(title, author)) {
            candidates("$part $author".trim())
                .firstOrNull { it.isNamed(part, author) }
                ?.let { return it }
        }
        return null
    }

    suspend fun bookOfIsbn(isbn: String) = api.found { api.info.isbn(isbn) }?.toBook()

    suspend fun candidates(query: String) =
        api.info.search(query, limit = MATCH_LIMIT).map { it.toBook() }

    override suspend fun match(
        rows: List<CsvBook>,
        onProgress: (Float) -> Unit,
    ): List<Book?> {
        val isbns = rows.mapNotNull { normalizedIsbn(it.isbn) }.distinct()
        val byIsbn = isbns.chunked(BATCH)
            .map { api.info.isbns(it) }
            .fold(emptyMap<String, BookEntry>()) { all, next -> all + next }
        return rows.mapIndexed { index, row ->
            onProgress(index.toFloat() / rows.size)
            byIsbn[normalizedIsbn(row.isbn)]?.toBook() ?: find(row.title, row.author)
        }
    }

    override suspend fun isbnsOf(work: Int) = api.work(work, language)?.isbns.orEmpty()

    override suspend fun page(work: Int): BookPage? {
        val details = api.work(work, language) ?: return null
        val author = details.authors.firstOrNull()
        val born = author?.let { (id) ->
            runSuspendCatching { api.author(id, language) }.getOrNull()?.born
        }
        return BookPage(
            details.toBook(),
            Description(details.description?.text.orEmpty(), details.translated),
            shownTagsOf(details),
            mayBePublicDomain(details.firstPublished ?: details.year ?: 0, born ?: 0),
            details,
        )
    }

    override suspend fun related(page: BookPage): Related? = coroutineScope {
        val details = page.details ?: return@coroutineScope null
        val series = async { details.series?.let { seriesOf(it.id) }?.toBooks() }
        val byAuthor = async {
            details.authors.firstOrNull()?.let { popularBy(it.id) }.orEmpty()
        }
        val similar = async { similarTo(details.id, SHELF_BOOKS) }
        val volumes = series.await()?.books.orEmpty().map { it.work }.toSet() + details.id
        Related(
            series.await(),
            byAuthor.await().filter { it.work !in volumes },
            similar.await(),
        )
    }

    private suspend fun seriesOf(work: Int) =
        api.anyLanguage(language) { api.info.series(work, it) }

    private fun Series.toBooks() =
        SeriesBooks(name, works.sortedBy { it.position }.map { it.toBook() })

    private suspend fun popularBy(author: Int, limit: Int = SHELF_BOOKS, page: Int = 0) =
        pageOf(page, limit) { cursor ->
            api.found {
                api.info.authorWorks(
                    author,
                    sort = Sort.POPULAR,
                    language = language,
                    limit = limit,
                    cursor = cursor,
                )
            }.orEmpty()
        }

    private suspend fun similarTo(work: Int, limit: Int) =
        api.anyLanguage(language) { api.info.similar(work, it, limit) }
            .orEmpty()
            .map { it.toBook() }

    // Asking would send every finished book to the server.
    override suspend fun seriesAmong(works: Collection<Int>) = emptyList<SeriesBooks>()

    override fun volumesBefore(work: Int) =
        generateSequence(api.known.of(work)?.previous) { api.known.of(it)?.previous }
            .take(MAX_VOLUMES)
            .toList()
            .asReversed()

    override suspend fun series(work: Int): SeriesPage? {
        val series = seriesOf(work)?.toBooks() ?: return null
        val first = series.books.firstOrNull()?.let { api.work(it.work, language) }
        return SeriesPage(
            series,
            first?.let { shownTagsOf(it) }.orEmpty(),
            withoutVolumePrefix(first?.description?.text.orEmpty()),
        )
    }

    override suspend fun author(author: Author) = coroutineScope {
        val facts = async { api.author(author.number, language) }
        val books = moreByAuthor(author, 0)
        AuthorPage(
            groups = listOf(AuthorGroup(null, books)),
            born = facts.await()?.born ?: 0,
            isComplete = books.size < PAGE_BOOKS,
            facts = facts.await(),
        )
    }

    override suspend fun moreByAuthor(author: Author, page: Int) =
        popularBy(author.number, PAGE_BOOKS, page)

    override suspend fun similar(route: SimilarRoute, limit: Int) = when (route.kind) {
        SimilarKind.Writer -> {
            val seeds = popularBy(route.ids.first(), WRITER_SEEDS).map { it.work }
            SimilarPage(route.name, recommended(seeds, limit))
        }

        SimilarKind.Saga -> {
            val series = seriesOf(route.ids.first())?.toBooks()
            val volumes = series?.books?.map { it.work } ?: route.ids
            SimilarPage(series?.name.orEmpty(), recommended(volumes, limit))
        }

        SimilarKind.Books -> similarToAll(route.ids.filter { it > 0 }, limit)
    }

    private suspend fun similarToAll(works: List<Int>, limit: Int): SimilarPage {
        val single = works.singleOrNull()
        if (works.size > 1 && !mayRecommend) {
            return SimilarPage("", emptyList(), needsConsent = true)
        }
        val name = books(works.take(RECOMMENDED_FROM)).joinToString(", ") { it.title }
        val similar = single?.let { similarTo(it, limit) } ?: recommended(works, limit)
        return SimilarPage(name, similar)
    }

    private suspend fun recommended(works: List<Int>, limit: Int): List<Book> {
        val seeds = works.filter { it > 0 }.take(RECOMMENDED_FROM).sorted()
        if (seeds.isEmpty()) return emptyList()
        return api.anyLanguage(language) { api.info.recommend(seeds, it, limit) }
            .orEmpty()
            .map { it.toBook() }
            .filter { it.work !in works }
    }

    override suspend fun count(tag: Tag, parts: List<Tag>) =
        countedTags().firstOrNull { it.tag.slug == tag.slug }?.works ?: 0

    override suspend fun tagged(query: TagQuery, page: Int, limit: Int) = catalogue(
        Filters(
            tag = query.tag.slug,
            yearFrom = query.era?.first,
            yearTo = query.era?.last,
        ),
        if (query.sort == TagSort.Rated) Sort.RATING else Sort.POPULAR,
        page,
        limit,
    )

    private suspend fun catalogue(filters: Filters, sort: Sort, page: Int, limit: Int) =
        pageOf(page, limit) {
            api.info.catalogue(language, filters, sort, limit, cursor = it)
        }

    private suspend fun pageOf(
        page: Int,
        limit: Int,
        ask: suspend (Int) -> List<BookEntry>,
    ): List<Book> {
        val cursor = page * limit
        if (cursor + limit > MAX_DEPTH) return emptyList()
        return ask(cursor).map { it.toBook() }
    }

    override suspend fun top(starters: Boolean, page: Int) =
        catalogue(Filters(), Sort.POPULAR, page, PAGE_BOOKS)

    override suspend fun rows(
        entries: List<Saved>,
        seed: Long,
        hidden: Set<Int>,
    ): List<HomeRow> = coroutineScope {
        val personal = async { if (mayRecommend) personalRows(entries) else emptyList() }
        val popular = async { HomeRow(RowKind.Popular, top(starters = false)) }
        val genres = topGenres(STARTER_GENRES).map { tag ->
            async {
                val books = tagged(TagQuery(tag), limit = ROW_POOL)
                HomeRow(RowKind.Genre, books, tag = tag)
            }
        }
        val rows = personal.await() + popular.await() + genres.awaitAll()
        withoutRepeats(rows, entries.map { it.work } + hidden)
    }

    private fun withoutRepeats(rows: List<HomeRow>, known: List<Int>): List<HomeRow> {
        val shown = known.toMutableSet()
        return rows.map { row ->
            val books = row.books.filter { it.work !in shown }.take(SHELF_BOOKS)
            shown += books.map { it.work }
            HomeRow(row.kind, books, tag = row.tag)
        }.filter { it.books.isNotEmpty() }
    }

    private suspend fun topGenres(limit: Int): List<Tag> {
        val genres = countedTags().filter { it.tag.category == GENRE }
            .sortedByDescending { it.works }
            .map { it.tag }
        return parentGenres(genres).take(limit)
    }

    private suspend fun personalRows(entries: List<Saved>): List<HomeRow> {
        val liked = entries.filter { it.work > 0 && it.rating !in 1..DISLIKED }
            .filter { it.shelf != Shelf.Abandoned }
            .sortedByDescending { maxOf(it.updated, it.added) }
            .map { it.work }
            .distinct()
            .take(RECOMMENDED_FROM)
        val read = entries.filter { it.shelf == Shelf.Read }.map { it.work }.toSet()
        val next = liked.filter(read::contains).take(SERIES_SEEDS)
            .mapNotNull { api.work(it, language)?.series?.next }
            .distinct()
        return listOf(
            HomeRow(RowKind.Series, books(next)),
            HomeRow(RowKind.Because, recommended(liked, SHELF_BOOKS * 2)),
        )
    }

    override suspend fun search(request: SearchRequest): Results {
        val books = moreResults(request, 0)
        val results = resultsOf(request, tags(), books)
        if (request.query.isBlank() || request.refines) return results
        val series = runSuspendCatching { namedSeries(request.query) }.getOrNull()
        return results.copy(
            authors = authorsNamed(request.query, books),
            series = listOfNotNull(series),
        )
    }

    private suspend fun resultsOf(
        request: SearchRequest,
        tags: List<Tag>,
        books: List<Book>,
    ): Results {
        val chosen = request.filter.tag?.let(tags::getOrNull)
        return Results(
            books = books,
            facets = (topGenres(FACETS) + listOfNotNull(chosen)).distinct(),
            suggested = wishOf(request.query, tags).without(request.keywords),
            hasMore = request.isPaged && books.size == RESULT_PAGE,
        )
    }

    private val SearchRequest.isPaged
        get() = query.isBlank() || filter.sort == ResultSort.Relevance

    private val SearchRequest.topics
        get() = (listOfNotNull(filter.tag) + keywords.included).distinct()

    private suspend fun tagFilter(request: SearchRequest): String? {
        val tags = tags()
        val wanted = request.topics.mapNotNull { tags.getOrNull(it)?.slug }
        val excluded = request.keywords.excluded
            .mapNotNull { id -> tags.getOrNull(id)?.let { "-${it.slug}" } }
        return (wanted + excluded).joinToString(",").ifEmpty { null }
    }

    override suspend fun moreResults(request: SearchRequest, page: Int): List<Book> {
        val filters = Filters(
            tag = tagFilter(request),
            yearFrom = request.filter.era?.first,
            yearTo = request.filter.era?.last,
        )
        val order = request.filter.sort
        if (request.query.isBlank()) {
            return catalogue(filters, sortOf(order), page, RESULT_PAGE)
        }
        if (!request.isPaged && page > 0) return emptyList()
        val limit = if (request.isPaged) RESULT_PAGE else SORTED_RESULTS
        val query = request.query.trim()
        return pageOf(page, limit) {
            api.info.search(query, filters, language, limit, cursor = it)
        }.sorted(order)
    }

    private fun sortOf(order: ResultSort) = when (order) {
        ResultSort.Newest -> Sort.NEWEST
        ResultSort.Oldest -> Sort.YEAR
        else -> Sort.POPULAR
    }

    private fun authorsNamed(query: String, books: List<Book>) =
        books.flatMap { it.authors }
            .distinctBy { it.number }
            .filter { matchesWords(it.name, query) }
            .take(FOUND_AUTHORS)

    private suspend fun namedSeries(query: String): SeriesBooks? {
        if (query.trim().length < MIN_SERIES_QUERY) return null
        val hit = api.info.searchSeries(query.trim(), language, 1).firstOrNull()
            ?.takeIf { it.volumes > 1 && matchesWords(it.name, query) }
            ?: return null
        return seriesOf(hit.id)?.toBooks()
    }

    override fun trim() = Unit
}

internal fun BookEntry.toBook() = Book(
    work = id,
    title = title,
    subtitle = subtitle.orEmpty(),
    authors = authors.map { Author(it.id, it.name) },
    year = year ?: 0,
    popularity = stats?.let {
        Popularity(
            (it.readers + it.ratings + EDITION_SCORE * it.editions).toDouble(),
            it.readers,
            it.ratings,
            it.rating ?: 0.0,
            it.editions,
        )
    },
    libraryCover = LibraryCover(SHLF, "$id/$language").takeIf { cover },
    language = language,
)
