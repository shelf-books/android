// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

class Passage(val text: String, val section: Int, val offset: Int, val paragraph: Int = 0)

private data class Piece(
    val text: String,
    val heading: Int = 0,
    val section: Int = 0,
    val offset: Int = 0,
    val opens: Boolean = false,
    val isImage: Boolean = false,
)

private enum class Kind { Front, Back, Body, Unknown, Preamble, Repeat }

private class Part(val title: Piece?, val pieces: MutableList<Piece>) {
    val characters get() = pieces.sumOf { it.text.length }
    val content get() = pieces.drop(if (title == null) 0 else 1).sumOf { it.text.length }
}

private const val TITLE_LENGTH = 70
private const val MARKER_LENGTH = 200
private const val MIN_BODY_CHARACTERS = 600
private const val MIN_TITLED_CHARACTERS = 150
private const val MAX_SPEECH_CHARACTERS = 3500
private const val GARBAGE_LENGTH = 30
private const val GARBAGE_RATIO = 0.4
private const val REPEATED_HEADER = 5
private const val BOILERPLATE_RATIO = 0.3
private const val EXTRAS_RATIO = 0.1
private const val MAX_FILE_HEADER = 3000
private const val SAMPLE_PASSAGES = 300
private val OPTIONS = setOf(RegexOption.IGNORE_CASE)

private fun pattern(source: String) = Regex(source, OPTIONS)

private const val SOURCE =
    "(project gutenberg\\w*|e-?book|text|book|document|file|edition|work|etext)"
private const val BANNER = "^\\W{0,3}(?:[*=#~_-]{3,}\\s*)"
private val START_MARKER = pattern(
    "$BANNER[^\\n]{0,80}\\b(start|begin\\w*)\\b[^\\n]{0,120}" +
        "|^\\W{0,3}(start|begin\\w*) of (the |this |these )?(full )?$SOURCE\\b.{0,120}$",
)
private val END_MARKER = pattern(
    "$BANNER[^\\n]{0,80}\\bend\\b[^\\n]{0,120}" +
        "|^\\W{0,3}end of (the |this |these )?(full )?$SOURCE\\b.{0,120}$",
)

private const val FRONT_TITLES =
    "cover|title\\s*page|half\\s*title|haupttitel|titel(blatt|seite)?|titre|titolo|" +
        "table of contents|contents|inhalt\\w*|sommaire|table des mati[eè]res|" +
        "[ií]ndice|sommario|indice|copyright\\w*|impressum|imprint|colophon|legal|" +
        "licen[sc]e\\w*|dedication|dedicat\\w+|widmung|d[eé]dicace|dedicatoria|dedica|" +
        "epigraph\\w*|preface|foreword|vorwort|avant-propos|pr[eé]face|" +
        "list of illustrations|illustrations|characters|dramatis personae|maps?|" +
        "by the same author|frontispiece|publisher'?s? note|note on the text|" +
        "about (the|this) (book|ebook)|[uü]ber dieses buch"
private const val FRONT_PHRASES =
    "praise for.*|also by.*|other books.*|books by.*|project gutenberg.*"
private const val BACK_TITLES =
    "acknowledg\\w+|danksagung\\w*|remerciements|agradecimientos|ringraziamenti|" +
        "author'?s? bio\\w*|biograph\\w+|notes?|" +
        "footnotes|endnotes|anmerkungen|bibliograph\\w+|glossary|glossar|index|" +
        "transcriber'?s? notes?|leseprobe\\w*|excerpt|sneak peek|newsletter|" +
        "discussion questions|credits|permissions|sources|appendix|anhang"
private const val BACK_PHRASES =
    "more from.*|(an? )?(excerpt|extract|preview) (from|of) .*|" +
        "notes? (on|to) .*|reading group.*|" +
        "([uü]ber|about|sobre|[àa] propos|acerca) .*"
private const val NUMBER =
    "(\\d+|[ivxlcdm]+|one|two|three|four|five|six|seven|eight|nine|ten|eleven|" +
        "twelve|first|second|third|eins|zwei|drei|un|une|deux|trois|uno|dos|tres)"
