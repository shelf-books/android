// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Locale

class AppLanguageTest {
    @Test
    fun readsTheLanguageAppCompatRecorded() {
        val record = "<?xml version='1.0' encoding='UTF-8' standalone='yes' ?>" +
            "<locales application_locales=\"pt-PT\" />"

        assertEquals("pt-PT", recordedLanguage(record))
    }

    @Test
    fun readsBackItsOwnRecord() {
        assertEquals("de", recordedLanguage(languageRecord("de")))
        assertEquals("", recordedLanguage(languageRecord("")))
    }

    @Test
    fun missingRecordMeansSystemLanguage() {
        assertEquals("", recordedLanguage(null))
    }

    @Test
    fun norwegianSystemLocalesUseTheNorwegianLanguage() {
        val bokmal = Locale.forLanguageTag("nb-NO")

        assertEquals("no-NO", appLocale(bokmal).toLanguageTag())
        assertEquals("no", appLocale(Locale.forLanguageTag("nn")).language)
        assertEquals("no", catalogueLanguage(listOf(bokmal)))
    }

    @Test
    fun catalogueLanguageIsTheFirstSupportedSystemLanguage() {
        val locales = listOf("xx", "he-IL", "de").map(Locale::forLanguageTag)

        assertEquals("he", catalogueLanguage(locales))
        assertEquals("en", catalogueLanguage(listOf(Locale.forLanguageTag("xx"))))
    }
}
