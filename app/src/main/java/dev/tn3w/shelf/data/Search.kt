// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import java.text.Normalizer
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

private const val AUTHOR_LIMIT = 150
private const val POPULAR_AUTHOR_WORKS = 5000
private const val RERANK_DEPTH = 250
private const val PREFIX_EXPANSIONS = 12
private const val FUZZY_CANDIDATES = 60
private const val AUTHOR_FIELD = 0.85
private const val EXACT = 1.0
private const val PREFIX = 0.5
private const val PHRASE = 0.4
private const val LENGTH = 0.04
private const val COVERAGE = 0.4
private const val COMBO = 0.5
private const val AUTHOR = 1.0
private const val POPULARITY = 0.6
private const val ALTERNATE = 0.6
private const val COMPANION_PENALTY = 0.7
private const val SERIES_START = 0.9
private const val RELEVANCE_FLOOR = 0.45
private const val ANCHOR = 0.8
private const val LONG_COMPLETION = 0.9
private const val SHORT_COMPLETION = 0.75
private const val SPARSE_EXACT = 50
private const val SPARSE_COMPLETIONS = 20
private const val ONE_TYPO = 0.72
private const val TWO_TYPOS = 0.5
private const val RANK_POPULARITY = 0.35
private const val MAX_TOKEN_LENGTH = 24
val ARTICLES =
    setOf("the", "a", "an", "der", "die", "das", "le", "la", "les", "el", "los", "las")
private val ARTICLE = Regex("^(${ARTICLES.joinToString("|")}) ")
private val TITLE_BREAK = Regex("[:;(/]|\\s[-–—]\\s")
private val HANGUL = '\uac00'..'\ud7a3'
private val CYRILLIC = '\u0400'..'\u04ff'
private val TELUGU = '\u0c00'..'\u0c7f'
private val DEVANAGARI = '\u0900'..'\u097f'
private val GREEK = listOf('\u0370'..'\u03ff', '\u1f00'..'\u1fff')
private val HEBREW = '\u05d0'..'\u05ea'
private val ARABIC = '\u0620'..'\u06d3'
private val MARKS = listOf(
    '\u0300'..'\u036f',
    '\u0591'..'\u05c7',
    '\u0640'..'\u0640',
    '\u064b'..'\u065f',
    '\u0670'..'\u0670',
)
private val ARABIC_FOLD = mapOf(
    'أ' to 'ا',
    'إ' to 'ا',
    'آ' to 'ا',
    'ٱ' to 'ا',
    'ى' to 'ي',
    'ة' to 'ه',
)
private val KANA = listOf('\u3040'..'\u30ff', '\u31f0'..'\u31ff', '\uff66'..'\uff9f')
private val KANJI = listOf('\u3400'..'\u4dbf', '\u4e00'..'\u9fff', '\uf900'..'\ufaff')
private val FULLWIDTH = '\uff01'..'\uff5e'
private const val FULLWIDTH_OFFSET = 0xfee0
private const val SHARP_S = "ßẞ"

private val FOLD = buildMap {
    listOf(
        "áàâäãåąÁÀÂÄÃÅĄ" to 'a',
        "éèêëęěÉÈÊËĘĚ" to 'e',
        "íìîïÍÌÎÏ" to 'i',
        "óòôöõøÓÒÔÖÕØ" to 'o',
        "úùûüůÚÙÛÜŮ" to 'u',
        "ñńňÑŃŇ" to 'n',
        "çćčÇĆČ" to 'c',
        "ýÿÝ" to 'y',
        "ßẞšśŠŚșȘşŞ" to 's',
        "žźżŽŹŻ" to 'z',
        "łľĺŁĽĹ" to 'l',
        "řŕŘŔ" to 'r',
        "ďĎđĐ" to 'd',
        "ťŤțȚţŢ" to 't',
        "āĀăĂæÆ" to 'a',
        "ēėĒĖ" to 'e',
        "īįĪĮıİ" to 'i',
        "ūųŪŲűŰ" to 'u',
        "ģĢğĞ" to 'g',
        "ķĶ" to 'k',
        "ļĻ" to 'l',
        "ņŅ" to 'n',
        "ŗŖ" to 'r',
        "ōŌőŐ" to 'o',
    )
        .forEach { (characters, replacement) ->
            characters.forEach { put(it, replacement) }
        }
}

private fun isCjk(character: Char) = character >= KANA.first().first &&
    (KANJI.any { character in it } || (character != '・' && KANA.any { character in it }))

