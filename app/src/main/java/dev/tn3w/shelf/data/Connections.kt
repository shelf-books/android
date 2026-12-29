// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import android.annotation.SuppressLint
import android.content.Context
import android.net.http.HttpEngine
import android.net.http.NetworkException
import android.net.http.UploadDataProvider
import android.net.http.UploadDataSink
import android.net.http.UrlRequest
import android.net.http.UrlResponseInfo
import android.os.Build
import androidx.annotation.RequiresApi
import java.io.IOException
import java.io.InputStream
import java.net.ConnectException
import java.net.HttpCookie
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.net.UnknownHostException
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.X509TrustManager

private const val CONNECT_MILLIS = 15_000
private const val CHROME_VERSION = 148
private const val BUFFER = 64 * 1024
private const val HTTP_PORT = 80
private const val SOCKS_PORT = 1080
private val BRAND_MARKS = listOf(" ", "(", ":", "-", ".", "/", ")", ";", "=", "?", "_")
private val BRAND_VERSIONS = listOf(8, 99, 24)
private val BRAND_ORDERS = listOf("012", "021", "102", "120", "201", "210")

/** One answer. Everything here waits, except [stop], which ends it from any thread. */
internal interface Connection {
    val code: Int
    val headers: List<Pair<String, String>>
    val body: InputStream

    fun send()

    fun stop()
}

internal fun connection(request: Request): Connection {
    val isNew = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
    val isPlain = request.verify && request.proxy == null
    if (request.chrome && isNew && isPlain) return ChromeConnection(request)
    return JavaConnection(request)
}

/** Time left for a request, and for the next bytes of it. */
private class Patience(private val request: Request) {
    private val start = System.nanoTime()

    fun millis(): Long {
        val wait = TimeUnit.SECONDS.toMillis(request.readTimeoutSeconds)
        val whole = request.timeoutSeconds ?: return wait
        val passed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
        val rest = TimeUnit.SECONDS.toMillis(whole) - passed
        if (rest <= 0) throw SocketTimeoutException("timeout")
        return minOf(wait, rest)
    }
}

/** The cookies of one session. The one of Java drops those for another path. */
internal class Cookies {
    private class Kept(val cookie: HttpCookie, val isShared: Boolean) {
        fun fits(host: String, path: String, isSecure: Boolean): Boolean {
            val fitsHost = host == cookie.domain ||
                (isShared && host.endsWith(".${cookie.domain}"))
            val folder = cookie.path.removeSuffix("/")
            val fitsPath = path == folder || path.startsWith("$folder/")
            return fitsHost && fitsPath && (isSecure || !cookie.secure)
        }
    }

    private val kept = LinkedHashMap<Triple<String, String, String>, Kept>()

    @Synchronized
    fun matching(url: String): Map<String, String> {
        val path = URI(url).rawPath.orEmpty().ifEmpty { "/" }
        kept.values.removeAll { it.cookie.hasExpired() }
        return kept.values
            .filter { it.fits(hostOf(url), path, url.startsWith("https:")) }
            .sortedBy { it.cookie.path.length }
            .associate { it.cookie.name to it.cookie.value }
    }

    @Synchronized
    fun add(url: String, line: String) {
        val cookie = runCatching { HttpCookie.parse("Set-Cookie: $line").first() }
            .getOrElse { return }
        val host = hostOf(url)
        val domain = cookie.domain?.removePrefix(".")?.lowercase().orEmpty()
        val isShared = '.' in domain && host.endsWith(".$domain")
        if (domain.isNotEmpty() && domain != host && !isShared) return
        cookie.domain = if (isShared) domain else host
        // Java removes quotes that belong to the value.
        cookie.value = line.substringBefore(';').substringAfter('=').trim()
        if (cookie.path?.startsWith("/") != true) {
            val folder = URI(url).rawPath.orEmpty().substringBeforeLast('/', "")
            cookie.path = folder.ifEmpty { "/" }
        }
        val key = Triple(cookie.name, cookie.domain, cookie.path)
        kept.remove(key)
        if (!cookie.hasExpired()) kept[key] = Kept(cookie, domain.isNotEmpty())
    }
}

internal class JavaConnection(private val request: Request) : Connection {
    private val patience = Patience(request)
    private val connection = open()
    override val code get() = connection.responseCode
    override val headers
        get() = generateSequence(0) { it + 1 }
            .map { connection.getHeaderFieldKey(it) to connection.getHeaderField(it) }
            .takeWhile { (_, value) -> value != null }
            .mapNotNull { (name, value) -> name?.let { it to value } }
            .toList()
    override val body: InputStream by lazy { Body() }

