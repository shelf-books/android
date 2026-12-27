// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.ui

import androidx.annotation.StringRes
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.LibraryAdd
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tn3w.shelf.Navigator
import dev.tn3w.shelf.R
import dev.tn3w.shelf.ShelfApp
import dev.tn3w.shelf.SimilarKind
import dev.tn3w.shelf.SimilarRoute
import dev.tn3w.shelf.data.*
import kotlinx.coroutines.flow.*
import kotlin.math.abs

private const val MORE_BOOKS = 12
private const val CARD_FAN = 3
private val HeroCover = 84.dp
private val CardCover = 56.dp
private val ProgressWidth = 160.dp

private val SECTIONS = listOf(
    "audience" to R.string.audience,
    "form" to R.string.formats,
    "topic" to R.string.topics,
)

class ExploreViewModel(app: ShelfApp) : ShelfViewModel(app) {
    val genres = bookState { genres() }
    val missing = bookState { isEmpty }
}

fun ShelfApp.missingPack(books: Books, tags: List<Tag>): Pair<String, String>? {
    if (books.isOnline) return null
    val available = packs.packs(books.language)
        .filter { it.state == PackState.Available }
        .map { it.pack }
    val pack = tags.mapNotNull(::packFor)
        .flatMap { listOfNotNull(it, PARENT_PACKS[it]) }
        .firstOrNull { it in available } ?: return null
    return books.language to pack
}

data class TagChoice(
    val sort: TagSort = TagSort.Popular,
    val era: Int? = null,
    val part: Int? = null,
)

class TagViewModel(app: ShelfApp, id: Int) : ShelfViewModel(app) {
    private val _choice = MutableStateFlow(TagChoice())
    val choice = _choice.asStateFlow()
    val tag = bookState { tags().getOrNull(id) }
    val parts = bookState { tags().getOrNull(id)?.let { partsOf(it) }.orEmpty() }
    val missingPack = bookState {
        app.missingPack(this, listOfNotNull(tags().getOrNull(id)))
    }
    val pages = bookPages(choice) { chosen, page ->
        val tags = tags()
        val tag = tags.getOrNull(chosen.part ?: id) ?: return@bookPages emptyList()
        val parts = if (chosen.part == null) partsOf(tag) else emptyList()
        tagged(TagQuery(tag, parts, chosen.sort, chosen.era?.let(ERAS::get)), page)
    }

    fun sortBy(order: TagSort) = _choice.update { it.copy(sort = order) }

    fun filterBy(era: Int?) = _choice.update { it.copy(era = era) }

    fun narrowTo(part: Int?) = _choice.update { it.copy(part = part) }

    fun download(language: String, pack: String) = app.download(language, pack)
}

class SeriesViewModel(app: ShelfApp, work: Int) : ShelfViewModel(app) {
    val page = bookState { series(work) }
    val after = bookState(page.filterNotNull()) {
        similar(SimilarRoute(SimilarKind.Saga, listOf(work)), MORE_BOOKS).books
    }
}

class AuthorViewModel(app: ShelfApp, author: Author) : ShelfViewModel(app) {
    val page = bookState { author(author) }
    val facts = moreDetails(page, AuthorPage::facts) {
        app.bookApi.author(author.number, bookLanguage(library.settings.first()))
    }
    private val more = bookPages(flowOf(Unit), firstPage = 1) { _, page ->
        moreByAuthor(author, page)
    }
    val isCutOff = more.isCutOff
    val groups = combine(page, more.books) { page, more ->
        val groups = page?.groups ?: return@combine null
        if (more.isNullOrEmpty()) return@combine groups
        val books = (groups.last().books + more).distinctBy { it.work }
        groups.dropLast(1) + AuthorGroup(null, books)
    }.asState()
    val similar = bookState {
        val route = SimilarRoute(SimilarKind.Writer, listOf(author.number), author.name)
        similar(route, MORE_BOOKS).books
    }

    fun loadMore() {
        val shown = groups.value.orEmpty().sumOf { it.books.size }
        if (shown >= PAGE_BOOKS) more.more()
    }
}

class SimilarViewModel(app: ShelfApp, route: SimilarRoute) : ShelfViewModel(app) {
    val similar = bookState { similar(route) }
}

class TopViewModel(app: ShelfApp, starters: Boolean) : ShelfViewModel(app) {
    val pages = bookPages(flowOf(Unit)) { _, page -> top(starters, page) }
}