private fun isIgnored(character: Char) =
    character == '\'' || character == '’' || MARKS.any { character in it }

private fun foldGreek(character: Char): Char? {
    val base = Normalizer.normalize(character.toString(), Normalizer.Form.NFD).first()
    val lowered = base.lowercaseChar().takeIf { it.isLetter() } ?: return null
    return if (lowered == 'ς') 'σ' else lowered
}

private fun foldCharacter(character: Char): Char? {
    val narrow = if (character in FULLWIDTH) character - FULLWIDTH_OFFSET else character
    val lowered = if (narrow.code < 128) narrow.lowercaseChar() else narrow
    if (lowered.code < 128 && lowered.isLetterOrDigit()) return lowered
    if (character in HANGUL || character in TELUGU || character in DEVANAGARI) {
        return character
    }
    if (character in CYRILLIC) {
        return character.lowercaseChar().takeIf { it != 'ё' } ?: 'е'
    }
    if (GREEK.any { character in it }) return foldGreek(character)
    if (character in ARABIC || character in HEBREW) {
        return ARABIC_FOLD[character] ?: character
    }
    return FOLD[character]
}

private fun List<String>.startWordsOf(name: String): Boolean {
    val words = tokenize(name)
    return all { start -> words.any { it.startsWith(start) } }
}

private fun List<String>.abbreviates(name: String): Boolean {
    val words = tokenize(name)
    if (size < 2 || words.isEmpty() || !words.last().startsWith(last())) return false
    val given = dropLast(1)
    val known = words.dropLast(1)
    if (given.singleOrNull() == known.joinToString("") { it.take(1) }) return true
    return given.size == known.size && given.any { it.length == 1 } &&
        given.zip(known).all { (typed, word) ->
            typed.startsWith(word) || word.startsWith(typed)
        }
}

fun tokenize(text: String): List<String> {
    val tokens = mutableListOf<String>()
    val word = StringBuilder()
    val run = StringBuilder()
    fun pushWord() {
        if (word.isNotEmpty()) tokens += word.toString()
        word.clear()
    }
    fun pushBigrams() {
        if (run.isEmpty()) return
        if (run.length == 1) tokens += run.toString()
        (0 until run.length - 1).mapTo(tokens) { run.substring(it, it + 2) }
        run.clear()
    }
    for (character in text) {
        if (isIgnored(character)) continue
        if (isCjk(character)) {
            pushWord()
            run.append(character)
            continue
        }
        pushBigrams()
        val folded = foldCharacter(character)
        if (folded == null) {
            pushWord()
            continue
        }
        word.append(folded)
        if (character in SHARP_S) word.append('s')
        if (word.length >= MAX_TOKEN_LENGTH) pushWord()
    }
    pushBigrams()
    pushWord()
    return tokens
}

internal class TermMatch(
    val text: String,
    val weight: Double,
    val completion: Boolean = false,
)

class Lookup internal constructor(
    val tokens: List<String>,
    internal val matches: List<List<TermMatch>>,
)

private class TokenScores(
    val token: String,
    val scores: Map<Int, Double>,
    val terms: Map<Int, String>,
    val idf: Double,
)

fun withoutArticle(text: String) = text.replaceFirst(ARTICLE, "")

fun mainTitle(title: String) = title.split(TITLE_BREAK).first()

fun titleParts(title: String, author: String): List<String> {
    val parts = title.split(TITLE_BREAK).filter { tokenize(it).isNotEmpty() }
    return if (surname(author).isEmpty()) parts.take(1) else parts
}

fun Book.isNamed(name: String, by: String): Boolean {
    val surname = surname(by)
    val titles = listOf(title, alternate).map { tokenize(mainTitle(it)) }
    return tokenize(name) in titles &&
        (surname.isEmpty() || authors.any { surname in tokenize(it.name) })
}

fun editDistance(left: String, right: String, limit: Int): Int {
    if (abs(left.length - right.length) > limit) return limit + 1
    var beforePrevious: IntArray? = null
    var previous = IntArray(right.length + 1) { it }
    for (i in 1..left.length) {
        val current = IntArray(right.length + 1).also { it[0] = i }
        for (j in 1..right.length) {
            val cost = if (left[i - 1] == right[j - 1]) 0 else 1
            current[j] =
                minOf(previous[j] + 1, current[j - 1] + 1, previous[j - 1] + cost)
            val swapped = i > 1 && j > 1 && left[i - 1] == right[j - 2] &&
                left[i - 2] == right[j - 1]
            if (swapped && beforePrevious != null) {
                current[j] = min(current[j], beforePrevious[j - 2] + 1)
            }
        }
        if (current.min() > limit) return limit + 1
        beforePrevious = previous
        previous = current
    }
    return previous.last()
}

