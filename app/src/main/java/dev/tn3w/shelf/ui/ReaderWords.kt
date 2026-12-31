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

private const val UNTRANSLATED_ALPHA = 0.35f

@Composable
internal fun rememberTranslationRoute(state: ReaderState): List<Model> {
    val stated = state.book?.language.orEmpty()
    val source by produceState(stated, stated) {
        if (stated.isEmpty()) value = state.viewModel.detectedLanguage().orEmpty()
    }
    val target = translationTarget(LocalConfiguration.current.locales[0])
    val models = usableModels()
    return remember(models, source, target) { translationRoute(models, source, target) }
}

@Composable
internal fun TranslationSheet(state: ReaderState) {
    val viewModel = state.viewModel
    val text = viewModel.translating ?: return
    val route = rememberTranslationRoute(state).ifEmpty { return }
    val missing = missingModels(route)
    Sheet({ viewModel.translating = null }, routeName(route), padded = false) {
        if (missing.isNotEmpty()) return@Sheet TranslatorDownloads(missing)
        Translation(viewModel, text, route)
    }
}

internal fun routeName(route: List<Model>) =
    translatorName(route.first().copy(target = route.last().target))

@Composable
internal fun missingModels(route: List<Model>): List<Model> {
    val installed by settingsViewModel().models.installed.collectAsStateWithLifecycle()
    return route.filter { stateOf(it, installed) == PackState.Available }
}

@Composable
internal fun TranslatorDownloads(missing: List<Model>) {
    val settings = loadedSettings() ?: return
    val side = Modifier.padding(horizontal = ScreenPadding)
    Hint(stringResource(R.string.translation_hint), side)
    val offline = settings.isOffline(LocalContext.current)
    missing.forEach { ModelRow(translatorName(it), listOf(it), offline) }
    Credits(missing)
}

@Composable
internal fun TranslatedPage(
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
    val gap = paragraphGap(style, settings)
    val paragraphs = remember(translated) {
        val indented = ParagraphStyle(textIndent = TextIndent(PARAGRAPH_INDENT))
        buildAnnotatedString {
            translated.split("\n\n").forEach { withStyle(indented) { append(it) } }
        }
    }
    val margin = settings.margin.dp
    val docked = viewModel.dockHeight()
    val scroll = rememberScrollState()
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val side = sideMargin(maxWidth, margin)
        val framed =
            Modifier.fillMaxHeight()
                .verticalScroll(scroll, enabled = scroll.maxValue > 0)
                .padding(top = maxOf(margin, READER_BAR), bottom = maxOf(margin, docked))
        val frame = if (flowing) Modifier else framed
        val measurer = rememberTextMeasurer(cacheSize = 0)
        val colors = Look.colors
        val density = LocalDensity.current
        val width = constraints.maxWidth
        val page = remember(paragraphs, style, gap, width, density) {
            val (sidePixels, gapPixels) = with(density) {
                side.roundToPx() to
                    gap.roundToPx()
            }
            val size = with(density) { style.fontSize.toPx() }
            PageLayout(
                measurer, style, colors.paper, colors.accent, width - 2 * sidePixels,
                constraints.maxHeight, gapPixels, size, scroll = true,
            ).arrange(paragraphs)
        }
        ParagraphText(paragraphs, page, style, frame.padding(horizontal = side))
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
internal fun DefinitionSheet(state: ReaderState) {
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
