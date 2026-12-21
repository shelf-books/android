package dev.tn3w.shelf.ui

import android.content.Context
import android.content.Intent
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
import androidx.compose.material.icons.rounded.Block
import androidx.compose.material.icons.rounded.LibraryAdd
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.SearchOff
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

private const val SIMILAR_LIMIT = 40
private const val FAN_POOL = 24
private const val HERO_FAN = 5
private const val CARD_FAN = 3
private val HeroCover = 84.dp
val CardCover = 56.dp

private val SECTIONS = listOf(
    "audience" to R.string.audience,
    "form" to R.string.formats,
    "topic" to R.string.topics,
)
private const val THEME_CHIPS = 24
private const val GENRE_TILES = 6
private val SUBGENRES = mapOf(
    "romance" to listOf("contemporary-romance", "historical-romance", "regency-romance"),
    "fantasy" to listOf("epic-fantasy", "urban-fantasy"),
    "science-fiction" to listOf("space-opera", "dystopian"),
    "mystery" to listOf("crime", "thriller", "cozy-mystery"),
)

private fun Loaded.seedOf(route: SimilarRoute): Pair<String, RecommendSeed>? {
    if (route.kind == SimilarKind.Writer) {
        val author = Author(route.ids.first(), route.name)
        return author.name to RecommendSeed.Writer(author)
    }
    val books = route.ids.mapNotNull(::seedBook)
    val first = books.firstOrNull() ?: return null
    return when {
        route.kind == SimilarKind.Saga ->
            (recommender.series(first)?.name ?: first.title) to RecommendSeed.Saga(first)

        books.size == 1 -> first.title to RecommendSeed.Work(first)

        else -> books.joinToString(", ") { it.title } to RecommendSeed.Mix(books)
    }
}

data class Genre(
    val tag: Tag,
    val books: List<Book>,
    val count: Int,
    val parts: List<Tag> = emptyList(),
)

internal fun parentGenres(tags: List<Tag>): List<Tag> {
    val folded = SUBGENRES.values.flatten()
    return tags.filter { it.slug !in folded }
}

private fun Loaded.partsOf(tag: Tag) = SUBGENRES[tag.slug].orEmpty()
    .mapNotNull { catalogue.tagBySlug[it] }
    .filter { catalogue.tagCount(it.id) > 0 }

private fun Loaded.genres(tags: List<Tag>): List<Genre> {
    val shown = mutableSetOf<Int>()
    return tags.map { tag ->
        val parts = partsOf(tag)
        val ids = parts.map { it.id }
        val books = recommender.popular(FAN_POOL, tag.id, parts = ids)
            .asSequence()
            .filter { shown.add(it.work) }
            .take(HERO_FAN)
            .toList()
        val count = catalogue.genreWorks(listOf(tag.id) + ids).size
        Genre(tag, books, count, parts)
    }
}

class ExploreViewModel(app: ShelfApp) : ShelfViewModel(app) {
    val tags = catalogueState {
        val counted = catalogue.tags
            .filter { catalogue.tagCount(it.id) > 0 }
            .sortedByDescending { catalogue.tagCount(it.id) }
        val themes = counted.filter { it.category == THEME }.take(THEME_CHIPS).toSet()
        counted
            .filter { it.category != THEME || it in themes }
            .groupBy { if (it.category == THEME) "topic" else it.category }
    }
    val genres = catalogueState {
        val tags = catalogue.tags
            .filter { it.category == "genre" && catalogue.tagCount(it.id) > 0 }
            .sortedByDescending { catalogue.tagCount(it.id) }
        val parents = parentGenres(tags)
        val tiles = genres(parents.take(GENRE_TILES + 1)).filter { it.books.isNotEmpty() }
        val tiled = tiles.map { it.tag }.toSet()
        tiles to parents.filter { it !in tiled }
    }
    val missing = catalogueState { catalogue.workCount == 0 }
}

