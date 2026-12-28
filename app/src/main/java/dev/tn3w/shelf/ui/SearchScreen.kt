// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.ui

import android.Manifest.permission.CAMERA
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.text.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tn3w.shelf.Navigator
import dev.tn3w.shelf.R
import dev.tn3w.shelf.ShelfApp
import dev.tn3w.shelf.data.*
import kotlinx.coroutines.*

private const val LIBRARY_LIMIT = 3
private const val TYPING_MILLIS = 150L
private const val ONLINE_TYPING_MILLIS = 400L

class SearchViewModel(app: ShelfApp) : ShelfViewModel(app) {
    val recent = library.recentSearches.asState()
    val tags = bookState { tags() }
    var results by mutableStateOf<Results?>(null)
        private set
    private var searched: Pair<Books, SearchRequest>? = null
    private var page = 0

    suspend fun search(books: Books, request: SearchRequest): Boolean {
        val wanted = books to request
        if (searched == wanted) return false
        if (!request.isEmpty) {
            delay(if (books.isOnline) ONLINE_TYPING_MILLIS else TYPING_MILLIS)
        }
        results = if (request.isEmpty) {
            null
        } else {
            if (unreachable.value) retry()
            withContext(Dispatchers.Default) { attempt { find(books, request) } }
        }
        page = 0
        searched = wanted.takeIf { results != null || request.isEmpty }
        return true
    }

    private suspend fun find(books: Books, request: SearchRequest): Results {
        val found = books.search(request)
        if (request.query.isNotBlank()) return found
        val tags = request.keywords.wish(books.tags()).tags
        return found.copy(missingPack = app.missingPack(books, tags))
    }

    suspend fun loadMore() {
        val (books, request) = searched ?: return
        val shown = results?.takeIf { it.hasMore } ?: return
        val next = attempt { books.moreResults(request, page + 1) } ?: return
        if (results !== shown) return
        page++
        val all = (shown.books + next).distinctBy { it.work }
        results = shown.copy(books = all, hasMore = next.size == RESULT_PAGE)
    }

    fun remember(query: String) {
        if (query.isNotBlank()) detached { library.remember(query) }
    }

    fun clearSearches() = detached { library.clearSearches() }

    fun download(language: String, pack: String) = app.download(language, pack)
}