@Composable
fun ExploreScreen(navigator: Navigator) {
    val viewModel = shelfViewModel(create = ::ExploreViewModel)
    val genres by viewModel.genres.collectAsStateWithLifecycle()
    val missing by viewModel.missing.collectAsStateWithLifecycle()
    val unreachable by viewModel.unreachable.collectAsStateWithLifecycle()
    val tiles = genres?.tiles.orEmpty()
    val hero = tiles.firstOrNull()
    val tones = tileTones(tiles.map { it.books })

    LazyColumn(contentPadding = screenInsets()) {
        item { LargeTitle(stringResource(R.string.explore)) }
        if (missing == true) {
            item { NoCatalogue { navigator.settings(SettingsPage.Catalogue) } }
            return@LazyColumn
        }
        if (genres == null && unreachable) {
            return@LazyColumn item { Unreachable(viewModel::retry) }
        }
        if (genres == null) return@LazyColumn item { LoadingBar() }
        hero?.let { item { HeroCard(it, tones.first()) { navigator.tag(it.tag.id) } } }
        val rows = tiles.zip(tones).drop(1).chunked(2)
        if (rows.isNotEmpty()) {
            item { SectionHeader(stringResource(R.string.genres)) }
            items(rows, key = { it.first().first.tag.id }) { row ->
                GenreRow(row) { navigator.tag(it) }
            }
        }
        val more = genres?.more.orEmpty()
        if (more.isNotEmpty()) {
            item { SectionHeader(stringResource(R.string.more_genres)) }
            item { TagChips(more, navigator) }
        }
        SECTIONS.forEach { (category, title) ->
            val list = genres?.sections?.get(category) ?: return@forEach
            item { SectionHeader(stringResource(title)) }
            item { TagChips(list, navigator) }
        }
    }
}

@Composable
fun CoverFan(books: List<Book>, width: Dp, modifier: Modifier = Modifier) {
    val placed = books.mapIndexed { rank, book ->
        val spread = if (rank % 2 == 1) -(rank + 1) / 2 else rank / 2
        spread to book
    }
    Box(
        modifier.fillMaxWidth().height(width * 1.6f),
        contentAlignment = Alignment.BottomCenter,
    ) {
        placed.sortedByDescending { abs(it.first) }.forEach { (spread, book) ->
            val step = abs(spread)
            BookCover(
                book,
                width * (1f - step * 0.12f),
                Modifier.offset(x = width * 0.62f * spread, y = -(4.dp * step))
                    .rotate(spread * 6f),
                lift = 10.dp,
            )
        }
    }
}

@Composable
fun Modifier.tintedCard(onClick: () -> Unit): Modifier {
    val colors = Look.colors
    val backdrop = Brush.verticalGradient(listOf(colors.glow, colors.raised))
    return surface().background(backdrop).clickable(onClick = onClick)
}

@Composable
fun tileTones(tiles: List<List<Book>>) =
    distinctTones(tiles.map { books -> books.mapNotNull { coverTone(it) } })

@Composable
private fun HeroCard(genre: Genre, tone: CoverTone?, onClick: () -> Unit) {
    CoverTheme(tone) {
        Column(
            Modifier.padding(horizontal = ScreenPadding)
                .padding(top = 8.dp)
                .tintedCard(onClick)
                .padding(top = 28.dp, bottom = 20.dp, start = 20.dp, end = 20.dp),
        ) {
            CoverFan(genre.books, HeroCover)
            Eyebrow(
                stringResource(R.string.popular),
                Modifier.padding(top = 24.dp),
                color = Look.colors.accent,
            )
            GenreTitle(genre, Look.type.title)
        }
    }
}

@Composable
private fun GenreTitle(genre: Genre, style: TextStyle) =
    CardTitle(genre.tag.label, genre.count, style, genre.parts.map { it.label })