    private fun open(): HttpURLConnection {
        val url = URL(request.url)
        val proxy = request.proxy?.let(::proxyOf)
        val opened = if (proxy ==
            null
        ) {
            url.openConnection()
        } else {
            url.openConnection(proxy)
        }
        if (!request.verify && opened is HttpsURLConnection) trustAnyone(opened)
        return opened as HttpURLConnection
    }

    override fun send() {
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        connection.requestMethod = request.method
        connection.connectTimeout = minOf(CONNECT_MILLIS, patience.millis().toInt())
        connection.readTimeout = patience.millis().toInt()
        val shown = if (request.chrome) chromeHeaders(CHROME_VERSION) else emptyList()
        val names = request.headers.keys.map { it.lowercase() }
        val headers = shown.filter { (name, _) -> name.lowercase() !in names } +
            request.headers.toList()
        headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
        if (request.header("Accept-Encoding") == null) {
            // Android unpacks by itself only what it asked for, so ask for it here.
            val packed = if (request.header("Range") == null) "gzip" else "identity"
            connection.setRequestProperty("Accept-Encoding", packed)
        }
        request.body?.let { content ->
            connection.doOutput = true
            connection.outputStream.use { it.write(content) }
        }
        if (connection.responseCode < 0) throw IOException("invalid answer")
    }

    override fun stop() = connection.disconnect()

    private inner class Body : InputStream() {
        private val input = when {
            code < HttpURLConnection.HTTP_BAD_REQUEST -> connection.inputStream
            else -> connection.errorStream ?: byteArrayOf().inputStream()
        }

        override fun read() = readByte(this)

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            connection.readTimeout = patience.millis().toInt()
            return input.read(buffer, offset, length)
        }
    }
}

private fun readByte(stream: InputStream): Int {
    val single = ByteArray(1)
    return if (stream.read(single, 0, 1) < 0) -1 else single[0].toInt() and 0xFF
}

private fun proxyOf(address: String): Proxy {
    val uri = URI(address)
    val isSocks = uri.scheme.startsWith("socks")
    val port = uri.port.takeIf { it > 0 } ?: if (isSocks) SOCKS_PORT else HTTP_PORT
    val type = if (isSocks) Proxy.Type.SOCKS else Proxy.Type.HTTP
    return Proxy(type, InetSocketAddress(uri.host, port))
}

/** For servers at home with a certificate of their own, only if the source says so. */
@SuppressLint("BadHostnameVerifier")
private fun trustAnyone(connection: HttpsURLConnection) {
    connection.sslSocketFactory = trustingSockets
    connection.setHostnameVerifier { _, _ -> true }
}

private val trustingSockets by lazy {
    @SuppressLint("CustomX509TrustManager", "TrustAllX509TrustManager")
    val anyone = object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<X509Certificate>, type: String) =
            Unit

        override fun checkServerTrusted(chain: Array<X509Certificate>, type: String) =
            Unit

        override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
    }
    val context = SSLContext.getInstance("TLS")
    context.init(null, arrayOf(anyone), SecureRandom())
    context.socketFactory
}

/** Chrome adds a made-up brand that changes with its version, as in its source code. */
internal fun chromeBrands(version: Int): String {
    val marks = List(2) { BRAND_MARKS[(version + it) % BRAND_MARKS.size] }
    val fake = "Not${marks[0]}A${marks[1]}Brand" to BRAND_VERSIONS[version % 3]
    val brands = listOf(fake, "Chromium" to version, "Google Chrome" to version)
    val order = BRAND_ORDERS[version % BRAND_ORDERS.size].map { it.digitToInt() }
    return brands.indices.sortedBy { order[it] }
        .joinToString { "\"${brands[it].first}\";v=\"${brands[it].second}\"" }
}

/** Chrome on a Mac opening a page, in its order. */
private fun chromeHeaders(version: Int) = listOf(
    "sec-ch-ua" to chromeBrands(version),
    "sec-ch-ua-mobile" to "?0",
    "sec-ch-ua-platform" to "\"macOS\"",
    "Upgrade-Insecure-Requests" to "1",
    "User-Agent" to "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) " +
        "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/$version.0.0.0 Safari/537.36",
    "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif," +
        "image/webp,image/apng,*/*;q=0.8,application/signed-exchange;v=b3;q=0.7",
    "Sec-Fetch-Site" to "none",
    "Sec-Fetch-Mode" to "navigate",
    "Sec-Fetch-User" to "?1",
    "Sec-Fetch-Dest" to "document",
    "Accept-Language" to "en-US,en;q=0.9",
)

internal lateinit var networkContext: Context

@get:RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
private val chromeEngine by lazy {
    HttpEngine.Builder(networkContext).setEnableQuic(false).setEnableBrotli(true).build()
}

@get:RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
private val engineVersion by lazy {
    val number = Regex("""\d+""").find(HttpEngine.getVersionString())
    number?.value?.toInt() ?: CHROME_VERSION
}

