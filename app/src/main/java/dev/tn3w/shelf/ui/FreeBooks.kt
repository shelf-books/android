package dev.tn3w.shelf.ui

import androidx.annotation.StringRes
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import coil3.compose.LocalPlatformContext
import coil3.request.ImageRequest
import dev.tn3w.shelf.Navigator
import dev.tn3w.shelf.R
import dev.tn3w.shelf.data.*
import java.net.URI

@Composable
fun FreeBookSettings(navigator: Navigator) {
    val (settings, update) = rememberSettings() ?: return
    val offline = settings.isOffline(LocalContext.current)
    val hint = stringResource(R.string.online_libraries_hint)
    val side = Modifier.padding(horizontal = ScreenPadding)
    Hint(hint, side.padding(top = 12.dp))
    if (offline) OfflineNote(side.padding(top = 8.dp))
    val catalogs by shelfViewModel().catalogs.all.collectAsStateWithLifecycle()
    val (bundled, own) = catalogs.partition { it.isBundled }
    SettingsGroup {
        CatalogRows(bundled, navigator, settings, update, enabled = !offline)
        shelfViewModel().sources.bundled.forEach {
            ProviderSwitch(Provider(it), settings, update, enabled = !offline)
        }
        CatalogRows(own, navigator, settings, update, enabled = !offline)
        OwnSourceRows(settings, update, enabled = !offline)
        AddSourceRow()
        ExportSourcesRow()
    }
    DefaultSource(settings, update)
}

@Composable
private fun DefaultSource(settings: Settings, update: SettingsUpdate) {
    val sources = rememberOwnSources(shelfViewModel().bookLanguage(settings))
    if (sources.isEmpty()) return
    var choosing by rememberSaveable { mutableStateOf(false) }
    val title = stringResource(R.string.book_button)
    val options = mapOf("" to stringResource(R.string.start)) +
        sources.associate { it.id to stringResource(R.string.open_from, it.name) }
    val current = settings.defaultSource.takeIf { it in options }.orEmpty()
    SettingsGroup {
        LinkRow(title, options[current]) { choosing = true }
    }
    if (!choosing) return

    Sheet({ choosing = false }, title, padded = false) {
        Column {
            options.forEach { (id, label) ->
                SettingRow(label, onClick = {
                    choosing = false
                    update { it.copy(defaultSource = id) }
                }) { Check(id == current) }
            }
        }
    }
}

@Composable
fun rememberOwnSources(language: String): List<OwnSource> {
    val viewModel = shelfViewModel()
    val recipes by viewModel.sources.own.collectAsStateWithLifecycle()
    val catalogs by viewModel.catalogs.all.collectAsStateWithLifecycle()
    return remember(recipes, catalogs, language) {
        ownSources(recipes, catalogs, language)
    }
}

@Composable
fun OwnSourceSheet(
    book: Book,
    source: OwnSource,
    viewModel: BookViewModel,
    onDismiss: () -> Unit,
) {
    val settings = loadedSettings() ?: return
    val offers by viewModel.offers.collectAsStateWithLifecycle()
    val isbns = bookIsbns(book, source.provider?.usesIsbn == true)
    val language = viewModel.bookLanguage(settings)
    val query = Query(book.title, book.author, language, isbns.orEmpty())
    val covers = settings.onlineCovers
    val failures = remember { mutableStateMapOf<String, Boolean>() }
    val locked = offers.values.any { it is Download.Running }
    val title = stringResource(R.string.open_from, source.name)
    Sheet(
        onDismiss,
        title,
        book.title,
        locked = locked,
        padded = false,
        action = { if (locked) CancelDownload(viewModel) },
    ) {
        if (isbns == null) return@Sheet LoadingBar()
        val providers = listOfNotNull(source.provider)
        Offers(book, query, providers, covers, viewModel, failures, openOnly = true)
        val catalogs = listOfNotNull(source.catalog)
        CatalogOffers(book, query, catalogs, covers, viewModel, failures, openOnly = true)
    }
}

@Composable
fun ProviderSwitch(
    provider: Provider,
    settings: Settings,
    update: SettingsUpdate,
    enabled: Boolean,
    onOpen: (() -> Unit)? = null,
) {
    val on = provider.id in settings.providers
    fun toggle(value: Boolean) = update { it.withProvider(provider.id, value) }
    val language = LocalConfiguration.current.locales[0].language
    val descriptions = provider.recipe.about
    val description = descriptions[language] ?: descriptions["en"]
        ?: stringResource(R.string.provider_own)
    val languages = provider.recipe.languages.map(::nativeName)
    val about = listOf(description) + languages + provider.site
    SettingRow(
        provider.name,
        about.filter { it.isNotEmpty() }.joinToString(" · "),
        enabled = enabled || onOpen != null,
        onClick = onOpen ?: { toggle(!on) },
    ) { Toggle(on, ::toggle, enabled, RowToggle) }
}

