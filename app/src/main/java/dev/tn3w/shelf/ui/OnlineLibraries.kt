package dev.tn3w.shelf.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dev.tn3w.shelf.CatalogRoute
import dev.tn3w.shelf.Navigator
import dev.tn3w.shelf.R
import dev.tn3w.shelf.ShelfApp
import dev.tn3w.shelf.data.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import java.io.File
import java.net.URI

private const val AUDIOBOOKSHELF = "Audiobookshelf"
private val SERVER_PRESETS = listOf(
    AUDIOBOOKSHELF to "https://server:13378",
    "Calibre-Web" to "https://server:8083/opds",
    "Calibre" to "http://server:8080/opds",
    "Kavita" to "https://server:5000/api/opds/API-KEY",
    "Komga" to "https://server:25600/opds/v1.2/catalog",
    "BookLore" to "https://server:6060/api/v1/opds",
    "Stump" to "https://server:10801/opds/v1.2/catalog",
    "COPS" to "https://server/cops/feed.php",
    "Ubooquity" to "https://server:2202/opds-books/",
)
private val FREE_PRESETS = listOf(
    "Open Library" to "https://openlibrary.org/opds/",
    "unglue.it" to "https://unglue.it/api/opds/",
)
private val WEB_ADDRESS = Regex("""https?://[^\s/]+.*""")

class LibrariesViewModel(app: ShelfApp) : ShelfViewModel(app) {
    fun save(catalog: Catalog) = detached { catalogs.save(catalog) }

    fun remove(id: String) = detached { catalogs.remove(id) }
}

class CatalogViewModel(app: ShelfApp, private val id: String, private val url: String) :
    ShelfViewModel(app) {
    val catalog = catalogs.all.map { all -> all.firstOrNull { it.id == id } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)
    private val _feed = MutableStateFlow<Feed?>(null)
    val feed = _feed.asStateFlow()
    private val _error = MutableStateFlow<Throwable?>(null)
    val error = _error.asStateFlow()
    private val _loading = MutableStateFlow(false)
    val loading = _loading.asStateFlow()
    private val _files = MutableStateFlow<Map<String, Download>>(emptyMap())
    val files = _files.asStateFlow()

    private fun saved() = catalogs.all.value.firstOrNull { it.id == id }

    private fun client() = saved()?.let(catalogs::client)

    fun authorization(link: String?) =
        link?.toHttpHost()?.let { client()?.authorization(it) }

    fun load() {
        val client = client() ?: return
        val shown = _feed.value
        val first = url.ifEmpty { saved()?.url.orEmpty() }
        val target = if (shown == null) first else shown.next
        if (target == null || _loading.value) return
        _loading.value = true
        _error.value = null
        viewModelScope.launch {
            runSuspendCatching { client.feed(target) }
                .onSuccess { page -> _feed.update { it?.plus(page) ?: page } }
                .onFailure { _error.value = it }
            _loading.value = false
        }
    }

    fun signIn(needed: LoginNeeded, username: String, password: String) {
        val catalog = saved() ?: return
        _error.value = null
        _loading.value = true
        viewModelScope.launch {
            val login = runSuspendCatching {
                catalogs.client(catalog).signIn(needed, username, password)
            }
            login.onSuccess {
                catalogs.save(catalog.copy(logins = catalog.logins + (needed.host to it)))
            }
            _loading.value = false
            login.onFailure { _error.value = (it as? LoginNeeded) ?: needed.failed() }
            if (login.isSuccess) load()
        }
    }

    fun details(index: Int, onLoaded: () -> Unit) {
        val client = client() ?: return
        val url = _feed.value?.entries?.getOrNull(index)?.details ?: return
        viewModelScope.launch {
            val found = runSuspendCatching { client.feed(url).entries.single() }
            val entry = found.getOrElse {
                if (it is LoginNeeded) _error.value = it
                return@launch app.show(R.string.free_books_unreachable)
            }
            _feed.update { feed ->
                val entries = feed?.entries?.toMutableList() ?: return@update feed
                feed.copy(entries = entries.apply { set(index, entry) })
            }
            onLoaded()
        }
    }

    fun stream(entry: Entry) =
        detached { app.open(library.importAudio(entry.tracks, app::findInCatalogue)) }

    fun download(entry: Entry, file: Acquisition) {
        val client = client() ?: return
        save(file.url) { fetch(client, entry, file, it) }
    }

    fun downloadAudio(entry: Entry) {
        val client = client() ?: return
        save(entry.audioKey) { onProgress ->
            library.downloadAudio(entry.tracks, app::findInCatalogue) { file, target ->
                val index = entry.tracks.indexOf(file)
                val space = checkNotNull(target.parentFile).usableSpace
                client.download(file.uri, target, space) {
                    onProgress((index + it) / entry.tracks.size)
                }
            }
        }
    }

    private fun save(key: String, fetch: suspend (onProgress: (Float) -> Unit) -> Int) {
        if (!_files.claim(key)) return
        fun report(progress: Float) =
            _files.update { it + (key to Download.Running(progress)) }
        viewModelScope.launch {
            val work = transfer(::report) { runSuspendCatching { fetch(it) } }
            (work.exceptionOrNull() as? LoginNeeded)?.let { _error.value = it }
            val opened = work.getOrNull()
                ?: return@launch _files.update { it + (key to Download.Failed) }
            report(1f)
            delay(DOWNLOAD_SETTLE_MILLIS)
            _files.update { it - key }
            app.open(opened)
        }
    }

    private suspend fun fetch(
        client: CatalogClient,
        entry: Entry,
        file: Acquisition,
        onProgress: (Float) -> Unit,
    ): Int {
        val target = File.createTempFile("opds", ".${file.format}", app.cacheDir)
        try {
            client.download(file, target, onProgress)
            val find = app::findInCatalogue
            val work = library.importDownload(target, entry.title, entry.author, find)
            return checkNotNull(work)
        } finally {
            target.delete()
        }
    }
}

