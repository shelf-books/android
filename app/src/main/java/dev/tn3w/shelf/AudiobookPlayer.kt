// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf

import android.media.MediaPlayer
import android.media.audiofx.LoudnessEnhancer
import android.net.Uri
import dev.tn3w.shelf.data.Audiobook
import dev.tn3w.shelf.data.Sleep
import dev.tn3w.shelf.data.StreamCache
import dev.tn3w.shelf.data.Timeline
import dev.tn3w.shelf.data.heardSeconds
import dev.tn3w.shelf.data.httpChunks
import dev.tn3w.shelf.data.lastRate
import dev.tn3w.shelf.data.pagesHeard
import dev.tn3w.shelf.data.secondsOfPages
import dev.tn3w.shelf.data.silences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val SKIP_SECONDS = 10
private const val RESTART_SECONDS = 3
private const val SAVE_EVERY_SECONDS = 15
private const val POSITION_MILLIS = 1000L
private const val SOUND_CHECK_MILLIS = 100L
private const val BOOST_MILLIBELS = 800
private const val SCAN_LEAD_MILLIS = 2 * 60 * 1000L
private const val SCAN_WAIT_MILLIS = 1000L
private const val STREAM_CACHE = "streamed-audio"

class AudiobookPlayer(app: ShelfApp) : Playback(app) {
    private var book = Audiobook(emptyList())
    private var player: MediaPlayer? = null
    private var ready = false
    private var ticker: Job? = null
    private var loading: Job? = null
    private var heard = 0
    private var enhancer: LoudnessEnhancer? = null
    private var silences = mutableListOf<LongRange>()
    private var scanning: Job? = null
    private var source: AudioSource? = null
    private var timeline: Timeline? = null
    private var reading: Job? = null
    private val streamFile get() = app.cacheDir.resolve(STREAM_CACHE)

    suspend fun open(work: Int, title: String): Boolean {
        val audiobook = app.library.audiobooks.first()[work] ?: return false
        val now = current.value
        if (now.work == work && now.active && !now.failed) return true
        val settings = app.library.settings.first()
        val usual = app.library.audiobooks.first().values.lastRate()
        val rate = audiobook.rate ?: usual ?: settings.speechRate
        app.library.changeAudiobook(work) { it.withRate(rate) }
        withContext(Dispatchers.Main) {
            stop()
            app.stopOthers(this@AudiobookPlayer)
            book = audiobook
            current.value = Narration(
                work,
                title,
                count = book.seconds + 1,
                loading = true,
                rate = rate,
                skipSilence = settings.skipSilence,
                boost = settings.volumeBoost,
            )
            reading = app.scope.launch(Dispatchers.Main) { watchTimeline(work) }
            load(book.track, book.millis)
        }
        return true
    }

    private suspend fun watchTimeline(work: Int) =
        app.library.watchTimeline(work).collect {
            timeline = it
            showLine()
        }

    private fun showLine() {
        val line = timeline?.lineAt(book.millisAt(book.track, position()))
        current.update {
            it.copy(
                text = line?.text.orEmpty(),
                section = line?.section ?: 0,
                offset = line?.offset ?: 0,
            )
        }
    }

    fun attach(work: Int, title: String, uris: List<Uri>) =
        app.scope.launch(Dispatchers.Main) {
            if (!app.library.attachAudio(work, uris)) {
                return@launch app.show(R.string.no_audio)
            }
            stop()
            if (open(work, title)) play()
        }

    fun detach(work: Int) {
        if (current.value.work == work) stop()
        app.scope.launch { app.library.detachAudio(work) }
    }

