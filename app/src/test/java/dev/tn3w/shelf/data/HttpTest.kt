// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.KeyStore
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException

class HttpTest {
    @get:Rule
    val server = LocalServer()

    @get:Rule
    val folder = TemporaryFolder()

    private fun textOf(request: Request) = http.sendBlocking(request).use { it.text() }

    @Test
    fun addressesAreReadLikeInBrowsers() {
        val addresses = mapOf(
            "http://Bücher.example/a" to "http://xn--bcher-kva.example/a",
            "https://a.example/x y[1]#z" to "https://a.example/x%20y%5B1%5D",
            "http://my_nas:8080/?q=100%" to "http://my_nas:8080/?q=100%25",
        )
        addresses.forEach { (typed, read) -> assertEquals(read, webAddress(typed)) }
        assertEquals("my_nas", hostOf("http://mara@my_nas:8080/"))
        assertEquals("http://a.example/b?p=2", resolved("http://a.example/b?p=1", "?p=2"))
        val bad = listOf("ftp://a.example", "a.example", "http://", "http://a.b\\@evil")
        bad.forEach { assertThrows(it, IOException::class.java) { webAddress(it) } }
    }

    @Test
    fun challengesAreSplit() {
        val header = "Digest realm=\"a, \\\"b\\\"\", qop=auth, Basic realm=Hut, Negotiate"
        val expected = listOf(
            AuthChallenge("Digest", mapOf("realm" to "a, \"b\"", "qop" to "auth")),
            AuthChallenge("Basic", mapOf("realm" to "Hut")),
            AuthChallenge("Negotiate", emptyMap()),
        )
        assertEquals(expected, parseChallenges(header))
    }

    @Test
    fun redirectsKeepTheBodyOnlyWhenTheyShould() {
        server.on("/moved") { it.reply(302, "", "Location" to "/echo") }
        server.on("/kept") { it.reply(307, "", "Location" to "/echo") }
        server.on("/echo") {
            it.reply(200, it.requestMethod + it.requestBody.readBytes().decodeToString())
        }
        val post = Request("${server.url}/moved").posting("salt", "text/plain")
        assertEquals("GET", textOf(post))
        assertEquals("POSTsalt", textOf(post.copy(url = "${server.url}/kept")))
    }

    @Test
    fun secretHeadersStayOnTheirHost() {
        val seen = mutableListOf<String?>()
        server.on("/away") {
            it.reply(302, "", "Location" to "http://localhost:${server.port}/end")
        }
        server.on("/end") { exchange ->
            seen += exchange.requestHeaders.getFirst("X-Auth-Key")
            seen += exchange.requestHeaders.getFirst("Accept")
            exchange.reply(200, "end")
        }
        val headers = mapOf("x-auth-key" to "secret", "Accept" to "text/plain")
        textOf(Request("${server.url}/away", headers = headers))
        assertEquals(listOf(null, "text/plain"), seen)
    }

    @Test
    fun endlessRedirectsFail() {
        server.on("/loop") { it.reply(302, "", "Location" to "/loop") }
        val error = assertThrows(IOException::class.java) {
            textOf(Request("${server.url}/loop"))
        }
        assertTrue("too many redirects" in error.message.orEmpty())
    }

    @Test
    fun compressedAnswersAreUnpacked() {
        val packed = ByteArrayOutputStream()
        GZIPOutputStream(packed).use { it.write("tide".repeat(50_000).toByteArray()) }
        server.on("/packed") {
            it.responseHeaders.add("Content-Encoding", "gzip")
            it.sendResponseHeaders(200, packed.size().toLong())
            it.responseBody.use(packed::writeTo)
        }
        assertEquals(200_000, textOf(Request("${server.url}/packed")).length)
    }

    @Test
    fun failuresKeepTheirJavaTypes() {
        networkAllowed = true
        assertThrows(ConnectException::class.java) {
            textOf(Request("http://127.0.0.1:1/"))
        }
        assertThrows(UnknownHostException::class.java) {
            textOf(Request("http://nobody.invalid/"))
        }
    }

