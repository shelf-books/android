// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf

import android.net.Uri
import android.util.Log
import androidx.core.net.toUri
import dev.tn3w.shelf.data.Alignment
import dev.tn3w.shelf.data.Audiobook
import dev.tn3w.shelf.data.Document
import dev.tn3w.shelf.data.Download
import dev.tn3w.shelf.data.EXTRACTED_PREFIX
import dev.tn3w.shelf.data.Listener
import dev.tn3w.shelf.data.MP4
import dev.tn3w.shelf.data.PagedDocument
import dev.tn3w.shelf.data.ReadAlong
import dev.tn3w.shelf.data.Sound
import dev.tn3w.shelf.data.Timeline
import dev.tn3w.shelf.data.Track
import dev.tn3w.shelf.data.VoicedBook
import dev.tn3w.shelf.data.VoicedTrack
import dev.tn3w.shelf.data.allPassages
import dev.tn3w.shelf.data.downloadClient
import dev.tn3w.shelf.data.fetch
import dev.tn3w.shelf.data.languageOf
import dev.tn3w.shelf.data.modelKey
import dev.tn3w.shelf.data.openDocument
import dev.tn3w.shelf.data.runSuspendCatching
import dev.tn3w.shelf.data.stream
import dev.tn3w.shelf.data.textOf
import dev.tn3w.shelf.data.writeEpub
import dev.tn3w.shelf.data.writeTo
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File

private const val KEEP_EVERY = 10
private const val MAX_THREADS = 4
private const val MISSING_END = 10_000L

data class Aligning(val work: Int, val share: Float? = null)

class Aligner(private val app: ShelfApp) {
    private val library = app.library
    private val _state = MutableStateFlow<Aligning?>(null)
    val state = _state.asStateFlow()
    private var job: Job? = null

    val model get() = app.models.available.value.firstOrNull { it.kind == "listener" }

    @Synchronized
    fun start(work: Int) {
        val previous = job
        previous?.cancel()
        job = app.transfer {
            previous?.join()
            _state.value = Aligning(work)
            try {
                runSuspendCatching { align(work) }
                    .onFailure { app.show(R.string.read_along_failed) }
            } finally {
                _state.value = null
            }
        }
    }

    @Synchronized
    fun stop() {
        job?.cancel()
    }

    private suspend fun installedModel(): File {
        val wanted = checkNotNull(model) { "no listener" }
        if (app.models.installed(wanted.kind) == null) {
            app.downloadModel(wanted)
            app.downloads.first { it[modelKey(wanted)] !is Download.Running }
        }
        return app.models.fileOf(checkNotNull(app.models.installed(wanted.kind)))
    }

    private suspend fun align(work: Int) {
        val file = library.bookFile(checkNotNull(library.progressOf(work)).file)
        val audiobook = checkNotNull(library.audiobooks.first()[work])
        val opened = openDocument(file)
        val paged = opened is PagedDocument
        val passages = opened.use(::textOf)?.let(::allPassages).orEmpty()
        if (passages.isEmpty()) return app.show(R.string.no_text)

        val alignment = Alignment(passages)
        val tracks = audiobook.tracks
        val fresh = Timeline(
            file.length(),
            tracks.map { it.uri },
            tracks.sumOf { it.millis },
            paged,
            alignment.length,
        )
        val start = library.timelineOf(work)?.takeIf { it.length == alignment.length }
        val sources = tracks.map { sourceOf(it.uri) }
        val model = installedModel()
        val threads = minOf(MAX_THREADS, Runtime.getRuntime().availableProcessors())
        val context = currentCoroutineContext()
        checkNotNull(Listener.open(model, threads)).use { listener ->
            SoundReader(app, sources).use { reader ->
                val active = { context.isActive }
                val sounds = { track: Int, from: Long ->
                    val read = reader.read(track, from, active)
                    val isStreamed = sources[track].isStreamed
                    if (isStreamed) read.whole(tracks[track], active) else read
                }
                val readAlong = ReadAlong(alignment, tracks, sounds, listener::hear)
                val position = { position(work, audiobook) }
                follow(work, readAlong.follow(start ?: fresh, position))
            }
        }
    }

