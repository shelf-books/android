// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import java.time.LocalDate
import kotlin.random.Random

private const val SHOWN_BOOKS = 3
private const val FEWEST_BOOKS = 2 * SHOWN_BOOKS
private const val LOVED_STARS = 4
private const val LOVED_BOOKS = 40
private const val FEWEST_SHARED_TAGS = 2
private const val SIMILAR_SHARE = 0.5

enum class Reason {
    Series,
    Author,
    Similar,
    Ready,
    Waiting,
}

data class NextBook(val saved: Saved, val reason: Reason, val loved: String = "")

private val Saved.authorKey
    get() = author.trim().lowercase()

private fun lovedAuthors(rated: List<Saved>) = rated
    .filter { it.authorKey.isNotEmpty() }
    .groupBy { it.authorKey }
    .filterValues { books -> books.map { it.rating }.average() >= LOVED_STARS }
    .keys

private fun areSimilar(left: Set<String>, right: Set<String>): Boolean {
    val shared = left.count(right::contains)
    val all = left.size + right.size - shared
    return shared >= FEWEST_SHARED_TAGS && shared >= SIMILAR_SHARE * all
}

suspend fun Books.nextBooks(
    saved: List<Saved>,
    readable: Set<Int>,
    day: LocalDate,
): List<List<NextBook>> {
    val read = saved.filter { it.isRead }.associateBy { it.work }
    val wanted = saved.filter { it.shelf == Shelf.Want && !it.isLent }
        .associateWith { volumesBefore(it.work) }
        .filterValues(read.keys::containsAll)
    if (wanted.size < FEWEST_BOOKS) return emptyList()
    val rated = saved.filter { it.shelf != Shelf.Want && it.rating > 0 }
    val authors = lovedAuthors(rated)
    val loved = rated.filter { it.isRead && it.rating >= LOVED_STARS }
        .sortedByDescending { it.finishedAt }
        .take(LOVED_BOOKS)
    val tags = tagsOf((wanted.keys + loved).map { it.work })
        .mapValues { (_, tags) -> tags.map { it.slug }.toSet() - BROAD_TAGS }

    fun reasoned(book: Saved, before: List<Int>): NextBook {
        val continues = before.isNotEmpty() && !isGivenUp(before.map(read::getValue))
        if (continues) return NextBook(book, Reason.Series)
        if (book.authorKey in authors) return NextBook(book, Reason.Author)
        val own = tags.getValue(book.work)
        loved.firstOrNull { areSimilar(own, tags.getValue(it.work)) }
            ?.let { return NextBook(book, Reason.Similar, it.title) }
        val isReady = book.work in readable
        return NextBook(book, if (isReady) Reason.Ready else Reason.Waiting)
    }

    return inThrees(mixed(wanted.map { (book, before) -> reasoned(book, before) }, day))
}

private fun mixed(books: List<NextBook>, day: LocalDate) = books
    .sortedBy { Random(31 * day.toEpochDay() + it.saved.work).nextInt() }
    .groupBy { it.reason }
    .values
    .flatMap { it.withIndex() }
    .sortedWith(compareBy({ it.index }, { it.value.reason }))
    .map { it.value }

private fun inThrees(books: List<NextBook>): List<List<NextBook>> {
    val remaining = books.toMutableList()
    return buildList {
        while (remaining.isNotEmpty()) {
            val varied = remaining.asSequence()
                .distinctBy { it.saved.authorKey.ifEmpty { it.saved.work } }
                .take(SHOWN_BOOKS)
            val three = (varied + remaining).distinct().take(SHOWN_BOOKS).toList()
            remaining.removeAll { book -> three.any { it === book } }
            add(three)
        }
    }
}
