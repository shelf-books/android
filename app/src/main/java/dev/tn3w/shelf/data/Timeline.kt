// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable
import java.io.File

private const val LINGER_MILLIS = 5_000L
private const val PATIENCE_MILLIS = 20 * 60_000L
private const val MATCHED_SHARE = 0.05f

@Serializable
data class Line(
    val millis: Long,
    val end: Long,
    val section: Int,
    val offset: Int,
    val text: String,
    val share: Float,
) {
    val until get() = offset + text.length
}

@Serializable
data class Stretch(val from: Long, val until: Long)

@Serializable
data class Timeline(
    val bookBytes: Long,
    val audio: List<String>,
    val millis: Long,
    val paged: Boolean = false,
    val length: Int = 0,
    val anchors: List<Anchor> = emptyList(),
    val lines: List<Line> = emptyList(),
    val heard: List<Stretch> = emptyList(),
    val skipped: List<Stretch> = emptyList(),
) {
    fun fits(bookBytes: Long, audiobook: Audiobook) =
        bookBytes == this.bookBytes && audiobook.tracks.map { it.uri } == audio

    fun lineAt(position: Long): Line? {
        val index = lines.binarySearchBy(position) { it.millis }
        val line = lines.getOrNull(if (index >= 0) index else -index - 2)
        return line?.takeIf { position < it.end + LINGER_MILLIS }
    }

    fun lineOf(progress: Progress): Line? {
        if (progress.listened) return null
        val place = if (paged) progress.onPage() else progress
        val index = lines.indexOfFirst {
            it.section > place.section ||
                (it.section == place.section && it.until > place.offset)
        }
        val fromStart = heard.firstOrNull()?.from == 0L
        return lines.getOrNull(index)?.takeIf { index > 0 || fromStart }
    }

    fun hearing(from: Long, until: Long): Timeline {
        val joined = mutableListOf<Stretch>()
        for (next in (heard + Stretch(from, until)).sortedBy { it.from }) {
            val last = joined.lastOrNull()
            if (last == null || next.from > last.until) {
                joined += next
            } else {
                joined[joined.lastIndex] =
                    last.copy(until = maxOf(last.until, next.until))
            }
        }
        return copy(heard = joined)
    }

    fun unheard(): List<Stretch> {
        val starts = listOf(0L) + heard.map { it.until }
        val ends = heard.map { it.from } + millis
        return starts.zip(ends, ::Stretch).filter { it.from < it.until }
    }

    private val heardMillis get() = heard.sumOf { it.until - it.from }

    val share get() = heardMillis.toFloat() / millis.coerceAtLeast(1)

    val isHopeless: Boolean
        get() {
            val matched = lines.sumOf { it.end - it.millis }
            return (isComplete || heardMillis > PATIENCE_MILLIS) &&
                matched <= heardMillis * MATCHED_SHARE
        }

    val isComplete get() = unheard().isEmpty()
}

fun Progress.listenedTo(audiobook: Audiobook, timeline: Timeline?): Progress {
    if (timeline == null) return listenedTo(audiobook)
    val position = audiobook.position
    timeline.lineAt(position)?.let { return following(it, timeline.paged) }
    val known = timeline.heard.any { position in it.from until it.until }
    return if (known) this else listenedTo(audiobook)
}

fun Progress.following(line: Line, paged: Boolean): Progress {
    val page = (line.share * pages).toInt().coerceIn(0, maxOf(0, pages - 1))
    return copy(
        section = line.section,
        offset = line.offset,
        page = if (paged) line.section else page,
        listened = false,
        spoken = line.text.length,
        read = line.share.takeUnless { paged },
    )
}

class Timelines(private val directory: File) {
    private val loaded = MutableStateFlow<Map<Int, Timeline?>>(emptyMap())

    private fun file(work: Int) = directory.resolve("$work.json")

    @Synchronized
    fun of(work: Int): Timeline? = loaded.value.getOrElse(work) {
        val stored = runCatching {
            json.decodeFromString<Timeline>(file(work).readText())
        }.getOrNull()
        loaded.update { it + (work to stored) }
        stored
    }

    fun watch(work: Int) =
        loaded.map { of(work) }.distinctUntilChanged().flowOn(Dispatchers.IO)

    @Synchronized
    fun show(work: Int, timeline: Timeline) = loaded.update { it + (work to timeline) }

    @Synchronized
    fun keep(work: Int, timeline: Timeline) {
        show(work, timeline)
        directory.mkdirs()
        replaceFile(file(work)) { it.writeText(json.encodeToString(timeline)) }
    }

    @Synchronized
    fun remove(work: Int) {
        file(work).delete()
        loaded.update { it + (work to null) }
    }

    fun decline(work: Int) = keep(work, Timeline(0, emptyList(), 0))

    @Synchronized
    fun move(alias: (Int) -> Int?) {
        moveBookFiles(directory, alias)
        loaded.value = emptyMap()
    }
}
