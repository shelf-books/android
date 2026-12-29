// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okio.BufferedSource
import okio.buffer
import okio.gzip
import okio.source
import org.jsoup.Jsoup
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.IDN
import java.net.URI
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resumeWithException

private const val MAX_REDIRECTS = 20
private const val CALLS_PER_HOST = 5
private const val DOWNLOAD_READ_SECONDS = 120L
const val MAX_PAGE_BYTES = 5L * 1024 * 1024
private val GET_AFTER_REDIRECT = setOf(301, 302, 303)
private val REDIRECTS = GET_AFTER_REDIRECT + setOf(307, 308)

/** Other headers can hold secrets, so they do not follow a redirect to another host. */
private val PUBLIC_HEADERS = setOf("accept", "accept-encoding", "range", "user-agent")
private val URL_PARTS = Regex(
    """(?i)(https?://(?:[^/?#@\\]*@)?)([^/?#:@\\\[\]]+|\[[0-9a-f:.]+])""" +
        """((?::\d*)?(?:[/?][^#]*)?)(?:#.*)?""",
)
private val UNSAFE = Regex("""[^\x21-\x7E]+|["<>\\^`{|}\[\]]|%(?![0-9A-Fa-f]{2})""")
private val CHALLENGE = Regex(
    """(?:([\w-]+)\s+)?([\w-]+)\s*=\s*(?:"((?:\\.|[^"\\])*)"|([^\s,"]+))|([\w-]+)""",
)

/** Requests that wait for their answer, so that screenshots can wait for them. */
val pendingCalls = AtomicInteger()
private val limits = ConcurrentHashMap<String, Semaphore>()
private val jars = ConcurrentHashMap<String, Cookies>()
private val executor = Dispatchers.IO.asExecutor()

data class Request(
    val url: String,
    val method: String = "GET",
    val headers: Map<String, String> = emptyMap(),
    val session: String? = null,
    val cookies: Map<String, String> = emptyMap(),
    val extraCookies: Map<String, String> = emptyMap(),
    val chrome: Boolean = false,
    val verify: Boolean = true,
    val proxy: String? = null,
    val timeoutSeconds: Long? = 120,
    val readTimeoutSeconds: Long = 30,
    val body: ByteArray? = null,
    val redirects: Boolean = true,
) {
    fun header(name: String) =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

    fun with(name: String, value: String): Request {
        val others = headers.filterKeys { !it.equals(name, ignoreCase = true) }
        return copy(headers = others + (name to value))
    }

    fun posting(content: String, type: String, method: String = "POST") =
        copy(method = method, body = content.toByteArray()).with("Content-Type", type)
}

/** Closing never waits, because pages are also closed on the main thread. */
private class CallStream(private val connection: Connection) : InputStream() {
    private var isOver = false

    override fun read() = error("only read in blocks")

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val count = connection.body.read(buffer, offset, length)
        isOver = count < 0
        return count
    }

    // What was read to the end may be used again.
    override fun close() {
        if (!isOver) executor.execute(connection::stop)
    }
}

class Response(
    val request: Request,
    val url: String,
    val code: Int,
    val headers: List<Pair<String, String>>,
    val length: Long,
    val source: BufferedSource,
    val prior: Response? = null,
) : Closeable by source {
    val isSuccessful get() = code in 200..299
    val stream: InputStream get() = source.inputStream()

    fun headers(name: String) =
        headers.filter { it.first.equals(name, ignoreCase = true) }.map { it.second }

    fun header(name: String) = headers(name).lastOrNull()

    fun text(limit: Long = MAX_TEXT_BYTES) = stream.readAtMost(limit).decodeToString()

    fun challenges() = headers("WWW-Authenticate").flatMap(::parseChallenges)
}

data class AuthChallenge(val scheme: String, val parameters: Map<String, String>) {
    val realm get() = parameters["realm"]
}

internal fun parseChallenges(header: String): List<AuthChallenge> {
    val found = mutableListOf<AuthChallenge>()
    CHALLENGE.findAll(header).forEach { match ->
        val (scheme, name, quoted, plain, lone) = match.destructured
        if (lone.isNotEmpty()) found += AuthChallenge(lone, emptyMap())
        if (scheme.isNotEmpty()) found += AuthChallenge(scheme, emptyMap())
        val current = found.removeLastOrNull() ?: return@forEach
        val value = quoted.replace(Regex("""\\(.)"""), "$1").ifEmpty { plain }
        val added = if (name.isEmpty()) emptyMap() else mapOf(name.lowercase() to value)
        found += current.copy(parameters = current.parameters + added)
    }
    return found
}

fun basicAuthorization(username: String, password: String): String {
    val login = "$username:$password".toByteArray()
    return "Basic ${Base64.getEncoder().encodeToString(login)}"
}

/** The address as browsers read it: umlauts, spaces and other loose characters encoded. */
fun webAddress(url: String): String {
    val parts = URL_PARTS.matchEntire(url.trim()) ?: throw IOException("invalid URL $url")
    val (start, host, rest) = parts.destructured
    val name = runCatching { IDN.toASCII(host).lowercase() }
        .getOrElse { throw IOException("invalid URL $url", it) }
    return start + name + rest.replace(UNSAFE) { encode(it.value) }
}

fun hostOf(url: String) =
    URL_PARTS.matchEntire(url)?.groupValues?.get(2)?.lowercase().orEmpty()

fun resolved(base: String, link: String): String {
    if (URL_PARTS.matches(link)) return webAddress(link)
    val safe = link.trim().replace(UNSAFE) { encode(it.value) }
    // Java drops the path of the base when only the query changes.
    if (safe.startsWith("?")) return base.substringBefore('?') + safe
    return URI(base).resolve(safe).toString()
}

