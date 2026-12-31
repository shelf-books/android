// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.ui

import android.Manifest.permission.POST_NOTIFICATIONS
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.icu.text.MeasureFormat
import android.icu.util.Measure
import android.icu.util.MeasureUnit
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.view.Window
import android.view.WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.CreateDocument
import androidx.activity.result.contract.ActivityResultContracts.OpenDocument
import androidx.annotation.StringRes
import androidx.compose.animation.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.ScrollScope
import androidx.compose.foundation.gestures.ScrollableDefaults
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.foundation.gestures.TargetedFlingBehavior
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.pager.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Toc
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.*
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.*
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.intl.LocaleList
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import coil3.compose.AsyncImage
import coil3.compose.LocalPlatformContext
import coil3.request.ImageRequest
import dev.tn3w.shelf.Navigator
import dev.tn3w.shelf.Playback
import dev.tn3w.shelf.R
import dev.tn3w.shelf.ShelfApp
import dev.tn3w.shelf.Source
import dev.tn3w.shelf.data.*
import dev.tn3w.shelf.sourceOf
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt
import android.provider.Settings.System as SystemSettings
import androidx.compose.ui.semantics.text as spokenText

internal val PAGE_PADDING = 28.dp
internal val READER_BAR = 72.dp
private const val TURN_DELAY = 600L
private const val TRANSLATOR_THREADS = 4

internal data class Lookup(val word: String, val sentence: String)

internal data class Hits(val query: String = "", val matches: List<Match> = emptyList())

internal sealed interface Opened {
    data class Ready(val progress: Progress, val document: Document) : Opened

    data object Failed : Opened
}

internal class ReaderViewModel(app: ShelfApp, val work: Int, listen: Boolean) :
    ShelfViewModel(app) {
    private val opening = app.scope.async(Dispatchers.IO) {
        runSuspendCatching {
            val progress = checkNotNull(library.progressOf(work))
            Opened.Ready(progress, openDocument(library.bookFile(progress.file)))
        }.getOrDefault(Opened.Failed)
    }
    val text = viewModelScope.async(Dispatchers.IO, CoroutineStart.LAZY) {
        val ready = opening.await() as? Opened.Ready ?: return@async null
        runSuspendCatching { textOf(ready.document) }.getOrNull()
            ?.takeIf { it.sections.any(List<Block>::isNotEmpty) }
    }

    private val passages =
        viewModelScope.async(Dispatchers.Default, CoroutineStart.LAZY) {
            text.await()?.let(::allPassages).orEmpty()
        }

    suspend fun people(section: Int, offset: Int) = withContext(Dispatchers.Default) {
        peopleIn(passages.await().readUntil(section, offset), app.charactersOf(work))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    val opened = library.progress.map { it[work]?.asText == true }
        .distinctUntilChanged()
        .transformLatest {
            emit(null)
            emit(openedAs(it))
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)
    var chrome by mutableStateOf(false)
    var showChapters by mutableStateOf(false)
    var showSearch by mutableStateOf(false)
    var scanning by mutableStateOf(false)
    var listenOpen by mutableStateOf(listen)
    var starting by mutableStateOf(false)
        private set
    private var resumeAudio = listen
    val narrator = app.narrator
    val audiobooks = app.audiobooks
    val narration = combine(narrator.state, audiobooks.state) { speech, audio ->
        audio.takeIf { it.work == work && it.text.isNotEmpty() } ?: speech
    }.stateIn(viewModelScope, SharingStarted.Eagerly, narrator.state.value)
    val hasAudio = library.audiobooks.map { work in it }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)
    var query by mutableStateOf("")
    var pace by mutableStateOf(Pace())
        private set
    private var settledAt = 0L

    @OptIn(FlowPreview::class, ExperimentalCoroutinesApi::class)
    val hits = snapshotFlow { query.trim() }
        .debounce { if (it.length < MIN_QUERY) 0 else SEARCH_DELAY }
        .distinctUntilChanged()
        .mapLatest { needle ->
            if (needle.length < MIN_QUERY) return@mapLatest Hits(needle)
            Hits(needle, text.await()?.find(needle).orEmpty())
        }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.Eagerly, Hits())

    val bookmarks = library.bookmarks.map { it[work].orEmpty() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val stored = library.progress.map { it[work] }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val synced = library.synced.map { it?.takeIf { (synced) -> synced == work }?.second }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private suspend fun openedAs(asText: Boolean): Opened {
        val ready = opening.await() as? Opened.Ready ?: return Opened.Failed
        val document = if (asText) text.await() else null
        val progress = library.progressOf(work) ?: ready.progress
        return Opened.Ready(progress, document ?: ready.document)
    }

    fun showText(progress: Progress) {
        detached {
            library.saveProgress(work, progress.copy(asText = true))
            if (text.await() != null) return@detached
            library.saveProgress(work, progress)
            withContext(Dispatchers.Main) { toast(R.string.no_text) }
        }
    }

    fun showPages(progress: Progress) = save(progress.copy(asText = false), pagesRead = 0)

    fun sync() = app.syncWithKoreader(work)

    fun consumeSynced() = library.consumeSynced()

    fun toggleBookmark(onPage: List<Bookmark>, create: () -> Bookmark) = detached {
        library.changeBookmarks(work) { marks ->
            if (onPage.isEmpty()) marks + create() else marks - onPage.toSet()
        }
    }

    fun removeBookmark(bookmark: Bookmark) = detached {
        library.changeBookmarks(work) { it - bookmark }
    }

    val highlights = library.highlights.map { it[work].orEmpty() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    var editing by mutableStateOf<Editing?>(null)
    var removed by mutableStateOf<Highlight?>(null)
    var defining by mutableStateOf<Lookup?>(null)
    var translating by mutableStateOf<String?>(null)
    var translatesPages by mutableStateOf(false)
    private val translatedPages = mutableMapOf<Pair<String, List<Model>>, String>()
    private val translation = Dispatchers.Default.limitedParallelism(1)
    private var translator: Pair<List<Model>, Translator>? = null
    val words = library.words.asState()
    var footnote by mutableStateOf<String?>(null)
    var followed by mutableStateOf<Progress?>(null)

    suspend fun define(word: String, language: String) = withContext(Dispatchers.IO) {
        runCatching { app.define(word, language) }.getOrNull()
            ?: savedMeaning(word, language)
    }

    private fun savedMeaning(word: String, language: String): String? {
        val key = SavedWord(word, language).key
        return words.value?.firstOrNull { it.key == key }?.definition?.ifEmpty { null }
    }

    suspend fun detectedLanguage() = languageOf(passages.await())

    fun translate(text: String, route: List<Model>) = flow {
        emitAll(translatorOf(route).translate(text))
    }.flowOn(translation)

    fun translatePage(text: String, route: List<Model>) = flow {
        translatedPages[text to route]?.let { return@flow emit(it) }
        var translated = ""
        translate(text, route).collect {
            translated = it
            emit(it)
        }
        translatedPages[text to route] = translated
    }

    private fun translatorOf(route: List<Model>): Translator {
        translator?.let { (opened, translator) ->
            if (opened == route) return translator
            translator.close()
        }
        translator = null
        val files = route.map(app.models::fileOf)
        val opened = Translator(files, route.last().target, TRANSLATOR_THREADS)
        translator = route to opened
        return opened
    }

    fun toggleWord(word: SavedWord, saved: Boolean) = detached {
        if (saved) library.removeWord(word) else library.saveWord(word)
    }

    fun addHighlight(highlight: Highlight) = detached {
        library.changeHighlights(work) { it + highlight }
    }

    fun updateHighlight(highlight: Highlight) = detached {
        library.changeHighlights(work) { it.edited(highlight) }
    }

    fun removeHighlight(highlight: Highlight) {
        editing = null
        removed = highlight
        detached {
            library.changeHighlights(work) { it.edited(highlight, removed = true) }
        }
    }

    fun restoreHighlight() {
        removed?.let(::addHighlight)
        removed = null
    }

    fun exportNotes(uri: Uri, format: NotesFormat) = detached {
        val saved = library.exportNotes(uri, format, work)
        val message = if (saved) R.string.notes_exported else R.string.export_failed
        withContext(Dispatchers.Main) { toast(message) }
    }

    fun copy(text: String) {
        val clipboard = app.getSystemService(ClipboardManager::class.java)
        clipboard.setPrimaryClip(ClipData.newPlainText(text, text))
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) toast(R.string.copied)
    }

    private fun toast(@StringRes message: Int) =
        Toast.makeText(app, message, Toast.LENGTH_SHORT).show()

    fun listen(title: String, build: suspend () -> Source?) {
        viewModelScope.launch {
            starting = true
            start(title, build)
            starting = false
        }
    }

    private suspend fun start(title: String, build: suspend () -> Source?) {
        library.useOverlay(work)
        if (audiobooks.open(work, title)) return audiobooks.play()
        val current = narrator.state.value
        if (current.work == work && current.busy) return
        val source = withContext(Dispatchers.Default) { build() }
            ?: return toast(R.string.no_text)
        narrator.open(work, title, source)
        narrator.play()
    }

    fun importText(book: Book, uri: Uri) = detached {
        app.open(work.takeIf { library.importBook(book, uri) })
    }

    suspend fun canScanPages() = text.await()?.isLatin() == true

    suspend fun pageScanner() = withContext(Dispatchers.Default) {
        PageScanner(recognizer.apply { warmUp() }, passages.await())
    }

    fun scanPage() {
        listOf(narrator, audiobooks).filter { it.state.value.work == work }
            .forEach(Playback::stop)
        scanning = true
    }

    fun openAt(line: Line) {
        scanning = false
        detached {
            val progress = library.progressOf(work) ?: return@detached
            val paged = text.await()?.paged == true
            library.moveTo(work, progress.following(line, paged))
        }
    }

    fun closeSearch() {
        showSearch = false
        query = ""
    }

    private fun isHeard() = listOf(narrator, audiobooks)
        .map { it.state.value }
        .any { it.work == work && it.busy }

    fun shouldResumeAudio(): Boolean {
        val resume = resumeAudio && !isHeard()
        resumeAudio = false
        return resume
    }

    fun save(progress: Progress, pagesRead: Int) {
        detached {
            library.saveProgress(work, progress, pagesRead)
            if (pagesRead > 0) library.startReading(work)
            if (pagesRead > 0 && !isHeard()) {
                library.switchListening(from = work, to = null)
                library.syncAudioTo(work, progress)
            }
        }
    }

    fun settle(pagesTurned: Int) {
        val now = SystemClock.elapsedRealtime()
        if (pagesTurned > 0 && settledAt > 0) {
            pace = pace.turned((now - settledAt) / 1000, pagesTurned)
        }
        settledAt = now
    }

    fun changeFont(change: Float) {
        pace = Pace()
        updateSettings {
            it.copy(fontScale = steppedFontScale(it.fontScale, change))
        }
    }

    fun saveBrightness(brightness: Float) = updateSettings {
        it.copy(readerBrightness = brightness)
    }

    override fun onCleared() {
        app.syncWithKoreader()
        app.scope.launch(translation) { translator?.second?.close() }
        app.scope.launch(Dispatchers.IO) {
            (opening.await() as? Opened.Ready)?.document?.close()
        }
    }
}

