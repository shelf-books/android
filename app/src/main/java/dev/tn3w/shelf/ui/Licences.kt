// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.ui

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import dev.tn3w.shelf.R

private const val CC0 = "CC0"
private const val CC_BY = "CC BY 4.0"
private const val PUBLIC_DOMAIN = "Public domain"
private const val TAIWAN_LICENCE = "Open Government Data License 1.0"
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
        "https://data.digar.ee/",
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
        CC_BY,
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
        TAIWAN_LICENCE,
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
    library(
        "National Diet Library (NDL)",
        "NDL Public Data License 1.0",
        "https://www.ndl.go.jp/en/use/open_data/",
        "ja",
    ),
    library(
        "Bibliothèque et Archives nationales du Québec (BAnQ)",
        CC_BY,
        "https://www.donneesquebec.ca/recherche/dataset/documents_publies_quebec",
        "fr",
    ),
    library(
        "Swiss Book (Swiss National Library)",
        "Open use",
        "https://opendata.swiss/en/dataset/swiss-book-2001",
        "de",
        "fr",
        "it",
    ),
    library(
        "Austrian National Library (ÖNB Labs)",
        CC0,
        "https://labs.onb.ac.at/en/dataset/catalogue/",
        "de",
    ),
    library(
        "Norwegian national bibliography (Nasjonalbiblioteket via Sikt)",
        "NLOD 2.0",
        "https://data.norge.no/en/datasets/d1da7028-d509-3478-86ad-ea65b2089993",
        "no",
    ),
    library(
        "Hungarian National Museum library",
        CC0,
        "https://mnm.hu",
        "hu",
    ),
    library(
        "hbz (lobid)",
        CC0,
        "https://lobid.org/resources",
    ),
    library(
        "Harvard Library",
        CC0,
        "https://library.harvard.edu/services-tools/harvard-library-apis-datasets",
    ),
    library(
        "Yale University Library",
        "CC0, WorldCat records of OCLC: ODC-By 1.0",
        "https://metadata.library.yale.edu/",
    ),
    library(
        "Columbia University Libraries",
        CC0,
        "https://lito.cul.columbia.edu/extracts/ColumbiaLibraryCatalog/",
    ),
    library(
        "Princeton University Library",
        CC0,
        "https://library.princeton.edu",
    ),
    library(
        "University of Michigan Library",
        CC0,
        "https://www.lib.umich.edu",
    ),
    library(
        "HathiTrust",
        "CC0 for its own records",
        "https://www.hathitrust.org/",
    ),
    library(
        "Seattle Public Library",
        PUBLIC_DOMAIN,
        "https://data.seattle.gov",
    ),
    library(
        "DOAB open access books",
        CC0,
        "https://www.doabooks.org",
    ),
    library(
        "Inventaire",
        CC0,
        "https://inventaire.io/",
    ),
    library(
        "Universidade Federal de Goiás",
        "CC BY",
        "https://dados.ufg.br/dataset/8b2fe084-c02d-4af2-8ae8-a65eafb83b29",
        "pt",
    ),
    library(
        "National Central Library and union catalogue Taiwan",
        TAIWAN_LICENCE,
        "https://data.gov.tw/dataset/7502",
        "zh",
    ),
    library(
        "Polish ISBN agency (e-ISBN)",
        "Open data (dane.gov.pl)",
        "https://e-isbn.pl",
        "pl",
    ),
    library(
        "Biblioteche di Roma (Roma Capitale)",
        "CC BY",
        "https://dati.comune.roma.it/catalog/dataset/d879",
        "it",
    ),
    library(
        "Eudoxus university textbooks (ΕΔΥΤΕ)",
        CC_BY,
        "https://data.gov.gr/dataset/books-eudoxus",
        "el",
    ),
    library(
        "Drama Public Library",
        CC_BY,
        "https://data.gov.gr/dataset/katalogos-tekmirion-dramalibrary",
        "el",
    ),
    library(
        "Kilkis Public Library",
        CC_BY,
        "https://data.gov.gr/dataset/katalogos-tekmirion-vivliothikis",
        "el",
    ),
    library(
        "Pyrgos Public Library",
        CC_BY,
        "https://data.gov.gr/dataset/vivliografikos-katalogos-dimosias-kentrikis-vivliothikis-pyrgoy",
        "el",
    ),
    library(
        "Molaoi Public Library",
        CC_BY,
        "https://data.gov.gr/dataset/katalogos-tekmirion-dimosias-roymaneioy-vivliothikis-molaon",
        "el",
    ),
    library(
        "Areopoli Public Library",
        CC_BY,
        "https://data.gov.gr/dataset/katalogos-tekmirion-dimosias-vivliothikis-areopolis",
        "el",
    ),
    library(
        "Special libraries of Madrid (Ayuntamiento de Madrid)",
        CC_BY,
        "https://datos.madrid.es/dataset/300493-0-biblioteca-especializada-catalog",
        "es",
    ),
    library(
        "Generalitat de Catalunya. " +
            "Entitat Autònoma del Diari Oficial i de Publicacions",
        "Llicència oberta d'ús d'informació - Catalunya, " +
            "data last updated on 1 and 2 December 2026",
        "https://administraciodigital.gencat.cat/ca/dades/dades-obertes/informacio-practica/llicencies/",
        "ca",
    ),
    library(
        "Latvian union catalogue (Kultūras informācijas sistēmu centrs)",
        CC0,
        "https://data.gov.lv/dati/dataset/vienota-biblioteku-kopkataloga-atvertie-bibliografiskie-dati",
        "lv",
    ),
    library(
        "Libraries of Piedmont (Polo SBN TO0, Regione Piemonte)",
        CC_BY,
        "https://www.dati.gov.it/node/view-dataset/dataset?id=be683951-d9ba-4420-9d28-2d890d745e8b",
        "it",
    ),
    library(
        "A Catalogue of Books Printed in Hong Kong (Hong Kong Public Libraries)",
        "Terms of DATA.GOV.HK, owned by the Government of the " +
            "Hong Kong Special Administrative Region",
        "https://data.gov.hk/en-data/dataset/hk-lcsd-lib-lib-bro",
        "zh",
        "en",
    ),
    library(
        "Bibliothèques de Montréal (Ville de Montréal)",
        CC_BY,
        "https://donnees.montreal.ca/dataset/catalogue-bibliotheques",
        "fr",
        "en",
    ),
    library(
        "Crossref",
        "Facts, no rights claimed",
        "https://www.crossref.org/documentation/retrieve-metadata/",
    ),
    library(
        "Melinda, union catalogue of Finland (National Library of Finland)",
        CC0,
        "https://www.kiwi.fi/spaces/Datacatalog/pages/86977151/Melinda",
        "fi",
    ),
)

private fun library(
    name: String,
    licence: String,
    url: String,
    vararg languages: String,
) = CatalogueSource(name, R.string.provides_editions, licence, url, languages.toSet())

private fun nationalLibrary(name: String, url: String, vararg languages: String) =
    library(name, CC0, url, *languages)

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
