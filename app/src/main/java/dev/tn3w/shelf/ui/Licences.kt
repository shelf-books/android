package dev.tn3w.shelf.ui

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import dev.tn3w.shelf.R

private const val CC0 = "CC0"
private const val PUBLIC_DOMAIN = "Public domain"
private val SHARED_LANGUAGES =
    setOf("da", "no", "hu", "ro", "tr", "hr", "ca", "el", "uk", "bg", "sr", "ar", "he")
private val UNION_LANGUAGES = SHARED_LANGUAGES + "it"

private class CatalogueSource(
    val name: String,
    @StringRes val provides: Int,
    val licence: String,
    val url: String,
    val languages: Set<String> = emptySet(),
)

private val SOURCES = listOf(
    CatalogueSource(
        "Open Library",
        R.string.provides_works,
        CC0,
        "https://openlibrary.org/developers/licensing",
    ),
    CatalogueSource(
        "Wikidata",
        R.string.provides_themes,
        CC0,
        "https://www.wikidata.org",
    ),
    CatalogueSource(
        "Project Gutenberg",
        R.string.provides_summaries,
        PUBLIC_DOMAIN,
        "https://www.gutenberg.org/ebooks/offline_catalogs.html",
    ),
    nationalLibrary(
        "German National Library (DNB)",
        "https://data.dnb.de/opendata/",
        "de",
    ),
    CatalogueSource(
        "National Library of Estonia (ERB)",
        R.string.provides_editions,
        CC0,
        "https://doi.org/10.5281/zenodo.8228805",
        setOf("et"),
    ),
    CatalogueSource(
        "National Library of France (BnF)",
        R.string.provides_editions,
        "Licence Ouverte",
        "https://www.bnf.fr/fr/les-donnees-de-la-bnf",
        setOf("fr"),
    ),
    nationalLibrary("LIBRIS (National Library of Sweden)", "https://libris.kb.se/", "sv"),
    nationalLibrary("National Library of Poland (BN)", "https://data.bn.org.pl/", "pl"),
    nationalLibrary(
        "National Library of the Czech Republic (NKP) and union catalogue",
        "https://aleph.nkp.cz/data/",
        "cs",
    ),
    CatalogueSource(
        "National Library of Korea (NLK)",
        R.string.provides_editions,
        "KOGL type 1",
        "https://lod.nl.go.kr/",
        setOf("ko"),
    ),
    nationalLibrary(
        "National Library of Finland (Fennica)",
        "https://data.nationallibrary.fi/",
        "fi",
    ),
    CatalogueSource(
        "British National Bibliography (BNB)",
        R.string.provides_series,
        CC0,
        "https://bl.iro.bl.uk/server/api/core/items/d194ffaf-4d53-4313-b6f2-25a97f92e99f",
        setOf("en"),
    ),
    nationalLibrary(
        "National Library of Spain (BNE)",
        "https://www.bne.es/es/catalogos/datos-enlazados",
        "es",
    ),
    CatalogueSource(
        "CiNii Books (NII)",
        R.string.provides_editions,
        "CC BY 4.0",
        "https://creativecommons.org/licenses/by/4.0/",
        setOf("ja"),
    ),
    nationalLibrary(
        "National Library of Latvia (LNB)",
        "https://dati.lnb.lv/",
        "lv",
        "ru",
    ),
    nationalLibrary(
        "National Library of Portugal (BNP)",
        "https://opendata.bnportugal.gov.pt/",
        "pt",
    ),
    CatalogueSource(
        "Library of Congress",
        R.string.provides_editions,
        PUBLIC_DOMAIN,
        "https://www.loc.gov/cds/products/MDSConnect-books_all.html",
        setOf("pt", "ru", "it", "zh") + SHARED_LANGUAGES,
    ),
    CatalogueSource(
        "National Central Library Taiwan (NCL)",
        R.string.provides_editions,
        "Open Government Data License 1.0",
        "https://data.gov.tw/dataset/6730",
        setOf("zh"),
    ),
    CatalogueSource(
        "KB, National Library of the Netherlands (NBT)",
        R.string.provides_editions,
        "ODC-By 1.0",
        "https://data.bibliotheken.nl/id/dataset/nbt",
        setOf("nl"),
    ),
    CatalogueSource(
        "B3Kat (Bavarian Library Network and KOBV)",
        R.string.provides_editions,
        CC0,
        "https://www.bib-bvb.de/web/b3kat/open-data",
        UNION_LANGUAGES,
    ),
    CatalogueSource(
        "K10plus (GBV and SWB library networks)",
        R.string.provides_editions,
        CC0,
        "https://wiki.k10plus.de/display/K10PLUS/Open+Data",
        UNION_LANGUAGES,
    ),
)

private fun nationalLibrary(name: String, url: String, vararg languages: String) =
    CatalogueSource(name, R.string.provides_editions, CC0, url, languages.toSet())

private fun CatalogueSource.usedFor(language: String) =
    languages.isEmpty() || language.substringBefore('-') in languages

@Composable
fun CatalogueLicences() {
    val viewModel = settingsViewModel()
    val settings = loadedSettings() ?: return
    val language = viewModel.bookLanguage(settings)
    val (used, others) = SOURCES.partition { it.usedFor(language) }

    SettingsGroup(nativeName(language)) { used.forEach { SourceRow(it) } }
    SettingsGroup(stringResource(R.string.other_catalogues)) {
        others.forEach { SourceRow(it) }
    }
    SettingsGroup("libarchive", hint = libarchiveLicence())
}

@Composable
private fun libarchiveLicence(): String {
    val assets = LocalContext.current.assets
    return remember {
        assets.open("licences/libarchive.txt").use { it.readBytes().decodeToString() }
    }
}

@Composable
private fun SourceRow(source: CatalogueSource) {
    val uri = LocalUriHandler.current
    val summary = stringResource(source.provides) + " · " + source.licence
    LinkRow(source.name, summary) { uri.openUri(source.url) }
}