private val Entry.audioKey
    get() = "audio:${link ?: title}"

private fun Feed.plus(page: Feed) =
    copy(entries = entries + page.entries, next = page.next)

private fun String.toHttpHost() = runCatching { URI(this).host }.getOrNull()

@Composable
fun CatalogRows(
    navigator: Navigator,
    settings: Settings,
    update: SettingsUpdate,
    enabled: Boolean,
) {
    val catalogs by shelfViewModel().catalogs.all.collectAsStateWithLifecycle()
    catalogs.forEach { catalog ->
        val on = catalog.id in settings.providers
        fun toggle(value: Boolean) = update { it.withProvider(catalog.id, value) }
        SettingRow(
            catalog.name,
            catalogSummary(catalog),
            enabled = enabled,
            onClick = { navigator.catalog(catalog.id) },
        ) { if (!catalog.isAudiobookshelf) Toggle(on, ::toggle, enabled, RowToggle) }
    }
}

@Composable
fun catalogSummary(catalog: Catalog) = when (catalog.id) {
    "gutenberg" -> stringResource(R.string.catalog_gutenberg_about)
    "standard-ebooks" -> stringResource(R.string.catalog_standard_ebooks_about)
    else -> catalog.host
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Presets(
    @StringRes title: Int,
    presets: List<Pair<String, String>>,
    onPick: (String, String) -> Unit,
) {
    Eyebrow(stringResource(title))
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) { presets.forEach { (name, url) -> Tag(name) { onPick(name, url) } } }
}