private val PART_MARKER = pattern("\\b(start|begin\\w*|end) of (the )?\\w+ $NUMBER\\b")
private const val BODY_TITLES =
    "prologue|prolog|pr[eé]lude|epilogue|epilog|[eé]pilogue|afterword|nachwort|" +
        "introduction|einleitung|vorher|danach|interlude|intermezzo|" +
        "(chapter|kapitel|chapitre|cap[ií]tulo|capitolo|part|teil|partie|parte|book|" +
        "buch|livre|libro|volume|band|act|akt|scene|section|letter|canto|stave)" +
        "\\W*$NUMBER\\b.*"
private val FRONT = pattern("^(?:$FRONT_TITLES)$")
private val BACK = pattern("^(?:$BACK_TITLES)$")
private val FRONT_PHRASE = pattern("^(?:$FRONT_PHRASES)$")
private val BACK_PHRASE = pattern("^(?:$BACK_PHRASES)$")
private val BODY = pattern("^(?:$BODY_TITLES)$")
private val PROSE_START = Regex("^(\\p{Ll}|\\S+\\W*(?i:$NUMBER),?\\s+\\p{Ll})")
private val NUMBERED = pattern("^(?:(\\d+|[ivxlcdm]+)[.:)]\\s.*|$NUMBER\\b.*)$")
private val BARE_NUMBER = Regex(
    "^(\\d+|M{0,3}(CM|CD|D?C{0,3})(XC|XL|L?X{0,3})(IX|IV|V?I{0,3}))[.:)]?$",
)
private val LEADING_CHAPTER = Regex(
    "^(?:\\S+ ){0,2}(?:CHAPTER|KAPITEL|CHAPITRE|CAP[IÍ]TULO|CAPITOLO) " +
        "([IVXLCDM]+|\\d+)\\b",
)
private val SENTENCE_END = Regex("[.!?…:;\"”»’')]$")
private val NOISE = pattern(
    "^(\\[(illustration|image|footnote|cover)[^\\]]*]?|\\d+|[ivxlc]+|page\\s+\\d+|" +
        "\\*+|[-–—_=~. ]{3,}|(the )?end\\.?|finis\\.?|ende\\.?|fin\\.?)$",
)
private val INLINE_NOTE =
    pattern("\\[(\\d{1,3}|[a-z])]|\\[Illustration[^\\]]*]|\\{[\\divxlc]+\\}")
private val BOILERPLATE = pattern(
    "all rights reserved|alle rechte vorbehalten|\\bisbn\\b|©|\\(c\\)\\s*\\d{4}|" +
        "printed in|erschienen bei|published by|project gutenberg|first published|" +
        "tous droits r[eé]serv[eé]s|todos los derechos|diritti riservati",
)
private val EDGE_PUNCTUATION = Regex("^[\\s*_#]+|[\\s.:!*_#]+$")
private val BRACKETS = Regex("^\\[|]$")
private val NON_LETTERS = Regex("[^\\p{L}]")

private fun squash(text: String) = text.replace(' ', ' ').replace(WHITESPACE, " ").trim()

private fun isChapterReference(text: String) =
    BODY.matches(text) && PROSE_START.containsMatchIn(text)

private fun kindOf(piece: Piece): Kind? {
    if (LEADING_CHAPTER.containsMatchIn(piece.text)) return Kind.Body
    val text = piece.text.replace(EDGE_PUNCTUATION, "").replace(BRACKETS, "").trim()
    val titled = piece.heading > 0 || piece.opens
    return when {
        text.isEmpty() || text.length > TITLE_LENGTH -> null
        piece.heading == 0 && isChapterReference(text) -> null
        BODY.matches(text) || BARE_NUMBER.matches(text) -> Kind.Body
        piece.heading > 0 && NUMBERED.matches(text) -> Kind.Body
        FRONT.matches(text) || (titled && FRONT_PHRASE.matches(text)) -> Kind.Front
        BACK.matches(text) || (titled && BACK_PHRASE.matches(text)) -> Kind.Back
        piece.heading > 0 -> Kind.Unknown
        else -> null
    }
}

