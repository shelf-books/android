// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import android.content.Context
import androidx.annotation.StringRes
import dev.tn3w.shelf.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.security.DigestInputStream
import java.security.MessageDigest

val LANGUAGES =
    listOf(
        "en", "de", "fr", "es", "et", "sv", "pl", "cs", "ko",
        "fi", "ja", "lv", "zh", "nl", "ru", "pt", "it", "te", "hi",
        "da", "no", "hu", "ro", "tr", "hr", "ca", "el", "uk", "bg",
        "sr", "ar", "he", "lt",
    )
val APP_LANGUAGES = LANGUAGES + listOf("ta", "kn", "ml", "vi", "bn")
private val REGIONS = mapOf("pt" to listOf("pt-PT"))
val APP_LOCALES = APP_LANGUAGES.flatMap { listOf(it) + REGIONS[it].orEmpty() }
val MAIN_LANGUAGES = listOf("en", "de", "fr", "es")
val PACKS = mapOf(
    "core" to R.string.pack_core,
    "fantasy" to R.string.pack_fantasy,
    "scifi" to R.string.pack_scifi,
    "mystery" to R.string.pack_mystery,
    "romance" to R.string.pack_romance,
    "kids" to R.string.pack_kids,
    "young-adult" to R.string.pack_young_adult,
    "nonfiction" to R.string.pack_nonfiction,
    "history" to R.string.pack_history,
    "science" to R.string.pack_science,
    "society" to R.string.pack_society,
    "arts" to R.string.pack_arts,
    "comics" to R.string.pack_comics,
    "poetry" to R.string.pack_poetry,
    "general" to R.string.pack_general,
    "other" to R.string.pack_other,
)
val PARENT_PACKS = mapOf(
    "history" to "nonfiction", "science" to "nonfiction",
    "society" to "nonfiction", "arts" to "nonfiction",
    "comics" to "general", "poetry" to "general", "other" to "general",
)
private val TAG_PACKS = mapOf(
    "fantasy" to "fantasy",
    "epic-fantasy" to "fantasy",
    "urban-fantasy" to "fantasy",
    "paranormal" to "fantasy",
    "science-fiction" to "scifi",
    "space-opera" to "scifi",
    "dystopian" to "scifi",
    "mystery" to "mystery",
    "cozy-mystery" to "mystery",
    "thriller" to "mystery",
    "crime" to "mystery",
    "romance" to "romance",
    "regency-romance" to "romance",
    "contemporary-romance" to "romance",
    "historical-romance" to "romance",
    "nonfiction" to "nonfiction",
    "young-adult" to "young-adult",
    "graphic-novel" to "comics",
    "poetry" to "poetry",
    "drama" to "poetry",
)
private val HISTORY_TOPICS = setOf("history", "biography", "war-history")
private val TOPIC_PACKS = mapOf(
    "science" to setOf("science", "technology", "mathematics", "nature", "health"),
    "society" to setOf(
        "society", "politics", "economics", "business", "law", "education",
        "psychology", "philosophy", "religion", "spirituality", "self-help", "parenting",
    ),
    "arts" to setOf(
        "art", "music", "cooking", "travel", "sports", "language", "reference",
        "literary-criticism", "humor",
    ),
)

private fun topicPack(slug: String) = when (slug) {
    in HISTORY_TOPICS -> "history"
    else -> TOPIC_PACKS.entries.firstOrNull { slug in it.value }?.key ?: "nonfiction"
}

fun packFor(tag: Tag) = when (tag.category) {
    "topic" -> topicPack(tag.slug)
    "audience" -> TAG_PACKS[tag.slug] ?: "kids"
    else -> TAG_PACKS[tag.slug]
}

private fun labelParts(label: String) =
    label.split('-', '.').map { it.toIntOrNull() ?: 0 }

val releaseOrder = Comparator<String> { first, second ->
    val left = labelParts(first)
    val right = labelParts(second)
    left.zip(right).map { (a, b) -> a.compareTo(b) }.firstOrNull { it != 0 }
        ?: left.size.compareTo(right.size)
}

const val REPOSITORY = "shelf-books/android"
const val CATALOGUE_REPOSITORY = "shelf-books/catalogue"
private val GITHUB_REPOSITORY = Regex("""[\w.-]+/[\w.-]+""")

fun releasesUrl(source: String) = when {
    source.isEmpty() -> "${DOWNLOAD_MIRROR}catalogue/$MANIFEST_NAME"

    GITHUB_REPOSITORY.matches(source) ->
        "https://api.github.com/repos/$source/releases?per_page=100"

    else -> source
}

