// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

private const val UNEXPLAINED = 5_000L
private const val QUIET = 0.004f
private const val JUMP = 120_000L
private const val PAUSE_STEP = 50L
private const val PAUSE_LEVEL = 0.15f

class Sound(val millis: Long, val samples: FloatArray)

class Window(val millis: Long, val samples: FloatArray, val count: Int) {
    val end get() = millis + millisOf(count)
}

fun windowsOf(sounds: Sequence<Sound>) = sequence {
    val samples = FloatArray(WINDOW_SAMPLES)
    var count = 0
    var start: Long? = null
    for (sound in sounds) {
        var used = 0
        while (used < sound.samples.size) {
            val at = start ?: sound.millis.also { start = it }
            val taken = minOf(samples.size - count, sound.samples.size - used)
            sound.samples.copyInto(samples, count, used, used + taken)
            count += taken
            used += taken
            if (count < samples.size) continue
            val cut = quietestCut(samples, count)
            yield(Window(at, samples, cut))
            samples.copyInto(samples, 0, cut, count)
            count -= cut
            start = at + millisOf(cut)
        }
    }
    start?.let { if (count > 0) yield(Window(it, samples, count)) }
}

class ReadAlong(
    private val alignment: Alignment,
    private val tracks: List<Track>,
    private val audio: (track: Int, millis: Long) -> Sequence<Sound>,
    private val hear: (samples: FloatArray, count: Int) -> Heard,
) {
    private val ends = tracks.runningFold(0L) { end, track -> end + track.millis }.drop(1)

    fun follow(start: Timeline, position: () -> Long) = sequence {
        var timeline = start
        while (true) {
            val rest = timeline.unheard()
            val from = position()
            val stretch =
                rest.firstOrNull { it.until > from } ?: rest.firstOrNull() ?: break
            val begin =
                maxOf(stretch.from, from).takeIf { it < stretch.until } ?: stretch.from
            val track = ends.indexOfFirst { it > begin }
            val offset = ends[track] - tracks[track].millis
            val until = minOf(stretch.until, ends[track])
            var reached = begin
            for (window in windowsOf(soundsOf(track, offset, begin))) {
                val anchors = anchorsIn(window, timeline.anchors)
                reached = maxOf(reached, minOf(window.end, until))
                timeline = timeline.hearing(begin, reached).with(anchors)
                yield(timeline)
                if (reached >= until || isElsewhere(timeline, position(), reached)) break
            }
            if (isElsewhere(timeline, position(), reached)) continue
            timeline = timeline.hearing(begin, until)
            yield(timeline)
        }
    }

    private fun soundsOf(track: Int, offset: Long, begin: Long) =
        audio(track, begin - offset).map { Sound(it.millis + offset, it.samples) }

    private fun isElsewhere(timeline: Timeline, position: Long, reached: Long) =
        (position < reached || position > reached + JUMP) &&
            timeline.unheard().any { position in it.from until it.until }

    private fun Timeline.with(found: List<Anchor>): Timeline {
        if (found.isEmpty()) return this
        val all = anchors + found
        return copy(anchors = all, lines = alignment.lines(all))
    }

    private fun anchorsIn(window: Window, known: List<Anchor>): List<Anchor> {
        val near = window.millis.toFloat() / ends.last()
        val words = window.words()
        val found = alignment.match(words, known, near)
        val times = listOf(window.millis) + words.map { it.millis } + window.end
        val missed = times.zipWithNext(::Stretch)
            .filter { it.until - it.from > UNEXPLAINED && window.isLoud(it) }
        return found + missed.flatMap { stretch ->
            alignment.match(window.part(stretch).words(), known + found, near)
        }
    }

    private fun Window.words(): List<TimedWord> {
        val words = hear(samples, count).words(millis)
        val quiet = level(samples, 0, count) * PAUSE_LEVEL
        return words.mapIndexed { index, word ->
            val limit = words.getOrNull(index + 1)?.millis ?: end
            val spoken = (word.millis until limit step PAUSE_STEP).firstOrNull {
                val at = samplesOf(it - millis)
                level(samples, at, minOf(at + samplesOf(PAUSE_STEP), count)) > quiet
            }
            TimedWord(word.text, spoken ?: word.millis)
        }
    }

    private fun Window.isLoud(stretch: Stretch): Boolean {
        val part = part(stretch)
        return level(part.samples, 0, part.count) > QUIET
    }

    private fun Window.part(stretch: Stretch): Window {
        val from = samplesOf(stretch.from - millis).coerceIn(0, count)
        val until = samplesOf(stretch.until - millis).coerceIn(from, count)
        return Window(stretch.from, samples.copyOfRange(from, until), until - from)
    }
}
