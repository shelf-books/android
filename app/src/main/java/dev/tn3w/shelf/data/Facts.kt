// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import bid.shlf.bookinfo.LibraryRecord
import bid.shlf.bookinfo.Link
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

private val CATALOGUES = mapOf(
    "ol" to "Open Library",
    "pg" to "Project Gutenberg",
    "wikidata" to "Wikidata",
)

private val COUNTRY_SPELLINGS = mapOf(
    "USA" to "United States",
    "United States of America" to "United States",
    "Russian Federation" to "Russia",
    "USSR" to "Soviet Union",
    "UK" to "United Kingdom",
    "Austria-Hungary" to "Austria–Hungary",
    "British India" to "British Raj",
)
private const val COUNTRY_AND_STATE = "Georgia"
private const val UNKNOWN_PLACE = "unknown value"

private val LANGUAGE_CODES by lazy {
    Locale.getISOLanguages().associateBy { languageLabel(it, Locale.ENGLISH) }
}

private val COUNTRY_CODES by lazy {
    Locale.getISOCountries().associateBy { countryLabel(it, Locale.ENGLISH) }
}

private fun languageLabel(code: String, locale: Locale) =
    Locale.forLanguageTag(code).getDisplayLanguage(locale)

private fun countryLabel(code: String, locale: Locale) =
    Locale.Builder().setRegion(code).build().getDisplayCountry(locale)

fun languageName(name: String, locale: Locale): String? {
    val code = LANGUAGE_CODES[name] ?: name.takeIf { it in LANGUAGE_CODES.values }
    return code?.let { languageLabel(it, locale) }
}

fun countryName(name: String, locale: Locale) =
    COUNTRY_CODES[name]?.let { countryLabel(it, locale) }

fun placeName(place: String, translated: (String) -> String): String? {
    if (place == UNKNOWN_PLACE) return null
    val country = place.substringAfterLast(", ")
    if (country == COUNTRY_AND_STATE) return place
    val name = country.removePrefix("The ").removePrefix("the ")
    return place.removeSuffix(country) + translated(COUNTRY_SPELLINGS[name] ?: name)
}

fun dateText(date: String, locale: Locale): String {
    val year = date.take(5).toIntOrNull()
    if (year != null && year < 0) {
        val era = DateTimeFormatter.ofPattern("y G", locale)
        return era.format(LocalDate.of(year + 1, 1, 1))
    }
    val day = runCatching { LocalDate.parse(date) }.getOrNull() ?: return date
    val format = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)
    return day.format(format.withLocale(locale))
}

fun withoutSpellings(names: List<String>) =
    names.distinctBy { name -> name.lowercase().filter(Char::isLetter) }

fun linksOf(records: List<LibraryRecord>, links: List<Link>): List<Link> {
    val catalogues = records.mapNotNull { record ->
        val label = CATALOGUES[record.source] ?: return@mapNotNull null
        record.url?.let { Link(label, it) }
    }
    return (catalogues + links)
        .filter { it.url.startsWith("http") }
        .distinctBy { it.label }
}
