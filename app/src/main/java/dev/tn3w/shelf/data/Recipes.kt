// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import com.google.re2j.Pattern
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonTransformingSerializer
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.security.MessageDigest
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeSource

const val CHROME = "chrome"
const val AUTO_FORMAT = "auto"
const val FORM = "application/x-www-form-urlencoded"
private val PLACEHOLDER = Regex("""\{(\+?)(\w+)\}""")
private val URL_ATTRIBUTES = setOf("href", "src", "url", "action", "poster")
private val PROXY = Regex("""(http|socks5h?)://[^\s@/]+/?""")
private val EMPTY_METHODS = setOf("GET", "HEAD")
private val METHODS =
    EMPTY_METHODS + setOf("POST", "PUT", "PATCH", "DELETE", "OPTIONS")
private val HASHES = mapOf(
    "md5" to "MD5",
    "sha1" to "SHA-1",
    "sha256" to "SHA-256",
    "sha384" to "SHA-384",
    "sha512" to "SHA-512",
)
private const val NUMBER = "{number}"
private const val TRIES_PER_CHECK = 10_000
private val WORK_LIMIT = 1.minutes
private val recipeJson = Json { prettyPrint = true }

/** Work a server asks for: find the number that gives [text] a rare hash. */
@Serializable
data class ProofOfWork(
    val text: String,
    val hash: String = "sha256",
    val bits: String? = null,
    val zeros: String? = null,
    val digest: String? = null,
    val at: String = "0",
    val result: String = NUMBER,
)

/** One rule. The parts apply in the order they are listed here. */
@Serializable
data class Pick(
    val header: String? = null,
    val cookie: String? = null,
    val css: String? = null,
    val json: String? = null,
    val attr: String? = null,
    val unless: String? = null,
    val regex: String? = null,
    val default: String? = null,
    val pow: ProofOfWork? = null,
)

/** One request, with the names of `requests.request`. */
@Serializable
data class RecipeStep(
    val url: String,
    val method: String? = null,
    val params: Map<String, String> = emptyMap(),
    val headers: Map<String, String> = emptyMap(),
    val cookies: Map<String, String> = emptyMap(),
    val body: String? = null,
    val data: Map<String, String> = emptyMap(),
    val json: JsonElement? = null,
    @SerialName("allow_redirects") val allowRedirects: Boolean = true,
    val items: Pick? = null,
    val fields: Map<String, Pick> = emptyMap(),
)

/** An address alone stands for a request without anything else. */
private object AddressOrRequest :
    JsonTransformingSerializer<RecipeStep>(RecipeStep.serializer()) {
    override fun transformDeserialize(element: JsonElement) =
        if (element is JsonPrimitive) JsonObject(mapOf("url" to element)) else element

    override fun transformSerialize(element: JsonElement) =
        element.jsonObject.run { if (size == 1) getValue("url") else element }
}

/** A source of books, documented in `.github/SOURCES.md`. */
@Serializable
data class Recipe(
    val name: String,
    val about: Map<String, String> = emptyMap(),
    val impersonate: String? = null,
    val headers: Map<String, String> = emptyMap(),
    val cookies: Map<String, String> = emptyMap(),
    val params: Map<String, String> = emptyMap(),
    val auth: List<String>? = null,
    val proxy: String? = null,
    val verify: Boolean = true,
    val timeout: Long? = null,
    val start: List<RecipeStep> = emptyList(),
    val search: RecipeStep,
    val steps: List<RecipeStep> = emptyList(),
    @Serializable(AddressOrRequest::class) val download: RecipeStep,
    val cover: String = "",
    val format: String = "epub",
    val languages: Set<String> = emptySet(),
    val id: String = "",
) {
    val isAudio
        get() = format in AUDIO_EXTENSIONS
    val mayHoldSecrets
        get() = headers.isNotEmpty() || cookies.isNotEmpty() || params.isNotEmpty() ||
            auth != null || proxy != null || start.isNotEmpty()
}

val STARTER_RECIPE = Recipe(
    name = "Project Gutenberg (HTML)",
    search = RecipeStep(
        url = "https://www.gutenberg.org/ebooks/search/?query={query}",
        items = Pick(css = "li.booklink"),
        fields = mapOf(
            "title" to Pick(css = ".title"),
            "author" to Pick(css = ".subtitle"),
            "cover" to Pick(css = "img.cover-thumb", attr = "src"),
            "page" to Pick(css = "a.link", attr = "href"),
        ),
    ),
    steps = listOf(
        RecipeStep(
            url = "{+page}",
            fields = mapOf("file" to Pick(css = "a[href$=.epub3.images]", attr = "href")),
        ),
    ),
    download = RecipeStep("{+file}"),
)

