// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import bid.shlf.bookinfo.LibraryRecord
import bid.shlf.bookinfo.Link
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Locale

class FactsTest {
    @Test
    fun datesAreLocalizedAndUnknownFormsStayAsTheyAre() {
        assertEquals("03.07.1883", dateText("1883-07-03", Locale.GERMANY))
        assertEquals("1985", dateText("1985", Locale.US))
        assertEquals("1. millennium", dateText("1. millennium", Locale.US))
        assertEquals("800 BC", dateText("-800", Locale.US))
        assertEquals("427 BC", dateText("-0427-01-01", Locale.US))
    }

    @Test
    fun languagesAndCountriesAreTranslatedFromNamesAndCodes() {
        assertEquals("Deutsch", languageName("German", Locale.GERMAN))
        assertEquals("Deutsch", languageName("de", Locale.GERMAN))
        assertEquals("Frankreich", countryName("France", Locale.GERMAN))
        assertNull(languageName("Fennish", Locale.GERMAN))
        assertNull(countryName("Saltwind Isles", Locale.GERMAN))
    }

    @Test
    fun onlyTheCountryOfAPlaceIsTranslated() {
        fun german(place: String) =
            placeName(place) { countryName(it, Locale.GERMAN) ?: it }
        val expected = "Fennport, Vereinigte Staaten"
        assertEquals(expected, german("Fennport, The United States"))
        assertEquals(expected, german("Fennport, USA"))
        assertEquals("Frankreich", german("France"))
        assertEquals("France, Fennport", german("France, Fennport"))
        assertEquals("Fennport, Georgia", german("Fennport, Georgia"))
        assertEquals("Fennport", german("Fennport"))
        assertNull(german("unknown value"))
    }

    @Test
    fun spellingsOfOneNameCountOnce() {
        val names = listOf("A.B. Voss", "A. B. Voss", "Ada Fenn")
        assertEquals(listOf("A.B. Voss", "Ada Fenn"), withoutSpellings(names))
    }

    @Test
    fun linksAreShownOncePerSiteAndOnlyForTheWeb() {
        val records = listOf(
            LibraryRecord("ol", "1", "https://books.test/1"),
            LibraryRecord("ol", "2", "https://books.test/2"),
            LibraryRecord("viaf", "3", "https://records.test/3"),
        )
        val links = listOf(
            Link("Voss", "https://voss.test"),
            Link("File", "file:///secret"),
        )
        val shown = linksOf(records, links).map { it.label to it.url }
        val expected = listOf(
            "Open Library" to "https://books.test/1",
            "Voss" to "https://voss.test",
        )
        assertEquals(expected, shown)
    }
}
