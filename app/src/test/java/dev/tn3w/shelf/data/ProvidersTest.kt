// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import com.sun.net.httpserver.HttpExchange
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList

private const val TOKEN = "Bearer shelf-test"
private val PRIDE = Query("Pride and Prejudice", "Jane Austen", "en")
private val PRIDE_QUERY = Query("Pride", "", "en")
private val KAFKA = Query("Die Verwandlung", "Franz Kafka", "de")
private const val KEY = "k3y9"
private const val KEY_PATTERN =
    "download\\?md5=[a-fA-F0-9]{32}&(?:amp;)?key=([A-Za-z0-9]+)"
private val BOOKS = listOf(
    Triple("Pride and Prejudice", "Jane Austen", "a".repeat(32)),
    Triple("Pride and Prejudice (Illustrated)", "Jane Austen", "b".repeat(32)),
    Triple("Emma", "Jane Austen", "c".repeat(32)),
)
private val SOURCES = File("src/main/assets/sources")

private fun HttpExchange.parameters() = requestURI.rawQuery.orEmpty().split("&")
    .filter { "=" in it }
    .associate {
        it.substringBefore("=") to URLDecoder.decode(it.substringAfter("="), "UTF-8")
    }

private fun matching(query: String) = BOOKS.filter { (title, author) ->
    tokenize(query).any { it in tokenize("$title $author") }
}

private fun feed(vararg entries: String) =
    """<?xml version="1.0"?><feed xmlns="http://www.w3.org/2005/Atom"
        xmlns:media="http://search.yahoo.com/mrss/">
        <id>https://example.org/search</id>${entries.joinToString("")}</feed>"""

private fun bundled(id: String) =
    parseRecipe(SOURCES.resolve("$id.json").readText()).getOrThrow().copy(id = id)

private fun offer(title: String, author: String = "", link: String = title) =
    Offer(Provider(STARTER_RECIPE), title, author, link)

class ProvidersTest {
    @get:Rule
    val folder = TemporaryFolder()

    @get:Rule
    val server = LocalServer()

    private val fileHeaders = mutableListOf<String?>()
    private val pages = mutableMapOf<String, String>()
    private val requests = CopyOnWriteArrayList<String>()
    private val port
        get() = server.port

    @Before
    fun start() {
        server.on("/") { exchange ->
            requests += URLDecoder.decode(exchange.requestURI.rawQuery.orEmpty(), "UTF-8")
            val page = pages[exchange.requestURI.path]
            exchange.reply(if (page == null) 404 else 200, page.orEmpty())
        }
        server.on("/search") { exchange ->
            val items = matching(exchange.parameters()["q"].orEmpty()).joinToString("") {
                """<li class="book"><a href="/details?md5=${it.third}">
                <span class="title">${it.first}</span></a>
                <span class="author">${it.second}</span></li>"""
            }
            exchange.reply(200, "<html><ul>$items</ul></html>")
        }
        server.on("/details") { exchange ->
            if (exchange.requestHeaders.getFirst("Authorization") != TOKEN) {
                return@on exchange.reply(401)
            }
            val md5 = exchange.parameters()["md5"]
            exchange.reply(200, """<a href="/download?md5=$md5&amp;key=$KEY">Get</a>""")
        }
        server.on("/download") { exchange ->
            val parameters = exchange.parameters()
            if (parameters["key"] != KEY) return@on exchange.reply(403)
            val file = "http://localhost:$port/files/${parameters["md5"]}.epub"
            exchange.reply(307, "", "Location" to file)
        }
        server.on("/files") { exchange ->
            fileHeaders += exchange.requestHeaders.getFirst("Authorization")
            exchange.reply(200, "PK\u0003\u0004 ${exchange.requestURI.path}")
        }
        server.on("/isbn") { exchange ->
            val found = exchange.parameters()["q"] == "9780306406157"
            val item = """<li class="book"><span class="title">Other Edition</span>
                <a href="/details?md5=${"a".repeat(32)}">x</a></li>"""
            exchange.reply(200, if (found) "<ul>$item</ul>" else "<ul></ul>")
        }
        server.on("/slow") { exchange ->
            exchange.reply(200, "a".repeat(40) + "!")
        }
        server.on("/api/search") { exchange ->
            val body = exchange.requestBody.readBytes().decodeToString()
            val request = json.parseToJsonElement(body).jsonObject
            val query = request.getValue("q").jsonPrimitive.content
            val results = matching(query).joinToString(",") {
                """{"name":"${it.first}","authors":["${it.second}"],"id":"${it.third}"}"""
            }
            exchange.reply(200, """{"data":{"results":[$results]}}""")
        }
    }

    private fun local(id: String, origin: String): Provider {
        val text = bundled(id).toText().replace(origin, "http://127.0.0.1:$port")
        return Provider(parseRecipe(text).getOrThrow().copy(id = id))
    }

    private fun Provider.offers(query: Query) = runBlocking { search(query) }