@Composable
private fun CancelDownload(viewModel: BookViewModel) = Pill(
    stringResource(R.string.cancel),
    kind = PillKind.Bare,
    onClick = viewModel::cancelDownload,
)

@Composable
fun FreeBookSheet(
    book: Book,
    viewModel: BookViewModel,
    hasFile: Boolean,
    hasAudio: Boolean,
    onDismiss: () -> Unit,
) {
    val (settings, update) = rememberSettings() ?: return
    val language = viewModel.bookLanguage(settings)
    val recipes = allRecipes().filter { Provider(it).serves(language) }
        .filter { if (it.isAudio) !hasAudio else !hasFile }
    val enabled = settings.enabledProviders(recipes).filter { it.serves(language) }
    val allCatalogs by viewModel.catalogs.all.collectAsStateWithLifecycle()
    val catalogs = allCatalogs.filter { !hasFile && it.serves(language) }
    val chosenCatalogs = catalogs.filter { it.id in settings.providers }
    var choosing by rememberSaveable {
        mutableStateOf(enabled.isEmpty() && chosenCatalogs.isEmpty())
    }
    val isbns = bookIsbns(book, enabled.any { it.usesIsbn })
    val query = Query(book.title, book.author, language, isbns.orEmpty())
    val offers by viewModel.offers.collectAsStateWithLifecycle()
    val downloading = offers.values.any { it is Download.Running }
    Sheet(
        onDismiss,
        stringResource(if (hasFile) R.string.free_audiobook else R.string.free_ebook),
        book.title,
        locked = downloading,
        padded = false,
        action = {
            if (downloading) {
                return@Sheet CancelDownload(viewModel)
            }
            if (choosing) return@Sheet
            val sources = stringResource(R.string.free_books_sources)
            Pill(sources, icon = Icons.Rounded.Tune, kind = PillKind.Bare) {
                choosing = true
            }
        },
    ) {
        if (!choosing) {
            if (isbns == null) return@Sheet LoadingBar()
            if (enabled.isEmpty() && chosenCatalogs.isEmpty()) {
                Note(R.string.free_books_no_source)
            }
            val covers = settings.onlineCovers
            val failures = remember { mutableStateMapOf<String, Boolean>() }
            Offers(book, query, enabled, covers, viewModel, failures)
            CatalogOffers(book, query, chosenCatalogs, covers, viewModel, failures)
            val others = catalogs.map { it.id to it.name } +
                recipes.map(::Provider).map { it.id to it.name }
            val fallback = others.filter { it.first !in settings.providers }
            if (failures.values.any { it } && fallback.isNotEmpty()) {
                OtherSources(fallback.map { it.second }) {
                    val ids = fallback.map { it.first }
                    update { it.copy(providers = it.providers + ids) }
                }
            }
            return@Sheet
        }
        SettingsGroup(hint = stringResource(R.string.free_books_choose)) {
            catalogs.forEach { catalog -> CatalogSwitch(catalog, settings, update) }
            recipes.forEach {
                ProviderSwitch(Provider(it), settings, update, enabled = true)
            }
        }
        Pill(
            stringResource(R.string.search),
            Modifier.fillMaxWidth().padding(horizontal = ScreenPadding),
            Icons.Rounded.Search,
            enabled = enabled.isNotEmpty() || chosenCatalogs.isNotEmpty(),
        ) { choosing = false }
    }
}

@Composable
private fun allRecipes(): List<Recipe> {
    val sources = shelfViewModel().sources
    val own by sources.own.collectAsStateWithLifecycle()
    return sources.bundled + own
}

@Composable
private fun bookIsbns(book: Book, catalogue: Boolean): List<String>? {
    val viewModel = shelfViewModel()
    return produceState<List<String>?>(null, book.work, catalogue) {
        value = viewModel.isbnsOf(book, catalogue)
    }.value
}

