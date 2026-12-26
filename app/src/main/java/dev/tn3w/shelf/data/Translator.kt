// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import java.io.File
import java.text.Normalizer
import java.util.Locale

private const val END = 0
private const val UNKNOWN_PIECE = 1
private const val LONGEST_PART = 200
private const val ENGLISH = "en"
private val BYTE_PIECE = Regex("<0x([0-9A-F]{2})>")
private val UNSPACED = setOf("ja", "th", "zh")
private val TRADITIONAL_REGIONS = setOf("TW", "HK", "MO")
private val SOURCE_MODELS = mapOf(
    "nb" to "no", "nn" to "no", "bs" to "hbs", "hr" to "hbs", "sr" to "hbs",
)

fun translationTarget(locale: Locale): String {
    val language = locale.toLanguageTag().substringBefore('-')
    val traditional = locale.script == "Hant" ||
        (locale.script.isEmpty() && locale.country in TRADITIONAL_REGIONS)
    return when {
        language == "zh" && traditional -> "zh-Hant"
        language == "nb" || language == "nn" -> "no"
        else -> language
    }
}

fun translationRoute(models: List<Model>, source: String, target: String): List<Model> {
    if (source == target.substringBefore('-')) return emptyList()
    val from = SOURCE_MODELS[source] ?: source
    if (from == target) return emptyList()

    fun find(from: String, to: String) = models.firstOrNull {
        it.kind == "translator" && it.language == from && it.target == to
    }
    find(from, target)?.let { return listOf(it) }
    val toEnglish = find(from, ENGLISH) ?: return emptyList()
    val fromEnglish = find(ENGLISH, target) ?: return emptyList()
    return listOf(toEnglish, fromEnglish)
}

class Vocabulary(
    private val pieces: List<String>,
    scores: List<Float>,
    private val replacements: Map<Char, String> = emptyMap(),
) {
    private val unigram = Unigram(pieces.zip(scores), UNKNOWN_PIECE)

    fun encode(text: String): IntArray {
        val replaced = text.map { replacements[it] ?: it }.joinToString("")
        val composed = Normalizer.normalize(replaced, Normalizer.Form.NFKC)
        val clean = composed.replace(WHITESPACE, " ").trim()
        return if (clean.isEmpty()) IntArray(0) else unigram.encode(clean)
    }

    fun decode(tokens: IntArray) = tokens.map { bytesOf(pieces[it]) }
        .fold(ByteArray(0), ByteArray::plus)
        .decodeToString()
        .replace('▁', ' ')
        .trim()

    private fun bytesOf(piece: String): ByteArray {
        val byte = BYTE_PIECE.matchEntire(piece) ?: return piece.encodeToByteArray()
        return byteArrayOf(byte.groupValues[1].toInt(16).toByte())
    }
}

class TranslationModel private constructor(
    private var handle: Long,
    private val source: Vocabulary,
    private val target: Vocabulary,
) : AutoCloseable {
    fun translate(sentence: String) = source.encode(sentence).toList()
        .chunked(LONGEST_PART)
        .joinToString(" ") { part ->
            target.decode(translate(handle, (part + END).toIntArray()))
        }

    override fun close() {
        if (handle != 0L) release(handle)
        handle = 0
    }

    companion object {
        fun open(file: File, threads: Int): TranslationModel {
            check(SpeakerModel.available) { "native library is missing" }
            val metadata = ggufMetadata(file)
            val source = vocabularyOf(metadata, "source")
            val target =
                if ("target.tokens" in
                    metadata
                ) {
                    vocabularyOf(metadata, "target")
                } else {
                    source
                }
            val handle = load(file.path, threads)
            check(handle != 0L) { "cannot load ${file.name}" }
            return TranslationModel(handle, source, target)
        }

        @Suppress("UNCHECKED_CAST")
        private fun vocabularyOf(metadata: Map<String, Any?>, side: String): Vocabulary {
            val characters = metadata["$side.characters"] as List<String>?
            val replacements = metadata["$side.replacements"] as List<String>?
            return Vocabulary(
                metadata["$side.tokens"] as List<String>,
                metadata["$side.scores"] as List<Float>,
                characters.orEmpty().map(String::single).zip(replacements.orEmpty())
                    .toMap(),
            )
        }

        @JvmStatic private external fun load(path: String, threads: Int): Long

        @JvmStatic private external fun release(handle: Long)

        @JvmStatic
        private external fun translate(handle: Long, source: IntArray): IntArray
    }
}

class Translator(files: List<File>, private val target: String, threads: Int) :
    AutoCloseable {
    private val models = files.map { TranslationModel.open(it, threads) }

    fun translate(text: String): Flow<String> = flow {
        val translated = StringBuilder()
        val space = if (target.substringBefore('-') in UNSPACED) "" else " "
        for (paragraph in text.lines().filter(String::isNotBlank)) {
            if (translated.isNotEmpty()) translated.append("\n\n")
            sentences(paragraph).forEachIndexed { index, sentence ->
                if (index > 0) translated.append(space)
                translated.append(translated(sentence))
                emit(translated.toString())
            }
        }
    }

    private fun translated(sentence: String) =
        models.fold(sentence) { text, model -> model.translate(text) }

    override fun close() = models.forEach(TranslationModel::close)
}