private fun cut(pieces: List<Piece>, marker: Regex, from: Boolean): List<Piece> {
    val hits = pieces.indices.filter {
        val text = pieces[it].text
        text.length <= MARKER_LENGTH && marker.containsMatchIn(text) &&
            !PART_MARKER.containsMatchIn(text)
    }
    val index = (if (from) hits.firstOrNull() else hits.lastOrNull()) ?: return pieces
    return when {
        from && isFileHeader(pieces.take(index), pieces) -> pieces.drop(index + 1)
        !from && index >= pieces.size * 0.5 -> pieces.take(index)
        else -> pieces
    }
}

private fun isFileHeader(some: List<Piece>, all: List<Piece>): Boolean {
    val allowed = all.sumOf { it.text.length } * EXTRAS_RATIO
    return some.sumOf { it.text.length } <= maxOf(allowed, MAX_FILE_HEADER.toDouble())
}

private fun isGarbage(text: String): Boolean {
    val words = text.split(' ')
    val long = words.count { it.replace(NON_LETTERS, "").length >= 3 }
    return text.length >= GARBAGE_LENGTH && long.toDouble() / words.size < GARBAGE_RATIO
}

private fun tidy(pieces: List<Piece>) = pieces.mapNotNull { piece ->
    val text = squash(INLINE_NOTE.replace(piece.text.replace("­", ""), ""))
    val numbered = piece.heading > 0 && BARE_NUMBER.matches(text)
    val speakable = text.count(Char::isLetter) > 1 && !NOISE.matches(text)
    val keep = numbered || (speakable && !isGarbage(text))
    if (keep) piece.copy(text = text) else null
}

private fun withoutRunningHeaders(pieces: List<Piece>): List<Piece> {
    fun key(piece: Piece) = piece.text.lowercase().replace(DIGITS, "#")
    fun short(piece: Piece) = piece.heading == 0 && piece.text.length <= TITLE_LENGTH &&
        kindOf(piece) != Kind.Body && !SENTENCE_END.containsMatchIn(piece.text)
    val counts = pieces.filter(::short).groupingBy(::key).eachCount()
    val repeated = counts.filter { it.value >= REPEATED_HEADER }.keys
        .filterNot { key -> key.all { it in "#. " } }.toSet()
    return pieces.filter { !short(it) || key(it) !in repeated }
}

private fun isChapterText(piece: Piece, part: Part): Boolean {
    if (piece.heading > 0 || piece.opens ||
        piece.text == piece.text.uppercase()
    ) {
        return false
    }
    val inChapter = part.title?.let(::kindOf) in setOf(Kind.Body, Kind.Unknown)
    return inChapter && part.content >= MIN_TITLED_CHARACTERS &&
        kindOf(piece) != Kind.Body
}

private fun partsOf(pieces: List<Piece>): List<Part> {
    val parts = mutableListOf(Part(null, mutableListOf()))
    for (piece in pieces) {
        if (kindOf(piece) != null && !isChapterText(piece, parts.last())) {
            parts += Part(piece, mutableListOf(piece))
        } else {
            parts.last().pieces += piece
        }
    }
    return parts.filter { it.pieces.isNotEmpty() }
}

private fun isContents(body: List<Piece>, titles: Set<String>): Boolean {
    if (body.size < 3) return false
    val listed = body.count {
        it.text.lowercase() in titles ||
            (it.text.length < 40 && !SENTENCE_END.containsMatchIn(it.text))
    }
    return listed.toDouble() / body.size > 0.8 && body.sumOf { it.text.length } < 3000
}

