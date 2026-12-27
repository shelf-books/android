// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.ui

import android.text.format.DateUtils
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.CreateDocument
import androidx.activity.result.contract.ActivityResultContracts.OpenMultipleDocuments
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.automirrored.rounded.Toc
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tn3w.shelf.AudiobookPlayer
import dev.tn3w.shelf.Narration
import dev.tn3w.shelf.Narrator
import dev.tn3w.shelf.Playback
import dev.tn3w.shelf.R
import dev.tn3w.shelf.ShelfApp
import dev.tn3w.shelf.SpeechVoice
import dev.tn3w.shelf.data.AudioBookmark
import dev.tn3w.shelf.data.Audiobook
import dev.tn3w.shelf.data.Book
import dev.tn3w.shelf.data.EPUB_TYPE
import dev.tn3w.shelf.data.SLEEP_MINUTES
import dev.tn3w.shelf.data.SPEECH_RATES
import dev.tn3w.shelf.data.Sleep
import dev.tn3w.shelf.data.Timeline
import dev.tn3w.shelf.data.toBook
import kotlin.math.roundToInt

private val SLEEP_OPTIONS =
    listOf(Sleep.Off) + SLEEP_MINUTES.map { Sleep.After(it) } + Sleep.ChapterEnd
private val DETAILS_HEIGHT = 440.dp

private enum class Choosing { Speed, Sleep, Voice, Bookmarks }

class Heard(val state: Narration, val playback: Playback) {
    val isAudio get() = playback is AudiobookPlayer
}

@Composable
fun heardOf(work: Int): Heard? {
    val app = shelfApp()
    val speech by app.narrator.state.collectAsStateWithLifecycle()
    val audio by app.audiobooks.state.collectAsStateWithLifecycle()
    return listOf(audio to app.audiobooks, speech to app.narrator)
        .firstOrNull { (state) -> state.work == work && (state.busy || state.failed) }
        ?.let { (state, playback) -> Heard(state, playback) }
}

@Composable
fun MiniPlayer(narrator: Narrator, audiobooks: AudiobookPlayer, onOpen: () -> Unit) {
    val speech by narrator.state.collectAsStateWithLifecycle()
    val audio by audiobooks.state.collectAsStateWithLifecycle()
    val state = if (audio.busy) audio else speech
    if (!state.busy) return
    val playback = if (audio.busy) audiobooks else narrator
    val saved by shelfViewModel().saved.collectAsStateWithLifecycle()
    val book = remember(saved, state.work) {
        saved?.firstOrNull { it.work == state.work }?.toBook()
    }
    val colors = Look.colors
    val ring by animateColorAsState(if (state.playing) colors.accent else colors.faint)
    val sweep by animateFloatAsState(progressOf(state) * 360f)
    val toggle = if (state.playing) R.string.pause else R.string.play
    Box(
        Modifier.size(48.dp)
            .clip(CircleShape)
            .combinedClickable(
                onClickLabel = stringResource(toggle),
                onLongClickLabel = stringResource(R.string.open_player),
                onLongClick = onOpen,
                onDoubleClick = onOpen,
                onClick = playback::toggle,
            )
            .drawBehind { progressRing(colors.line, ring, sweep) },
        contentAlignment = Alignment.Center,
    ) { book?.let { BookCover(it, 20.dp, lift = 0.dp) } }
}

private fun progressOf(state: Narration) =
    if (state.count > 0) state.index / state.count.toFloat() else 0f

private fun DrawScope.progressRing(track: Color, ring: Color, sweep: Float) {
    val stroke = 2.5.dp.toPx()
    val inset = stroke / 2 + 2.dp.toPx()
    val topLeft = Offset(inset, inset)
    val area = Size(size.width - inset * 2, size.height - inset * 2)
    drawArc(track, 0f, 360f, false, topLeft, area, style = Stroke(stroke))
    val line = Stroke(stroke, cap = StrokeCap.Round)
    drawArc(ring, -90f, sweep, false, topLeft, area, style = line)
}