@Composable
private fun readerViewModel(work: Int, listen: Boolean) =
    shelfViewModel { ReaderViewModel(it, work, listen) }

@Immutable
internal data class ReaderState(
    val viewModel: ReaderViewModel,
    val title: String,
    val author: String,
    val book: Book?,
    val bookLanguage: String,
    val navigator: Navigator,
    val onFontScale: ((Float) -> Unit)?,
    val volumeKeys: Boolean,
    val scroll: Boolean,
)

internal fun ReaderState.language(settings: Settings) =
    bookLanguage.ifEmpty { viewModel.bookLanguage(settings) }

internal fun pageStep(key: Key, volumeKeys: Boolean, rightToLeft: Boolean) = when (key) {
    Key.PageDown -> 1
    Key.PageUp -> -1
    Key.DirectionRight -> if (rightToLeft) -1 else 1
    Key.DirectionLeft -> if (rightToLeft) 1 else -1
    Key.VolumeDown -> if (volumeKeys) 1 else null
    Key.VolumeUp -> if (volumeKeys) -1 else null
    else -> null
}

private const val MAX_TURN = 3
private val MAX_LINE_WIDTH = 640.dp

internal fun sideMargin(width: Dp, margin: Dp) =
    maxOf(margin, (width - MAX_LINE_WIDTH) / 2)

private val TWO_PAGES_WIDTH = 600.dp
private const val TWO_PAGES_RATIO = 0.8f

internal fun fitsTwoPages(width: Dp, height: Dp) =
    width >= TWO_PAGES_WIDTH && width >= height * TWO_PAGES_RATIO

internal fun Settings.showsTwoPages(width: Dp, height: Dp) =
    twoPages && !scrollPages && fitsTwoPages(width, height)

internal fun spreadsOf(
    count: Int,
    twoPages: Boolean,
    alone: Set<Int> = emptySet(),
): List<IntRange> = buildList {
    var first = 0
    while (first < count) {
        val next = first + 1
        val paired = twoPages && next < count && first !in alone && next !in alone
        val last = if (paired) next else first
        add(first..last)
        first = last + 1
    }
}

