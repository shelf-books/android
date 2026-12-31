// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.ui

import android.Manifest.permission.POST_NOTIFICATIONS
import android.annotation.SuppressLint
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
import android.view.MotionEvent
import android.view.View
import android.view.Window
import android.view.WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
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
import androidx.compose.ui.viewinterop.AndroidView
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

private const val BOOK_HOST = "book.invalid"

@Composable
internal fun PageImage(
    document: TextDocument,
    path: String,
    modifier: Modifier,
    padding: Dp = 0.dp,
) {
    val image by produceState<ByteArray?>(null, path) {
        value = withContext(Dispatchers.IO) { document.image(path) }
    }
    AsyncImage(
        image,
        contentDescription = null,
        contentScale = ContentScale.Fit,
        modifier = modifier.padding(padding),
    )
}

@Composable
internal fun PagedReader(
    state: ReaderState,
    document: PagedDocument,
    progress: Progress,
    settings: Settings,
) {
    val viewModel = state.viewModel
    val count = document.pageCount
    fun shown(page: Int) = page.coerceIn(0, maxOf(0, count - 1))
    fun pageOf(progress: Progress) = shown(document.pageOf(progress))
    val stored = viewModel.stored
    val bookmarks by viewModel.bookmarks.collectAsStateWithLifecycle()
    val marks = remember(bookmarks, count) {
        PageMarks(bookmarks.map { it to shown(it.page) }) { Bookmark(page = it) }
    }
    val narration by viewModel.narration.collectAsStateWithLifecycle()
    val spoken = document.pageOf(narration.section).takeIf {
        narration.playing && narration.work == viewModel.work
    }
    val hasAudio by viewModel.hasAudio.collectAsStateWithLifecycle()
    val docked = viewModel.dockHeight()
    val text by produceState<TextDocument?>(null) { value = viewModel.text.await() }
    val textPages = remember(text) { text?.let { pagesOf(document, it) }.orEmpty() }
    val highlights by viewModel.highlights.collectAsStateWithLifecycle()
    val hits by viewModel.hits.collectAsStateWithLifecycle()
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
        val initial = pageOf(stored.value ?: progress)
        val wide = widePages(document, twoPages, initial)
            ?: return@BoxWithConstraints Loading()
        val spreads = remember(count, twoPages, wide) {
            spreadsOf(count, twoPages, alone = wide + COVER)
        }
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        val comic = (document as? ComicDocument)?.takeIf { state.scroll }
        val sizes by pageSizes(comic, initial)
        if (comic != null && sizes.size < minOf(count, OPENING_PAGES)) {
            return@BoxWithConstraints Loading()
        }
        fun heightOf(page: Int) = sizes[page]?.heightAt(width) ?: height
        val pager = if (comic == null) {
            rememberStoredPager(initial, spreads)
        } else {
            val part = (stored.value ?: progress).onPage().offset
            val offset = offsetOf(part, heightOf(initial))
            rememberScrolledPages(initial, count, offset, strip = true)
        }
        FollowSpoken(pager, spoken)
        fun progressAt(page: Int): Progress {
            val place = progress.copy(
                page = page,
                pages = count,
                rightToLeft = rightToLeft,
                read = ((pager.pagesWith(page).last + 1f) / count).takeIf { count > 0 },
            ).onPage(document.sectionOf(page))
            if (pager !is ScrolledPages) return place
            val list = pager.list
            if (page != list.firstVisibleItemIndex) return place.copy(offset = 0)
            val part = partOf(list.firstVisibleItemScrollOffset, heightOf(page))
            return place.copy(offset = part)
        }
        if (pager is ScrolledPages) {
            LaunchedEffect(pager) {
                val list = pager.list
                snapshotFlow {
                    list.isScrollInProgress to list.firstVisibleItemScrollOffset
                }.drop(1).collect { (moving) ->
                    if (moving) return@collect
                    viewModel.save(progressAt(pager.currentPage), pagesRead = 0)
                }
            }
        }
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
            pageOf = ::pageOf,
            notes = text?.let {
                { onSelect -> NotesTab(state, textPages, export, onSelect) }
            },
            people = text?.let {
                { shown, onSelect -> PeopleTab(state, textPages, shown, onSelect) }
            },
            search = text?.let {
                { onSelect ->
                    val pageAt = { match: Match -> document.pageOf(match.section) }
                    SearchPanel(viewModel, hits, emptyList(), pageAt, onSelect)
                }
            },
            onTap = { first, offset ->
                val spread = pager.pagesWith(first)
                val point = zoom.value.content(offset)
                val slot = width / spread.count()
                val (index, place) = placeIn(spread, point, slot, rightToLeft)
                annotator.tap(index, place, highlights, onNote = {}) {
                    viewModel.editing = Editing(it.created)
                }
            },
            onListen = {
                viewModel.listen(state.title) {
                    sourceOf(text ?: document, progressAt(pager.currentPage))
                }
            }.takeIf { document !is ComicDocument || hasAudio },
            onTextView = { viewModel.showText(progressAt(pager.currentPage)) }
                .takeIf { (document as? PdfDocument)?.hasTexts ?: hasText(document) },
            textOf = text?.let { { shown -> pageText(textPages, shown) } },
            zoom = zoom,
            rightToLeft = rightToLeft,
            onDirection = {
                rightToLeft = !rightToLeft
                viewModel.save(progressAt(pager.currentPage), pagesRead = 0)
            },
            spoken = spoken,
            scrollPage = ScrollPage(PaddingValues(bottom = docked)),
        ) {
            if (comic != null && pager is ScrolledPages) {
                val size = IntSize(width, heightOf(it.first))
                val sliced = sizes[it.first]?.needsSlices == true
                return@Pages StripPage(comic, it.first, size, sliced, pager.list)
            }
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

private fun hasText(document: PagedDocument) = document is FixedDocument &&
    document.text.sections.any { blocks -> blocks.any { it.text.isNotEmpty() } }

/** Pages without a text of their own come after all places of the section before. */
private fun pagesOf(document: PagedDocument, text: TextDocument) =
    List(document.pageCount) { page ->
        val section = document.sectionOf(page)
        if (document.pageOf(section) != page) return@List TextPage(section, Int.MAX_VALUE)
        sectionPage(section, text.sections.getOrElse(section) { emptyList() })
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
private const val OPENING_PAGES = 5
private const val PAGE_PARTS = 10_000f

internal fun partOf(offset: Int, height: Int) =
    (offset * PAGE_PARTS / height).roundToInt()

internal fun offsetOf(part: Int, height: Int) =
    (part * height / PAGE_PARTS).roundToInt().coerceIn(0, height)

@Composable
internal fun opensAsStrip(document: PagedDocument): Boolean? {
    if (document !is ComicDocument) return false
    val strip by produceState<Boolean?>(null, document) {
        value = withContext(Dispatchers.IO) { document.isStrip() }
    }
    return strip
}

@Composable
private fun pageSizes(comic: ComicDocument?, opened: Int) =
    produceState(emptyMap<Int, ImageSize?>(), comic) {
        if (comic == null) return@produceState
        withContext(Dispatchers.IO) {
            List(comic.pageCount) { it }.sortedBy { abs(it - opened) }.forEach {
                ensureActive()
                value += it to comic.sizeOf(it)
            }
        }
    }

internal fun nearSlices(hidden: Int, screen: Int, height: Int, count: Int): IntRange {
    fun sliceAt(y: Int) = (y.toLong() * count / height).toInt().coerceIn(0, count - 1)
    return sliceAt(hidden - screen / 2)..sliceAt(hidden + screen + screen / 2)
}

private fun LazyListState.slicesOf(page: Int, height: Int, count: Int): IntRange {
    val screen = layoutInfo.viewportSize.height
    val shown = layoutInfo.visibleItemsInfo.firstOrNull { it.index == page }
    val hidden = when {
        shown != null -> -shown.offset
        page > firstVisibleItemIndex -> -screen
        else -> height
    }
    return nearSlices(hidden, screen, height, count)
}

@Composable
private fun StripPage(
    comic: ComicDocument,
    index: Int,
    size: IntSize,
    sliced: Boolean,
    list: LazyListState,
) {
    val height = with(LocalDensity.current) { size.height.toDp() }
    val modifier = Modifier.fillMaxWidth().height(height)
    val page by produceState<Result<PageSlices>?>(null, comic, index, sliced) {
        if (!sliced) return@produceState
        value = withContext(Dispatchers.IO) { runSuspendCatching { comic.slices(index) } }
    }
    if (!sliced || page?.isFailure == true) {
        return DocumentPage(comic, index, size, spine = 0f, modifier)
    }
    val slices = page?.getOrNull() ?: return Spacer(modifier)
    SlicedPage(comic, index, slices, size, list, modifier)
}

@Composable
private fun SlicedPage(
    comic: ComicDocument,
    index: Int,
    page: PageSlices,
    size: IntSize,
    list: LazyListState,
    modifier: Modifier,
) {
    val images = remember(page) { mutableStateMapOf<Int, ImageBitmap>() }
    val near by remember(page, size, list) {
        derivedStateOf { list.slicesOf(index, size.height, page.count) }
    }
    LaunchedEffect(page, near) {
        images.keys.retainAll(near.toSet())
        (near - images.keys).forEach { slice ->
            val image = withContext(Dispatchers.IO) {
                runSuspendCatching { page.slice(slice, size.width) }.getOrNull()
            }
            image?.let { images[slice] = it.asImageBitmap() }
        }
    }
    val description = stringResource(R.string.page_of, index + 1, comic.pageCount)
    Spacer(
        modifier.semantics { contentDescription = description }.drawBehind {
            images.forEach { (slice, image) ->
                val top = size.height * slice / page.count
                val bottom = size.height * (slice + 1) / page.count
                drawImage(
                    image,
                    dstOffset = IntOffset(0, top),
                    dstSize = IntSize(size.width, bottom - top),
                )
            }
        },
    )
}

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
    if (document is FixedDocument) {
        return FixedPage(document, index, size, spine, modifier)
    }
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

/** Shows a page of a book like a browser, but without its scripts and the internet. */
@Composable
private fun FixedPage(
    document: FixedDocument,
    index: Int,
    slot: IntSize,
    spine: Float,
    modifier: Modifier,
) {
    val size by produceState<ImageSize?>(null, index) {
        value = withContext(Dispatchers.IO) { document.sizeOf(index) }
    }
    val (width, height) = size ?: return Box(modifier.fillMaxHeight())
    val frame = fittedPage(width.toFloat(), height.toFloat(), slot, spine)
    val shown = with(LocalDensity.current) { frame.size.toDpSize() }
    Box(modifier.fillMaxHeight()) {
        AndroidView(
            factory = {
                val view = BookPageView(it)
                prepare(view, document)
                view
            },
            Modifier.absoluteOffset { frame.topLeft.round() }.size(shown).clipToBounds(),
            onRelease = { it.destroy() },
        ) { it.show(document.pathOf(index)) }
    }
}

private fun prepare(view: WebView, document: FixedDocument) {
    view.settings.useWideViewPort = true
    view.settings.loadWithOverviewMode = true
    view.settings.allowFileAccess = false
    view.settings.allowContentAccess = false
    view.isVerticalScrollBarEnabled = false
    view.isHorizontalScrollBarEnabled = false
    // Android crashes when a fade or stretch draws a hardware web view off the screen.
    view.setLayerType(View.LAYER_TYPE_SOFTWARE, null)
    view.webViewClient = BookPageClient(document)
}

private class BookPageClient(private val document: FixedDocument) : WebViewClient() {
    override fun shouldInterceptRequest(
        view: WebView,
        request: WebResourceRequest,
    ): WebResourceResponse {
        val path = request.url.path.orEmpty().removePrefix("/")
        val file = when {
            request.url.host != BOOK_HOST -> null
            request.isForMainFrame -> document.pageFileOf(path)
            else -> document.fileOf(path)
        }
        val charset = if (file?.type == "text/html") "UTF-8" else null
        return WebResourceResponse(file?.type, charset, file?.bytes?.inputStream())
    }

    // Without this, a page that crashes the web view would close the app.
    override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail) =
        true
}

private class BookPageView(context: Context) : WebView(context) {
    fun show(path: String) {
        val address = Uri.Builder().scheme("https").authority(BOOK_HOST).path(path)
        if (url != "$address") loadUrl("$address")
    }

    // The reader turns and zooms the pages.
    @SuppressLint("ClickableViewAccessibility")
    override fun dispatchTouchEvent(event: MotionEvent) = false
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

private const val DETAIL = 2
private const val SHARPEN_DELAY = 150L
