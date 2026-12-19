package dev.tn3w.shelf.data

import android.os.Build
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.request.ImageRequest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.Locale

const val COVER_PROXY = "https://shlf.bid"
private val BOOK_WIDTHS = intArrayOf(160, 320, 640)
private val AUTHOR_WIDTHS = intArrayOf(96, 192)
private const val VARIANT_ISBNS = 24
private const val MAX_VARIANTS = 48

val avifSupported
    get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

fun isValidProxy(url: String): Boolean {
    if (url.isEmpty()) return true
    val parsed = url.toHttpUrlOrNull() ?: return false
    return url.startsWith("https://") && parsed.query == null
}

fun Settings.coverProxyBase(): String? {
    if (!coverProxy || !avifSupported) return null
    return coverProxyUrl.ifEmpty { COVER_PROXY }.takeIf(::isValidProxy)?.trimEnd('/')
}

fun cleanProxyKey(key: String) = key.filter { it in '!'..'~' }

fun Settings.coverProxyAuthorization() = "Bearer $coverProxyKey"
    .takeIf { coverProxyUrl.isNotEmpty() && coverProxyKey.isNotEmpty() }

fun ImageRequest.Builder.authorized(authorization: String?) = apply {
    if (authorization == null) return@apply
    httpHeaders(NetworkHeaders.Builder().set("Authorization", authorization).build())
}

private fun width(widths: IntArray, pixels: Int) =
    widths.firstOrNull { it >= pixels } ?: widths.last()

fun proxyCoverUrl(base: String, language: String, work: Int, pixels: Int) =
    "$base/b/$work/$language/${width(BOOK_WIDTHS, pixels)}.avif"

fun proxyPhotoUrl(base: String, author: Author, pixels: Int) =
    "$base/a/${author.number}/${width(AUTHOR_WIDTHS, pixels)}.avif".takeIf {
        author.number in 1 until SYNTHETIC
    }

private val MARC_CODES = mapOf("de" to "ger", "fr" to "fre", "cs" to "cze", "nl" to "dut")

@Serializable
private class Editions(val entries: List<Edition> = emptyList())

@Serializable
private class Edition(
    val covers: List<Int> = emptyList(),
    val languages: List<LanguageKey> = emptyList(),
)

@Serializable
private class LanguageKey(val key: String = "")

private fun marcCode(language: String) =
    MARC_CODES[language] ?: Locale.forLanguageTag(language).isO3Language

private val editionJson = Json { ignoreUnknownKeys = true }

fun parseEditionCovers(text: String, language: String = ""): List<Int> {
    val key = "/languages/${marcCode(language)}".takeIf { language.isNotEmpty() }
    return editionJson.decodeFromString<Editions>(text).entries
        .sortedByDescending { edition -> edition.languages.any { it.key == key } }
        .flatMap { it.covers }
        .filter { it > 0 }
        .distinct()
}

suspend fun editionCovers(work: Int, language: String): List<Int> {
    if (work !in 1 until SYNTHETIC) return emptyList()
    val url = "https://openlibrary.org/works/OL${work}W/editions.json?limit=200"
    return runSuspendCatching {
        parseEditionCovers(fetchText(url, "application/json"), language)
    }
        .getOrDefault(emptyList())
}

fun coverVariants(
    book: Book,
    isbns: List<String>,
    editionCovers: List<Int>,
): List<String> {
    val known = listOfNotNull(book.coverUrl("L"), book.libraryCover?.url)
    val editions = editionCovers.map { "$COVERS/b/id/$it-L.jpg" }
    val byIsbn = isbns.take(VARIANT_ISBNS).map {
        "$COVERS/b/isbn/$it-L.jpg?default=false"
    }
    return (known + editions + byIsbn).distinct().take(MAX_VARIANTS)
}
