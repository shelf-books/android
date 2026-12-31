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
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.ScrollScope
import androidx.compose.foundation.gestures.ScrollableDefaults
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.foundation.gestures.TargetedFlingBehavior
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.gestures.rememberScrollableState
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.gestures.scrollable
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
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputScope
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

private val SCROLL_SPEEDS = 1..20
private val SCROLL_SPEED_STEP = 3.dp
private const val LONGEST_FRAME = 100_000_000L

internal fun scrolledDistance(speed: Int, nanos: Long) =
    SCROLL_SPEED_STEP * (speed * minOf(nanos, LONGEST_FRAME) / 1e9f)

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

internal fun Modifier.zoomed(zoom: Zoom) = graphicsLayer {
    transformOrigin = TransformOrigin(0f, 0f)
    scaleX = zoom.scale
    scaleY = zoom.scale
    translationX = zoom.offset.x
    translationY = zoom.offset.y
}

@Composable
private fun Modifier.stripZoom(zoom: MutableState<Zoom>): Modifier {
    var area by remember { mutableStateOf(Size.Zero) }
    fun pan(distance: Offset): Offset {
        val before = zoom.value
        zoom.value = before.by(Offset.Zero, 1f, distance * before.scale, area)
        return (zoom.value.offset - before.offset) / before.scale
    }

    val sideways = rememberScrollableState { pan(Offset(it, 0f)).x }
    val pastEnds = remember {
        object : NestedScrollConnection {
            override fun onPostScroll(
                consumed: Offset,
                available: Offset,
                source: NestedScrollSource,
            ) = pan(Offset(0f, available.y))
        }
    }
    return onSizeChanged { area = it.toSize() }
        .clipToBounds()
        .pointerInput(zoom) {
            detectPinches { centroid, pan, factor ->
                zoom.value = zoom.value.by(centroid, factor, pan, area)
            }
        }
        .zoomed(zoom.value)
        .scrollable(sideways, Orientation.Horizontal, enabled = zoom.value.zoomed)
        .nestedScroll(pastEnds)
}

// Fingers may rest on two pages, so the list has to see them before its pages do.
private suspend fun PointerInputScope.detectPinches(
    onPinch: (centroid: Offset, pan: Offset, factor: Float) -> Unit,
) = awaitEachGesture {
    do {
        val event = awaitPointerEvent(PointerEventPass.Initial)
        if (event.changes.count { it.pressed && it.previousPressed } < 2) continue
        onPinch(event.calculateCentroid(), event.calculatePan(), event.calculateZoom())
        event.changes.forEach { it.consume() }
    } while (event.changes.any { it.pressed })
}

@Composable
internal fun rememberStoredPager(initial: Int, spreads: List<IntRange>): PageState =
    remember(spreads) {
        SnappedPages(PagerState(spreads.indexOfPage(initial)) { spreads.size }, spreads)
    }

@Composable
internal fun rememberScrolledPages(
    initial: Int,
    count: Int,
    offset: Int = 0,
    strip: Boolean = false,
): ScrolledPages {
    val pageCount by rememberUpdatedState(count)
    val pages = remember {
        ScrolledPages(LazyListState(initial, offset), strip) { pageCount }
    }
    LaunchedEffect(pages) {
        snapshotFlow { pages.currentPage to pages.list.isScrollInProgress }
            .collect { (page, moving) -> if (!moving) pages.settledPage = page }
    }
    return pages
}

@Composable
internal fun FollowSpoken(pager: PageState, spoken: Int?) = LaunchedEffect(spoken) {
    if (spoken != null && spoken !in pager.shown) pager.animateScrollToPage(spoken)
}

@Stable
internal sealed interface PageState {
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

internal class ScrolledPages(
    val list: LazyListState,
    val strip: Boolean,
    private val count: () -> Int,
) : PageState {
    override val currentPage by derivedStateOf {
        existing(if (strip && atEnd) count() - 1 else list.firstVisibleItemIndex)
    }
    override var settledPage by mutableIntStateOf(list.firstVisibleItemIndex)
    override val pageCount get() = count()
    override val scrollable get() = list

    private val atEnd
        get() = list.layoutInfo.totalItemsCount > 0 && !list.canScrollForward

    private fun existing(page: Int) = page.coerceIn(0, maxOf(0, count() - 1))

    override suspend fun scrollToPage(page: Int) = list.scrollToItem(existing(page))

    override suspend fun animateScrollToPage(page: Int) =
        list.animateScrollToItem(existing(page))

    fun topOf(page: Int) =
        list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == page }?.offset

    suspend fun turn(step: Float, reduced: Boolean) {
        val layout = list.layoutInfo
        val hidden =
            if (strip) layout.afterContentPadding else 2 * layout.beforeContentPadding
        val distance = step * (layout.viewportSize.height - hidden)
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
internal fun Pages(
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
        if (pager is ScrolledPages) {
            return@launch pager.turn(direction / zoom.value.scale, reduced)
        }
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

    val strip = (pager as? ScrolledPages)?.takeIf { it.strip }
    LaunchedEffect(pager.currentPage.takeIf { strip == null }, translated) {
        zoom.value = Zoom()
    }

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

    LaunchedEffect(viewModel.followed) {
        viewModel.followed?.let { jumpTo(pageOf(it)) }
        viewModel.followed = null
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
                val top = strip?.topOf(pages.first) ?: 0
                val area = strip?.list?.layoutInfo?.viewportSize ?: size
                val point = if (strip == null) at else at + Offset(0f, top.toFloat())
                zoom.value = zoom.value.toggled(point, area.toSize())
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
                userScrollEnabled = strip != null || !zoom.value.zoomed,
                if (strip == null) Modifier else Modifier.stripZoom(zoom),
            ) { pages ->
                Box(
                    Modifier.fillMaxSize()
                        .onSizeChanged { pageSizes[pages.first] = it.toSize() }
                        .pageActions()
                        .transformable(
                            transform,
                            canPan = { zoom.value.zoomed },
                            enabled = !translated && strip == null,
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

internal class ScrollPage(
    val padding: PaddingValues = PaddingValues(),
    val spaceAbove: (Int) -> Dp = { 0.dp },
)

internal val SECTION_SPACE = 48.dp
internal val SCROLL_END = 24.dp

@Composable
private fun ReaderPager(
    pager: PageState,
    scroll: Boolean,
    scrollPage: ScrollPage,
    userScrollEnabled: Boolean,
    listModifier: Modifier,
    page: @Composable (IntRange) -> Unit,
) = when (pager) {
    is ScrolledPages -> LazyColumn(
        listModifier.fillMaxSize(),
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
