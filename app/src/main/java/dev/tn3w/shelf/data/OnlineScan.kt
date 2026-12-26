// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import bid.shlf.bookinfo.BookInfoException
import kotlinx.coroutines.runBlocking

private const val PAUSE_MILLIS = 1500L
private const val MIN_WORD = 3
private const val QUERY_WORDS = 8
private const val MIN_CONFIDENCE = 0.6f
private const val SAME_WORD = 0.75
private const val SAME_TEXT = 0.6

class OnlineScanner(
    private val books: OnlineBooks,
    private val now: () -> Long = System::currentTimeMillis,
    private val onAnswer: (reachable: Boolean) -> Unit = {},
    private val read: (Gray) -> List<TextLine>,
) : CoverScanner {
    private val barcodes = BarcodeReader()
    private val asked = mutableSetOf<Any>()
    private var previous = emptySet<String>()
    private var askedAt = 0L

    @Volatile
    private var found: Book? = null

    override fun book(work: Int) = found?.takeIf { it.work == work }

    override fun next(frame: Gray, tapped: Boolean): Step {
        val isbn = barcodes.isbn(frame)
        if (isbn != null) return step(ask(isbn, tapped) { books.bookOfIsbn(isbn) })
        val lines = read(frame)
        val words = coverWords(lines)
        val steady = isSameText(words, previous)
        previous = words.toSet()
        if (words.isEmpty() || !(tapped || steady)) return step(null)
        val query = words.take(QUERY_WORDS).joinToString(" ")
        val book = ask(words.toSet(), tapped) {
            books.candidates(query).firstOrNull { it.isOn(words) }
        }
        return step(book, lines)
    }

    private fun step(book: Book?, lines: List<TextLine> = emptyList()): Step {
        if (book == null) return Step(null, emptyList())
        found = book
        return Step(book.work, lines.filter { book.isPartlyOn(it) }.flatMap { it.dots })
    }

    private fun ask(key: Any, tapped: Boolean, find: suspend () -> Book?): Book? {
        val pausing = now() - askedAt < PAUSE_MILLIS
        if (pausing || (!tapped && key in asked)) return null
        askedAt = now()
        return try {
            runBlocking { find() }.also {
                asked += key
                onAnswer(true)
            }
        } catch (_: BookInfoException) {
            onAnswer(false)
            null
        }
    }
}

private fun wordsOf(line: TextLine) = withoutStopPhrases(
    tokenize(line.text.replace(LETTER_GAP, "")),
).filter { it.length >= MIN_WORD || !it.first().isAscii() }

private fun Char.isAscii() = code < 128

private fun coverWords(lines: List<TextLine>) = lines
    .filter { it.confidence >= MIN_CONFIDENCE }
    .sortedByDescending { it.height }
    .flatMap(::wordsOf)
    .distinct()

private fun isSameText(words: List<String>, previous: Set<String>) =
    words.count(previous::contains) >= SAME_TEXT * maxOf(words.size, previous.size)

private fun List<String>.show(word: String) = any { wordLikeness(it, word) >= SAME_WORD }

private val Book.titleWords
    get() = tokenize(mainTitle(title)).filter { it.length >= MIN_WORD && it !in ARTICLES }

internal fun Book.isOn(cover: List<String>): Boolean {
    val title = titleWords.ifEmpty { tokenize(title) }
    val surnames = authors.map { surname(it.name) }.filter { it.isNotEmpty() }
    return title.all(cover::show) && surnames.any(cover::show)
}

private fun Book.isPartlyOn(line: TextLine): Boolean {
    val own = titleWords + authors.flatMap { tokenize(it.name) }
    return wordsOf(line).any(own::show)
}
