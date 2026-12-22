package dev.tn3w.shelf.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.OpenDocument
import androidx.activity.result.contract.ActivityResultContracts.OpenMultipleDocuments
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.*
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dev.tn3w.shelf.Navigator
import dev.tn3w.shelf.R
import dev.tn3w.shelf.ShelfApp
import dev.tn3w.shelf.SimilarKind
import dev.tn3w.shelf.SimilarRoute
import dev.tn3w.shelf.data.*
import dev.tn3w.shelf.openedBook
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

data class Details(
    val book: Book,
    val description: Description,
    val tags: List<Pair<Int, String>>,
    val mayBeFree: Boolean,
    val website: String,
)

private class Fetch(val label: String, val action: () -> Unit)

data class Related(
    val series: SeriesBooks?,
    val byAuthor: List<Book>,
    val similar: List<Book>,
)

class BookViewModel(app: ShelfApp, work: Int) : ShelfViewModel(app) {
    private val _offers = MutableStateFlow<Map<Any, Download>>(emptyMap())
    val offers = _offers.asStateFlow()
    private var transferring: Job? = null
    var findFree by mutableStateOf(false)
    var openFrom by mutableStateOf<String?>(null)
    val details = catalogueState {
        val source = catalogueOf(work) ?: return@catalogueState null
        val book = source.book(work) ?: return@catalogueState null
        val tags = shownTags(book.tags.mapNotNull(source.tags::getOrNull))
            .map { it.id to it.label }
        val born = book.authors.firstOrNull()?.let(source::authorBorn) ?: 0
        val free = mayBePublicDomain(book.year, born)
        val website = bookWebsite(work, source.language)
        Details(book, source.description(work), tags, free, website)
    }
    val related = catalogueState {
        val found = book(work) ?: return@catalogueState null
        Related(
            recommender.series(found),
            recommender.byAuthor(found),
            recommender.recommended(RecommendSeed.Work(seedBook(work) ?: found)),
        )
    }

    fun changeCover(book: Book, shelf: Shelf?, image: Uri) {
        detached {
            if (!book.isLocal) return@detached library.uploadCover(book.work, image)
            val cover = library.saveCover(book.work, image) ?: return@detached
            library.place(book.copy(cover = cover), shelf ?: Shelf.Reading)
        }
    }

    fun chooseCover(work: Int, choice: String?) =
        detached { library.chooseCover(work, choice) }

    suspend fun coverVariants(book: Book): List<String> {
        val language = book.language.ifEmpty {
            loaded.value?.catalogueOf(book.work)?.language.orEmpty()
        }
        val editions = editionCovers(book.work, language)
        return coverVariants(book, isbnsOf(book, catalogue = true), editions)
    }

    fun edit(work: Int, change: (Saved) -> Saved) =
        detached { library.edit(work, change) }

    fun logPage(work: Int, page: Int) = detached { library.logPage(work, page) }

    fun changeHighlight(work: Int, highlight: Highlight, removed: Boolean = false) =
        detached { library.changeHighlights(work) { it.edited(highlight, removed) } }

    fun setHidden(book: Book, hidden: Boolean) = detached {
        if (hidden) library.dismiss(book.work) else library.undismiss(setOf(book.work))
    }

    fun delete(book: Book, keepShelves: Boolean) =
        detached { library.deleteBook(book.work, keepShelves) }

    fun attachAudio(book: Book, shelf: Shelf?, uris: List<Uri>, then: () -> Unit) {
        if (shelf == null) place(book, Shelf.Reading)
        viewModelScope.launch {
            app.audiobooks.attach(book.work, book.title, uris).join()
            if (book.work in library.audiobooks.first()) then()
        }
    }

    fun import(book: Book, uri: Uri) =
        detached { app.open(book.work.takeIf { library.importBook(book, uri) }) }

    fun download(book: Book, offer: Offer) =
        fetch(book, offer) { library.download(book, offer, it) }