internal fun List<IntRange>.indexOfPage(page: Int) =
    indexOfFirst { page <= it.last }.takeIf { it >= 0 } ?: maxOf(0, lastIndex)

private const val MIN_BRIGHTNESS = 0.05f
private const val MAX_LEVEL = 255

private var openReaders = 0

internal fun swipedBrightness(current: Float, dragged: Float, height: Int) =
    (current - dragged / height).coerceIn(MIN_BRIGHTNESS, 1f)

internal fun newPagesRead(previous: Int, settled: Int, furthest: Int) =
    if (settled - previous in 1..MAX_TURN) {
        (settled - maxOf(previous, furthest)).coerceAtLeast(0)
    } else {
        0
    }

internal fun handPagesRead(previous: Int, settled: Int, furthest: Int, spoken: Int?) =
    if (settled == spoken) null else newPagesRead(previous, settled, furthest)

private const val MIN_PAGE_SECONDS = 10L
private const val MAX_PAGE_SECONDS = 600L
private const val PACE_PAGES = 5

data class Pace(val seconds: Long = 0, val pages: Int = 0) {
    fun turned(elapsed: Long, count: Int = 1): Pace {
        if (elapsed / count !in MIN_PAGE_SECONDS..MAX_PAGE_SECONDS) return this
        return Pace(seconds + elapsed, pages + count)
    }

    fun secondsFor(pagesLeft: Int) =
        if (pages < PACE_PAGES) null else seconds * pagesLeft / pages
}

internal data class Jump(val from: Int, val to: Int)

internal fun Jump?.then(from: Int, to: Int) = when {
    from == to -> this
    this?.to == from -> Jump(this.from, to)
    else -> Jump(from, to)
}

internal fun chapterEnd(starts: List<Int>, page: Int, count: Int) =
    starts.filter { it > page }.minOrNull() ?: count

internal fun duration(seconds: Long, locale: Locale): String {
    val minutes = maxOf(1, (seconds + 30) / 60)
    val measures = listOfNotNull(
        Measure(minutes / 60, MeasureUnit.HOUR).takeIf { minutes >= 60 },
        Measure(minutes % 60, MeasureUnit.MINUTE).takeIf { minutes % 60 > 0 },
    )
    return MeasureFormat.getInstance(locale, MeasureFormat.FormatWidth.SHORT)
        .formatMeasures(*measures.toTypedArray())
}

@Composable
internal fun timeLeft(
    pace: Pace,
    chapters: List<Pair<String, Int>>,
    page: Int,
    count: Int,
): String? {
    val book = pace.secondsFor(count - page) ?: return null
    val locale = LocalConfiguration.current.locales[0]
    val bookLeft = stringResource(R.string.book_time_left, duration(book, locale))
    if (chapters.isEmpty()) return bookLeft
    val end = chapterEnd(chapters.map { it.second }, page, count)
    val chapter = pace.secondsFor(end - page) ?: return bookLeft
    return stringResource(R.string.chapter_time_left, duration(chapter, locale)) +
        " · " + bookLeft
}

@Composable
fun ReaderScreen(work: Int, listen: Boolean, navigator: Navigator) {
    val viewModel = readerViewModel(work, listen)
    val settings = loadedSettings() ?: Settings()
    val saved by viewModel.library.saved.collectAsStateWithLifecycle(emptyList())
    val entry = saved.firstOrNull { it.work == work }
    val title = entry?.title.orEmpty()
    val author = entry?.author.orEmpty()
    val opened by viewModel.opened.collectAsStateWithLifecycle()
    LifecycleEventEffect(Lifecycle.Event.ON_START) { viewModel.sync() }

    val book = remember(entry) { entry?.toBook() }
    val language = entry?.language.orEmpty()
    val volumeKeys = settings.volumeKeys
    val scroll = settings.scrollPages
    val state = remember(viewModel, book, language, navigator, volumeKeys, scroll) {
        val font = viewModel::changeFont
        ReaderState(
            viewModel, title, author, book, language, navigator, font, volumeKeys, scroll,
        )
    }
    val page = Look.colors.page(settings.pageColor)
    Palette(page) {
        Box(
            Modifier.fillMaxSize()
                .background(page.paper)
                .screenOn(settings.keepScreenOn),
        ) {
            BrightnessSwipe(
                settings.brightnessSwipe,
                swipe = !settings.scrollPages,
                settings.readerBrightness,
                viewModel::saveBrightness,
            ) {
                when (val current = opened) {
                    null -> Loading()
                    Opened.Failed -> AudioReader(state)
                    is Opened.Ready -> OpenedReader(state, current, settings)
                }
            }
            if (viewModel.scanning) PageScan(viewModel)
        }
    }
}

@Composable
private fun OpenedReader(state: ReaderState, opened: Opened.Ready, settings: Settings) {
    when (val document = opened.document) {
        is TextDocument -> TextReader(state, document, opened.progress, settings)

        is PagedDocument -> {
            val scroll = state.scroll || opensAsStrip(document) ?: return Loading()
            PagedReader(
                state.copy(scroll = scroll),
                document,
                opened.progress,
                settings.copy(scrollPages = scroll),
            )
        }
    }
}

internal fun Modifier.screenOn(on: Boolean) = if (on) keepScreenOn() else this

private fun Window.setBrightness(brightness: Float?) {
    attributes = attributes.apply {
        screenBrightness = brightness ?: BRIGHTNESS_OVERRIDE_NONE
    }
}

private fun Context.systemBrightness(): Float {
    val key = SystemSettings.SCREEN_BRIGHTNESS
    val level = SystemSettings.getInt(contentResolver, key, MAX_LEVEL / 2)
    return level / MAX_LEVEL.toFloat()
}

@Composable
private fun BrightnessSwipe(
    enabled: Boolean,
    swipe: Boolean,
    saved: Float?,
    onSave: (Float) -> Unit,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val window = LocalActivity.current?.window
    val save by rememberUpdatedState(onSave)
    var brightness by remember(saved) {
        mutableStateOf(saved?.coerceAtLeast(MIN_BRIGHTNESS))
    }
    var dragging by remember { mutableStateOf(false) }
    var start by remember { mutableFloatStateOf(0f) }
    var travelled by remember { mutableFloatStateOf(0f) }
    SideEffect { window?.setBrightness(brightness.takeIf { enabled }) }
    DisposableEffect(window) {
        openReaders++
        onDispose {
            openReaders--
            if (openReaders == 0) window?.setBrightness(null)
        }
    }

    fun finish() {
        dragging = false
        brightness?.let(save)
    }
    val swiping = Modifier.pointerInput(Unit) {
        detectVerticalDragGestures(
            onDragStart = {
                start = brightness ?: context.systemBrightness()
                travelled = 0f
                brightness = start
                dragging = true
            },
            onDragEnd = ::finish,
            onDragCancel = ::finish,
        ) { change, dragged ->
            change.consume()
            travelled += dragged
            brightness = swipedBrightness(start, travelled, size.height)
        }
    }
    Box(if (enabled && swipe) swiping else Modifier) {
        content()
        if (dragging) brightness?.let { BrightnessBadge(it) }
    }
}

