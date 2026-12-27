// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import bid.shlf.bookinfo.BookInfoException
import dev.tn3w.shelf.SimilarKind
import dev.tn3w.shelf.SimilarRoute
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

private const val MISSING = """{"error":{"code":"not_found","message":"none"}}"""
private const val TAG_LIST = """{"results":[
    {"slug":"sea-stories","label":"Sea stories","category":"genre","language":"en",
        "work_count":50},
    {"slug":"fantasy","label":"Fantasy","category":"genre","language":"en",
        "work_count":900},
    {"slug":"lighthouses","label":"Lighthouses","category":"theme","language":"en",
        "work_count":7}]}"""

private fun book(id: Int, title: String = "Saltwind $id", author: String = "Mara Voss") =
    """{"id":$id,"language":"en","title":"$title","cover":true,"year":1990,
        "authors":[{"id":70,"name":"$author"}],
        "stats":{"readers":10,"ratings":4,"rating":4.5,"editions":2}}"""

private fun results(books: List<String>) = """{"results":[${books.joinToString(",")}]}"""

class OnlineBooksTest {
    @get:Rule
    val folder = TemporaryFolder()
    private val asked = CopyOnWriteArrayList<HttpUrl>()
    private var answer: (HttpUrl) -> String? = { null }
    private var status = 404

    private val client = OkHttpClient.Builder()
        .addInterceptor { chain ->
            val url = chain.request().url.also(asked::add)
            val body = answer(url)
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(if (body == null) status else 200)
                .message("")
                .body((body ?: MISSING).toResponseBody("application/json".toMediaType()))
                .build()
        }
        .build()
    private val known by lazy { File(folder.root, "known.json") }
    private val api by lazy {
        BookApi(client, folder.newFolder("cache"), KnownBooks(known))
    }

    private fun books(mayRecommend: Boolean = false) =
        OnlineBooks(api, "en", mayRecommend)

    private fun paths() = asked.map { it.encodedPath.removePrefix("/api/v1") }

    private fun answering(vararg answers: Pair<String, String>) {
        val byPath = answers.toMap()
        answer = { byPath[it.encodedPath.removePrefix("/api/v1")] }
    }

    @Test
    fun booksKeepTheirFactsAndCover() = runBlocking {
        answering("/works" to results(listOf(book(5))))
        val found = books().books(listOf(5, -3)).single()
        assertEquals("Mara Voss", found.author)
        assertEquals(1990, found.year)
        assertEquals(4.5, found.popularity!!.rating, 0.0)
        assertEquals("$COVER_PROXY/b/5/en/640.avif", found.coverUrl("L"))
        assertEquals("5", asked.single().queryParameter("ids"))
    }

    @Test
    fun bookWithoutEditionInTheLanguageIsStillFound() = runBlocking {
        answer = { url -> book(5).takeIf { url.queryParameter("language") == null } }
        assertEquals("Saltwind 5", api.work(5, "ko")?.title)
        assertNull(api.work(-5, "ko"))
        assertEquals(2, asked.size)
    }

    @Test
    fun onlyAuthorsOfTheCatalogueAreAskedFor() = runBlocking {
        answering("/authors/70" to """{"id":70,"name":"Mara Voss","work_count":3}""")
        assertEquals("Mara Voss", api.author(70, "en")?.name)
        assertNull(api.author(SYNTHETIC + 1, "en"))
        assertNull(api.author(0, "en"))
        assertEquals(1, asked.size)
    }

    @Test
    fun pagesFollowEachOtherUntilTheDepthLimit() = runBlocking {
        answering("/search" to results(listOf(book(1))))
        val tag = Tag(0, "fantasy", "Fantasy", "genre")
        books().tagged(TagQuery(tag, sort = TagSort.Rated, era = 1900..1999), page = 2)
        val url = asked.single()
        assertEquals("180", url.queryParameter("cursor"))
        assertEquals("rating", url.queryParameter("sort"))
        assertEquals("fantasy", url.queryParameter("tag"))
        assertEquals("1900", url.queryParameter("year_from"))
        assertEquals(emptyList<Book>(), books().tagged(TagQuery(tag), page = 27))
        assertEquals(1, asked.size)
    }