    private fun load(track: Int, millis: Long) {
        loading?.cancel()
        releasePlayer()
        book = book.copy(track = track, millis = millis)
        moved()
        val uri = book.tracks[track].uri
        loading = app.scope.launch(Dispatchers.Main) {
            val opened = openSource(uri)
            source = opened
            player = MediaPlayer().apply {
                setAudioAttributes(SPEECH_ATTRIBUTES)
                setOnPreparedListener { prepared() }
                setOnCompletionListener { completed() }
                setOnErrorListener { _, _, _ -> failed() }
                val started = runCatching {
                    setDataSource(app, opened)
                    prepareAsync()
                }
                if (started.isFailure) failed()
            }
            boost()
        }
    }

    private suspend fun openSource(uri: String): AudioSource {
        val plain = AudioSource(uri, app.catalogs.streamHeaders(uri))
        if (!current.value.skipSilence || !plain.isStreamed) return plain
        val chunks = httpChunks(uri, plain.headers)
        val cache = withContext(Dispatchers.IO) {
            runCatching { StreamCache(streamFile, fetch = chunks) }.getOrNull()
        }
        return AudioSource(uri, plain.headers, cache)
    }

    private fun prepared() {
        val media = player ?: return
        ready = true
        media.seekTo(book.millis.toInt())
        current.update { it.copy(loading = false) }
        scanSilences()
        if (current.value.playing) begin()
    }

    private fun failed(): Boolean {
        ready = false
        pause()
        current.update { it.copy(failed = true) }
        return true
    }

    private fun completed() {
        val next = book.track + 1
        if (next > book.tracks.lastIndex) {
            book = book.copy(millis = book.tracks.last().millis)
            return finish()
        }
        load(next, 0)
        if (current.value.sleep == Sleep.ChapterEnd) finish()
    }

    private fun begin() {
        val media = player ?: return
        media.start()
        media.playbackParams = media.playbackParams.setSpeed(current.value.rate)
        ticker?.cancel()
        ticker = app.scope.launch(Dispatchers.Main) {
            launch { followSound() }
            tick()
        }
    }

    private suspend fun followSound() {
        while (true) {
            delay(SOUND_CHECK_MILLIS)
            showLine()
            val position = position()
            val end = silences.firstOrNull { position in it }?.last
                ?: skippedUntil(position)
                ?: continue
            player?.seekTo(end, MediaPlayer.SEEK_CLOSEST)
        }
    }

    private fun skippedUntil(position: Long): Long? {
        val start = book.millisAt(book.track, 0)
        return timeline?.skipped
            ?.firstOrNull { start + position in it.from until it.until }
            ?.let { minOf(it.until - start, book.tracks[book.track].millis) }
    }

    private fun scanSilences() {
        scanning?.cancel()
        val found = mutableListOf<LongRange>()
        silences = found
        val scanned = source?.takeIf { ready && current.value.skipSilence } ?: return
        if (scanned.isStreamed && scanned.cache == null) return
        val from = book.millis
        scanning = app.scope.launch(Dispatchers.IO) {
            val active = { isActive }
            runCatching {
                val levels = app.decodedLevels(scanned, from, active)
                    .onEach { waitForPlayback(it.millis, active) }
                silences(levels).forEach { withContext(Dispatchers.Main) { found += it } }
            }
        }
    }

    private fun waitForPlayback(millis: Long, active: () -> Boolean) {
        while (active() && millis > book.millis + SCAN_LEAD_MILLIS) {
            Thread.sleep(SCAN_WAIT_MILLIS)
        }
    }

    private fun boost() {
        enhancer?.release()
        enhancer = null
        val media = player ?: return
        if (!current.value.boost) return
        enhancer = runCatching {
            LoudnessEnhancer(media.audioSessionId).apply {
                setTargetGain(BOOST_MILLIBELS)
                enabled = true
            }
        }.getOrNull()
    }

    fun setSkipSilence(enabled: Boolean) {
        current.update { it.copy(skipSilence = enabled) }
        val uncached = source?.let { it.isStreamed && it.cache == null } == true
        if (enabled && uncached) load(book.track, position()) else scanSilences()
        saveSettings { it.copy(skipSilence = enabled) }
    }