@Composable
private fun BoxScope.BrightnessBadge(brightness: Float) {
    val colors = Look.colors
    Row(
        Modifier.align(Alignment.Center)
            .background(colors.ink, CircleShape)
            .padding(horizontal = 18.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Rounded.BrightnessMedium, null, tint = colors.paper)
        val percent = "${(brightness * 100).roundToInt()} %"
        Text(percent, color = colors.paper, style = Look.type.label)
    }
}

@Composable
private fun rememberTextImport(state: ReaderState): () -> Unit {
    val picker = rememberLauncherForActivityResult(OpenDocument()) { uri ->
        val book = state.book
        if (uri != null && book != null) state.viewModel.importText(book, uri)
    }
    return { picker.launch(arrayOf("*/*")) }
}

@Composable
private fun OpenFailed(state: ReaderState) {
    val import = rememberTextImport(state)
    Column(Modifier.windowInsetsPadding(WindowInsets.systemBars)) {
        BackBar(state.navigator::back)
        val failed = stringResource(R.string.open_failed)
        val action = stringResource(R.string.import_book)
        EmptyAction(Icons.Rounded.ErrorOutline, failed, action, import)
    }
}

@Composable
private fun AudioReader(state: ReaderState) {
    val viewModel = state.viewModel
    val hasAudio by viewModel.hasAudio.collectAsStateWithLifecycle()
    if (!hasAudio) return OpenFailed(state)
    val askNotifications = rememberNotificationRequest()
    val import = rememberTextImport(state)
    val start = { viewModel.listen(state.title) { null } }
    LaunchedEffect(state.title) {
        if (state.title.isNotEmpty() && viewModel.shouldResumeAudio()) start()
    }
    ListenScreen(
        state.book,
        state.title,
        viewModel.work,
        onStart = { askNotifications(start) },
        onBack = state.navigator::back,
        onSettings = { state.navigator.settings(SettingsPage.Listening) },
        onImport = import,
    )
}