fun allowedTypos(token: String) = when {
    token.length <= 3 -> 0
    token.length <= 6 -> 1
    else -> 2
}

private fun transpositions(token: String) = (0 until token.length - 1).map {
    token.substring(0, it) + token[it + 1] + token[it] + token.substring(it + 2)
}

private fun trigrams(term: String) = "$$term$".windowed(3)

class Searcher(private val catalogue: Catalogue) {
    private val segments = catalogue.segments
    private val total = catalogue.ranks?.works ?: catalogue.workCount
    private val popularAuthors by lazy {
        catalogue.popularWorks(POPULAR_AUTHOR_WORKS)
            .mapNotNull(catalogue::firstAuthor)
            .distinctBy { it.number }
    }

    private fun fuzzyTerms(token: String): List<Pair<String, Int>> {
        val limit = allowedTypos(token)
        if (limit == 0) return emptyList()
        val needed = max(1, trigrams(token).size - 3 * limit)
        val variants = listOf(token) + transpositions(token)
        val texts = segments.flatMap { segment ->
            val hits = mutableMapOf<Int, Int>()
            for (variant in variants) {
                val variantHits = mutableMapOf<Int, Int>()
                trigrams(variant).toSet().forEach { gram ->
                    segment.gramTerms(gram).forEach {
                        variantHits.merge(it, 1, Int::plus)
                    }
                }
                variantHits.forEach { (term, count) -> hits.merge(term, count, ::max) }
            }
            hits
                .filterValues { it >= needed }
                .entries
                .sortedByDescending { it.value }
                .take(FUZZY_CANDIDATES)
                .map { segment.termById(it.key).text }
        }
        return texts.distinct().mapNotNull { text ->
            val distance = editDistance(token, text, limit)
            if (text == token || distance > limit) null else text to distance
        }
    }

    fun frequency(text: String) = catalogue.ranks?.frequency(text)?.takeIf { it > 0 }
        ?: segments.sumOf { it.term(text)?.frequency ?: 0 }

    private fun completions(prefix: String) = segments
        .flatMap { segment ->
            segment.completions(prefix, PREFIX_EXPANSIONS).map { it.text }
        }
        .distinct()
        .sortedByDescending(::frequency)
        .take(PREFIX_EXPANSIONS)

    private fun termMatches(token: String, isLast: Boolean): List<TermMatch> {
        val matches = mutableListOf<TermMatch>()
        val exactFrequency = exactFrequency(token)
        if (exactFrequency > 0) matches += TermMatch(token, 1.0)
        var completionFrequency = 0
        if (isLast && token.length >= 2) {
            val weight = if (token.length >= 4) LONG_COMPLETION else SHORT_COMPLETION
            completions(token).forEach {
                completionFrequency += frequency(it)
                matches += TermMatch(it, weight, completion = true)
            }
        }
        val sparse = exactFrequency < SPARSE_EXACT &&
            (completionFrequency < SPARSE_COMPLETIONS || exactFrequency == 0)
        if (!sparse) return matches
        fuzzyTerms(token).forEach { (text, distance) ->
            matches += TermMatch(text, if (distance == 1) ONE_TYPO else TWO_TYPOS)
        }
        return matches
    }

    private fun tokenScores(token: String, matches: List<TermMatch>): TokenScores {
        val scores = HashMap<Int, Double>()
        val matched = HashMap<Int, String>()
        fun offer(work: Int, value: Double, text: String) {
            if (value <= (scores[work] ?: 0.0)) return
            scores[work] = value
            matched[work] = text
        }
        var authors = 0
        for (match in matches) {
            for (segment in segments) {
                val term = segment.term(match.text) ?: continue
                catalogue.visibleWorks(segment, term.titleWorks).forEach {
                    offer(it, match.weight, match.text)
                }
                for (slot in term.authorSlots) {
                    if (authors++ >= AUTHOR_LIMIT) break
                    catalogue.visibleWorks(segment, segment.author(slot).works).forEach {
                        offer(it, match.weight * AUTHOR_FIELD, match.text)
                    }
                }
            }
        }
        val documents = max(scores.size, matches.sumOf { frequency(it.text) })
        val idf = ln((total + 1.0) / (min(documents, total) + 1)) + 1.0
        return TokenScores(token, scores, matched, idf)
    }