    private fun htmlRecipe() = Recipe(
        name = "Local",
        headers = mapOf("Authorization" to TOKEN),
        search = RecipeStep(
            url = "http://127.0.0.1:$port/search?q={query}",
            items = Pick(css = "li.book"),
            fields = mapOf(
                "title" to Pick(css = ".title"),
                "author" to Pick(css = ".author"),
                "md5" to Pick(css = "a", attr = "href", regex = "md5=([a-fA-F0-9]{32})"),
            ),
        ),
        steps = listOf(
            RecipeStep(
                url = "/details?md5={md5}",
                fields = mapOf("key" to Pick(regex = KEY_PATTERN)),
            ),
        ),
        download = RecipeStep("http://127.0.0.1:$port/download?md5={md5}&key={key}"),
        id = "local",
    )

    @Test
    fun providersAreOffByDefault() {
        val recipes = listOf(bundled("wikisource"), htmlRecipe())
        assertTrue(Settings().enabledProviders(recipes).isEmpty())
        val chosen = Settings(providers = setOf("wikisource", "gone"))
        assertEquals(listOf("wikisource"), chosen.enabledProviders(recipes).map { it.id })
    }

    @Test
    fun ownSourcesAreRecipesAndServersOfTheLanguage() {
        val server = Catalog("Attic", "http://attic.example/opds", id = "attic")
        val audio = server.copy(id = "audio", server = Server.Audiobookshelf)
        val french = server.copy(id = "french", languages = setOf("fr"))
        val catalogs = BUNDLED_CATALOGS + listOf(server, audio, french)
        val recordings = htmlRecipe().copy(format = "mp3", id = "recordings")
        val found = ownSources(listOf(htmlRecipe(), recordings), catalogs, "en")
        assertEquals(listOf("local", "attic"), found.map { it.id })
    }

    @Test
    fun bundledSourcesAreValidRecipes() {
        val files = SOURCES.listFiles().orEmpty()
        assertTrue(files.isNotEmpty())
        files.forEach { file ->
            val recipe = bundled(file.nameWithoutExtension)
            assertEquals(file.name, emptyList<String>(), recipe.problems())
            assertTrue(file.name, recipe.about.containsKey("en"))
        }
    }

    @Test
    fun providersServeTheirLanguages() {
        val english = Provider(htmlRecipe().copy(languages = setOf("en")))
        assertTrue(english.serves("en"))
        assertFalse(english.serves("de"))
        assertTrue(Provider(bundled("wikisource")).serves("de"))
    }

    @Test
    fun wikisourceKeepsWorksOnly() {
        pages["/w/api.php"] = """{"query":{"pages":[
            {"title":"Die Verwandlung (Franz Kafka)","index":3},
            {"title":"Die Verwandlung","index":1,"pageprops":{"disambiguation":""}},
            {"title":"Die Verwandlung (1915)","index":2},
            {"title":"Die Verwandlung/Kapitel 1","index":4},
            {"title":"Pride and Prejudice","index":5,
                "categories":[{"ns":14,"title":"Category:Versions pages"}]}]}}"""
        val source = local("wikisource", "https://{language}.wikisource.org")
        val offers = source.offers(KAFKA)
        assertEquals(
            listOf("Die Verwandlung (1915)", "Die Verwandlung (Franz Kafka)"),
            offers.map { it.title },
        )
        assertEquals(
            "https://ws-export.wmcloud.org/?format=epub-3&lang=de" +
                "&page=Die%20Verwandlung%20%281915%29",
            offers.first().link,
        )
        assertEquals("wikisource.org", Provider(bundled("wikisource")).site)
        pages["/w/api.php"] = """{"batchcomplete":true}"""
        assertTrue(source.offers(PRIDE).isEmpty())
    }

    @Test
    fun internetArchiveSearchesFreeEpubsAndDownloadsPublicFile() {
        pages["/advancedsearch.php"] = """{"response":{"docs":[
            {"identifier":"one","title":"Pride and prejudice;",
                "creator":["Austen, Jane, 1775-1817, author","C. E. Brock"]},
            {"identifier":"two","title":"Pride and Prejudice","creator":"Jane Austen"},
            {"identifier":"three"}]}}"""
        pages["/metadata/one/files"] = """{"result":[
            {"name":"hidden.epub","size":"5","private":"true"},
            {"name":"Pride and Prejudice.epub","size":"539764"},
            {"name":"pride.pdf","size":"9"}]}"""
        pages["/metadata/two/files"] = """{"result":[{"name":"a.pdf","size":"1"}]}"""
        val source = local("internet-archive", "https://archive.org")
        val offer = source.offers(PRIDE).single()
        assertEquals("Pride and prejudice", offer.title)
        assertEquals("Austen, Jane", offer.author)
        assertTrue(offer.link.endsWith("/download/one/Pride%20and%20Prejudice.epub"))
        assertEquals(539764L, offer.bytes)
        assertTrue(offer.cover.orEmpty().endsWith("/services/img/one"))
        val search = requests.first { it.startsWith("q=") }
        assertTrue("title:(pride and prejudice) AND creator:(austen*)" in search)
        assertTrue("language:(eng OR English OR en)" in search)
        assertTrue("NOT access-restricted-item:true" in search)
    }

