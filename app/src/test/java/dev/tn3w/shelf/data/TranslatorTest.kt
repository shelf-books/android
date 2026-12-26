// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import kotlinx.coroutines.flow.last
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.Locale

private val pieces = listOf(
    "</s>" to 0f, "<unk>" to 0f, "▁" to -4f, "▁ab" to -1f, "a" to -3f, "b" to -3f,
    "c" to -3f,
)

private fun vocabulary(
    extra: List<Pair<String, Float>> = emptyList(),
    replacements: Map<Char, String> = emptyMap(),
) = (pieces + extra).unzip().let { (names, scores) ->
    Vocabulary(names, scores, replacements)
}

private fun translator(source: String, target: String) = Model(
    "translator-$source-$target", "translator", "1", "MPL-2.0", source, target,
    files = listOf(ModelFile("model", "https://example.org/model", 1, "0".repeat(64))),
)

private val translators = listOf(
    translator("fr", "en"), translator("en", "de"), translator("en", "zh"),
    translator("en", "zh-Hant"), translator("hbs", "en"), translator("no", "en"),
)

private fun route(source: String, target: String) =
    translationRoute(translators, source, target).map { it.id }

class TranslatorTest {
    @Test
    fun picksTheDirectModelOrGoesThroughEnglish() {
        assertEquals(listOf("translator-en-de"), route("en", "de"))
        assertEquals(listOf("translator-fr-en"), route("fr", "en"))
        assertEquals(listOf("translator-fr-en", "translator-en-de"), route("fr", "de"))
    }

    @Test
    fun offersNothingWithoutAModelOrForTheSameLanguage() {
        assertTrue(route("fi", "de").isEmpty())
        assertTrue(route("en", "fi").isEmpty())
        assertTrue(route("de", "de").isEmpty())
        assertTrue(route("zh", "zh-Hant").isEmpty())
    }

    @Test
    fun relatedLanguagesShareAModel() {
        assertEquals(listOf("translator-hbs-en"), route("sr", "en"))
        assertEquals(listOf("translator-hbs-en"), route("hr", "en"))
        assertEquals(listOf("translator-no-en"), route("nn", "en"))
        assertTrue(route("nb", "no").isEmpty())
    }

    @Test
    fun targetFollowsScriptAndRegion() {
        val tags = listOf("de-AT", "nb-NO", "zh-CN", "zh-TW", "zh-Hant-HK", "zh-Hans-HK")
        val targets = tags.map { translationTarget(Locale.forLanguageTag(it)) }
        assertEquals(listOf("de", "no", "zh", "zh-Hant", "zh-Hant", "zh"), targets)
    }

    @Test
    fun unknownCharactersNeverEndTheSentence() {
        assertArrayEquals(intArrayOf(3, 1, 6), vocabulary().encode("abxc"))
    }

    @Test
    fun textIsNormalisedAsTheModelExpects() {
        val vocabulary = vocabulary(replacements = mapOf('б' to "b", '\u200b' to " "))
        assertArrayEquals(intArrayOf(3, 3), vocabulary.encode("  aб\u200b\n ａb "))
        assertEquals(0, vocabulary.encode(" \n").size)
    }

    @Test
    fun bytePiecesJoinIntoCharacters() {
        val vocabulary = vocabulary(listOf("<0xC3>" to 0f, "<0xA9>" to 0f))
        assertEquals("ab cé", vocabulary.decode(intArrayOf(3, 2, 6, 7, 8)))
    }

    @Test
    fun bundledTranslatorsReachEveryAppLanguageFromEnglishAndBack() {
        val models = parseModels(File("src/main/assets/voices.json").readText())
        for (language in APP_LANGUAGES - "en") {
            assertEquals(language, 1, translationRoute(models, "en", language).size)
            assertEquals(language, 1, translationRoute(models, language, "en").size)
        }
    }

    @Test
    fun translatesWithRealModels() {
        val folder = System.getenv("SHELF_TRANSLATORS")?.let(::File)
        assumeTrue(folder?.isDirectory == true)
        val files = listOf("de-en", "en-fr")
            .map { folder!!.resolve("shelf-translator-$it-q8_0.gguf") }

        val translated = Translator(files, "fr", 4).use { translator ->
            val text = "Der Hund schläft. Die Katze trinkt Milch.\nEs regnet."
            runBlocking { translator.translate(text).last() }
        }
        println("TRANSLATED $translated")
        val paragraphs = translated.split("\n\n")
        assertEquals(2, paragraphs.size)
        assertTrue("chien" in paragraphs[0] && "lait" in paragraphs[0])
        assertTrue("pleut" in paragraphs[1])
    }
}