@Composable
fun ListenDock(
    work: Int,
    title: String,
    heard: Heard?,
    expanded: Boolean,
    showSpoken: Boolean,
    onExpand: (Boolean) -> Unit,
    onSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val active = heard?.state?.active == true
    Column(modifier.animateContentSize().padding(horizontal = 8.dp, vertical = 2.dp)) {
        if (expanded && active) {
            DockDetails(
                work,
                title,
                heard,
                showSpoken,
                onSettings,
                Modifier.heightIn(max = DETAILS_HEIGHT)
                    .verticalScroll(rememberScrollState()),
            )
        }
        DockRow(title, heard) {
            if (heard == null) return@DockRow
            if (heard.state.failed) return@DockRow Failed(work, title, heard, onSettings)
            if (!active) return@DockRow
            Step(heard, forward = false)
            Step(heard, forward = true)
            val more = if (expanded) R.string.show_less else R.string.more
            val arrow = Icons.Rounded.run { if (expanded) ExpandMore else ExpandLess }
            IconAction(arrow, stringResource(more)) { onExpand(!expanded) }
        }
    }
}

@Composable
private fun DockRow(title: String, heard: Heard?, actions: @Composable () -> Unit) {
    val state = heard?.state
    Row(
        Modifier.fillMaxWidth().heightIn(min = 52.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PlayButton(heard, 48.dp)
        Column(Modifier.weight(1f).padding(horizontal = 10.dp, vertical = 6.dp)) {
            Text(
                state?.chapter?.ifBlank { null } ?: title,
                style = Look.type.label,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            status(heard)?.let {
                val failed = state?.failed == true
                val color = if (failed) Look.colors.danger else Look.colors.soft
                Text(it, color = color, style = Look.type.note, maxLines = 1)
            }
        }
        actions()
    }
}

@Composable
private fun Failed(work: Int, title: String, heard: Heard, onSettings: () -> Unit) {
    if (heard.isAudio) {
        ListenMenu(work, title, isAudio = true, onSettings)
    } else {
        val settings = stringResource(R.string.voice_settings)
        val tint = Look.colors.soft
        IconAction(Icons.Rounded.Tune, settings, tint = tint, onClick = onSettings)
    }
    StopAction(heard)
}

@Composable
private fun StopAction(heard: Heard) {
    val stop = stringResource(R.string.stop)
    IconAction(Icons.Rounded.Close, stop, tint = Look.colors.soft) {
        heard.playback.stop()
    }
}

@Composable
private fun status(heard: Heard?): String? {
    val state = heard?.state ?: return null
    if (state.failed) return stringResource(failureOf(heard))
    return if (state.active) timeLeft(state) else null
}

@Composable
private fun timeLeft(state: Narration): String {
    val locale = LocalConfiguration.current.locales[0]
    return stringResource(R.string.time_left, duration(state.secondsLeft, locale))
}

private fun failureOf(heard: Heard) =
    if (heard.isAudio) R.string.no_audio else R.string.listen_failed

@Composable
private fun PlayButton(heard: Heard?, size: Dp) {
    val colors = Look.colors
    val state = heard?.state
    val playback = heard?.playback
    val sweep by animateFloatAsState(state?.let(::progressOf)?.times(360f) ?: 0f)
    Box(Modifier.size(size), contentAlignment = Alignment.Center) {
        when {
            state?.failed == true ->
                Icon(
                    Icons.Rounded.ErrorOutline, null, Modifier.size(26.dp),
                    colors.danger,
                )

            state == null || playback == null || !state.active -> Ring(null)

            else -> Box(
                Modifier.fillMaxSize().drawBehind {
                    progressRing(colors.line, colors.accent, sweep)
                },
                contentAlignment = Alignment.Center,
            ) { PlayCircle(state.playing, size - 12.dp, playback::toggle) }
        }
    }
}

@Composable
private fun PlayCircle(playing: Boolean, size: Dp, onClick: () -> Unit) {
    val colors = Look.colors
    val label = if (playing) R.string.pause else R.string.play
    val icon = if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow
    Box(
        Modifier.size(size)
            .clip(CircleShape)
            .background(colors.accent)
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Icon(icon, stringResource(label), Modifier.size(size / 2), colors.onAccent) }
}

private val PREVIOUS_SENTENCE =
    Icons.AutoMirrored.Rounded.KeyboardArrowLeft to R.string.previous_sentence
private val NEXT_SENTENCE =
    Icons.AutoMirrored.Rounded.KeyboardArrowRight to R.string.next_sentence
private val REWIND = Icons.Rounded.Replay10 to R.string.rewind
private val FAST_FORWARD = Icons.Rounded.Forward10 to R.string.fast_forward

@Composable
private fun Step(heard: Heard, forward: Boolean) {
    val (icon, label) = when {
        heard.isAudio -> if (forward) FAST_FORWARD else REWIND
        else -> if (forward) NEXT_SENTENCE else PREVIOUS_SENTENCE
    }
    IconAction(icon, stringResource(label)) {
        heard.playback.skip(if (forward) 1 else -1)
    }
}

@Composable
private fun ChapterStep(previous: Boolean, playback: Playback) {
    val icon = if (previous) Icons.Rounded.SkipPrevious else Icons.Rounded.SkipNext
    val label = if (previous) R.string.previous_chapter else R.string.next_chapter
    IconAction(icon, stringResource(label), tint = Look.colors.soft) {
        playback.skipChapter(if (previous) -1 else 1)
    }
}

@Composable
private fun DockDetails(
    work: Int,
    title: String,
    heard: Heard,
    showSpoken: Boolean,
    onSettings: () -> Unit,
    modifier: Modifier,
) {
    val state = heard.state
    val spaced = Arrangement.spacedBy(4.dp)
    Column(modifier.padding(top = 4.dp, bottom = 8.dp), verticalArrangement = spaced) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            val label = Modifier.weight(1f).padding(start = 10.dp)
            Eyebrow(stringResource(R.string.listening), label)
            ListenMenu(work, title, heard.isAudio, onSettings)
            StopAction(heard)
        }
        if (showSpoken) SpokenText(state)
        if (heard.playback is Narrator) VoiceStatus(state)
        readAlongStatus(work)?.let { Hint(it, Modifier.padding(horizontal = 12.dp)) }
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                ChapterStep(previous = true, heard.playback)
                Scrub(state, heard.playback, Modifier.weight(1f))
                ChapterStep(previous = false, heard.playback)
            }
            ProgressHints(state, Modifier.padding(horizontal = 12.dp))
        }
        Options(state, heard.playback)
    }
}