@Composable
private fun TextReader(
    state: ReaderState,
    document: TextDocument,
    progress: Progress,
    settings: Settings,
) {
    val viewModel = state.viewModel
    val measurer = rememberTextMeasurer(cacheSize = 0)
    val family = readerFontFamily(settings.font)
    val fonts = bookFonts(document, settings.font) ?: return Loading()
    val language = state.language(settings)
    val style = readerStyle(settings, Look.colors.ink, family, language)
    val words by viewModel.words.collectAsStateWithLifecycle()
    val learning = remember(words, language) { LearningWords(words.orEmpty(), language) }
    val margin = settings.margin.dp
    val bookmarks by viewModel.bookmarks.collectAsStateWithLifecycle()
    val highlights by viewModel.highlights.collectAsStateWithLifecycle()
    val hits by viewModel.hits.collectAsStateWithLifecycle()
    var position by remember {
        mutableStateOf((viewModel.stored.value ?: progress).placedIn(document))
    }
    val docked = viewModel.dockHeight()
    val bottom = maxOf(margin, docked)
    val before = remember(document) { charactersBefore(document.sections) }

    BoxWithConstraints(
        Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.systemBars),
    ) {
        val density = LocalDensity.current
        val twoPages = settings.showsTwoPages(maxWidth, maxHeight)
        val pagePixels = constraints.maxWidth / if (twoPages) 2 else 1
        val pageWidth = with(density) { pagePixels.toDp() }
        val side = sideMargin(pageWidth, margin)
        val top = maxOf(margin, READER_BAR)
        val (horizontal, vertical, topPixels) = with(density) {
            Triple(side.roundToPx(), bottom.roundToPx(), top.roundToPx())
        }
        val width = pagePixels - 2 * horizontal
        val height = constraints.maxHeight - vertical - topPixels
        val scroll = state.scroll
        val framed = PaddingValues(side, top, side, bottom)
        val padding = if (scroll) PaddingValues(horizontal = side) else framed
        val pageHeight = with(density) { height.toDp() }
        val noteColor = Look.colors.accent
        val gap = paragraphGap(style, settings)
        val gapPixels = with(density) { gap.roundToPx() }
        val fontPixels = with(density) { style.fontSize.toPx() }
        val paper = Look.colors.paper
        val layout = remember(
            style, paper, noteColor, width, height, gapPixels, fontPixels, scroll, fonts,
        ) {
            PageLayout(
                measurer, style, paper, noteColor, width, height, gapPixels, fontPixels,
                scroll, fonts,
            )
        }
        val pages by produceState<Pagination?>(null, document, layout) {
            val section = position.section
            val opened = withContext(Dispatchers.Default) {
                sectionPages(document, section, layout)
            }
            if (value == null && opened.isNotEmpty()) value = Pagination(opened, false)
            value = Pagination(paginate(document, layout, section to opened), true)
        }
        val rightToLeft = pagesRightToLeft(settings.rightToLeft, document.rightToLeft)
        val pagination = pages ?: return@BoxWithConstraints Loading()
        val current = pagination.pages
        if (current.isEmpty()) return@BoxWithConstraints OpenFailed(state)
        if (!pagination.complete) {
            if (position.listened) return@BoxWithConstraints Loading()
            val page = current[current.indexAt(position.section, position.offset)]
            val start =
                if (rightToLeft) AbsoluteAlignment.TopRight else AbsoluteAlignment.TopLeft
            Box(Modifier.width(pageWidth).align(start)) {
                OpeningPage(document, page, highlights, layout, framed)
            }
            return@BoxWithConstraints
        }
        fun pageOf(progress: Progress): Int {
            val place = progress.placedIn(document)
            if (place.listened) return place.pageIn(current.size)
            return current.indexAt(place.section, place.offset)
        }
        val initial = remember(current) { pageOf(position) }
        val chapters = remember(document, current) {
            document.chapters.map { chapter ->
                chapter.title to current.indexOfFirst { it.section >= chapter.section }
            }
        }
        val marks =
            remember(bookmarks, current) { textMarks(bookmarks, current, document) }
        val origin = Offset(horizontal.toFloat(), if (scroll) 0f else topPixels.toFloat())
        val scrolled = rememberScrolledPages(initial, current.size)
        val spreads = remember(current.size, twoPages) {
            spreadsOf(current.size, twoPages)
        }
        val paged = rememberStoredPager(initial, spreads)
        val pager = if (scroll) scrolled else paged
        LaunchedEffect(pager, initial) {
            if (initial !in pager.shown) pager.scrollToPage(initial)
        }
        val annotator = rememberAnnotator(current, chapters, origin, pager)
        val browser = LocalUriHandler.current
        fun followLink(target: String): Boolean {
            val place = document.placeOf(target)
            if (place == null) return runCatching { browser.openUri(target) }.isSuccess
            val (section, offset) = place
            viewModel.followed = Progress(progress.file, section, offset)
            return true
        }
        val export = rememberNotesExport(state)
        val narration by viewModel.narration.collectAsStateWithLifecycle()
        val narrated = narration.active && narration.work == viewModel.work
        fun spaceAbove(index: Int) = when {
            index == 0 || current[index].continued -> 0.dp
            current[index - 1].section != current[index].section -> SECTION_SPACE
            else -> gap
        }
        fun spacePixels(index: Int) = with(density) { spaceAbove(index).toPx() }
        fun topOffset(index: Int): Int? {
            if (!scroll || narrated || index != pager.currentPage) return null
            val scrolledBy = scrolled.list.firstVisibleItemScrollOffset
            val hidden = maxOf(0f, scrolledBy - spacePixels(index))
            return annotator.stackedText(index)?.lineStartAt(hidden + 1)
        }
        var restored by remember(current, scroll) { mutableStateOf(false) }
        val spokenPage = if (narrated && narration.playing) {
            current.indexAt(narration.section, narration.offset)
        } else {
            null
        }
        FollowSpoken(pager, spokenPage)
        LaunchedEffect(spokenPage, narration.offset) {
            if (!scroll || spokenPage != pager.currentPage) return@LaunchedEffect
            val offset = narration.offset - current[spokenPage].start
            val space = spacePixels(spokenPage)
            scrolled.followText(spokenPage, offset, space, height, annotator)
        }
        fun turnsPage(x: Float) = !scroll &&
            tapAction(x, constraints.maxWidth, viewModel.chrome) != TapAction.Menu

        val zoom = remember { mutableStateOf(Zoom()) }
        LaunchedEffect(zoom.value.zoomed) { if (zoom.value.zoomed) annotator.clear() }
        fun pageProgress(index: Int): Progress {
            val page = current[index]
            val following = current.getOrNull(pager.pagesWith(index).last + 1)
            val start = progress.copy(
                section = page.section,
                offset = page.start,
                page = if (document.paged) page.section else index,
                pages = if (document.paged) document.sections.size else current.size,
                listened = false,
                spoken = 0,
                read = shareRead(before, following),
            )
            val top = if (restored) topOffset(index) else null
            if (top != null) return start.copy(offset = page.start + top)
            val next = following?.let { Progress(progress.file, it.section, it.start) }
            val stored = viewModel.stored.value?.placedIn(document)
            return keptPosition(stored, start, next)
        }
        LaunchedEffect(current, scroll) {
            if (!scroll) return@LaunchedEffect
            val offset = position.offset - current[initial].start
            scrolled.scrollToText(initial, offset, spacePixels(initial), annotator)
            restored = true
            val list = scrolled.list
            snapshotFlow { list.isScrollInProgress to list.firstVisibleItemScrollOffset }
                .drop(1)
                .collect { (moving) ->
                    if (moving) return@collect
                    position = pageProgress(scrolled.currentPage)
                    viewModel.save(position, pagesRead = 0)
                }
        }
        Pages(
            pager,
            state,
            chapters,
            marks,
            search = { onSelect ->
                SearchPanel(
                    viewModel,
                    hits,
                    chapters,
                    pageOf = { current.indexAt(it.section, it.offset) },
                    onSelect = onSelect,
                )
            },
            rightToLeft = rightToLeft,
            spoken = spokenPage,
            scrollPage = ScrollPage(
                PaddingValues(top = top, bottom = pageHeight + bottom - SCROLL_END),
                ::spaceAbove,
            ),
            save = { index -> pageProgress(index).also { position = it } },
            pageOf = ::pageOf,
            notes = { onSelect -> NotesTab(state, current, export, onSelect) },
            people = { shown, onSelect -> PeopleTab(state, current, shown, onSelect) },
            onTap = { first, offset ->
                val spread = if (twoPages) first..first + 1 else first..first
                val point = zoom.value.content(offset)
                val (index, place) = placeIn(spread, point, pagePixels, rightToLeft)
                val handled = annotator.tap(
                    index,
                    place,
                    highlights,
                    onNote = { viewModel.footnote = it },
                    onLink = { followLink(it) },
                ) { viewModel.editing = Editing(it.created) }
                if (handled || turnsPage(offset.x)) return@Pages handled
                val lookup = annotator.markedWordAt(index, place)
                lookup?.let { viewModel.defining = it }
                lookup != null
            },
            onListen = {
                position = pageProgress(pager.currentPage)
                viewModel.listen(state.title) { sourceOf(document, position) }
            },
            onTextView = { viewModel.showPages(pageProgress(pager.currentPage)) }
                .takeIf { document.hasPages },
            textOf = { shown -> pageText(current, shown) },
            highlightsSpoken = true,
            zoom = zoom,
            doubleTapZoom = false,
            percentAt = { index ->
                (shareRead(before, current.getOrNull(index + 1)) * 100).toInt()
            },
        ) { spread ->
            val shown = if (spread.first == pager.currentPage) zoom.value else Zoom()
            val clip = if (shown.zoomed) Modifier.clipToBounds() else Modifier
            Row(Modifier.fillMaxSize().then(clip).zoomed(shown)) {
                spread.forEach { index ->
                    val page = current[index]
                    Box(Modifier.width(pageWidth)) {
                        if (page.image != null) {
                            val fixed = Modifier.fillMaxWidth().height(pageHeight)
                            val size = if (scroll) fixed else Modifier.fillMaxSize()
                            return@Box PageImage(document, page.image, size, PAGE_PADDING)
                        }
                        AnnotatedPage(
                            state, document, index, page, learning, annotator, layout,
                            padding,
                            selectable = !shown.zoomed,
                        )
                    }
                }
            }
        }
        FootnoteSheet(viewModel)
        Annotations(state, annotator, docked)
    }
}