const val LATEST_RELEASE = "https://api.github.com/repos/$REPOSITORY/releases/latest"

fun isValidSource(source: String) =
    source.isEmpty() || GITHUB_REPOSITORY.matches(source) || source.startsWith("https://")

private const val MANIFEST_NAME = "manifest.json"

@Serializable
data class ManifestEntry(
    val id: String,
    val language: String,
    val pack: String,
    val month: String,
    val size: Long,
    val sha256: String,
    val url: String,
)

@Serializable
data class Manifest(val format: Int, val month: String, val segments: List<ManifestEntry>)

enum class PackState(@StringRes val label: Int) {
    Installed(R.string.pack_installed),
    Update(R.string.pack_update),
    Available(R.string.pack_available),
}

data class PackInfo(val pack: String, val state: PackState, val bytes: Long)

const val DOWNLOAD_SETTLE_MILLIS = 600L

sealed interface Download {
    data class Running(val progress: Float) : Download

    data class Paused(val progress: Float) : Download

    data object Failed : Download
}

fun MutableStateFlow<Map<String, Download>>.claim(key: String): Boolean {
    val before = getAndUpdate {
        if (it[key] is Download.Running) it else it + (key to Download.Running(0f))
    }
    return before[key] !is Download.Running
}

private data class LocalFile(val id: String, val pack: String, val month: String) {
    val language
        get() = id.take(2)
    val key
        get() = "$language-$pack"
}

private val segmentName =
    Regex("""([a-z]{2})-([a-z-]+)-(\d{4}-\d{2}(?:-\d{2}(?:-\d+)?)?)\.bin""")

private fun parseName(name: String): LocalFile? {
    val (_, pack, release) = segmentName.matchEntire(name)?.destructured ?: return null
    return LocalFile(name.removeSuffix(".bin"), pack, release)
}

internal val ManifestEntry.isValid
    get() = parseName("$id.bin")?.takeIf { it.language == language }?.pack == pack

internal fun Manifest.withValidEntries() = copy(segments = segments.filter { it.isValid })

internal fun mapFile(file: File): ByteBuffer = RandomAccessFile(file, "r").use {
    it.channel.map(FileChannel.MapMode.READ_ONLY, 0, it.length())
}

private fun currentChain(chain: List<Segment>): List<Segment> {
    val base = chain.filter { it.isBase }.map { it.month }.maxWithOrNull(releaseOrder)
        ?: return emptyList()
    return chain.filter { it.base == base && releaseOrder.compare(it.month, base) >= 0 }
}

internal fun currentSegments(segments: List<Segment>) = segments
    .groupBy { it.pack }
    .flatMap { (_, chain) -> currentChain(chain) }
    .sortedWith(
        compareBy<Segment, String>(releaseOrder) { it.month }
            .thenBy { !it.isBase }
            .thenBy { PACKS.keys.indexOf(it.pack) },
    )

internal fun newest(vararg manifests: Manifest?) = manifests
    .filterNotNull()
    .maxWithOrNull(compareBy(releaseOrder) { it.month })

internal fun obsoletePacks(owned: Set<String>, offered: Set<String>): Set<String> {
    val awaited = PARENT_PACKS.filterKeys { it in offered && it !in owned }.values
    return owned - offered - awaited.toSet()
}

class Packs(private val context: Context) {
    private val directory = context.filesDir.resolve("catalogue").apply {
        mkdirs()
        listFiles { file -> file.extension == "part" }?.forEach { it.delete() }
    }
    private val manifestFile = directory.resolve(MANIFEST_NAME)
    private val fetching = Mutex()
    private val hiddenFile = directory.resolve("hidden.txt")
    private val assetFiles = context.assets.list("").orEmpty().mapNotNull(::parseName)
    private val bundled
        get() = hidden().let { hidden -> assetFiles.filter { it.key !in hidden } }

    private val _revision = MutableStateFlow(0)
    val revision = _revision.asStateFlow()

    private fun changed() = _revision.update { it + 1 }

    @Volatile
    var source = ""
        set(value) {
            field = value
            changed()
        }

    val manifest: Manifest?
        get() = newest(stored(), bundledManifest.takeIf { source.isEmpty() })

    fun forgetManifest() {
        manifestFile.delete()
        changed()
    }

    private fun stored(): Manifest? {
        if (!manifestFile.exists()) return null
        val manifest = parseManifest(manifestFile.readText())
        if (manifest == null) manifestFile.delete()
        return manifest
    }

    private fun storeManifest(bytes: ByteArray) =
        replaceFile(manifestFile) { it.writeBytes(bytes) }

