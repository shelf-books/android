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
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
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
import dev.tn3w.shelf.Narration
import dev.tn3w.shelf.Navigator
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

private val PAGE_PADDING = 28.dp
private val READER_BAR = 72.dp
private val PARAGRAPH_INDENT = 1.5.em
private val HEADING_SCALE = mapOf(1 to 1.6f, 2 to 1.4f, 3 to 1.25f, 4 to 1.1f)
private const val HEADING_LEADING = 1.3f
private val HeadingLines =
    LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None)
private const val SEARCH_DELAY = 250L
private const val TURN_DELAY = 600L
private const val TRANSLATOR_THREADS = 4
private const val UNTRANSLATED_ALPHA = 0.35f
private const val SPOKEN_ALPHA = 0.22f
private const val NOTE = "note"
private val SEARCH_MATCH = Color(0x669575CD)

private data class TextPage(
    val section: Int,
    val start: Int,
    val text: AnnotatedString = AnnotatedString(""),
    val image: String? = null,
    val continued: Boolean = false,
)

private data class Lookup(val word: String, val sentence: String)

private data class Hits(val query: String = "", val matches: List<Match> = emptyList())

private sealed interface Opened {
    data class Ready(val progress: Progress, val document: Document) : Opened

    data object Failed : Opened
}

private class ReaderViewModel(app: ShelfApp, val work: Int, listen: Boolean) :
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

    suspend fun define(word: String, language: String) = withContext(Dispatchers.IO) {
        runCatching { app.define(word, language) }.getOrNull()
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
private data class ReaderState(
    val viewModel: ReaderViewModel,
    val title: String,
    val author: String,
    val book: Book?,
    val navigator: Navigator,
    val onFontScale: ((Float) -> Unit)?,
    val volumeKeys: Boolean,
    val scroll: Boolean,
)

private fun ReaderState.language(settings: Settings) =
    book?.language?.ifEmpty { null } ?: viewModel.bookLanguage(settings)

@Composable
fun readerFontFamily(font: ReaderFont): FontFamily {
    val app = LocalContext.current.applicationContext as ShelfApp
    val installed by app.models.installed.collectAsStateWithLifecycle()
    val own by app.fonts.own.collectAsStateWithLifecycle()
    return remember(font, installed, own) { app.fonts.familyOf(font) }
}

fun readerStyle(
    settings: Settings,
    color: Color,
    family: FontFamily,
    language: String = "",
) = TextStyle(
    fontFamily = family,
    fontSize = (19 * settings.fontScale).sp,
    lineHeight = settings.lineSpacing.em,
    lineHeightStyle = LineHeightStyle(
        LineHeightStyle.Alignment.Proportional,
        LineHeightStyle.Trim.None,
    ),
    textAlign = if (settings.justify) TextAlign.Justify else TextAlign.Start,
    color = color,
    lineBreak = LineBreak.Paragraph,
    hyphens = if (settings.hyphenate) Hyphens.Auto else Hyphens.None,
    localeList = language.ifEmpty { null }?.let(::LocaleList),
)

private fun pageStep(key: Key, volumeKeys: Boolean, rightToLeft: Boolean) = when (key) {
    Key.PageDown -> 1
    Key.PageUp -> -1
    Key.DirectionRight -> if (rightToLeft) -1 else 1
    Key.DirectionLeft -> if (rightToLeft) 1 else -1
    Key.VolumeDown -> if (volumeKeys) 1 else null
    Key.VolumeUp -> if (volumeKeys) -1 else null
    else -> null
}

private const val MAX_TURN = 3
private const val LONGEST_PARAGRAPH = 50
private val PAGINATION = Dispatchers.Default.limitedParallelism(4)
private val MAX_LINE_WIDTH = 640.dp

internal fun sideMargin(width: Dp, margin: Dp) =
    maxOf(margin, (width - MAX_LINE_WIDTH) / 2)

private val TWO_PAGES_WIDTH = 600.dp
private const val TWO_PAGES_RATIO = 0.8f

internal fun fitsTwoPages(width: Dp, height: Dp) =
    width >= TWO_PAGES_WIDTH && width >= height * TWO_PAGES_RATIO

private fun Settings.showsTwoPages(width: Dp, height: Dp) =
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

internal val SCROLL_SPEEDS = 1..20
private val SCROLL_SPEED_STEP = 3.dp
private const val LONGEST_FRAME = 100_000_000L

internal fun scrolledDistance(speed: Int, nanos: Long) =
    SCROLL_SPEED_STEP * (speed * minOf(nanos, LONGEST_FRAME) / 1e9f)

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
private fun timeLeft(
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
    val volumeKeys = settings.volumeKeys
    val scroll = settings.scrollPages
    val state = remember(viewModel, book, navigator, volumeKeys, scroll) {
        val font = viewModel::changeFont
        ReaderState(viewModel, title, author, book, navigator, font, volumeKeys, scroll)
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
        }
    }
}

@Composable
private fun OpenedReader(state: ReaderState, opened: Opened.Ready, settings: Settings) {
    when (val document = opened.document) {
        is TextDocument -> TextReader(state, document, opened.progress, settings)
        is PagedDocument -> PagedReader(state, document, opened.progress, settings)
    }
}

private fun Modifier.screenOn(on: Boolean) = if (on) keepScreenOn() else this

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

private fun AnnotatedString.Builder.appendBlock(block: Block, layout: PageLayout) {
    val fontSize = layout.style.fontSize.value
    val alignment = if (block.centered) TextAlign.Center else TextAlign.Unspecified
    val body = block.heading == 0 && !block.centered
    val indent = if (body) TextIndent(firstLine = PARAGRAPH_INDENT) else null
    val scale = HEADING_SCALE[block.heading]
    val paragraph = ParagraphStyle(
        textAlign = alignment,
        textIndent = indent,
        lineHeight = scale?.let { layout.style.lineHeight * it * HEADING_LEADING }
            ?: TextUnit.Unspecified,
        lineHeightStyle = scale?.let { HeadingLines },
    )
    withStyle(paragraph) {
        val start = length
        val heading = scale?.let {
            SpanStyle(fontSize = (fontSize * it).sp, fontWeight = FontWeight.Bold)
        }
        if (heading == null) {
            append(block.text)
        } else {
            withStyle(heading) { append(block.text) }
        }
        block.spans.forEach { span ->
            val style = SpanStyle(
                fontWeight = if (span.bold) FontWeight.Bold else null,
                fontStyle = if (span.italic) FontStyle.Italic else null,
            )
            addStyle(style, start + span.start, start + span.end)
        }
        block.notes.forEach { note ->
            val (from, to) = start + note.start to start + note.end
            addStyle(SpanStyle(color = layout.noteColor), from, to)
            addStringAnnotation(NOTE, note.text, from, to)
        }
    }
}

private class PageLayout(
    val measurer: TextMeasurer,
    val style: TextStyle,
    val noteColor: Color,
    val width: Int,
    val height: Int,
    val gap: Int,
    val scroll: Boolean,
)

internal fun paragraphEnd(ends: Collection<Int>, start: Int, end: Int): Int {
    ends.filter { it in start + 1..end }.maxOrNull()?.let { return it }
    val longest = start + (end - start) * LONGEST_PARAGRAPH
    return ends.filter { it in end..longest }.minOrNull() ?: end
}

internal fun pageText(text: AnnotatedString, start: Int, end: Int): AnnotatedString {
    val page = text.subSequence(start, end)
    if (text.paragraphStyles.any { it.start == start }) return page
    return page.mapAnnotations {
        val style = it.item as? ParagraphStyle
        if (style == null || it.start > 0) return@mapAnnotations it
        AnnotatedString.Range(style.copy(textIndent = null), it.start, it.end)
    }
}

internal fun pageEnd(lineStart: Int, lineEnd: Int, word: TextRange) =
    if (word.min > lineStart && word.max > lineEnd) word.min else lineEnd

private class SectionText(val text: AnnotatedString, val layout: PageLayout) {
    val measured = measure(text)
    val paragraphs = text.paragraphStyles.associate { it.start to it.end }

    private fun measure(text: AnnotatedString) = layout.measurer.measure(
        text, layout.style, constraints = Constraints(maxWidth = layout.width),
    )

    fun lastLine(first: Int): Int {
        val top = measured.getLineTop(first)
        var gaps = 0
        for (next in first + 1 until measured.lineCount) {
            if (measured.getLineStart(next) in paragraphs) gaps += layout.gap
            if (measured.getLineBottom(next) - top + gaps > layout.height) return next - 1
        }
        return measured.lineCount - 1
    }

    fun endOf(start: Int, line: Int): Int {
        val end = measured.getLineEnd(line)
        val lineStart = maxOf(start, measured.getLineStart(line))
        return pageEnd(lineStart, end, measured.getWordBoundary(end))
    }

    fun fits(start: Int, page: AnnotatedString): Boolean {
        val heights = paragraphRanges(page).map { range ->
            val from = start + range.first
            val end = start + range.last + 1
            if (paragraphs[from] == end) return@map wholeHeight(from, end)
            measure(page.subSequence(range.first, range.last + 1)).size.height
        }
        return heights.sumOf { it + layout.gap } - layout.gap <= layout.height
    }

    private fun wholeHeight(start: Int, end: Int): Int {
        val top = measured.getLineTop(measured.getLineForOffset(start))
        val bottom = measured.getLineBottom(measured.getLineForOffset(end - 1))
        return ceil(bottom - top).toInt()
    }
}