@Composable
private fun Offers(
    book: Book,
    query: Query,
    providers: List<Provider>,
    covers: Boolean,
    viewModel: BookViewModel,
    failures: MutableMap<String, Boolean>,
    openOnly: Boolean = false,
) {
    val downloads by viewModel.offers.collectAsStateWithLifecycle()
    val results = remember { mutableStateMapOf<Provider, Result<List<Offer>>>() }
    val attempts = remember { mutableStateMapOf<Provider, Int>() }
    providers.forEach { provider ->
        key(provider) {
            LaunchedEffect(attempts[provider]) {
                val found = runSuspendCatching { provider.search(query) }
                results[provider] = found
                val only = found.getOrNull()?.singleOrNull()
                if (openOnly && only != null) viewModel.download(book, only)
            }
        }
    }
    fun retry(provider: Provider) {
        results.remove(provider)
        attempts[provider] = (attempts[provider] ?: 0) + 1
    }

    providers.forEach { provider ->
        val failed = results[provider]?.isFailure == true
        SideEffect { failures[provider.id] = failed }
        SettingsGroup(provider.name) {
            ProviderResult(results[provider], downloads, covers, { retry(provider) }) {
                viewModel.download(book, it)
            }
        }
    }
}

fun Settings.withProvider(id: String, on: Boolean): Settings {
    val others = providers - id
    return copy(providers = if (on) others + id else others)
}

@Composable
private fun CatalogSwitch(catalog: Catalog, settings: Settings, update: SettingsUpdate) {
    val on = catalog.id in settings.providers
    fun toggle(value: Boolean) = update { it.withProvider(catalog.id, value) }
    SettingRow(catalog.name, catalogSummary(catalog), onClick = { toggle(!on) }) {
        Toggle(on, ::toggle, modifier = RowToggle)
    }
}

@Composable
private fun CatalogOffers(
    book: Book,
    query: Query,
    catalogs: List<Catalog>,
    covers: Boolean,
    viewModel: BookViewModel,
    failures: MutableMap<String, Boolean>,
    openOnly: Boolean = false,
) {
    val downloads by viewModel.offers.collectAsStateWithLifecycle()
    val results = remember { mutableStateMapOf<String, Result<List<Entry>>>() }
    val attempts = remember { mutableStateMapOf<String, Int>() }
    catalogs.forEach { catalog ->
        val client = viewModel.catalogs.client(catalog)
        LaunchedEffect(catalog.id, attempts[catalog.id]) {
            val found = runSuspendCatching { client.find(query) }
            results[catalog.id] = found
            val only = found.getOrNull()?.singleOrNull()?.files?.first()
            if (openOnly && only != null) viewModel.download(book, catalog, only)
        }
        val result = results[catalog.id]
        val entries = result?.getOrNull()
        SideEffect { failures[catalog.id] = result?.isFailure == true }
        SettingsGroup(catalog.name) {
            when {
                result == null -> LoadingBar()

                entries == null -> RetryRow(result.exceptionOrNull()) {
                    results.remove(catalog.id)
                    attempts[catalog.id] = (attempts[catalog.id] ?: 0) + 1
                }

                entries.isEmpty() -> SettingRow(stringResource(R.string.free_books_none))

                else -> entries.forEach { entry ->
                    val file = entry.files.first()
                    val cover = entry.cover?.takeIf { covers }
                    val host = cover?.let { URI(it).host }
                    val details = listOf(entry.author, file.format.uppercase())
                    DownloadRow(
                        entry.title,
                        details + fileSize(file.bytes),
                        cover,
                        host?.let(client::authorization),
                        downloads[file],
                    ) { viewModel.download(book, catalog, file) }
                }
            }
        }
    }
}