@Composable
private fun SpokenText(state: Narration) {
    if (state.text.isBlank()) return
    Text(
        state.text,
        Modifier.fillMaxWidth()
            .animateContentSize()
            .surface(Corners.well, Look.colors.sunken)
            .padding(16.dp),
        style = Look.type.body,
        maxLines = 4,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
fun ListenScreen(
    book: Book?,
    title: String,
    work: Int,
    onStart: () -> Unit,
    onBack: () -> Unit,
    onSettings: () -> Unit,
    onImport: () -> Unit,
) {
    val heard = heardOf(work)
    val library = shelfViewModel().library
    val ownCover by produceState<ByteArray?>(null, work) {
        value = library.ownCover(work)
    }
    CoverTheme(coverTone(book)) {
        Column(
            Modifier.fillMaxSize()
                .background(Look.colors.paper)
                .windowInsetsPadding(WindowInsets.systemBars)
                .verticalScroll(rememberScrollState()),
        ) {
            BackBar(onBack) {
                ListenMenu(work, title, isAudio = true, onSettings, onBack, onImport)
            }
            Column(
                Modifier.fillMaxWidth().readable().padding(horizontal = ScreenPadding),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(18.dp),
            ) {
                book?.let { BookCover(it, 200.dp, lift = 22.dp, image = ownCover) }
                Header(title, heard?.state)
                when {
                    heard == null -> PlayCircle(playing = false, 72.dp, onStart)
                    heard.state.failed -> Hint(stringResource(failureOf(heard)))
                    !heard.state.active -> Ring(null, Modifier.padding(28.dp))
                    else -> FullPlayer(heard)
                }
            }
        }
    }
}

@Composable
private fun Header(title: String, state: Narration?) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        val chapter = state?.chapter?.takeIf { it.isNotBlank() }
        Text(
            chapter ?: title,
            style = Look.type.heading,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (chapter != null) Hint(title, textAlign = TextAlign.Center)
    }
}

@Composable
private fun FullPlayer(heard: Heard) {
    val state = heard.state
    Column {
        Scrub(state, heard.playback)
        ProgressHints(state)
        Row(
            Modifier.fillMaxWidth().padding(top = 10.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ChapterStep(previous = true, heard.playback)
            Step(heard, forward = false)
            PlayCircle(state.playing, 72.dp, heard.playback::toggle)
            Step(heard, forward = true)
            ChapterStep(previous = false, heard.playback)
        }
    }
    Options(state, heard.playback)
}

@Composable
private fun ListenMenu(
    work: Int,
    title: String,
    isAudio: Boolean,
    onSettings: () -> Unit,
    onRemoved: () -> Unit = {},
    onImport: (() -> Unit)? = null,
) {
    val audiobooks = shelfApp().audiobooks
    var open by rememberSaveable { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) audiobooks.attach(work, title, uris)
    }
    val more = stringResource(R.string.more_options)
    IconAction(Icons.Rounded.MoreVert, more, tint = Look.colors.soft) { open = true }
    if (!open) return
    Sheet({ open = false }, title, padded = false) {
        fun choose(action: () -> Unit) {
            open = false
            action()
        }
        val settings = stringResource(R.string.voice_settings)
        OptionRow(settings, Icons.Rounded.Tune) { choose(onSettings) }
        onImport?.let {
            val import = stringResource(R.string.import_book)
            OptionRow(import, Icons.Rounded.FileOpen) { choose(it) }
        }
        if (isAudio) {
            ReadAlongRow(work, title) { choose(it) }
            val remove = stringResource(R.string.remove_audiobook)
            OptionRow(remove, Icons.Rounded.LinkOff) {
                choose {
                    audiobooks.detach(work)
                    onRemoved()
                }
            }
        } else {
            val add = stringResource(R.string.add_audiobook)
            OptionRow(add, Icons.Rounded.Headphones) {
                choose { picker.launch(arrayOf("audio/*")) }
            }
        }
    }
}

@Composable
private fun ReadAlongRow(work: Int, title: String, choose: (() -> Unit) -> Unit) {
    val app = shelfApp()
    val hasText by produceState(false, work) { value = app.library.hasText(work) }
    val timeline by produceState<Timeline?>(null, work) {
        app.library.watchTimeline(work).collect { value = it }
    }
    val exporter = rememberLauncherForActivityResult(CreateDocument(EPUB_TYPE)) { uri ->
        uri?.let { app.aligner.export(work, it) }
        choose {}
    }
    val model = app.aligner.model
    if (!hasText || model == null) return
    val running = readAlongStatus(work)
    if (running != null) {
        val stop = "${stringResource(R.string.stop)} · $running"
        return OptionRow(stop, Icons.Rounded.Close) { choose(app.aligner::stop) }
    }
    if (timeline?.isComplete == true) {
        val export = stringResource(R.string.read_along_export)
        return OptionRow(export, Icons.Rounded.SaveAlt) { exporter.launch("$title.epub") }
    }
    val installed by app.models.installed.collectAsStateWithLifecycle()
    val size = bytes(model.size).takeIf { model.folder !in installed }
    val start = listOfNotNull(stringResource(R.string.read_along), size)
    OptionRow(start.joinToString(" · "), Icons.AutoMirrored.Rounded.MenuBook) {
        choose { app.aligner.start(work) }
    }
}

@Composable
private fun readAlongStatus(work: Int): String? {
    val app = shelfApp()
    val state by app.aligner.state.collectAsStateWithLifecycle()
    val aligning = state?.takeIf { it.work == work } ?: return null
    val percent = aligning.share?.let { " ${(it * 100).toInt()} %" }.orEmpty()
    return stringResource(R.string.read_along_running) + percent
}

@Composable
private fun VoiceStatus(state: Narration) {
    if (state.missingVoice) {
        return Hint(stringResource(R.string.voice_missing), color = Look.colors.danger)
    }
    if (!state.characterVoices || !state.canVoiceCharacters) return
    val status = if (state.preparing) {
        stringResource(R.string.finding_speakers)
    } else {
        stringResource(R.string.speakers_found, state.speakers)
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(Icons.Rounded.Groups, null, Modifier.size(18.dp), Look.colors.soft)
        Hint("${stringResource(R.string.character_voices)} · $status")
    }
}

@Composable
private fun Scrub(state: Narration, playback: Playback, modifier: Modifier = Modifier) {
    var dragging by remember { mutableStateOf<Float?>(null) }
    Scrubber(
        value = dragging ?: state.index.toFloat(),
        onChange = { dragging = it },
        modifier = modifier,
        range = 0f..maxOf(1, state.count - 1).toFloat(),
        onFinished = {
            dragging?.let { playback.seek(it.roundToInt()) }
            dragging = null
        },
    )
}

@Composable
private fun ProgressHints(state: Narration, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        val percent = 100 * state.index / maxOf(1, state.count - 1)
        Hint("$percent%")
        Hint(timeLeft(state))
    }
}