    @Test
    fun sessionsKeepTheirCookies() {
        server.on("/login") { it.reply(302, "", "Location" to "/api/me") }
        server.on("/api/me") {
            it.reply(200, it.requestHeaders.getFirst("Cookie").orEmpty())
        }
        val login = Request(
            "${server.url}/login",
            session = "crew",
            cookies = mapOf("layout" to "list"),
            extraCookies = mapOf("pass" to "42"),
        )
        assertEquals("layout=list; pass=42", textOf(login))
        val later = Request("${server.url}/api/me", session = "crew")
        assertEquals("layout=list", textOf(later))
        assertEquals("", textOf(later.copy(session = "guests")))
    }

    @Test
    fun cookiesGoWhereTheyBelong() {
        val cookies = Cookies()
        val login = "https://books.example/login"
        cookies.add(login, "id=\"a=b\"; Path=/api; Secure; HttpOnly")
        cookies.add(login, "wide=1; Domain=.example.org")
        cookies.add("https://a.books.example/", "wide=2; Domain=books.example; Path=/")
        cookies.add(login, "short=1; Max-Age=0")
        cookies.add(login, "old=1; Expires=Thu, 01 Jan 1970 00:00:00 GMT")
        assertEquals(mapOf("wide" to "2"), cookies.matching(login))
        val both = mapOf("wide" to "2", "id" to "\"a=b\"")
        assertEquals(both, cookies.matching("https://books.example/api/me"))
        val plain = cookies.matching("http://books.example/api/me")
        assertEquals(mapOf("wide" to "2"), plain)
        assertEquals(emptyMap<String, String>(), cookies.matching("https://example/api"))
        cookies.add(login, "id=; Path=/api; Max-Age=0")
        assertEquals(setOf("wide"), cookies.matching("https://books.example/api").keys)
    }

    @Test
    fun brandsAreThoseOfTheRealChrome() {
        val brands = "\"Chromium\";v=\"148\", \"Google Chrome\";v=\"148\", " +
            "\"Not/A)Brand\";v=\"99\""
        assertEquals(brands, chromeBrands(148))
    }

    @Test
    fun slowAnswersEndInTime() {
        server.on("/slow") { exchange ->
            exchange.sendResponseHeaders(200, 0)
            repeat(30) {
                exchange.responseBody.write(1)
                exchange.responseBody.flush()
                Thread.sleep(100)
            }
        }
        assertThrows(SocketTimeoutException::class.java) {
            textOf(Request("${server.url}/slow", timeoutSeconds = 1))
        }
    }

    private fun secureServer(): HttpsServer {
        val store = folder.root.resolve("keys")
        val tool = File(System.getProperty("java.home"), "bin/keytool").path
        val made = ProcessBuilder(
            tool, "-genkeypair", "-alias", "shelf", "-keyalg", "EC", "-dname", "CN=shelf",
            "-ext", "san=ip:127.0.0.1", "-storepass", "secret", "-keystore", store.path,
        ).start().waitFor()
        assertEquals(0, made)
        val password = "secret".toCharArray()
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        keys.init(KeyStore.getInstance(store, password), password)
        val context = SSLContext.getInstance("TLS")
        context.init(keys.keyManagers, null, null)
        return HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            httpsConfigurator = HttpsConfigurator(context)
            createContext("/") { it.reply(200, "private") }
        }
    }

    @Test
    fun unknownCertificatesNeedConsent() {
        val secure = secureServer().apply { start() }
        val url = "https://127.0.0.1:${secure.address.port}/"
        try {
            assertThrows(SSLException::class.java) { textOf(Request(url)) }
            assertEquals("private", textOf(Request(url, verify = false)))
            assertEquals("private", textOf(Request(url, verify = false, chrome = true)))
            assertThrows(SSLException::class.java) { textOf(Request(url)) }
        } finally {
            secure.stop(0)
        }
    }

    @Test
    fun cancellingClosesTheConnection() = runBlocking {
        val closed = CountDownLatch(1)
        server.on("/endless") { exchange ->
            exchange.sendResponseHeaders(200, 0)
            val failure = runCatching {
                while (true) {
                    exchange.responseBody.write(ByteArray(1024))
                    exchange.responseBody.flush()
                    Thread.sleep(5)
                }
            }
            if (failure.isFailure) closed.countDown()
        }
        server.on("/silent") { Thread.sleep(3_000) }
        assertThrows(TimeoutCancellationException::class.java) {
            runBlocking {
                withTimeout(300) { http.send(Request("${server.url}/silent")) }
            }
        }
        val response = http.send(Request("${server.url}/endless"))
        delay(100)
        response.close()
        assertTrue(closed.await(5, TimeUnit.SECONDS))
    }
}