    @Test
    fun allChosenAndExcludedTopicsAreAskedFor() = runBlocking {
        val found = results(listOf(book(1)))
        answering("/tags" to TAG_LIST, "/search" to found)
        val online = books()
        suspend fun tagsAskedFor(request: SearchRequest): String? {
            online.search(request)
            return asked.last().queryParameter("tag")
        }
        val both = Keywords(listOf(0, 1), listOf(2))
        val single = Keywords(listOf(0))
        assertEquals("fantasy", tagsAskedFor(SearchRequest("", keywords = single)))
        assertEquals(
            "fantasy,lighthouses,-sea-stories",
            tagsAskedFor(SearchRequest("", SearchFilter(tag = 0), both)),
        )
        assertEquals(
            "-lighthouses",
            tagsAskedFor(SearchRequest("tides", keywords = Keywords().exclude(1))),
        )
        assertNull(tagsAskedFor(SearchRequest("tides", SearchFilter(era = 1900..1999))))
    }

    @Test
    fun themesNamedInAQueryAreSuggested() = runBlocking {
        answering("/tags" to TAG_LIST, "/search" to results(listOf(book(1))))
        val request = SearchRequest("lighthouses without fantasy")
        val suggested = books().search(request).suggested
        assertEquals(listOf("lighthouses"), suggested.tags.map { it.slug })
        assertEquals(listOf("fantasy"), suggested.excluded.map { it.slug })
    }

    @Test
    fun searchNamesAuthorsAndSeries() = runBlocking {
        val volumes = listOf(book(1), book(2)).mapIndexed { index, volume ->
            volume.dropLast(1) + ""","position":${2 - index}}"""
        }
        answering(
            "/tags" to TAG_LIST,
            "/search" to results(listOf(book(1), book(2))),
            "/series" to
                results(listOf("""{"id":1,"name":"Voss","language":"en","volumes":2}""")),
            "/series/1" to """{"id":1,"name":"Voss","language":"en",
                "works":[${volumes.joinToString(",")}]}""",
        )
        val found = books().search(SearchRequest("voss"))
        assertEquals(listOf(Author(70, "Mara Voss")), found.authors)
        assertEquals(listOf(2, 1), found.series.single().books.map { it.work })
        assertFalse(found.hasMore)
        assertEquals("Fantasy", found.facets.first().label)
    }

    @Test
    fun authorWithMorePagesIsNotComplete() = runBlocking {
        val details = """{"id":70,"name":"Mara Voss","work_count":300,"born":1951}"""
        val first = (1..PAGE_BOOKS).map { book(it) }
        answering("/authors/70" to details, "/authors/70/works" to results(first))
        val page = books().author(Author(70, "Mara Voss"))
        assertEquals(1951, page.born)
        assertFalse(page.isComplete)

        answering("/authors/70" to details, "/authors/70/works" to results(first.take(3)))
        assertTrue(books().author(Author(70, "Mara Voss")).isComplete)
    }

    @Test
    fun libraryBooksAreOnlySentWithConsent() = runBlocking {
        answering(
            "/tags" to TAG_LIST,
            "/search" to results(listOf(book(1), book(8))),
            "/recommend" to results(listOf(book(9))),
            "/works/8" to book(8),
        )
        val library = listOf(Saved(8, Shelf.Read, 0))
        val row = books().rows(library, 1, emptySet()).single()
        assertEquals(RowKind.Popular, row.kind)
        assertEquals(listOf(1), row.books.map { it.work })
        assertEquals(setOf("/tags", "/search"), paths().toSet())

        val several = SimilarRoute(SimilarKind.Books, listOf(8, 1))
        asked.clear()
        assertTrue(books().similar(several).needsConsent)
        assertEquals(emptyList<HttpUrl>(), asked)

        val personal = books(mayRecommend = true).rows(library, 1, emptySet())
        val because = personal.first { it.kind == RowKind.Because }
        assertEquals(listOf(9), because.books.map { it.work })
    }