    @Test
    fun librivoxOffersRecordingsOfTheBookOnly() {
        pages["/advancedsearch.php"] = """{"response":{"docs":[
            {"identifier":"one","title":"The Lamp Keeper (version 2)",
                "creator":["Otto Brand","Mira Quill"]},
            {"identifier":"empty","title":"The Lamp Keeper","creator":"Mira Quill"},
            {"identifier":"play","title":"The Lamp Keeper","creator":"Tom Reed"},
            {"identifier":"part","title":"The Lamp Keeper, Volume 1",
                "creator":"Mira Quill"}]}}"""
        pages["/metadata/one"] = """{"metadata":{
            "description":"Read in English by <a href='x'>Ada Finch</a>."},"files":[
            {"name":"lamp_1_64kb.mp3","format":"64Kbps MP3","title":"One",
                "length":"01:30","size":"700"},
            {"name":"lamp_2_64kb.mp3","format":"64Kbps MP3","title":"Two",
                "length":"30","size":"300"}]}"""
        pages["/metadata/empty"] = """{"files":[{"name":"a.pdf"}]}"""
        val source = local("librivox", "https://archive.org")
        val offer = source.offers(Query("The Lamp Keeper", "Mira Quill", "de")).single()
        assertEquals("The Lamp Keeper (version 2)", offer.title)
        assertEquals("Otto Brand, Mira Quill", offer.author)
        assertEquals("Ada Finch", offer.recording?.reader)
        assertEquals(1000L, offer.bytes)
        assertEquals(listOf("One", "Two"), offer.recording?.tracks?.map { it.title })
        val first = offer.recording?.tracks?.first()?.uri.orEmpty()
        assertTrue(first.endsWith("/download/one/lamp_1_64kb.mp3"))
        val search = requests.first { it.startsWith("q=") }
        assertTrue("title:(the lamp keeper) AND creator:(quill)" in search)
        assertTrue("language:(ger OR deu OR German)" in search)
    }

    @Test
    fun librivoxKeepsApostrophesInTheSearch() {
        pages["/advancedsearch.php"] = """{"response":{"docs":[]}}"""
        val source = local("librivox", "https://archive.org")
        source.offers(Query("The Keeper's Lamp: A Story", "Mira Quill", "en"))
        assertTrue("title:(the keeper's lamp) AND" in requests.first())
    }

    @Test
    fun librivoxFailsWhenNoRecordingLoads() {
        pages["/advancedsearch.php"] = """{"response":{"docs":[
            {"identifier":"gone","title":"The Lamp Keeper","creator":"Mira Quill"}]}}"""
        val source = local("librivox", "https://archive.org")
        val query = Query("The Lamp Keeper", "Mira Quill", "en")
        assertTrue(
            runCatching {
                source.offers(query)
            }.exceptionOrNull() is HttpException,
        )
    }

    @Test
    fun rankKeepsMatchingTitlesAndAuthorsShortestFirst() {
        val ranked = rank(
            PRIDE,
            listOf(
                offer("Pride and Prejudice: Illustrated Edition", "Austen, Jane, 1775"),
                offer("Pride and Prejudice", "Jane Austen"),
                offer("Pride and Prejudice and Zombies", "Seth Grahame-Smith"),
                offer("Emma", "Jane Austen"),
                offer("Pride and Prejudice (1813)"),
            ),
        )
        assertEquals(
            listOf(
                "Pride and Prejudice",
                "Pride and Prejudice (1813)",
                "Pride and Prejudice: Illustrated Edition",
            ),
            ranked.map { it.title },
        )
    }

    @Test
    fun rankDropsDuplicatesAndLimitsOffers() {
        val offers = (1..8).map { offer("Pride and Prejudice $it") } +
            offer("Pride and Prejudice", link = "Pride and Prejudice 1")
        val ranked = rank(PRIDE, offers)
        assertEquals(5, ranked.size)
        assertEquals(5, ranked.map { it.link }.toSet().size)
    }

    @Test
    fun rankIgnoresArticlesAndSubtitles() {
        val query = Query("Die Verwandlung: Erzählung", "Franz Kafka", "de")
        val ranked = rank(query, listOf(offer("Verwandlung (German)", "Franz Kafka")))
        assertEquals(1, ranked.size)
    }

    @Test
    fun downloadsMustMatchTheirFormat() {
        val file = folder.newFile()
        file.writeText("<html>Not found</html>")
        assertFalse(isFormat(file, "epub"))
        assertTrue(isFormat(file, "txt"))
        file.writeText("PK\u0003\u0004")
        assertTrue(isFormat(file, "epub"))
        file.writeText("")
        assertFalse(isFormat(file, "pdf"))
    }

    @Test
    fun searchListsEveryMatchingItem() = runBlocking<Unit> {
        val offers = Provider(htmlRecipe()).find(Query("Pride and Prejudice", "", "en"))
        assertEquals(
            listOf("Pride and Prejudice", "Pride and Prejudice (Illustrated)"),
            offers.map { it.title },
        )
        assertEquals("Jane Austen", offers.first().author)
        assertEquals("a".repeat(32), offers.first().variables["md5"])
    }

