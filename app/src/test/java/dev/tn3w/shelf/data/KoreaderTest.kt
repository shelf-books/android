package dev.tn3w.shelf.data

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetSocketAddress
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

private const val CONTAINER =
    """<container><rootfiles><rootfile full-path="book.opf"/></rootfiles></container>"""
private const val PACKAGE = """<package><manifest>
<item id="legal" href="copyright.xhtml"/><item id="one" href="one.xhtml"/>
<item id="two" href="two.xhtml"/></manifest><spine><itemref idref="legal"/>
<itemref idref="missing"/><itemref idref="one"/><itemref idref="two"/></spine></package>"""
private const val ONE = """<html><body>
<div class="center"/><h1>Harbour</h1>
<div><p><a id="oars"/>Ida rowed out.</p><p>The <i>grey</i> water slept.</p></div></body></html>"""
private const val TWO = "<html><body><p>Morning came.</p><p>It rained.</p></body></html>"
private const val WATER = "/body/DocFragment[2]/body/div[2]/p[2]/text()[2]"

class KoreaderTest {
    @get:Rule val folder = TemporaryFolder()

    private val book by lazy {
        val files = mapOf(
            "META-INF/container.xml" to CONTAINER, "book.opf" to PACKAGE,
            "copyright.xhtml" to "<html><body><p>All rights kept.</p></body></html>",
            "one.xhtml" to ONE, "two.xhtml" to TWO,
        )
        folder.newFile("1.epub").also { file ->
            ZipOutputStream(file.outputStream()).use { zip ->
                files.forEach { (name, content) ->
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(content.encodeToByteArray())
                }
            }
        }
    }

    private val runs by lazy { checkNotNull(textRunsOf(book)) }

    private fun offsetOf(words: String): Int {
        val document = openDocument(book) as TextDocument
        val blocks = document.use { it.sections[0] }
        val index = blocks.indexOfFirst { words in it.text }
        return blockStarts(blocks)[index] + blocks[index].text.indexOf(words)
    }

    private fun remote(pointer: String, time: Long = 0) =
        KoreaderPosition("", pointer, 0.5f, "Reader", "other", time)

    @Test
    fun pointersCountSkippedFrontMatterAndInlineText() {
        assertEquals("$WATER.7", runs.pointerAt(0, offsetOf("slept")))
        assertEquals(
            "/body/DocFragment[3]/body/p[1]/text()[1].0",
            runs.pointerAt(1, 0),
        )
    }

    @Test
    fun selfClosedTagsDoNotSwallowWhatFollows() {
        val document = openDocument(book) as TextDocument
        val paragraph = document.use { it.sections[0] }.first { "Ida" in it.text }
        assertFalse(paragraph.centered)
    }

    @Test
    fun placesComeBackFromPointersWithAndWithoutFirstIndex() {
        val place = 0 to offsetOf("slept")
        assertEquals(place, runs.placeOf("$WATER.7"))
        assertEquals(
            place,
            runs.placeOf("/body[1]/DocFragment[2]/body[1]/div[2]/p[2]/text()[2].7"),
        )
    }

    @Test
    fun unknownPointersLandOnTheNearestText() {
        val paragraph = 0 to offsetOf("The")
        val image = "/body/DocFragment[2]/body/div[2]/p[2]/img.0"
        assertEquals(paragraph, runs.placeOf(image))
        assertEquals(0 to 0, runs.placeOf("/body/DocFragment[1]/body/p/text().3"))
        assertEquals(1 to 0, runs.placeOf("/body/DocFragment[3].0"))
        assertNull(runs.placeOf("42"))
    }

    @Test
    fun everyParagraphOfARealBookSurvivesTheRoundTrip() {
        val file = File("src/test/samples/pride-and-prejudice.epub")
        val pointers = checkNotNull(textRunsOf(file))
        val document = openDocument(file) as TextDocument
        val places = document.use { it.blockPlaces() }.filterKeys { it.text.isNotEmpty() }
        assertTrue(places.isNotEmpty())
        for ((section, start) in places.values) {
            val pointer = checkNotNull(pointers.pointerAt(section, start))
            assertEquals(section to start, pointers.placeOf(pointer))
        }
    }

    private fun ZipBook.sourceOf(pointer: String): String? {
        val path = checkNotNull(opfPath)
        val opf = checkNotNull(xml(path))
        val fragment = pointer.substringAfter("DocFragment[").substringBefore(']').toInt()
        val item = opf.select("spine > itemref")[fragment - 1].attr("idref")
        val href = checkNotNull(opf.getElementById(item)).attr("href")
        val body: Node? = xml(resolvePath(path, href))?.selectFirst("body")
        val steps = pointer.substringBeforeLast('.').split('/').drop(4)
        val node = steps.fold(body) { parent, step ->
            val (name, index) = step.removeSuffix("]").split('[')
            parent?.childNodes().orEmpty()
                .filterNot { it is TextNode && it.isBlank && it.siblingIndex() == 0 }
                .filter {
                    if (it is TextNode) name == "text()" else it.nodeName() == name
                }
                .getOrNull(index.toInt() - 1)
        }
        return (node as? TextNode)?.text()?.trim()
    }

