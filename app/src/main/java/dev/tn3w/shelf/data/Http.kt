// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.Json
import okio.BufferedSource
import okio.buffer
import okio.source
import org.jsoup.Jsoup
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.IDN
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.URI
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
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
private val requestJson = Json { encodeDefaults = true }

/** Requests that wait for their answer, so that screenshots can wait for them. */
val pendingCalls = AtomicInteger()
private val calls = AtomicLong()
private val limits = ConcurrentHashMap<String, Semaphore>()
private val executor = Dispatchers.IO.asExecutor()

@Serializable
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
    @Transient val body: ByteArray? = null,
    @Transient val redirects: Boolean = true,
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

@Serializable
private class Head(
    val url: String,
    val code: Int,
    val headers: List<List<String>>,
    val length: Long?,
)

private class CallStream(private val call: Long) : InputStream() {
    override fun read(): Int {
        val single = ByteArray(1)
        return if (read(single, 0, 1) < 0) -1 else single[0].toInt() and 0xFF
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int) =
        if (length == 0) 0 else NativeHttp.read(call, buffer, offset, length)

    override fun close() = NativeHttp.close(call)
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

private fun systemProxy(url: String): String? {
    val proxies = ProxySelector.getDefault()?.select(URI(url)).orEmpty()
    val proxy = proxies.firstOrNull { it.type() != Proxy.Type.DIRECT } ?: return null
    val address = proxy.address() as InetSocketAddress
    val scheme = if (proxy.type() == Proxy.Type.SOCKS) "socks5h" else "http"
    return "$scheme://${address.hostString}:${address.port}"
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

    private suspend fun call(request: Request, prior: Response?): Response {
        val call = calls.incrementAndGet()
        return suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { NativeHttp.close(call) }
            executor.execute {
                runCatching { answer(call, request, prior) }.fold(
                    { continuation.resume(it) { _, late, _ -> late.close() } },
                    continuation::resumeWithException,
                )
            }
        }
    }

    private fun answer(call: Long, request: Request, prior: Response?): Response {
        val proxied = request.copy(proxy = request.proxy ?: systemProxy(request.url))
        val text = requestJson.encodeToString(proxied)
        val head =
            json.decodeFromString<Head>(NativeHttp.send(call, text, request.body))
        val headers = head.headers.map { (name, value) -> name to value }
        val source = CallStream(call).source().buffer()
        val length = head.length ?: -1
        return Response(request, head.url, head.code, headers, length, source, prior)
    }
}