fun parseRecipe(text: String) = runCatching { recipeJson.decodeFromString<Recipe>(text) }

fun parseRecipes(text: String) = runCatching {
    val element = recipeJson.parseToJsonElement(text)
    if (element is JsonArray) {
        recipeJson.decodeFromJsonElement<List<Recipe>>(element)
    } else {
        listOf(recipeJson.decodeFromJsonElement<Recipe>(element))
    }
}

fun Recipe.toText() = recipeJson.encodeToString(copy(id = ""))

fun recipesText(recipes: List<Recipe>) =
    recipeJson.encodeToString(recipes.map { it.copy(id = "") })

private fun JsonElement.strings(): List<String> = when (this) {
    is JsonObject -> values.flatMap { it.strings() }
    is JsonArray -> flatMap { it.strings() }
    is JsonPrimitive -> listOfNotNull(content.takeIf { isString })
}

private fun JsonElement.filled(variables: Map<String, String>): JsonElement =
    when (this) {
        is JsonObject -> JsonObject(mapValues { it.value.filled(variables) })
        is JsonArray -> JsonArray(map { it.filled(variables) })
        is JsonPrimitive if isString -> JsonPrimitive(fill(content, variables))
        else -> this
    }

fun RecipeStep.templates() = listOfNotNull(url, body) + params.values + headers.values +
    cookies.values + data.values + json?.strings().orEmpty()

internal fun RecipeStep.request(variables: Map<String, String>, base: String?): Request {
    fun filled(values: Map<String, String>) =
        values.mapValues { fill(it.value, variables) }
    val link = expand(url, variables)
    val target = if (base == null) webAddress(link) else resolved(base, link)
    val request =
        Request(withParameters(target, filled(params)), redirects = allowRedirects)
    val posted = when {
        json != null ->
            request.posting(json.filled(variables).toString(), "application/json")

        data.isNotEmpty() -> request.posting(formEncoded(filled(data)), FORM)

        body != null -> request.posting(expand(body, variables), FORM)

        else -> request
    }
    return filled(headers).entries
        .fold(posted) { changed, (name, value) -> changed.with(name, value) }
        .copy(
            method = method?.uppercase() ?: posted.method,
            extraCookies = filled(cookies),
        )
}

fun formEncoded(values: Map<String, String>) =
    values.entries.joinToString("&") { (name, value) ->
        "${encode(name)}=${encode(value)}"
    }

/** Replaces parameters the address has already, as after a redirect. */
internal fun withParameters(url: String, values: Map<String, String>): String {
    if (values.isEmpty()) return url
    val names = values.keys.map(::encode)
    val kept = url.substringAfter('?', "").split('&')
        .filter { it.isNotEmpty() && it.substringBefore('=') !in names }
    return url.substringBefore('?') + "?" + (kept + formEncoded(values)).joinToString("&")
}

internal fun encode(text: String) = URLEncoder.encode(text, "UTF-8").replace("+", "%20")

internal class Scope(
    val base: String,
    private val text: String? = null,
    private val response: Response? = null,
    private val element: Element? = null,
    private val node: JsonElement? = null,
) {
    private val source by lazy {
        text ?: element?.outerHtml() ?: (node as? JsonPrimitive)?.content
            ?: node.toString()
    }
    private val document by lazy { element ?: Jsoup.parse(source, base, parser()) }
    private val root by lazy { node ?: json.parseToJsonElement(source) }

    /** Set if the page came with an error, which counts only if a rule finds nothing. */
    val error = response?.takeUnless {
        it.isSuccessful || (!it.request.redirects && it.code < 400)
    }?.let { HttpException(it.code, it.url) }

    /** Pages of errors are often no JSON, and then the error says more. */
    inline fun <T> read(pick: () -> T) = try {
        pick()
    } catch (failure: SerializationException) {
        throw error ?: failure
    }

    val value
        get() = element?.text() ?: (node as? JsonPrimitive)?.content ?: source

    fun select(css: String) = document.select(css).map { Scope(base, element = it) }

    fun at(path: String): List<Scope> {
        val found = path.split('.').filter { it.isNotEmpty() }
            .fold<String, JsonElement?>(root) { current, key -> current.child(key) }
            ?: return emptyList()
        val nodes = if (found is JsonArray) found.toList() else listOf(found)
        return nodes.map { Scope(base, node = it) }
    }

    fun attribute(name: String): Scope {
        val absolute = element?.takeIf { name in URL_ATTRIBUTES }?.absUrl(name).orEmpty()
        return Scope(base, absolute.ifEmpty { element?.attr(name).orEmpty() })
    }

    fun headers(name: String) = response?.headers(name).orEmpty().map { Scope(base, it) }

    fun cookies(name: String) = generateSequence(response) { it.prior }
        .flatMap { it.headers("Set-Cookie") }
        .filter { it.substringBefore('=').trim() == name }
        .map { Scope(base, it.substringAfter('=').substringBefore(';')) }
        .toList()

    fun contains(pattern: String) = Pattern.compile(pattern).matcher(source).find()

    fun match(pattern: String): List<Scope> {
        val matcher = Pattern.compile(pattern).matcher(source)
        val group = minOf(matcher.groupCount(), 1)
        val texts = buildList {
            while (matcher.find()) add(matcher.group(group).orEmpty())
        }
        if (element == null) return texts.map { Scope(base, it) }
        return texts.map { Scope(base, Parser.unescapeEntities(it, false)) }
    }

    private fun parser(): Parser {
        val xml = source.trimStart().startsWith("<?xml")
        return if (xml) Parser.xmlParser() else Parser.htmlParser()
    }
}

