// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.UnknownHostException
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.TimeSource
import kotlin.time.TimeSource.Monotonic.ValueTimeMark

private const val OFFER_LIMIT = 5
private const val CANDIDATE_LIMIT = 8
const val MAX_BOOK_BYTES = 200L * 1024 * 1024
private val HOST = Regex("""://(?:\{\w+\}\.)?([^/:?#{]+)""")
private val ISBN_VARIABLE = Regex("""\{\+?isbns?\}""")
private val SINGLE_ISBN = Regex("""\{\+?isbn\}""")
private val NOT_IN_TERMS = Regex("""[^\p{L}\p{M}\p{N}'’]+""")
private const val ISBN_TRIES = 5
private val LOGIN_CODES = setOf(401, 403)
private const val BUNDLED_SOURCES = "sources"
private val BIBLIOGRAPHIC_CODES = mapOf("de" to "ger", "fr" to "fre")
private val FILE_NAME = Regex("""(?i)filename\*?\s*=\s*"?([^";]+)""")
const val SOURCES_FILE = "shelf-sources.json"

data class Query(
    val title: String,
    val author: String,
    val language: String,
    val isbns: List<String> = emptyList(),
) {
    val words
        get() = "${mainTitle(title).trim()} $author".trim()
}

val QUERY_VARIABLES = Query("", "", "").variables().keys

data class Offer(
    val provider: Provider,
    val title: String,
    val author: String,
    val link: String,
    val cover: String? = null,
    val bytes: Long = 0,
    val format: String = "epub",
    val variables: Map<String, String> = emptyMap(),
    val recording: Recording? = null,
    val page: String? = null,
)

fun Settings.enabledProviders(recipes: List<Recipe>) =
    recipes.filter { it.id in providers }.map(::Provider)

data class OwnSource(
    val id: String,
    val name: String,
    val provider: Provider? = null,
    val catalog: Catalog? = null,
)

fun ownSources(recipes: List<Recipe>, catalogs: List<Catalog>, language: String) =
    recipes.filterNot { it.isAudio }.map(::Provider).filter { it.serves(language) }
        .map { OwnSource(it.id, it.name, provider = it) } +
        catalogs.filter { !it.isBundled && !it.isAudiobookshelf && it.serves(language) }
            .map { OwnSource(it.id, it.name, catalog = it) }

private val NO_LOG: (String) -> Unit = {}

/** What a source keeps between requests: its cookies and what its start steps found. */
private class RecipeSession {
    val id = UUID.randomUUID().toString()
    private val starting = Mutex()

    @Volatile
    private var found: Map<String, String>? = null
    val isStarted get() = found != null

    suspend fun start(run: suspend () -> Map<String, String>) =
        starting.withLock { found ?: run().also { found = it } }
}

private val sessions = ConcurrentHashMap<Recipe, RecipeSession>()

private class Place(val variables: Map<String, String>, val base: String?)

data class Provider(val recipe: Recipe, private val log: (String) -> Unit = NO_LOG) {
    val id
        get() = recipe.id
    val name
        get() = recipe.name
    val site
        get() = HOST.find(recipe.search.url)?.groupValues?.get(1).orEmpty()
    private val searchTemplates
        get() = recipe.search.templates()
    val usesIsbn
        get() = searchTemplates.any { ISBN_VARIABLE.containsMatchIn(it) }
    private val session
        get() = sessions.getOrPut(recipe) { RecipeSession() }

    fun serves(language: String) =
        recipe.languages.isEmpty() || language in recipe.languages

    suspend fun search(query: Query) = withContext(Dispatchers.IO) {
        val completed = rank(query, find(query), CANDIDATE_LIMIT, exact = usesIsbn)
            .map { async { runSuspendCatching { complete(it) } } }
            .awaitAll()
        val offers = completed.mapNotNull { it.getOrNull() }
            .filter { recipe.isAudio || it.bytes <= MAX_BOOK_BYTES }
        val error = completed.firstNotNullOfOrNull { it.exceptionOrNull() }
        if (offers.isEmpty() && error != null) throw error
        offers.take(OFFER_LIMIT)
    }

    suspend fun find(query: Query): List<Offer> {
        val mayExpire = recipe.start.isNotEmpty() && session.isStarted
        return try {
            findNow(query)
        } catch (error: HttpException) {
            if (!mayExpire || error.code !in LOGIN_CODES) throw error
            log("session expired")
            sessions.remove(recipe)
            findNow(query)
        }
    }