@Composable
fun CardTitle(
    label: String,
    count: Int,
    style: TextStyle,
    parts: List<String> = emptyList(),
) {
    val books = pluralStringResource(R.plurals.books, count, count)
    val detail = listOfNotNull(books, parts.joinToString(", ").ifEmpty { null })
    Column(Modifier.padding(top = 4.dp)) {
        Text(label, style = style, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(
            detail.joinToString(" · "),
            color = Look.colors.soft,
            style = Look.type.note,
            minLines = 2,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun FanCard(
    books: List<Book>,
    tone: CoverTone?,
    modifier: Modifier,
    onClick: () -> Unit,
    title: @Composable () -> Unit,
) = CoverTheme(tone) {
    Column(
        modifier.tintedCard(onClick)
            .padding(top = 20.dp, bottom = 14.dp, start = 14.dp, end = 8.dp),
    ) {
        CoverFan(books.take(CARD_FAN), CardCover)
        Spacer(Modifier.height(14.dp))
        title()
    }
}

@Composable
private fun GenreRow(genres: List<Pair<Genre, CoverTone?>>, onOpen: (Int) -> Unit) {
    Row(
        Modifier.padding(horizontal = ScreenPadding).padding(bottom = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        genres.forEach { (genre, tone) ->
            FanCard(genre.books, tone, Modifier.weight(1f), { onOpen(genre.tag.id) }) {
                GenreTitle(genre, Look.type.subhead)
            }
        }
    }
}

@Composable
private fun TagChips(tags: List<Tag>, navigator: Navigator) =
    Chips(Modifier.padding(horizontal = ScreenPadding)) {
        tags.forEach { tag -> Tag(tag.label) { navigator.tag(tag.id) } }
    }

@Composable
fun TagScreen(id: Int, navigator: Navigator) {
    val viewModel = shelfViewModel { TagViewModel(it, id) }
    val tag by viewModel.tag.collectAsStateWithLifecycle()
    val choice by viewModel.choice.collectAsStateWithLifecycle()
    val (sort, era, part) = choice
    val books by viewModel.pages.books.collectAsStateWithLifecycle()
    val isCutOff by viewModel.pages.isCutOff.collectAsStateWithLifecycle()
    val unreachable by viewModel.unreachable.collectAsStateWithLifecycle()
    val missingPack by viewModel.missingPack.collectAsStateWithLifecycle()
    val downloads by viewModel.downloads.collectAsStateWithLifecycle()
    val offline = loadedSettings()?.isOffline(LocalContext.current) ?: true
    val parts by viewModel.parts.collectAsStateWithLifecycle()
    val readable by viewModel.readable.collectAsStateWithLifecycle()
    var onlyReadable by rememberSaveable { mutableStateOf(false) }
    var options by rememberSaveable { mutableStateOf(false) }
    val shown = books?.filter { !onlyReadable || it.work in readable.orEmpty() }
    Column(Modifier.padding(top = statusBarHeight())) {
        BackBar(navigator::back)
        Text(
            tag?.label.orEmpty(),
            Modifier.padding(horizontal = ScreenPadding).padding(bottom = 14.dp),
            style = Look.type.display,
        )
        FilterRow {
            FilterChip(sort != TagSort.Popular || onlyReadable) { options = true }
            val subgenres = parts.orEmpty()
            if (subgenres.isNotEmpty()) GenreChip(subgenres, part, viewModel::narrowTo)
            EraChip(era, viewModel::filterBy)
        }
        if (shown == null && unreachable) return@Column Unreachable(viewModel::retry)
        val loadMore = { if (!onlyReadable) viewModel.pages.more() }
        BookGrid(
            shown,
            "tag-$id",
            navigator::book,
            isCutOff = isCutOff && !onlyReadable,
            onEnd = loadMore,
        ) {
            val missing = missingPack.takeUnless { offline }
            missingPackFooter(missing, downloads, viewModel::download)
        }
    }
    if (!options) return
    Sheet({ options = false }, stringResource(R.string.sort_filter)) {
        val sorts = TagSort.entries.map { stringResource(it.label) to it }
        ChoiceGroup(stringResource(R.string.sort), sorts, sort, viewModel::sortBy)
        ReadyChip(onlyReadable) { onlyReadable = it }
    }
}

fun LazyGridScope.missingPackFooter(
    missing: Pair<String, String>?,
    downloads: Map<String, Download>,
    onDownload: (String, String) -> Unit,
) {
    val (language, pack) = missing ?: return
    fullWidth {
        MissingPack(pack, downloads["$language-$pack"]) { onDownload(language, pack) }
    }
}

@Composable
private fun MissingPack(pack: String, download: Download?, onDownload: () -> Unit) {
    val label = stringResource(PACKS.getValue(pack))
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        val text = stringResource(R.string.pack_suggestion, label)
        EmptyState(Icons.Rounded.LibraryAdd, text)
        if (download is Download.Running) {
            return@Column Meter(download.progress, Modifier.width(160.dp))
        }
        val action = stringResource(R.string.download_item, label)
        Pill(action, kind = PillKind.Line, onClick = onDownload)
    }
}

private fun LazyGridScope.tagsRow(tags: List<Tag>?, navigator: Navigator) {
    if (tags.isNullOrEmpty()) return
    fullWidth { TagFlow(tags.take(6), navigator) }
}

private fun LazyGridScope.moreRow(
    @StringRes title: Int,
    books: List<Book>?,
    route: SimilarRoute,
    navigator: Navigator,
) {
    if (books.isNullOrEmpty()) return
    fullBleed {
        BookSection(
            stringResource(title), books, "more", navigator::book,
            onMore = { navigator.similar(route) }, shared = false,
        )
    }
}

@Composable
fun SeriesScreen(work: Int, navigator: Navigator) {
    val viewModel = shelfViewModel { SeriesViewModel(it, work) }
    val page by viewModel.page.collectAsStateWithLifecycle()
    val after by viewModel.after.collectAsStateWithLifecycle()
    val unreachable by viewModel.unreachable.collectAsStateWithLifecycle()
    val series = page?.series
    val saved by viewModel.saved.collectAsStateWithLifecycle()
    val hidden = LocalHiding.current.works
    val books = series?.books?.filterNot { it.work in hidden }.orEmpty()
    val entries = saved.orEmpty().associateBy { it.work }
    val read = books.count { entries[it.work]?.isRead == true }
    val labels = Shelf.entries.associateWith { stringResource(it.label) }
    ScreenTheme(coverTone(series?.books?.firstOrNull())) {
        Column(Modifier.glow().padding(top = statusBarHeight())) {
            BackBar(navigator::back) {
                series?.let {
                    val label = R.string.edit_series
                    PageMenu(it.name, seriesWebsite(work), label, "series/$work")
                }
            }
            if (page == null && unreachable) return@Column Unreachable(viewModel::retry)
            BookGrid(
                series?.books,
                "series-$work",
                navigator::book,
                header = {
                    val name = series?.name ?: return@BookGrid
                    val count = books.size
                    fullWidth {
                        val summary = listOf(
                            pluralStringResource(R.plurals.books_in_series, count, count),
                            yearSpan(books),
                            stringResource(R.string.read_of_list, read)
                                .takeIf { read > 0 }.orEmpty(),
                        ).filter { it.isNotEmpty() }.joinToString(" · ")
                        val progress = if (read > 0) read.toFloat() / count else 0f
                        PageHeader(name, summary, progress)
                    }
                    tagsRow(page?.tags, navigator)
                    val about = page?.description?.takeIf { it.isNotBlank() }
                    if (about != null) fullWidth { About(about) }
                },
                footer = {
                    val route = SimilarRoute(SimilarKind.Saga, listOf(work))
                    moreRow(R.string.after_series, after, route, navigator)
                },
                detail = { labels[entries[it.work]?.shelf] ?: it.author },
            )
        }
    }
}

@Composable
private fun About(text: String) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    Text(
        text,
        Modifier
            .padding(bottom = 18.dp)
            .animateContentSize()
            .clickable { expanded = !expanded },
        Look.colors.soft,
        style = Look.type.note,
        textAlign = TextAlign.Center,
        maxLines = if (expanded) Int.MAX_VALUE else 3,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun PageHeader(
    title: String,
    summary: String,
    progress: Float = 0f,
    top: @Composable () -> Unit = {},
) {
    Column(
        Modifier.fillMaxWidth().padding(bottom = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        top()
        Text(title, style = Look.type.display, textAlign = TextAlign.Center)
        Hint(summary)
        if (progress <= 0) return@Column
        Meter(progress, Modifier.padding(top = 4.dp).width(ProgressWidth))
    }
}

@Composable
fun AuthorScreen(author: Author, navigator: Navigator) {
    val viewModel = shelfViewModel { AuthorViewModel(it, author) }
    val groups by viewModel.groups.collectAsStateWithLifecycle()
    val facts by viewModel.facts.collectAsStateWithLifecycle()
    val isCutOff by viewModel.isCutOff.collectAsStateWithLifecycle()
    val page by viewModel.page.collectAsStateWithLifecycle()
    val similar by viewModel.similar.collectAsStateWithLifecycle()
    val unreachable by viewModel.unreachable.collectAsStateWithLifecycle()
    val books = groups?.flatMap { it.books }?.takeIf { page?.isComplete == true }
    val details = listOfNotNull(
        page?.born?.takeIf { it > 0 }?.let { stringResource(R.string.born, it) },
        books?.size?.let { pluralStringResource(R.plurals.books, it, it) },
        books?.let(::yearSpan)?.ifEmpty { null },
    )
    Column(Modifier.padding(top = statusBarHeight())) {
        BackBar(navigator::back) {
            val page = "author/${author.number}"
            PageMenu(author.name, authorWebsite(author), R.string.edit_author, page)
        }
        if (groups == null && unreachable) return@Column Unreachable(viewModel::retry)
        GroupedBookGrid(
            groups,
            "author-${author.number}",
            navigator::book,
            navigator::series,
            isCutOff = isCutOff,
            onEnd = viewModel::loadMore,
            header = {
                fullWidth {
                    PageHeader(author.name, details.joinToString(" · ")) {
                        AuthorAvatar(author, 104.dp, Modifier.padding(bottom = 10.dp))
                    }
                }
                tagsRow(page?.tags, navigator)
                facts?.let { fullBleed { AuthorDetails(it) } }
            },
            footer = {
                val route =
                    SimilarRoute(SimilarKind.Writer, listOf(author.number), author.name)
                moreRow(R.string.readers_also_like, similar, route, navigator)
            },
        )
    }
}

fun seriesWebsite(work: Int) = "$COVER_PROXY/series/$work"

fun bookWebsite(work: Int, language: String) = "$COVER_PROXY/b/$work/$language"

fun authorWebsite(author: Author) =
    "$COVER_PROXY/a/${author.number}".takeIf { author.number < SYNTHETIC }

fun editWebsite(page: String, language: String) =
    "$COVER_PROXY/edit#page=/$page/$language"

@Composable
private fun PageMenu(
    title: String,
    website: String?,
    @StringRes editLabel: Int,
    page: String,
) {
    if (website == null) return
    val language = loadedSettings()?.let(shelfViewModel()::bookLanguage).orEmpty()
    var open by rememberSaveable { mutableStateOf(false) }
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val label = stringResource(R.string.more_options)
    IconAction(Icons.Rounded.MoreVert, label, tint = Look.colors.soft) { open = true }
    if (!open) return
    Sheet({ open = false }, title, padded = false) {
        OptionRow(stringResource(R.string.share), Icons.Rounded.Share) {
            open = false
            context.shareText("$title $website")
        }
        val icon = Icons.AutoMirrored.Rounded.OpenInNew
        OptionRow(stringResource(R.string.open_website), icon) {
            open = false
            uriHandler.openUri(website)
        }
        OptionRow(stringResource(editLabel), Icons.Rounded.Edit) {
            open = false
            uriHandler.openUri(editWebsite(page, language))
        }
    }
}

@Composable
fun SimilarScreen(route: SimilarRoute, navigator: Navigator) {
    val viewModel = shelfViewModel { SimilarViewModel(it, route) }
    val similar by viewModel.similar.collectAsStateWithLifecycle()
    val unreachable by viewModel.unreachable.collectAsStateWithLifecycle()
    val name = similar?.name.orEmpty()
    val title = if (name.isEmpty()) "" else stringResource(R.string.like_title, name)
    Column(Modifier.padding(top = statusBarHeight())) {
        BackBar(navigator::back, title)
        if (similar?.needsConsent == true) return@Column RecommendationConsent()
        if (similar == null && unreachable) return@Column Unreachable(viewModel::retry)
        BookGrid(similar?.books, "like-${route.ids.joinToString("-")}", navigator::book)
    }
}

@Composable
fun TopScreen(starters: Boolean, navigator: Navigator) {
    val viewModel = shelfViewModel { TopViewModel(it, starters) }
    val books by viewModel.pages.books.collectAsStateWithLifecycle()
    val isCutOff by viewModel.pages.isCutOff.collectAsStateWithLifecycle()
    val unreachable by viewModel.unreachable.collectAsStateWithLifecycle()
    val title = if (starters) R.string.start_a_series else R.string.popular
    Column(Modifier.padding(top = statusBarHeight())) {
        BackBar(navigator::back, stringResource(title))
        if (books == null && unreachable) return@Column Unreachable(viewModel::retry)
        BookGrid(
            books,
            "top-$starters",
            navigator::book,
            isCutOff = isCutOff,
            onEnd = viewModel.pages::more,
        )
    }
}