@Composable
fun SearchScreen(navigator: Navigator) {
    val viewModel = shelfViewModel(create = ::SearchViewModel)
    val books by viewModel.books.collectAsStateWithLifecycle()
    val tags by viewModel.tags.collectAsStateWithLifecycle()
    val unreachable by viewModel.unreachable.collectAsStateWithLifecycle()
    var attempt by remember { mutableIntStateOf(0) }
    var query by rememberSaveable { mutableStateOf("") }
    var keywords by rememberSaveable { mutableStateOf(Keywords()) }
    var tag by rememberSaveable { mutableStateOf<Int?>(null) }
    var era by rememberSaveable { mutableStateOf<Int?>(null) }
    var sort by rememberSaveable { mutableStateOf(ResultSort.Relevance) }
    var onlyReadable by rememberSaveable { mutableStateOf(false) }
    val readable by viewModel.readable.collectAsStateWithLifecycle()
    val readableOnly = readable.orEmpty().takeIf { onlyReadable }
    fun isShown(book: Book) = readableOnly == null || book.work in readableOnly
    val filter = SearchFilter(tag, era?.let(ERAS::get), sort)
    val filtered = filter.narrows || onlyReadable
    val saved by viewModel.saved.collectAsStateWithLifecycle()
    val recent by viewModel.recent.collectAsStateWithLifecycle()
    var addingOwn by rememberSaveable { mutableStateOf(false) }
    val selection = rememberSelection()
    val focus = LocalFocusManager.current
    val listState = rememberLazyListState()

    LaunchedEffect(query, books, filter, keywords, attempt) {
        val request = SearchRequest(query, filter, keywords)
        if (viewModel.search(books ?: return@LaunchedEffect, request)) {
            listState.scrollToItem(0)
        }
    }

    fun retry() {
        viewModel.retry()
        attempt++
    }

    fun saveQuery() = viewModel.remember(query)

    fun clearFilters() {
        tag = null
        era = null
        sort = ResultSort.Relevance
        onlyReadable = false
    }

    fun pick(chosen: Keywords) {
        saveQuery()
        keywords = chosen
        query = ""
    }

    val owned = saved.orEmpty()
        .filtered(query, readable = readableOnly)
        .take(LIBRARY_LIMIT)
        .takeIf { query.isNotBlank() && keywords.isEmpty }
        .orEmpty()

    val showsScan = loadedSettings()?.scanButton != false
    val onScan = rememberScan(R.string.scan, onScan = navigator::scan)
        .takeIf { showsScan }
    val openBook = { opened: Book, origin: String ->
        saveQuery()
        navigator.book(opened, origin)
    }

    Column(Modifier.padding(top = statusBarHeight()).imePadding()) {
        SelectableTitle(stringResource(R.string.search), selection, navigator)
        SearchField(
            query = query,
            onChange = { query = it },
            hint = stringResource(R.string.search_hint),
            onSubmit = {
                saveQuery()
                focus.clearFocus()
            },
            onScan = onScan,
        )
        KeywordRow(keywords, tags.orEmpty(), { keywords = it })
        val current = viewModel.results
        val searching = query.isNotBlank() || !keywords.isEmpty
        if (current == null && searching && unreachable) {
            return@Column Unreachable(::retry)
        }
        if (current != null) {
            SuggestedKeywords(current.suggested, keywords, ::pick)
            ResultFilters(
                facets = current.facets,
                filter = filter,
                onTag = { tag = it },
                onEra = { era = it },
                onSort = { sort = it },
                onlyReadable = onlyReadable,
                onReadable = { onlyReadable = it },
            )
        }
        if (query.isBlank() && !keywords.isEmpty) {
            val books = current?.books?.filter(::isShown)
            return@Column KeywordResults(viewModel, books, selection, openBook) {
                NoResults(filtered, ::clearFilters)
            }
        }
        val padding = PaddingValues(bottom = bottomSpace())
        LazyColumn(state = listState, contentPadding = padding) {
            if (current == null) {
                onScan?.let { scanRow(it) }
                recentSearches(recent.orEmpty(), { query = it }, viewModel::clearSearches)
                return@LazyColumn
            }
            val nothing = current.authors.isEmpty() && current.books.isEmpty()
            val ownedWorks = owned.map { it.work }.toSet()
            val found = current.books.filter { it.work !in ownedWorks && isShown(it) }
            if (found.isEmpty() && owned.isEmpty() && (nothing || onlyReadable)) {
                item { NoResults(filtered, ::clearFilters) }
            }
            val typed = query.trim().lowercase()
            val completions = current.completions.filter { it != typed }
            items(completions, key = { "completion-$it" }) {
                IconSuggestionRow(Icons.Rounded.Search, it, Modifier.animateItem()) {
                    query = "$it "
                }
            }
            items(current.authors, key = { "author-${it.number}" }) { author ->
                SuggestionRow(
                    author.name,
                    Modifier.animateItem(),
                    onClick = {
                        saveQuery()
                        navigator.author(author)
                    },
                ) { AuthorAvatar(author, 36.dp) }
            }
            val series = current.series.takeUnless { onlyReadable }.orEmpty()
            series(series, navigator, openBook)
            val ownedBooks = owned.map { it.toBook() }
            books(R.string.in_library, ownedBooks, "owned", selection, openBook)
            val grouped = owned.isNotEmpty() || series.isNotEmpty()
            val catalogue = R.string.catalogue.takeIf { grouped }
            books(catalogue, found, "search", selection, openBook)
            if (current.hasMore && !onlyReadable) {
                item(key = "more") {
                    if (unreachable) return@item Unreachable(viewModel::retry)
                    LaunchedEffect(current.books) { viewModel.loadMore() }
                    LoadingBar()
                }
            }
            item(key = "own") {
                IconSuggestionRow(
                    Icons.Rounded.LibraryAdd,
                    stringResource(R.string.add_own_book, query.trim()),
                    Modifier.animateItem(),
                ) { addingOwn = true }
            }
        }
    }
    if (addingOwn) OwnBookSheet(query, navigator) { addingOwn = false }
}