@Composable
internal fun rememberAnnotator(
    pages: List<TextPage>,
    chapters: List<Pair<String, Int>>,
    origin: Offset,
    pager: PageState,
    scale: () -> Float = { 1f },
): Annotator {
    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    val reduced = LocalReducedMotion.current
    val annotator = remember(pages, origin, pager) {
        Annotator(pages, chapters, origin, scope, scale) { target ->
            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            if (reduced) return@Annotator pager.scrollToPage(target)
            pager.animateScrollToPage(target)
        }
    }
    LaunchedEffect(pager.currentPage) { annotator.keepOn(pager.shown) }
    BackHandler(annotator.selection != null) { annotator.clear() }
    return annotator
}

@Composable
internal fun BoxScope.Annotations(state: ReaderState, annotator: Annotator, docked: Dp) {
    Box(
        Modifier.matchParentSize().onGloballyPositioned { annotator.frame = it.area() },
    )
    SelectionActions(state, annotator)
    HighlightEditor(state)
    DefinitionSheet(state)
    TranslationSheet(state)
    val above = Modifier.align(Alignment.BottomCenter).padding(bottom = docked)
    UndoRemove(state.viewModel, above)
}

@Composable
private fun OpeningPage(
    document: TextDocument,
    page: TextPage,
    highlights: List<Highlight>,
    layout: PageLayout,
    padding: PaddingValues,
) {
    if (page.image != null) {
        return PageImage(document, page.image, Modifier.fillMaxSize(), PAGE_PADDING)
    }
    val text = remember(page, highlights) {
        page.marked(highlights, "", null, Color.Unspecified)
    }
    val placed = remember(text, layout) { layout.arrange(text) }
    val modifier = Modifier.fillMaxWidth().padding(padding)
    ParagraphText(text, placed, layout.style, modifier, document)
}

/** Draws a page of [text] as it was [placed], with [behind] below its letters. */
@Composable
internal fun ParagraphText(
    text: AnnotatedString,
    placed: StackedText,
    style: TextStyle,
    modifier: Modifier = Modifier,
    document: TextDocument? = null,
    behind: DrawScope.() -> Unit = {},
) {
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    val height = with(density) { placed.height.toDp() }
    val back = Modifier.drawBehind {
        boxes(text, placed)
        behind()
    }
    Box(modifier.then(back).fillMaxWidth().height(height)) {
        placed.images.forEach { image ->
            val size = with(density) { image.area.size.toSize().toDpSize() }
            val place = Modifier.offset { image.area.topLeft }.size(size)
            document?.let { PageImage(it, image.path, place) }
        }
        placed.parts.forEach { part ->
            val size = with(density) { part.area.size.toDpSize() }
            val marker = text.markerAt(part.start)
            val content = text.subSequence(part.start, part.end)
            Box(
                Modifier.offset { IntOffset(part.left, part.top.roundToInt()) }
                    .size(size)
                    .semantics { spokenText = content }
                    .drawBehind {
                        if (part.rule > 0) rule(-part.rule / 2f, style.color)
                        marker?.let { marker(measurer.measure(it, style), part.layout) }
                        letters(part)
                    },
            )
        }
    }
}

@Composable
private fun UndoRemove(viewModel: ReaderViewModel, modifier: Modifier) {
    if (viewModel.removed == null) return
    Notice(
        stringResource(R.string.highlight_removed),
        stringResource(R.string.undo),
        modifier.navigationBarsPadding(),
        onAction = viewModel::restoreHighlight,
    ) { viewModel.removed = null }
}

private fun LayoutCoordinates.area(scale: Float = 1f) =
    Rect(positionInRoot(), size.toSize() * scale)

private operator fun Rect.times(scale: Float) = Rect(topLeft * scale, size * scale)