    @Test
    fun relatedBooksReuseTheOpenedPage() = runBlocking {
        answering(
            "/tags" to TAG_LIST,
            "/works/5" to book(5),
            "/authors/70/works" to results(listOf(book(5), book(6))),
            "/recommend" to results(listOf(book(7))),
        )
        val related = books().related(books().page(5)!!)!!
        assertEquals(listOf(6), related.byAuthor.map { it.work })
        assertEquals(listOf(7), related.similar.map { it.work })
        assertEquals(1, paths().count { it == "/works/5" })
    }

    @Test
    fun ownBooksAreNeverSent() = runBlocking {
        answering(
            "/works" to results(listOf(book(3), book(8))),
            "/recommend" to results(listOf(book(9))),
        )
        val books = books(mayRecommend = true)
        books.similar(SimilarRoute(SimilarKind.Books, listOf(8, -5, 3)))
        assertEquals("3,8", asked.last().queryParameter("ids"))
        asked.clear()
        val own = books.similar(SimilarRoute(SimilarKind.Books, listOf(-5)))
        assertEquals(emptyList<Book>(), own.books)
        assertEquals(emptyList<HttpUrl>(), asked)
    }

    @Test
    fun titlesWithoutLettersMatchNothing() = runBlocking {
        answering("/search" to results(listOf(book(1))))
        assertNull(books().find("?!", "Mara Voss"))
    }

    @Test
    fun titlesMustMatchBeforeAFileIsLinked() = runBlocking {
        val found = listOf(book(1, "Saltwind Harbour"), book(2, "Tides"))
        answering("/search" to results(found))
        assertEquals(2, books().find("Tides: A Novel", "Mara Voss")?.work)
        assertNull(books().find("Tides", "Ilan Brook"))
    }

    @Test
    fun importedRowsAskForAllIsbnsAtOnce() = runBlocking {
        val isbn = "9780439023481"
        answering(
            "/isbn" to """{"results":[{"isbn":"$isbn","book":${book(3)}}]}""",
            "/search" to results(listOf(book(4, "Tides"))),
        )
        val rows = listOf(
            CsvBook("Other title", "", Shelf.Read, 0, 0, isbn),
            CsvBook("Tides", "Mara Voss", Shelf.Read, 0, 0),
        )
        assertEquals(listOf(3, 4), books().match(rows) {}.map { it?.work })
        assertEquals(listOf("/isbn", "/search"), paths())
    }

    @Test
    fun openedBooksAreRememberedForUseWithoutNetwork() = runBlocking {
        val details = book(5).dropLast(1) +
            ""","tags":[{"slug":"fantasy","label":"Fantasy"}],"characters":["Ada Fenn"]}"""
        answering("/works/5" to details, "/tags" to TAG_LIST)
        val page = books().page(5)!!
        assertEquals(listOf("Fantasy"), page.tags.map { it.label })
        answer = { null }
        val stored = KnownBooks(known)
        assertEquals(listOf("Ada Fenn"), stored.of(5)?.characters)
        val offline =
            OnlineBooks(BookApi(client, folder.newFolder(), stored), "en", false)
        val tags = offline.tagsOf(listOf(5, 6))
        assertEquals(listOf("Fantasy"), tags.getValue(5).map { it.label })
        assertEquals(emptyList<Tag>(), tags.getValue(6))
    }