    @Test
    fun stepsExtractKeyAndRedirectToFileWithoutLeakingHeaders() = runBlocking<Unit> {
        val offer = Provider(htmlRecipe()).offers(Query("Emma", "", "en")).single()
        val target = folder.newFile()
        fetchBook(offer, target) {}
        val expected = "PK\u0003\u0004 /files/${"c".repeat(32)}.epub"
        assertEquals(expected, target.readText())
        assertEquals(listOf<String?>(null), fileHeaders)
    }

    @Test
    fun failedStepReportsStatus() {
        val source = Provider(htmlRecipe().copy(headers = emptyMap()))
        val error = runCatching {
            source.offers(Query("Emma", "", "en"))
        }.exceptionOrNull()
        assertTrue(error is IOException)
        assertTrue(error?.message.orEmpty().contains("401"))
    }

    @Test
    fun jsonApiWithPostBody() {
        val recipe = Recipe(
            name = "API",
            search = RecipeStep(
                url = "http://127.0.0.1:$port/api/search",
                body = """{"q":"{+query}"}""",
                items = Pick(json = "data.results"),
                fields = mapOf(
                    "title" to Pick(json = "name"),
                    "author" to Pick(json = "authors.0"),
                    "id" to Pick(json = "id"),
                ),
            ),
            download = RecipeStep("http://127.0.0.1:$port/files/{id}.epub"),
        )
        val offer = Provider(recipe).offers(Query("Emma", "", "en")).single()
        assertEquals("Emma", offer.title)
        assertEquals("Jane Austen", offer.author)
        assertEquals("c".repeat(32), offer.variables["id"])
        assertEquals(200, runBlocking { Provider(recipe).open(offer).use { it.code } })
    }

    @Test
    fun skipRuleDropsItems() = runBlocking<Unit> {
        val search = htmlRecipe().search
        val skip = Pick(css = ".title", regex = "Illustrated")
        val recipe = htmlRecipe().copy(
            search = search.copy(fields = search.fields + ("skip" to skip)),
        )
        val offers = Provider(recipe).find(PRIDE_QUERY)
        assertEquals(listOf("Pride and Prejudice"), offers.map { it.title })
    }

    @Test
    fun probeTracesEveryRequest() = runBlocking<Unit> {
        val lines = mutableListOf<String>()
        val source = Provider(htmlRecipe(), log = { lines += it })
        source.probe(Query("Emma", "Jane Austen", "en"))
        assertTrue(lines.any { it.startsWith("GET http://127.0.0.1:$port/search") })
        assertTrue(lines.any { it.trim() == "key = $KEY" })
        assertTrue(lines.any { it.contains("/files/") })
    }

    @Test
    fun traceShowsEachRequestBeforeItsAnswerAndEveryRedirect() = runBlocking<Unit> {
        val lines = mutableListOf<String>()
        Provider(htmlRecipe(), log = { lines += it }).probe(Query("Emma", "", "en"))
        val request = lines.indexOfFirst {
            it.startsWith("GET http://127.0.0.1:$port/search")
        }
        val answer = lines.indexOfFirst { it.startsWith("  200 · ") }
        assertTrue(request in 0 until answer)
        assertTrue(lines.any { it.startsWith("  307 → http://localhost:$port/files/") })
    }

    @Test(timeout = 10_000)
    fun repeatedRegexFinishesQuickly() = runBlocking<Unit> {
        val recipe = htmlRecipe().copy(
            search = htmlRecipe().search.copy(
                url = "http://127.0.0.1:$port/slow",
                items = Pick(regex = "(.*a){20}$"),
            ),
        )
        assertTrue(recipe.problems().isEmpty())
        assertTrue(Provider(recipe).find(PRIDE_QUERY).isEmpty())
    }

    private fun isbnRecipe() = htmlRecipe().copy(
        search = htmlRecipe().search.copy(url = "http://127.0.0.1:$port/isbn?q={isbn}"),
    )

    @Test
    fun isbnSearchTriesEachIsbnAndKeepsExactMatches() {
        val lines = mutableListOf<String>()
        val source = Provider(isbnRecipe(), log = { lines += it })
        val query = PRIDE_QUERY.copy(isbns = listOf("9780439023481", "9780306406157"))
        val offers = source.offers(query)
        assertEquals(listOf("Other Edition"), offers.map { it.title })
        assertEquals("9780306406157", offers.single().variables["isbn"])
        assertEquals(2, lines.count { it.startsWith("GET http://127.0.0.1:$port/isbn") })
        assertTrue(isbnRecipe().problems().isEmpty())
    }

    @Test
    fun isbnSearchWithoutIsbnFindsNothing() = runBlocking<Unit> {
        val lines = mutableListOf<String>()
        val source = Provider(isbnRecipe(), log = { lines += it })
        assertTrue(source.find(PRIDE_QUERY).isEmpty())
        assertEquals(listOf("no ISBN known"), lines)
        assertFalse(Provider(htmlRecipe()).usesIsbn)
    }