    fun download(book: Book, catalog: Catalog, file: Acquisition) = fetch(book, file) {
        library.download(book, catalogs.client(catalog), file, it)
    }

    private fun fetch(book: Book, key: Any, work: suspend ((Float) -> Unit) -> Boolean) {
        if (_offers.value.values.any { it is Download.Running }) return
        fun report(progress: Float) =
            _offers.update { it + (key to Download.Running(progress)) }
        report(0f)
        viewModelScope.launch {
            val result = runCatching {
                transfer(::report) {
                    transferring = currentCoroutineContext().job
                    work(it)
                }
            }
            val error = result.exceptionOrNull()
            if (error is CancellationException) return@launch _offers.update { it - key }
            if (error is NoSpaceException) app.show(R.string.not_enough_space)
            if (result.getOrNull() != true) {
                return@launch _offers.update { it + (key to Download.Failed) }
            }
            _offers.update { it - key }
            findFree = false
            openFrom = null
            if ((key as? Offer)?.recording == null) app.open(book.work)
        }
    }

    fun cancelDownload() {
        transferring?.cancel()
    }
}

@Composable
fun BookScreen(work: Int, origin: String, navigator: Navigator) {
    val viewModel = shelfViewModel { BookViewModel(it, work) }
    val saved by viewModel.library.saved.collectAsStateWithLifecycle(emptyList())
    val details by viewModel.details.collectAsStateWithLifecycle()
    val related by viewModel.related.collectAsStateWithLifecycle()
    val progress by viewModel.library.progress.collectAsStateWithLifecycle(emptyMap())
    val highlights by viewModel.library.highlights.collectAsStateWithLifecycle(emptyMap())
    val entry = saved.firstOrNull { it.work == work }
    val opened = remember(work) { openedBook?.takeIf { it.work == work } }
    val book = details?.book ?: entry?.toBook() ?: opened
    val position = progress[work]
    var confirmDelete by rememberSaveable { mutableStateOf(false) }
    val dismissed by viewModel.library.dismissed.collectAsStateWithLifecycle(emptySet())
    val hidden = work in dismissed
    var menu by rememberSaveable { mutableStateOf(false) }
    val hasFile by produceState(true, position) {
        value = viewModel.library.hasFile(position)
    }
    val picker = rememberLauncherForActivityResult(OpenDocument()) { uri ->
        if (uri != null && book != null) viewModel.import(book, uri)
    }
    val import = { picker.launch(arrayOf("*/*")) }
    val settings = loadedSettings()
    val online = settings?.isOffline(LocalContext.current) == false
    val audiobooks by viewModel.library.audiobooks.collectAsStateWithLifecycle(emptyMap())
    val hasAudio = work in audiobooks
    val canGet = online && !(hasFile && hasAudio) && book?.isLocal == false
    val canFetch = canGet && !hasFile
    val mayBeFree = details?.mayBeFree == true
    val getFree = { viewModel.findFree = true }
    val language = settings?.let(viewModel::bookLanguage).orEmpty()
    val sources = rememberOwnSources(language).takeIf { canFetch }.orEmpty()
    val default = sources.firstOrNull { it.id == settings?.defaultSource }
    val fetch = when {
        default != null -> {
            val label = stringResource(R.string.open_from, default.name)
            Fetch(label) { viewModel.openFrom = default.id }
        }

        canFetch && mayBeFree -> Fetch(stringResource(R.string.get_free_ebook), getFree)

        else -> null
    }
    val uriHandler = LocalUriHandler.current
    val context = LocalContext.current

    ScreenTheme(coverTone(book)) {
        LazyColumn(Modifier.fillMaxSize().glow(), contentPadding = screenInsets()) {
            item {
                BackBar(navigator::back) {
                    if (book == null) return@BackBar
                    val label = stringResource(R.string.more_options)
                    IconAction(Icons.Rounded.MoreVert, label, tint = Look.colors.soft) {
                        menu = true
                    }
                }
            }
            if (book == null) return@LazyColumn
            item {
                val language = entry?.language?.ifEmpty { null } ?: book.language
                BookHeader(
                    book, language, entry?.shelf, position, hasFile, origin, navigator,
                    viewModel, import, fetch,
                )
            }
            val tags = details?.tags.orEmpty()
            if (tags.isNotEmpty()) item { TagFlow(tags, navigator) }
            val description = details?.description?.takeIf { it.text.isNotBlank() }
            if (description != null) {
                item { SectionHeader(stringResource(R.string.about_book)) }
                item { DescriptionText(description) }
            }
            if (entry != null) {
                item { SectionHeader(stringResource(R.string.your_book)) }
                item {
                    YourBookCard(
                        entry,
                        saved.listNames(),
                        navigator::list,
                        onLogPage = { viewModel.logPage(work, it) },
                    ) { viewModel.edit(work, it) }
                }
            }
            val marks = highlights[work].orEmpty().inReadingOrder()
            if (marks.isNotEmpty()) {
                item {
                    val size = marks.size
                    SectionHeader(pluralStringResource(R.plurals.highlights, size, size))
                }
                item {
                    BookHighlights(
                        marks,
                        onSave = { viewModel.changeHighlight(work, it) },
                        onRemove = {
                            viewModel.changeHighlight(work, it, removed = true)
                        },
                    ) {
                        val author = book.authors.joinToString { author -> author.name }
                        context.shareText(quoteText(it, book.title, author), book.title)
                    }
                }
            }
            related?.let { relatedSections(work, book, it, navigator) }
        }
        StatusScrim()
        if (book == null) return@ScreenTheme
        if (menu) {
            val website = details?.website
            val removable = book.isLocal || entry != null || position != null
            BookMenu(
                book, hidden.takeIf { entry == null }, removable, viewModel,
                onImport = import.takeIf { fetch != null },
                sources = sources - setOfNotNull(default),
                onSource = { viewModel.openFrom = it.id },
                onGetAudio = getFree.takeIf { canGet && hasFile && mayBeFree },
                onShare = website?.let { { context.shareText("${book.title} $it") } },
                onWebsite = website?.let { { uriHandler.openUri(it) } },
                onDismiss = { menu = false },
                onRemove = { confirmDelete = true },
            )
        }
        if (viewModel.findFree && canGet) {
            FreeBookSheet(book, viewModel, hasFile, hasAudio) {
                viewModel.findFree = false
            }
        }
        sources.firstOrNull { it.id == viewModel.openFrom }?.let {
            OwnSourceSheet(book, it, viewModel) { viewModel.openFrom = null }
        }
        if (!confirmDelete) return@ScreenTheme
        DeleteSheet(
            book.title,
            fileOnly = !book.isLocal && position != null,
            onDismiss = { confirmDelete = false },
        ) { keepShelves ->
            viewModel.delete(book, keepShelves)
            if (!keepShelves) navigator.back()
        }
    }
}

