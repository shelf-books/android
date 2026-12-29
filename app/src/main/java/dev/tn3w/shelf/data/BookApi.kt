// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import bid.shlf.bookinfo.Answer
import bid.shlf.bookinfo.BookInfo
import bid.shlf.bookinfo.BookInfoException
import bid.shlf.bookinfo.Http
import bid.shlf.bookinfo.Work
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.io.File

const val BOOK_API = "https://shlf.bid/api/v1"
private const val FRESH_MILLIS = 60L * 60 * 1000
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

private val APP_HTTP = Http { url, headers ->
    http.send(Request(url, headers = headers - "User-Agent")).use {
        Answer(it.code, it.text(), it.header("Retry-After")?.toLongOrNull())
    }
}

/** Answers stay fresh as long as shlf.bid says in `Cache-Control`. */
private class FreshAnswers(private val directory: File) {
    private val swept by lazy {
        directory.mkdirs()
        directory.listFiles().orEmpty().filterNot(::isFresh).forEach { it.delete() }
    }

    private fun isFresh(file: File) =
        System.currentTimeMillis() - file.lastModified() < FRESH_MILLIS

    private fun fileOf(url: String) = directory.resolve(md5(url))

    fun read(url: String) = runCatching {
        fileOf(url).takeIf(::isFresh)?.readText()
    }.getOrNull()

    fun write(url: String, text: String) = runCatching {
        swept
        replaceFile(fileOf(url)) { it.writeText(text) }
    }
}

class BookApi(cache: File, val known: KnownBooks, private val ask: Http = APP_HTTP) {
    @Volatile
    var address = BOOK_API
    private val fresh = FreshAnswers(cache)
    val info = BookInfo(::answer)

    private suspend fun answer(url: String, headers: Map<String, String>) =
        withContext(Dispatchers.IO) {
            val target = url.replaceFirst(BOOK_API, address)
            fresh.read(target)?.let { return@withContext Answer(200, it) }
            val answer = ask.get(target, headers)
            if (answer.status == 200) fresh.write(target, answer.body)
            answer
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