@Composable
private fun OtherSources(names: List<String>, onSearch: () -> Unit) = Column(
    Modifier.fillMaxWidth().padding(horizontal = ScreenPadding),
    verticalArrangement = Arrangement.spacedBy(6.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
) {
    val label = stringResource(R.string.free_books_search_others)
    Pill(label, Modifier.fillMaxWidth(), onClick = onSearch)
    Hint(names.joinToString(" · "), textAlign = TextAlign.Center)
}

@Composable
fun fileSize(bytes: Long) = listOfNotNull(bytes.takeIf { it > 0 }?.let { bytes(it) })

@Composable
private fun ProviderResult(
    result: Result<List<Offer>>?,
    downloads: Map<Any, Download>,
    covers: Boolean,
    onRetry: () -> Unit,
    onDownload: (Offer) -> Unit,
) {
    val offers = result?.getOrNull()
    when {
        result == null -> LoadingBar()
        offers == null -> RetryRow(result.exceptionOrNull(), onRetry)
        offers.isEmpty() -> SettingRow(stringResource(R.string.free_books_none))
        else -> offers.forEach { OfferRow(it, downloads[it], covers) { onDownload(it) } }
    }
}

@Composable
private fun RetryRow(error: Throwable?, onRetry: () -> Unit) {
    val reason = when (unreachable(error)) {
        Unreachable.Offline -> R.string.free_books_offline
        Unreachable.Blocked -> R.string.free_books_blocked
        Unreachable.Down -> R.string.free_books_down
    }
    val title = stringResource(R.string.free_books_unreachable)
    SettingRow(title, stringResource(reason), onClick = onRetry) {
        val retry = stringResource(R.string.free_books_retry)
        Icon(Icons.Rounded.Refresh, retry, tint = Look.colors.accent)
    }
}

@Composable
private fun OfferRow(
    offer: Offer,
    download: Download?,
    covers: Boolean,
    onClick: () -> Unit,
) {
    val size = fileSize(offer.bytes)
    val details = offer.recording?.let { recording ->
        val seconds = recording.tracks.sumOf { it.millis } / 1000
        val length = duration(seconds, LocalConfiguration.current.locales[0])
        listOf(length) + size + recording.reader
    } ?: (listOf(offer.author, offer.format.uppercase()) + size)
    val cover = offer.cover.takeIf { covers }
    DownloadRow(offer.title, details, cover, null, download, onClick)
}

@Composable
private fun DownloadRow(
    title: String,
    details: List<String>,
    cover: String?,
    authorization: String?,
    download: Download?,
    onClick: () -> Unit,
) {
    val failed = download is Download.Failed
    val action = if (failed) R.string.retry_item else R.string.download_item
    val summary = if (failed) {
        stringResource(R.string.free_books_failed)
    } else {
        details.filter { it.isNotBlank() }.joinToString(" · ")
    }
    MediaRow(title, summary, onClick, { RemoteCover(cover, authorization) }) {
        DownloadState(download, stringResource(action, title))
    }
}

@Composable
fun MediaRow(
    title: String,
    summary: String,
    onClick: () -> Unit,
    leading: @Composable () -> Unit,
    trailing: @Composable () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(start = ScreenPadding, end = 10.dp)
            .padding(vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        leading()
        Column(Modifier.weight(1f)) {
            val ellipsis = TextOverflow.Ellipsis
            Text(title, style = Look.type.subhead, maxLines = 2, overflow = ellipsis)
            if (summary.isNotEmpty()) {
                Text(
                    summary,
                    color = Look.colors.soft,
                    style = Look.type.note,
                    maxLines = 2,
                    overflow = ellipsis,
                )
            }
        }
        Box(Modifier.widthIn(min = 48.dp), contentAlignment = Alignment.Center) {
            trailing()
        }
    }
}

private const val MIN_COVER_PIXELS = 48f

@Composable
fun RemoteCover(
    url: String?,
    authorization: String? = null,
    size: DpSize = DpSize(40.dp, 60.dp),
) = Box(
    Modifier.size(size).clip(Corners.cover).background(Look.colors.sunken),
    contentAlignment = Alignment.Center,
) {
    val book = Icons.AutoMirrored.Rounded.MenuBook
    Icon(book, null, Modifier.size(18.dp), Look.colors.faint)
    if (url == null) return@Box
    val request = ImageRequest.Builder(LocalPlatformContext.current)
        .data(url)
        .authorized(authorization)
    var icon by remember(url) { mutableStateOf(false) }
    AsyncImage(
        request.build(),
        null,
        Modifier.fillMaxSize().alpha(if (icon) 0f else 1f),
        contentScale = ContentScale.Crop,
        onSuccess = { icon = it.painter.intrinsicSize.width < MIN_COVER_PIXELS },
    )
}

@Composable
fun DownloadProgress(value: Float) {
    val progress by animateFloatAsState(value)
    Ring(progress.takeIf { value > 0f })
}

@Composable
fun DownloadState(download: Download?, description: String) {
    if (download is Download.Running) return DownloadProgress(download.progress)
    val failed = download is Download.Failed
    val icon = if (failed) Icons.Rounded.ErrorOutline else Icons.Rounded.Download
    Icon(icon, description, tint = Look.colors.accent)
}

@Composable
private fun Note(@StringRes text: Int) = Hint(
    stringResource(text),
    Modifier.padding(horizontal = ScreenPadding).padding(top = 12.dp),
)