    fun setBoost(enabled: Boolean) {
        current.update { it.copy(boost = enabled) }
        boost()
        saveSettings { it.copy(volumeBoost = enabled) }
    }

    private fun releasePlayer() {
        scanning?.cancel()
        silences = mutableListOf()
        enhancer?.release()
        enhancer = null
        player?.release()
        player = null
        ready = false
        source?.cache?.close()
        source = null
    }

    private suspend fun tick() {
        var seconds = 0
        while (true) {
            delay(POSITION_MILLIS)
            val chapter = book.chapterAt(book.second)
            val before = book.second
            book = book.copy(millis = position())
            moved()
            countHeard(heardSeconds(before, book.second))
            val ended = book.chapterAt(book.second) != chapter
            if (ended && current.value.sleep == Sleep.ChapterEnd) return finish()
            player?.setVolume(volume, volume)
            if (++seconds % SAVE_EVERY_SECONDS == 0) save()
        }
    }

    private fun countHeard(seconds: Int) {
        heard += seconds
        val pages = pagesHeard(heard)
        if (pages == 0) return
        heard -= secondsOfPages(pages)
        app.scope.launch { app.library.addPagesRead(pages) }
    }

    private fun position() =
        player?.takeIf { ready }?.currentPosition?.toLong() ?: book.millis

    private fun moved() {
        val second = book.second
        val rate = current.value.rate
        current.update {
            it.copy(
                index = second,
                chapter = book.chapterTitleAt(second),
                secondsLeft = ((book.seconds - second) / rate).toLong(),
            )
        }
        showLine()
    }

    override fun play() {
        if (book.tracks.isEmpty() || current.value.failed) return
        startPlaying()
        if (ready) begin()
    }

    override fun pause() {
        ticker?.cancel()
        if (ready && player?.isPlaying == true) player?.pause()
        book = book.copy(millis = position())
        moved()
        stopPlaying()
        save()
    }

    override fun seek(index: Int) {
        val target = book.at(index.coerceIn(0, book.seconds))
        if (target.track != book.track || !ready) {
            load(target.track, target.millis)
        } else {
            book = target
            player?.seekTo(target.millis.toInt())
            moved()
            scanSilences()
        }
        if (!current.value.playing) save()
    }

    override fun skip(delta: Int) = seek(current.value.index + delta * SKIP_SECONDS)

    override fun skipChapter(delta: Int) {
        val index = current.value.index
        val starts = book.chapters.map { it.first }
        val target = if (delta > 0) {
            starts.firstOrNull { it > index } ?: return
        } else {
            starts.lastOrNull { it < index - RESTART_SECONDS } ?: 0
        }
        seek(target)
    }

    override fun setRate(rate: Float) {
        current.update { it.copy(rate = rate) }
        val media = player
        if (ready && media != null && media.isPlaying) {
            media.playbackParams = media.playbackParams.setSpeed(rate)
        }
        moved()
        val work = current.value.work
        app.scope.launch { app.library.changeAudiobook(work) { it.copy(rate = rate) } }
    }

    fun addBookmark(note: String) {
        val (work, second) = current.value.let { it.work to it.index }
        app.scope.launch {
            app.library.changeAudiobook(work) { it.bookmarked(second, note) }
        }
    }

    fun removeBookmark(second: Int) {
        val work = current.value.work
        app.scope.launch { app.library.changeAudiobook(work) { it.unbookmarked(second) } }
    }

    private fun save() {
        val work = current.value.work
        val (track, millis) = book.track to book.millis
        if (book.tracks.isEmpty()) return
        app.scope.launch { app.library.saveAudioPosition(work, track, millis) }
    }

    override fun stop() {
        ticker?.cancel()
        loading?.cancel()
        if (current.value.active) {
            book = book.copy(millis = position())
            save()
        }
        releasePlayer()
        reading?.cancel()
        timeline = null
        book = Audiobook(emptyList())
        release()
    }
}
