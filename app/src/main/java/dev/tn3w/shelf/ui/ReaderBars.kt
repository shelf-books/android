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
import androidx.compose.foundation.selection.selectable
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
import androidx.compose.ui.semantics.Role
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

internal const val SEARCH_DELAY = 250L

@Composable
internal fun SlidingBar(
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

@Composable
internal fun BoxScope.BookmarkRibbon(color: Color) {
    Icon(
        Icons.Rounded.Bookmark,
        stringResource(R.string.bookmarks),
        Modifier.align(Alignment.TopEnd).padding(end = 14.dp).size(26.dp),
        color,
    )
}

@Composable
internal fun ReaderTopBar(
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
internal fun ReaderBottomBar(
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
                onTranslate?.let { TranslateAction(translated, it) }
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
private fun TranslateAction(translated: Boolean, onClick: () -> Unit) {
    val label = if (translated) R.string.covers_original else R.string.translate_page
    val tint = if (translated) Look.colors.accent else Look.colors.ink
    IconAction(Icons.Rounded.Translate, stringResource(label), tint, onClick = onClick)
}

@Composable
internal fun TextSheet(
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
                "${(scale * 100).roundToInt()} %",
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

internal enum class SheetTab(@StringRes val label: Int) {
    Contents(R.string.contents),
    Saved(R.string.saved),
    People(R.string.characters),
}

private enum class SavedKind(@StringRes val label: Int) {
    Bookmarks(R.string.bookmarks),
    Notes(R.string.notes),
}

@Composable
internal fun ContentsSheet(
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
            return@Sheet ChapterList(listed, current, ::pageNumber, onSelect)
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
internal fun ChapterList(
    chapters: List<Pair<String, Int>>,
    current: Pair<String, Int>?,
    place: (Int) -> String,
    onSelect: (Int) -> Unit,
) {
    val start = chapters.indexOf(current).coerceAtLeast(0)
    LazyColumn(state = rememberLazyListState(start)) {
        items(chapters) { chapter ->
            val here = chapter == current
            Row(
                Modifier.fillMaxWidth()
                    .selectable(here, role = Role.Button) { onSelect(chapter.second) }
                    .padding(horizontal = ScreenPadding, vertical = 14.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    chapter.first,
                    Modifier.weight(1f).alignByBaseline(),
                    if (here) Look.colors.accent else Look.colors.ink,
                    style = if (here) Look.type.subhead else Look.type.body,
                )
                val end = Modifier.alignByBaseline()
                Hint(place(chapter.second), end, Look.colors.faint)
            }
        }
    }
}

private fun pageNumber(index: Int) = "${index + 1}"

@Composable
fun PageNumber(index: Int) = Hint(pageNumber(index), color = Look.colors.faint)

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
                    overflow = ellipsis,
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
internal fun SearchPanel(
    viewModel: ReaderViewModel,
    hits: Hits,
    chapters: List<Pair<String, Int>>,
    pageOf: (Match) -> Int,
    onSelect: (Int) -> Unit,
) {
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val needle = viewModel.query.trim()
    val canScan by produceState(false) { value = viewModel.canScanPages() }
    val onScan = rememberScan(R.string.find_page) {
        keyboard?.hide()
        viewModel.scanPage()
    }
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
                    onScan = onScan.takeIf { canScan },
                    scanLabel = R.string.find_page,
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