    private fun candidates(perToken: List<TokenScores>): Map<Int, Double> {
        val totalIdf = perToken.sumOf { it.idf }
        val works = perToken.flatMapTo(HashSet()) { it.scores.keys }
        val scored = works.associateWith { work ->
            var matched = 0
            var anchors = 0
            var text = 0.0
            for (entry in perToken) {
                val value = entry.scores[work] ?: continue
                matched++
                if (value >= ANCHOR) anchors++
                text += value * entry.idf
            }
            if (anchors == 0 && matched < perToken.size) return@associateWith 0.0
            val coverage = matched.toDouble() / perToken.size
            text / totalIdf * coverage * coverage
        }
        return scored.filterValues { it > 0.0 }
    }

    private fun seriesNameOf(book: Book) =
        catalogue.series(book.work)?.let { tokenize(it.name).joinToString(" ") }

    private fun seriesStart(books: List<Book>, query: String): Book? {
        val starts = books
            .filter { catalogue.series(it.work)?.members?.firstOrNull() == it.work }
            .sortedByDescending { catalogue.popularity(it.work) }
        val named = starts.firstOrNull { seriesNameOf(it) == query } ?: return null
        val author = named.authors.firstOrNull()
        return starts.first {
            val name = seriesNameOf(it).orEmpty()
            name == query ||
                (name.startsWith("$query ") && it.authors.firstOrNull() == author)
        }
    }

    private fun exactFrequency(token: String) =
        segments.sumOf { it.term(token)?.frequency ?: 0 }

    private fun queryOf(book: Book, perToken: List<TokenScores>) =
        perToken.map { it.terms[book.work] ?: it.token }

    private fun names(book: Book, title: String, perToken: List<TokenScores>): Boolean {
        val words = tokenize(title).filter { it !in ARTICLES }
        return words.isNotEmpty() && queryOf(book, perToken).containsAll(words)
    }

    private fun withoutCompanions(
        ranked: List<Pair<Book, Double>>,
        perToken: List<TokenScores>,
    ): List<Pair<Book, Double>> {
        val wantsCompanion = isCompanion(perToken.joinToString(" ") { it.token })
        val knownItem = !wantsCompanion && ranked.any { (book) ->
            !book.isCompanion && names(book, mainTitle(book.title), perToken)
        }
        if (!knownItem) return ranked
        return ranked.filter { (book) ->
            !book.isCompanion || names(book, "${book.title} ${book.subtitle}", perToken)
        }
    }

    private fun bonus(
        book: Book,
        perToken: List<TokenScores>,
        namesATitle: Boolean,
    ): Double {
        val query = queryOf(book, perToken)
        val confidence = perToken.sumOf { it.scores[book.work] ?: 0.0 } / perToken.size
        val lastToken = perToken.last().token
        val completing = query.last() != lastToken &&
            (query.last().startsWith(lastToken) || lastToken.startsWith(query.last()))
        val joinedQuery = query.joinToString(" ")
        val labelled = catalogue.series(book.work)?.let {
            "${it.name} ${book.title}"
        }.orEmpty()
        val bestTitle =
            listOf(book.title to 1.0, book.alternate to ALTERNATE, labelled to ALTERNATE)
                .filter { it.first.isNotEmpty() }
                .maxOfOrNull { (text, discount) ->
                    titleValue(text, book.subtitle, query, joinedQuery, completing) *
                        discount
                }
                ?.coerceAtLeast(0.0) ?: 0.0
        val words = tokenize("$labelled ${book.title} ${book.subtitle} ${book.alternate}")
            .toSet()
        val authorTokens = book.authors.flatMap { tokenize(it.name) }.toSet()
        val titleHits = query.count { it in words }
        val authorHits = query.count { it in authorTokens }
        var bonus = bestTitle * confidence
        bonus += COVERAGE * min(1.0, (titleHits + authorHits).toDouble() / query.size)
        if (titleHits in 1 until query.size && query.size <= titleHits + authorHits) {
            bonus += COMBO
        }
        val isOtherWord = completing && exactFrequency(lastToken) >= SPARSE_EXACT
        val namesTheAuthor = authorHits == query.size && titleHits < query.size
        if (namesTheAuthor && !namesATitle && !isOtherWord) bonus += AUTHOR * confidence
        return bonus
    }