private fun LazyListScope.relatedSections(
    work: Int,
    book: Book,
    related: Related,
    navigator: Navigator,
) {
    val series = related.series?.takeIf { it.books.size > 1 }
    if (series != null) {
        item {
            val (name, books) = series
            val size = books.size
            val count = pluralStringResource(R.plurals.books_in_series, size, size)
            BookSection(
                name, books, "series", navigator::book, count,
                { navigator.series(work) }, shared = false, curated = false,
            )
        }
    }
    val byAuthor = related.byAuthor
    if (byAuthor.isNotEmpty()) {
        item {
            val author = book.authors.first()
            val title = stringResource(R.string.more_by, author.name)
            BookSection(
                title, byAuthor, "author", navigator::book,
                onMore = { navigator.author(author) }, shared = false,
            )
        }
    }
    val similar = related.similar
    if (similar.isNotEmpty()) {
        item {
            val title = stringResource(R.string.similar)
            val more = {
                navigator.similar(SimilarRoute(SimilarKind.Books, listOf(work)))
            }
            BookSection(
                title, similar, "similar", navigator::book,
                onMore = more, shared = false,
            )
        }
    }
}

@Composable
private fun BookMenu(
    book: Book,
    hidden: Boolean?,
    removable: Boolean,
    viewModel: BookViewModel,
    onImport: (() -> Unit)?,
    sources: List<OwnSource>,
    onSource: (OwnSource) -> Unit,
    onGetAudio: (() -> Unit)?,
    onShare: (() -> Unit)?,
    onWebsite: (() -> Unit)?,
    onDismiss: () -> Unit,
    onRemove: () -> Unit,
) = Sheet(onDismiss, book.title, book.author, padded = false) {
    @Composable
    fun Option(label: Int, icon: ImageVector, action: (() -> Unit)?) {
        if (action == null) return
        OptionRow(stringResource(label), icon) {
            onDismiss()
            action()
        }
    }
    Column {
        Option(R.string.start, Icons.Rounded.FileOpen, onImport)
        sources.forEach {
            OptionRow(stringResource(R.string.open_from, it.name), Icons.Rounded.Dns) {
                onDismiss()
                onSource(it)
            }
        }
        Option(R.string.free_audiobook, Icons.Rounded.Headphones, onGetAudio)
        Option(R.string.share, Icons.Rounded.Share, onShare)
        Option(R.string.open_website, Icons.AutoMirrored.Rounded.OpenInNew, onWebsite)
        if (hidden != null) {
            val icon = if (hidden) Icons.Rounded.Visibility else Icons.Rounded.Block
            val label = if (hidden) R.string.show_again else R.string.not_for_me
            OptionRow(stringResource(label), icon) {
                onDismiss()
                viewModel.setHidden(book, !hidden)
            }
        }
        if (removable) {
            val label = stringResource(R.string.delete_book)
            OptionRow(label, Icons.Rounded.DeleteOutline) {
                onDismiss()
                onRemove()
            }
        }
    }
}