    @Test
    fun providersWithSameRecipeAreEqualKeys() {
        val results = mapOf(Provider(htmlRecipe()) to 1)
        assertEquals(1, results[Provider(htmlRecipe())])
    }

    @Test
    fun expandEncodesUnlessRaw() {
        val variables = mapOf("q" to "a b&c", "link" to "/x?y=1")
        assertEquals("s?q=a%20b%26c", expand("s?q={q}", variables))
        assertEquals("/x?y=1", expand("{+link}", variables))
        assertEquals("""{"q":"a b&c"}""", expand("""{"q":"{+q}"}""", variables))
    }

    @Test
    fun validationExplainsProblems() {
        assertTrue(htmlRecipe().problems().isEmpty())
        assertTrue(STARTER_RECIPE.problems().isEmpty())
        val broken = htmlRecipe().copy(
            name = "",
            download = RecipeStep("http://example.org/{missing}"),
            cover = "http://example.org/{gone}",
            search = htmlRecipe().search.copy(fields = mapOf("md5" to Pick(regex = "("))),
        )
        val problems = broken.problems()
        assertTrue(problems.any { "name" in it })
        assertTrue(problems.any { "title" in it })
        assertTrue(problems.any { "invalid rule" in it })
        assertTrue(problems.any { "{missing}" in it })
        assertTrue(problems.any { "{gone}" in it })
    }

    @Test
    fun headersOnlyReachSearchHost() = runBlocking<Unit> {
        val step = RecipeStep(
            url = "http://localhost:$port/details?md5={md5}",
            fields = mapOf("key" to Pick(regex = KEY_PATTERN)),
        )
        val source = Provider(htmlRecipe().copy(steps = listOf(step)))
        val offer = source.find(Query("Emma", "", "en")).single()
        val error = runCatching { source.complete(offer) }.exceptionOrNull()
        assertTrue(error?.message.orEmpty().contains("401"))
    }

    @Test
    fun readsStopAtLimit() {
        assertEquals(3, "abc".byteInputStream().readAtMost(3).size)
        val error = runCatching {
            "abcd".byteInputStream().readAtMost(3)
        }.exceptionOrNull()
        assertTrue(error is IOException)
    }

    @Test
    fun recipeFilesHoldOneOrManySources() {
        val text = recipesText(listOf(htmlRecipe(), STARTER_RECIPE))
        val parsed = parseRecipes(text).getOrThrow()
        assertEquals(listOf("Local", STARTER_RECIPE.name), parsed.map { it.name })
        assertTrue(parsed.all { it.id.isEmpty() })
        val single = parseRecipes(htmlRecipe().toText()).getOrThrow().single()
        assertEquals("Local", single.name)
        assertTrue(parseRecipe("""{"name":"x","serch":{}}""").isFailure)
    }

    private fun shopRecipe(search: RecipeStep) = Recipe(
        name = "Shop",
        search = search.copy(
            items = Pick(json = "books"),
            fields = mapOf("title" to Pick(json = "name")),
        ),
        download = RecipeStep("/files/x.epub"),
    )

    private fun serveShop(isAllowed: (HttpExchange) -> Boolean) {
        server.on("/shop") { exchange ->
            val body = """{"books":[{"name":"Emma"}]}"""
            if (isAllowed(exchange)) exchange.reply(200, body) else exchange.reply(403)
        }
    }

    private fun findIn(recipe: Recipe) =
        runBlocking { Provider(recipe).find(Query("Emma", "", "en")) }.map { it.title }

    @Test
    fun startSignsInOnceAndKeepsCookiesAndVariables() {
        var logins = 0
        server.on("/login") { exchange ->
            val form = exchange.requestBody.readBytes().decodeToString()
            if (form != "user=mara&password=salt%20%26%20sea") {
                return@on exchange.reply(400)
            }
            logins++
            val cookie = "Set-Cookie" to "visit=v$logins; Path=/; HttpOnly"
            exchange.reply(200, """{"token":"t$logins"}""", cookie)
        }
        var valid = 1
        serveShop {
            it.requestHeaders.getFirst("Cookie") == "visit=v$valid" &&
                it.requestHeaders.getFirst("X-Token") == "t$valid"
        }
        val login = RecipeStep(
            url = "http://127.0.0.1:$port/login",
            data = mapOf("user" to "mara", "password" to "salt & sea"),
            fields = mapOf(
                "token" to Pick(json = "token"),
                "visit" to Pick(cookie = "visit"),
            ),
        )
        val search = RecipeStep(
            url = "http://127.0.0.1:$port/shop",
            headers = mapOf("X-Token" to "{token}"),
        )
        val recipe = shopRecipe(search).copy(start = listOf(login))
        assertEquals(emptyList<String>(), recipe.problems())
        repeat(2) { assertEquals(listOf("Emma"), findIn(recipe)) }
        assertEquals(1, logins)
        valid = 2
        assertEquals(listOf("Emma"), findIn(recipe))
        assertEquals(2, logins)
    }