private fun kindsOf(parts: List<Part>): List<Kind> {
    val titles = parts.mapNotNull { it.title?.text?.lowercase() }.toSet()
    val seen = mutableSetOf<String>()
    val kinds = parts.map { part ->
        val title = part.title ?: return@map Kind.Preamble
        val kind = when {
            isContents(part.pieces.drop(1), titles) -> Kind.Front
            else -> kindOf(title) ?: Kind.Unknown
        }
        val key = title.text.lowercase()
        val repeated = key in seen && kind == Kind.Body
        if (part.content >= MIN_TITLED_CHARACTERS) seen += key
        if (repeated) Kind.Repeat else kind
    }
    val repeats = parts.filterIndexed { index, _ -> kinds[index] == Kind.Repeat }
    if (areExtras(repeats, parts)) return kinds
    return kinds.map { if (it == Kind.Repeat) Kind.Body else it }
}

// Previews of other books are short; longer repeats are parts that count from one again.
private fun areExtras(some: List<Part>, all: List<Part>) =
    some.sumOf { it.characters } < all.sumOf { it.characters } * EXTRAS_RATIO

private fun isBody(kind: Kind, part: Part, titled: Boolean): Boolean {
    if (kind == Kind.Front || kind == Kind.Back || kind == Kind.Repeat) return false
    if (titled) return kind == Kind.Body && part.content >= MIN_TITLED_CHARACTERS
    val boilerplate = part.pieces.count { BOILERPLATE.containsMatchIn(it.text) }
    return part.content >= MIN_BODY_CHARACTERS &&
        boilerplate.toDouble() / part.pieces.size < BOILERPLATE_RATIO
}

private fun isMain(kind: Kind, part: Part) = when (kind) {
    Kind.Body -> part.content >= MIN_TITLED_CHARACTERS
    Kind.Unknown, Kind.Preamble -> part.content >= MIN_BODY_CHARACTERS
    else -> false
}

private fun backMatterStart(parts: List<Part>, kinds: List<Kind>, first: Int): Int {
    val total = parts.sumOf { it.characters }
    var passed = 0
    for ((index, part) in parts.withIndex()) {
        val matter = kinds[index] == Kind.Front || kinds[index] == Kind.Back
        if (index > first && matter && passed > total / 2) {
            val story = parts.indices.filter {
                it > index && isMain(kinds[it], parts[it])
            }
            if (areExtras(story.map(parts::get), parts)) return index
        }
        passed += part.characters
    }
    return parts.size
}

private fun trimmed(parts: List<Part>): List<Part> {
    val kinds = kindsOf(parts)
    val titled = parts.indices.firstOrNull { isBody(kinds[it], parts[it], true) }
    val first = titled?.takeIf { areExtras(parts.take(it), parts) }
        ?: parts.indices.firstOrNull {
            it == titled || isBody(kinds[it], parts[it], false) ||
                !areExtras(listOf(parts[it]), parts)
        }
        ?: return parts
    val main = parts.indices.lastOrNull { isMain(kinds[it], parts[it]) } ?: first
    val last = minOf(main, backMatterStart(parts, kinds, first) - 1)
    return parts.subList(first, maxOf(first, last) + 1)
}

private fun isColophon(text: String) =
    NOISE.matches(text) || BOILERPLATE.containsMatchIn(text) || text == text.uppercase()

private fun spokenPieces(pieces: List<Piece>): List<Piece> {
    val bounded = cut(cut(tidy(pieces), START_MARKER, true), END_MARKER, false)
    val tidied = tidy(withoutRunningHeaders(bounded))
    val body = trimmed(partsOf(tidied)).flatMap { it.pieces }
    return body.dropLastWhile { isColophon(it.text) }
}

private fun piecesOf(document: TextDocument) =
    document.sections.flatMapIndexed { section, blocks ->
        val starts = blockStarts(blocks)
        val opening = blocks.indexOfFirst { it.image == null }
        blocks.mapIndexedNotNull { index, block ->
            Piece(block.text, block.heading, section, starts[index], index == opening)
                .takeIf { block.image == null }
                ?: Piece(block.imageTitle, 1, section, starts[index], isImage = true)
                    .takeIf { block.imageTitle.isNotEmpty() }
        }
    }

fun speechOf(document: TextDocument) = passagesOf(spokenPieces(piecesOf(document)))