@Composable
private fun DeleteSheet(
    title: String,
    fileOnly: Boolean,
    onDismiss: () -> Unit,
    onDelete: (keepShelves: Boolean) -> Unit,
) = Sheet(onDismiss, stringResource(R.string.delete_book)) {
    fun delete(keepShelves: Boolean) {
        onDismiss()
        onDelete(keepShelves)
    }
    Text(
        stringResource(R.string.delete_book_confirm, title),
        color = Look.colors.soft,
        style = Look.type.body,
    )
    val wide = Modifier.fillMaxWidth()
    Pill(stringResource(R.string.remove), wide, danger = true) {
        delete(keepShelves = false)
    }
    if (fileOnly) {
        Pill(stringResource(R.string.remove_file_only), wide, kind = PillKind.Line) {
            delete(keepShelves = true)
        }
    }
    Pill(stringResource(R.string.cancel), wide, kind = PillKind.Line, onClick = onDismiss)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BookHeader(
    book: Book,
    language: String,
    shelf: Shelf?,
    position: Progress?,
    hasFile: Boolean,
    origin: String,
    navigator: Navigator,
    viewModel: BookViewModel,
    onImport: () -> Unit,
    fetch: Fetch?,
) {
    val audiobooks by viewModel.library.audiobooks.collectAsStateWithLifecycle(emptyMap())
    val hasAudio = book.work in audiobooks
    val audioPicker = rememberLauncherForActivityResult(OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        viewModel.attachAudio(book, shelf, uris) { navigator.reader(book.work) }
    }
    fun listen() {
        if (hasAudio || hasFile) return navigator.reader(book.work, listen = true)
        audioPicker.launch(arrayOf("audio/*"))
    }
    val unplaced = if (book.isLocal) Shelf.Reading else null
    fun place(target: Shelf) =
        viewModel.place(book, if (shelf == target) unplaced else target)
    val covers by viewModel.library.covers.collectAsStateWithLifecycle(emptyMap())
    val coverChoices = CoverChoices(
        { viewModel.coverVariants(book) },
        covers[book.work],
    ) { viewModel.chooseCover(book.work, it) }.takeUnless { book.isLocal }

    Column(
        Modifier.fillMaxWidth().padding(horizontal = ScreenPadding),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        val sharedKey = "$origin-${book.work}"
        val space = Modifier.padding(top = 4.dp, bottom = 26.dp)
        EditableCover(
            book.title,
            book.author,
            { viewModel.changeCover(book, shelf, it) },
            space,
            coverChoices,
            changing = coverChoices != null || (book.isLocal && book.cover != 0),
        ) {
            BookCover(book, 190.dp, sharedKey = sharedKey, lift = 22.dp)
        }
        Text(book.title, style = Look.type.title, textAlign = TextAlign.Center)
        if (book.subtitle.isNotBlank()) {
            Text(
                book.subtitle,
                Modifier.padding(top = 4.dp),
                Look.colors.soft,
                style = Look.type.body,
                textAlign = TextAlign.Center,
            )
        }
        FlowRow(horizontalArrangement = Arrangement.Center) {
            book.authors.filter { it.number > 0 }.forEach { author ->
                Pill(author.name, kind = PillKind.Bare) { navigator.author(author) }
            }
        }
        if (book.isLocal && book.author.isNotBlank()) {
            val gap = Modifier.padding(vertical = 8.dp)
            Text(book.author, gap, style = Look.type.subhead)
        }
        Hint(facts(book, language), textAlign = TextAlign.Center)
        Row(
            Modifier.fillMaxWidth().padding(top = 22.dp, bottom = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val read = Modifier.weight(1f)
            ReadButton(
                book, position, hasFile, fetch, navigator, viewModel, onImport, read,
            )
            val label = stringResource(R.string.listen)
            Pill(label, icon = Icons.Rounded.Headphones, kind = PillKind.Soft) {
                listen()
            }
        }
        ShelfPicker(shelf, onSelect = ::place)
    }
}

@Composable
private fun ReadButton(
    book: Book,
    position: Progress?,
    hasFile: Boolean,
    fetch: Fetch?,
    navigator: Navigator,
    viewModel: BookViewModel,
    onImport: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val fraction = position?.fraction?.takeIf { hasFile }
    val label = when {
        fetch != null -> fetch.label

        !hasFile -> stringResource(R.string.start)

        fraction != null ->
            stringResource(R.string.continue_percent, (fraction * 100).toInt())

        position != null -> stringResource(R.string.resume)

        else -> stringResource(R.string.read)
    }
    Pill(label, modifier, Icons.AutoMirrored.Rounded.MenuBook) {
        if (fetch != null) return@Pill fetch.action()
        if (!hasFile) return@Pill onImport()
        scope.launch {
            navigator.reader(book.work, listen = viewModel.library.isListening(book.work))
        }
    }
}

@Composable
private fun facts(book: Book, language: String): String {
    val readers = book.popularity?.readers?.takeIf { it > 0 }
    return listOfNotNull(
        language.ifEmpty { null }?.let(::nativeName),
        book.year.takeIf { it > 0 }?.toString(),
        ratingLabel(book),
        readers?.let { pluralStringResource(R.plurals.readers, it, it) },
    ).joinToString("  ·  ")
}

@Composable
fun DescriptionText(description: Description) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    Column(Modifier.padding(horizontal = ScreenPadding)) {
        Text(
            description.text,
            style = Look.type.body,
            maxLines = if (expanded) Int.MAX_VALUE else 6,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.animateContentSize().clickable { expanded = !expanded },
        )
        if (description.translated) {
            val translated = stringResource(R.string.machine_translated)
            Hint(translated, Modifier.padding(top = 4.dp))
        }
    }
}

@Composable
fun TagFlow(tags: List<Pair<Int, String>>, navigator: Navigator) = Chips(
    Modifier.fillMaxWidth().padding(horizontal = ScreenPadding).padding(top = 18.dp),
    centered = true,
) { tags.forEach { (id, label) -> Tag(label) { navigator.tag(id) } } }
