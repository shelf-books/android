// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import androidx.collection.MutableIntList
import kotlinx.serialization.Serializable
import kotlin.math.max

internal val AUDIENCE_TAGS =
    setOf("picture-book", "childrens", "middle-grade", "young-adult")
internal val BROAD_TAGS = AUDIENCE_TAGS + setOf("fiction", "nonfiction")

private const val MAX_PER_AUTHOR = 2
private const val MAX_BECAUSE_ROWS = 3
private const val MAX_AUTHOR_ROWS = 2
private const val MIN_ROW = 4
internal const val STARTER_GENRES = 4
private const val STARTER_POOL = 20
private const val MIN_SERIES_ROW = 2
private const val RATING_PRIOR = 8
private const val RATING_PRIOR_MEAN = 3.8
private const val DISLIKED_STARS = 2
private const val SEED_AUTHOR_WORKS = 8

data class TitleKey(val key: String, val author: String)

/** The [topics] a suggested book shares with [books], titles of the reader. */
@Serializable
data class Why(val books: List<String>, val topics: List<String>)

data class AuthorGroup(val series: String?, val books: List<Book>)

enum class RowKind {
    Series,
    Because,
    Author,
    Popular,
    Starters,
    Genre,
}

@Serializable
class HomeRow(
    val kind: RowKind,
    val books: List<Book>,
    val sources: List<Book> = emptyList(),
    val author: Author? = null,
    val tag: Tag? = null,
    val whys: Map<Int, Why> = emptyMap(),
) {
    val key
        get() = listOf(
            kind.name,
            "${tag?.id}",
            "${books.firstOrNull()?.work}",
            sources.joinToString("-") { "${it.work}" },
            "${author?.number}",
        ).joinToString("-")
}

// Volumes come in reading order, which decides between those without a finish date.
internal fun isGivenUp(volumes: List<Saved>): Boolean {
    if (volumes.any { it.shelf == Shelf.Reading }) return false
    val latest = volumes.filter { it.shelf != Shelf.Want }
        .sortedBy { it.finishedAt }
        .lastOrNull() ?: return false
    return !latest.isRead || latest.rating in 1..DISLIKED_STARS
}

private fun titleKey(book: Book): TitleKey {
    val tokens = tokenize(mainTitle(book.title))
    val trimmed = if (tokens.firstOrNull() in ARTICLES) tokens.drop(1) else tokens
    return TitleKey(trimmed.joinToString(" "), book.author)
}

private val LOCAL_LETTERS = mapOf(
    "de" to "äöüß",
    "fr" to "éèêàçùœ",
    "es" to "ñáéíóú¿¡",
    "sv" to "åäö",
    "fi" to "äö",
    "pl" to "ąćęłńóśźż",
    "cs" to "čďěňřšťůž",
    "et" to "õäöüšž",
)
private val STOPWORDS = mapOf(
    "en" to setOf("the", "of", "and", "with", "from", "my", "your", "this", "that", "is"),
    "de" to setOf(
        "der", "die", "das", "und", "ein", "eine", "im", "mit", "von", "des", "dem",
    ),
    "fr" to
        setOf("le", "la", "les", "et", "du", "des", "une", "au", "aux", "pour", "dans"),
    "es" to setOf("el", "la", "los", "las", "y", "del", "una", "con", "por", "para"),
    "sv" to setOf("och", "som", "ett", "av", "med", "till", "det", "för", "på"),
    "fi" to setOf("ja", "sekä", "tai", "kun"),
    "pl" to setOf("i", "w", "z", "na", "nie", "do", "się", "jak"),
    "cs" to setOf("a", "v", "z", "na", "se", "do", "je", "pro", "ve"),
    "et" to setOf("ja", "ning", "kui", "see"),
    "pt" to setOf("um", "uma", "dos", "das", "com", "em", "pelo", "pela"),
)

