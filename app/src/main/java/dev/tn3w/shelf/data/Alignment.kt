// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import kotlinx.serialization.Serializable
import java.lang.Character.UnicodeScript
import java.text.Normalizer
import kotlin.math.abs

private val WORD = Regex("[\\p{L}\\p{M}\\p{N}]+(?:['’\u00AD][\\p{L}\\p{M}\\p{N}]+)*")
private val UNSPACED = setOf(
    UnicodeScript.HAN,
    UnicodeScript.HIRAGANA,
    UnicodeScript.KATAKANA,
    UnicodeScript.THAI,
    UnicodeScript.LAO,
    UnicodeScript.KHMER,
    UnicodeScript.MYANMAR,
)
private const val RUN = 3
private const val COMMON_RUN = 40
private const val BUCKET = 40
private const val MARGIN = 60
private const val SIMILAR = 0.6f
private const val DIFFERENT = -0.4f
private const val UNREAD_WORD = 0.1f
private const val EXTRA_WORD = 0.3f
private const val MIN_WORDS = 4
private const val MIN_SHARE = 0.3f
private const val MIN_PAGE_WORDS = 15
private const val MIN_PAGE_SHARE = 0.5f
private const val NEIGHBOURHOOD = 3
private const val USUAL_PACE = 65f
private const val LONGEST_STEP = 20_000L
private const val LONGEST_PAUSE = 5_000L
private val PLAUSIBLE_PACE = 0.4f..2.5f

class TextWord(val text: String, val at: Int)

class TimedWord(val text: String, val millis: Long)

@Serializable
data class Anchor(val at: Int, val millis: Long)

private fun plain(word: String) = Normalizer.normalize(word, Normalizer.Form.NFD)
    .lowercase().filter(Char::isLetterOrDigit)

private fun isUnspaced(word: String) =
    word.codePoints().anyMatch { UnicodeScript.of(it) in UNSPACED }

fun wordsOf(text: String): List<TextWord> = WORD.findAll(text).flatMap { match ->
    val word = match.value
    val start = match.range.first
    if (isUnspaced(word)) {
        word.indices.map { TextWord(plain(word[it].toString()), start + it) }
    } else {
        listOf(TextWord(plain(word), start))
    }
}.filter { it.text.isNotEmpty() }.toList()

private fun distance(first: String, second: String): Int {
    var row = IntArray(second.length + 1) { it }
    for (index in first.indices) {
        val next = IntArray(second.length + 1)
        next[0] = index + 1
        for (other in second.indices) {
            val changed = if (first[index] == second[other]) 0 else 1
            next[other + 1] =
                minOf(row[other] + changed, row[other + 1] + 1, next[other] + 1)
        }
        row = next
    }
    return row.last()
}

private fun similarity(first: String, second: String): Float {
    if (first == second) return 1f
    val longest = maxOf(first.length, second.length)
    val allowed = longest / 3
    if (longest - minOf(first.length, second.length) > allowed) return DIFFERENT
    return if (distance(first, second) <= allowed) SIMILAR else DIFFERENT
}

private fun matches(heard: List<String>, book: List<String>): List<Pair<Int, Int>> {
    val width = book.size + 1
    val scores = FloatArray((heard.size + 1) * width)
    var best = 0
    for (row in 1..heard.size) {
        for (column in 1..book.size) {
            val cell = row * width + column
            scores[cell] = maxOf(
                0f,
                scores[cell - width - 1] + similarity(heard[row - 1], book[column - 1]),
                scores[cell - width] - EXTRA_WORD,
                scores[cell - 1] - UNREAD_WORD,
            )
            if (scores[cell] > scores[best]) best = cell
        }
    }
    val pairs = mutableListOf<Pair<Int, Int>>()
    var cell = best
    while (scores[cell] > 0f) {
        val row = cell / width
        val column = cell % width
        val similarity = similarity(heard[row - 1], book[column - 1])
        if (scores[cell] == scores[cell - width - 1] + similarity) {
            if (similarity > 0) pairs += row - 1 to column - 1
            cell -= width + 1
        } else if (scores[cell] == scores[cell - 1] - UNREAD_WORD) {
            cell -= 1
        } else {
            cell -= width
        }
    }
    return supported(pairs.asReversed())
}

private fun supported(pairs: List<Pair<Int, Int>>) = pairs.filterIndexed { index, pair ->
    listOfNotNull(pairs.getOrNull(index - 1), pairs.getOrNull(index + 1)).any {
        abs(it.first - pair.first) <= NEIGHBOURHOOD &&
            abs(it.second - pair.second) <= NEIGHBOURHOOD
    }
}

fun increasing(anchors: List<Anchor>): List<Anchor> {
    val sorted = anchors.sortedWith(compareBy(Anchor::millis, Anchor::at))
    val previous = IntArray(sorted.size) { -1 }
    val ends = mutableListOf<Int>()
    for ((index, anchor) in sorted.withIndex()) {
        val found = ends.binarySearch { sorted[it].at.compareTo(anchor.at) }
        val length = if (found >= 0) found else -found - 1
        previous[index] = ends.getOrElse(length - 1) { -1 }
        if (length == ends.size) ends += index else ends[length] = index
    }
    return generateSequence(ends.lastOrNull()) { previous[it].takeIf { it >= 0 } }
        .map(sorted::get).toList().asReversed()
}

class Alignment(private val passages: List<Passage>) {
    private val starts = passages.runningFold(0) { at, passage ->
        at + passage.text.length
    }
    private val words = passages.flatMapIndexed { index, passage ->
        wordsOf(passage.text).map { TextWord(it.text, starts[index] + it.at) }
    }
    private val texts = words.map(TextWord::text)
    private val runs = HashMap<List<String>, MutableList<Int>>().also { runs ->
        texts.windowed(RUN).forEachIndexed { index, run ->
            runs.getOrPut(run, ::mutableListOf) += index
        }
    }

