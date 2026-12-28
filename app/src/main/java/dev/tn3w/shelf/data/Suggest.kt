// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sqrt

// Which books to read next, from what the books of a reader have in common with others
// and few books share. The site and Shelf for desktop have the same in `recommend.rs`;
// both are checked by `recommend.json`, so change them together.

/** Little is known about other books, and every phone has these. */
internal const val DEPTH = 20_000
private const val SEEDS = 24
private const val CANDIDATES = 300

/** The weight of a tag that 3 % of the books have. */
private const val TELLING = 12.0
private val YOUNG = setOf("picture-book", "childrens", "middle-grade")

/** Categories of tags that say too little to be a reason. */
private val VAGUE = setOf("form", "audience", "accolade")

/** A book of the reader. Without a shelf it is only owned, and a rating of 0 is none. */
data class OwnBook(
    val work: Int,
    val shelf: Shelf? = null,
    val rating: Int = 0,
    val dismissed: Boolean = false,
    val time: Long = 0,
) {
    internal val liking
        get() = when {
            dismissed -> -0.6
            rating > 0 -> (rating - 2.5) / 2.5
            shelf == Shelf.Read -> 0.6
            shelf == Shelf.Reading -> 0.7
            shelf == Shelf.Want -> 0.4
            shelf == Shelf.Abandoned -> -0.4
            else -> 0.3
        }
}

/** A study guide or a set of several books is unfit. */
class Title(
    val work: Int,
    val title: String,
    val authors: List<Int>,
    val year: Int,
    val editions: Int,
    val tags: List<Int>,
    val isUnfit: Boolean,
)

/** The books of one language, by their place from the most to the least read. */
interface Source {
    val tags: List<Tag>
    val count: Int

    /** Ascending places of the books with a tag. */
    fun tagged(tag: Int): IntArray

    fun at(place: Int): Title?

    fun find(work: Int): Title?

    fun series(work: Int): Series?
}

sealed interface Because {
    /** The next book of a series after a book of the reader. */
    data class Next(val series: String, val after: Int) : Because

    /** Shares tags, the rarest first, with a book of the reader. */
    data class Alike(val to: Int, val tags: List<Tag>) : Because

    /** Shares the first tag with one and the second with the other of two books. */
    data class Joins(val both: List<Int>, val tags: List<Tag>) : Because
}

data class Suggestion(val work: Int, val reason: Because)

private class Tasted(
    val title: Title,
    val liking: Double,
    val tags: IntArray,
    val length: Double,
    val isYoung: Boolean,
    val isTrue: Boolean,
)

private class Fit(var score: Double, val best: Int, val second: Int?) {
    /** How much it is like a book that is already suggested. */
    var near = 0.0
}

private fun spaced(text: String) = tokenize(text).joinToString(" ", " ", " ")

private fun mainWords(title: String) = spaced(title.split(':', ';', '(', '/').first())

/** Books of the reader or suggested already, their other editions and authors. */
private class Taken {
    val works = mutableSetOf<Int>()
    private val authors = mutableSetOf<Int>()
    private val names = mutableSetOf<String>()

    fun add(title: Title) {
        works += title.work
        authors += title.authors
        names += mainWords(title.title)
    }

    operator fun contains(title: Title) = title.work in works ||
        title.authors.any { it in authors } || isNamed(title.title)

    private fun isNamed(title: String): Boolean {
        val main = mainWords(title)
        val words = spaced(title)
        fun String.isIn(whole: String) = ' ' in trim() && this in whole
        return main in names || names.any { it.isIn(words) || main.isIn(it) }
    }
}

/** The place of the first of the highest values. */
private fun highest(values: List<Double>) = values.indices.fold(0) { best, place ->
    if (values[place] > values[best]) place else best
}

/** Books of the same time are nearer the longer ago it is. */
private fun age(year: Int) = ln(max(2040 - year, 10).toDouble())

class Suggester(private val source: Source) {
    private val tags = source.tags
    private val count = minOf(source.count, DEPTH)
    private val lists by lazy {
        tags.indices.map { tag ->
            val places = source.tagged(tag)
            val end = places.binarySearch(count).let { if (it < 0) -it - 1 else it }
            places.copyOf(end)
        }
    }
    private val weights by lazy {
        tags.zip(lists) { tag, list ->
            if (list.isEmpty() || tag.category in VAGUE) {
                0.0
            } else {
                ln(count.toDouble() / list.size).let { it * it }
            }
        }
    }
    private val lengths by lazy {
        DoubleArray(count).also { sums -> tags.indices.forEach { addWeight(it, sums) } }
    }

    private fun addWeight(tag: Int, sums: DoubleArray) {
        for (place in lists[tag]) sums[place] += weights[tag]
    }

    private fun known(title: Title, liking: Double = 0.0): Tasted {
        val own = title.tags.sorted().toIntArray()
        val slugs = own.map { tags[it].slug }
        return Tasted(
            title,
            liking,
            own,
            length = sqrt(own.sumOf { weights[it] }),
            isYoung = slugs.any { it in YOUNG },
            isTrue = "nonfiction" in slugs && "fiction" !in slugs,
        )
    }

    /** The places of the books whose tags are most like those of any liked book. */
    private fun candidates(liked: List<Tasted>): List<Int> {
        val each = max(CANDIDATES / (liked.size + 1), 30)
        return liked.flatMap { book ->
            val shared = DoubleArray(count)
            book.tags.forEach { addWeight(it, shared) }
            val places = shared.indices.filter { shared[it] > 0 }
            for (place in places) shared[place] /= sqrt(lengths[place])
            places.sortedByDescending { shared[it] }.take(each)
        }.distinct().sorted()
    }