@Composable
private fun KeywordResults(
    viewModel: SearchViewModel,
    books: List<Book>?,
    selection: Selection,
    onOpen: (Book, String) -> Unit,
    noResults: @Composable () -> Unit,
) {
    val missingPack = viewModel.results?.missingPack
    val downloads by viewModel.downloads.collectAsStateWithLifecycle()
    val offline = loadedSettings()?.isOffline(LocalContext.current) ?: true
    val scope = rememberCoroutineScope()
    val unreachable by viewModel.unreachable.collectAsStateWithLifecycle()

    fun loadMore() {
        if (unreachable) viewModel.retry()
        scope.launch { viewModel.loadMore() }
    }

    BookGrid(
        books,
        "keywords",
        onOpen,
        selection,
        isCutOff = unreachable && viewModel.results?.hasMore == true,
        onEnd = ::loadMore,
    ) {
        if (books?.isEmpty() == true && missingPack == null) fullWidth(noResults)
        val missing = missingPack.takeUnless { offline }
        missingPackFooter(missing, downloads, viewModel::download)
    }
}

@Composable
private fun KeywordRow(
    keywords: Keywords,
    tags: List<Tag>,
    onChange: (Keywords) -> Unit,
) {
    if (keywords.isEmpty) return
    FilterRow {
        (keywords.included + keywords.excluded).forEach { id ->
            val label = tags.getOrNull(id)?.label ?: return@forEach
            val excluded = id in keywords.excluded
            Tag(
                label,
                selected = true,
                icon = Icons.Rounded.Block.takeIf { excluded },
                trailing = Icons.Rounded.Close,
                onLongClick = { onChange(keywords.flip(id)) },
            ) { onChange(keywords.remove(id)) }
        }
    }
}

@Composable
private fun SuggestedKeywords(
    suggested: Wish,
    keywords: Keywords,
    onPick: (Keywords) -> Unit,
) {
    if (suggested.tags.isEmpty() && suggested.excluded.isEmpty()) return
    FilterRow {
        Icon(Icons.Rounded.AutoAwesome, null, Modifier.size(18.dp), Look.colors.faint)
        suggested.tags.forEach { tag ->
            Tag(tag.label, onLongClick = { onPick(keywords.exclude(tag.id)) }) {
                onPick(keywords.include(tag.id))
            }
        }
        suggested.excluded.forEach { tag ->
            Tag(tag.label, icon = Icons.Rounded.Block) {
                onPick(keywords.exclude(tag.id))
            }
        }
    }
}

private fun LazyListScope.series(
    series: List<SeriesBooks>,
    navigator: Navigator,
    onOpen: (Book, String) -> Unit,
) = items(series, key = { "series-${it.books.first().work}" }) { (name, books) ->
    val first = books.first().work
    val count = pluralStringResource(R.plurals.books_in_series, books.size, books.size)
    Column(Modifier.animateItem()) {
        BookSection(
            name, books, "series-$first", onOpen, count,
            { navigator.series(first) }, shared = false, curated = false,
        )
    }
}

private fun LazyListScope.books(
    @StringRes header: Int?,
    books: List<Book>,
    origin: String,
    selection: Selection,
    onOpen: (Book, String) -> Unit,
) {
    if (books.isEmpty()) return
    header?.let { item(key = "$origin-header") { SectionHeader(stringResource(it)) } }
    items(books, key = { "$origin-${it.work}" }) { book ->
        Column(Modifier.animateItem()) {
            BookListItem(book, origin, selection = selection, onOpen = onOpen)
        }
    }
}

@Composable
fun EraChip(era: Int?, onEra: (Int?) -> Unit) = FilterMenuChip(
    stringResource(R.string.published),
    ERAS.mapIndexed { index, range -> eraLabel(range) to index },
    era,
    onEra,
)

@Composable
private fun eraLabel(era: IntRange) = when {
    era.first <= 1 -> stringResource(R.string.before_year, era.last + 1)
    era.last >= 9999 -> stringResource(R.string.since_year, era.first)
    else -> "${era.first}–${era.last}"
}

@Composable
private fun ResultFilters(
    facets: List<Tag>,
    filter: SearchFilter,
    onTag: (Int?) -> Unit,
    onEra: (Int?) -> Unit,
    onSort: (ResultSort) -> Unit,
    onlyReadable: Boolean,
    onReadable: (Boolean) -> Unit,
) {
    val sorts = ResultSort.entries - ResultSort.Relevance
    FilterRow {
        FilterMenuChip(
            stringResource(R.string.sort),
            sorts.map { stringResource(it.label) to it },
            filter.sort,
        ) { onSort(it ?: ResultSort.Relevance) }
        if (facets.isNotEmpty()) GenreChip(facets, filter.tag, onTag)
        EraChip(filter.era?.let(ERAS::indexOf), onEra)
        ReadyChip(onlyReadable, onReadable)
    }
}

