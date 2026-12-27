// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import kotlinx.serialization.Serializable
import java.text.BreakIterator
import java.text.Normalizer
import java.util.Locale

private val REVIEW_DAYS = listOf(1, 3, 7, 21, 60)
private val SENTENCE_END = Regex(
    "[.!?…]+[”“\"’‘'»«)]*\\s+(?=\\P{Ll})|[。！？।۔؟]+[”’」』）]*\\s*",
)
private val SHORT_FORM = Regex("\\b(\\p{L}|\\d{1,2})\\.$")
private const val MOST_PARTS = 5
private val DOTLESS_I = setOf("tr", "az")
private const val ANKI_HEADER =
    "#separator:Comma\n#html:true\n#columns:Word,Sentence,Definition,Book\n"

@Serializable
data class SavedWord(
    val word: String,
    val language: String,
    val sentence: String = "",
    val definition: String = "",
    val work: Int = 0,
    val title: String = "",
    val added: Long = 0,
    val updated: Long = 0,
    val step: Int = 0,
    val dueDay: Long = 0,
    val removed: Boolean = false,
) {
    val key get() = wordKey(word, language)
}

private fun wordKey(word: String, language: String): String {
    val locale = Locale.forLanguageTag(language)
        .takeIf { it.language in DOTLESS_I } ?: Locale.ROOT
    val plain = Normalizer.normalize(word, Normalizer.Form.NFC)
        .replace("\u00AD", "")
        .replace('’', '\'')
    return "$language:${plain.lowercase(locale)}"
}

fun SavedWord.reviewed(knewIt: Boolean, today: Long): SavedWord {
    val next = if (knewIt) (step + 1).coerceIn(1, REVIEW_DAYS.size) else 1
    return copy(step = next, dueDay = today + REVIEW_DAYS[next - 1])
}

// Older versions could save two spellings of a word that now share a key.
internal fun List<SavedWord>.kept() = filterNot { it.removed }
    .sortedByDescending { it.added }
    .distinctBy { it.key }

fun List<SavedWord>.due(today: Long) =
    filter { it.dueDay <= today }.sortedWith(compareBy({ it.dueDay }, { it.added }))

data class WordMark(val word: String, val range: IntRange)

class LearningWords(saved: List<SavedWord>, private val language: String) {
    private val words = saved
        .filter { it.language == language && it.step < REVIEW_DAYS.size }
        .associate { it.key to it.word }

    // Saved words like "arc-en-ciel" or "青苔" can span several breaks.
    fun marksIn(text: String): List<WordMark> {
        if (words.isEmpty()) return emptyList()
        val iterator = BreakIterator.getWordInstance(Locale.forLanguageTag(language))
        iterator.setText(text)
        val breaks = generateSequence(iterator.first()) {
            iterator.next().takeIf { it != BreakIterator.DONE }
        }
        return breaks.windowed(MOST_PARTS + 1, partialWindows = true)
            .filter { text.getOrNull(it.first())?.isLetterOrDigit() == true }
            .mapNotNull { mark(text, it.first(), it.drop(1)) }
            .toList()
    }

    private fun mark(text: String, start: Int, ends: List<Int>) =
        ends.asReversed().firstNotNullOfOrNull { end ->
            words[wordKey(text.substring(start, end), language)]
                ?.let { WordMark(it, start until end) }
        }
}

fun List<SavedWord>.matching(query: String) = filter { word ->
    listOf(word.word, word.sentence, word.title)
        .any { it.contains(query.trim(), ignoreCase = true) }
}

internal fun List<SavedWord>.with(word: SavedWord) = filter { it.key != word.key } + word

internal fun SavedWord.forgotten() = SavedWord(word, language, removed = true)

internal fun syncedWords(own: List<SavedWord>, peer: List<SavedWord>) =
    (own + peer).groupBy { it.key }.values.map { same -> same.maxBy { it.updated } }

internal fun restoredWords(own: List<SavedWord>, backup: List<SavedWord>) =
    (own + backup).groupBy { it.key }.values.map { same ->
        same.filterNot { it.removed }.ifEmpty { same }.maxBy { it.updated }
    }

fun sentenceAround(pages: List<PageText>, start: Int): String {
    val paragraphs =
        pages.flatMap { page -> page.paragraphStarts.map { page.start + it } }
    val from = paragraphs.lastOrNull { it <= start } ?: 0
    val to = paragraphs.firstOrNull { it > start } ?: Int.MAX_VALUE
    val before = textBetween(pages, from, start)
    return sentenceAt(before + textBetween(pages, start, to), before.length)
}

private fun textBetween(pages: List<PageText>, from: Int, to: Int) =
    pages.joinToString("") { page ->
        val range = clippedRange(from, to, page.start, page.text.length)
        range?.let(page.text::substring).orEmpty()
    }

internal fun sentenceAt(text: String, offset: Int): String {
    val ends = SENTENCE_END.findAll(text)
        .filterNot { endsShortForm(text.substring(0, it.range.first + 1)) }
        .map { it.range.last + 1 }
        .toList()
    val start = ends.lastOrNull { it <= offset } ?: 0
    val end = ends.firstOrNull { it > offset } ?: text.length
    return text.substring(start, end).trim()
}

private fun endsShortForm(text: String) =
    ABBREVIATION.containsMatchIn(text) || SHORT_FORM.containsMatchIn(text)

fun SavedWord.rangeInSentence(): IntRange? {
    val whole = Regex("(?<![\\p{L}\\p{M}])${Regex.escape(word)}(?![\\p{L}\\p{M}])")
    val found = whole.find(sentence) ?: Regex.fromLiteral(word).find(sentence)
    return found?.range
}

fun ankiCsv(words: List<SavedWord>) = ANKI_HEADER + csvText(
    words.map { word ->
        val formatted = '<' in word.definition
        val definition = if (formatted) word.definition else html(word.definition)
        listOf(html(word.word), html(word.sentence), definition, html(word.title))
    },
)

private fun html(text: String) =
    text.replace("&", "&amp;").replace("<", "&lt;").replace("\n", "<br>")
