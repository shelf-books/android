// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf

import android.speech.tts.TextToSpeech
import android.util.Log
import dev.tn3w.shelf.data.Chapter
import dev.tn3w.shelf.data.Document
import dev.tn3w.shelf.data.Passage
import dev.tn3w.shelf.data.PocketModel
import dev.tn3w.shelf.data.PocketText
import dev.tn3w.shelf.data.Progress
import dev.tn3w.shelf.data.Settings
import dev.tn3w.shelf.data.Sleep
import dev.tn3w.shelf.data.Spoken
import dev.tn3w.shelf.data.chapterStarts
import dev.tn3w.shelf.data.ggufMetadata
import dev.tn3w.shelf.data.languageOf
import dev.tn3w.shelf.data.pocketVoices
import dev.tn3w.shelf.data.secondsLeft
import dev.tn3w.shelf.data.speechOf
import dev.tn3w.shelf.data.textOf
import dev.tn3w.shelf.data.voicePool
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

private const val POCKET_THREADS = 4
private const val LOG_TAG = "Narrator"

class Source(
    val passages: List<Passage>,
    val chapters: List<Chapter>,
    val progress: Progress,
    val progressAt: (Int) -> Progress,
) {
    val start get() = startOf(passages, progress)
}

private fun startOf(passages: List<Passage>, progress: Progress) = passages
    .indexOfFirst {
        it.section > progress.section ||
            (it.section == progress.section && it.offset >= progress.offset)
    }
    .coerceAtLeast(0)

fun sourceOf(document: Document, progress: Progress): Source? {
    val text = textOf(document) ?: return null
    val passages = speechOf(text)
    if (passages.isEmpty()) return null
    val opened = progress.placedIn(text)
    val start = startOf(passages, opened)
    return Source(passages, text.chapters, opened) { index ->
        val passage = passages[index]
        val page = opened.pageAt(index, start, passages.size)
        opened.copy(
            section = passage.section,
            offset = passage.offset,
            page = if (text.paged) passage.section else page,
            listened = false,
            spoken = passage.text.length,
            read = null,
        )
    }
}

