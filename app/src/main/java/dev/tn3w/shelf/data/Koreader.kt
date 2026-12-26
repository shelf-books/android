package dev.tn3w.shelf.data

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.UUID

const val KOREADER_SERVER = "https://sync.koreader.rocks"
private const val SAMPLE_BYTES = 1024
private val SAMPLE_OFFSETS = listOf(0L) + (0..10).map { 1024L shl (2 * it) }
private val PAGED_BOOKS = COMIC_FORMATS + "pdf"
private val SYNCED_BOOKS = PAGED_BOOKS + setOf("epub", "kepub")
private val FRAGMENT = Regex("""/DocFragment\[(\d+)]""")

@Serializable
data class KoreaderAccount(
    val server: String,
    val username: String,
    val key: String,
    val device: String,
    val since: Long,
)

fun koreaderAccount(server: String, username: String, password: String) = KoreaderAccount(
    server.trim().trimEnd('/'),
    username.trim(),
    md5(password),
    UUID.randomUUID().toString(),
    System.currentTimeMillis(),
)

@Serializable
data class KoreaderPosition(
    val document: String = "",
    val progress: String = "",
    val percentage: Float? = null,
    val device: String = "",
    @SerialName("device_id") val deviceId: String = "",
    val timestamp: Long = 0,
)

class Koreader(private val account: KoreaderAccount) {
    suspend fun signIn() = request("users/auth").close()

    suspend fun pull(document: String): KoreaderPosition? = try {
        request("syncs/progress/$document")
            .use { json.decodeFromString<KoreaderPosition>(it.body.string()) }
            .takeIf { it.percentage != null && it.deviceId != account.device }
    } catch (error: HttpException) {
        if (error.code != 404) throw error
        null
    }

    suspend fun push(document: String, pointer: String, percentage: Float) {
        val position =
            KoreaderPosition(document, pointer, percentage, "Shelf", account.device)
        val body = json.encodeToString(position)
            .toRequestBody("application/json".toMediaType())
        request("syncs/progress") { put(body) }.close()
    }

    private suspend fun request(
        path: String,
        configure: Request.Builder.() -> Unit = {},
    ) = http.fetch("${account.server}/$path") {
        header("Accept", "application/vnd.koreader.v1+json")
        header("x-auth-user", account.username)
        header("x-auth-key", account.key)
        configure()
    }
}

internal fun koreaderDigest(file: File): String =
    RandomAccessFile(file, "r").use { input ->
        // KOReader identifies books by this MD5, it protects nothing.
        // nosemgrep: kotlin.lang.security.use-of-md5.use-of-md5
        val digest = MessageDigest.getInstance("MD5")
        val sample = ByteArray(SAMPLE_BYTES)
        SAMPLE_OFFSETS.takeWhile { it < input.length() }.forEach { offset ->
            input.seek(offset)
            digest.update(sample, 0, input.read(sample))
        }
        digest.digest().toHexString()
    }

private val Progress.format get() = File(file).extension.lowercase()

private val Progress.isPaged get() = format in PAGED_BOOKS

internal val Progress.place get() = if (isPaged) page to 0 else section to offset

private val Progress.hasPointer get() = format in SYNCED_BOOKS && (isPaged || !listened)

internal fun ReadingState.isUnsynced(work: Int): Boolean {
    val progress = progress[work] ?: return false
    return progress.hasPointer && progress.place != 0 to 0 &&
        progress.place != synced[work]?.place
}

internal fun ReadingState.unsynced(since: Long) =
    progress.keys.filter { (edited[it] ?: 0) > since && isUnsynced(it) }

internal fun ReadingState.follows(work: Int, remote: KoreaderPosition) =
    !isUnsynced(work) || remote.timestamp * 1000 > (edited[work] ?: 0)

internal fun Progress.koreaderPointer(book: File): String? = when {
    !hasPointer -> null
    isPaged -> "${page + 1}"
    else -> textRunsOf(book)?.pointerAt(section, offset)
}

internal fun Progress.movedTo(remote: KoreaderPosition, book: File): Progress? {
    if (format !in SYNCED_BOOKS) return null
    val moved = copy(listened = false, spoken = 0)
    if (isPaged) {
        val page = remote.progress.toIntOrNull() ?: return null
        return moved.copy(page = maxOf(0, page - 1), read = null)
    }
    val (section, offset) = textRunsOf(book)?.placeOf(remote.progress) ?: return null
    val share = remote.percentage ?: return null
    val page = (share * pages).toInt().coerceIn(0, maxOf(0, pages - 1))
    return moved.copy(section = section, offset = offset, page = page, read = share)
}

private class TextRun(
    val path: String,
    val section: Int,
    val start: Int,
    val length: Int,
)

private fun withoutFirstIndex(path: String) = path.replace("[1]", "")

private fun fragmentOf(path: String) = FRAGMENT.find(path)?.groupValues?.get(1)?.toInt()

internal class TextRuns private constructor(private val runs: List<TextRun>) {
    constructor(document: TextDocument, texts: List<Pair<String, Extent>>) : this(
        document.blockPlaces().let { places ->
            texts.map { (path, extent) ->
                val (section, start) = places.getValue(extent.block)
                val length = extent.end - extent.start
                TextRun(path, section, start + extent.start, length)
            }
        },
    )

    fun pointerAt(section: Int, offset: Int): String? {
        val run = runs.lastOrNull {
            it.section < section || (it.section == section && it.start <= offset)
        } ?: runs.firstOrNull() ?: return null
        val inside = if (run.section == section) offset - run.start else 0
        return "${run.path}.${inside.coerceIn(0, run.length)}"
    }

    fun placeOf(pointer: String): Pair<Int, Int>? {
        val fragment = fragmentOf(pointer) ?: return null
        val path = withoutFirstIndex(pointer.substringBeforeLast('.'))
        val exact = runs.firstOrNull { withoutFirstIndex(it.path) == path }
        if (exact != null) {
            val inside = pointer.substringAfterLast('.').toIntOrNull() ?: 0
            return exact.section to exact.start + inside.coerceIn(0, exact.length)
        }
        val nearest = nearest(path)
            ?: runs.firstOrNull { (fragmentOf(it.path) ?: 0) >= fragment }
        return nearest?.let { it.section to it.start }
    }

    private fun nearest(path: String) =
        generateSequence(path) { it.substringBeforeLast('/') }
            .takeWhile { "/DocFragment" in it }
            .firstNotNullOfOrNull { parent ->
                runs.firstOrNull {
                    withoutFirstIndex(it.path).startsWith("$parent/")
                }
            }
}

internal fun textRunsOf(book: File): TextRuns? = ZipBook(book).use { zip ->
    val texts = mutableListOf<Pair<String, Extent>>()
    val opfPath = zip.opfPath ?: return null
    TextRuns(readEpub(zip, opfPath, texts = texts), texts)
}
