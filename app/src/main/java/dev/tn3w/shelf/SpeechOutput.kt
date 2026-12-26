// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf

import android.media.AudioFormat
import android.media.AudioTrack
import android.media.PlaybackParams
import android.os.Bundle
import android.os.Process
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import dev.tn3w.shelf.data.Age
import dev.tn3w.shelf.data.Cast
import dev.tn3w.shelf.data.Casting
import dev.tn3w.shelf.data.Character
import dev.tn3w.shelf.data.Gender
import dev.tn3w.shelf.data.POCKET_RATE
import dev.tn3w.shelf.data.PocketChunk
import dev.tn3w.shelf.data.PocketModel
import dev.tn3w.shelf.data.PocketText
import dev.tn3w.shelf.data.Spoken
import dev.tn3w.shelf.data.Voice
import dev.tn3w.shelf.data.castOf
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread
import android.speech.tts.Voice as SystemVoice

private const val BUFFER_SECONDS = 1
private const val FULL_SECONDS = 30
private const val REFILL_SECONDS = 20
private const val LOW_SECONDS = 10
private const val RECOVERY_SECONDS = 5
private const val POLL_MILLIS = 40L
private const val PARAGRAPH_PAUSE = 0.25f

data class SpeechVoice(
    val name: String,
    val label: String,
    val group: String = "",
    val credit: String = "",
)

private fun voiceLabel(id: String) =
    id.split('_').joinToString(" ") { it.replaceFirstChar(Char::uppercase) }

interface SpeechEvents {
    val volume: Float

    fun started(tag: Int, index: Int)

    fun done(tag: Int, index: Int)
}

class Line(val isReady: () -> Boolean, val segments: () -> List<Spoken>)

interface SpeechOutput {
    val ahead: Int

    val starving: Boolean

    val voices: List<SpeechVoice>

    val narrator: String

    fun speak(tag: Int, index: Int, line: Line)

    fun stop()

    fun setRate(rate: Float)

    fun setNarrator(name: String)

    fun recast(characters: List<Character>)

    fun close()
}

private class Caster(private val pool: List<Voice>, narrator: Voice) {
    var narrator = narrator
        private set
    private var characters = emptyList<Character>()

    @Volatile private var cast = Cast(Casting(narrator), emptyMap())

    fun recast(updated: List<Character>, voice: Voice = narrator) {
        if (updated == characters && voice == narrator) return
        characters = updated
        narrator = voice
        cast = castOf(updated, pool, voice)
    }

    fun narrate(name: String) {
        pool.firstOrNull { it.id == name }?.let { recast(characters, it) }
    }

    fun castingOf(speaker: String?): Casting {
        if (speaker == null) return cast.narrator
        val entry = cast.speakers.entries.firstOrNull { it.key.name == speaker }
        return entry?.value ?: cast.narrator
    }
}

private fun speechTrack(mode: Int) = AudioTrack.Builder()
    .setAudioAttributes(SPEECH_ATTRIBUTES)
    .setAudioFormat(
        AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
            .setSampleRate(POCKET_RATE)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build(),
    )
    .setBufferSizeInBytes(POCKET_RATE * 4 * BUFFER_SECONDS)
    .setTransferMode(mode)
    .build()

private fun mediaButtonTrack() = speechTrack(AudioTrack.MODE_STATIC).apply {
    val silence = FloatArray(POCKET_RATE * BUFFER_SECONDS)
    write(silence, 0, silence.size, AudioTrack.WRITE_BLOCKING)
    setLoopPoints(0, silence.size, -1)
}