private fun textPages(
    section: Int,
    blocks: List<Block>,
    offset: Int,
    layout: PageLayout,
) = buildList {
    val text = buildAnnotatedString {
        blocks.forEach { appendBlock(it, layout) }
    }
    val content = SectionText(text, layout)

    var start = 0
    while (start < text.length) {
        val line = content.measured.getLineForOffset(start)
        val choices = (content.lastLine(line) downTo line).asSequence()
            .map { pageText(text, start, content.endOf(start, it)) }
        val fitting = choices.firstOrNull { content.fits(start, it) } ?: choices.last()
        val page = if (layout.scroll) {
            val ends = content.paragraphs.values
            pageText(text, start, paragraphEnd(ends, start, start + fitting.length))
        } else {
            fitting
        }
        if (page.isNotBlank()) {
            val continued = start !in content.paragraphs
            add(TextPage(section, offset + start, page, continued = continued))
        }
        start += page.length
    }
}

private fun sectionPages(
    document: TextDocument,
    section: Int,
    layout: PageLayout,
): List<TextPage> {
    val blocks = document.sections.getOrNull(section) ?: return emptyList()
    val starts = blockStarts(blocks)
    val pages = mutableListOf<TextPage>()
    var run = 0
    fun flush(end: Int) {
        if (end > run) {
            pages += textPages(section, blocks.subList(run, end), starts[run], layout)
        }
    }
    blocks.forEachIndexed { index, block ->
        if (block.image == null) return@forEachIndexed
        flush(index)
        pages += TextPage(section, starts[index], image = block.image)
        run = index + 1
    }
    flush(blocks.size)
    return pages
}

private suspend fun paginate(
    document: TextDocument,
    layout: PageLayout,
    known: Pair<Int, List<TextPage>>,
) = withContext(PAGINATION) {
    document.sections.indices
        .map { section ->
            if (section == known.first) return@map CompletableDeferred(known.second)
            async { sectionPages(document, section, layout) }
        }
        .awaitAll()
        .flatten()
}

private class Pagination(val pages: List<TextPage>, val complete: Boolean)

private fun List<TextPage>.indexAt(section: Int, offset: Int) =
    indexOfLast { it.section < section || (it.section == section && it.start <= offset) }
        .coerceAtLeast(0)

private fun TextPage.marked(
    highlights: List<Highlight>,
    query: String,
    selected: IntRange?,
    selectionColor: Color,
): AnnotatedString {
    val matches = matchRanges(text.text, query)
    val marks = highlights.mapNotNull { highlight ->
        highlight.rangeOn(section, start, text.length)?.let { highlight to it }
    }
    if (matches.isEmpty() && marks.isEmpty() && selected == null) return text
    return buildAnnotatedString {
        append(text)
        marks.forEach { (highlight, range) ->
            val underline = TextDecoration.Underline.takeIf {
                highlight.note.isNotBlank()
            }
            val style =
                SpanStyle(background = highlight.color.wash, textDecoration = underline)
            addStyle(style, range.first, range.last + 1)
        }
        matches.forEach {
            addStyle(SpanStyle(background = SEARCH_MATCH), it.first, it.last + 1)
        }
        selected?.let {
            addStyle(SpanStyle(background = selectionColor), it.first, it.last + 1)
        }
    }
}

private fun TextPage.spokenRange(section: Int, offset: Int, length: Int): IntRange? {
    if (section != this.section) return null
    val from = offset - start
    val end = minOf(from + length, text.length)
    return if (from in 0 until end) from until end else null
}

private fun DrawScope.spokenMarks(text: StackedText, range: IntRange, color: Color) {
    text.parts.filter { it.start <= range.last && it.end > range.first }.forEach { part ->
        val first = maxOf(range.first, part.start) - part.start
        val last = minOf(range.last, part.end - 1) - part.start
        translate(top = part.top) { spokenMark(part.layout, first..last, color) }
    }
}

private fun DrawScope.spokenMark(
    layout: TextLayoutResult,
    range: IntRange,
    color: Color,
) {
    val reach = 4.dp.toPx()
    val corner = CornerRadius(6.dp.toPx())
    val first = layout.getLineForOffset(range.first)
    val last = layout.getLineForOffset(range.last)
    for (line in first..last) {
        val start = if (line == first) range.first else layout.getLineStart(line)
        val end = if (line == last) range.last else layout.getLineEnd(line, true) - 1
        if (end < start) continue
        val edges = listOf(layout.getBoundingBox(start), layout.getBoundingBox(end))
        val left = edges.minOf { it.left } - reach
        val right = edges.maxOf { it.right } + reach
        val top = layout.getLineTop(line)
        val size = Size(right - left, layout.getLineBottom(line) - top)
        drawRoundRect(color, Offset(left, top), size, corner)
    }
}

private fun TextPage.part(chosen: TextSelection?) = chosen
    ?.takeIf { it.section == section }
    ?.let { clippedRange(it.range.min, it.range.max, start, text.length) }

private fun TextPage.plain(): PageText {
    val paragraphs = text.paragraphStyles.map { it.start }
    return PageText(start, text.text, paragraphs.filter { it > 0 || !continued })
}

private fun pageText(pages: List<TextPage>, shown: IntRange) = shown
    .mapNotNull { pages.getOrNull(it)?.plain() }
    .joinToString("\n") { page ->
        selectedText(listOf(page), page.start, page.start + page.text.length)
    }

private class PageMarks(
    val placed: List<Pair<Bookmark, Int>>,
    val create: (Int) -> Bookmark,
) {
    fun on(pages: IntRange) = placed.filter { it.second in pages }.map { it.first }
}