@Composable
fun CatalogDialog(
    initial: Catalog,
    isNew: Boolean,
    onDismiss: () -> Unit,
    onRemove: () -> Unit,
    onSave: (Catalog) -> Unit,
) {
    val login = initial.logins[initial.host]
    var name by rememberSaveable { mutableStateOf(initial.name) }
    var url by rememberSaveable { mutableStateOf(initial.url) }
    var server by rememberSaveable { mutableStateOf(initial.server) }
    var username by rememberSaveable { mutableStateOf(login?.username.orEmpty()) }
    var password by rememberSaveable { mutableStateOf(login?.password.orEmpty()) }
    val validUrl = WEB_ADDRESS.matches(url.trim())
    val cleartext = url.trim().startsWith("http://") && username.isNotBlank()

    fun pick(preset: String, address: String) {
        name = preset
        url = address
        server = if (preset == AUDIOBOOKSHELF) Server.Audiobookshelf else Server.Opds
    }
    fun save() {
        val draft = initial.copy(name = name.trim(), url = url.trim(), server = server)
        val others = initial.logins - draft.host
        val user = username.trim()
        val credentials = Login(user, password).takeIf { user.isNotEmpty() }
        val kept = login?.takeIf { it.token.isNotEmpty() && it.username == user }
        val logins =
            others + listOfNotNull((kept ?: credentials)?.let { draft.host to it })
        onSave(draft.copy(logins = logins))
        onDismiss()
    }
    val heading = if (isNew) R.string.online_library_add else R.string.online_library_edit
    Sheet(onDismiss, stringResource(heading)) {
        if (isNew) {
            Presets(R.string.online_library_servers, SERVER_PRESETS, ::pick)
            Presets(R.string.online_library_free, FREE_PRESETS, ::pick)
        }
        Input(R.string.free_books_name, name) { name = it }
        val address = when (server) {
            Server.Opds -> R.string.online_library_url
            Server.Audiobookshelf -> R.string.online_library_server_url
        }
        val invalid =
            R.string.online_library_url_invalid.takeIf { url.isNotBlank() && !validUrl }
        Input(address, url, KeyboardType.Uri, invalid) { url = it }
        Input(R.string.online_library_username, username) { username = it }
        Input(R.string.online_library_password, password, KeyboardType.Password) {
            password = it
        }
        if (cleartext) {
            val warning = stringResource(R.string.online_library_cleartext)
            Hint(warning, color = Look.colors.danger)
        }
        SheetButtons {
            val quiet = if (isNew) R.string.cancel else R.string.remove
            Pill(
                stringResource(quiet), Modifier.weight(1f),
                kind = PillKind.Line, danger = !isNew,
            ) {
                if (!isNew) onRemove()
                onDismiss()
            }
            Pill(
                stringResource(R.string.save), Modifier.weight(1f),
                enabled = name.isNotBlank() && validUrl, onClick = ::save,
            )
        }
    }
}

@Composable
private fun Input(
    @StringRes label: Int,
    value: String,
    type: KeyboardType = KeyboardType.Text,
    @StringRes error: Int? = null,
    onChange: (String) -> Unit,
) = Field(
    value,
    onChange,
    label = stringResource(label),
    error = error?.let { stringResource(it) },
    secret = type == KeyboardType.Password,
    keyboard = KeyboardOptions(keyboardType = type),
)

