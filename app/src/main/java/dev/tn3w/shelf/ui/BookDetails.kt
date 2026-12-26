// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.ui

import android.text.BidiFormatter
import androidx.annotation.StringRes
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import bid.shlf.bookinfo.Award
import bid.shlf.bookinfo.Edition
import bid.shlf.bookinfo.Link
import bid.shlf.bookinfo.Work
import dev.tn3w.shelf.R
import dev.tn3w.shelf.data.*
import java.util.Locale

private const val SHOWN_VALUES = 5
private const val SHOWN_FACTS = 4

private class Fact(
    @StringRes val title: Int,
    val values: List<String>,
    val separator: String = ", ",
)

@Composable
fun BookDetails(work: Work) {
    val adaptations = work.adaptations.map {
        joined(it.title, medium(it.medium), it.year)
    }
    val facts = listOf(
        Fact(R.string.pages_metric, listOfNotNull(work.pages?.toString())),
        Fact(
            R.string.original_title,
            isolated(listOfNotNull(work.originalTitle?.takeIf { it != work.title })),
        ),
        Fact(R.string.translators, isolated(work.translators)),
        Fact(R.string.places, places(work.settings)),
        awards(work.awards),
        Fact(R.string.adaptations, adaptations, "\n"),
        Fact(R.string.characters, isolated(work.characters)),
    ).filter { it.values.isNotEmpty() }
    val links = linksOf(work.records, work.links)
    if (facts.isEmpty() && links.isEmpty() && work.editions.isEmpty()) return

    Column(Modifier.animateContentSize()) {
        SectionHeader(stringResource(R.string.details))
        facts.forEach { FactRow(it) }
        Links(links)
        Editions(work.editions)
    }
}

@Composable
fun AuthorDetails(author: AuthorFacts) {
    author.bio?.let { DescriptionText(Description(it, author.translated)) }
    val facts = listOf(
        Fact(R.string.birth, life(author.birthDate, author.born, author.birthplace)),
        Fact(R.string.death, life(author.deathDate, author.died, author.deathplace)),
        Fact(R.string.occupations, translated(author.occupations)),
        Fact(R.string.nationality, translated(author.nationality, ::countryName)),
        Fact(R.string.writes_in, translated(author.writingLanguages, ::languageName)),
        Fact(R.string.legal_name, isolated(listOfNotNull(author.legalName))),
        Fact(R.string.influences, isolated(withoutSpellings(author.influences))),
        awards(author.awards),
    ).filter { it.values.isNotEmpty() }
    val links = linksOf(author.records, author.links)
    if (facts.isEmpty() && links.isEmpty()) return

    var expanded by rememberSaveable { mutableStateOf(facts.size <= SHOWN_FACTS) }
    Column(Modifier.animateContentSize().padding(bottom = 18.dp)) {
        SectionHeader(stringResource(R.string.details))
        val shown = if (expanded) facts else facts.take(SHOWN_FACTS)
        shown.forEach { FactRow(it) }
        if (!expanded) {
            val centered = Modifier.align(Alignment.CenterHorizontally)
            val more = stringResource(R.string.show_all)
            Pill(more, centered, kind = PillKind.Line) { expanded = true }
        }
        Links(links)
    }
}

private fun isolated(text: String) = BidiFormatter.getInstance().unicodeWrap(text)

private fun isolated(names: List<String>) = names.map(::isolated)

private fun joined(vararg parts: Any?) =
    parts.filterNotNull().joinToString(" · ") { isolated("$it") }

@Composable
private fun life(date: String?, year: Int?, place: String?): List<String> {
    val locale = LocalConfiguration.current.locales[0]
    val time = (date ?: year?.toString())?.let { dateText(it, locale) }
    val country = factLabels(::countryName)
    val shownPlace = place?.let { placeName(it, country) }
    return listOf(joined(time, shownPlace)).filter { it.isNotEmpty() }
}

@Composable
private fun awards(awards: List<Award>) = Fact(
    R.string.awards,
    awards.map { joined(it.name, awardResult(it.result), it.year) }.distinct(),
    "\n",
)