private fun JsonElement?.child(key: String) = when (this) {
    is JsonObject -> this[key]
    is JsonArray -> key.toIntOrNull()?.let(::getOrNull)
    else -> null
}

internal fun Pick.all(scope: Scope): List<Scope> {
    var scopes = when {
        header != null -> scope.headers(header)
        cookie != null -> scope.cookies(cookie)
        else -> listOf(scope)
    }
    css?.let { selector -> scopes = scopes.flatMap { it.select(selector) } }
    json?.let { path -> scopes = scopes.flatMap { it.at(path) } }
    attr?.let { name -> scopes = scopes.map { it.attribute(name) } }
    unless?.let { pattern -> scopes = scopes.filterNot { it.contains(pattern) } }
    regex?.let { pattern -> scopes = scopes.flatMap { it.match(pattern) } }
    return scopes
}

private fun Pick.first(scope: Scope) =
    all(scope).firstOrNull()?.value?.trim()?.ifEmpty { null } ?: default

internal suspend fun Map<String, Pick>.extract(
    scope: Scope,
    variables: Map<String, String>,
) = entries.fold(emptyMap<String, String>()) { found, (name, pick) ->
    val value =
        if (pick.pow == null) pick.first(scope) else pick.pow.solve(variables + found)
    if (value == null) found else found + (name to value)
}

private fun ProofOfWork.templates() = listOfNotNull(text, bits, zeros, digest, at, result)

private fun count(text: String) =
    if (text.startsWith("0x")) text.drop(2).toInt(16) else text.toInt()

/** Null if a variable is missing. */
internal suspend fun ProofOfWork.solve(variables: Map<String, String>): String? {
    val names = templates().flatMap(::placeholders) - setOf("number", "hash")
    if (!variables.keys.containsAll(names)) return null
    fun filled(template: String) = fill(template, variables)
    val start = count(filled(at))
    val zeroBits = bits?.let { count(filled(it)) } ?: zeros?.let { count(filled(it)) * 4 }
    val wanted = digest?.let { filled(it).lowercase() }
    val hasher = MessageDigest.getInstance(HASHES.getValue(hash))
    val length = zeroBits?.let { (it + 7) / 8 } ?: ((wanted.orEmpty().length + 1) / 2)
    require(start >= 0 && length <= hasher.digestLength - start) { "impossible work" }

    fun isFound(hash: ByteArray) = if (zeroBits == null) {
        hash.toHexString(start, start + length).startsWith(wanted.orEmpty())
    } else {
        hash.zeroBits(start) >= zeroBits
    }

    val parts = text.split(NUMBER).map(::filled)
    val began = TimeSource.Monotonic.markNow()
    for (number in generateSequence(0L) { it + 1 }) {
        val found = hasher.digest(parts.joinToString("$number").toByteArray())
        if (isFound(found)) {
            val solved = mapOf("number" to "$number", "hash" to found.toHexString())
            return fill(result, variables + solved)
        }
        if (number % TRIES_PER_CHECK != 0L) continue
        currentCoroutineContext().ensureActive()
        if (began.elapsedNow() > WORK_LIMIT) break
    }
    throw IOException("the proof of work takes too long")
}

private fun ByteArray.zeroBits(start: Int): Int {
    val first = (start..lastIndex).firstOrNull { this[it] != 0.toByte() } ?: size
    val rest = if (first == size) 0 else this[first].countLeadingZeroBits()
    return (first - start) * 8 + rest
}