private fun origin(url: String) = URI(url).run { "$scheme://$rawAuthority" }

private fun pairs(cookies: Map<String, String>) =
    cookies.entries.joinToString("; ") { (name, value) -> "$name=$value" }

/** The own cookies of a request win over those of its session. */
private fun withCookies(request: Request): Request {
    val jar = request.session?.let { jars.getOrPut(it, ::Cookies) }
    val known = jar?.matching(request.url).orEmpty()
    request.cookies.filterKeys { it !in known }
        .forEach { (name, value) -> jar?.add(request.url, "$name=$value; Path=/") }
    val sent = jar?.matching(request.url).orEmpty() + request.extraCookies
    if (sent.isEmpty() || request.header("Cookie") != null) return request
    return request.with("Cookie", pairs(sent))
}

/**
 * [prepare] changes every request, also those after a redirect. [authenticate] answers
 * the status 401 with another request, or null to give up.
 */
class HttpClient(
    private val prepare: (Request) -> Request = { it },
    private val authenticate: suspend (Response) -> Request? = { null },
    private val isDownload: Boolean = false,
) {
    fun preparing(
        authenticate: suspend (Response) -> Request? = this.authenticate,
        change: (Request) -> Request,
    ) = HttpClient({ prepare(change(it)) }, authenticate, isDownload)

    fun forDownloads() = HttpClient(prepare, authenticate, isDownload = true)

    internal fun prepared(request: Request): Request {
        if (!isDownload) return prepare(request)
        val seconds = DOWNLOAD_READ_SECONDS
        return prepare(request.copy(timeoutSeconds = null, readTimeoutSeconds = seconds))
    }

    suspend fun send(request: Request): Response {
        var response = exchange(prepared(request), null)
        repeat(MAX_REDIRECTS) {
            val next = followUp(response) ?: return response
            response.close()
            response = exchange(prepared(next), response)
        }
        response.close()
        throw IOException("too many redirects from ${request.url}")
    }

    fun sendBlocking(request: Request) = runBlocking { send(request) }

    suspend fun fetch(url: String, change: Request.() -> Request = { this }): Response {
        val response = send(Request(url).change())
        if (response.isSuccessful) return response
        response.close()
        throw HttpException(response.code, response.url)
    }

    private suspend fun followUp(response: Response): Request? {
        val request = response.request
        if (response.code == 401) return authenticate(response)
        if (response.code in REDIRECTS && request.redirects) {
            return response.header("Location")?.let { request.redirected(response, it) }
        }
        return forwardedTo(response)?.let { request.redirected(response, it) }
    }

    private fun forwardedTo(response: Response): String? {
        if (!isDownload || "html" !in response.header("Content-Type").orEmpty()) {
            return null
        }
        val start = response.source.peek()
        start.request(MAX_PAGE_BYTES)
        val page = Jsoup.parse(start.buffer.readUtf8())
        val refresh = page.selectFirst("meta[http-equiv=refresh]")?.attr("content")
        return refresh?.substringAfter("url=", "")?.ifEmpty { null }
    }

    private fun Request.redirected(response: Response, location: String): Request {
        val target = resolved(response.url, location)
        val stays = origin(target) == origin(response.url)
        val kept = headers.filterKeys { stays || it.lowercase() in PUBLIC_HEADERS }
        val moved = copy(
            url = target,
            headers = kept,
            cookies = if (stays) cookies else emptyMap(),
            extraCookies = if (stays) extraCookies else emptyMap(),
        )
        val repeats =
            response.code !in GET_AFTER_REDIRECT || method in setOf("GET", "HEAD")
        return if (repeats) moved else moved.copy(method = "GET", body = null)
    }

    private suspend fun exchange(request: Request, prior: Response?): Response {
        if (!networkAllowed) throw OfflineException()
        val url = webAddress(request.url)
        val ready = request.copy(url = url)
        val limit = limits.getOrPut(hostOf(url)) { Semaphore(CALLS_PER_HOST) }
        pendingCalls.incrementAndGet()
        try {
            return limit.withPermit { call(ready, prior) }
        } finally {
            pendingCalls.decrementAndGet()
        }
    }

    private suspend fun call(request: Request, prior: Response?): Response =
        suspendCancellableCoroutine { continuation ->
            executor.execute {
                runCatching {
                    val connection = connection(withCookies(request))
                    continuation.invokeOnCancellation {
                        executor.execute(connection::stop)
                    }
                    connection.send()
                    answer(connection, request, prior)
                }.fold(
                    { continuation.resume(it) { _, late, _ -> late.close() } },
                    continuation::resumeWithException,
                )
            }
        }

    private fun answer(
        connection: Connection,
        request: Request,
        prior: Response?,
    ): Response {
        val headers = connection.headers
        fun all(name: String) =
            headers.filter { it.first.equals(name, ignoreCase = true) }.map { it.second }
        val jar = request.session?.let(jars::get)
        all("Set-Cookie").forEach { jar?.add(request.url, it) }
        val packing = all("Content-Encoding").lastOrNull()?.lowercase()
        val stream = CallStream(connection).source()
        // Chrome unpacks by itself, but leaves the header there.
        val isPacked = packing == "gzip" && connection is JavaConnection
        val source = if (isPacked) stream.gzip() else stream
        val length = all("Content-Length").lastOrNull()?.toLongOrNull()
        return Response(
            request,
            request.url,
            connection.code,
            headers,
            length.takeIf { packing == null || packing == "identity" } ?: -1,
            source.buffer(),
            prior,
        )
    }
}