    @Test
    fun sessionOptionsReachTheSearchHostOnly() {
        val seen = mutableListOf<String?>()
        serveShop { exchange ->
            seen += exchange.requestURI.rawQuery
            seen += exchange.requestHeaders.getFirst("Cookie")
            seen += exchange.requestHeaders.getFirst("Authorization")
            true
        }
        val recipe = shopRecipe(RecipeStep("http://127.0.0.1:$port/shop?q={query}")).copy(
            params = mapOf("key" to "a b"),
            cookies = mapOf("age" to "18"),
            auth = listOf("mara", "salt"),
        )
        findIn(recipe)
        val login = basicAuthorization("mara", "salt")
        assertEquals(listOf("q=Emma&key=a%20b", "age=18", login), seen)
        seen.clear()
        server.on("/away") { exchange ->
            val target = "http://localhost:$port/shop"
            exchange.reply(302, "", "Location" to target)
        }
        val away = recipe.search.copy(url = "http://127.0.0.1:$port/away")
        findIn(recipe.copy(search = away))
        assertEquals(listOf<String?>(null, null, null), seen)
    }

    @Test
    fun serverMayChangeTheCookiesOfARecipe() {
        val seen = mutableListOf<String?>()
        server.on("/shop") { exchange ->
            seen += exchange.requestHeaders.getFirst("Cookie")
            val cookie = "Set-Cookie" to "visit=server; Path=/"
            exchange.reply(200, """{"books":[{"name":"Emma"}]}""", cookie)
        }
        val recipe = shopRecipe(RecipeStep("http://127.0.0.1:$port/shop"))
            .copy(cookies = mapOf("visit" to "recipe"))
        repeat(2) { findIn(recipe) }
        assertEquals(listOf<String?>("visit=recipe", "visit=server"), seen)
    }

    private fun solved(work: ProofOfWork, vararg variables: Pair<String, String>) =
        runBlocking { work.solve(mapOf(*variables)) }

    private fun hashOf(name: String, text: String) =
        MessageDigest.getInstance(name).digest(text.toByteArray()).toHexString()

    @Test
    fun proofOfWorkFindsTheFirstNumberThatFits() {
        val salted = hashOf("SHA-256", "salt4321")
        val known = ProofOfWork("{salt}{number}", digest = "{wanted}")
        assertEquals(
            "4321",
            solved(
                known, "salt" to "salt",
                "wanted" to salted.uppercase(),
            ),
        )

        val hashcash = ProofOfWork("tide:{number}", "sha1", bits = "{difficulty}")
        val number = solved(hashcash, "difficulty" to "9")!!.toInt()
        val fits = (0..number).filter {
            hashOf("SHA-1", "tide:$it").take(3).toInt(16) < 8
        }
        assertEquals(listOf(number), fits)

        val zeros = ProofOfWork("tide{number}", zeros = "3", result = "{number} {hash}")
        val (counted, hash) = solved(zeros)!!.split(' ')
        assertEquals(hashOf("SHA-256", "tide$counted"), hash)
        assertTrue(hash.startsWith("000"))
    }

    @Test
    fun proofOfWorkLooksInsideTheHash() {
        val work = ProofOfWork(
            text = "{challenge}{number}",
            hash = "sha512",
            digest = "c0d",
            at = "0x{first}",
            result = "{challenge}{number}",
        )
        val token = solved(work, "challenge" to "b7", "first" to "b")!!
        assertTrue(token.startsWith("b7"))
        assertEquals("c0d", hashOf("SHA-512", token).substring(22, 25))
    }

    @Test
    fun proofOfWorkRefusesWhatCannotBeSolved() {
        val work = ProofOfWork("{number}", digest = "{wanted}")
        assertNull(solved(work))
        val tooMany = work.copy(digest = null, bits = "257")
        listOf(tooMany, tooMany.copy(bits = "8", at = "32")).forEach {
            assertThrows(IllegalArgumentException::class.java) { solved(it) }
        }
        val problems = listOf(
            work,
            ProofOfWork("{number}"),
            ProofOfWork("{number}", bits = "8", zeros = "2"),
            ProofOfWork("tide", bits = "8"),
            ProofOfWork("{number}", "crc32", bits = "8"),
        ).map {
            val fields = mapOf("title" to Pick(json = "name"), "answer" to Pick(pow = it))
            val step = RecipeStep("https://books.example", fields = fields)
            shopRecipe(RecipeStep("https://books.example")).copy(start = listOf(step))
                .problems().size
        }
        assertEquals(listOf(1, 1, 1, 1, 1), problems)
    }

    @Test
    fun cancellingStopsAProofOfWork() {
        val endless = ProofOfWork("{number}", bits = "200")
        assertThrows(TimeoutCancellationException::class.java) {
            runBlocking { withTimeout(100) { endless.solve(emptyMap()) } }
        }
    }