    private fun titleValue(
        title: String,
        subtitle: String,
        query: List<String>,
        joinedQuery: String,
        completing: Boolean,
    ): Double {
        val joined = tokenize(title).joinToString(" ")
        val full = tokenize("$title $subtitle").joinToString(" ")
        val main = tokenize(mainTitle(title))
        val titles = setOf(withoutArticle(joined), withoutArticle(main.joinToString(" ")))
        val value = when {
            withoutArticle(joinedQuery) in titles && !completing -> EXACT
            joined.startsWith(joinedQuery) -> PREFIX
            " $joinedQuery " in " $full " -> PHRASE
            else -> 0.0
        }
        return value - min(LENGTH * max(0, main.size - query.size), 0.3)
    }

    fun matches(word: String, prefix: Boolean = false) =
        tokenScores(word, termMatches(word, prefix)).scores

    fun lookup(query: String, job: Job? = null): Lookup {
        val tokens = tokenize(query)
        return Lookup(
            tokens,
            tokens.mapIndexed { position, token ->
                job?.ensureActive()
                termMatches(token, position == tokens.lastIndex)
            },
        )
    }

    fun search(query: String, limit: Int = 30) = search(lookup(query), limit)

    private fun SearchFilter.accepts(work: Int): Boolean {
        if (!narrows) return true
        val facts = catalogue.facts(work) ?: return false
        return (tag == null || tag in facts.tags) && (era == null || facts.year in era)
    }

    fun search(
        lookup: Lookup,
        limit: Int = 30,
        job: Job? = null,
        filter: SearchFilter = SearchFilter(),
    ): List<Book> {
        val tokens = lookup.tokens
        if (tokens.isEmpty()) return emptyList()
        val perToken = tokens.zip(lookup.matches) { token, matches ->
            job?.ensureActive()
            tokenScores(token, matches)
        }
        val scored = candidates(perToken)
        job?.ensureActive()
        val popularity = HashMap<Int, Double>()
        fun popularityOf(work: Int) =
            popularity.getOrPut(work) { catalogue.popularity(work) }
        val head = scored
            .map { (work, score) -> work to score + RANK_POPULARITY * popularityOf(work) }
            .sortedByDescending { it.second }
            .asSequence()
            .map { it.first }
            .filter { filter.accepts(it) }
            .take(RERANK_DEPTH)
            .toList()
        val joined = tokens.joinToString(" ")
        val books = head.mapNotNull(catalogue::book)
        fun titleOf(book: Book) = tokenize(mainTitle(book.title)).joinToString(" ")
        val namesASeries = books.any { seriesNameOf(it) == joined }
        fun isAboutTheSeries(book: Book) = namesASeries &&
            withoutArticle(titleOf(book)) == withoutArticle(joined) &&
            seriesNameOf(book) != joined
        val start = seriesStart(books, joined)
        val namesATitle = start != null && titleOf(start) == joined
        val ranked = books
            .map { book ->
                job?.ensureActive()
                val matched =
                    perToken.count { it.scores.containsKey(book.work) }.toDouble() /
                        perToken.size
                val boost =
                    (RANK_POPULARITY + POPULARITY) * popularityOf(book.work) * matched
                val companion = book.isCompanion || isAboutTheSeries(book)
                val penalty = if (companion) COMPANION_PENALTY else 0.0
                val startBonus = if (book.work == start?.work) SERIES_START else 0.0
                book to scored.getValue(book.work) +
                    bonus(book, perToken, namesATitle) + boost + startBonus - penalty
            }
            .sortedByDescending { it.second }
            .let { withoutCompanions(it, perToken) }
        val best = ranked.firstOrNull()?.second ?: 0.0
        return ranked
            .filter { it.second >= RELEVANCE_FLOOR * best }
            .take(limit)
            .map { it.first }
            .sorted(filter.sort)
    }

    fun find(title: String, author: String) =
        titleParts(title, author).firstNotNullOfOrNull { part ->
            val query = "${tokenize(part).joinToString(" ")} $author"
            search(query, 5).firstOrNull { it.isNamed(part, author) }
        }

    private fun completes(word: String, last: String): Boolean {
        if (word == last) return false
        return word.startsWith(last) ||
            (last.length >= 3 && editDistance(word, last, 1) <= 1)
    }