    private val bundledManifest by lazy {
        runCatching {
            context.assets.open(MANIFEST_NAME).use { it.readBytes().decodeToString() }
        }.getOrNull()?.let(::parseManifest)
    }

    private fun parseManifest(text: String) =
        runCatching { json.decodeFromString<Manifest>(text) }
            .getOrNull()
            ?.takeIf { it.format == CATALOGUE_FORMAT }
            ?.withValidEntries()

    private fun downloaded() =
        directory.listFiles().orEmpty().mapNotNull { parseName(it.name) }

    private fun hidden() =
        hiddenFile.takeIf { it.exists() }?.readLines()?.toSet().orEmpty()

    @Synchronized
    private fun updateHidden(change: (Set<String>) -> Set<String>) =
        hiddenFile.writeText(change(hidden()).joinToString("\n"))

    private fun binOf(id: String) = directory.resolve("$id.bin")

    private fun deleteAll(files: List<LocalFile>) =
        files.forEach { binOf(it.id).delete() }

    private fun localIds() = (bundled + downloaded()).map { it.id }.toSet()

    private fun installed(language: String) =
        (bundled + downloaded()).filter { it.language == language }

    fun copyBundled(language: String) {
        val files = bundled.filter { it.language == language }
        files.filterNot { binOf(it.id).exists() }.forEach { file ->
            replaceFile(binOf(file.id)) { temporary ->
                context.assets.open("${file.id}.bin").use { input ->
                    temporary.outputStream().use { input.copyTo(it) }
                }
            }
        }
        changed()
    }

    fun removeBundledCopies() {
        deleteAll(bundled)
        changed()
    }

    fun storageBytes(language: String) =
        installed(language).distinctBy { it.id }.sumOf(::sizeOf)

    fun load(language: String): Catalogue {
        val files = (downloaded() + bundled).filter { it.language == language }
        val segments = currentSegments(
            files.filter { it.pack != "ranks" }.distinctBy { it.id }.mapNotNull(::open),
        )
        val ranks = files
            .filter { it.pack == "ranks" }
            .maxWithOrNull(compareBy(releaseOrder) { it.month })
            ?.let { runCatching { Ranks(map(it)) }.getOrNull() }
        return Catalogue(language, segments, ranks)
    }

    private fun open(file: LocalFile): Segment? {
        val segment = runCatching { Segment(map(file)) }.getOrNull()
        if (segment == null) binOf(file.id).delete()
        return segment
    }

    private fun map(file: LocalFile): ByteBuffer {
        val local = binOf(file.id)
        if (local.exists()) return mapFile(local)
        return context.assets.openFd("${file.id}.bin").use { descriptor ->
            FileInputStream(descriptor.fileDescriptor).channel.use {
                it.map(
                    FileChannel.MapMode.READ_ONLY,
                    descriptor.startOffset,
                    descriptor.length,
                )
            }
        }
    }

    fun packs(language: String): List<PackInfo> {
        val ids = localIds()
        val files = installed(language)
        val manifest = manifest
        val entries = manifest?.segments.orEmpty().filter { it.language == language }
        val offered = entries.map { it.pack }.toSet()
        val listed = PACKS.keys.filter { manifest == null || it in offered }
        val owned = files.map { it.pack }.toSet()
        return listed.map { pack ->
            val parts = if (pack == "core") setOf(pack, "ranks") else setOf(pack)
            val missing = entries.filter { it.pack in parts && it.id !in ids }
                .sumOf { it.size }
            when {
                pack !in owned && PARENT_PACKS[pack] in owned && missing > 0 ->
                    PackInfo(pack, PackState.Update, missing)

                pack !in owned -> PackInfo(pack, PackState.Available, missing)

                missing > 0 -> PackInfo(pack, PackState.Update, missing)

                else -> PackInfo(
                    pack,
                    PackState.Installed,
                    files.filter { it.pack in parts }.sumOf(::sizeOf),
                )
            }
        }
    }

    private fun sizeOf(file: LocalFile): Long {
        val local = binOf(file.id)
        if (local.exists()) return local.length()
        return context.assets.openFd("${file.id}.bin").use { it.length }
    }

    fun months() = LANGUAGES.associateWith { language ->
        installed(language).map { it.month }.maxWithOrNull(releaseOrder)
    }

    suspend fun refreshManifest(): Manifest = withContext(Dispatchers.IO) {
        val text = fetchText(manifestUrl())
        val fetched = json.decodeFromString<Manifest>(text).withValidEntries()
        check(fetched.format == CATALOGUE_FORMAT) {
            "catalogue format ${fetched.format} is no longer supported"
        }
        storeManifest(text.toByteArray())
        val current = manifest ?: fetched
        removeObsolete(current)
        changed()
        current
    }