    @Test
    fun openedVolumesKnowTheOnesBeforeThem() = runBlocking {
        fun volume(id: Int, previous: Int?) = book(id).dropLast(1) +
            ""","series":{"id":9,"name":"Saltwind","position":$id,"previous":$previous}}"""
        answering("/works/2" to volume(2, 1), "/works/3" to volume(3, 2))
        api.work(3, "en")
        assertEquals(listOf(2), books().volumesBefore(3))
        api.work(2, "en")
        val requests = asked.size
        assertEquals(listOf(1, 2), books().volumesBefore(3))
        assertEquals(emptyList<Int>(), books().volumesBefore(7))
        assertEquals(requests, asked.size)
    }

    @Test
    fun requestsGoToTheChosenAddress() = runBlocking {
        answer = { book(5) }
        api.address = Settings(bookApiUrl = "https://books.test/own/route").bookApi()
        assertEquals("Saltwind 5", api.work(5, "en")?.title)
        val own = "https://books.test/own/route/works/5?language=en"
        assertEquals(own, "${asked.last()}")

        api.address = Settings().bookApi()
        api.work(6, "en")
        assertEquals("https://shlf.bid/api/v1/works/6?language=en", "${asked.last()}")
    }

    @Test
    fun unansweredLookupsAreKeptUntilTheyAreAnswered() {
        val wanted = WantedBook("Saltwind", "Mara Voss")
        KnownBooks(known).remember(wanted, isAnswered = false)
        val stored = KnownBooks(known)
        assertEquals(setOf(wanted), stored.unanswered)

        stored.remember(wanted, isAnswered = true)
        assertEquals(emptySet<WantedBook>(), KnownBooks(known).unanswered)
    }

    @Test
    fun failuresAreReportedInsteadOfLookingEmpty() {
        status = 500
        assertThrows(BookInfoException::class.java) {
            runBlocking { books().top(starters = false) }
        }
    }

    private fun line(text: String, height: Float = 10f) =
        TextLine(text, 0.9f, height, listOf(Dot(1f, 2f)))

    @Test
    fun coversAreAskedForOnceAndMustNameTitleAndAuthor() {
        answering("/search" to results(listOf(book(1, "Tides"), book(2, "Salt Harbour"))))
        var time = 10_000L
        val cover = listOf(line("SALT HARBOUR", 30f), line("Mara Voss"), line("A Novel"))
        val scanner = OnlineScanner(books(), now = { time }) { cover }
        val frame = Gray(64, 64, FloatArray(64 * 64))

        assertNull(scanner.next(frame).found)
        assertEquals(emptyList<HttpUrl>(), asked)
        val step = scanner.next(frame)
        assertEquals(2, step.found)
        assertEquals(2, step.dots.size)
        assertEquals("Salt Harbour", scanner.book(2)?.title)
        assertEquals("salt harbour mara voss", asked.single().queryParameter("q"))

        time += 5_000
        assertNull(scanner.next(frame).found)
        assertEquals(1, asked.size)
        assertEquals(2, scanner.next(frame, tapped = true).found)
    }

    @Test
    fun onlyBooksPrintedOnTheCoverMatch() {
        val harbour = Book(1, "Salt Harbour", authors = listOf(Author(7, "Mara Voss")))
        assertTrue(harbour.isOn(listOf("salt", "harbour", "mara", "voss")))
        assertFalse(harbour.isOn(listOf("salt", "harbour")))
        assertFalse(harbour.isOn(listOf("harbour", "voss")))
    }

    @Test
    fun consentStaysOnTheDeviceThatGaveIt() {
        val agreed = Settings(
            bookDetails = true, onlineCatalogue = true, onlineRecommendations = true,
        )
        val backup = backupOf(LibraryState(settings = agreed), ReadingState())
        val fresh = LibraryState().merge(backup).settings
        assertFalse(fresh.bookDetails)
        assertFalse(fresh.onlineCatalogue)
        assertFalse(fresh.onlineRecommendations)
        val kept = LibraryState(settings = agreed)
            .merge(backupOf(LibraryState(), ReadingState()))
        assertTrue(kept.settings.onlineCatalogue)
    }
}