internal fun isLocalTitle(title: String, language: String): Boolean {
    if (language == "ko") return title.any { it in '\uac00'..'\ud7a3' }
    val lower = title.lowercase()
    if (LOCAL_LETTERS[language]?.any { it in lower } == true) return true
    val words = tokenize(title).toSet()
    if (words.any { it in STOPWORDS[language].orEmpty() }) return true
    val foreign = STOPWORDS.filterKeys { it != language }.values
    return foreign.none { stopwords -> words.any(stopwords::contains) }
}

private fun smoothedRating(popularity: Popularity) =
    (RATING_PRIOR * RATING_PRIOR_MEAN + popularity.rating * popularity.ratings) /
        (RATING_PRIOR + popularity.ratings)

data class SeriesBooks(val name: String, val books: List<Book>)

/** The best known books of a catalogue, as the recommendations need them. */
private class Shelves(
    private val catalogue: Catalogue,
    private val resolve: (Int) -> Book?,
) : Source {
    private val works by lazy { catalogue.popularWorks(DEPTH) }
    private val places by lazy {
        val byWork = works.withIndex().sortedBy { it.value }
        val indexes = catalogue.indexesOf(byWork.map { it.value }.toIntArray())
        IntArray(catalogue.indexed) { -1 }.also { places ->
            byWork.forEachIndexed { index, (place) -> places[indexes[index]] = place }
        }
    }
    override val tags = catalogue.tags
    override val count get() = works.size

    override fun tagged(tag: Int): IntArray {
        val found = MutableIntList()
        for (index in catalogue.indexesOf(catalogue.tagWorks(tag))) {
            if (index >= 0 && places[index] >= 0) found.add(places[index])
        }
        return found.apply { sort() }.toIntArray()
    }

    override fun at(place: Int) = catalogue.book(works[place])?.let(::titleOf)

    override fun find(work: Int) = (catalogue.book(work) ?: resolve(work))?.let(::titleOf)

    override fun series(work: Int) = catalogue.series(work)

    private fun titleOf(book: Book) = Title(
        book.work,
        book.title,
        book.authors.map { it.number },
        book.year,
        book.popularity?.editions ?: 0,
        book.tags,
        book.isCompanion,
    )
}

private class Profile(
    val entries: List<Saved>,
    val library: Set<Int>,
    val dismissed: Set<Int>,
    /** What is dismissed and the volumes of series that the reader gave up. */
    val hidden: Set<Int>,
    val librarySeries: Set<String>,
    val titles: Set<TitleKey>,
    /** The liked books, the last touched first. */
    val liked: List<Book>,
)

