// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.OpenDocument
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.List
import androidx.compose.material.icons.automirrored.rounded.PlaylistAdd
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.focus.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.*
import androidx.compose.ui.text.input.*
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import dev.tn3w.shelf.Navigator
import dev.tn3w.shelf.R
import dev.tn3w.shelf.ShelfApp
import dev.tn3w.shelf.data.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

private val ListColumnWidth = 360.dp

class LibraryViewModel(app: ShelfApp) : ShelfViewModel(app) {
    val tagsByWork = bookState(library.saved) { saved ->
        val ids = tags().associate { it.slug to it.id }
        tagsOf(saved.map { it.work })
            .mapValues { (_, tags) -> tags.mapNotNull { ids[it.slug] } }
    }
    val catalogueTags = bookState { tags() }
    val languagesByWork = bookState(library.saved) { saved ->
        saved.associate { it.work to it.language.ifEmpty { languageOf(it.work) } }
    }
    val series =
        bookState(combine(library.saved, library.dismissed, ::Pair)) { (saved, hidden) ->
            val read = saved.filter { it.isRead }.map { it.work }
            startedSeries(seriesAmong(read), saved, hidden)
        }
    val lastRead = library.lastRead.asState()
    val files = combine(library.progress, library.audiobooks, ::filesByFormat).asState()
    val words = library.words.asState()
    val highlights = library.highlights.asState()

    fun importFile(uri: Uri) = app.openFile(uri)

    fun renameList(from: String, to: String?) = detached { library.renameList(from, to) }

    fun toggleList(works: List<Int>, name: String) =
        detached { library.toggleList(works, name) }

    suspend fun findInCatalogue(title: String, author: String) =
        withContext(Dispatchers.Default) { app.findInCatalogue(title, author) }

    fun addOwn(book: Book, shelf: Shelf, image: Uri?) = detached {
        val cover = image?.let { library.saveCover(book.work, it) } ?: 0
        library.place(book.copy(cover = cover), shelf)
    }
}

@Composable
fun libraryViewModel() = shelfViewModel(create = ::LibraryViewModel)