    val length = starts.last()

    fun match(heard: List<TimedWord>, anchors: List<Anchor>, near: Float): List<Anchor> {
        val first = heard.firstOrNull() ?: return emptyList()
        val spoken = heard.map(TimedWord::text)
        val expected = expectedAt(first.millis, increasing(anchors))
            ?: wordAt((near * length).toInt())
        return listOfNotNull(expected, located(spoken, expected)).distinct()
            .map { start -> matched(spoken, start) }
            .maxBy { it.size }
            .takeIf { it.size >= maxOf(MIN_WORDS.toFloat(), heard.size * MIN_SHARE) }
            .orEmpty()
            .map { (word, at) -> Anchor(words[at].at, heard[word].millis) }
            .let(::outermost)
    }

    fun find(printed: List<String>): Line? {
        val start = located(printed, expected = 0) ?: return null
        val pairs = matched(printed, start)
        val needed = maxOf(MIN_PAGE_WORDS.toFloat(), printed.size * MIN_PAGE_SHARE)
        if (pairs.size < needed) return null
        return lineOf(passageAt(words[pairs.first().second].at), start = 0, end = 0)
    }

    private fun matched(spoken: List<String>, start: Int): List<Pair<Int, Int>> {
        val from = (start - MARGIN).coerceIn(0, texts.size)
        val until = (start + 2 * spoken.size + MARGIN).coerceIn(from, texts.size)
        return matches(spoken, texts.subList(from, until))
            .map { (word, at) -> word to at + from }
    }

    private fun wordAt(at: Int): Int {
        val index = words.binarySearchBy(at) { it.at }
        return if (index >= 0) index else -index - 1
    }

    private fun expectedAt(millis: Long, path: List<Anchor>): Int? {
        val before = path.lastOrNull { it.millis <= millis }
        val anchor = before ?: path.firstOrNull() ?: return null
        val passed = minOf(millis - anchor.millis, LONGEST_STEP)
        return wordAt((anchor.at + passed / paceOf(path)).toInt().coerceAtLeast(0))
    }

    private fun located(spoken: List<String>, expected: Int): Int? {
        val votes = HashMap<Int, Float>()
        spoken.windowed(RUN).forEachIndexed { index, run ->
            val places = runs[run].orEmpty()
            if (places.size > COMMON_RUN) return@forEachIndexed
            for (place in places) {
                votes.merge((place - index) / BUCKET, 1f / places.size, Float::plus)
            }
        }
        val best = votes.keys.maxWithOrNull(
            compareBy<Int> { votes.getValue(it) + (votes[it + 1] ?: 0f) }
                .thenByDescending { abs(it * BUCKET - expected) },
        )
        return best?.let { (it * BUCKET).coerceAtLeast(0) }
    }

    private fun passageAt(at: Int): Int {
        val index = starts.binarySearch(at)
        return if (index >= 0) index else -index - 2
    }

    private fun outermost(anchors: List<Anchor>) = anchors.groupBy { passageAt(it.at) }
        .values.flatMap { listOf(it.first(), it.last()).distinct() }

    private fun paceOf(path: List<Anchor>): Float {
        val paces = path.zipWithNext { first, second ->
            val passed = second.millis - first.millis
            val characters = second.at - first.at
            (passed.toFloat() / characters)
                .takeIf { characters > 0 && passed < LONGEST_STEP }
        }.filterNotNull().sorted()
        return paces.getOrNull(paces.size / 2)?.coerceAtLeast(1f) ?: USUAL_PACE
    }

    fun lines(anchors: List<Anchor>): List<Line> {
        val path = increasing(anchors)
        val pace = paceOf(path)
        val lines = mutableListOf<Line>()
        for (index in passages.indices) {
            val (start, end) = spanOf(index, path, pace) ?: continue
            val earliest = lines.lastOrNull()?.millis ?: 0
            lines += lineOf(index, maxOf(start, earliest), maxOf(end, earliest))
        }
        return joined(lines)
    }

    private fun spanOf(index: Int, path: List<Anchor>, pace: Float): Pair<Long, Long>? {
        val from = starts[index]
        val until = starts[index + 1]
        val found = path.binarySearchBy(from) { it.at }
        val next = if (found >= 0) found else -found - 1
        val before = path.getOrNull(next - 1)
        val first = path.getOrNull(next) ?: return null
        if (first.at < until) {
            val last = path[lastBefore(path, next, until)]
            val start = first.millis - ((first.at - from) * pace).toLong()
            val end = last.millis + ((until - last.at) * pace).toLong()
            return maxOf(start, before?.millis ?: 0) to end
        }
        if (before == null) return null
        val passed = first.millis - before.millis
        val rate = passed.toFloat() / (first.at - before.at)
        if (rate / pace !in PLAUSIBLE_PACE) return null
        fun millisAt(at: Int) = before.millis + ((at - before.at) * rate).toLong()
        return millisAt(from) to millisAt(until)
    }

    private fun lastBefore(path: List<Anchor>, from: Int, until: Int): Int {
        var last = from
        while (last + 1 < path.size && path[last + 1].at < until) last++
        return last
    }

    private fun lineOf(index: Int, start: Long, end: Long): Line {
        val passage = passages[index]
        val share = starts[index].toFloat() / length
        return Line(start, end, passage.section, passage.offset, passage.text, share)
    }

    private fun joined(lines: List<Line>) = lines.mapIndexed { index, line ->
        val next = lines.getOrNull(index + 1)?.millis ?: return@mapIndexed line
        val pauses = next - line.end < LONGEST_PAUSE
        line.copy(end = if (pauses) next else line.end)
    }
}