class TtsOutput(
    private val engine: TextToSpeech,
    private val events: SpeechEvents,
    available: List<SystemVoice>,
    chosen: String,
) : SpeechOutput {
    private val system = available.sortedWith(
        compareBy({ it.isNetworkConnectionRequired }, { -it.quality }, { it.name }),
    )
    private val pool = system.map { Voice(it.name, Gender.Unknown, Age.Adult) }
    private val caster = Caster(
        pool,
        pool.firstOrNull { it.id == chosen }
            ?: pool.firstOrNull { it.id == engine.voice?.name }
            ?: Voice(engine.voice?.name.orEmpty(), Gender.Unknown, Age.Adult),
    )

    private val mediaButtonTrack = mediaButtonTrack()

    override val ahead = 3

    override val starving = false

    override val voices = system.mapIndexed { index, voice ->
        val country = voice.locale.displayCountry.ifBlank { voice.locale.displayName }
        SpeechVoice(voice.name, "${index + 1}", country)
    }

    override val narrator get() = caster.narrator.id

    init {
        engine.setAudioAttributes(SPEECH_ATTRIBUTES)
        engine.setOnUtteranceProgressListener(
            object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String) {
                    val (tag, index, part) = partsOf(utteranceId)
                    if (part == 0) events.started(tag, index)
                }

                override fun onDone(utteranceId: String) {
                    val (tag, index, part, count) = partsOf(utteranceId)
                    if (part == count - 1) events.done(tag, index)
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String) = onDone(utteranceId)
            },
        )
    }

    override fun speak(tag: Int, index: Int, line: Line) {
        mediaButtonTrack.play()
        val params = Bundle().apply {
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, events.volume)
        }
        val segments = line.segments()
        segments.forEachIndexed { part, segment ->
            val casting = caster.castingOf(segment.speaker)
            system.firstOrNull { it.name == casting.voice.id }?.let { engine.voice = it }
            engine.setPitch(casting.pitch)
            val id = "$tag:$index:$part:${segments.size}"
            engine.speak(segment.text, TextToSpeech.QUEUE_ADD, params, id)
        }
    }

    private fun partsOf(utteranceId: String) = utteranceId.split(':').map(String::toInt)

    override fun stop() {
        engine.stop()
        mediaButtonTrack.pause()
    }

    override fun setRate(rate: Float) {
        engine.setSpeechRate(rate)
    }

    override fun setNarrator(name: String) = caster.narrate(name)

    override fun recast(characters: List<Character>) = caster.recast(characters)

    override fun close() {
        engine.shutdown()
        mediaButtonTrack.release()
    }
}

private class Request(val tag: Int, val index: Int, val line: Line)

private class Effort {
    var frames = 0
    private var nanos = 0L
    val millis get() = nanos / 1_000_000

    fun <T> measure(block: () -> T): T {
        val started = System.nanoTime()
        return block().also { nanos += System.nanoTime() - started }
    }
}

private class Due(val frame: Long, val marker: Marker)