@Composable
private fun Options(state: Narration, playback: Playback) {
    var choosing by remember { mutableStateOf<Choosing?>(null) }
    fun toggle(option: Choosing) {
        choosing = option.takeIf { it != choosing }
    }
    val voices = state.voices.takeIf { playback is Narrator && it.size > 1 }.orEmpty()
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
    ) {
        if (playback is AudiobookPlayer) ContentsTag(state, playback)
        val speed = choosing == Choosing.Speed
        Tag(rateLabel(state.rate), selected = speed, icon = Icons.Rounded.Speed) {
            toggle(Choosing.Speed)
        }
        val sleep = when (state.sleep) {
            is Sleep.After -> DateUtils.formatElapsedTime(state.sleepLeftSeconds)
            Sleep.Off -> stringResource(R.string.sleep_timer)
            Sleep.ChapterEnd -> sleepLabel(state.sleep)
        }
        Tag(sleep, selected = choosing == Choosing.Sleep, icon = Icons.Rounded.Bedtime) {
            toggle(Choosing.Sleep)
        }
        if (playback is AudiobookPlayer) {
            AudioToggles(state, playback)
            BookmarksTag(state.work, choosing == Choosing.Bookmarks) {
                toggle(Choosing.Bookmarks)
            }
        }
        if (voices.isNotEmpty()) {
            val current = voices.firstOrNull { it.name == state.voice }
            val word = stringResource(R.string.voice)
            val label = current?.let { voiceName(it, word) } ?: word
            val icon = Icons.Rounded.RecordVoiceOver
            Tag(label, selected = choosing == Choosing.Voice, icon = icon) {
                toggle(Choosing.Voice)
            }
        }
    }
    when (choosing) {
        Choosing.Speed ->
            Choices(SPEECH_RATES, state.rate, { rateLabel(it) }, playback::setRate)

        Choosing.Sleep ->
            Choices(SLEEP_OPTIONS, state.sleep, { sleepLabel(it) }, playback::setSleep)

        Choosing.Voice -> (playback as? Narrator)?.let { VoiceList(voices, state, it) }

        Choosing.Bookmarks -> (playback as? AudiobookPlayer)?.let { Bookmarks(state, it) }

        null -> Unit
    }
}

