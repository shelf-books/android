// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import dev.tn3w.shelf.SimilarKind
import dev.tn3w.shelf.SimilarRoute
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job

private const val RESULT_LIMIT = 50
private const val SERIES_DEPTH = 250
private const val SIMILAR_LIMIT = 40

class LocalBooks(
    val catalogue: Catalogue,
    loadOthers: () -> List<Catalogue> = { emptyList() },
) : Books {
    val searcher = Searcher(catalogue)
    private val loadingOthers = lazy(loadOthers)
    val others by loadingOthers
    val recommender = Recommender(catalogue, ::foreignBook)

    override val language = catalogue.language
    override val isOnline = false
    override val isEmpty = catalogue.workCount == 0

    // Loading every language takes most of the memory and none of them has local books.
    private fun othersFor(work: Int) = if (work < 0) emptyList() else others

    fun catalogueOf(work: Int) = catalogue.takeIf { it.locate(work) != null }
        ?: othersFor(work).firstOrNull { it.locate(work) != null }

    fun book(work: Int) = catalogueOf(work)?.book(work)

    fun seedBook(work: Int) = catalogue.book(work) ?: foreignBook(work)

    private fun foreignBook(work: Int) = othersFor(work).firstNotNullOfOrNull { other ->
        other.book(work)?.let { catalogue.adopt(it, other) }
    }

    override suspend fun tags() = catalogue.tags

    override suspend fun tagsOf(works: Collection<Int>) = works.associateWith { work ->
        val source = catalogueOf(work)
        source?.facts(work)?.tags?.toList().orEmpty()
            .mapNotNull { source?.tags?.getOrNull(it) }
    }

    override fun slugsOf(book: Book): List<String> {
        val tags = book.tags.ifEmpty {
            catalogue.facts(book.work)?.tags?.toList().orEmpty()
        }
        return tags.mapNotNull { catalogue.tags.getOrNull(it)?.slug }
    }

    override fun languageOf(work: Int) = catalogueOf(work)?.language.orEmpty()

    override suspend fun books(works: Collection<Int>) = works.mapNotNull(::book)

    override suspend fun find(title: String, author: String) =
        searcher.find(title, author)

    override suspend fun match(rows: List<CsvBook>, onProgress: (Float) -> Unit) =
        rows.mapIndexed { index, row ->
            currentCoroutineContext().ensureActive()
            onProgress(index.toFloat() / rows.size)
            catalogue.bookOfIsbn(row.isbn) ?: searcher.find(row.title, row.author)
        }

    override suspend fun isbnsOf(work: Int) = catalogueOf(work)?.isbnsOf(work).orEmpty()

    override suspend fun page(work: Int): BookPage? {
        val source = catalogueOf(work) ?: return null
        val book = source.book(work) ?: return null
        val born = book.authors.firstOrNull()?.let(source::authorBorn) ?: 0
        return BookPage(
            book,
            source.description(work),
            shownTags(book.tags.mapNotNull(source.tags::getOrNull)),
            mayBePublicDomain(book.year, born),
        )
    }

    override suspend fun related(page: BookPage): Related {
        val book = page.book
        return Related(
            recommender.series(book),
            recommender.byAuthor(book),
            recommender.recommended(RecommendSeed.Work(seedBook(book.work) ?: book)),
        )
    }

    override suspend fun series(work: Int): SeriesPage? {
        val series = book(work)?.let(recommender::series) ?: return null
        val first = series.books.firstOrNull()?.work
        val about = first?.let { catalogueOf(it)?.description(it) }?.text.orEmpty()
        return SeriesPage(
            series,
            commonTags(series.books, catalogue.tags),
            withoutVolumePrefix(about),
        )
    }

    override suspend fun seriesAmong(works: Collection<Int>) = works
        .mapNotNull(catalogue::series)
        .distinct()
        .map { SeriesBooks(it.name, catalogue.books(it.members)) }

    override fun volumesBefore(work: Int): List<Int> {
        val source = catalogueOf(work) ?: return emptyList()
        val members = source.series(work)?.members.orEmpty()
        if (work !in members) return emptyList()
        return members.takeWhile { it != work }.filter { source.locate(it) != null }
    }

    override suspend fun moreByAuthor(author: Author, page: Int) = emptyList<Book>()

    override suspend fun author(author: Author): AuthorPage {
        val groups = recommender.authorShelf(author)
        val tags = commonTags(groups.flatMap { it.books }, catalogue.tags)
        return AuthorPage(groups, catalogue.authorBorn(author), tags)
    }

    override suspend fun similar(route: SimilarRoute, limit: Int): SimilarPage {
        val (name, seed) = seedOf(route) ?: return SimilarPage("", emptyList())
        return SimilarPage(name, recommender.recommended(seed, limit))
    }

    private fun seedOf(route: SimilarRoute): Pair<String, RecommendSeed>? {
        if (route.kind == SimilarKind.Writer) {
            val author = Author(route.ids.first(), route.name)
            return author.name to RecommendSeed.Writer(author)
        }
        val books = route.ids.mapNotNull(::seedBook)
        val first = books.firstOrNull() ?: return null
        return when {
            route.kind == SimilarKind.Saga ->
                (recommender.series(first)?.name ?: first.title) to
                    RecommendSeed.Saga(first)

            books.size == 1 -> first.title to RecommendSeed.Work(first)

            else -> books.joinToString(", ") { it.title } to RecommendSeed.Mix(books)
        }
    }

    override suspend fun count(tag: Tag, parts: List<Tag>) = if (parts.isEmpty()) {
        catalogue.tagCount(tag.id)
    } else {
        catalogue.genreWorks((parts + tag).map { it.id }).size
    }

    override suspend fun tagged(query: TagQuery, page: Int, limit: Int): List<Book> {
        if (page > 0) return emptyList()
        val parts = query.parts.map { it.id }
        val (tag, _, sort, era) = query
        return recommender.popular(limit, tag.id, sort, parts = parts, era = era)
    }

    override suspend fun top(starters: Boolean, page: Int) = when {
        page > 0 -> emptyList()
        starters -> recommender.starters(SIMILAR_LIMIT)
        else -> recommender.popular(SIMILAR_LIMIT)
    }

    override suspend fun rows(entries: List<Saved>, seed: Long, hidden: Set<Int>) =
        recommender.rows(entries, seed, hidden)

    override suspend fun search(request: SearchRequest): Results {
        val (query, filter, keywords) = request
        if (query.isBlank()) return keywordResults(filter, keywords)
        val job = currentCoroutineContext().job
        val lookup = searcher.lookup(query, job)
        val ranked = searcher.search(lookup, SERIES_DEPTH, job)
        val unfiltered = ranked.take(RESULT_LIMIT).filter(keywords::matches)
        val books = if (filter.narrows) {
            searcher.search(lookup, RESULT_LIMIT, job, filter).filter(keywords::matches)
        } else {
            unfiltered.sorted(filter.sort)
        }
        val isbn = catalogue.bookOfIsbn(query)
        val results = Results(
            books = listOfNotNull(isbn) + books.filter { it.work != isbn?.work },
            facets = facetTags(unfiltered, filter),
            suggested = catalogue.wish(query).without(keywords),
        )
        if (request.refines) return results
        return results.copy(
            completions = searcher.complete(lookup, unfiltered),
            authors = searcher.authors(lookup, job = job),
            series = searcher.series(lookup, ranked),
        )
    }

    private fun keywordResults(filter: SearchFilter, keywords: Keywords): Results {
        val wished = recommender.wished(keywords.wish(catalogue.tags), PAGE_BOOKS)
        return Results(
            books = wished.filtered(filter),
            facets = facetTags(wished, filter),
        )
    }

    private fun facetTags(books: List<Book>, filter: SearchFilter) =
        (facets(books.map { it.tags }) + listOfNotNull(filter.tag))
            .distinct()
            .mapNotNull(catalogue.tags::getOrNull)

    override suspend fun moreResults(request: SearchRequest, page: Int) =
        emptyList<Book>()

    override fun trim() {
        catalogue.trim()
        if (loadingOthers.isInitialized()) others.forEach(Catalogue::trim)
    }
}