fun ShelfApp.missingPack(language: String, tags: List<Tag>): Pair<String, String>? {
    val available = packs.packs(language)
        .filter { it.state == PackState.Available }
        .map { it.pack }
    val pack = tags.mapNotNull(::packFor)
        .flatMap { listOfNotNull(it, PARENT_PACKS[it]) }
        .firstOrNull { it in available } ?: return null
    return language to pack
}

class TagViewModel(app: ShelfApp, id: Int) : ShelfViewModel(app) {
    private val _sort = MutableStateFlow(TagSort.Popular)
    val sort = _sort.asStateFlow()
    private val _era = MutableStateFlow<Int?>(null)
    val era = _era.asStateFlow()
    private val _part = MutableStateFlow<Int?>(null)
    val part = _part.asStateFlow()
    val tag = catalogueState { catalogue.tags.getOrNull(id) }
    val parts =
        catalogueState { catalogue.tags.getOrNull(id)?.let { partsOf(it) }.orEmpty() }
    val missingPack = catalogueState {
        app.missingPack(catalogue.language, listOfNotNull(catalogue.tags.getOrNull(id)))
    }
    val books = combine(loaded.filterNotNull(), sort, era, part) {
            current,
            order,
            chosen,
            pick,
        ->
        val range = chosen?.let(ERAS::get)
        val recommender = current.recommender
        if (pick != null) return@combine recommender.popular(90, pick, order, era = range)
        val tag = current.catalogue.tags.getOrNull(id)
        val parts = tag?.let { current.partsOf(it) }.orEmpty().map { it.id }
        current.recommender.popular(90, id, order, parts = parts, era = range)
    }.asState()

    fun sortBy(order: TagSort) = _sort.update { order }

    fun filterBy(chosen: Int?) = _era.update { chosen }

    fun narrowTo(chosen: Int?) = _part.update { chosen }

    fun download(language: String, pack: String) = app.download(language, pack)
}

class SeriesViewModel(app: ShelfApp, private val work: Int) : ShelfViewModel(app) {
    val series = catalogueState { seriesBooks() }
    val tags = catalogueState {
        commonTags(seriesBooks()?.books.orEmpty(), catalogue.tags).map {
            it.id to it.label
        }
    }
    val description = catalogueState {
        val first = seriesBooks()?.books?.firstOrNull()
        val about = first?.let { catalogueOf(it.work)?.description(it.work) }
        about?.copy(text = withoutVolumePrefix(about.text))
    }
    val after = catalogueState {
        seedBook(work)?.let { recommender.recommended(RecommendSeed.Saga(it)) }
    }

    private fun Loaded.seriesBooks() = book(work)?.let(recommender::series)
}

class AuthorViewModel(app: ShelfApp, author: Author) : ShelfViewModel(app) {
    val groups = catalogueState { recommender.authorShelf(author) }
    val born = catalogueState { catalogue.authorBorn(author) }
    val tags = catalogueState {
        val books = recommender.authorShelf(author).flatMap { it.books }
        commonTags(books, catalogue.tags).map { it.id to it.label }
    }
    val similar = catalogueState { recommender.recommended(RecommendSeed.Writer(author)) }
}

class SimilarViewModel(app: ShelfApp, route: SimilarRoute) : ShelfViewModel(app) {
    val similar = catalogueState {
        val (name, seed) = seedOf(route) ?: return@catalogueState "" to emptyList<Book>()
        name to recommender.recommended(seed, SIMILAR_LIMIT)
    }
}

class TopViewModel(app: ShelfApp, starters: Boolean) : ShelfViewModel(app) {
    val books = catalogueState {
        val limit = SIMILAR_LIMIT
        if (starters) recommender.starters(limit) else recommender.popular(limit)
    }
}