    @Test
    fun pointersMatchTheSourceOfARealBook() {
        val file = File("src/test/samples/pride-and-prejudice.epub")
        val runs = checkNotNull(textRunsOf(file))
        val document = openDocument(file) as TextDocument
        val places = document.use { it.blockPlaces() }.filterKeys { it.text.isNotEmpty() }
        ZipBook(file).use { zip ->
            for ((block, place) in places.entries.filterIndexed { at, _ ->
                at % 10 == 0
            }) {
                val pointer = checkNotNull(runs.pointerAt(place.first, place.second))
                val source = checkNotNull(zip.sourceOf(pointer)) { pointer }
                assertTrue(pointer, block.text.startsWith(source.take(10)))
            }
        }
    }

    @Test
    fun digestSamplesTheFileLikeKoreader() {
        val content = ByteArray(5000) { (it / 1024).toByte() }
        val file = folder.newFile().apply { writeBytes(content) }
        val sampled = content.copyOfRange(0, 2048) + content.copyOfRange(4096, 5000)
        assertEquals(md5(String(sampled)), koreaderDigest(file))
    }

    @Test
    fun pagesAreCountedFromOne() {
        val comic = Progress("1.cbz", page = 4, pages = 10)
        assertEquals("5", comic.koreaderPointer(book))
        assertEquals(6, comic.movedTo(remote("7"), book)?.page)
        assertNull(comic.movedTo(remote(WATER), book))
    }

    @Test
    fun onlyKnownPositionsOfSupportedBooksAreSent() {
        assertNull(Progress("1.mobi", offset = 9).koreaderPointer(book))
        assertNull(Progress("1.epub", listened = true).koreaderPointer(book))
        val moved = Progress("1.epub", pages = 10).movedTo(remote("$WATER.7"), book)
        assertEquals("$WATER.7", moved?.koreaderPointer(book))
        assertEquals(5, moved?.page)
    }

    @Test
    fun newestPositionWinsOnceBothMoved() {
        val read = Progress("1.epub", section = 1)
        val state = ReadingState(mapOf(1 to read), edited = mapOf(1 to 5_000))
        assertEquals(listOf(1), state.unsynced(since = 4_000))
        assertTrue(state.unsynced(since = 5_000).isEmpty())
        assertFalse(state.follows(1, remote(WATER, time = 4)))
        assertTrue(state.follows(1, remote(WATER, time = 6)))

        val synced = state.copy(synced = mapOf(1 to read.copy(page = 3)))
        assertFalse(synced.isUnsynced(1))
        assertTrue(synced.follows(1, remote(WATER, time = 4)))
    }

    @Test
    fun aBookJustAddedNeverOverwritesTheServer() {
        val state =
            ReadingState(mapOf(1 to Progress("1.epub")), edited = mapOf(1 to 5_000))
        assertFalse(state.isUnsynced(1))
        assertTrue(state.follows(1, remote(WATER, time = 4)))
    }

    @Test
    fun accountStaysOutOfBackups() {
        val account = koreaderAccount("https://sync.example/", " ida ", "oars")
        assertEquals("https://sync.example", account.server)
        assertEquals("ida", account.username)
        val state = LibraryState(settings = Settings(koreader = account))
        val backup = backupOf(state, ReadingState())
        assertNull(backup.settings.koreader)
        assertEquals(account, state.merge(backup).settings.koreader)
    }

    @Test
    fun speaksTheProtocolOfTheSyncServer() = runBlocking {
        networkAllowed = true
        val stored = mutableMapOf<String, String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val document = exchange.requestURI.path.substringAfterLast('/')
            val allowed = exchange.requestHeaders.getFirst("x-auth-key") == md5("oars")
            if (exchange.requestMethod == "PUT") {
                val body = exchange.requestBody.readBytes().decodeToString()
                stored[json.decodeFromString<KoreaderPosition>(body).document] = body
            }
            val bytes = stored.getOrDefault(document, "{}").toByteArray()
            exchange.sendResponseHeaders(if (allowed) 200 else 401, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val address = "http://127.0.0.1:${server.address.port}"
            val account = koreaderAccount(address, "ida", "oars")
            val phone = Koreader(account)
            phone.signIn()
            assertNull(phone.pull("abc"))
            phone.push("abc", "$WATER.7", 0.25f)
            assertNull(phone.pull("abc"))
            val seen = Koreader(account.copy(device = "reader")).pull("abc")
            assertEquals("$WATER.7", seen?.progress)
            assertEquals(0.25f, seen?.percentage)
            val wrong = Koreader(koreaderAccount(address, "ida", "wrong"))
            val denied = assertThrows(HttpException::class.java) {
                runBlocking { wrong.signIn() }
            }
            assertEquals(401, denied.code)
        } finally {
            server.stop(0)
        }
    }
}