@Composable
fun LibraryScreen(navigator: Navigator) {
    val viewModel = libraryViewModel()
    val saved by viewModel.saved.collectAsStateWithLifecycle()
    val settings = loadedSettings()
    var query by rememberSaveable { mutableStateOf("") }
    var shelf by rememberSaveable { mutableStateOf<Shelf?>(null) }
    val requestedShelf by navigator.requestedShelf.collectAsStateWithLifecycle()
    LaunchedEffect(requestedShelf) {
        shelf = requestedShelf ?: return@LaunchedEffect
        navigator.requestedShelf.value = null
    }
    var tag by rememberSaveable { mutableStateOf<Int?>(null) }
    var onlyReadable by rememberSaveable { mutableStateOf(false) }
    val readable by viewModel.readable.collectAsStateWithLifecycle()
    val readableOnly = readable.orEmpty().takeIf { onlyReadable }
    var onlyLent by rememberSaveable { mutableStateOf(false) }
    var format by rememberSaveable { mutableStateOf<BookFormat?>(null) }
    val files = viewModel.files.collectAsStateWithLifecycle().value.orEmpty()
    val formats = BookFormat.entries.filter { value ->
        value == format || saved.orEmpty().any { it.isHeldAs(value, files) }
    }
    var language by rememberSaveable { mutableStateOf<String?>(null) }
    val languagesByWork by viewModel.languagesByWork.collectAsStateWithLifecycle()
    val languages = languagesByWork?.values.orEmpty().filter(String::isNotEmpty)
    val lists = saved.orEmpty().bookLists()
    val tagsByWork by viewModel.tagsByWork.collectAsStateWithLifecycle()
    val catalogueTags by viewModel.catalogueTags.collectAsStateWithLifecycle()
    val tagLists = tagsByWork?.values?.filterNotNull().orEmpty()
    val genres = (facets(tagLists) + listOfNotNull(tag))
        .distinct()
        .mapNotNull { catalogueTags?.getOrNull(it) }
    val sort = settings?.librarySort ?: LibrarySort.Added
    val listView = settings?.libraryList == true
    val series by viewModel.series.collectAsStateWithLifecycle()
    val words by viewModel.words.collectAsStateWithLifecycle()
    val highlights by viewModel.highlights.collectAsStateWithLifecycle()
    val lastRead by viewModel.lastRead.collectAsStateWithLifecycle()
    val shown = saved
        ?.filtered(
            query,
            shelf,
            tag,
            readable = readableOnly,
            language = language,
            lent = onlyLent,
            format = format,
            files = files,
            languageOf = { languagesByWork?.get(it.work).orEmpty() },
        ) { tagsByWork?.get(it).orEmpty() }
        ?.sorted(sort) { lastRead?.get(it) ?: 0 }
    val picker = rememberLauncherForActivityResult(OpenDocument()) {
        it?.let(viewModel::importFile)
    }
    val import = { picker.launch(arrayOf("*/*")) }
    val scan = rememberScan(R.string.scan, navigator::scan)
    var addingOwn by rememberSaveable { mutableStateOf(false) }
    var adding by rememberSaveable { mutableStateOf(false) }
    var options by rememberSaveable { mutableStateOf(false) }
    var addingToList by rememberSaveable { mutableStateOf(false) }
    val selection = rememberSelection()
    val empty = saved.isNullOrEmpty()

    Column(Modifier.padding(top = statusBarHeight())) {
        SelectableTitle(
            stringResource(R.string.library),
            selection,
            navigator,
            selectionActions = {
                val label = stringResource(R.string.add_to_list)
                IconAction(Icons.AutoMirrored.Rounded.PlaylistAdd, label) {
                    addingToList = true
                }
            },
        ) {
            if (saved.orEmpty().any { it.work in highlights.orEmpty() }) {
                val label = stringResource(R.string.notes)
                IconAction(Icons.Rounded.BorderColor, label, onClick = navigator::notes)
            }
            if (!words.isNullOrEmpty()) {
                val label = stringResource(R.string.words)
                IconAction(Icons.Rounded.School, label, onClick = navigator::words)
            }
            IconAction(Icons.Rounded.Add, stringResource(R.string.add_books)) {
                adding = true
            }
        }
        if (!empty) {
            SearchField(query, { query = it }, stringResource(R.string.search_library))
            FilterRow {
                val active = tag != null || language != null || format != null
                FilterChip(active) { options = true }
                if (onlyReadable || !readable.isNullOrEmpty()) {
                    ReadyChip(onlyReadable) { onlyReadable = it }
                }
                if (onlyLent || saved.orEmpty().any { it.isLent }) {
                    LentChip(onlyLent) { onlyLent = it }
                }
                Shelf.entries.forEach { value ->
                    Tag(stringResource(value.label), selected = value == shelf) {
                        shelf = value.takeIf { it != shelf }
                    }
                }
            }
        }
        val filtering = query.isNotBlank() || shelf != null || tag != null ||
            onlyReadable || onlyLent || language != null || format != null
        val started = series.orEmpty()
        val showRows = !filtering && (lists.isNotEmpty() || started.isNotEmpty())
        val rows = @Composable {
            Column {
                if (lists.isNotEmpty()) ListsRow(lists, navigator::list)
                if (started.isNotEmpty()) SeriesRow(started, navigator::series)
            }
        }
        if (empty && shown != null) {
            EmptyLibrary(navigator::explore, import)
        } else if (shown?.isEmpty() == true) {
            val text = stringResource(R.string.no_results)
            EmptyState(Icons.Rounded.CollectionsBookmark, text)
        }
        if (listView) {
            LibraryList(shown.orEmpty(), navigator, selection) {
                if (showRows) fullWidth(rows)
            }
        } else {
            BookGrid(
                shown?.map { it.toBook() },
                "library",
                navigator::book,
                selection,
                header = { if (showRows) fullBleed(rows) },
                curated = false,
            )
        }
    }
    if (addingOwn) OwnBookSheet("", navigator) { addingOwn = false }
    if (adding) {
        AddBooksSheet(
            onDismiss = { adding = false },
            onScan = scan,
            onOnline = navigator::onlineLibraries,
            onImport = import,
            onOwn = { addingOwn = true },
        )
    }
    if (addingToList && selection.active) {
        val chosen = saved.orEmpty().filter { it.work in selection.works }
        ListSheet(
            chosen.commonLists(),
            lists.map { it.name },
            onToggle = { viewModel.toggleList(selection.works, it) },
            onDismiss = { addingToList = false },
        )
    }
    if (!options) return
    LibraryOptions(
        sort = sort,
        onSort = { chosen -> viewModel.updateSettings { it.copy(librarySort = chosen) } },
        genres = genres,
        tag = tag,
        onTag = { chosen -> tag = chosen.takeIf { it != tag } },
        formats = formats,
        format = format,
        onFormat = { chosen -> format = chosen.takeIf { it != format } },
        languages = (languages + listOfNotNull(language)).distinct()
            .takeIf { it.size > 1 }.orEmpty(),
        language = language,
        onLanguage = { chosen -> language = chosen.takeIf { it != language } },
        list = listView,
        onList = { chosen -> viewModel.updateSettings { it.copy(libraryList = chosen) } },
        onDismiss = { options = false },
    )
}