@Stable
internal class Annotator(
    val pages: List<TextPage>,
    val chapters: List<Pair<String, Int>>,
    val origin: Offset,
    val scope: CoroutineScope,
    val scale: () -> Float,
    val turnTo: suspend (Int) -> Unit,
) {
    var selection by mutableStateOf<TextSelection?>(null)
    var frame by mutableStateOf(Rect.Zero)
    val layouts = mutableMapOf<Int, SelectableText>()
    val wordMarks = mutableStateMapOf<Int, List<WordMark>>()
    private val areas = mutableStateMapOf<Int, Rect>()
    private var anchor = TextRange.Zero
    private var source: Int? = null
    private var turn: Job? = null

    fun place(index: Int, coordinates: LayoutCoordinates) {
        val area = coordinates.area(scale())
        if (areas[index] != area) areas[index] = area
    }

    fun stackedText(index: Int) = layouts[index] as? StackedText

    fun forget(index: Int) {
        areas -= index
        layouts -= index
        wordMarks -= index
        if (source == index) settle()
    }

    fun clear() {
        stopTurn()
        selection = null
    }

    fun keepOn(shown: IntRange) {
        if (shown.all { pages.getOrNull(it)?.part(selection) == null }) clear()
    }

    fun settle() {
        stopTurn()
        source = null
        selection = selection?.copy(settled = true)?.takeUnless { it.range.collapsed }
    }

    fun begin(index: Int, word: TextRange) {
        val page = pages[index]
        source = index
        anchor = TextRange(page.start + word.min, page.start + word.max)
        selection = TextSelection(page.section, anchor)
    }

    fun stretch(index: Int, position: Offset) {
        val point = position * scale() + (areaOf(index) ?: return).topLeft
        drag(point, reach = 0f) {
            TextRange(minOf(anchor.min, it.min), maxOf(anchor.max, it.max))
        }
    }

    fun moveEdge(start: Boolean, point: Offset, reach: Float) =
        drag(point, reach) { word -> movedEdge(selection?.range ?: word, start, word) }

    fun tap(
        index: Int,
        offset: Offset,
        highlights: List<Highlight>,
        onNote: (String) -> Unit,
        onLink: (String) -> Boolean = { false },
        onEdit: (Highlight) -> Unit,
    ): Boolean {
        if (selection != null) {
            clear()
            return true
        }
        val char = layouts[index]?.charAt(offset - origin) ?: return false
        val page = pages[index]
        val note = page.text.getStringAnnotations(NOTE, maxOf(0, char - 1), char + 1)
        note.firstOrNull()?.let {
            onNote(it.item)
            return true
        }
        val link = page.text.getStringAnnotations(LINK, maxOf(0, char - 1), char + 1)
        if (link.any { onLink(it.item) }) return true
        val hit = highlights.at(page.section, page.start + char) ?: return false
        onEdit(hit)
        return true
    }

    fun markedWordAt(index: Int, offset: Offset): Lookup? {
        val char = layouts[index]?.charAt(offset - origin) ?: return null
        val (word, range) = wordMarks[index].orEmpty()
            .firstOrNull { char in it.range.first..it.range.last + 1 } ?: return null
        val page = pages[index]
        val start = page.start + range.first
        val chosen = TextSelection(page.section, TextRange(start, start + range.count()))
        return Lookup(word, sentenceOf(chosen))
    }

    fun cursor(chosen: TextSelection, start: Boolean): Rect? {
        val edge = if (start) chosen.range.min else chosen.range.max - 1
        val index = shown().firstOrNull { index ->
            val page = pages[index]
            page.section == chosen.section && edge - page.start in page.text.indices
        } ?: return null
        return layouts[index]?.edge(edge - pages[index].start, start)?.placed(index)
    }

    fun bounds(chosen: TextSelection) = shown()
        .mapNotNull { index ->
            val part = pages[index].part(chosen) ?: return@mapNotNull null
            layouts[index]?.bounds(part.first, part.last + 1)?.placed(index)
        }
        .reduceOrNull(Rect::union)

    private fun Rect.placed(index: Int) =
        (this * scale()).translate(areaOf(index)!!.topLeft)

    fun textOf(chosen: TextSelection) =
        selectedText(sectionOf(chosen), chosen.range.min, chosen.range.max)

    fun sentenceOf(chosen: TextSelection) =
        sentenceAround(sectionOf(chosen), chosen.range.min)

    private fun sectionOf(chosen: TextSelection) =
        pages.filter { it.section == chosen.section }.map { it.plain() }

    fun highlightOf(
        chosen: TextSelection,
        color: HighlightColor = HighlightColor.Yellow,
    ): Highlight {
        val page = pages.indexAt(chosen.section, chosen.range.min)
        return Highlight(
            chosen.section,
            chosen.range.min,
            chosen.range.max,
            textOf(chosen),
            color = color,
            chapter = chapterAt(chapters, page)?.first.orEmpty(),
            created = System.currentTimeMillis(),
        )
    }

    private fun areaOf(index: Int) = areas[index]?.translate(-frame.topLeft)

    private fun shown(): List<Int> {
        val screen = Rect(Offset.Zero, frame.size)
        return areas.keys.sorted().filter { areaOf(it)?.overlaps(screen) == true }
    }

    private fun stopTurn() {
        turn?.cancel()
        turn = null
    }

    private fun drag(point: Offset, reach: Float, grown: (TextRange) -> TextRange) {
        val areas = shown().associateWith { areaOf(it)!! }
        val nearest = areas.values.minOfOrNull { abs(it.center.x - point.x) } ?: return
        val shown = areas.filterValues { abs(it.center.x - point.x) == nearest }
        val under = shown.entries.firstOrNull { point.y in it.value.top..it.value.bottom }
        val top = maxOf(0f, shown.values.minOf { it.top })
        val bottom = minOf(frame.height - reach, shown.values.maxOf { it.bottom })
        val step = if (under == null) turnStep(point.y, top, bottom) else 0
        if (step == 0) stopTurn()
        if (turn != null) return
        if (under != null) return select(under.key, grown) { wordAt(under.key, point) }
        if (step == 0) return
        val edge = if (step > 0) shown.keys.last() else shown.keys.first()
        select(edge, grown) { edgeWord(it, first = step < 0) }
        turn = scope.launch {
            delay(TURN_DELAY)
            turnPage(edge + step, first = step > 0, grown)
        }
    }

    private suspend fun turnPage(
        target: Int,
        first: Boolean,
        grown: (TextRange) -> TextRange,
    ) {
        val page = pages.getOrNull(target) ?: return
        select(target, grown) { edgeWord(it, first) }
        if (page.part(selection) != null) turnTo(target)
    }

    private fun wordAt(index: Int, point: Offset): TextRange? {
        val layout = layouts[index] ?: return null
        return layout.wordAt((point - (areaOf(index) ?: return null).topLeft) / scale())
    }

    private fun select(
        index: Int,
        grown: (TextRange) -> TextRange,
        wordIn: (String) -> TextRange?,
    ) {
        val page = pages[index]
        val chosen = selection?.takeIf { it.section == page.section } ?: return
        val word = wordIn(page.text.text) ?: return
        val placed = TextRange(page.start + word.min, page.start + word.max)
        selection = chosen.copy(range = grown(placed), settled = false)
    }
}

@Composable
private fun AnnotatedPage(
    state: ReaderState,
    document: TextDocument,
    index: Int,
    page: TextPage,
    learning: LearningWords,
    annotator: Annotator,
    layout: PageLayout,
    padding: PaddingValues,
    selectable: Boolean,
) {
    val viewModel = state.viewModel
    val highlights by viewModel.highlights.collectAsStateWithLifecycle()
    val hits by viewModel.hits.collectAsStateWithLifecycle()
    val selectionColor = LocalTextSelectionColors.current.backgroundColor
    val selected = page.part(annotator.selection)
    val narration by viewModel.narration.collectAsStateWithLifecycle()
    val stored by viewModel.stored.collectAsStateWithLifecycle()
    val spoken = if (narration.active && narration.work == viewModel.work) {
        page.spokenRange(narration.section, narration.offset, narration.text.length)
    } else {
        stored?.let { page.spokenRange(it.section, it.offset, it.spoken) }
    }
    val coverAccent = Look.colors.tinted(coverTone(state.book)).accent
    val spokenColor = coverAccent.copy(alpha = SPOKEN_ALPHA)
    val text = remember(page, highlights, hits.query, selected, selectionColor) {
        page.marked(highlights, hits.query, selected, selectionColor)
    }
    LaunchedEffect(annotator, index, page, learning) {
        annotator.wordMarks[index] =
            withContext(Dispatchers.Default) { page.wordMarks(learning) }
    }
    val wordColor = Look.colors.soft
    val placed = remember(text, layout) { layout.arrange(text) }
    SideEffect { annotator.layouts[index] = placed }
    DisposableEffect(annotator, index) { onDispose { annotator.forget(index) } }
    val selection = Modifier.annotating(viewModel, annotator, index) {
        annotator.layouts[index]?.wordAt(it)
    }
    ParagraphText(
        text,
        placed,
        layout.style,
        Modifier.fillMaxWidth()
            .padding(padding)
            .onGloballyPositioned { annotator.place(index, it) }
            .then(if (selectable) selection else Modifier),
        document,
    ) {
        spoken?.let { spokenMarks(placed, it, spokenColor) }
        annotator.wordMarks[index].orEmpty()
            .forEach { wordMark(placed, it.range, wordColor) }
    }
}