@Composable
private fun factLabels(localized: (String, Locale) -> String?): (String) -> String {
    val locale = LocalConfiguration.current.locales[0]
    val known = stringArrayResource(R.array.fact_names)
    val labels = stringArrayResource(R.array.fact_labels)
    return { name ->
        val label = labels.getOrNull(known.indexOf(name)) ?: localized(name, locale)
        (label ?: name).replaceFirstChar(Char::uppercase)
    }
}

@Composable
private fun translated(
    names: List<String>,
    localized: (String, Locale) -> String? = { _, _ -> null },
) = isolated(names.map(factLabels(localized))).distinct()

@Composable
private fun places(names: List<String>): List<String> {
    val country = factLabels(::countryName)
    return isolated(names.mapNotNull { placeName(it, country) }).distinct()
}

@Composable
private fun FactRow(fact: Fact) {
    var expanded by rememberSaveable(fact.title) { mutableStateOf(false) }
    val hidden = if (expanded) 0 else hiddenOf(fact.values)
    val more = moreLabel(hidden)
    SettingRow(
        stringResource(fact.title),
        (fact.values.dropLast(hidden) + listOfNotNull(more))
            .joinToString(fact.separator),
        onClick = { expanded = true }.takeIf { hidden > 0 },
    )
}

private fun hiddenOf(values: List<*>) =
    (values.size - SHOWN_VALUES).takeIf { it > 1 } ?: 0

@Composable
private fun moreLabel(hidden: Int) =
    if (hidden > 0) stringResource(R.string.more_count, hidden) else null

@Composable
private fun Links(links: List<Link>) {
    if (links.isEmpty()) return
    var expanded by rememberSaveable { mutableStateOf(false) }
    val browser = LocalUriHandler.current
    val hidden = if (expanded) 0 else hiddenOf(links)
    Column(
        Modifier.padding(horizontal = ScreenPadding, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(stringResource(R.string.links), style = Look.type.subhead)
        Chips {
            links.dropLast(hidden).forEach { link ->
                Tag(link.label) { browser.openUri(link.url) }
            }
            moreLabel(hidden)?.let { Tag(it) { expanded = true } }
        }
    }
}

@Composable
private fun awardResult(result: String?) = when (result) {
    "won" -> stringResource(R.string.award_won)
    "nominated" -> stringResource(R.string.award_nominated)
    "shortlisted" -> stringResource(R.string.award_shortlisted)
    "longlisted" -> stringResource(R.string.award_longlisted)
    "listed" -> stringResource(R.string.award_listed)
    else -> result
}

@Composable
private fun medium(name: String?) = when (name) {
    "film" -> stringResource(R.string.film)
    "tv" -> stringResource(R.string.tv_series)
    "play" -> stringResource(R.string.stage_play)
    "opera" -> stringResource(R.string.opera)
    "musical" -> stringResource(R.string.musical)
    "comic" -> stringResource(R.string.comic)
    "game" -> stringResource(R.string.game)
    else -> name
}

@Composable
private fun format(name: String) = when (name) {
    "hardcover" -> stringResource(R.string.format_hardcover)
    "paperback" -> stringResource(R.string.format_paperback)
    "mass market" -> stringResource(R.string.format_pocket)
    "ebook" -> stringResource(R.string.format_ebook)
    "audiobook" -> stringResource(R.string.format_audiobook)
    "comic" -> stringResource(R.string.comic)
    else -> name
}

@Composable
private fun Editions(editions: List<Edition>) {
    if (editions.isEmpty()) return
    var open by rememberSaveable { mutableStateOf(false) }
    val title = stringResource(R.string.editions)
    LinkRow(title, "${editions.size}") { open = true }
    if (!open) return
    Sheet({ open = false }, title, padded = false) {
        editions.forEach { EditionRow(it) }
    }
}

@Composable
private fun EditionRow(edition: Edition) {
    val pages = edition.pages?.let { pluralStringResource(R.plurals.pages_count, it, it) }
    val language = edition.language?.let(::nativeName)
    val name = joined(edition.publisher, edition.year).ifEmpty { edition.isbn.orEmpty() }
    val formats = edition.formats.map { format(it) }.joinToString().ifEmpty { null }
    val summary = joined(formats, language, pages, edition.translator, edition.isbn)
    SettingRow(name, summary)
}
