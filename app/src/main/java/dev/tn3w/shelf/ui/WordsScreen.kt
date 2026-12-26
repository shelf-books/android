// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.intl.LocaleList
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tn3w.shelf.Navigator
import dev.tn3w.shelf.R
import dev.tn3w.shelf.ShelfApp
import dev.tn3w.shelf.data.*
import java.time.LocalDate

private fun today() = LocalDate.now().toEpochDay()

private class WordsViewModel(app: ShelfApp) : ShelfViewModel(app) {
    val words = library.words.asState()
    var removed by mutableStateOf<SavedWord?>(null)

    fun save(word: SavedWord) = detached { library.saveWord(word) }

    fun remove(word: SavedWord) {
        removed = word
        detached { library.removeWord(word) }
    }

    fun restore() {
        removed?.let(::save)
        removed = null
    }
}

@Composable
fun WordsScreen(navigator: Navigator) {
    val viewModel = shelfViewModel(create = ::WordsViewModel)
    val words by viewModel.words.collectAsStateWithLifecycle()
    val saved by viewModel.saved.collectAsStateWithLifecycle()
    var query by rememberSaveable { mutableStateOf("") }
    var openKey by rememberSaveable { mutableStateOf<String?>(null) }
    val all = words ?: return
    val shown = all.matching(query)
    val due = all.due(today()).size

    Box(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.imePadding(), contentPadding = screenInsets()) {
            item { BackBar(navigator::back) }
            item { LargeTitle(stringResource(R.string.words)) }
            if (due > 0) item { ReviewPill(due, navigator::reviewWords) }
            if (all.isNotEmpty()) {
                item {
                    SearchField(query, { query = it }, stringResource(R.string.search))
                }
            }
            if (shown.isEmpty()) item { NoWords(searching = all.isNotEmpty()) }
            items(shown, key = {
                it.key
            }) { word -> WordRow(word) { openKey = word.key } }
        }
        val above = Modifier.align(Alignment.BottomCenter)
            .navigationBarsPadding()
            .padding(bottom = LocalDock.current)
        UndoRemove(viewModel, above)
    }
    val open = all.firstOrNull { it.key == openKey } ?: return
    WordSheet(
        open,
        onBook = { navigator.bookPage(open.work, "words") }
            .takeIf { saved.orEmpty().any { it.work == open.work } },
        onRemove = { viewModel.remove(open) },
        onDismiss = { openKey = null },
    )
}

@Composable
private fun ReviewPill(due: Int, onClick: () -> Unit) = Pill(
    "${stringResource(R.string.review_words)} · $due",
    Modifier.padding(horizontal = ScreenPadding, vertical = 8.dp),
    icon = Icons.Rounded.Replay,
    onClick = onClick,
)

@Composable
private fun NoWords(searching: Boolean) {
    val text = if (searching) R.string.no_results else R.string.dictionaries_hint
    EmptyState(Icons.Rounded.School, stringResource(text))
}

@Composable
private fun UndoRemove(viewModel: WordsViewModel, modifier: Modifier) {
    if (viewModel.removed == null) return
    Notice(
        stringResource(R.string.word_removed),
        stringResource(R.string.undo),
        modifier,
        onAction = viewModel::restore,
    ) { viewModel.removed = null }
}

@Composable
private fun WordRow(word: SavedWord, onClick: () -> Unit) = Column(
    Modifier.fillMaxWidth()
        .clickable(onClick = onClick)
        .padding(horizontal = ScreenPadding, vertical = 12.dp),
    verticalArrangement = Arrangement.spacedBy(4.dp),
) {
    Text(word.word, style = Look.type.subhead)
    Text(
        word.styledSentence(),
        color = Look.colors.soft,
        style = Look.type.body,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
    )
    Hint(word.title)
}

@Composable
private fun WordSheet(
    word: SavedWord,
    onBook: (() -> Unit)?,
    onRemove: () -> Unit,
    onDismiss: () -> Unit,
) = Sheet(onDismiss, word.word) {
    Text(word.styledSentence(), style = Look.type.heading)
    WordDefinition(word)
    if (onBook == null) {
        Hint(word.title)
    } else {
        Pill(word.title, icon = Icons.Rounded.Book, kind = PillKind.Line) {
            onDismiss()
            onBook()
        }
    }
    Pill(
        stringResource(R.string.remove),
        icon = Icons.Rounded.DeleteOutline,
        kind = PillKind.Bare,
        danger = true,
    ) {
        onDismiss()
        onRemove()
    }
}

@Composable
fun WordReviewScreen(navigator: Navigator) {
    val viewModel = shelfViewModel(create = ::WordsViewModel)
    val words by viewModel.words.collectAsStateWithLifecycle()
    val due = words?.due(today()) ?: return
    Column(Modifier.fillMaxSize().padding(top = statusBarHeight())) {
        val word = due.firstOrNull()
        BackBar(navigator::back, stringResource(R.string.review_words))
        if (word == null) {
            val finished = stringResource(R.string.words_done)
            val done = stringResource(R.string.done)
            EmptyAction(Icons.Rounded.Check, finished, done, navigator::back)
            return@Column
        }
        key(word.key) {
            ReviewCard(word) { viewModel.save(word.reviewed(it, today())) }
        }
    }
}

@Composable
private fun ColumnScope.ReviewCard(word: SavedWord, onAnswer: (Boolean) -> Unit) {
    var revealed by rememberSaveable { mutableStateOf(false) }
    val show = stringResource(R.string.show_definition)
    Column(
        Modifier.weight(1f)
            .fillMaxWidth()
            .padding(horizontal = ScreenPadding, vertical = 12.dp)
            .surface()
            .clickable(!revealed, onClickLabel = show) { revealed = true }
            .verticalScroll(rememberScrollState())
            .padding(22.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        Text(word.styledSentence(), style = Look.type.title)
        Hint(word.title)
        if (!revealed) return@Column
        Rule()
        Box(Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
            WordDefinition(word)
        }
    }
    Row(
        Modifier.padding(horizontal = ScreenPadding).padding(bottom = bottomSpace()),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        val wide = Modifier.weight(1f)
        if (!revealed) {
            Pill(show, wide, kind = PillKind.Line) { revealed = true }
            return@Row
        }
        Pill(stringResource(R.string.again), wide, kind = PillKind.Line) {
            onAnswer(false)
        }
        Pill(stringResource(R.string.knew_it), wide) { onAnswer(true) }
    }
}

@Composable
private fun WordDefinition(word: SavedWord) =
    DefinitionText(word.definition.ifEmpty { stringResource(R.string.no_definition) })

@Composable
fun DefinitionText(text: String) {
    val html = '<' in text
    val styled = if (html) AnnotatedString.fromHtml(text) else AnnotatedString(text)
    Text(styled, style = Look.type.body)
}

@Composable
private fun SavedWord.styledSentence() = buildAnnotatedString {
    val marked = SpanStyle(
        color = Look.colors.accent,
        fontWeight = FontWeight.Bold,
        textDecoration = TextDecoration.Underline,
    )
    withStyle(SpanStyle(localeList = LocaleList(language))) { append(sentence) }
    rangeInSentence()?.let { addStyle(marked, it.first, it.last + 1) }
}