/** Uses the network library of Chrome that is part of Android. */
@RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
private class ChromeConnection(request: Request) :
    UrlRequest.Callback,
    Connection {
    private val patience = Patience(request)
    private val steps = LinkedBlockingQueue<Result<Boolean>>()
    private lateinit var info: UrlResponseInfo
    private val exchange = exchange(request)
    override val code get() = info.httpStatusCode
    override val headers get() = info.headers.asList.map { it.key to it.value }
    override val body = Body()

    private fun exchange(request: Request): UrlRequest {
        val direct = Executor(Runnable::run)
        val builder = chromeEngine.newUrlRequestBuilder(request.url, direct, this)
            .setHttpMethod(request.method)
            .setPriority(UrlRequest.REQUEST_PRIORITY_HIGHEST)
            .setCacheDisabled(true)
            .setDirectExecutorAllowed(true)
        val names = request.headers.keys.map { it.lowercase() }
        chromeHeaders(engineVersion)
            .filter { (name, _) -> name.lowercase() !in names }
            .plus(request.headers.toList())
            .forEach { (name, value) -> builder.addHeader(name, value) }
        request.body?.let { builder.setUploadDataProvider(Upload(it), direct) }
        return builder.build()
    }

    override fun send() {
        exchange.start()
        next()
    }

    override fun stop() = exchange.cancel()

    private fun next(): Boolean {
        val step = steps.poll(patience.millis(), TimeUnit.MILLISECONDS)
        if (step != null) return step.getOrThrow()
        stop()
        throw SocketTimeoutException("timeout")
    }

    override fun onRedirectReceived(
        request: UrlRequest,
        info: UrlResponseInfo,
        location: String,
    ) {
        this.info = info
        body.isOver = true
        steps += Result.success(true)
        request.cancel()
    }

    override fun onResponseStarted(request: UrlRequest, info: UrlResponseInfo) {
        this.info = info
        steps += Result.success(true)
    }

    override fun onReadCompleted(
        request: UrlRequest,
        info: UrlResponseInfo,
        buffer: ByteBuffer,
    ) {
        steps += Result.success(true)
    }

    override fun onSucceeded(request: UrlRequest, info: UrlResponseInfo) {
        steps += Result.success(false)
    }

    override fun onFailed(
        request: UrlRequest,
        info: UrlResponseInfo?,
        error: android.net.http.HttpException,
    ) {
        steps += Result.failure(javaError(error))
    }

    override fun onCanceled(request: UrlRequest, info: UrlResponseInfo?) {
        steps += Result.failure(IOException("closed"))
    }

    inner class Body : InputStream() {
        private val buffer = ByteBuffer.allocateDirect(BUFFER).limit(0) as ByteBuffer

        @Volatile var isOver = false

        override fun read() = readByte(this)

        override fun read(target: ByteArray, offset: Int, length: Int): Int {
            while (!buffer.hasRemaining() && !isOver) {
                buffer.clear()
                exchange.read(buffer)
                isOver = !next()
                buffer.flip()
            }
            if (!buffer.hasRemaining()) return -1
            val count = minOf(length, buffer.remaining())
            buffer.get(target, offset, count)
            return count
        }
    }
}

@RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
private class Upload(content: ByteArray) : UploadDataProvider() {
    private val content = ByteBuffer.wrap(content)

    override fun getLength() = content.capacity().toLong()

    override fun read(sink: UploadDataSink, buffer: ByteBuffer) {
        val count = minOf(buffer.remaining(), content.remaining())
        buffer.put(content.slice().limit(count) as ByteBuffer)
        content.position(content.position() + count)
        sink.onReadSucceeded(false)
    }

    override fun rewind(sink: UploadDataSink) {
        content.rewind()
        sink.onRewindSucceeded()
    }
}

/** The app tells errors apart by the types of Java. */
@RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
private fun javaError(error: Exception): IOException {
    val text = error.message.orEmpty()
    val code = (error as? NetworkException)?.errorCode
    val translated = when {
        "ERR_CERT" in text || "ERR_SSL" in text -> SSLException(text)

        code == NetworkException.ERROR_HOSTNAME_NOT_RESOLVED -> UnknownHostException(text)

        code == NetworkException.ERROR_TIMED_OUT -> SocketTimeoutException(text)

        code == NetworkException.ERROR_INTERNET_DISCONNECTED ||
            code == NetworkException.ERROR_ADDRESS_UNREACHABLE ||
            code == NetworkException.ERROR_CONNECTION_TIMED_OUT ||
            code == NetworkException.ERROR_CONNECTION_REFUSED -> ConnectException(text)

        else -> IOException(text)
    }
    return translated.apply { initCause(error) }
}