fun allPassages(document: TextDocument) =
    passagesOf(piecesOf(document).filterNot { it.isImage })

fun textOf(document: Document): TextDocument? = when (document) {
    is TextDocument -> document
    is PdfDocument -> document.texts()?.let(::textOf)
    is FixedDocument -> document.text
    else -> null
}

fun textOf(pages: List<String>) = TextDocument(
    pageParagraphs(pages).map { page -> page.map { Block(it) } },
    emptyList(),
    paged = true,
)

internal val ABBREVIATION = Regex(
    "(\\b(Mr|Mrs|Ms|Dr|St|Prof|Jr|Sr|vs|Mme|Mlle|Hr|Fr|Nr|No|etc|pp?)|\\b\\p{Lu})\\.$",
)
private val SENTENCE_BREAK = Regex(
    "(?<=[.!?…।؟۔][”\"’»)]{0,2})\\s+(?=[\\p{Lu}\\p{Lo}“\"‘»«„(¿¡])|" +
        "(?<=[。！？][」』”’）]{0,2})(?=[^」』”’）。！？])",
)

internal fun sentences(text: String): List<String> {
    val merged = mutableListOf<String>()
    for (sentence in text.split(SENTENCE_BREAK)) {
        val previous = merged.lastOrNull()
        if (previous != null && ABBREVIATION.containsMatchIn(previous)) {
            merged[merged.lastIndex] = "$previous $sentence"
        } else {
            merged += sentence
        }
    }
    return merged.flatMap { it.chunked(MAX_SPEECH_CHARACTERS) }
}

internal fun sentenceStarts(text: String): List<Pair<Int, String>> {
    var searchFrom = 0
    return sentences(text).map { sentence ->
        val at = text.indexOf(sentence, searchFrom).coerceAtLeast(searchFrom)
        searchFrom = at + sentence.length
        at to sentence
    }
}

private fun passagesOf(pieces: List<Piece>) = pieces.flatMapIndexed { index, piece ->
    // A picture takes one place in the book, so its title cannot be split.
    if (piece.isImage) {
        return@flatMapIndexed listOf(
            Passage(piece.text, piece.section, piece.offset, index),
        )
    }
    sentenceStarts(piece.text).map { (at, sentence) ->
        Passage(sentence, piece.section, piece.offset + at, index)
    }
}

fun paragraphsOf(passages: List<Passage>): List<String> {
    val paragraphs = mutableListOf<StringBuilder>()
    var start = 0
    for (passage in passages) {
        while (paragraphs.size <= passage.paragraph) {
            paragraphs += StringBuilder()
            start = passage.offset
        }
        val text = paragraphs[passage.paragraph]
        val at = passage.offset - start
        while (text.length < at) text.append(' ')
        text.append(passage.text)
    }
    return paragraphs.map(StringBuilder::toString)
}

private fun pageParagraphs(pages: List<String>): List<List<String>> {
    val linesPerPage = pages.map { page ->
        page.lines().map(String::trim).filter(String::isNotEmpty)
    }
    val running = runningLines(linesPerPage)
    return linesPerPage.map { lines ->
        paragraphs(lines.filter { it.lowercase().replace(DIGITS, "#") !in running })
    }
}

private fun runningLines(linesPerPage: List<List<String>>): Set<String> {
    val edges = linesPerPage.flatMap { lines ->
        (lines.take(2) + lines.takeLast(2)).toSet().map {
            it.lowercase().replace(DIGITS, "#")
        }
    }
    val threshold = maxOf(REPEATED_HEADER, linesPerPage.size / 20)
    return edges.groupingBy { it }.eachCount().filter { it.value >= threshold }.keys
}

private fun isChapterLine(line: String): Boolean {
    val text = line.trim('.', ':', ' ')
    return LEADING_CHAPTER.containsMatchIn(line) ||
        (BODY.matches(text) && !PROSE_START.containsMatchIn(text))
}

private val LINE_HYPHEN = Regex("-\\s+(?=\\p{Ll})")