@Composable
fun ExploreScreen(navigator: Navigator) {
    val viewModel = shelfViewModel(create = ::ExploreViewModel)
    val tags by viewModel.tags.collectAsStateWithLifecycle()
    val genres by viewModel.genres.collectAsStateWithLifecycle()
    val missing by viewModel.missing.collectAsStateWithLifecycle()
    val tiles = genres?.first.orEmpty()
    val hero = tiles.firstOrNull()
    val tones = tileTones(tiles.map { it.books })

    LazyColumn(contentPadding = screenInsets()) {
        item { LargeTitle(stringResource(R.string.explore)) }
        if (missing == true) {
            item { NoCatalogue { navigator.settings(SettingsPage.Catalogue) } }
            return@LazyColumn
        }
        hero?.let { item { HeroCard(it, tones.first()) { navigator.tag(it.tag.id) } } }
        val rows = tiles.zip(tones).drop(1).chunked(2)
        if (rows.isNotEmpty()) {
            item { SectionHeader(stringResource(R.string.genres)) }
            items(rows, key = { it.first().first.tag.id }) { row ->
                GenreRow(row) { navigator.tag(it) }
            }
        }
        val more = genres?.second.orEmpty()
        if (more.isNotEmpty()) {
            item { SectionHeader(stringResource(R.string.more_genres)) }
            item { TagChips(more, navigator) }
        }
        SECTIONS.forEach { (category, title) ->
            val list = tags?.get(category) ?: return@forEach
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
private fun GenreRow(genres: List<Pair<Genre, CoverTone?>>, onOpen: (Int) -> Unit) {
    Row(
        Modifier.padding(horizontal = ScreenPadding).padding(bottom = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        genres.forEach { (genre, tone) ->
            CoverTheme(tone) {
                Column(
                    Modifier.weight(1f)
                        .tintedCard { onOpen(genre.tag.id) }
                        .padding(top = 20.dp, bottom = 14.dp, start = 14.dp, end = 8.dp),
                ) {
                    CoverFan(genre.books.take(CARD_FAN), CardCover)
                    Spacer(Modifier.height(14.dp))
                    GenreTitle(genre, Look.type.subhead)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TagChips(tags: List<Tag>, navigator: Navigator) {
    FlowRow(
        Modifier.padding(horizontal = ScreenPadding),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) { tags.forEach { tag -> Tag(tag.label) { navigator.tag(tag.id) } } }
}

@Composable
fun TagScreen(id: Int, navigator: Navigator) {
    val viewModel = shelfViewModel { TagViewModel(it, id) }
    val tag by viewModel.tag.collectAsStateWithLifecycle()
    val sort by viewModel.sort.collectAsStateWithLifecycle()
    val books by viewModel.books.collectAsStateWithLifecycle()
    val missingPack by viewModel.missingPack.collectAsStateWithLifecycle()
    val downloads by viewModel.downloads.collectAsStateWithLifecycle()
    val offline = loadedSettings()?.isOffline(LocalContext.current) ?: true
    val era by viewModel.era.collectAsStateWithLifecycle()
    val part by viewModel.part.collectAsStateWithLifecycle()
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
        BookGrid(shown, "tag-$id", navigator::book, footer = {
            val missing = missingPack.takeUnless { offline }
            missingPackFooter(missing, downloads, viewModel::download)
        })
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
    val series by viewModel.series.collectAsStateWithLifecycle()
    val after by viewModel.after.collectAsStateWithLifecycle()
    val tags by viewModel.tags.collectAsStateWithLifecycle()
    val description by viewModel.description.collectAsStateWithLifecycle()
    ScreenTheme(coverTone(series?.books?.firstOrNull())) {
        Column(Modifier.glow().padding(top = statusBarHeight())) {
            BackBar(navigator::back) {
                series?.let { PageMenu(it.name, seriesWebsite(work)) }
            }
            BookGrid(
                series?.books,
                "series-$work",
                navigator::book,
                header = {
                    val (name, books) = series ?: return@BookGrid
                    val count = books.size
                    fullWidth {
                        val summary = listOf(
                            pluralStringResource(R.plurals.books_in_series, count, count),
                            yearSpan(books),
                        ).filter { it.isNotEmpty() }.joinToString(" · ")
                        PageHeader(name, summary)
                    }
                    if (!tags.isNullOrEmpty()) {
                        fullWidth {
                            TagFlow(tags.orEmpty().take(6), navigator)
                        }
                    }
                    val about = description?.text?.takeIf { it.isNotBlank() }
                    if (about != null) fullWidth { About(about) }
                },
                footer = {
                    val route = SimilarRoute(SimilarKind.Saga, listOf(work))
                    moreRow(R.string.after_series, after, route, navigator)
                },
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
private fun PageHeader(title: String, summary: String, top: @Composable () -> Unit = {}) {
    Column(
        Modifier.fillMaxWidth().padding(bottom = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        top()
        Text(title, style = Look.type.display, textAlign = TextAlign.Center)
        Hint(summary)
    }
}

@Composable
fun AuthorScreen(author: Author, navigator: Navigator) {
    val viewModel = shelfViewModel { AuthorViewModel(it, author) }
    val groups by viewModel.groups.collectAsStateWithLifecycle()
    val born by viewModel.born.collectAsStateWithLifecycle()
    val similar by viewModel.similar.collectAsStateWithLifecycle()
    val tags by viewModel.tags.collectAsStateWithLifecycle()
    val books = groups?.flatMap { it.books }
    val details = listOfNotNull(
        born?.takeIf { it > 0 }?.let { stringResource(R.string.born, it) },
        books?.size?.let { pluralStringResource(R.plurals.books, it, it) },
        books?.let(::yearSpan)?.ifEmpty { null },
    )
    Column(Modifier.padding(top = statusBarHeight())) {
        BackBar(navigator::back) { PageMenu(author.name, authorWebsite(author)) }
        GroupedBookGrid(
            groups,
            "author-${author.number}",
            navigator::book,
            navigator::series,
            header = {
                fullWidth {
                    PageHeader(author.name, details.joinToString(" · ")) {
                        AuthorAvatar(author, 104.dp, Modifier.padding(bottom = 10.dp))
                    }
                }
                if (!tags.isNullOrEmpty()) {
                    fullWidth {
                        TagFlow(tags.orEmpty().take(6), navigator)
                    }
                }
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

fun Context.shareLink(title: String, website: String) {
    val send = Intent(Intent.ACTION_SEND)
        .setType("text/plain")
        .putExtra(Intent.EXTRA_TEXT, "$title $website")
    startActivity(Intent.createChooser(send, null))
}

fun authorWebsite(author: Author) =
    "$COVER_PROXY/a/${author.number}".takeIf { author.number < SYNTHETIC }

@Composable
private fun PageMenu(title: String, website: String?) {
    if (website == null) return
    var open by rememberSaveable { mutableStateOf(false) }
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val label = stringResource(R.string.more_options)
    IconAction(Icons.Rounded.MoreVert, label, tint = Look.colors.soft) { open = true }
    if (!open) return
    Sheet({ open = false }, title, padded = false) {
        OptionRow(stringResource(R.string.share), icon = Icons.Rounded.Share) {
            open = false
            context.shareLink(title, website)
        }
        val icon = Icons.AutoMirrored.Rounded.OpenInNew
        OptionRow(stringResource(R.string.open_website), icon = icon) {
            open = false
            uriHandler.openUri(website)
        }
    }
}

@Composable
fun SimilarScreen(route: SimilarRoute, navigator: Navigator) {
    val similar by shelfViewModel { SimilarViewModel(it, route) }.similar
        .collectAsStateWithLifecycle()
    val name = similar?.first.orEmpty()
    val title = if (name.isEmpty()) "" else stringResource(R.string.like_title, name)
    Column(Modifier.padding(top = statusBarHeight())) {
        BackBar(navigator::back, title)
        BookGrid(similar?.second, "like-${route.ids.joinToString("-")}", navigator::book)
    }
}

@Composable
fun TopScreen(starters: Boolean, navigator: Navigator) {
    val books by shelfViewModel { TopViewModel(it, starters) }.books
        .collectAsStateWithLifecycle()
    val title = if (starters) R.string.start_a_series else R.string.popular
    Column(Modifier.padding(top = statusBarHeight())) {
        BackBar(navigator::back, stringResource(title))
        BookGrid(books, "top-$starters", navigator::book)
    }
}
