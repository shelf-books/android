package dev.tn3w.shelf.data

import org.jsoup.nodes.Element
import java.io.File
import java.util.IdentityHashMap

private val UNSEEN = setOf(
    "pagebreak", "footnote", "footnotes", "endnote", "endnotes", "rearnote", "rearnotes",
    "note", "noteref",
)
private val TIME_UNITS = mapOf("ms" to 1.0, "s" to 1e3, "min" to 6e4, "h" to 3.6e6)
private val TIME_COUNT = Regex("([\\d.]+)(ms|s|min|h)?")

class Clip(
    val text: String,
    val audio: String,
    val start: Long,
    val end: Long?,
    val unseen: Boolean,
)

class Overlay(
    val book: File,
    val document: TextDocument,
    val audio: List<String>,
    val clips: List<Clip>,
    private val extents: Map<String, List<Extent>>,
) {
    private val places = IdentityHashMap<Block, Pair<Int, Int>>()
    private val length = document.sections.sumOf { blocks ->
        blocks.sumOf { it.text.length }
    }
    private val before = document.sections.runningFold(0) { sum, blocks ->
        sum + blocks.sumOf { it.text.length }
    }

    init {
        document.sections.forEachIndexed { section, blocks ->
            for ((block, start) in blocks.zip(blockStarts(blocks))) {
                places[block] = section to start
            }
        }
    }

    fun copyAudio(path: String, target: File) = ZipBook(book).use { zip ->
        target.outputStream().use { zip.copy(path, it) }
    }

    fun timeline(audio: List<AudioFile>): Timeline {
        val starts = audio.runningFold(0L) { at, file -> at + file.millis }
        val timed = clips.zip(endsOf(audio)) { clip, end ->
            val track = this.audio.indexOf(clip.audio)
            val from = clip.start.coerceIn(0, audio[track].millis)
            val until = end.coerceIn(from, audio[track].millis)
            clip to Stretch(starts[track] + from, starts[track] + until)
        }
        val lines = timed.filterNot { it.first.unseen }
            .flatMap { (clip, stretch) -> linesOf(clip, stretch) }
            .sortedBy(Line::millis)
        return Timeline(
            book.length(),
            audio.map(AudioFile::uri),
            starts.last(),
            lines = lines,
            heard = listOf(Stretch(0, starts.last())),
            skipped = timed.filter { it.first.unseen }.map { it.second },
        )
    }

    private fun endsOf(files: List<AudioFile>) = clips.mapIndexed { index, clip ->
        val next = clips.getOrNull(index + 1)
            ?.takeIf { it.audio == clip.audio && it.start > clip.start }
        clip.end ?: next?.start ?: files[audio.indexOf(clip.audio)].millis
    }

    private fun linesOf(clip: Clip, stretch: Stretch): List<Line> {
        val parts = extents[clip.text].orEmpty().flatMap { extent ->
            val (section, start) = places[extent.block] ?: return@flatMap emptyList()
            val text = extent.block.text.substring(extent.start, extent.end)
            sentenceStarts(text).map { (at, sentence) ->
                Triple(section, start + extent.start + at, sentence)
            }
        }
        val characters = parts.sumOf { it.third.length }.coerceAtLeast(1)
        val pace = (stretch.until - stretch.from).toDouble() / characters
        var read = 0
        return parts.map { (section, offset, text) ->
            val start = stretch.from + (read * pace).toLong()
            read += text.length
            val share = (before[section] + offset).toFloat() / length
            val end = stretch.from + (read * pace).toLong()
            Line(start, end, section, offset, text, share)
        }
    }

    private val marks by lazy {
        document.chapters.mapNotNull { chapter ->
            val clip = clips.firstOrNull { sectionOf(it) >= chapter.section }
            clip?.let { it.audio to Mark(chapter.title, it.start) }
        }
    }

    private fun sectionOf(clip: Clip): Int {
        val block = extents[clip.text]?.firstOrNull()?.block
        return places[block]?.first ?: -1
    }

    fun chaptersIn(path: String) = marks.filter { it.first == path }.map { it.second }
}

fun overlayOf(book: File): Overlay? = runCatching {
    if (formatOf(book) != "zip") return null
    ZipBook(book).use { zip ->
        val opfPath = zip.opfPath ?: return null
        val clips = clipsOf(zip, opfPath).ifEmpty { return null }
        val extents = mutableMapOf<String, List<Extent>>()
        val document = readEpub(zip, opfPath, clips.map(Clip::text).toSet(), extents)
        Overlay(book, document, clips.map(Clip::audio).distinct(), clips, extents)
    }
}.getOrNull()

private fun clipsOf(zip: ZipBook, opfPath: String): List<Clip> {
    val opf = zip.xml(opfPath) ?: return emptyList()
    val items = opf.select("manifest > item").associateBy { it.attr("id") }
    return opf.select("spine > itemref")
        .mapNotNull { items[it.attr("idref")]?.attr("media-overlay") }
        .mapNotNull { items[it]?.attr("href") }
        .distinct()
        .flatMap { href ->
            val path = resolvePath(opfPath, href)
            zip.xml(path)?.select("par").orEmpty().mapNotNull { clipOf(it, path) }
        }
        .filter { zip.has(it.audio) }
}

private fun clipOf(par: Element, path: String): Clip? {
    val audio = par.selectFirst("> audio") ?: return null
    val text = target(path, par.selectFirst("> text")?.attr("src").orEmpty())
    val types = (listOf(par) + par.parents())
        .flatMap { it.attr("epub:type").split(' ') }
        .map { it.substringAfter(':') }
    return Clip(
        if ('#' in text) text else "$text#",
        resolvePath(path, audio.attr("src")),
        clockMillis(audio.attr("clipBegin")) ?: 0,
        clockMillis(audio.attr("clipEnd")),
        types.any { it in UNSEEN },
    )
}

internal fun clockMillis(clock: String): Long? {
    val time = clock.trim().removePrefix("npt=")
    if (':' in time) {
        val parts = time.split(':').map { it.toDoubleOrNull() ?: return null }
        return (parts.fold(0.0) { sum, part -> sum * 60 + part } * 1000).toLong()
    }
    val (count, unit) = TIME_COUNT.matchEntire(time)?.destructured ?: return null
    val amount = count.toDoubleOrNull() ?: return null
    return (amount * TIME_UNITS.getValue(unit.ifEmpty { "s" })).toLong()
}