private fun paragraphs(lines: List<String>): List<String> {
    if (lines.isEmpty()) return emptyList()
    val full = lines.map { it.length }.sorted()[(lines.size * 0.8).toInt()]
    val blocks = mutableListOf(mutableListOf<String>())
    for (line in lines) {
        val previous = blocks.last().lastOrNull()
        val ends = previous != null && SENTENCE_END.containsMatchIn(previous) &&
            previous.length < full * 0.75
        if (previous != null &&
            (ends || isChapterLine(line) || isChapterLine(previous))
        ) {
            blocks += mutableListOf<String>()
        }
        blocks.last() += line
    }
    return blocks.map { it.joinToString(" ").replace(LINE_HYPHEN, "") }
}

private val STOPWORDS = mapOf(
    "en" to "the and of to was that with for his her you not had they".split(' '),
    "de" to "der die und das ist nicht mit sich ein er sie ich zu den auf".split(' '),
    "fr" to "le la les des est une que pas vous qui dans il elle pour et".split(' '),
    "es" to "el los las que una por con para como pero sus del se es".split(' '),
    "it" to "il che di non una per sono con gli le del della era si ma".split(' '),
    "pt" to "que não uma para com os das dos como mais mas ele ela foi seu".split(' '),
    "sv" to "och att det som en jag på är med för inte han hon den av".split(' '),
    "pl" to "nie się na że jest to jak ale do czy tak już po tylko".split(' '),
    "cs" to "je se na že to byl jsem jako ale do tak už pro který".split(' '),
    "fi" to "ja oli että ei hän se on mutta kun niin jo vain kuin tai".split(' '),
    "et" to "ja on ei see oli et kui aga mis ta nii ka veel siis".split(' '),
    "lv" to "un ir ka tas es viņš viņa bet kā ar uz par nav arī bija".split(' '),
    "lt" to "ir kad yra tai jis ji bet su už ne kaip buvo jau tik".split(' '),
    "ru" to "и в не на что он она с как но это все был его".split(' '),
)
private val SCRIPTS = mapOf(
    "ja" to Regex("[\\u3040-\\u30ff]"),
    "ko" to Regex("[\\uac00-\\ud7af]"),
    "ru" to Regex("[\\u0400-\\u04ff]"),
)
private val WORD = Regex("\\p{L}+")

fun languageOf(passages: List<Passage>): String? {
    val sample = passages.take(SAMPLE_PASSAGES).joinToString(" ") { it.text }
    SCRIPTS.forEach { (language, script) ->
        if (script.findAll(sample).count() > sample.length / 10) return language
    }
    val words = WORD.findAll(sample.lowercase()).map { it.value }.toList()
    val scores = STOPWORDS.mapValues { (_, common) -> words.count { it in common } }
    return scores.maxByOrNull { it.value }?.takeIf { it.value > words.size / 50 }?.key
}

sealed interface Sleep {
    data object Off : Sleep

    data class After(val minutes: Int) : Sleep

    data object ChapterEnd : Sleep
}

val SLEEP_MINUTES = listOf(5, 10, 15, 30, 45, 60)
val SPEECH_RATES = listOf(0.75f, 1f, 1.25f, 1.5f, 2f)
private const val FADE_MILLIS = 20_000f
private const val MIN_VOLUME = 0.1f
private const val CHARACTERS_PER_SECOND = 15f

fun fadeVolume(leftMillis: Long) = (leftMillis / FADE_MILLIS).coerceIn(MIN_VOLUME, 1f)

fun secondsLeft(passages: List<Passage>, from: Int, rate: Float): Long {
    val characters = passages.drop(from).sumOf { it.text.length + 1 }
    return (characters / (CHARACTERS_PER_SECOND * rate)).toLong()
}

fun chapterStarts(passages: List<Passage>, chapters: List<Chapter>) = chapters
    .map { chapter -> chapter to passages.indexOfFirst { it.section >= chapter.section } }
    .filter { it.second >= 0 }
    .distinctBy { it.second }