@Composable
internal fun Modifier.annotating(
    viewModel: ReaderViewModel,
    annotator: Annotator,
    index: Int,
    wordAt: (Offset) -> TextRange?,
): Modifier {
    val haptic = LocalHapticFeedback.current
    return wordSelection(
        wordAt,
        onStart = {
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            viewModel.chrome = false
            annotator.begin(index, it)
        },
        onDrag = { annotator.stretch(index, it) },
        onEnd = annotator::settle,
    )
}

private fun Context.shareQuote(state: ReaderState, highlight: Highlight) =
    shareText(quoteText(highlight, state.title, state.author), state.title)

@Composable
private fun SelectionActions(state: ReaderState, annotator: Annotator) {
    val chosen = annotator.selection ?: return
    val reach = with(LocalDensity.current) { HANDLE_TOUCH.toPx() }
    listOf(true, false).forEach { start ->
        SelectionHandle(
            annotator.cursor(chosen, start),
            { annotator.moveEdge(start, it, reach) },
            annotator::settle,
        )
    }
    if (!chosen.settled) return
    val anchor = annotator.bounds(chosen) ?: return
    val viewModel = state.viewModel
    val context = LocalContext.current
    val word = annotator.textOf(chosen).trim()
    val translates = rememberTranslationRoute(state).isNotEmpty()
    fun add(color: HighlightColor, writing: Boolean) {
        val highlight = annotator.highlightOf(chosen, color)
        viewModel.addHighlight(highlight)
        if (writing) viewModel.editing = Editing(highlight.created, writing = true)
        annotator.clear()
    }
    SelectionBar(
        anchor,
        onHighlight = { add(it, writing = false) },
        onNote = { add(HighlightColor.Yellow, writing = true) },
        onCopy = {
            viewModel.copy(annotator.textOf(chosen))
            annotator.clear()
        },
        onShare = {
            context.shareQuote(state, annotator.highlightOf(chosen))
            annotator.clear()
        },
        onDefine = {
            viewModel.defining = Lookup(word, annotator.sentenceOf(chosen))
            annotator.clear()
        }.takeIf { word.none(Char::isWhitespace) },
        onTranslate = {
            viewModel.translating = word
            annotator.clear()
        }.takeIf { translates },
    )
}

@Composable
private fun FootnoteSheet(viewModel: ReaderViewModel) {
    val note = viewModel.footnote ?: return
    Sheet(onDismiss = { viewModel.footnote = null }) {
        Text(note, style = Look.type.body)
    }
}

@Composable
internal fun rememberNotesExport(state: ReaderState): (NotesAction) -> Unit {
    val viewModel = state.viewModel
    val context = LocalContext.current
    val highlights by viewModel.highlights.collectAsStateWithLifecycle()
    val saveMarkdown = rememberNotesSaver(state, NotesFormat.Markdown)
    val saveReadwise = rememberNotesSaver(state, NotesFormat.Readwise)
    return { action ->
        when (action) {
            NotesAction.Share -> {
                val notes = BookNotes(state.title, state.author, highlights)
                context.shareText(notesMarkdown(listOf(notes)), state.title)
            }

            NotesAction.Markdown -> saveMarkdown()

            NotesAction.Readwise -> saveReadwise()
        }
    }
}

@Composable
private fun rememberNotesSaver(state: ReaderState, format: NotesFormat): () -> Unit {
    val launcher =
        rememberLauncherForActivityResult(CreateDocument(format.mimeType)) { uri ->
            uri?.let { state.viewModel.exportNotes(it, format) }
        }
    return { launcher.launch(notesFileName(state.title, format)) }
}

@Composable
internal fun NotesTab(
    state: ReaderState,
    pages: List<TextPage>,
    onExport: (NotesAction) -> Unit,
    onSelect: (Int) -> Unit,
) {
    val viewModel = state.viewModel
    val highlights by viewModel.highlights.collectAsStateWithLifecycle()
    val placed = remember(highlights, pages) {
        highlights.inReadingOrder().map { it to pages.indexAt(it.section, it.start) }
    }
    NotesList(
        placed,
        onSelect,
        onEdit = {
            viewModel.showChapters = false
            viewModel.editing = Editing(it.created)
        },
        onExport = onExport,
    )
}

@Composable
internal fun PeopleTab(
    state: ReaderState,
    pages: List<TextPage>,
    shown: Int,
    onSelect: (Int) -> Unit,
) {
    val next = pages.getOrNull(shown + 1)
    val people by produceState<List<Person>?>(null, next) {
        value = state.viewModel.people(next?.section ?: Int.MAX_VALUE, next?.start ?: 0)
    }
    PeopleList(people) { onSelect(pages.indexAt(it.section, it.offset)) }
}

@Composable
private fun HighlightEditor(state: ReaderState) {
    val viewModel = state.viewModel
    val context = LocalContext.current
    val highlights by viewModel.highlights.collectAsStateWithLifecycle()
    val editing = viewModel.editing ?: return
    val highlight = highlights.firstOrNull { it.created == editing.created } ?: return
    HighlightSheet(
        highlight,
        editing.writing,
        onSave = viewModel::updateHighlight,
        onDelete = { viewModel.removeHighlight(highlight) },
        onShare = { context.shareQuote(state, it) },
        onDismiss = { viewModel.editing = null },
    )
}

internal fun chapterAt(chapters: List<Pair<String, Int>>, page: Int) =
    chapters.lastOrNull { it.second in 0..page }

@Composable
internal fun Modifier.floating(shape: Shape): Modifier {
    val lift = if (Look.colors.plain) 0.dp else 14.dp
    return shadow(lift, shape).surface(shape).pointerInput(Unit) {
        detectVerticalDragGestures { change, _ -> change.consume() }
    }
}

@Composable
internal fun Modifier.dockFrame() =
    fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp).floating(Corners.card)

@Composable
private fun ReaderViewModel.listening() = heardOf(work) != null || starting

@Composable
internal fun ReaderViewModel.dockHeight() = if (listening()) READER_BAR else 0.dp

@Composable
internal fun rememberNotificationRequest(): (() -> Unit) -> Unit {
    val activity = LocalActivity.current
    val request = rememberNotificationPermission()
    var pending by remember { mutableStateOf<(() -> Unit)?>(null) }
    pending?.let { then ->
        ConfirmSheet(
            stringResource(R.string.notifications_title),
            stringResource(R.string.notifications_rationale),
            stringResource(R.string.allow),
            onDismiss = {
                pending = null
                then()
            },
            danger = false,
        ) { request() }
    }
    return { then ->
        val needed = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            activity?.checkSelfPermission(POST_NOTIFICATIONS) != PERMISSION_GRANTED
        if (needed) pending = then else then()
    }
}
