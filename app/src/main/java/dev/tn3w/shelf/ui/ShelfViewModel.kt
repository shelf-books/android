// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.saveable.Saver
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import bid.shlf.bookinfo.BookInfoException
import dev.tn3w.shelf.ShelfApp
import dev.tn3w.shelf.data.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.*
import kotlinx.serialization.serializer

class BookPages(
    scope: CoroutineScope,
    load: (ReceiveChannel<Unit>, MutableStateFlow<Boolean>) -> Flow<List<Book>?>,
) {
    private val wanted = Channel<Unit>(Channel.CONFLATED)
    private val _isCutOff = MutableStateFlow(false)
    val isCutOff = _isCutOff.asStateFlow()
    val books = load(wanted, _isCutOff).flowOn(Dispatchers.IO)
        .stateIn(scope, SharingStarted.Lazily, null)

    fun more() {
        wanted.trySend(Unit)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
open class ShelfViewModel(protected val app: ShelfApp) : ViewModel() {
    val library = app.library
    val books = app.books
    val sources = app.sources
    val catalogs = app.catalogs
    val downloads = app.downloads
    val recognizer
        get() = app.recognizer
    val saved by lazy { library.saved.asState() }
    val readable by lazy {
        combine(library.progress, library.audiobooks, ::readableWorks).asState()
    }

    fun bookLanguage(settings: Settings) = app.bookLanguage(settings)

    fun updateSettings(change: (Settings) -> Settings) {
        detached { library.updateSettings(change) }
    }

    fun place(book: Book, shelf: Shelf?) {
        detached { library.place(book, shelf) }
    }

    suspend fun isbnsOf(book: Book, catalogue: Boolean): List<String> {
        val own = library.saved.first().firstOrNull {
            it.work == book.work
        }?.isbn.orEmpty()
        if (!catalogue) return isbnsFor(book, own, emptyList())
        val editions = withContext(Dispatchers.IO) {
            runSuspendCatching { books.value?.isbnsOf(book.work) }.getOrNull()
        }
        return isbnsFor(book, own, editions.orEmpty())
    }

    protected fun detached(block: suspend CoroutineScope.() -> Unit) =
        app.scope.launch(block = block)

    protected suspend fun <T> transfer(
        onProgress: (Float) -> Unit = {},
        work: suspend (onProgress: (Float) -> Unit) -> T,
    ): T = coroutineScope {
        val progress = MutableStateFlow(0f)
        val result = app.transfer { work { progress.value = it } }
        val watcher = launch { progress.collect(onProgress) }
        result.await().also { watcher.cancel() }
    }

    protected fun <T> Flow<T>.asState(): StateFlow<T?> = flowOn(Dispatchers.IO)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    private val attempts = MutableStateFlow(0)
    private val _unreachable = MutableStateFlow(false)
    val unreachable = _unreachable.asStateFlow()

    fun retry() {
        _unreachable.value = false
        attempts.update { it + 1 }
    }

    protected suspend fun <T> attempt(ask: suspend () -> T): T? = try {
        ask()
    } catch (_: BookInfoException) {
        _unreachable.value = true
        null
    }

    protected fun <Input> booksWith(input: Flow<Input>) =
        combine(books.filterNotNull(), input, attempts) { books, value, _ ->
            books to value
        }

    protected fun <T> bookState(ask: suspend Books.() -> T) =
        bookState(flowOf(Unit)) { ask() }

    protected fun <Input, T> bookState(
        input: Flow<Input>,
        ask: suspend Books.(Input) -> T,
    ) = booksWith(input)
        .transformLatest { (books, value) -> attempt { emit(books.ask(value)) } }
        .asState()

    protected fun <Page : Any, Details : Any> moreDetails(
        page: Flow<Page?>,
        known: (Page) -> Details?,
        ask: suspend (Page) -> Details?,
    ) = combine(page.filterNotNull(), library.settings) { page, settings ->
        page to (settings.bookDetails && !settings.isOffline(app))
    }.distinctUntilChanged().transformLatest { (page, mayAsk) ->
        val details = known(page)
        if (details != null || !mayAsk) return@transformLatest emit(details)
        runSuspendCatching { emit(ask(page)) }
    }.asState()

    protected fun <Input> bookPages(
        input: Flow<Input>,
        firstPage: Int = 0,
        ask: suspend Books.(Input, Int) -> List<Book>,
    ) = BookPages(viewModelScope) { wanted, isCutOff ->
        booksWith(input).transformLatest { (books, value) ->
            var found = emptyList<Book>()
            var page = firstPage
            while (true) {
                if (page > 0) wanted.receive()
                isCutOff.value = false
                val next = attempt { books.ask(value, page) }
                isCutOff.value = next == null && page > 0
                if (next == null && page == 0) return@transformLatest emit(null)
                if (next == null) continue
                found = (found + next).distinctBy { it.work }
                if (page == 0) wanted.tryReceive()
                emit(found)
                if (next.size < PAGE_BOOKS) return@transformLatest
                page++
            }
        }
    }
}

@Composable
fun shelfApp() = LocalContext.current.applicationContext as ShelfApp

@Composable
inline fun <reified T : ViewModel> shelfViewModel(
    key: String? = null,
    crossinline create: (ShelfApp) -> T,
): T = viewModel(key = key) { create(this[APPLICATION_KEY] as ShelfApp) }

@Composable
fun shelfViewModel() = shelfViewModel(create = ::ShelfViewModel)

inline fun <reified T> jsonSaver() = Saver<T, String>(
    save = { json.encodeToString(serializer<T>(), it) },
    restore = { json.decodeFromString(serializer<T>(), it) },
)