@Composable
private fun NoResults(filtered: Boolean, onClear: () -> Unit) {
    val text = stringResource(R.string.no_results)
    if (!filtered) return EmptyState(Icons.Rounded.SearchOff, text)
    val clear = stringResource(R.string.clear_filters)
    EmptyAction(Icons.Rounded.SearchOff, text, clear, onClear)
}

@Composable
internal fun rememberScan(
    @StringRes label: Int,
    needsModel: Boolean = true,
    onScan: () -> Unit,
): (() -> Unit)? {
    val context = LocalContext.current
    var denied by rememberSaveable { mutableStateOf(false) }
    val permission = rememberLauncherForActivityResult(RequestPermission()) { granted ->
        if (granted) onScan() else denied = true
    }
    if (denied) CameraDenied(label) { denied = false }
    val manager = context.packageManager
    if (!manager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)) return null
    if (needsModel && !(context.applicationContext as ShelfApp).canScan) return null
    return {
        if (ContextCompat.checkSelfPermission(context, CAMERA) == PERMISSION_GRANTED) {
            onScan()
        } else {
            permission.launch(CAMERA)
        }
    }
}

@Composable
private fun CameraDenied(@StringRes label: Int, onDismiss: () -> Unit) {
    val context = LocalContext.current
    ConfirmSheet(
        stringResource(label),
        stringResource(R.string.camera_denied),
        stringResource(R.string.open_settings),
        onDismiss,
        danger = false,
    ) {
        val app = Uri.fromParts("package", context.packageName, null)
        context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, app))
    }
}

@Composable
fun SearchField(
    query: String,
    onChange: (String) -> Unit,
    hint: String,
    modifier: Modifier = Modifier,
    onSubmit: () -> Unit = {},
    onScan: (() -> Unit)? = null,
    @StringRes scanLabel: Int = R.string.scan,
) = Field(
    query,
    onChange,
    modifier.fillMaxWidth().padding(horizontal = ScreenPadding, vertical = 8.dp),
    hint = hint,
    keyboard = KeyboardOptions(imeAction = ImeAction.Search),
    onDone = onSubmit,
    leading = {
        Icon(Icons.Rounded.Search, null, Modifier.size(20.dp), Look.colors.faint)
    },
    trailing = {
        val soft = Look.colors.soft
        if (query.isNotEmpty()) {
            IconAction(Icons.Rounded.Close, stringResource(R.string.clear), tint = soft) {
                onChange("")
            }
        } else if (onScan != null) {
            val label = stringResource(scanLabel)
            IconAction(Icons.Rounded.CenterFocusWeak, label, onClick = onScan)
        }
    },
)

private fun LazyListScope.scanRow(onScan: () -> Unit) = item(key = "scan") {
    val text = stringResource(R.string.scan_suggestion)
    IconSuggestionRow(Icons.Rounded.CenterFocusWeak, text, onClick = onScan)
}

private fun LazyListScope.recentSearches(
    recent: List<String>,
    onQuery: (String) -> Unit,
    onClear: () -> Unit,
) {
    if (recent.isEmpty()) return
    item {
        Row(verticalAlignment = Alignment.Bottom) {
            Column(Modifier.weight(1f)) { SectionHeader(stringResource(R.string.recent)) }
            Pill(
                stringResource(R.string.clear),
                Modifier.padding(end = 10.dp, bottom = 4.dp),
                kind = PillKind.Bare,
                onClick = onClear,
            )
        }
    }
    items(recent, key = { "recent-$it" }) {
        IconSuggestionRow(Icons.Rounded.Search, it) { onQuery(it) }
    }
}

@Composable
private fun IconSuggestionRow(
    icon: ImageVector,
    text: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    SuggestionRow(text, modifier, onClick) {
        Box(Modifier.size(36.dp), contentAlignment = Alignment.Center) {
            Icon(icon, null, Modifier.size(20.dp), Look.colors.faint)
        }
    }
}

@Composable
private fun SuggestionRow(
    text: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
    leading: @Composable () -> Unit,
) {
    Row(
        modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = ScreenPadding, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        leading()
        Text(
            text,
            Modifier.padding(start = 14.dp),
            style = Look.type.body,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