    private fun Sequence<Sound>.whole(track: Track, active: () -> Boolean) = sequence {
        var reached = 0L
        for (sound in this@whole) {
            reached = maxOf(reached, sound.millis)
            yield(sound)
        }
        val isWhole = reached > track.millis - MISSING_END
        check(isWhole || !active()) { "the stream broke off" }
    }

    private suspend fun follow(work: Int, timelines: Sequence<Timeline>) {
        var latest: Timeline? = null
        try {
            timelines.forEachIndexed { index, timeline ->
                currentCoroutineContext().ensureActive()
                if (!library.fits(work, timeline)) return
                latest = timeline.takeUnless { it.isHopeless }
                if (latest == null) library.timelines.remove(work)
                checkNotNull(latest) { "no match" }
                library.timelines.show(work, timeline)
                _state.value = Aligning(work, timeline.share)
                if (index % KEEP_EVERY == 0) library.timelines.keep(work, timeline)
            }
        } finally {
            withContext(NonCancellable) {
                latest?.takeIf { library.fits(work, it) }
                    ?.let { library.timelines.keep(work, it) }
            }
        }
    }

    fun export(work: Int, uri: Uri) = app.transfer {
        val folder = app.cacheDir.resolve("$EXTRACTED_PREFIX-$work").apply { mkdirs() }
        val saved = runSuspendCatching {
            val progress = checkNotNull(library.progressOf(work))
            openDocument(library.bookFile(progress.file)).use { document ->
                val book = voicedBook(work, document, folder) { isActive }
                app.writeTo(uri) { writeEpub(book, it) }
            }
        }.onFailure { Log.w("Aligner", "export failed", it) }.getOrDefault(false)
        folder.deleteRecursively()
        app.show(if (saved) R.string.read_along_saved else R.string.export_failed)
    }

    private suspend fun voicedBook(
        work: Int,
        opened: Document,
        folder: File,
        active: () -> Boolean,
    ): VoicedBook {
        val timeline = checkNotNull(library.timelineOf(work))
        val document = checkNotNull(textOf(opened))
        val saved = library.saved.first().first { it.work == work }
        val tracks = checkNotNull(library.audiobooks.first()[work]).tracks
        return VoicedBook(
            saved.title,
            saved.author,
            saved.language.ifEmpty { languageOf(allPassages(document)) ?: "und" },
            document,
            timeline.lines,
            tracks.mapIndexed { index, track ->
                voicedTrack(track, folder.resolve("$index"), active)
            },
            library.ownCover(work),
        )
    }

    private suspend fun sourceOf(uri: String) =
        AudioSource(uri, app.catalogs.streamHeaders(uri))

    private suspend fun voicedTrack(
        track: Track,
        copy: File,
        active: () -> Boolean,
    ): VoicedTrack {
        var source = sourceOf(track.uri)
        if (source.isStreamed) {
            downloadClient.fetch(source.uri) {
                source.headers.forEach { (name, value) -> header(name, value) }
            }.use { response ->
                copy.outputStream().use { response.stream.copyTo(it) }
            }
            source = AudioSource(Uri.fromFile(copy).toString(), emptyMap())
        }
        app.epubAudioType(source)?.let { type ->
            val uri = source.uri.toUri()
            return VoicedTrack(type, track.millis) {
                app.contentResolver.openInputStream(uri)!!
            }
        }
        val encoded = File("$copy.m4a")
        app.transcode(source, encoded, active)
        return VoicedTrack(MP4, track.millis, encoded::inputStream)
    }

    private fun position(work: Int, audiobook: Audiobook): Long {
        val playing = app.audiobooks.state.value
        return if (playing.work == work) playing.index * 1000L else audiobook.position
    }
}