internal fun expand(template: String, variables: Map<String, String>) =
    PLACEHOLDER.replace(template) { match ->
        val (raw, name) = match.destructured
        val value = requireNotNull(variables[name]) { "unknown variable {$name}" }
        if (raw.isEmpty()) encode(value) else value
    }

/** For places that need no encoding: the value as it is. */
private fun fill(template: String, variables: Map<String, String>) =
    PLACEHOLDER.replace(template) { variables.getValue(it.groupValues[2]) }

internal fun placeholders(template: String) =
    PLACEHOLDER.findAll(template).map { it.groupValues[2] }.toList()

fun Recipe.problems(): List<String> = buildList {
    if (name.isBlank()) add("name is empty")
    if (search.items == null) add("search needs items")
    if ("title" !in search.fields) add("search needs a title field")
    if (!isAudio && format != AUTO_FORMAT && format !in READABLE_EXTENSIONS) {
        add("format $format cannot be read")
    }
    if (isAudio && steps.none { "recording" in it.fields }) {
        add("audio needs a recording field")
    }
    if (impersonate != null && impersonate != CHROME) {
        add("impersonate knows only \"$CHROME\"")
    }
    if (auth != null && auth.size != 2) add("auth needs a username and a password")
    if (proxy != null && !PROXY.matches(proxy)) add("invalid proxy $proxy")
    if (timeout != null && timeout <= 0) add("timeout must be positive")
    var known = QUERY_VARIABLES
    val all = start + search + steps
    all.forEachIndexed { index, step ->
        val isFirst = index == 0 || step === search
        addAll(step.problems(known, isFirst))
        known = known + step.fields.keys
    }
    addAll(download.problems(known, isFirst = false))
    val sent = download.copy(items = null, fields = emptyMap(), allowRedirects = true)
    if (download != sent) add("download cannot have items, fields or allow_redirects")
    if (isAudio && download != RecipeStep(download.url)) {
        add("the download of audio can only be an address")
    }
    if (cover.isNotEmpty()) templateProblem(cover, known, url = true)?.let(::add)
}

private fun RecipeStep.problems(known: Set<String>, isFirst: Boolean) = buildList {
    templateProblem(url, known, url = true, absolute = isFirst)?.let(::add)
    (templates() - url).mapNotNull { templateProblem(it, known, url = false) }
        .forEach(::add)
    (fields.values + listOfNotNull(items)).mapNotNull { it.problem() }.forEach(::add)
    if (items?.pow != null) add("items cannot use pow")
    fields.entries.fold(known) { above, (name, pick) ->
        pick.pow?.problem(above)?.let(::add)
        above + name
    }
    val contents = listOf(body != null, data.isNotEmpty(), json != null)
    if (contents.count { it } > 1) add("a step has only one of body, data and json")
    val verb = method?.uppercase() ?: return@buildList
    if (verb !in METHODS) add("method knows only ${METHODS.joinToString()}")
    if (verb in EMPTY_METHODS && contents.any { it }) add("$verb cannot send content")
}

private fun ProofOfWork.problem(known: Set<String>): String? {
    if (hash !in HASHES) return "pow knows only the hashes ${HASHES.keys.joinToString()}"
    if (NUMBER !in text) return "the text of pow needs $NUMBER"
    if (listOfNotNull(bits, zeros, digest).size != 1) {
        return "pow needs one of bits, zeros and digest"
    }
    val before = (templates() - text - result + text.replace(NUMBER, ""))
        .firstNotNullOfOrNull { templateProblem(it, known, url = false) }
    return before ?: templateProblem(result, known + setOf("number", "hash"), url = false)
}

private fun templateProblem(
    template: String,
    known: Set<String>,
    url: Boolean,
    absolute: Boolean = false,
): String? {
    val unknown = placeholders(template).firstOrNull { it !in known }
    if (unknown != null) return "unknown variable {$unknown} in $template"
    if (!url || template.startsWith("{+")) return null
    val sample = runCatching { URI(expand(template, known.associateWith { "x" })) }
        .getOrNull() ?: return "invalid URL $template"
    if (sample.isAbsolute || !absolute) return null
    return "$template must be an absolute URL"
}

val Pick.isEmpty
    get() = listOfNotNull(css, json, attr, regex, header, cookie, pow).isEmpty()

fun firstLine(error: Throwable) =
    error.message?.lineSequence()?.firstOrNull().orEmpty().take(200)

private fun Pick.problem(): String? {
    if (isEmpty) return "empty rule"
    val error = runCatching {
        css?.let { Jsoup.parse("").select(it) }
        listOfNotNull(unless, regex).forEach(Pattern::compile)
    }.exceptionOrNull() ?: return null
    return "invalid rule: ${firstLine(error)}"
}