    fun complete(
        lookup: Lookup,
        books: List<Book> = emptyList(),
        limit: Int = 3,
    ): List<String> {
        val last = lookup.tokens.lastOrNull()?.takeIf { it.length >= 2 }
            ?: return emptyList()
        val head = lookup.tokens.dropLast(1)
        val matches = lookup.matches.last()
        val whole = matches.any { it.text == last && !it.completion }
        val terms = if (whole) {
            emptyList()
        } else {
            matches.filter { it.completion }.ifEmpty {
                matches.filter { !it.completion }.sortedByDescending { it.weight }
            }
        }
        val fromResults = books
            .map { tokenize(it.title) }
            .filter { head.isNotEmpty() && it.containsAll(head) }
            .flatMap { words -> words.filter { completes(it, last) } }
        return (fromResults + terms.map { it.text })
            .distinct()
            .take(limit)
            .map { (head + it).joinToString(" ") }
    }

    private fun Lookup.mayName(series: String): Boolean {
        val words = tokenize(series)
        return tokens.zip(matches).all { (token, options) ->
            val misspelled = options.none { it.text == token }
            words.any { word ->
                word.startsWith(token) ||
                    (misspelled && options.any { it.text == word })
            }
        }
    }

    fun series(lookup: Lookup, books: List<Book>, limit: Int = 2): List<SeriesBooks> {
        val query = lookup.tokens.joinToString(" ")
        if (query.length < 2 || ARTICLES.containsAll(lookup.tokens)) return emptyList()
        fun isExact(name: String) =
            withoutArticle(tokenize(name).joinToString(" ")) == withoutArticle(query)

        val similar = books.mapNotNull { catalogue.series(it.work) }
            .distinct()
            .filter { lookup.mayName(it.name) }
        val named = similar.filter { lookup.tokens.startWordsOf(it.name) }
        val found = named.ifEmpty { similar }
            .map { SeriesBooks(it.name, catalogue.books(it.members)) }
            .filter { it.books.size > 1 }
            .distinct()
        val separate = found.sortedByDescending { it.books.size }
            .fold(emptyList<SeriesBooks>()) { kept, next ->
                if (kept.any { it.sharesBooksWith(next) }) kept else kept + next
            }
        return found.filter(separate::contains).sortedBy { !isExact(it.name) }.take(limit)
    }

    private fun SeriesBooks.sharesBooksWith(other: SeriesBooks) =
        books.any { book -> other.books.any { it.work == book.work } }

    private fun bestPopularity(segment: Segment, author: AuthorRecord) = catalogue
        .visibleWorks(segment, author.works)
        .maxOfOrNull(catalogue::popularity) ?: 0.0

    fun authors(lookup: Lookup, limit: Int = 3, job: Job? = null): List<Author> {
        if (lookup.tokens.isEmpty()) return emptyList()
        val hasInitials = lookup.tokens.any { it.length == 1 }
        val popular = popularAuthors.takeIf { hasInitials }.orEmpty()
            .filter { lookup.tokens.startWordsOf(it.name) }
        val found = popular + authorsByWords(lookup, limit, job)
        val named = found.any { lookup.tokens.startWordsOf(it.name) }
        val abbreviated = if (named) emptyList() else authorsByInitials(lookup, job)
        return (abbreviated + found).distinctBy { it.number }.take(limit)
    }

    private fun authorsByInitials(lookup: Lookup, job: Job?): List<Author> {
        if (lookup.tokens.size < 2) return emptyList()
        val surname = Lookup(lookup.tokens.takeLast(1), lookup.matches.takeLast(1))
        return authorsByWords(surname, Int.MAX_VALUE, job)
            .filter { lookup.tokens.abbreviates(it.name) }
    }

    private fun authorsByWords(lookup: Lookup, limit: Int, job: Job?): List<Author> {
        val (initials, words) = lookup.tokens.indices.partition {
            lookup.tokens[it].length == 1 &&
                lookup.tokens.any { token -> token.length > 1 }
        }
        val perToken = words.map(lookup.matches::get).map { tokenMatches ->
            val texts = tokenMatches.map { it.text }
            segments
                .flatMap { segment ->
                    job?.ensureActive()
                    texts.flatMap { text ->
                        val slots = segment.term(text)?.authorSlots ?: IntArray(0)
                        slots.take(AUTHOR_LIMIT).map(segment::author)
                            .map { it to bestPopularity(segment, it) }
                    }
                }
                .associateBy { it.first.number }
        }
        val common =
            perToken.map { it.keys }.reduce { left, right -> left intersect right }
        return common
            .mapNotNull { perToken.first()[it] }
            .filter { (author) ->
                initials.map(lookup.tokens::get).startWordsOf(author.name)
            }
            .sortedByDescending { it.second }
            .take(limit)
            .map { (author) -> Author(author.number, author.name) }
    }
}
