// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

private val RESOURCES = File("src/main/res")

private fun translatable(folder: String): Set<String> {
    val file = RESOURCES.resolve("$folder/strings.xml")
    if (!file.exists()) return emptySet()
    val root = DocumentBuilderFactory.newInstance().newDocumentBuilder()
        .parse(file).documentElement
    val nodes = root.childNodes
    return (0 until nodes.length).mapNotNull { nodes.item(it) as? Element }
        .filter { it.getAttribute("translatable") != "false" }
        .map { "${it.tagName}:${it.getAttribute("name")}" }
        .toSet()
}

private val PLURAL_FORMS = mapOf(
    listOf("one", "other") to
        listOf(
            "de", "et", "sv", "fi", "nl", "te", "hi", "ta", "kn", "ml",
            "da", "no", "hu", "tr", "el", "bg", "bn",
        ),
    listOf("one", "many", "other") to listOf("fr", "es", "pt", "it", "ca"),
    listOf("one", "few", "other") to listOf("ro", "hr", "sr"),
    listOf("one", "two", "other") to listOf("he"),
    listOf("one", "few", "many", "other") to listOf("pl", "cs", "ru", "uk", "lt"),
    listOf("zero", "one", "two", "few", "many", "other") to listOf("ar"),
    listOf("zero", "one", "other") to listOf("lv"),
    listOf("other") to listOf("ko", "ja", "zh", "vi"),
).flatMap { (forms, languages) -> languages.map { it to forms.toSet() } }.toMap()

// Nouns stay the same after a number, and "one" also stands for 0.
private val SAME_PLURALS = setOf("bn")

private val OTHER_SCRIPTS =
    listOf(
        "ar", "bg", "bn", "el", "he", "hi", "ja", "kn",
        "ko", "ml", "ru", "sr", "ta", "te", "uk", "zh",
    )

private val ANDROID_CODES = mapOf("he" to "iw", "id" to "in", "yi" to "ji")

private fun folder(language: String) = "values-${ANDROID_CODES[language] ?: language}"

private fun plurals(language: String): Map<String, Map<String, String>> {
    val root = DocumentBuilderFactory.newInstance().newDocumentBuilder()
        .parse(RESOURCES.resolve("${folder(language)}/strings.xml")).documentElement
    val plurals = root.getElementsByTagName("plurals")
    return (0 until plurals.length).associate { index ->
        val plural = plurals.item(index) as Element
        val items = plural.getElementsByTagName("item")
        plural.getAttribute("name") to (0 until items.length).associate {
            val item = items.item(it) as Element
            item.getAttribute("quantity") to item.textContent
        }
    }
}

private fun facts(folder: String, name: String): List<String> {
    val root = DocumentBuilderFactory.newInstance().newDocumentBuilder()
        .parse(RESOURCES.resolve("$folder/facts.xml")).documentElement
    val arrays = root.getElementsByTagName("string-array")
    val array = (0 until arrays.length).map { arrays.item(it) as Element }
        .first { it.getAttribute("name") == name }
    val items = array.getElementsByTagName("item")
    return (0 until items.length).map { items.item(it).textContent }
}

class TranslationsTest {
    @Test
    fun everyFactHasALabelInEveryLanguage() {
        val names = facts("values", "fact_names")
        assertEquals(names.size, names.toSet().size)
        for (folder in listOf("values") + (APP_LANGUAGES - "en").map(::folder)) {
            val labels = facts(folder, "fact_labels")
            assertEquals(folder, names.size, labels.count { it.isNotBlank() })
        }
    }

    @Test
    fun factLabelsInOtherScriptsAreNotLeftInEnglish() {
        val names = facts("values", "fact_names")
        for (language in OTHER_SCRIPTS) {
            val labels = facts(folder(language), "fact_labels")
            val untranslated = names.zip(labels).filter { it.first == it.second }
            assertEquals(language, emptyList<Pair<String, String>>(), untranslated)
        }
    }

    @Test
    fun foldersUseTheOldCodesAndroidLooksFor() {
        for (language in ANDROID_CODES.keys) {
            assertFalse(language, RESOURCES.resolve("values-$language").exists())
        }
    }

    @Test
    fun pluralsHaveEveryFormAndDifferWhereThereAreSeveral() {
        for (language in APP_LANGUAGES - "en") {
            val forms = PLURAL_FORMS.getValue(language)
            for ((name, items) in plurals(language)) {
                assertEquals("$language $name", forms, items.keys)
                val same = items.values.toSet().size == 1
                val mayBeSame = forms.size == 1 || language in SAME_PLURALS
                assertTrue("$language $name all forms equal", !same || mayBeSame)
            }
        }
    }

    @Test
    fun appSpeaksEveryCatalogueLanguageAndMore() {
        assertTrue(APP_LANGUAGES.containsAll(LANGUAGES))
        assertTrue(APP_LANGUAGES.size > LANGUAGES.size)
    }

    @Test
    fun regionalLocalesOnlyOverrideKnownStrings() {
        val english = translatable("values")
        for (tag in APP_LOCALES - APP_LANGUAGES.toSet()) {
            val (language, region) = tag.split("-")
            val overrides = translatable("values-$language-r$region")
            assertTrue(tag, overrides.isNotEmpty() && english.containsAll(overrides))
        }
    }

    @Test
    fun everyAppLanguageIsFullyTranslated() {
        val english = translatable("values")
        for (language in APP_LANGUAGES - "en") {
            assertEquals(language, english, translatable(folder(language)))
        }
    }
}