    @Test
    fun startSolvesAChallengeOfTheServer() {
        server.on("/challenge") {
            it.reply(503, """{"challenge":"tide","difficulty":8}""")
        }
        server.on("/verify") { exchange ->
            val number = exchange.requestURI.rawQuery.substringAfter("answer=")
            val isRight = hashOf("SHA-256", "tide$number").startsWith("00")
            val cookie = "Set-Cookie" to "pass=yes; Path=/"
            if (isRight) exchange.reply(200, "ok", cookie) else exchange.reply(400)
        }
        serveShop { it.requestHeaders.getFirst("Cookie") == "pass=yes" }
        val work = ProofOfWork("{challenge}{number}", bits = "{difficulty}")
        val ask = RecipeStep(
            url = "http://127.0.0.1:$port/challenge",
            fields = mapOf(
                "challenge" to Pick(json = "challenge"),
                "difficulty" to Pick(json = "difficulty"),
                "answer" to Pick(pow = work),
            ),
        )
        val verify = RecipeStep("/verify", params = mapOf("answer" to "{answer}"))
        val recipe = shopRecipe(RecipeStep("http://127.0.0.1:$port/shop"))
            .copy(start = listOf(ask, verify))
        assertEquals(emptyList<String>(), recipe.problems())
        assertEquals(listOf("Emma"), findIn(recipe))
        val other = ask.copy(fields = mapOf("token" to Pick(json = "token")))
        val strict = recipe.copy(start = listOf(other, verify))
        val error = assertThrows(HttpException::class.java) { findIn(strict) }
        assertEquals(503, error.code)
    }

    @Test
    fun downloadsSendTheirOwnHeadersAndCookies() {
        val seen = mutableListOf<List<String?>>()
        fun note(exchange: HttpExchange) {
            val cookies = exchange.requestHeaders.getFirst("Cookie")
                ?.split("; ")?.sorted()?.joinToString()
            seen += listOf(
                exchange.requestMethod,
                exchange.requestHeaders.getFirst("X-Book"),
                cookies,
            )
        }
        serveShop { true }
        server.on("/file") {
            note(it)
            it.reply(307, "", "Location" to "/moved")
        }
        server.on("/moved") {
            note(it)
            it.reply(307, "", "Location" to "http://localhost:$port/away")
        }
        server.on("/away") {
            note(it)
            it.reply(200, "book")
        }
        val download = RecipeStep(
            url = "/file",
            method = "POST",
            headers = mapOf("X-Book" to "{title}"),
            cookies = mapOf("pass" to "{language}", "layout" to "grid"),
        )
        val recipe = shopRecipe(RecipeStep("http://127.0.0.1:$port/shop")).copy(
            cookies = mapOf("layout" to "list", "age" to "18"),
            download = download,
        )
        assertEquals(emptyList<String>(), recipe.problems())
        val provider = Provider(recipe)
        val text = runBlocking {
            val found = provider.find(Query("Emma", "", "en")).first()
            val offer = provider.complete(found)!!
            provider.open(offer).use { it.text() }
        }
        assertEquals("book", text)
        val own = listOf("POST", "Emma", "age=18, layout=grid, pass=en")
        assertEquals(listOf(own, own, listOf("POST", null, null)), seen)
    }

    @Test
    fun tracksKeepTheirOwnAddresses() {
        server.on("/files/2.mp3") { it.reply(200, "second") }
        val recipe = shopRecipe(RecipeStep("http://127.0.0.1:$port/shop"))
            .copy(format = "mp3", download = RecipeStep("http://127.0.0.1:$port/files/"))
        val link = "http://127.0.0.1:$port/files/2.mp3"
        val text = runBlocking {
            Provider(recipe).open(Offer(Provider(recipe), "", "", link)).use { it.text() }
        }
        assertEquals("second", text)
    }

    @Test
    fun languageNamesComeInBothCases() {
        val seen = mutableListOf<String>()
        serveShop { seen.add(it.requestURI.rawQuery) }
        val url = "http://127.0.0.1:$port/shop?a={languageName}&b={languageNameLower}"
        val recipe = shopRecipe(RecipeStep(url))
        runBlocking { Provider(recipe).find(Query("Emma", "", "de")) }
        assertEquals(listOf("a=German&b=german"), seen)
    }

    private fun formatOf(content: ByteArray, vararg headers: Pair<String, String>) =
        runBlocking {
            val path = "/book${content.hashCode()}${headers.contentDeepHashCode()}"
            server.on(path) { exchange ->
                headers.forEach { (name, value) ->
                    exchange.responseHeaders.add(name, value)
                }
                exchange.sendResponseHeaders(200, content.size.toLong())
                exchange.responseBody.use { it.write(content) }
            }
            val url = "http://127.0.0.1:$port$path"
            val recipe = shopRecipe(RecipeStep(url))
                .copy(format = AUTO_FORMAT, download = RecipeStep(url))
            assertEquals(emptyList<String>(), recipe.problems())
            val offer = Offer(Provider(recipe), "", "", url, format = AUTO_FORMAT)
            runCatching { fetchBook(offer, folder.newFile()) {} }.getOrNull()
        }