@Composable
private fun AudioToggles(state: Narration, player: AudiobookPlayer) {
    val skip = stringResource(R.string.skip_silence)
    Tag(skip, selected = state.skipSilence, icon = Icons.Rounded.ContentCut) {
        player.setSkipSilence(!state.skipSilence)
    }
    val boost = stringResource(R.string.volume_boost)
    Tag(boost, selected = state.boost, icon = Icons.AutoMirrored.Rounded.VolumeUp) {
        player.setBoost(!state.boost)
    }
}

@Composable
private fun audiobookOf(work: Int): Audiobook? {
    val audiobooks by shelfViewModel().library.audiobooks
        .collectAsStateWithLifecycle(emptyMap())
    return audiobooks[work]
}

@Composable
private fun ContentsTag(state: Narration, player: AudiobookPlayer) {
    val audiobook = audiobookOf(state.work) ?: return
    val chapters = audiobook.contents
    if (chapters.size < 2) return
    var open by rememberSaveable { mutableStateOf(false) }
    val contents = stringResource(R.string.contents)
    Tag(contents, icon = Icons.AutoMirrored.Rounded.Toc) { open = true }
    if (!open) return
    val current = chapters.getOrNull(audiobook.chapterAt(state.index))
    Sheet({ open = false }, contents, padded = false, scroll = false) {
        ChapterList(chapters, current, ::elapsed) {
            open = false
            player.seek(it)
        }
    }
}

@Composable
private fun BookmarksTag(work: Int, selected: Boolean, onClick: () -> Unit) {
    val count = audiobookOf(work)?.bookmarks?.size ?: 0
    val label = stringResource(R.string.bookmarks)
    val text = if (count > 0) "$label · $count" else label
    Tag(text, selected = selected, icon = Icons.Rounded.BookmarkBorder, onClick = onClick)
}