@Composable
fun ReadyChip(selected: Boolean, onSelect: (Boolean) -> Unit) = Tag(
    stringResource(R.string.ready_to_read),
    selected = selected,
    icon = Icons.Rounded.DownloadDone,
) { onSelect(!selected) }

@Composable
private fun LentChip(selected: Boolean, onSelect: (Boolean) -> Unit) = Tag(
    stringResource(R.string.lent_out),
    selected = selected,
    icon = Icons.Rounded.Handshake,
) { onSelect(!selected) }

@Composable
private fun LibraryOptions(
    sort: LibrarySort,
    onSort: (LibrarySort) -> Unit,
    genres: List<Tag>,
    tag: Int?,
    onTag: (Int) -> Unit,
    formats: List<BookFormat>,
    format: BookFormat?,
    onFormat: (BookFormat) -> Unit,
    languages: List<String>,
    language: String?,
    onLanguage: (String) -> Unit,
    list: Boolean,
    onList: (Boolean) -> Unit,
    onDismiss: () -> Unit,
) = Sheet(onDismiss, stringResource(R.string.sort_filter)) {
    val sorts = LibrarySort.entries.map { stringResource(it.label) to it }
    ChoiceGroup(stringResource(R.string.sort), sorts, sort, onSort)
    if (genres.isNotEmpty()) {
        val labels = genres.map { it.label to it.id }
        ChoiceGroup(stringResource(R.string.genre), labels, tag, onTag)
    }
    onlineGenresNotice()?.let { Hint(it) }
    if (formats.isNotEmpty()) {
        val labels = formats.map { stringResource(it.label) to it }
        ChoiceGroup(stringResource(R.string.formats), labels, format, onFormat)
    }
    if (languages.isNotEmpty()) {
        val labels = languages.map { nativeName(it) to it }.sortedBy { it.first }
        ChoiceGroup(stringResource(R.string.language), labels, language, onLanguage)
    }
    val views = listOf(
        stringResource(R.string.grid_view) to false,
        stringResource(R.string.list_view) to true,
    )
    ChoiceGroup(stringResource(R.string.view), views, list, onList)
}

@Composable
private fun AddBooksSheet(
    onDismiss: () -> Unit,
    onScan: (() -> Unit)?,
    onOnline: () -> Unit,
    onImport: () -> Unit,
    onOwn: () -> Unit,
) = Sheet(onDismiss, stringResource(R.string.add_books), padded = false) {
    Column {
        onScan?.let {
            val camera = Icons.Rounded.CenterFocusWeak
            SheetChoice(R.string.scan, R.string.scan_suggestion, camera, onDismiss, it)
        }
        val online = R.string.online_libraries
        val globe = Icons.Rounded.Public
        SheetChoice(online, R.string.online_hint, globe, onDismiss, onOnline)
        val file = Icons.Rounded.FileOpen
        SheetChoice(R.string.import_book, R.string.import_hint, file, onDismiss, onImport)
        val own = R.string.own_book
        SheetChoice(own, R.string.own_book_hint, Icons.Rounded.Add, onDismiss, onOwn)
    }
}

@Composable
fun GenreChip(genres: List<Tag>, current: Int?, onSelect: (Int?) -> Unit) =
    FilterMenuChip(
        stringResource(R.string.genre),
        genres.map { it.label to it.id },
        current,
        onSelect,
    )

@Composable
private fun LibraryList(
    entries: List<Saved>,
    navigator: Navigator,
    selection: Selection,
    header: LazyGridScope.() -> Unit = {},
) {
    LazyVerticalGrid(
        GridCells.Adaptive(ListColumnWidth),
        contentPadding = PaddingValues(top = 8.dp, bottom = bottomSpace()),
    ) {
        header()
        items(entries, key = { it.work }) { saved ->
            val detail = listOfNotNull(
                saved.author.ifEmpty { null },
                saved.lentTo.ifEmpty { null }
                    ?.let { stringResource(R.string.lent_to, it) },
                saved.finishedOn()?.let { dateLabel(it) }
                    ?: stringResource(saved.shelf.label),
                saved.rating.takeIf { it > 0 }?.let { "★ $it" },
            )
            Column(Modifier.animateItem()) {
                BookListItem(
                    saved.toBook(),
                    "library",
                    detail = detail.joinToString(" · "),
                    selection = selection,
                    onOpen = navigator::book,
                )
            }
        }
    }
}