    @Test
    fun formatsAreDetected() {
        val pdf = "%PDF-1.7".toByteArray()
        val text = "Once upon a tide".toByteArray()
        val named = "Content-Disposition" to "attachment; filename=\"Tide.v2.MD\""
        assertEquals("pdf", formatOf(pdf))
        assertEquals("pdf", formatOf(pdf, "Content-Type" to "application/epub+zip"))
        assertEquals("txt", formatOf(text, "Content-Type" to "text/plain; charset=utf-8"))
        assertEquals("md", formatOf(text, named, "Content-Type" to "text/plain"))
        assertEquals("fb2", formatOf("<?xml?><FictionBook/>".toByteArray()))
        assertNull(formatOf("<html>".toByteArray(), "Content-Type" to "text/html"))
        assertNull(formatOf(text, "Content-Type" to "application/xhtml+xml"))
    }

    @Test
    fun downloadIsAnAddressOrARequest() {
        val plain = shopRecipe(RecipeStep("https://books.example"))
        assertTrue("\"download\": \"/files/x.epub\"" in plain.toText())
        assertEquals(plain, parseRecipe(plain.toText()).getOrThrow())
        val cookies = mapOf("pass" to "{title}")
        val full = plain.copy(download = RecipeStep("/x", cookies = cookies))
        assertEquals(full, parseRecipe(full.toText()).getOrThrow())
        val wrong = listOf(
            full.copy(download = RecipeStep("/x", cookies = mapOf("pass" to "{nobody}"))),
            full.copy(download = RecipeStep("/x", allowRedirects = false)),
        )
        assertEquals(listOf(1, 1), wrong.map { it.problems().size })
    }

    @Test
    fun jsonAndMethodAreSentWithSafeValues() {
        val seen = mutableListOf<String>()
        serveShop { exchange ->
            seen += exchange.requestMethod
            seen += exchange.requestHeaders.getFirst("Content-Type")
            seen += exchange.requestBody.readBytes().decodeToString()
            true
        }
        val body = json.parseToJsonElement("""{"q":["{title}"],"rows":5}""")
        val step = RecipeStep("http://127.0.0.1:$port/shop", method = "put", json = body)
        val query = Query("Say \"Salt\"", "", "en")
        runBlocking { Provider(shopRecipe(step)).find(query) }
        val sent = """{"q":["Say \"Salt\""],"rows":5}"""
        assertEquals(listOf("PUT", "application/json", sent), seen)
    }

    @Test
    fun impersonatingSendsTheHeadersOfChrome() {
        val seen = mutableListOf<String>()
        serveShop { exchange ->
            seen += exchange.requestHeaders.getFirst("User-Agent")
            seen += exchange.requestHeaders.getFirst("Sec-Ch-Ua").orEmpty()
            true
        }
        val plain = shopRecipe(RecipeStep("http://127.0.0.1:$port/shop"))
        findIn(plain)
        findIn(plain.copy(impersonate = CHROME))
        assertTrue(seen[0].startsWith("Shelf ") && seen[1].isEmpty())
        assertTrue("Chrome/" in seen[2] && "Google Chrome" in seen[3])
    }

    @Test
    fun redirectsCanBeReadInsteadOfFollowed() {
        server.on("/hop") { exchange ->
            exchange.reply(302, "", "Location" to "/files/hidden.epub")
        }
        serveShop { true }
        val hop = RecipeStep(
            url = "/hop",
            allowRedirects = false,
            fields = mapOf(
                "file" to Pick(header = "Location"),
                "size" to Pick(header = "X-Size", default = "7"),
            ),
        )
        val recipe = shopRecipe(RecipeStep("http://127.0.0.1:$port/shop"))
            .copy(steps = listOf(hop), download = RecipeStep("{+file}"))
        val offer = Provider(recipe).offers(Query("Emma", "", "en")).single()
        assertEquals("http://127.0.0.1:$port/files/hidden.epub", offer.link)
        assertEquals(7L, offer.bytes)
    }

    @Test
    fun validationKnowsTheSessionOptions() {
        val step = htmlRecipe().search
            .copy(method = "GET", body = "a", data = mapOf("q" to "{nobody}"))
        val problems = htmlRecipe().copy(
            impersonate = "netscape",
            auth = listOf("mara"),
            proxy = "ftp://127.0.0.1",
            timeout = 0,
            search = step,
        ).problems()
        val expected =
            "impersonate,auth,proxy,timeout,only one of,{nobody},GET".split(",")
        expected.forEach { word -> assertTrue(word, problems.any { word in it }) }
    }

    @Test
    fun theGuideShowsValidSources() {
        val guide = File("../.github/SOURCES.md").readText()
        val examples = Regex("```json\\n(\\{\\n  \"name\"[^`]*)```").findAll(guide)
            .map { it.groupValues[1] }.toList()
        assertTrue(examples.size >= 2)
        examples.forEach {
            assertEquals(it, emptyList<String>(), parseRecipe(it).getOrThrow().problems())
        }
    }

    @Test
    fun ownSourceDescribesItsHost() {
        val settings = Settings(providers = setOf("local"))
        val enabled = settings.enabledProviders(listOf(htmlRecipe()))
        assertEquals(listOf("local"), enabled.map { it.id })
        assertTrue(enabled.single().recipe.languages.isEmpty())
        assertEquals("127.0.0.1", enabled.single().site)
    }
}