    private suspend fun manifestUrl(): String {
        val url = releasesUrl(source)
        if (url.substringBefore('?').endsWith(MANIFEST_NAME)) return url
        val release = json.decodeFromString<List<Release>>(fetchText(url))
            .firstOrNull { it.tag.startsWith("catalogue-") }
            ?: error("no catalogue release in $url")
        return release.assetUrl(MANIFEST_NAME)
    }

    fun importFile(name: String, input: InputStream): Boolean {
        if (name == MANIFEST_NAME) return importManifest(input.readBytes())
        val file = parseName(name) ?: return false
        return runCatching {
            replaceFile(binOf(file.id)) { temporary ->
                temporary.outputStream().use { input.copyTo(it) }
                val buffer = mapFile(temporary)
                if (file.pack == "ranks") Ranks(buffer) else Segment(buffer)
            }
        }.isSuccess.also { changed() }
    }

    private fun importManifest(bytes: ByteArray): Boolean {
        parseManifest(bytes.decodeToString()) ?: return false
        storeManifest(bytes)
        changed()
        return true
    }

    private fun removeObsolete(manifest: Manifest) {
        val offered = manifest.segments.groupBy({ it.language }, { it.pack })
        downloaded().groupBy { it.language }.forEach { (language, files) ->
            val owned = installed(language).map { it.pack }.toSet()
            val obsolete = obsoletePacks(owned, offered[language].orEmpty().toSet())
            deleteAll(files.filter { it.pack in obsolete })
        }
    }

    fun isComplete(language: String): Boolean {
        val packs = installed(language)
        return packs.any { it.pack == "core" } && packs.any { it.pack == "ranks" }
    }

    private suspend fun fetchIfMissing(entry: ManifestEntry, onBytes: (Long) -> Unit) =
        fetching.withLock {
            if (entry.id !in localIds()) fetch(entry, onBytes)
        }

    fun pendingUpdates(language: String) =
        packs(language).filter { it.state == PackState.Update }

    suspend fun download(language: String, pack: String, onProgress: (Float) -> Unit) =
        withContext(Dispatchers.IO) {
            val manifest = refreshManifest()
            val ids = localIds()
            val entries = manifest.segments.filter {
                it.language == language && (it.pack == pack || it.pack == "ranks")
            }
            val missing = entries.filter { it.id !in ids }
            val total = missing.sumOf { it.size }.coerceAtLeast(1)
            var done = 0L
            try {
                for (entry in missing) {
                    fetchIfMissing(entry) {
                        ensureActive()
                        onProgress((done + it).toFloat() / total)
                    }
                    done += entry.size
                }
                prune(language, entries)
                removeObsolete(manifest)
            } finally {
                changed()
            }
            onProgress(1f)
        }

    private fun prune(language: String, entries: List<ManifestEntry>) {
        val keep = entries.map { it.id }.toSet()
        val packs = entries.map { it.pack }.toSet()
        deleteAll(
            downloaded().filter {
                it.language == language && it.pack in packs && it.id !in keep
            },
        )
    }

    fun remove(language: String, pack: String?) {
        val files = installed(language)
        val left = files.filter { pack != null && it.pack != pack && it.pack != "ranks" }
        val removed = files.filter { left.isEmpty() || it.pack == pack }
        deleteAll(removed)
        updateHidden { it + removed.map(LocalFile::key) }
        changed()
    }

    private suspend fun fetch(entry: ManifestEntry, onBytes: (Long) -> Unit) =
        replaceFile(binOf(entry.id)) { temporary ->
            val digest = MessageDigest.getInstance("SHA-256")
            val response = downloadClient.fetch(entry.url)
            DigestInputStream(response.stream, digest).use { input ->
                temporary.outputStream().use { output ->
                    copyWithProgress(input, output) { bytes ->
                        check(bytes <= entry.size) { "${entry.id} is larger than listed" }
                        onBytes(bytes)
                    }
                }
            }
            val checksum = digest.digest().toHexString()
            check(checksum == entry.sha256) { "checksum mismatch for ${entry.id}" }
        }
}

inline fun replaceFile(target: File, write: (File) -> Unit) {
    val temporary = File.createTempFile(target.name, ".part", target.parentFile)
    try {
        write(temporary)
        check(temporary.renameTo(target)) { "cannot replace ${target.name}" }
    } finally {
        temporary.delete()
    }
}
