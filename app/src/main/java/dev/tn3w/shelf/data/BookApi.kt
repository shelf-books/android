// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import bid.shlf.bookinfo.BookInfo
import bid.shlf.bookinfo.BookInfoException
import bid.shlf.bookinfo.Work
import kotlinx.serialization.Serializable
import okhttp3.Cache
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import java.io.File

const val BOOK_API = "https://shlf.bid/api/v1"
private const val CACHE_BYTES = 20L * 1024 * 1024
private const val KNOWN_BOOKS = 1000

@Serializable
data class KnownBook(
    val language: String,
    val tags: List<String> = emptyList(),
    val characters: List<String> = emptyList(),
    val previous: Int? = null,
)

@Serializable
data class CountedTag(val tag: Tag, val works: Int)

@Serializable
data class WantedBook(val title: String, val author: String)

@Serializable
private data class Known(
    val books: Map<Int, KnownBook> = emptyMap(),
    val tags: Map<String, List<CountedTag>> = emptyMap(),
    val unanswered: Set<WantedBook> = emptySet(),
)

class KnownBooks(private val file: File) {
    @Volatile
    private var known: Known? = null

    private fun load() = known ?: read()

    @Synchronized
    private fun read() = known ?: runCatching {
        json.decodeFromString<Known>(file.readText())
    }.getOrElse { Known() }.also { known = it }

    @Synchronized
    private fun change(update: (Known) -> Known) {
        val before = load()
        val next = update(before)
        if (next == before) return
        known = next
        runCatching { replaceFile(file) { it.writeText(json.encodeToString(next)) } }
    }

    fun of(work: Int) = load().books[work]

    fun remember(work: Work) = change { known ->
        val book = KnownBook(
            work.language,
            work.tags.map { it.slug },
            work.characters,
            work.series?.previous,
        )
        val books = known.books - work.id + (work.id to book)
        val dropped = books.keys.take((books.size - KNOWN_BOOKS).coerceAtLeast(0))
        known.copy(books = books - dropped.toSet())
    }

    fun tags(language: String) = load().tags[language].orEmpty()

    fun remember(language: String, tags: List<CountedTag>) =
        change { it.copy(tags = it.tags + (language to tags)) }

    val unanswered get() = load().unanswered

    fun remember(wanted: WantedBook, isAnswered: Boolean) = change {
        val others = it.unanswered - wanted
        it.copy(unanswered = if (isAnswered) others else others + wanted)
    }
}

fun Settings.bookApi() = bookApiUrl.ifEmpty { BOOK_API }

class BookApi(client: OkHttpClient, cache: File, val known: KnownBooks) {
    @Volatile
    var address = BOOK_API
    private val redirected = client.newBuilder()
        .cache(Cache(cache, CACHE_BYTES))
        .apply { interceptors().add(0, Interceptor(::redirect)) }
        .build()
    val info = BookInfo(redirected)

    private fun redirect(chain: Interceptor.Chain): Response {
        val url = "${chain.request().url}".replaceFirst(BOOK_API, address)
        return chain.proceed(chain.request().newBuilder().url(url).build())
    }

    suspend fun work(id: Int, language: String): Work? {
        if (id <= 0) return null
        return anyLanguage(language) { info.work(id, it) }?.also(known::remember)
    }

    suspend fun author(id: Int, language: String): AuthorFacts? {
        if (id !in 1 until SYNTHETIC) return null
        return anyLanguage(language) { info.author(id, it) }
    }

    suspend fun <T : Any> anyLanguage(language: String, ask: suspend (String?) -> T) =
        found { ask(language) } ?: found { ask(null) }

    suspend fun <T : Any> found(ask: suspend () -> T): T? = try {
        ask()
    } catch (error: BookInfoException) {
        if (error.status != 404) throw error
        null
    }
}