@Composable
fun CatalogScreen(route: CatalogRoute, navigator: Navigator) {
    val viewModel = shelfViewModel(key = "${route.id} ${route.url}") {
        CatalogViewModel(it, route.id, route.url)
    }
    val libraries = shelfViewModel(create = ::LibrariesViewModel)
    val catalog by viewModel.catalog.collectAsStateWithLifecycle()
    var editing by rememberSaveable { mutableStateOf(false) }
    val feed by viewModel.feed.collectAsStateWithLifecycle()
    val error by viewModel.error.collectAsStateWithLifecycle()
    val loading by viewModel.loading.collectAsStateWithLifecycle()
    val offline = loadedSettings()?.isOffline(LocalContext.current) == true
    var searching by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var signingIn by rememberSaveable { mutableStateOf(true) }
    var opened by rememberSaveable { mutableStateOf<Int?>(null) }
    val focus = remember { FocusRequester() }
    val needed = error as? LoginNeeded
    val failed = error != null
    LaunchedEffect(offline) { if (!offline && feed == null) viewModel.load() }
    LaunchedEffect(needed) { signingIn = needed != null }
    LaunchedEffect(searching) { if (searching) focus.requestFocus() }
    val title = route.title.ifEmpty { feed?.title.orEmpty() }
        .ifEmpty { catalog?.name.orEmpty() }

    val searchTemplate = feed?.search ?: catalog?.search?.ifEmpty { null }
    val editable = catalog?.takeIf { !it.isBundled && route.url.isEmpty() }

    fun search() {
        val template = searchTemplate ?: return
        if (query.isBlank()) return
        navigator.catalog(route.id, searchUrl(template, query.trim()), query.trim())
    }

    Column(Modifier.padding(top = statusBarHeight())) {
        BackBar(navigator::back, title) {
            val soft = Look.colors.soft
            if (editable != null) {
                val edit = stringResource(R.string.online_library_edit)
                IconAction(Icons.Rounded.Edit, edit, tint = soft) { editing = true }
            }
            if (searchTemplate != null) {
                IconAction(Icons.Rounded.Search, stringResource(R.string.search)) {
                    searching = !searching
                }
            }
        }
        if (searching) {
            SearchField(
                query = query,
                onChange = { query = it },
                hint = stringResource(R.string.online_library_search, title),
                modifier = Modifier.focusRequester(focus),
                onSubmit = ::search,
            )
        }
        val current = feed
        when {
            offline -> EmptyState(
                Icons.Rounded.CloudOff,
                stringResource(R.string.online_library_offline),
            )

            needed != null -> SignInPrompt(needed.realm) { signingIn = true }

            current == null && error != null -> Unreachable(viewModel::load)

            current == null -> LoadingBar()

            current.entries.isEmpty() -> EmptyState(
                Icons.Rounded.LocalLibrary,
                stringResource(R.string.no_results),
            )

            else -> Entries(current, loading, failed, viewModel, navigator, route) {
                opened = it
            }
        }
    }
    if (needed != null && signingIn) {
        SignInDialog(needed, onDismiss = { signingIn = false }) { username, password ->
            viewModel.signIn(needed, username, password)
        }
    }
    editable?.takeIf { editing }?.let {
        CatalogDialog(
            it,
            isNew = false,
            onDismiss = { editing = false },
            onRemove = {
                libraries.remove(it.id)
                navigator.back()
            },
            onSave = libraries::save,
        )
    }
    val entry = opened?.let { feed?.entries?.getOrNull(it) } ?: return
    EntrySheet(entry, viewModel) { opened = null }
}

@Composable
private fun Entries(
    feed: Feed,
    loading: Boolean,
    failed: Boolean,
    viewModel: CatalogViewModel,
    navigator: Navigator,
    route: CatalogRoute,
    onOpen: (Int) -> Unit,
) {
    val covers = loadedSettings()?.onlineCovers == true
    LazyColumn(contentPadding = PaddingValues(bottom = bottomSpace())) {
        itemsIndexed(feed.entries) { index, entry ->
            val cover = entry.cover?.takeIf { covers }
            EntryRow(entry, cover, viewModel.authorization(cover)) {
                val link = entry.link
                when {
                    entry.isDownloadable -> onOpen(index)
                    entry.details != null -> viewModel.details(index) { onOpen(index) }
                    link != null -> navigator.catalog(route.id, link, entry.title)
                }
            }
        }
        if (feed.next == null) return@LazyColumn
        item {
            if (failed && !loading) return@item Unreachable(viewModel::load)
            LaunchedEffect(feed.entries.size) { viewModel.load() }
            LoadingBar()
        }
    }
}

@Composable
private fun EntryRow(
    entry: Entry,
    cover: String?,
    authorization: String?,
    onClick: () -> Unit,
) {
    val details = entry.author.ifEmpty { entry.summary }
    val faint = Look.colors.faint
    MediaRow(
        entry.title,
        details,
        onClick,
        leading = {
            if (cover != null || entry.isBook) {
                RemoteCover(cover, authorization)
            } else {
                Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
                    Icon(Icons.Rounded.Folder, null, tint = faint)
                }
            }
        },
    ) {
        val icon = if (entry.isBook) {
            Icons.Rounded.Download
        } else {
            Icons.AutoMirrored.Rounded.KeyboardArrowRight
        }
        Icon(icon, null, tint = faint)
    }
}