    private fun likeness(one: Tasted, other: Tasted): Double {
        val shared = one.tags.sumOf { if (it in other.tags) weights[it] else 0.0 }
        // One rare tag says more than many that everything has.
        val alike = shared / max(one.length * other.length, 1.0) * shared /
            (shared + TELLING)
        val years = when {
            one.title.year == 0 || other.title.year == 0 -> 0.7
            else -> exp(-0.4 * abs(age(one.title.year) - age(other.title.year)))
        }
        val audience = if (one.isYoung == other.isYoung) 1.0 else 0.3
        val truth = if (one.isTrue == other.isTrue) 1.0 else 0.6
        return alike * years * audience * truth
    }

    private fun fit(book: Tasted, liked: List<Tasted>, disliked: List<Tasted>): Fit {
        fun likeness(own: Tasted) = own.liking * likeness(own, book)
        val likes = liked.map(::likeness)
        val best = highest(likes)
        // A second book counts the more, the less it is like the first.
        val others = liked.mapIndexed { place, own ->
            val kinship = likeness(liked[best], own)
            if (place == best) 0.0 else likes[place] * max(1 - kinship, 0.0)
        }
        val second = highest(others)
        val dislike = disliked.maxOfOrNull(::likeness) ?: 0.0
        // Good books are printed again and again, while many read bad ones for a year.
        val editions = minOf(book.title.editions, 100)
        val quality = 0.2 + 0.8 * ln(1.0 + editions) / ln(101.0)
        val score = (likes[best] + 0.6 * others[second] - 0.5 * dislike) * quality
        return Fit(score, best, second.takeIf { others[it] > likes[best] / 4 })
    }

    /** The tags two books share, the rarest first. */
    private fun shared(one: Tasted, other: Tasted) = one.tags
        .filter { it in other.tags && weights[it] > 0 }
        .sortedByDescending { weights[it] }

    /** None if a book has nothing in common with the best one. */
    private fun reason(book: Tasted, best: Tasted, second: Tasted?): Because? {
        val shared = shared(book, best)
        val others = second?.let { shared(book, it) }.orEmpty()
        val one = shared.firstOrNull() ?: return null
        val other = others.firstOrNull()
        val isJoining = other != null && one !in others && other !in shared &&
            minOf(weights[one], weights[other]) > TELLING
        if (second != null && isJoining) {
            val both = listOf(best.title.work, second.title.work)
            return Because.Joins(both, listOf(tags[one], tags[other]))
        }
        return Because.Alike(best.title.work, shared.take(3).map(tags::get))
    }

    /** The first volume if the book is a later one. */
    private fun opening(title: Title): Title? {
        val series = source.series(title.work) ?: return title
        return series.members.firstOrNull()?.let(source::find)
    }

    /** The book after the last read one of a series. */
    private fun nextVolume(own: OwnBook, taken: Taken): Suggestion? {
        val isRead = own.shelf == Shelf.Read || own.shelf == Shelf.Reading
        if (!isRead || own.liking <= 0) return null
        val (series, volumes) = source.series(own.work) ?: return null
        val last = volumes.indexOfLast { it in taken.works }
        if (volumes.getOrNull(last) != own.work) return null
        val next = volumes.getOrNull(last + 1)?.let(source::find) ?: return null
        // Series of a publisher have books of many authors and no order.
        val isStory = volumes.mapNotNull(source::find)
            .all { title -> title.authors.any { it in next.authors } }
        if (next.isUnfit || !isStory) return null
        return Suggestion(next.work, Because.Next(series, own.work))
    }

    /** The best [limit] books, the best first. The order of [books] does not matter. */
    fun suggest(books: List<OwnBook>, limit: Int): List<Suggestion> {
        val taken = Taken()
        val own = books.mapNotNull { book ->
            source.find(book.work)?.let { book.copy(work = it.work) to it }
        }.sortedWith(compareBy({ -it.first.time }, { it.first.work }))
        own.forEach { (_, title) -> taken.add(title) }
        val suggestions = own.asSequence()
            .mapNotNull { (book) -> nextVolume(book, taken) }
            .take((limit + 3) / 4)
            .toMutableList()

        val likings = own.mapIndexed { place, (book, title) ->
            val recency = 0.5 + 0.5 * 0.5.pow(place / 20.0)
            book.liking * recency to title
        }.sortedByDescending { abs(it.first) }
        val (liked, disliked) = likings.partition { it.first > 0 }.toList().map { some ->
            some.take(SEEDS).map { (liking, title) -> known(title, abs(liking)) }
        }
        if (liked.isEmpty()) return suggestions
        val candidates = candidates(liked).mapNotNull(source::at)
            .filter { !it.isUnfit && it !in taken }
            .map(::known)
        val matches = candidates.map { fit(it, liked, disliked) }

        val used = IntArray(liked.size)
        while (suggestions.size < limit) {
            val least = used.min()
            val values = matches.map {
                val turn = 0.75.pow(used[it.best] - least)
                it.score * turn * (1 - 0.6 * minOf(it.near, 1.0))
            }
            val place = highest(values)
            val chosen = matches.getOrNull(place)?.takeIf { it.score > 0 } ?: break
            chosen.score = 0.0
            val title = opening(candidates[place].title)
            if (title == null || title.isUnfit || title in taken) continue
            val book = known(title)
            val second = chosen.second?.let(liked::get)
            val reason = reason(book, liked[chosen.best], second) ?: continue
            used[chosen.best]++
            taken.add(title)
            suggestions += Suggestion(title.work, reason)
            for ((match, other) in matches.zip(candidates)) {
                match.near = max(match.near, likeness(book, other))
            }
        }
        return suggestions
    }
}