class Recommender(
    private val catalogue: Catalogue,
    private val resolve: (Int) -> Book? = { null },
) {
    private val suggester by lazy { Suggester(Shelves(catalogue, resolve)) }

    private fun knownBook(work: Int) = catalogue.book(work) ?: resolve(work)

    private fun buildProfile(entries: List<Saved>, hidden: Set<Int>): Profile {
        val latest = entries.sortedByDescending { max(it.updated, it.added) }
        val library = entries.map { it.work }.toSet()
        val isLiked = { it: Saved ->
            it.shelf != Shelf.Abandoned && it.rating !in 1..DISLIKED_STARS
        }
        return Profile(
            entries,
            library,
            hidden - library,
            hidden + givenUpVolumes(entries),
            library.mapNotNull { catalogue.series(it)?.name }.toSet(),
            library.mapNotNull(::knownBook).map(::titleKey).toSet(),
            latest.filter(isLiked).map { it.work }.distinct().mapNotNull(::knownBook),
        )
    }

    private fun givenUpVolumes(entries: List<Saved>) = entries
        .groupBy { catalogue.series(it.work)?.members.orEmpty() }
        .filter { (members, saved) ->
            isGivenUp(saved.sortedBy { members.indexOf(it.work) })
        }
        .flatMap { (members) -> members }

    private fun worksOf(author: Author) = catalogue.authorWorks(author).filter {
        catalogue.firstAuthor(it)?.number == author.number
    }

    /** Names the books of the reader only if all of them were [read]. */
    private fun shown(
        suggestions: List<Suggestion>,
        read: Set<Int> = emptySet(),
    ): Map<Book, Why> = suggestions.mapNotNull { (work, reason) ->
        val (works, topics) = when (reason) {
            is Because.Next -> listOf(reason.after) to listOf(reason.series)
            is Because.Alike -> listOf(reason.to) to reason.tags.map { it.label }
            is Because.Joins -> reason.both to reason.tags.map { it.label }
        }
        val named = works.takeIf(read::containsAll).orEmpty().mapNotNull(::knownBook)
        val why = Why(named.map { mainTitle(it.title) }, topics)
        catalogue.book(work)?.let { it to why }
    }.toMap()

    /** Books for readers of all [books]. */
    fun similar(books: List<Book>, limit: Int = 12): Map<Book, Why> =
        shown(suggester.suggest(books.map { OwnBook(it.work) }, limit))

    fun similarToAuthor(author: Author, limit: Int = 12): Map<Book, Why> {
        val works = worksOf(author).sortedByDescending(catalogue::score)
        return similar(catalogue.books(works.take(SEED_AUTHOR_WORKS)), limit)
    }

    private fun forYouRow(
        profile: Profile,
        taken: MutableSet<TitleKey>,
        size: Int,
    ): HomeRow? {
        val saved = profile.entries.map {
            OwnBook(it.work, it.shelf, it.rating, time = max(it.updated, it.added))
        }
        val dismissed = profile.dismissed.map { OwnBook(it, dismissed = true) }
        // The next books of series have a row of their own.
        val suggestions = suggester.suggest(saved + dismissed, size * 2)
            .filter { it.reason !is Because.Next }
        val read = profile.entries.filter { it.isRead }.map { it.work }.toSet()
        return suggestedRow(shown(suggestions, read), taken, size)
    }

    private fun suggestedRow(
        books: Map<Book, Why>,
        taken: MutableSet<TitleKey>,
        size: Int,
        sources: List<Book> = emptyList(),
    ): HomeRow? {
        val fresh = books.keys.filter { titleKey(it) !in taken }.take(size)
        if (fresh.size < MIN_ROW) return null
        taken += fresh.map(::titleKey)
        val whys = fresh.associate { it.work to books.getValue(it) }
        return HomeRow(RowKind.Because, fresh, sources, whys = whys)
    }

    private fun becauseRows(
        profile: Profile,
        taken: MutableSet<TitleKey>,
        size: Int,
    ): List<HomeRow> {
        val finished = profile.entries.filter { it.isRead }.map { it.work }.toSet()
        val read = profile.liked.filter { it.work in finished }.take(MAX_BECAUSE_ROWS)
        val known = profile.library + profile.hidden
        return read.mapNotNull { own ->
            val books = similar(listOf(own), size * 3).filterKeys {
                val series = catalogue.series(it.work)?.name
                it.work !in known && series !in profile.librarySeries
            }
            suggestedRow(books, taken, size, listOf(own))
        }
    }

    private fun firstAvailable(members: List<Int>, library: Set<Int>, hidden: Set<Int>) =
        members.firstOrNull {
            it !in library && it !in hidden && catalogue.locate(it) != null
        }

    private inner class Picker(
        private val library: Set<Int> = emptySet(),
        private val hidden: Set<Int> = emptySet(),
        private val blockedSeries: Set<String> = emptySet(),
        private val titles: MutableSet<TitleKey> = mutableSetOf(),
        private val authorLimit: Int = MAX_PER_AUTHOR,
    ) {
        private val series = mutableSetOf<String>()
        private val perAuthor = mutableMapOf<String, Int>()

        private fun firstUnread(work: Int): Int {
            val members = catalogue.series(work)?.members ?: return work
            return firstAvailable(members, library, hidden) ?: work
        }

        fun accept(work: Int): Book? {
            val book = catalogue.book(firstUnread(work)) ?: return null
            if (book.isCompanion || book.work in library || book.work in hidden) {
                return null
            }
            val name = catalogue.series(book.work)?.name
            if (name != null && (name in series || name in blockedSeries)) return null
            val key = titleKey(book)
            val count = perAuthor[book.author] ?: 0
            if (count >= authorLimit || !titles.add(key)) return null
            if (name != null) series += name
            perAuthor[book.author] = count + 1
            return book
        }
    }

    private fun seriesRow(
        profile: Profile,
        taken: MutableSet<TitleKey>,
        size: Int,
    ): HomeRow? {
        val books = profile.library
            .flatMap { work -> unreadVolumes(work, profile).withIndex() }
            .sortedBy { it.index }
            .map { it.value }
            .distinct()
            .let(catalogue::books)
            .asSequence()
            .filter { taken.add(titleKey(it)) }
            .take(size)
            .toList()
        return if (books.isEmpty()) null else HomeRow(RowKind.Series, books)
    }

    private fun unreadVolumes(work: Int, profile: Profile): List<Int> {
        val members = catalogue.series(work)?.members ?: return emptyList()
        if (work !in members) return emptyList()
        return members.filter {
            it !in profile.library && it !in profile.hidden &&
                catalogue.locate(it) != null
        }
    }

    private fun authorRows(
        profile: Profile,
        taken: MutableSet<TitleKey>,
        size: Int,
    ): List<HomeRow> = profile.liked
        .mapNotNull { it.authors.firstOrNull() }
        .groupBy { it }
        .entries
        .sortedByDescending { it.value.size }
        .asSequence()
        .mapNotNull { (author) ->
            val picker = Picker(
                profile.library, profile.hidden, profile.librarySeries, taken, size,
            )
            val books = worksOf(author)
                .sortedByDescending(catalogue::score)
                .take(size * 4)
                .mapNotNull(picker::accept)
                .take(size)
            HomeRow(RowKind.Author, books, author = author)
                .takeIf { books.size >= MIN_ROW }
        }
        .take(MAX_AUTHOR_ROWS)
        .toList()

    fun rows(
        entries: List<Saved>,
        hidden: Set<Int> = emptySet(),
        size: Int = 12,
    ): List<HomeRow> {
        val profile = buildProfile(entries, hidden)
        val unavailable = profile.hidden + profile.library
        val taken = profile.titles.toMutableSet()
        val rows = listOfNotNull(
            seriesRow(profile, taken, size),
            forYouRow(profile, taken, size),
        ) + becauseRows(profile, taken, size) + authorRows(profile, taken, size)
        return rows + starterRows(size, unavailable, taken)
    }

    private fun opensSeries(work: Int): Boolean {
        val members = catalogue.series(work)?.members.orEmpty()
        return members.size > 1 && members.first() == work
    }

    fun starters(
        limit: Int,
        hidden: Set<Int> = emptySet(),
        shown: Set<TitleKey> = emptySet(),
    ): List<Book> {
        val picker = Picker(hidden = hidden, titles = shown.toMutableSet())
        return catalogue.popularWorks(limit * STARTER_POOL + hidden.size + shown.size)
            .asSequence()
            .filter(::opensSeries)
            .mapNotNull(picker::accept)
            .take(limit)
            .toList()
    }

    private fun starterRows(
        size: Int,
        hidden: Set<Int>,
        taken: MutableSet<TitleKey>,
    ): List<HomeRow> {
        fun popularRow(kind: RowKind, tag: Tag? = null): HomeRow {
            val books = popular(size, tag?.id, hidden = hidden, shown = taken)
            taken += books.map(::titleKey)
            return HomeRow(kind, books, tag = tag)
        }
        val popular = popularRow(RowKind.Popular)
        val starters = starters(size, hidden, taken)
        taken += starters.map(::titleKey)
        val genres = catalogue.tags
            .filter { it.category == "genre" && catalogue.tagCount(it.id) > 0 }
            .sortedByDescending { catalogue.tagCount(it.id) }
            .take(STARTER_GENRES)
            .map { popularRow(RowKind.Genre, it) }
        val series = HomeRow(RowKind.Starters, starters)
            .takeIf { starters.size >= MIN_SERIES_ROW }
        return listOfNotNull(popular, series) + genres.filter { it.books.size >= MIN_ROW }
    }

    fun series(book: Book): SeriesBooks? {
        val series = catalogue.series(book.work) ?: return null
        return SeriesBooks(series.name, catalogue.books(series.members))
    }

    fun byAuthor(book: Book, limit: Int = 12): List<Book> {
        val author = book.authors.firstOrNull() ?: return emptyList()
        val sameSeries = catalogue.series(book.work)?.members.orEmpty().toSet()
        val works = worksOf(author).filter { it != book.work && it !in sameSeries }
            .sortedByDescending(catalogue::score)
        return distinct(
            catalogue.books(works.take(limit * 3)), limit, setOf(titleKey(book)),
        )
    }

    private fun authorBooks(author: Author, limit: Int): List<Book> {
        val works = catalogue.authorWorks(author).sortedByDescending(catalogue::score)
        return distinct(catalogue.books(works.take(limit * 2)), limit)
    }

    fun authorShelf(author: Author, limit: Int = 90): List<AuthorGroup> {
        val grouped =
            authorBooks(author, limit).groupBy { catalogue.series(it.work)?.name }
        val (series, single) =
            grouped.entries.partition { it.key != null && it.value.size > 1 }
        val standalone = single.flatMap { it.value }
        val groups = series
            .map { (name, members) -> AuthorGroup(name, readingOrder(members)) }
            .sortedByDescending { group ->
                group.books.maxOf { catalogue.score(it.work) }
            }
        if (standalone.isEmpty()) return groups
        return groups + AuthorGroup(
            null,
            standalone.sortedByDescending { catalogue.score(it.work) },
        )
    }

    private fun readingOrder(books: List<Book>): List<Book> {
        val order = catalogue.series(books.first().work)?.members.orEmpty()
        return books.sortedBy { book ->
            order.indexOf(book.work).takeIf { it >= 0 } ?: order.size
        }
    }

    fun popular(
        limit: Int = 20,
        tag: Int? = null,
        sort: TagSort = TagSort.Popular,
        hidden: Set<Int> = emptySet(),
        parts: List<Int> = emptyList(),
        era: IntRange? = null,
        shown: Set<TitleKey> = emptySet(),
    ): List<Book> {
        val picker = Picker(hidden = hidden, titles = shown.toMutableSet())
        val pool = limit * 6
        val depth = pool + hidden.size + shown.size
        val works = if (tag == null) {
            catalogue.popularWorks(depth)
        } else {
            catalogue.topWorks(catalogue.genreWorks(listOf(tag) + parts, era), depth)
        }
        val ordered = when (sort) {
            TagSort.Popular -> works

            TagSort.Rated -> works.sortedByDescending { work ->
                catalogue.popularityOf(work)?.let(::smoothedRating) ?: 0.0
            }
        }
        return ordered.asSequence()
            .mapNotNull(picker::accept)
            .take(pool)
            .toList()
            .sortedBy { !isLocalTitle(it.title, catalogue.language) }
            .take(limit)
    }

    private fun sharedWorks(tags: List<Tag>): IntArray {
        val lists = tags.map { catalogue.tagWorks(it.id) }.sortedBy { it.size }
        val others = lists.drop(1).map { it.sortedArray() }
        return lists.first()
            .filter { work -> others.all { it.binarySearch(work) >= 0 } }
            .toIntArray()
    }

    private fun withoutTags(works: IntArray, tags: List<Tag>): IntArray {
        val unwanted = tags.map { catalogue.tagWorks(it.id).sortedArray() }
        return works.filter { work -> unwanted.none { it.binarySearch(work) >= 0 } }
            .toIntArray()
    }

    fun wished(wish: Wish, limit: Int = 90): List<Book> {
        if (wish.tags.isEmpty()) return emptyList()
        val works = withoutTags(sharedWorks(wish.tags), wish.excluded)
        val picker = Picker()
        return catalogue.topWorks(works, limit * 6).mapNotNull(picker::accept).take(limit)
    }

    private fun distinct(
        books: List<Book>,
        limit: Int,
        seen: Set<TitleKey> = emptySet(),
    ) = books
        .filter { titleKey(it) !in seen && !it.isCompanion }
        .distinctBy(::titleKey)
        .take(limit)
}