@Composable
private fun EntrySheet(entry: Entry, viewModel: CatalogViewModel, onDismiss: () -> Unit) {
    val files by viewModel.files.collectAsStateWithLifecycle()
    val covers = loadedSettings()?.onlineCovers == true
    val cover = entry.cover?.takeIf { covers }
    val side = Modifier.padding(horizontal = ScreenPadding)
    Sheet(onDismiss, padded = false) {
        Row(side, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            RemoteCover(cover, viewModel.authorization(cover), DpSize(96.dp, 144.dp))
            Column(Modifier.weight(1f)) {
                Text(entry.title, style = Look.type.heading)
                Hint(entry.author, Modifier.padding(top = 4.dp))
            }
        }
        if (entry.summary.isNotEmpty()) {
            Text(
                entry.summary,
                side,
                Look.colors.soft,
                style = Look.type.body,
                maxLines = 12,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Column {
            if (entry.tracks.isNotEmpty()) {
                AudioRows(entry, files[entry.audioKey], viewModel)
            }
            entry.files.forEach { file ->
                FileRow(file, files[file.url]) { viewModel.download(entry, file) }
            }
        }
    }
}

@Composable
private fun AudioRows(entry: Entry, download: Download?, viewModel: CatalogViewModel) {
    val seconds = entry.tracks.sumOf { it.millis } / 1000
    val length = duration(seconds, LocalConfiguration.current.locales[0])
    val accent = Look.colors.accent
    val stream = stringResource(R.string.online_library_stream)
    SettingRow(stream, length, onClick = { viewModel.stream(entry) }) {
        Icon(Icons.Rounded.PlayArrow, stream, tint = accent)
    }
    val failed = download is Download.Failed
    val summary = if (failed) stringResource(R.string.free_books_failed) else length
    val save = stringResource(R.string.online_library_download_audio)
    SettingRow(save, summary, onClick = { viewModel.downloadAudio(entry) }) {
        DownloadState(download, save)
    }
}

@Composable
private fun FileRow(file: Acquisition, download: Download?, onClick: () -> Unit) {
    val failed = download is Download.Failed
    val size = file.bytes.takeIf { it > 0 }?.let { bytes(it) }
    val details = listOfNotNull(file.format.uppercase(), size).joinToString(" · ")
    val summary = if (failed) stringResource(R.string.free_books_failed) else details
    val format = file.format.uppercase()
    SettingRow(file.label.ifEmpty { format }, summary, onClick = onClick) {
        DownloadState(download, stringResource(R.string.download_item, format))
    }
}

@Composable
private fun DownloadState(download: Download?, description: String) {
    if (download is Download.Running) return DownloadProgress(download.progress)
    val failed = download is Download.Failed
    val icon = if (failed) Icons.Rounded.ErrorOutline else Icons.Rounded.Download
    Icon(icon, description, tint = Look.colors.accent)
}

@Composable
private fun Unreachable(onRetry: () -> Unit) = EmptyAction(
    Icons.Rounded.CloudOff,
    stringResource(R.string.free_books_unreachable),
    stringResource(R.string.free_books_retry),
    onRetry,
)

@Composable
private fun SignInPrompt(realm: String, onSignIn: () -> Unit) = EmptyAction(
    Icons.Rounded.Lock,
    stringResource(R.string.sign_in_to, realm),
    stringResource(R.string.sign_in),
    onSignIn,
)

@Composable
private fun SignInDialog(
    needed: LoginNeeded,
    onDismiss: () -> Unit,
    onSignIn: (String, String) -> Unit,
) {
    var username by rememberSaveable { mutableStateOf("") }
    var password by rememberSaveable { mutableStateOf("") }
    Sheet(onDismiss, stringResource(R.string.sign_in_to, needed.realm)) {
        if (needed.failed) {
            Hint(stringResource(R.string.sign_in_failed), color = Look.colors.danger)
        }
        Input(R.string.online_library_username, username) { username = it }
        Input(R.string.online_library_password, password, KeyboardType.Password) {
            password = it
        }
        SheetButtons {
            val cancel = stringResource(R.string.cancel)
            Pill(cancel, Modifier.weight(1f), kind = PillKind.Line, onClick = onDismiss)
            Pill(
                stringResource(R.string.sign_in), Modifier.weight(1f),
                enabled = username.isNotBlank(),
            ) { onSignIn(username.trim(), password) }
        }
    }
}