class PocketOutput(
    private val model: PocketModel,
    private val text: PocketText,
    private val events: SpeechEvents,
    private val pool: List<Voice>,
    chosen: String,
) : SpeechOutput {
    private val caster = Caster(
        pool,
        pool.firstOrNull { it.id == chosen }
            ?: pool.firstOrNull { it.gender == Gender.Male && it.age == Age.Adult }
            ?: pool.first(),
    )
    private val queue = LinkedBlockingQueue<Request>()
    private val reserve =
        SpeechReserve(FULL_SECONDS * POCKET_RATE, REFILL_SECONDS * POCKET_RATE)
    private val due = ArrayDeque<Due>()
    private val track = speechTrack(AudioTrack.MODE_STREAM)

    @Volatile private var tag = 0

    @Volatile private var generating = false
    private var written = 0L
    private var base = 0L
    private var seed = 1L
    private var gaps = 0
    private val workers = listOf(
        worker("pocket", Process.THREAD_PRIORITY_FOREGROUND) { generate(queue.take()) },
        worker("pocket-player", Process.THREAD_PRIORITY_AUDIO) { play() },
    )

    override val ahead = 24

    override val starving get() = generating && isLow()

    override val voices = pool.map {
        SpeechVoice(it.id, voiceLabel(it.id), credit = it.credit)
    }

    override val narrator get() = caster.narrator.id

    private fun worker(name: String, priority: Int, step: () -> Unit) =
        thread(name = name) {
            runCatching { Process.setThreadPriority(priority) }
            try {
                while (true) step()
            } catch (_: InterruptedException) {
                return@thread
            }
        }

    override fun speak(tag: Int, index: Int, line: Line) {
        this.tag = tag
        queue += Request(tag, index, line)
    }

    override fun stop() {
        queue.clear()
        tag = -1
        reserve.clear()
        synchronized(track) {
            track.pause()
            track.flush()
            due.clear()
            written = 0
            base = head()
        }
    }

    override fun setRate(rate: Float) {
        synchronized(track) { track.playbackParams = PlaybackParams().setSpeed(rate) }
    }

    override fun setNarrator(name: String) = caster.narrate(name)

    override fun recast(characters: List<Character>) = caster.recast(characters)

    override fun close() {
        stop()
        workers.forEach(Thread::interrupt)
        workers.forEach(Thread::join)
        track.release()
        model.close()
    }

    private fun holds(seconds: Int) = reserve.frames >= seconds * POCKET_RATE

    private fun isLow() = !holds(LOW_SECONDS)

    private fun generate(request: Request) {
        if (request.tag != tag) return
        generating = true
        try {
            render(request)
        } finally {
            generating = false
        }
    }

    private fun render(request: Request) {
        val isWanted = { request.tag == tag }
        val canWait = { isWanted() && !isLow() }
        while (canWait() && !request.line.isReady()) Thread.sleep(POLL_MILLIS)
        val start = Marker(request.tag, request.index, start = true)
        if (!reserve.put(start, isWanted)) return
        val effort = Effort()
        for (segment in request.line.segments()) {
            val voice = caster.castingOf(segment.speaker).voice.id
            for (chunk in text.chunks(segment.text)) {
                if (!say(chunk, voice, request.tag, effort)) return
            }
        }
        val pause = FloatArray((POCKET_RATE * PARAGRAPH_PAUSE).toInt())
        reserve.put(Sound(request.tag, pause), isWanted)
        reserve.put(Marker(request.tag, request.index, start = false), isWanted)
        report(effort)
    }

    private fun say(
        chunk: PocketChunk,
        voice: String,
        owner: Int,
        effort: Effort,
    ): Boolean {
        val isWanted = { owner == tag }
        if (!isWanted() ||
            !effort.measure { model.start(voice, chunk, seed++) }
        ) {
            return false
        }
        while (true) {
            val samples = effort.measure { model.next() } ?: return true
            effort.frames += samples.size
            if (!reserve.put(Sound(owner, samples.copyOf()), isWanted)) return false
        }
    }

    private fun report(effort: Effort) = Log.d(
        "PocketOutput",
        "${effort.frames * 1000L / POCKET_RATE} ms of speech in ${effort.millis} ms, " +
            "${reserve.frames / POCKET_RATE} s in reserve, ${track.underrunCount} gaps",
    )

    private fun recoverFromGap() {
        if (track.underrunCount == gaps) return
        gaps = track.underrunCount
        val owner = tag
        val isStillWanted = { owner == tag && generating }
        while (isStillWanted() && !holds(RECOVERY_SECONDS)) Thread.sleep(POLL_MILLIS)
    }

    private fun play() {
        recoverFromGap()
        val waiting = synchronized(track) { due.isNotEmpty() }
        when (val piece = reserve.take(if (waiting) POLL_MILLIS else Long.MAX_VALUE)) {
            is Sound -> write(piece)

            is Marker -> synchronized(track) {
                if (piece.tag == tag) due += Due(written, piece)
            }

            null -> Unit
        }
        fire()
    }

    private fun write(sound: Sound) {
        val samples = sound.samples
        var offset = 0
        while (offset < samples.size) {
            val count = synchronized(track) {
                if (sound.tag != tag) return
                track.setVolume(events.volume)
                if (track.playState != AudioTrack.PLAYSTATE_PLAYING) track.play()
                val mode = AudioTrack.WRITE_NON_BLOCKING
                track.write(samples, offset, samples.size - offset, mode)
                    .also { if (it > 0) written += it }
            }
            if (count < 0) return
            offset += count
            fire()
            if (offset < samples.size) Thread.sleep(POLL_MILLIS)
        }
    }

    private fun head() = track.playbackHeadPosition.toLong() and 0xffffffffL

    private fun fire() {
        val reached = synchronized(track) {
            val head = head() - base
            val count =
                due.indexOfFirst { it.frame > head }.takeIf { it >= 0 } ?: due.size
            List(count) { due.removeFirst().marker }
        }
        for (marker in reached) {
            if (marker.start) {
                events.started(marker.tag, marker.index)
            } else {
                events.done(marker.tag, marker.index)
            }
        }
    }
}