@Composable
fun OwnBookSheet(query: String, navigator: Navigator, onDismiss: () -> Unit) {
    val viewModel = libraryViewModel()
    var title by rememberSaveable { mutableStateOf(query.trim()) }
    var author by rememberSaveable { mutableStateOf("") }
    var shelf by rememberSaveable { mutableStateOf(Shelf.Reading) }
    var image by rememberSaveable { mutableStateOf<Uri?>(null) }
    val titleFocus = remember { FocusRequester() }
    val authorFocus = remember { FocusRequester() }
    val book = ownBook(title.trim(), author.trim())
    val shownTitle = book.title.ifEmpty { stringResource(R.string.title) }
    val placeholder = book.copy(title = shownTitle)
    var preview by remember { mutableStateOf(placeholder) }
    var match by remember { mutableStateOf<Book?>(null) }
    var useMatch by rememberSaveable { mutableStateOf(true) }
    val found = match?.takeIf { useMatch }
    val words = KeyboardOptions(KeyboardCapitalization.Words, imeAction = ImeAction.Next)
    LaunchedEffect(placeholder) {
        delay(300)
        preview = placeholder
        match = book.title.takeIf(String::isNotEmpty)
            ?.let { viewModel.findInCatalogue(it, book.author) }
    }
    LaunchedEffect(Unit) {
        if (query.isBlank()) titleFocus.requestFocus() else authorFocus.requestFocus()
    }

    fun add() {
        if (book.title.isEmpty()) return
        if (found == null) {
            viewModel.addOwn(book, shelf, image)
        } else {
            viewModel.place(found, shelf)
        }
        onDismiss()
        navigator.book(found ?: book, "own")
    }

    Sheet(onDismiss, stringResource(R.string.own_book)) {
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            if (found != null) return@Box BookCover(found, 112.dp, lift = 10.dp)
            OwnCover(preview, title, author, image) { image = it }
        }
        Field(
            title, { title = it }, Modifier.focusRequester(titleFocus),
            hint = stringResource(R.string.title), keyboard = words,
            onDone = authorFocus::requestFocus,
        )
        Field(
            author, { author = it }, Modifier.focusRequester(authorFocus),
            hint = stringResource(R.string.author), keyboard = words, onDone = ::add,
        )
        match?.let { CatalogueMatch(it, useMatch) { useMatch = it } }
        ShelfPicker(shelf) { shelf = it }
        Pill(
            stringResource(R.string.add), Modifier.fillMaxWidth(),
            enabled = book.title.isNotEmpty(), onClick = ::add,
        )
    }
}

@Composable
private fun EmptyLibrary(onExplore: () -> Unit, onImport: () -> Unit) {
    Column(
        Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        val line = PillKind.Line
        val text = stringResource(R.string.library_empty)
        EmptyState(Icons.Rounded.CollectionsBookmark, text)
        Pill(stringResource(R.string.browse_explore), kind = line, onClick = onExplore)
        Pill(stringResource(R.string.import_book), kind = line, onClick = onImport)
    }
}

@Composable
private fun OwnCover(
    preview: Book,
    title: String,
    author: String,
    image: Uri?,
    onImage: (Uri) -> Unit,
) = EditableCover(title, author, onImage, changing = image != null) {
    if (image == null) return@EditableCover BookCover(preview, 112.dp, lift = 10.dp)
    AsyncImage(
        model = image,
        contentDescription = stringResource(R.string.cover_of, preview.title),
        contentScale = ContentScale.Crop,
        modifier = Modifier.width(112.dp).aspectRatio(2f / 3f),
    )
}

@Composable
private fun CatalogueMatch(book: Book, selected: Boolean, onSelect: (Boolean) -> Unit) {
    val year = book.year.takeIf { it > 0 }?.toString()
    val details = listOfNotNull(book.title, book.author.ifEmpty { null }, year)
    Row(
        Modifier.fillMaxWidth()
            .surface(Corners.well, Look.colors.wash)
            .clickable { onSelect(!selected) }
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(Icons.Rounded.AutoStories, null)
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.found_in_catalogue), style = Look.type.label)
            Hint(details.joinToString(" · "))
        }
        Toggle(selected, null)
    }
}