    private suspend fun findNow(query: Query): List<Offer> {
        if (usesIsbn && query.isbns.isEmpty()) {
            log("no ISBN known")
            return emptyList()
        }
        val variables = query.variables() + session.start { start(query) }
        if (!usesIsbn) return items(variables)
        val single = searchTemplates.any { SINGLE_ISBN.containsMatchIn(it) }
        val tries = if (single) ISBN_TRIES else 1
        query.isbns.take(tries).forEach { isbn ->
            val offers = items(variables + ("isbn" to isbn))
            if (offers.isNotEmpty()) return offers
        }
        return emptyList()
    }

    private suspend fun start(query: Query): Map<String, String> {
        val asked = query.variables()
        val end = follow(recipe.start, Place(asked, null))
            ?: throw IOException("cannot start the session of $name")
        val names = recipe.start.flatMap { it.fields.keys }.toSet()
        return end.variables.filterKeys { it in names }
    }

    private suspend fun items(variables: Map<String, String>): List<Offer> {
        val page = fetch(recipe.search, variables, base = null)
        val items = page.read { recipe.search.items?.all(page) }.orEmpty()
        log("${items.size} items")
        if (items.isEmpty()) page.error?.let { throw it }
        return items.mapNotNull { offer(it, variables) }
    }

    private suspend fun offer(item: Scope, variables: Map<String, String>): Offer? {
        val fields = recipe.search.fields.extract(item, variables)
        if ("skip" in fields) return null
        val title = fields["title"] ?: return null
        val format = fields["format"]?.lowercase()
            ?.let { type ->
                type.takeIf { it in READABLE_EXTENSIONS }
                    ?: opdsFormat(type, "")
            }
        val cover = fields["cover"]
            ?.let { runCatching { resolved(item.base, it) }.getOrNull() }
        val authors = recipe.search.fields["author"]?.takeIf { recipe.isAudio }?.all(item)
        val author = authors?.joinToString { it.value } ?: fields["author"].orEmpty()
        val chosen = format ?: recipe.format
        return Offer(this, title, author, item.base, cover, 0, chosen, variables + fields)
    }

    private suspend fun follow(steps: List<RecipeStep>, start: Place): Place? {
        var place = start
        steps.forEach { step ->
            if (lacks(place.variables, step.templates())) return null
            val page = fetch(step, place.variables, place.base)
            val found = page.read { step.fields.extract(page, place.variables) }
            found.forEach { (name, value) -> log("  $name = $value") }
            val missing = step.fields.keys.firstOrNull { it !in found }
            if (missing != null || step.fields.isEmpty()) page.error?.let { throw it }
            if (missing != null) {
                log("$missing not found on ${page.base}")
                return null
            }
            place = Place(place.variables + found, page.base)
        }
        return place
    }

    suspend fun complete(offer: Offer): Offer? {
        val end = follow(recipe.steps, Place(offer.variables, offer.link)) ?: return null
        val variables = end.variables
        val base = end.base ?: offer.link
        if (lacks(variables, recipe.download.templates())) return null
        val cover = recipe.cover
            .takeUnless { it.isEmpty() || lacks(variables, listOf(it)) }
            ?.let { resolved(base, expand(it, variables)) }
        val link = recipe.download.request(variables, base).url
        val recording = variables["recording"]?.takeIf { recipe.isAudio }
            ?.let { parseRecording(it, link) }
        if (recipe.isAudio && recording == null) return null
        val audioBytes = recording?.tracks.orEmpty().sumOf { it.bytes }
        return offer.copy(
            link = link,
            page = base,
            cover = cover ?: offer.cover,
            bytes = variables["size"]?.toLongOrNull() ?: audioBytes,
            variables = variables,
            recording = recording,
        )
    }

    private fun lacks(variables: Map<String, String>, templates: List<String>): Boolean {
        val name = templates.flatMap(::placeholders).firstOrNull { it !in variables }
            ?: return false
        log("{$name} not found")
        return true
    }

    suspend fun open(offer: Offer): Response {
        val request =
            recipe.download.request(offer.variables, offer.page).copy(url = offer.link)
                .from(offer.page)
        val response =
            send(downloads, request) { it.header("Content-Type").orEmpty() }
        if (response.isSuccessful) return response
        response.close()
        throw HttpException(response.code, response.url)
    }