class Narrator(app: ShelfApp) :
    Playback(app),
    SpeechEvents {
    private var source: Source? = null
    private var passages = emptyList<Passage>()
    private var chapters = emptyList<Pair<Chapter, Int>>()

    @Volatile private var output: SpeechOutput? = null
    private var voicing: Voicing? = null
    private var casting: Job? = null
    private var language = ""

    @Volatile private var generation = 0
    private var anchor = 0
    private var queued = 0
    private var pending = false

    fun open(work: Int, title: String, loaded: Source) {
        val now = current.value
        if (now.work == work && now.busy && !lacksVoice()) return
        stop()
        app.stopOthers(this)
        source = loaded
        passages = loaded.passages
        chapters = chapterStarts(passages, loaded.chapters)
        language = languageOf(passages) ?: Locale.getDefault().language
        val start = now.index.takeIf { now.work == work && now.active }
            ?: loaded.start
        current.value = Narration(work = work, title = title, loading = true)
        app.scope.launch(Dispatchers.Main) {
            val settings = app.library.settings.first()
            if (current.value.work != work) return@launch
            current.update {
                it.copy(
                    rate = settings.speechRate,
                    voice = settings.speechVoice,
                    characterVoices = settings.characterVoices,
                    canVoiceCharacters = app.models.installed("speaker") != null,
                )
            }
            if (settings.characterVoices) startVoicing(work)
            val pocket = withContext(Dispatchers.IO) { pocketOutput(settings) }
            pocket?.let { ready(work, it, start) } ?: createTts(work, settings, start)
        }
    }

    private fun pocketOutput(settings: Settings): SpeechOutput? {
        val model = app.models.installed("tts", language) ?: return null
        return runCatching {
            val file = app.models.fileOf(model)
            val metadata = ggufMetadata(file)
            val text = checkNotNull(PocketText.from(metadata)) { "unsupported tokenizer" }
            val names = pocketVoices(metadata).toSet()
            val pool = voicePool(model).filter { it.id in names }
            check(pool.isNotEmpty()) { "no voices in ${file.name}" }
            val engine = checkNotNull(PocketModel.open(file, POCKET_THREADS)) {
                "cannot load ${file.name}"
            }
            PocketOutput(engine, text, this, pool, settings.speechVoice)
        }.onFailure { Log.w(LOG_TAG, "natural voices unavailable", it) }.getOrNull()
    }

    private fun createTts(work: Int, settings: Settings, start: Int) {
        var engine: TextToSpeech? = null
        engine = TextToSpeech(app) { status ->
            val tts = engine
            if (status != TextToSpeech.SUCCESS || tts == null) {
                current.update { it.copy(loading = false, failed = true) }
                return@TextToSpeech
            }
            val locale = Locale.forLanguageTag(language)
            val result = tts.setLanguage(locale)
            val missing = result == TextToSpeech.LANG_MISSING_DATA ||
                result == TextToSpeech.LANG_NOT_SUPPORTED
            val voices = tts.voices.orEmpty()
                .filter { it.locale.language == locale.language }
            current.update { it.copy(missingVoice = missing) }
            ready(work, TtsOutput(tts, this, voices, settings.speechVoice), start)
        }
    }

    private fun ready(work: Int, created: SpeechOutput, start: Int) {
        if (!current.value.loading || current.value.work != work) return created.close()
        output = created
        created.setRate(current.value.rate)
        moveTo(start)
        current.update {
            it.copy(
                loading = false,
                count = passages.size,
                voices = created.voices,
                voice = created.narrator,
                natural = created is PocketOutput,
            )
        }
        watchCast()
        if (pending) resume()
    }

    private fun startVoicing(work: Int) {
        val model = app.models.installed("speaker") ?: return
        voicing = Voicing(app, work, passages, app.models.fileOf(model)) {
            output?.starving == true
        }
        watchCast()
    }

    private fun watchCast() {
        val voices = voicing ?: return
        val speech = output ?: return
        casting?.cancel()
        casting = app.scope.launch(Dispatchers.Main) {
            voices.characters.collect { characters ->
                speech.recast(characters)
                current.update { it.copy(speakers = characters.size - 1) }
            }
        }
    }

    override fun started(tag: Int, index: Int) {
        app.scope.launch(Dispatchers.Main) { if (tag == generation) started(index) }
    }

    override fun done(tag: Int, index: Int) {
        app.scope.launch(Dispatchers.Main) { if (tag == generation) finished(index) }
    }

    private fun started(index: Int) {
        moveTo(index)
        enqueueAhead()
        save()
    }

    private fun finished(index: Int) {
        val next = index + 1
        if (next < passages.size && !sleepsBefore(next)) return
        moveTo(next.coerceAtMost(passages.lastIndex))
        finish()
    }

    private fun sleepsBefore(index: Int) = current.value.sleep == Sleep.ChapterEnd &&
        index > anchor && chapters.any { it.second == index }

    private fun moveTo(index: Int) {
        val passage = passages.getOrNull(index) ?: return
        val chapter = chapters.lastOrNull { it.second <= index }?.first?.title.orEmpty()
        val rate = current.value.rate
        voicing?.follow(index)
        current.update {
            it.copy(
                index = index,
                text = passage.text,
                section = passage.section,
                offset = passage.offset,
                chapter = chapter,
                secondsLeft = secondsLeft(passages, index, rate),
            )
        }
    }

    private fun lineAt(index: Int): Line {
        val voices = voicing
        val plain = listOf(Spoken(passages[index].text, null))
        return Line(
            isReady = { voices?.knowsSpeakers(index) ?: true },
            segments = { voices?.segments(index) ?: plain },
        )
    }

    private fun enqueueAhead() {
        val speech = output ?: return
        val last = (current.value.index + speech.ahead).coerceAtMost(passages.lastIndex)
        while (queued <= last && !sleepsBefore(queued)) {
            speech.speak(generation, queued, lineAt(queued))
            queued++
        }
    }

    private fun lacksVoice() =
        current.value.lacksVoice(app.models.installed("tts", language) != null)

    override fun play() {
        val loaded = source
        if (loaded != null && lacksVoice()) {
            current.value.run { open(work, title, loaded) }
        }
        resume()
    }

    private fun resume() {
        if (output == null) {
            pending = true
            return
        }
        pending = false
        startPlaying()
        val owner = ++generation
        val index = current.value.index
        app.scope.launch(Dispatchers.Main) {
            current.update { it.copy(preparing = true) }
            voicing?.awaitReady(index)
            current.update { it.copy(preparing = false) }
            if (owner == generation && current.value.playing) {
                speakFrom(current.value.index)
            }
        }
    }

    override fun pause() {
        pending = false
        generation++
        output?.stop()
        stopPlaying()
        save()
    }

    private fun speakFrom(index: Int) {
        generation++
        anchor = index
        queued = index
        output?.stop()
        enqueueAhead()
    }

    override fun seek(index: Int) {
        val target = index.coerceIn(0, passages.lastIndex.coerceAtLeast(0))
        moveTo(target)
        if (current.value.playing) speakFrom(target) else save()
    }

    override fun skip(delta: Int) = seek(current.value.index + delta)

    override fun skipChapter(delta: Int) {
        val index = current.value.index
        val starts = chapters.map { it.second }
        val target = if (delta > 0) {
            starts.firstOrNull { it > index }
        } else {
            starts.lastOrNull { it < index - 1 } ?: 0
        }
        seek(target ?: passages.lastIndex)
    }

    override fun setRate(rate: Float) {
        output?.setRate(rate)
        current.update { it.copy(rate = rate) }
        moveTo(current.value.index)
        saveSettings { it.copy(speechRate = rate) }
        if (current.value.playing && output is TtsOutput) speakFrom(current.value.index)
    }

    fun setVoice(name: String) {
        val speech = output ?: return
        speech.setNarrator(name)
        current.update { it.copy(voice = speech.narrator) }
        saveSettings { it.copy(speechVoice = name) }
        if (current.value.playing) speakFrom(current.value.index)
    }

    fun setCharacterVoices(enabled: Boolean) {
        current.update { it.copy(characterVoices = enabled) }
        saveSettings { it.copy(characterVoices = enabled) }
        stopVoicing()
        output?.recast(emptyList())
        current.update { it.copy(speakers = 0) }
        if (enabled && current.value.work != 0) startVoicing(current.value.work)
        if (current.value.playing) speakFrom(current.value.index)
    }

    private fun stopVoicing() {
        casting?.cancel()
        voicing?.close()
        voicing = null
    }

    override fun setSleep(sleep: Sleep) {
        anchor = current.value.index
        super.setSleep(sleep)
        if (current.value.playing && !current.value.preparing) enqueueAhead()
    }

    private fun save() {
        val loaded = source ?: return
        val now = current.value
        if (now.index !in passages.indices) return
        val progress = loaded.progressAt(now.index)
        app.scope.launch { app.library.saveListened(now.work, progress) }
    }

    override fun stop() {
        pending = false
        generation++
        if (current.value.active) save()
        stopVoicing()
        output?.close()
        output = null
        release()
    }
}