private fun textMarks(
    bookmarks: List<Bookmark>,
    pages: List<TextPage>,
    document: TextDocument,
) = PageMarks(
    bookmarks.map {
        val place = it.placedIn(document)
        it to pages.indexAt(place.section, place.offset)
    },
) { index ->
    val page = pages[index]
    val number = if (document.paged) page.section else index
    Bookmark(page.section, page.start, number, pageExcerpt(page.text))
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
    val style = readerStyle(settings, Look.colors.ink, family, state.language(settings))
    val margin = settings.margin.dp
    val bookmarks by viewModel.bookmarks.collectAsStateWithLifecycle()
    val highlights by viewModel.highlights.collectAsStateWithLifecycle()
    val hits by viewModel.hits.collectAsStateWithLifecycle()
    var position by remember {
        mutableStateOf((viewModel.stored.value ?: progress).placedIn(document))
    }
    val docked = if (viewModel.listening()) READER_BAR else 0.dp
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
        val gap = with(density) { (style.fontSize * settings.paragraphSpacing).toDp() }
        val gapPixels = with(density) { gap.roundToPx() }
        val layout = remember(style, noteColor, width, height, gapPixels, scroll) {
            PageLayout(measurer, style, noteColor, width, height, gapPixels, scroll)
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
                OpeningPage(document, page, highlights, style, gap, framed)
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
                annotator.tap(
                    index,
                    place,
                    highlights,
                    onNote = { viewModel.footnote = it },
                ) { viewModel.editing = Editing(it.created) }
            },
            onListen = {
                position = pageProgress(pager.currentPage)
                viewModel.listen(state.title) { sourceOf(document, position) }
            },
            onTextView = { viewModel.showPages(pageProgress(pager.currentPage)) }
                .takeIf { document.paged },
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
                            return@Box PageImage(document, page.image, size)
                        }
                        AnnotatedPage(
                            state, index, page, annotator, style, gap, padding,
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

internal fun placeIn(
    spread: IntRange,
    point: Offset,
    pageWidth: Int,
    rightToLeft: Boolean,
): Pair<Int, Offset> {
    if (spread.first == spread.last) return spread.first to point
    val onRight = point.x >= pageWidth
    val index = if (onRight != rightToLeft) spread.last else spread.first
    return index to if (onRight) point - Offset(pageWidth.toFloat(), 0f) else point
}

@Composable
private fun rememberAnnotator(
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
private fun BoxScope.Annotations(state: ReaderState, annotator: Annotator, docked: Dp) {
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
    style: TextStyle,
    gap: Dp,
    padding: PaddingValues,
) {
    if (page.image != null) {
        return PageImage(document, page.image, Modifier.fillMaxSize())
    }
    val text = remember(page, highlights) {
        page.marked(highlights, "", null, Color.Unspecified)
    }
    ParagraphText(text, style, gap, Modifier.fillMaxWidth().padding(padding))
}

internal fun charactersBefore(sections: List<List<Block>>) =
    sections.runningFold(0) { total, blocks ->
        val last = blockStarts(blocks).lastOrNull() ?: 0
        total + last + blocks.lastOrNull()?.text.orEmpty().length
    }

private fun shareRead(before: List<Int>, next: TextPage?): Float {
    if (next == null) return 1f
    val read = before[next.section] + next.start
    return (read.toFloat() / maxOf(1, before.last())).coerceIn(0f, 1f)
}

internal fun pageExcerpt(text: AnnotatedString): String {
    val body = text.paragraphStyles
        .filter {
            it.item.lineHeightStyle == null && it.item.textAlign != TextAlign.Center
        }
        .map { text.substring(it.start, it.end) }
    val parts = body.ifEmpty { paragraphRanges(text).map(text::substring) }
    return excerptOf(parts.joinToString(" "))
}

internal fun paragraphRanges(text: AnnotatedString): List<IntRange> {
    val starts = (listOf(0) + text.paragraphStyles.map { it.start }).distinct().sorted()
    return starts.zip(starts.drop(1) + text.length) { start, end -> start until end }
        .filterNot { it.isEmpty() }
}

@Composable
private fun ParagraphText(
    text: AnnotatedString,
    style: TextStyle,
    gap: Dp,
    modifier: Modifier = Modifier,
    onLayout: (StackedText) -> Unit = {},
) {
    val ranges = remember(text) { paragraphRanges(text) }
    val layouts = remember(ranges) { arrayOfNulls<TextLayoutResult>(ranges.size) }
    val gapPixels = with(LocalDensity.current) { gap.roundToPx() }
    fun stack() {
        if (ranges.isEmpty()) return
        val ready = layouts.filterNotNull().takeIf { it.size == ranges.size } ?: return
        var top = 0f
        val parts = ranges.zip(ready) { range, layout ->
            TextPart(range.first, top, layout)
                .also { top += layout.size.height + gapPixels }
        }
        onLayout(StackedText(parts))
    }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(gap)) {
        ranges.forEachIndexed { index, range ->
            Text(
                text.subSequence(range.first, range.last + 1),
                Modifier.fillMaxWidth(),
                style = style,
                onTextLayout = {
                    layouts[index] = it
                    stack()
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
private class Annotator(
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
        val hit = highlights.at(page.section, page.start + char) ?: return false
        onEdit(hit)
        return true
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
    index: Int,
    page: TextPage,
    annotator: Annotator,
    style: TextStyle,
    gap: Dp,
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
    var layout by remember { mutableStateOf<StackedText?>(null) }
    DisposableEffect(annotator, index) { onDispose { annotator.forget(index) } }
    val selection = Modifier.annotating(viewModel, annotator, index) {
        annotator.layouts[index]?.wordAt(it)
    }
    ParagraphText(
        text,
        style,
        gap,
        onLayout = {
            annotator.layouts[index] = it
            layout = it
        },
        modifier = Modifier.fillMaxWidth()
            .padding(padding)
            .drawBehind {
                val shown = layout ?: return@drawBehind
                spoken?.let { spokenMarks(shown, it, spokenColor) }
            }
            .onGloballyPositioned { annotator.place(index, it) }
            .then(if (selectable) selection else Modifier),
    )
}

@Composable
private fun Modifier.annotating(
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
            val quote =
                quoteText(annotator.highlightOf(chosen), state.title, state.author)
            context.shareText(quote, state.title)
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
private fun rememberTranslationRoute(state: ReaderState): List<Model> {
    val stated = state.book?.language.orEmpty()
    val source by produceState(stated, stated) {
        if (stated.isEmpty()) value = state.viewModel.detectedLanguage().orEmpty()
    }
    val target = translationTarget(LocalConfiguration.current.locales[0])
    val models = usableModels()
    return remember(models, source, target) { translationRoute(models, source, target) }
}

@Composable
private fun TranslationSheet(state: ReaderState) {
    val viewModel = state.viewModel
    val text = viewModel.translating ?: return
    val route = rememberTranslationRoute(state).ifEmpty { return }
    val missing = missingModels(route)
    Sheet({ viewModel.translating = null }, routeName(route), padded = false) {
        if (missing.isNotEmpty()) return@Sheet TranslatorDownloads(missing)
        Translation(viewModel, text, route)
    }
}

private fun routeName(route: List<Model>) =
    translatorName(route.first().copy(target = route.last().target))

@Composable
private fun missingModels(route: List<Model>): List<Model> {
    val installed by settingsViewModel().models.installed.collectAsStateWithLifecycle()
    return route.filter { stateOf(it, installed) == PackState.Available }
}

@Composable
private fun TranslatorDownloads(missing: List<Model>) {
    val settings = loadedSettings() ?: return
    val side = Modifier.padding(horizontal = ScreenPadding)
    Hint(stringResource(R.string.translation_hint), side)
    val offline = settings.isOffline(LocalContext.current)
    missing.forEach { ModelRow(translatorName(it), listOf(it), offline) }
    Credits(missing)
}

@Composable
private fun TranslatedPage(
    state: ReaderState,
    text: String,
    route: List<Model>,
    flowing: Boolean,
    original: @Composable () -> Unit,
) {
    val viewModel = state.viewModel
    val settings = loadedSettings() ?: return
    val failed = stringResource(R.string.translation_failed)
    val translated by produceState("", text, route) {
        val parts = viewModel.translatePage(text, route).catch { emit(failed) }
        if (flowing) value = parts.last() else parts.collect { value = it }
    }
    if (translated.isEmpty()) {
        return Box(Modifier.alpha(UNTRANSLATED_ALPHA)) { original() }
    }

    val family = readerFontFamily(settings.font)
    val style = readerStyle(settings, Look.colors.ink, family, route.last().target)
    val gap = with(LocalDensity.current) {
        (style.fontSize * settings.paragraphSpacing).toDp()
    }
    val paragraphs = remember(translated) {
        val indented = ParagraphStyle(textIndent = TextIndent(PARAGRAPH_INDENT))
        buildAnnotatedString {
            translated.split("\n\n").forEach { withStyle(indented) { append(it) } }
        }
    }
    val margin = settings.margin.dp
    val docked = if (viewModel.listening()) READER_BAR else 0.dp
    val scroll = rememberScrollState()
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val side = sideMargin(maxWidth, margin)
        val framed =
            Modifier.fillMaxHeight()
                .verticalScroll(scroll, enabled = scroll.maxValue > 0)
                .padding(top = maxOf(margin, READER_BAR), bottom = maxOf(margin, docked))
        val frame = if (flowing) Modifier else framed
        ParagraphText(paragraphs, style, gap, frame.padding(horizontal = side))
    }
}

@Composable
private fun Translation(viewModel: ReaderViewModel, text: String, route: List<Model>) {
    val failed = stringResource(R.string.translation_failed)
    val translated by produceState("", text, route) {
        viewModel.translate(text, route)
            .catch { emit(failed) }
            .collect { value = it }
    }
    val language = LocaleList(route.last().target)
    Text(
        translated.ifEmpty { "…" },
        Modifier.padding(horizontal = ScreenPadding),
        style = Look.type.body.copy(localeList = language),
    )
}

@Composable
private fun DefinitionSheet(state: ReaderState) {
    val viewModel = state.viewModel
    val (word, sentence) = viewModel.defining ?: return
    val context = LocalContext.current
    val uri = LocalUriHandler.current
    val settings = loadedSettings() ?: Settings()
    val language = state.language(settings)
    val speech = rememberWordSpeech(language)
    val definition by produceState<String?>("", word, language) {
        value = viewModel.define(word, language)
    }
    Sheet(onDismiss = { viewModel.defining = null }, title = word) {
        val text = definition ?: stringResource(R.string.no_definition)
        DefinitionText(text)
        Chips {
            val added = System.currentTimeMillis()
            val meaning = definition.orEmpty()
            val entry = SavedWord(
                word, language, sentence, meaning, viewModel.work, state.title, added,
            )
            SaveWordPill(viewModel, entry, enabled = definition != "")
            val listen = stringResource(R.string.listen)
            Pill(listen, icon = Icons.AutoMirrored.Rounded.VolumeUp) {
                speech.speak(word)
            }
            if (settings.isOffline(context)) return@Chips
            Pill(stringResource(R.string.wikipedia), kind = PillKind.Bare) {
                uri.openUri("https://$language.wikipedia.org/wiki/${Uri.encode(word)}")
            }
        }
    }
}

@Composable
private fun SaveWordPill(viewModel: ReaderViewModel, word: SavedWord, enabled: Boolean) {
    val words by viewModel.words.collectAsStateWithLifecycle()
    val saved = words.orEmpty().any { it.key == word.key }
    Pill(
        stringResource(if (saved) R.string.word_saved else R.string.save_word),
        icon = if (saved) Icons.Rounded.Check else Icons.Rounded.Add,
        kind = if (saved) PillKind.Soft else PillKind.Line,
        enabled = enabled && words != null,
    ) { viewModel.toggleWord(word, saved) }
}

@Composable
private fun rememberWordSpeech(language: String): WordSpeech {
    val context = LocalContext.current
    val speech =
        remember(language) { WordSpeech(context, Locale.forLanguageTag(language)) }
    DisposableEffect(speech) { onDispose(speech::close) }
    return speech
}

private class WordSpeech(context: Context, private val locale: Locale) {
    private val engine = TextToSpeech(context.applicationContext) { status ->
        if (status == TextToSpeech.SUCCESS) ready = true
    }
    private var ready = false

    fun speak(word: String) {
        if (!ready) return
        engine.language = locale
        engine.speak(word, TextToSpeech.QUEUE_FLUSH, null, word)
    }

    fun close() = engine.shutdown()
}

@Composable
private fun FootnoteSheet(viewModel: ReaderViewModel) {
    val note = viewModel.footnote ?: return
    Sheet(onDismiss = { viewModel.footnote = null }) {
        Text(note, style = Look.type.body)
    }
}

@Composable
private fun rememberNotesExport(state: ReaderState): (NotesAction) -> Unit {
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
private fun NotesTab(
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
private fun PeopleTab(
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
        onShare = {
            context.shareText(quoteText(it, state.title, state.author), state.title)
        },
        onDismiss = { viewModel.editing = null },
    )
}

@Composable
private fun PageImage(document: TextDocument, path: String, modifier: Modifier) {
    val image by produceState<ByteArray?>(null, path) {
        value = withContext(Dispatchers.IO) { document.image(path) }
    }
    AsyncImage(
        image,
        contentDescription = null,
        contentScale = ContentScale.Fit,
        modifier = modifier.padding(PAGE_PADDING),
    )
}

@Composable
private fun PagedReader(
    state: ReaderState,
    document: PagedDocument,
    progress: Progress,
    settings: Settings,
) {
    val count = document.pageCount
    fun shown(page: Int) = page.coerceIn(0, maxOf(0, count - 1))
    val stored = state.viewModel.stored
    val bookmarks by state.viewModel.bookmarks.collectAsStateWithLifecycle()
    val marks = remember(bookmarks, count) {
        PageMarks(bookmarks.map { it to shown(it.page) }) { Bookmark(page = it) }
    }
    val narration by state.viewModel.narration.collectAsStateWithLifecycle()
    val spoken = narration.section.takeIf {
        narration.playing && narration.work == state.viewModel.work
    }
    val hasAudio by state.viewModel.hasAudio.collectAsStateWithLifecycle()
    val listening = state.viewModel.listening()
    val text by produceState<TextDocument?>(null) { value = state.viewModel.text.await() }
    val textPages = remember(text) { text?.sections.orEmpty().mapIndexed(::sectionPage) }
    val highlights by state.viewModel.highlights.collectAsStateWithLifecycle()
    val hits by state.viewModel.hits.collectAsStateWithLifecycle()
    val export = rememberNotesExport(state)
    val zoom = remember { mutableStateOf(Zoom()) }
    var rightToLeft by rememberSaveable {
        mutableStateOf(
            progress.rightToLeft
                ?: pagesRightToLeft(settings.rightToLeft, document.rightToLeft),
        )
    }

    BoxWithConstraints(
        Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.systemBars),
    ) {
        val twoPages = settings.showsTwoPages(maxWidth, maxHeight)
        val initial = shown((stored.value ?: progress).page)
        val wide = widePages(document, twoPages, initial)
            ?: return@BoxWithConstraints Loading()
        val spreads = remember(count, twoPages, wide) {
            spreadsOf(count, twoPages, alone = wide + COVER)
        }
        val pager = rememberStoredPager(initial, spreads)
        FollowSpoken(pager, spoken)
        fun progressAt(page: Int) = progress.copy(
            page = page,
            pages = count,
            rightToLeft = rightToLeft,
            read = ((pager.pagesWith(page).last + 1f) / count).takeIf { count > 0 },
        ).onPage()
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        val docked = if (listening) READER_BAR else 0.dp
        val dockPixels = with(LocalDensity.current) { docked.roundToPx() }
        val pageSize = IntSize(width, height - dockPixels)
        val annotator = rememberAnnotator(textPages, emptyList(), Offset.Zero, pager) {
            zoom.value.scale
        }
        Pages(
            pager,
            state.copy(onFontScale = null),
            emptyList(),
            marks,
            save = ::progressAt,
            pageOf = { shown(it.page) },
            notes = text?.let {
                { onSelect -> NotesTab(state, textPages, export, onSelect) }
            },
            people = text?.let {
                { shown, onSelect -> PeopleTab(state, textPages, shown, onSelect) }
            },
            search = text?.let {
                { onSelect ->
                    val viewModel = state.viewModel
                    SearchPanel(viewModel, hits, emptyList(), Match::section, onSelect)
                }
            },
            onTap = { first, offset ->
                val spread = pager.pagesWith(first)
                val point = zoom.value.content(offset)
                val slot = width / spread.count()
                val (index, place) = placeIn(spread, point, slot, rightToLeft)
                annotator.tap(index, place, highlights, onNote = {}) {
                    state.viewModel.editing = Editing(it.created)
                }
            },
            onListen = {
                state.viewModel.listen(state.title) {
                    sourceOf(text ?: document, progressAt(pager.currentPage))
                }
            }.takeIf { document is PdfDocument || hasAudio },
            onTextView = { state.viewModel.showText(progressAt(pager.currentPage)) }
                .takeIf { document is PdfDocument && document.hasTexts },
            textOf = text?.let { { shown -> pageText(textPages, shown) } },
            zoom = zoom,
            rightToLeft = rightToLeft,
            onDirection = {
                rightToLeft = !rightToLeft
                state.viewModel.save(progressAt(pager.currentPage), pagesRead = 0)
            },
            spoken = spoken,
        ) {
            val pageZoom = if (it.first == pager.currentPage) zoom.value else Zoom()
            Box(Modifier.padding(bottom = docked)) {
                DocumentSpread(
                    document,
                    it,
                    rightToLeft,
                    pageSize,
                    pageZoom,
                    overlay = { index, slot, spine, modifier ->
                        if (document !is PdfDocument) return@DocumentSpread
                        val page = textPages.getOrNull(index) ?: return@DocumentSpread
                        val glyphs = rememberGlyphText(document, page, slot, spine)
                        key(annotator, glyphs) {
                            GlyphLayer(state, page, glyphs, annotator, modifier)
                        }
                    },
                )
            }
        }
        Annotations(state, annotator, docked)
    }
}

private fun sectionPage(section: Int, blocks: List<Block>) = TextPage(
    section,
    start = 0,
    buildAnnotatedString {
        blocks.forEach { withStyle(ParagraphStyle()) { append(it.text) } }
    },
)

internal fun fittedPage(width: Float, height: Float, slot: IntSize, spine: Float): Rect {
    val scale = minOf(slot.width / width, slot.height / height)
    val size = Size(width * scale, height * scale)
    val left = (slot.width - size.width) * (1 + spine) / 2
    return Rect(Offset(left, (slot.height - size.height) / 2), size)
}

@Composable
private fun rememberGlyphText(
    pdf: PdfDocument,
    page: TextPage,
    slot: IntSize,
    spine: Float,
): GlyphText? {
    val text by produceState<GlyphText?>(null, page, slot, spine) {
        value = withContext(Dispatchers.IO) {
            val found = runSuspendCatching { pdf.glyphs(page.section) }.getOrNull()
                ?: return@withContext null
            val frame = fittedPage(found.width, found.height, slot, spine)
            val areas = glyphAreas(page.text.text, found.glyphs).map {
                it?.placedOn(frame)
            }
            GlyphText(page.plain(), areas)
        }
    }
    return text
}

private fun Area.placedOn(frame: Rect) = Rect(
    frame.left + left * frame.width,
    frame.top + top * frame.height,
    frame.left + right * frame.width,
    frame.top + bottom * frame.height,
)

@Composable
private fun GlyphLayer(
    state: ReaderState,
    page: TextPage,
    glyphs: GlyphText?,
    annotator: Annotator,
    modifier: Modifier,
) {
    if (glyphs == null) return Spacer(modifier)
    val viewModel = state.viewModel
    val highlights by viewModel.highlights.collectAsStateWithLifecycle()
    val hits by viewModel.hits.collectAsStateWithLifecycle()
    val selectionColor = LocalTextSelectionColors.current.backgroundColor
    val matches = remember(page, hits.query) { matchRanges(page.text.text, hits.query) }
    DisposableEffect(Unit) {
        annotator.layouts[page.section] = glyphs
        onDispose { annotator.forget(page.section) }
    }
    Spacer(
        modifier.fillMaxHeight()
            .onGloballyPositioned { annotator.place(page.section, it) }
            .annotating(viewModel, annotator, page.section) { position ->
                glyphs.charAt(position)?.let { glyphs.wordAt(position) }
            }
            .drawBehind {
                highlights.forEach { highlight ->
                    val range = highlight.rangeOn(page.section, 0, page.text.length)
                        ?: return@forEach
                    val noted = highlight.note.isNotBlank()
                    glyphMarks(glyphs, range, highlight.color.wash, underlined = noted)
                }
                matches.forEach { glyphMarks(glyphs, it, SEARCH_MATCH) }
                page.part(annotator.selection)
                    ?.let { glyphMarks(glyphs, it, selectionColor) }
            },
    )
}

private fun DrawScope.glyphMarks(
    glyphs: GlyphText,
    range: IntRange,
    color: Color,
    underlined: Boolean = false,
) = glyphs.lines(range.first, range.last + 1).forEach { line ->
    val area = line.inflate(1.dp.toPx())
    drawRect(color, area.topLeft, area.size)
    if (!underlined) return@forEach
    drawLine(Color.Black, area.bottomLeft, area.bottomRight, 1.dp.toPx())
}

private const val COVER = 0

@Composable
private fun widePages(document: PagedDocument, twoPages: Boolean, shown: Int): Set<Int>? {
    if (!twoPages) return emptySet()
    val wide by produceState<Set<Int>?>(null, document) {
        withContext(Dispatchers.IO) {
            fun wideIn(pages: List<Int>) = pages.filter {
                ensureActive()
                runCatching { document.isWide(it) }.getOrDefault(false)
            }.toSet()

            val pages = List(document.pageCount) { it }
            val opened = wideIn(pages.take(shown + 2))
            value = opened
            value = opened + wideIn(pages.drop(shown + 2))
        }
    }
    return wide
}

internal fun spineSide(index: Int, spread: IntRange, rightToLeft: Boolean) = when {
    spread.first == spread.last -> 0f
    (index == spread.first) != rightToLeft -> 1f
    else -> -1f
}

@Composable
private fun DocumentSpread(
    document: PagedDocument,
    spread: IntRange,
    rightToLeft: Boolean,
    size: IntSize,
    zoom: Zoom,
    overlay: @Composable (Int, IntSize, spine: Float, Modifier) -> Unit,
) = Box(Modifier.fillMaxSize().clipToBounds()) {
    val pageSize = IntSize(size.width / spread.count(), size.height)
    Row(Modifier.fillMaxSize().zoomed(zoom)) {
        spread.forEach {
            val spine = spineSide(it, spread, rightToLeft)
            DocumentPage(document, it, pageSize, spine, Modifier.weight(1f))
        }
    }
    if (document is PdfDocument && zoom.zoomed) {
        spread.forEach {
            SharpPdfPage(document, it, size, spineSide(it, spread, rightToLeft), zoom)
        }
    }
    Row(Modifier.fillMaxSize().zoomed(zoom)) {
        spread.forEach {
            val spine = spineSide(it, spread, rightToLeft)
            overlay(it, pageSize, spine, Modifier.weight(1f))
        }
    }
}

@Composable
private fun DocumentPage(
    document: PagedDocument,
    index: Int,
    size: IntSize,
    spine: Float,
    modifier: Modifier,
) {
    val page by produceState<Result<Any>?>(null, index, size) {
        value = withContext(Dispatchers.IO) {
            runSuspendCatching { document.page(index, size.width, size.height) }
        }
    }
    var failed by remember(page) { mutableStateOf(false) }
    val context = LocalPlatformContext.current
    Box(modifier.fillMaxHeight(), contentAlignment = Alignment.Center) {
        val image = page?.getOrNull()
        if (page == null) return@Box Ring(null, size = 32.dp)
        if (image == null || failed) {
            val message = stringResource(R.string.page_failed)
            return@Box EmptyState(Icons.Rounded.BrokenImage, message)
        }
        val request = remember(image, size) {
            ImageRequest.Builder(context)
                .data(image)
                .size(size.width * DETAIL, size.height * DETAIL)
                .build()
        }
        val description = stringResource(R.string.page_of, index + 1, document.pageCount)
        AsyncImage(
            request,
            contentDescription = description,
            alignment = BiasAbsoluteAlignment(spine, 0f),
            contentScale = ContentScale.Fit,
            onError = { failed = true },
            modifier = Modifier.fillMaxSize(),
        )
    }
}

@Composable
private fun SharpPdfPage(
    pdf: PdfDocument,
    index: Int,
    size: IntSize,
    spine: Float,
    zoom: Zoom,
) {
    val sharp by produceState<Pair<Zoom, ImageBitmap>?>(null, zoom, spine) {
        delay(SHARPEN_DELAY)
        val rendered = withContext(Dispatchers.IO) {
            runSuspendCatching {
                val (left, top) = zoom.offset
                pdf.zoomedPage(
                    index, size.width, size.height, spine, zoom.scale, left, top,
                )
            }.getOrNull()
        }
        value = rendered?.let { zoom to it.asImageBitmap() }
    }
    sharp?.takeIf { it.first == zoom }?.let {
        Image(it.second, contentDescription = null, Modifier.fillMaxSize())
    }
}

@Composable
private fun SlidingBar(
    visible: Boolean,
    modifier: Modifier = Modifier,
    hiddenOffset: (Int) -> Int = { it },
    content: @Composable () -> Unit,
) {
    val enter = fadeIn() + slideInVertically(initialOffsetY = hiddenOffset)
    val exit = fadeOut() + slideOutVertically(targetOffsetY = hiddenOffset)
    val reduced = LocalReducedMotion.current
    AnimatedVisibility(
        visible,
        modifier,
        enter = if (reduced) EnterTransition.None else enter,
        exit = if (reduced) ExitTransition.None else exit,
    ) { content() }
}

internal fun pagesRightToLeft(setting: Boolean, book: Boolean) = setting || book

internal enum class TapAction { Previous, Next, Menu }

private const val TURN_ZONE = 0.25f

internal fun tapAction(
    x: Float,
    width: Int,
    menuShown: Boolean,
    rightToLeft: Boolean = false,
) = when {
    menuShown -> TapAction.Menu
    x < width * TURN_ZONE -> if (rightToLeft) TapAction.Next else TapAction.Previous
    x > width * (1 - TURN_ZONE) -> if (rightToLeft) TapAction.Previous else TapAction.Next
    else -> TapAction.Menu
}

private const val MAX_ZOOM = 5f
private const val DOUBLE_TAP_ZOOM = 2.5f
private const val DETAIL = 2
private const val SHARPEN_DELAY = 150L

@Immutable
internal data class Zoom(val scale: Float = 1f, val offset: Offset = Offset.Zero) {
    val zoomed
        get() = scale > 1f

    fun by(centroid: Offset, factor: Float, pan: Offset, size: Size): Zoom {
        val scaled = (scale * factor).coerceIn(1f, MAX_ZOOM)
        val moved = centroid - (centroid - offset) * (scaled / scale) + pan
        val x = moved.x.coerceIn(size.width * (1 - scaled), 0f)
        val y = moved.y.coerceIn(size.height * (1 - scaled), 0f)
        return Zoom(scaled, Offset(x, y))
    }

    fun toggled(at: Offset, size: Size) =
        if (zoomed) Zoom() else by(at, DOUBLE_TAP_ZOOM, Offset.Zero, size)

    fun content(point: Offset) = (point - offset) / scale
}

private fun Modifier.zoomed(zoom: Zoom) = graphicsLayer {
    transformOrigin = TransformOrigin(0f, 0f)
    scaleX = zoom.scale
    scaleY = zoom.scale
    translationX = zoom.offset.x
    translationY = zoom.offset.y
}

private fun chapterAt(chapters: List<Pair<String, Int>>, page: Int) =
    chapters.lastOrNull { it.second in 0..page }

@Composable
private fun rememberStoredPager(initial: Int, spreads: List<IntRange>): PageState =
    remember(spreads) {
        SnappedPages(PagerState(spreads.indexOfPage(initial)) { spreads.size }, spreads)
    }

@Composable
private fun rememberScrolledPages(initial: Int, count: Int): ScrolledPages {
    val pageCount by rememberUpdatedState(count)
    val pages = remember { ScrolledPages(LazyListState(initial)) { pageCount } }
    LaunchedEffect(pages) {
        snapshotFlow { pages.currentPage to pages.list.isScrollInProgress }
            .collect { (page, moving) -> if (!moving) pages.settledPage = page }
    }
    return pages
}

@Composable
private fun FollowSpoken(pager: PageState, spoken: Int?) = LaunchedEffect(spoken) {
    if (spoken != null && spoken !in pager.shown) pager.animateScrollToPage(spoken)
}

@Stable
private sealed interface PageState {
    val currentPage: Int
    val settledPage: Int
    val pageCount: Int
    val scrollable: ScrollableState
    val shown get() = pagesWith(currentPage)

    fun pagesWith(page: Int) = page..page

    suspend fun scrollToPage(page: Int)

    suspend fun animateScrollToPage(page: Int)

    suspend fun autoScroll(distance: (Long) -> Float, stopsAt: (Int) -> Boolean) {
        while (scrollable.canScrollForward) {
            val page = currentPage
            var last = withFrameNanos { it }
            scrollable.scroll {
                while (currentPage == page && scrollable.canScrollForward) {
                    val now = withFrameNanos { it }
                    scrollBy(distance(now - last))
                    last = now
                }
            }
            if (stopsAt(currentPage)) return
        }
    }
}

private class SnappedPages(val pager: PagerState, val spreads: List<IntRange>) :
    PageState {
    override val currentPage get() = firstPage(pager.currentPage)
    override val settledPage get() = firstPage(pager.settledPage)
    override val pageCount = spreads.sumOf { it.count() }
    override val scrollable get() = pager

    private fun firstPage(spread: Int) = spreads.getOrNull(spread)?.first ?: 0

    override fun pagesWith(page: Int) =
        spreads.getOrElse(spreads.indexOfPage(page)) { page..page }

    override suspend fun scrollToPage(page: Int) =
        pager.scrollToPage(spreads.indexOfPage(page))

    override suspend fun animateScrollToPage(page: Int) =
        pager.animateScrollToPage(spreads.indexOfPage(page))
}

private class ScrolledPages(val list: LazyListState, private val count: () -> Int) :
    PageState {
    override val currentPage by derivedStateOf { existing(list.firstVisibleItemIndex) }
    override var settledPage by mutableIntStateOf(list.firstVisibleItemIndex)
    override val pageCount get() = count()
    override val scrollable get() = list

    private fun existing(page: Int) = page.coerceIn(0, maxOf(0, count() - 1))

    override suspend fun scrollToPage(page: Int) = list.scrollToItem(existing(page))

    override suspend fun animateScrollToPage(page: Int) =
        list.animateScrollToItem(existing(page))

    suspend fun turn(step: Int, reduced: Boolean) {
        val layout = list.layoutInfo
        val screen = layout.viewportSize.height - 2 * layout.beforeContentPadding
        val distance = (step * screen).toFloat()
        if (reduced) list.scrollBy(distance) else list.animateScrollBy(distance)
    }

    private fun topOf(page: Int, offset: Int, space: Float, annotator: Annotator): Int? {
        val layout = annotator.stackedText(page) ?: return null
        val top = layout.edge(minOf(offset, layout.parts.last().end), start = true).top
        return (space + top).roundToInt()
    }

    suspend fun scrollToText(page: Int, offset: Int, space: Float, annotator: Annotator) {
        scrollToPage(page)
        if (offset <= 0) return
        list.scrollToItem(page, topOf(page, offset, space, annotator) ?: return)
    }

    suspend fun followText(
        page: Int,
        offset: Int,
        space: Float,
        height: Int,
        annotator: Annotator,
    ) {
        val top = topOf(page, offset, space, annotator) ?: return
        if (top < list.firstVisibleItemScrollOffset + height) return
        list.animateScrollToItem(page, top)
    }
}

private enum class AutoScroll { Off, Paused, Moving }

@Composable
private fun rememberAutoScroll(
    pager: PageState,
    chapters: List<Pair<String, Int>>,
): MutableState<AutoScroll> {
    val state = remember(pager) { mutableStateOf(AutoScroll.Off) }
    val settings by rememberUpdatedState(loadedSettings() ?: Settings())
    val density = LocalDensity.current
    LaunchedEffect(state.value) {
        if (state.value != AutoScroll.Moving) return@LaunchedEffect
        try {
            pager.autoScroll(
                {
                    with(density) {
                        scrolledDistance(settings.autoScrollSpeed, it).toPx()
                    }
                },
                { page ->
                    settings.autoScrollStops && chapters.any { it.second == page }
                },
            )
        } finally {
            if (state.value == AutoScroll.Moving) state.value = AutoScroll.Paused
        }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) {
        if (state.value == AutoScroll.Moving) state.value = AutoScroll.Paused
    }
    return state
}

@Composable
private fun AutoScrollBar(moving: Boolean, onToggle: () -> Unit, onClose: () -> Unit) {
    val (settings, update) = rememberSettings() ?: return
    val speed = settings.autoScrollSpeed
    fun change(step: Int) = update {
        it.copy(autoScrollSpeed = (it.autoScrollSpeed + step).coerceIn(SCROLL_SPEEDS))
    }
    Row(
        Modifier.padding(8.dp).floating(CircleShape).padding(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconAction(
            if (moving) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
            stringResource(if (moving) R.string.pause else R.string.play),
            onClick = onToggle,
        )
        IconAction(
            Icons.Rounded.Remove,
            stringResource(R.string.scroll_slower),
            enabled = speed > SCROLL_SPEEDS.first,
        ) { change(-1) }
        Hint("$speed", Modifier.widthIn(min = 24.dp), textAlign = TextAlign.Center)
        IconAction(
            Icons.Rounded.Add,
            stringResource(R.string.scroll_faster),
            enabled = speed < SCROLL_SPEEDS.last,
        ) { change(1) }
        IconAction(
            Icons.Rounded.Close, stringResource(R.string.close), onClick = onClose,
        )
    }
}

@Composable
private fun Pages(
    pager: PageState,
    state: ReaderState,
    chapters: List<Pair<String, Int>>,
    marks: PageMarks,
    zoom: MutableState<Zoom>,
    save: (Int) -> Progress,
    pageOf: (Progress) -> Int,
    notes: (@Composable (onSelect: (Int) -> Unit) -> Unit)? = null,
    people: (@Composable (shown: Int, onSelect: (Int) -> Unit) -> Unit)? = null,
    search: (@Composable (onSelect: (Int) -> Unit) -> Unit)? = null,
    onTap: (Int, Offset) -> Boolean = { _, _ -> false },
    onListen: (() -> Unit)? = null,
    highlightsSpoken: Boolean = false,
    doubleTapZoom: Boolean = true,
    rightToLeft: Boolean = false,
    onDirection: (() -> Unit)? = null,
    onTextView: (() -> Unit)? = null,
    textOf: ((IntRange) -> String)? = null,
    spoken: Int? = null,
    scrollPage: ScrollPage = ScrollPage(),
    percentAt: (Int) -> Int = { (it + 1) * 100 / maxOf(1, pager.pageCount) },
    page: @Composable (IntRange) -> Unit,
) {
    val viewModel = state.viewModel
    val spokenPage by rememberUpdatedState(spoken)
    val askNotifications = rememberNotificationRequest()
    val tapped by rememberUpdatedState(onTap)
    val heard = heardOf(viewModel.work)
    val listening = heard != null || viewModel.starting
    val scope = rememberCoroutineScope()
    var chrome by viewModel::chrome
    var showChapters by viewModel::showChapters
    var showText by rememberSaveable { mutableStateOf(false) }
    var autoScroll by rememberAutoScroll(pager, chapters)
    val moving = autoScroll == AutoScroll.Moving
    val route = rememberTranslationRoute(state)
    val missing = missingModels(route)
    val translated =
        viewModel.translatesPages && route.isNotEmpty() && missing.isEmpty()
    fun toggleAutoScroll() {
        autoScroll = if (moving) AutoScroll.Paused else AutoScroll.Moving
    }
    val ribbon = Look.colors.tinted(learnedCoverTone(state.book)).accent
    var furthest by rememberSaveable { mutableIntStateOf(pager.currentPage) }
    var previous by remember { mutableIntStateOf(pager.currentPage) }
    val chapter = chapterAt(chapters, pager.shown.last)
    val focus = remember { FocusRequester() }
    val reduced = LocalReducedMotion.current
    fun turn(page: Int) = scope.launch {
        if (reduced) pager.scrollToPage(page) else pager.animateScrollToPage(page)
    }

    fun step(direction: Int) = scope.launch {
        if (pager is ScrolledPages) return@launch pager.turn(direction, reduced)
        turn(if (direction > 0) pager.shown.last + 1 else pager.shown.first - 1)
    }

    var jump by remember(pager.pageCount) { mutableStateOf<Jump?>(null) }
    fun jumpTo(page: Int) {
        jump = jump.then(pager.currentPage, pager.pagesWith(page).first)
        showChapters = false
        viewModel.showSearch = false
        chrome = false
        scope.launch { pager.scrollToPage(page) }
    }

    fun tap(pages: IntRange, offset: Offset, width: Int) {
        if (listening && viewModel.listenOpen) {
            viewModel.listenOpen = false
            return
        }
        if (tapped(pages.first, offset)) return
        if (autoScroll != AutoScroll.Off) return toggleAutoScroll()
        if (state.scroll) {
            chrome = !chrome
            return
        }
        when (tapAction(offset.x, width, chrome, rightToLeft)) {
            TapAction.Previous -> turn(pages.first - 1)
            TapAction.Next -> turn(pages.last + 1)
            TapAction.Menu -> chrome = !chrome
        }
    }
    val currentTap by rememberUpdatedState(::tap)

    LaunchedEffect(chrome, showChapters, viewModel.showSearch) {
        if (!chrome && !showChapters && !viewModel.showSearch) focus.requestFocus()
    }

    LaunchedEffect(onListen != null) {
        if (onListen != null && viewModel.shouldResumeAudio()) onListen()
    }

    BackHandler(listening && viewModel.listenOpen) { viewModel.listenOpen = false }

    BackHandler(autoScroll != AutoScroll.Off) { autoScroll = AutoScroll.Off }

    LaunchedEffect(chrome) {
        if (!chrome) return@LaunchedEffect
        viewModel.listenOpen = false
        autoScroll = AutoScroll.Off
    }

    LaunchedEffect(pager.currentPage, translated) { zoom.value = Zoom() }

    val pageSizes = remember { mutableMapOf<Int, Size>() }
    val transform = rememberTransformableState { centroid, factor, pan, _ ->
        val size = pageSizes[pager.currentPage] ?: Size.Zero
        zoom.value = zoom.value.by(centroid, factor, pan, size)
    }
    val pageDirection = if (rightToLeft) LayoutDirection.Rtl else LayoutDirection.Ltr

    LifecycleEventEffect(Lifecycle.Event.ON_START) {
        val page = viewModel.stored.value?.let(pageOf)
        if (page == null || page in pager.shown) return@LifecycleEventEffect
        previous = pager.pagesWith(page).first
        scope.launch { pager.scrollToPage(page) }
    }

    val synced by viewModel.synced.collectAsStateWithLifecycle()
    LaunchedEffect(synced) {
        synced?.let { jumpTo(pageOf(it)) } ?: return@LaunchedEffect
        viewModel.consumeSynced()
    }

    LaunchedEffect(pager.settledPage) {
        val settled = pager.settledPage
        val spokenFirst = spokenPage?.let { pager.pagesWith(it).first }
        handPagesRead(previous, settled, furthest, spokenFirst)?.let { read ->
            viewModel.save(save(settled), read)
        }
        val left = pager.pagesWith(previous)
        viewModel.settle(if (settled == left.last + 1) left.count() else 0)
        if (settled == jump?.from) jump = null
        furthest = maxOf(furthest, settled)
        previous = settled
    }

    val pageLabel =
        stringResource(R.string.page_of, pager.settledPage + 1, pager.pageCount)
    val controls = stringResource(R.string.toggle_controls)
    val nextPage = stringResource(R.string.next_page)
    val previousPage = stringResource(R.string.previous_page)
    fun turnAction(label: String, pages: Int) = CustomAccessibilityAction(label) {
        step(pages)
        true
    }

    fun Modifier.pageActions() = semantics {
        onClick(controls) {
            chrome = !chrome
            true
        }
        customActions = listOf(
            turnAction(nextPage, 1),
            turnAction(previousPage, -1),
        )
    }

    fun Modifier.pageTaps(pages: IntRange) =
        pointerInput(pages, rightToLeft, zoom, translated) {
            val toggleZoom = { at: Offset ->
                zoom.value = zoom.value.toggled(at, size.toSize())
            }
            detectTapGestures(
                onDoubleTap = toggleZoom.takeIf { doubleTapZoom && !translated },
                onLongPress = {},
            ) { currentTap(pages, it, size.width) }
        }

    fun openPlayer(start: () -> Unit) {
        if (!listening) return askNotifications(start)
        chrome = false
        viewModel.listenOpen = true
    }

    Box(
        Modifier.fillMaxSize()
            .screenOn(moving)
            .semantics {
                contentDescription = pageLabel
                liveRegion = LiveRegionMode.Polite
            }
            .focusRequester(focus)
            .focusable()
            .onPreviewKeyEvent { event ->
                val pages = pageStep(event.key, state.volumeKeys, rightToLeft)
                if (pages != null && event.type == KeyEventType.KeyDown) step(pages)
                pages != null
            },
    ) {
        CompositionLocalProvider(LocalLayoutDirection provides pageDirection) {
            ReaderPager(
                pager,
                state.scroll,
                scrollPage,
                userScrollEnabled = !zoom.value.zoomed,
            ) { pages ->
                Box(
                    Modifier.fillMaxSize()
                        .onSizeChanged { pageSizes[pages.first] = it.toSize() }
                        .pageActions()
                        .transformable(
                            transform,
                            canPan = { zoom.value.zoomed },
                            enabled = !translated,
                        )
                        .pageTaps(pages),
                ) {
                    val text = if (translated) textOf?.invoke(pages) else null
                    if (text.isNullOrBlank()) {
                        page(pages)
                    } else {
                        TranslatedPage(state, text, route, pager is ScrolledPages) {
                            page(pages)
                        }
                    }
                    if (!chrome && marks.on(pages).isNotEmpty()) BookmarkRibbon(ribbon)
                }
            }
        }
        CoverTheme(learnedCoverTone(state.book)) {
            SlidingBar(chrome, Modifier.align(Alignment.TopCenter), { -it / 2 }) {
                val onPage = marks.on(pager.shown)
                val contents =
                    if (chapters.isEmpty()) SheetTab.Saved else SheetTab.Contents
                ReaderTopBar(
                    state,
                    bookmarked = onPage.isNotEmpty(),
                    onBookmark = {
                        viewModel.toggleBookmark(onPage) {
                            marks.create(pager.currentPage)
                        }
                    },
                    onSearch = {
                        chrome = false
                        viewModel.showSearch = true
                    }.takeIf { search != null },
                    contents = contents,
                    onContents = { showChapters = true },
                    listening = listening,
                    onListen = onListen?.let { start -> { openPlayer(start) } },
                    rightToLeft = rightToLeft,
                    onDirection = onDirection,
                )
            }
            Column(
                Modifier.align(Alignment.BottomCenter).imePadding(),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                SlidingBar(autoScroll != AutoScroll.Off) {
                    AutoScrollBar(moving, ::toggleAutoScroll) {
                        autoScroll = AutoScroll.Off
                    }
                }
                SlidingBar(chrome) {
                    val page = pager.currentPage
                    ReaderBottomBar(
                        pager,
                        chapter?.first,
                        timeLeft(
                            viewModel.pace, chapters, pager.shown.last, pager.pageCount,
                        ),
                        { showText = true }
                            .takeIf { state.onFontScale != null || onTextView != null },
                        onAutoScroll = {
                            chrome = false
                            autoScroll = AutoScroll.Moving
                        }.takeIf { state.scroll && !listening },
                        onTranslate = {
                            viewModel.translatesPages = !translated
                            chrome = false
                        }.takeIf { textOf != null && route.isNotEmpty() },
                        translated,
                        pageDirection,
                        jump?.from?.takeIf { it != page },
                        percentAt,
                        onReturn = {
                            jump?.let { scope.launch { pager.scrollToPage(it.from) } }
                            jump = null
                        },
                    ) { target ->
                        jump = jump.then(page, pager.pagesWith(target).first)
                        scope.launch { pager.scrollToPage(target) }
                    }
                }
                SlidingBar(listening) {
                    ListenDock(
                        viewModel.work,
                        state.title,
                        heard,
                        viewModel.listenOpen,
                        showSpoken = !highlightsSpoken,
                        onExpand = { open ->
                            viewModel.listenOpen = open
                            if (open) chrome = false
                        },
                        onSettings = { state.navigator.settings(SettingsPage.Listening) },
                        modifier = Modifier.dockFrame(),
                    )
                }
            }
            if (showText) {
                TextSheet(state.onFontScale, onTextView) { showText = false }
            }
            if (showChapters) {
                ContentsSheet(
                    chapters,
                    chapter,
                    marks.placed,
                    pager.pageCount,
                    notes,
                    people?.let { tab -> { tab(pager.shown.last, ::jumpTo) } },
                    onDismiss = { showChapters = false },
                    onRemove = viewModel::removeBookmark,
                    onSelect = ::jumpTo,
                )
            }
        }
        if (viewModel.showSearch) search?.invoke(::jumpTo)
        if (viewModel.translatesPages && missing.isNotEmpty()) {
            val dismiss = { viewModel.translatesPages = false }
            Sheet(dismiss, routeName(route), padded = false) {
                TranslatorDownloads(missing)
            }
        }
    }
}

private class ScrollPage(
    val padding: PaddingValues = PaddingValues(),
    val spaceAbove: (Int) -> Dp = { 0.dp },
)

private val SECTION_SPACE = 48.dp
private val SCROLL_END = 24.dp

@Composable
private fun ReaderPager(
    pager: PageState,
    scroll: Boolean,
    scrollPage: ScrollPage,
    userScrollEnabled: Boolean,
    page: @Composable (IntRange) -> Unit,
) = when (pager) {
    is ScrolledPages -> LazyColumn(
        Modifier.fillMaxSize(),
        pager.list,
        contentPadding = scrollPage.padding,
        userScrollEnabled = userScrollEnabled,
    ) {
        items(pager.pageCount) { index ->
            Box(Modifier.padding(top = scrollPage.spaceAbove(index))) {
                page(index..index)
            }
        }
    }

    is SnappedPages if scroll -> VerticalPager(
        pager.pager,
        Modifier.fillMaxSize(),
        beyondViewportPageCount = 1,
        userScrollEnabled = userScrollEnabled,
        flingBehavior = freeFling(),
    ) { page(pager.spreads[it]) }

    is SnappedPages -> HorizontalPager(
        pager.pager,
        Modifier.fillMaxSize(),
        beyondViewportPageCount = 1,
        userScrollEnabled = userScrollEnabled,
    ) { page(pager.spreads[it]) }
}

@Composable
private fun freeFling(): TargetedFlingBehavior {
    val decay = ScrollableDefaults.flingBehavior()
    return remember(decay) {
        object : TargetedFlingBehavior {
            override suspend fun ScrollScope.performFling(
                initialVelocity: Float,
                onRemainingDistanceUpdated: (Float) -> Unit,
            ) = with(decay) { performFling(initialVelocity) }
        }
    }
}

@Composable
private fun Modifier.floating(shape: Shape): Modifier {
    val lift = if (Look.colors.plain) 0.dp else 14.dp
    return shadow(lift, shape).surface(shape).pointerInput(Unit) {
        detectVerticalDragGestures { change, _ -> change.consume() }
    }
}

@Composable
private fun Modifier.dockFrame() =
    fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp).floating(Corners.card)

@Composable
private fun ReaderViewModel.listening() = heardOf(work) != null || starting

@Composable
private fun rememberNotificationRequest(): (() -> Unit) -> Unit {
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

@Composable
private fun BoxScope.BookmarkRibbon(color: Color) {
    Icon(
        Icons.Rounded.Bookmark,
        stringResource(R.string.bookmarks),
        Modifier.align(Alignment.TopEnd).padding(end = 14.dp).size(26.dp),
        color,
    )
}

@Composable
private fun ReaderTopBar(
    state: ReaderState,
    bookmarked: Boolean,
    onBookmark: () -> Unit,
    onSearch: (() -> Unit)?,
    contents: SheetTab,
    onContents: () -> Unit,
    listening: Boolean,
    onListen: (() -> Unit)?,
    rightToLeft: Boolean,
    onDirection: (() -> Unit)?,
) {
    Row(
        Modifier.fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 6.dp)
            .floating(CircleShape)
            .padding(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconAction(
            Icons.AutoMirrored.Rounded.ArrowBack,
            stringResource(R.string.back),
            onClick = state.navigator::back,
        )
        Text(
            state.title,
            Modifier.weight(1f)
                .clickable { state.navigator.bookPage(state.viewModel.work, "reader") }
                .padding(horizontal = 10.dp, vertical = 8.dp),
            style = Look.type.label,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        val search = stringResource(R.string.search_book)
        onSearch?.let { IconAction(Icons.Rounded.Search, search, onClick = it) }
        val listen = stringResource(R.string.listen)
        onListen?.let {
            val tint = if (listening) Look.colors.accent else Look.colors.ink
            IconAction(Icons.Rounded.Headphones, listen, tint = tint, onClick = it)
        }
        onDirection?.let {
            IconAction(
                Icons.Rounded.SwapHoriz,
                stringResource(R.string.right_to_left),
                tint = if (rightToLeft) Look.colors.accent else Look.colors.ink,
                onClick = it,
            )
        }
        val mark = if (bookmarked) R.string.remove_bookmark else R.string.add_bookmark
        IconAction(
            if (bookmarked) Icons.Rounded.Bookmark else Icons.Rounded.BookmarkBorder,
            stringResource(mark),
            tint = if (bookmarked) Look.colors.accent else Look.colors.ink,
            onClick = onBookmark,
        )
        val list = Icons.AutoMirrored.Rounded.Toc
        IconAction(list, stringResource(contents.label), onClick = onContents)
    }
}

@Composable
private fun ReaderBottomBar(
    pager: PageState,
    chapter: String?,
    timeLeft: String?,
    onText: (() -> Unit)?,
    onAutoScroll: (() -> Unit)?,
    onTranslate: (() -> Unit)?,
    translated: Boolean,
    pageDirection: LayoutDirection,
    returnTo: Int?,
    percentAt: (Int) -> Int,
    onReturn: () -> Unit,
    onJump: (Int) -> Unit,
) {
    var dragging by rememberSaveable { mutableStateOf<Float?>(null) }
    Column(
        Modifier.dockFrame().padding(horizontal = 14.dp, vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        returnTo?.let { page ->
            val back = stringResource(R.string.back_to_page, page + 1)
            val spaced = Modifier.padding(bottom = 6.dp)
            Tag(back, spaced, icon = Icons.AutoMirrored.Rounded.Undo, onClick = onReturn)
        }
        chapter?.let { Eyebrow(it, color = Look.colors.accent) }
        CompositionLocalProvider(LocalLayoutDirection provides pageDirection) {
            Scrubber(
                value = dragging ?: pager.currentPage.toFloat(),
                onChange = { dragging = it },
                range = 0f..maxOf(1, pager.pageCount - 1).toFloat(),
                onFinished = {
                    dragging?.let { onJump(it.roundToInt()) }
                    dragging = null
                },
            )
        }
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            val shown = dragging?.roundToInt() ?: pager.currentPage
            val percent = percentAt(pager.pagesWith(shown).last)
            Hint(stringResource(R.string.percent_read, percent))
            onAutoScroll?.let {
                Box(Modifier.align(Alignment.CenterStart)) {
                    val description = stringResource(R.string.auto_scroll)
                    IconAction(
                        Icons.Rounded.KeyboardDoubleArrowDown, description, onClick = it,
                    )
                }
            }
            Row(
                Modifier.align(Alignment.CenterEnd),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                onTranslate?.let {
                    val label =
                        if (translated) {
                            R.string.covers_original
                        } else {
                            R.string.translate_page
                        }
                    val colors = Look.colors
                    val tint = if (translated) colors.accent else colors.ink
                    val icon = Icons.Rounded.Translate
                    IconAction(icon, stringResource(label), tint, onClick = it)
                }
                onText?.let {
                    val description = stringResource(R.string.text_size)
                    val described =
                        Modifier.semantics { contentDescription = description }
                    Tag("Aa", described) { it() }
                }
            }
        }
        timeLeft?.let { Hint(it, textAlign = TextAlign.Center) }
    }
}

@Composable
private fun TextSheet(
    onFontScale: ((Float) -> Unit)?,
    onTextView: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    val (settings, update) = rememberSettings() ?: return
    val title = stringResource(R.string.text_size).takeIf { onFontScale != null }
    Sheet(onDismiss, title, padded = false) {
        onTextView?.let { toggle ->
            SwitchRow(R.string.pdf_text, R.string.pdf_text_hint, onFontScale != null) {
                toggle()
            }
        }
        if (onFontScale == null) return@Sheet
        Row(
            Modifier.fillMaxWidth().padding(horizontal = ScreenPadding - 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val smaller = stringResource(R.string.smaller_text)
            val scale = settings.fontScale
            IconAction(
                Icons.Rounded.TextDecrease, smaller,
                enabled = scale > FONT_SCALES.start,
            ) { onFontScale(-0.1f) }
            Hint(
                "${(settings.fontScale * 100).roundToInt()} %",
                Modifier.weight(1f),
                textAlign = TextAlign.Center,
            )
            val larger = stringResource(R.string.larger_text)
            IconAction(
                Icons.Rounded.TextIncrease, larger,
                enabled = scale < FONT_SCALES.endInclusive,
            ) { onFontScale(0.1f) }
        }
        PageLook(settings, update)
    }
}

private enum class SheetTab(@StringRes val label: Int) {
    Contents(R.string.contents),
    Saved(R.string.saved),
    People(R.string.characters),
}

private enum class SavedKind(@StringRes val label: Int) {
    Bookmarks(R.string.bookmarks),
    Notes(R.string.notes),
}

@Composable
private fun ContentsSheet(
    chapters: List<Pair<String, Int>>,
    current: Pair<String, Int>?,
    bookmarks: List<Pair<Bookmark, Int>>,
    pageCount: Int,
    notes: (@Composable (onSelect: (Int) -> Unit) -> Unit)?,
    people: (@Composable () -> Unit)?,
    onDismiss: () -> Unit,
    onRemove: (Bookmark) -> Unit,
    onSelect: (Int) -> Unit,
) {
    val listed = chapters.filter { it.second >= 0 }
    val tabs = listOfNotNull(
        SheetTab.Contents.takeIf { listed.isNotEmpty() },
        SheetTab.Saved,
        SheetTab.People.takeIf { people != null },
    )
    var selected by rememberSaveable { mutableStateOf(tabs.first()) }
    val title = stringResource(selected.label).takeIf { tabs.size == 1 }
    Sheet(onDismiss, title, padded = false, scroll = false) {
        val side = Modifier.padding(horizontal = ScreenPadding)
        if (tabs.size > 1) {
            Segments(tabs, selected, side, { selected = it }) { stringResource(it.label) }
        }
        if (selected == SheetTab.Contents) {
            return@Sheet ChapterList(listed, current, onSelect)
        }
        if (selected == SheetTab.People) return@Sheet people?.invoke() ?: Unit
        var kind by rememberSaveable { mutableStateOf(SavedKind.Bookmarks) }
        if (notes != null) {
            Row(
                side.padding(vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SavedKind.entries.forEach {
                    Tag(stringResource(it.label), selected = it == kind) { kind = it }
                }
            }
        }
        if (notes != null && kind == SavedKind.Notes) return@Sheet notes(onSelect)
        BookmarkList(bookmarks, chapters, pageCount, onRemove, onSelect)
    }
}

@Composable
private fun ChapterList(
    chapters: List<Pair<String, Int>>,
    current: Pair<String, Int>?,
    onSelect: (Int) -> Unit,
) {
    val start = chapters.indexOf(current).coerceAtLeast(0)
    LazyColumn(state = rememberLazyListState(start)) {
        items(chapters) { chapter ->
            val here = chapter == current
            Row(
                Modifier.fillMaxWidth()
                    .clickable { onSelect(chapter.second) }
                    .padding(horizontal = ScreenPadding, vertical = 14.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    chapter.first,
                    Modifier.weight(1f).alignByBaseline(),
                    if (here) Look.colors.accent else Look.colors.ink,
                    style = if (here) Look.type.subhead else Look.type.body,
                )
                PageNumber(chapter.second, Modifier.alignByBaseline())
            }
        }
    }
}

@Composable
fun PageNumber(index: Int, modifier: Modifier = Modifier) =
    Hint("${index + 1}", modifier, Look.colors.faint)

private val Bookmark.key
    get() = "$section:$offset:$page"

@Composable
private fun BookmarkList(
    bookmarks: List<Pair<Bookmark, Int>>,
    chapters: List<Pair<String, Int>>,
    pageCount: Int,
    onRemove: (Bookmark) -> Unit,
    onSelect: (Int) -> Unit,
) {
    if (bookmarks.isEmpty()) {
        val empty = stringResource(R.string.no_bookmarks)
        return EmptyState(Icons.Rounded.BookmarkBorder, empty)
    }
    val sorted = remember(bookmarks) {
        bookmarks.sortedWith(compareBy({ it.second }, { it.first.offset }))
    }
    LazyColumn {
        items(sorted, key = { it.first.key }) { (mark, page) ->
            val title = chapterAt(chapters, page)?.first
                ?: stringResource(R.string.page_of, page + 1, pageCount)
            BookmarkRow(mark, title, page, { onRemove(mark) }) { onSelect(page) }
        }
    }
}

@Composable
private fun BookmarkRow(
    mark: Bookmark,
    title: String,
    page: Int,
    onRemove: () -> Unit,
    onClick: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(start = ScreenPadding, end = 10.dp)
            .padding(vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Rounded.Bookmark, null, Modifier.size(20.dp), Look.colors.accent)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            val ellipsis = TextOverflow.Ellipsis
            Text(title, style = Look.type.subhead, maxLines = 1, overflow = ellipsis)
            if (mark.excerpt.isNotBlank()) {
                Text(
                    mark.excerpt,
                    color = Look.colors.soft,
                    style = Look.type.note,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        PageNumber(page)
        val remove = stringResource(R.string.remove_bookmark)
        val soft = Look.colors.soft
        IconAction(Icons.Rounded.Close, remove, tint = soft, onClick = onRemove)
    }
}

@Composable
private fun SearchPanel(
    viewModel: ReaderViewModel,
    hits: Hits,
    chapters: List<Pair<String, Int>>,
    pageOf: (Match) -> Int,
    onSelect: (Int) -> Unit,
) {
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val needle = viewModel.query.trim()
    val searching = needle.length >= MIN_QUERY && hits.query != needle
    BackHandler(onBack = viewModel::closeSearch)
    LaunchedEffect(Unit) { if (viewModel.query.isEmpty()) focus.requestFocus() }
    Box(Modifier.fillMaxSize().background(Look.colors.paper).blockTouches()) {
        Column(Modifier.imePadding()) {
            Row(
                Modifier.padding(start = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconAction(
                    Icons.AutoMirrored.Rounded.ArrowBack,
                    stringResource(R.string.back),
                    onClick = viewModel::closeSearch,
                )
                SearchField(
                    viewModel.query,
                    onChange = { viewModel.query = it },
                    hint = stringResource(R.string.search_book),
                    modifier = Modifier.weight(1f).focusRequester(focus),
                    onSubmit = { keyboard?.hide() },
                )
            }
            Box(Modifier.fillMaxWidth().height(4.dp)) { if (searching) Meter(null) }
            val none = hits.query == needle && hits.matches.isEmpty()
            val hint = stringResource(R.string.search_book_hint)
            val noMatches = stringResource(R.string.no_matches)
            when {
                needle.length < MIN_QUERY -> EmptyState(Icons.Rounded.Search, hint)
                none -> EmptyState(Icons.Rounded.SearchOff, noMatches)
                else -> SearchResults(hits, chapters, pageOf, onSelect)
            }
        }
    }
}

private fun snippet(match: Match) = buildAnnotatedString {
    append(match.before)
    withStyle(SpanStyle(fontWeight = FontWeight.Bold, background = SEARCH_MATCH)) {
        append(match.text)
    }
    append(match.after)
}

@Composable
private fun SearchResults(
    hits: Hits,
    chapters: List<Pair<String, Int>>,
    pageOf: (Match) -> Int,
    onSelect: (Int) -> Unit,
) {
    val results = remember(hits) { hits.matches.map { it to pageOf(it) } }
    val count = hits.matches.size
    Eyebrow(
        if (count >= MAX_MATCHES) {
            stringResource(R.string.many_matches, MAX_MATCHES)
        } else {
            pluralStringResource(R.plurals.matches, count, count)
        },
        Modifier.padding(horizontal = ScreenPadding, vertical = 10.dp),
    )
    LazyColumn {
        items(results) { (match, page) ->
            Column(
                Modifier.fillMaxWidth()
                    .clickable { onSelect(page) }
                    .padding(horizontal = ScreenPadding, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Eyebrow(
                        chapterAt(chapters, page)?.first.orEmpty(),
                        Modifier.weight(1f),
                        Look.colors.accent,
                    )
                    val number = stringResource(R.string.page_number, page + 1)
                    Hint(number, color = Look.colors.faint)
                }
                Text(
                    snippet(match),
                    style = Look.type.body,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