@Composable
private fun Bookmarks(state: Narration, player: AudiobookPlayer) {
    val audiobook = audiobookOf(state.work) ?: return
    var note by rememberSaveable { mutableStateOf("") }
    val add = {
        player.addBookmark(note)
        note = ""
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Field(
            note,
            { note = it },
            hint = stringResource(R.string.bookmark_note),
            keyboard = KeyboardOptions(
                capitalization = KeyboardCapitalization.Sentences,
                imeAction = ImeAction.Done,
            ),
            onDone = add,
            trailing = {
                IconAction(
                    Icons.Rounded.BookmarkAdd,
                    stringResource(R.string.bookmark_at, elapsed(state.index)),
                    tint = Look.colors.accent,
                    onClick = add,
                )
            },
        )
        if (audiobook.bookmarks.isEmpty()) {
            Hint(
                stringResource(R.string.no_audio_bookmarks),
                Modifier.fillMaxWidth().padding(12.dp),
                textAlign = TextAlign.Center,
            )
        }
        audiobook.bookmarks.forEach { bookmark ->
            BookmarkRow(bookmark, audiobook.chapterTitleAt(bookmark.second), player)
        }
    }
}

@Composable
private fun BookmarkRow(
    bookmark: AudioBookmark,
    chapter: String,
    player: AudiobookPlayer,
) {
    val colors = Look.colors
    Row(
        Modifier.fillMaxWidth()
            .clip(Corners.well)
            .clickable(role = Role.Button) { player.seek(bookmark.second) }
            .padding(start = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(Icons.Rounded.Bookmark, null, Modifier.size(18.dp), colors.accent)
        Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
            val place = listOf(elapsed(bookmark.second), chapter)
            Text(
                place.filter(String::isNotBlank).joinToString(" · "),
                style = Look.type.label,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (bookmark.note.isNotBlank()) Hint(bookmark.note)
        }
        IconAction(
            Icons.Rounded.Close,
            stringResource(R.string.remove_bookmark),
            tint = colors.soft,
        ) { player.removeBookmark(bookmark.second) }
    }
}

private fun elapsed(second: Int) = DateUtils.formatElapsedTime(second.toLong())

@Composable
private fun <T> Choices(
    options: List<T>,
    current: T,
    label: @Composable (T) -> String,
    onSelect: (T) -> Unit,
) = Chips(
    Modifier.fillMaxWidth().surface(Corners.well, Look.colors.sunken).padding(10.dp),
    centered = true,
) { options.forEach { Tag(label(it), selected = it == current) { onSelect(it) } } }

@Composable
private fun VoiceList(voices: List<SpeechVoice>, state: Narration, narrator: Narrator) {
    val word = stringResource(R.string.voice)
    val sample = stringResource(R.string.play)
    Column(
        Modifier.fillMaxWidth().surface(Corners.well, Look.colors.sunken).padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        voices.groupBy { it.group }.forEach { (group, members) ->
            if (group.isNotBlank()) {
                Eyebrow(group, Modifier.padding(start = 10.dp, top = 8.dp, bottom = 4.dp))
            }
            members.forEach { voice ->
                val name = voiceName(voice, word, withGroup = false)
                val select = { narrator.setVoice(voice.name) }
                VoiceRow(name, voice.credit, sample, voice.name == state.voice, select) {
                    select()
                    if (!state.playing) narrator.play()
                }
            }
        }
    }
}

private fun voiceName(
    voice: SpeechVoice,
    word: String,
    withGroup: Boolean = true,
): String {
    val numbered = voice.label.all(Char::isDigit)
    val name = if (numbered) "$word ${voice.label}" else voice.label
    return listOf(name, voice.group.takeIf { withGroup }.orEmpty())
        .filter(String::isNotBlank)
        .joinToString(" · ")
}

@Composable
private fun VoiceRow(
    name: String,
    credit: String,
    sample: String,
    selected: Boolean,
    onSelect: () -> Unit,
    onSample: () -> Unit,
) {
    val colors = Look.colors
    val content = if (selected) colors.paper else colors.ink
    Row(
        Modifier.fillMaxWidth()
            .clip(CircleShape)
            .background(if (selected) colors.ink else Color.Transparent)
            .selectable(selected, role = Role.Button, onClick = onSelect)
            .padding(start = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(name, color = content, style = Look.type.label, maxLines = 1)
            if (credit.isNotEmpty()) Hint(credit, color = content.copy(alpha = 0.7f))
        }
        val description = "$sample · $name"
        IconAction(
            Icons.Rounded.PlayArrow, description, tint = content, onClick = onSample,
        )
    }
}

private fun rateLabel(rate: Float) = "${rate.toString().removeSuffix(".0")}×"

@Composable
private fun sleepLabel(option: Sleep) = when (option) {
    Sleep.Off -> stringResource(R.string.sleep_off)
    Sleep.ChapterEnd -> stringResource(R.string.sleep_chapter_end)
    is Sleep.After -> stringResource(R.string.sleep_minutes, option.minutes)
}