    private suspend fun fetch(
        step: RecipeStep,
        variables: Map<String, String>,
        base: String?,
    ): Scope {
        var text = ""
        val request = step.request(variables, base).from(base)
        return send(client, request) {
            text = it.text(MAX_PAGE_BYTES)
            "${text.length} characters"
        }.use { Scope(it.url, text, response = it) }
    }

    private suspend fun send(
        client: HttpClient,
        request: Request,
        describe: (Response) -> String,
    ): Response {
        log("${request.method} ${request.url}")
        val started = TimeSource.Monotonic.markNow()
        val response = client.send(request)
        generateSequence(response) { it.prior }.toList().asReversed().zipWithNext()
            .forEach { (prior, next) -> log("  ${prior.code} → ${next.url}") }
        log("  ${response.code} · ${describe(response)} · ${elapsed(started)}")
        return response
    }

    /** Browsers name the page a link was on, but to other sites only its host. */
    private fun Request.from(page: String?): Request {
        if (recipe.impersonate == null || page == null) return this
        if (header("Referer") != null) return this
        val isSameSite = hostOf(page) == hostOf(url)
        return with("Referer", if (isSameSite) page else resolved(page, "/"))
    }

    private val client by lazy {
        http.preparing { request ->
            val patience = recipe.timeout.takeIf { request.timeoutSeconds != null }
            val shared = request.copy(
                session = session.id,
                chrome = recipe.impersonate != null,
                verify = recipe.verify,
                proxy = recipe.proxy,
                timeoutSeconds = patience ?: request.timeoutSeconds,
            )
            val isOwn = hostOf(webAddress(request.url)).equals(site, ignoreCase = true)
            if (isOwn) signed(shared) else shared
        }
    }

    private fun signed(request: Request): Request {
        val login = recipe.auth?.let { (username, password) ->
            mapOf("Authorization" to basicAuthorization(username, password))
        }
        val added = (login.orEmpty() + recipe.headers)
            .filterKeys { request.header(it) == null }
        return added.entries
            .fold(request) { signed, (name, value) -> signed.with(name, value) }
            .copy(
                url = withParameters(request.url, recipe.params),
                cookies = recipe.cookies,
            )
    }

    private val downloads by lazy { client.forDownloads() }

    suspend fun probe(query: Query) {
        sessions.remove(recipe)
        val offers = find(query)
        offers.take(3).forEach { log("• ${it.title} · ${it.author}") }
        val first = offers.firstOrNull() ?: return log("no item with a title")
        val ready = complete(first) ?: return
        ready.variables.forEach { (name, value) -> log("  $name = $value") }
        open(ready).use { file ->
            val type = file.header("Content-Type").orEmpty()
            log("file: $type · ${file.length} bytes")
            log("format hints: ${formatHints(file).filter { it.isNotEmpty() }}")
        }
    }
}

internal fun rank(
    query: Query,
    offers: List<Offer>,
    limit: Int = OFFER_LIMIT,
    exact: Boolean = false,
): List<Offer> = offers
    .filter { exact || query.matches(it) }
    .distinctBy { it.link to it.variables }
    .sortedBy { tokenize(it.title).size }
    .take(limit)

private fun Query.matches(offer: Offer) = if (offer.provider.recipe.isAudio) {
    matchesRecording(offer.title, offer.author)
} else {
    matches(offer.title, offer.author)
}

internal fun Query.matches(otherTitle: String, otherAuthor: String): Boolean {
    val wanted = tokenize(mainTitle(title)).filterNot { it in ARTICLES }
    if (wanted.isEmpty() || !tokenize(otherTitle).containsAll(wanted)) return false
    val writers = tokenize(otherAuthor)
    val authors = tokenize(author).toSet()
    return writers.isEmpty() || authors.isEmpty() || writers.any { it in authors }
}

/** Returns the format of the file. */
suspend fun fetchBook(offer: Offer, target: File, onProgress: (Float) -> Unit) =
    withContext(Dispatchers.IO) {
        val hints = offer.provider.open(offer).use { response ->
            download(response, target) { progress ->
                ensureActive()
                onProgress(progress)
            }
            formatHints(response)
        }
        if (offer.format == AUTO_FORMAT) return@withContext detectedFormat(target, hints)
        check(isFormat(target, offer.format)) { "not an ${offer.format} file" }
        offer.format
    }

