// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BorderColor
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tn3w.shelf.Navigator
import dev.tn3w.shelf.R
import dev.tn3w.shelf.ShelfApp
import dev.tn3w.shelf.data.*
import kotlinx.coroutines.flow.combine

private val RowPadding = PaddingValues(horizontal = ScreenPadding, vertical = 12.dp)

private class NotesViewModel(app: ShelfApp) : ShelfViewModel(app) {
    val notes = combine(library.saved, library.highlights, ::bookNotes).asState()
    var removed by mutableStateOf<Pair<Int, Highlight>?>(null)

    fun save(work: Int, highlight: Highlight) =
        detached { library.changeHighlights(work) { it.edited(highlight) } }

    fun remove(work: Int, highlight: Highlight) {
        removed = work to highlight
        detached {
            library.changeHighlights(work) { it.edited(highlight, removed = true) }
        }
    }

    fun restore() {
        val (work, highlight) = removed ?: return
        removed = null
        detached { library.changeHighlights(work) { it + highlight } }
    }
}

@Composable
fun NotesScreen(navigator: Navigator) {
    val viewModel = shelfViewModel(create = ::NotesViewModel)
    val notes by viewModel.notes.collectAsStateWithLifecycle()
    var query by rememberSaveable { mutableStateOf("") }
    var open by rememberSaveable { mutableStateOf<Pair<Int, Long>?>(null) }
    val all = notes ?: return
    val shown = remember(all, query) { all.matching(query) }

    Box(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.imePadding(), contentPadding = screenInsets()) {
            item { BackBar(navigator::back) }
            item { LargeTitle(stringResource(R.string.notes)) }
            if (all.isNotEmpty()) {
                item {
                    SearchField(query, { query = it }, stringResource(R.string.search))
                }
            }
            if (shown.isEmpty()) item { NoNotes(searching = all.isNotEmpty()) }
            shown.forEach { book ->
                item {
                    BookHeader(book) { navigator.bookPage(book.work, "notes") }
                }
                items(book.highlights) { highlight ->
                    HighlightRow(highlight, RowPadding) {
                        open = book.work to highlight.created
                    }
                }
            }
        }
        val above = Modifier.align(Alignment.BottomCenter)
            .navigationBarsPadding()
            .padding(bottom = LocalDock.current)
        UndoRemove(viewModel, above)
    }
    val (work, created) = open ?: return
    val book = all.firstOrNull { it.work == work } ?: return
    val highlight = book.highlights.firstOrNull { it.created == created } ?: return
    val context = LocalContext.current
    HighlightSheet(
        highlight,
        writing = false,
        onSave = { viewModel.save(work, it) },
        onDelete = {
            open = null
            viewModel.remove(work, highlight)
        },
        onShare = {
            context.shareText(quoteText(it, book.title, book.author), book.title)
        },
        onDismiss = { open = null },
    )
}

@Composable
private fun BookHeader(book: BookNotes, onClick: () -> Unit) =
    Box(Modifier.clickable(onClick = onClick)) {
        SectionHeader(book.title, book.author.ifEmpty { null })
    }

@Composable
private fun NoNotes(searching: Boolean) {
    val text = if (searching) R.string.no_results else R.string.no_highlights
    EmptyState(Icons.Rounded.BorderColor, stringResource(text))
}

@Composable
private fun UndoRemove(viewModel: NotesViewModel, modifier: Modifier) {
    if (viewModel.removed == null) return
    Notice(
        stringResource(R.string.highlight_removed),
        stringResource(R.string.undo),
        modifier,
        onAction = viewModel::restore,
    ) { viewModel.removed = null }
}