/** What the server says about the format. Web pages are usually errors. */
internal fun formatHints(response: Response): List<String> {
    val name = FILE_NAME.find(response.header("Content-Disposition").orEmpty())
        ?.groupValues?.get(1).orEmpty()
    val type = opdsFormat(response.header("Content-Type").orEmpty(), "")
    val address = opdsFormat("", response.url)
    return listOf(name.substringAfterLast('.', "").lowercase()) +
        listOfNotNull(type, address).filterNot { "htm" in it }
}

internal fun download(
    response: Response,
    target: File,
    limit: Long = MAX_BOOK_BYTES,
    onProgress: (Float) -> Unit,
) {
    val total = response.length
    check(total <= limit) { "book too large" }
    response.stream.use { input ->
        target.outputStream().use { output ->
            copyWithProgress(input, output) { copied ->
                check(copied <= limit) { "book too large" }
                onProgress(if (total > 0) copied.toFloat() / total else 0f)
            }
        }
    }
}

private fun Query.variables(): Map<String, String> {
    val locale = Locale.forLanguageTag(language)
    val languageName = locale.getDisplayLanguage(Locale.ENGLISH)
    return mapOf(
        "query" to words,
        "title" to title,
        "author" to author,
        "titleWords" to tokenize(mainTitle(title)).joinToString(" "),
        "titleTerms" to mainTitle(title).lowercase().replace(NOT_IN_TERMS, " ").trim(),
        "surname" to surname(author),
        "language" to language,
        "language3" to (BIBLIOGRAPHIC_CODES[language] ?: locale.isO3Language),
        "languageCode" to locale.isO3Language,
        "languageName" to languageName,
        "languageNameLower" to languageName.lowercase(),
        "isbn" to isbns.firstOrNull().orEmpty(),
        "isbns" to isbns.joinToString(","),
    )
}

private fun elapsed(started: ValueTimeMark) =
    "${started.elapsedNow().inWholeMilliseconds} ms"

data class Imported(val added: List<Recipe>, val total: Int)

class Sources(private val context: Context) {
    private val file = context.filesDir.resolve(SOURCES_FILE)
    private val writing = Mutex()
    private val _own = MutableStateFlow(read())
    val own = _own.asStateFlow()
    val bundled by lazy {
        context.assets.list(BUNDLED_SOURCES).orEmpty().sorted().map { name ->
            val text = context.assets.open("$BUNDLED_SOURCES/$name")
                .use { it.readBytes().decodeToString() }
            parseRecipe(text).getOrThrow().copy(id = name.removeSuffix(".json"))
        }
    }

    private fun read() =
        runCatching { json.decodeFromString<List<Recipe>>(file.readText()) }
            .getOrDefault(emptyList())

    suspend fun save(recipe: Recipe) = write { recipes ->
        recipes.upserted(recipe) { it.id == recipe.id }
    }

    suspend fun remove(id: String) = write { recipes -> recipes.filter { it.id != id } }

    suspend fun import(uri: Uri): Imported? {
        val text =
            context.readFrom(uri) { it.readBytes().decodeToString() } ?: return null
        val found = parseRecipes(text).getOrNull() ?: return null
        val added = found.filter { it.problems().isEmpty() }
            .map { it.copy(id = UUID.randomUUID().toString()) }
        write { recipes -> recipes + added }
        return Imported(added, found.size)
    }

    suspend fun export(uri: Uri) =
        context.writeTo(uri) { it.write(recipesText(_own.value).toByteArray()) }

    private suspend fun write(change: (List<Recipe>) -> List<Recipe>) = writing.withLock {
        withContext(Dispatchers.IO) {
            val next = change(_own.value)
            replaceFile(file) { it.writeText(json.encodeToString(next)) }
            _own.value = next
        }
    }
}

enum class Unreachable { Offline, Blocked, Down }

private val BLOCKED_CODES = setOf(403, 451)

fun unreachable(error: Throwable?) = when {
    error is HttpException && error.code in BLOCKED_CODES -> Unreachable.Blocked
    error is UnknownHostException || error is ConnectException -> Unreachable.Offline
    else -> Unreachable.Down
}
