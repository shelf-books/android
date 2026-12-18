package dev.tn3w.shelf.data

import androidx.datastore.core.CorruptionException
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import dev.tn3w.shelf.Narration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.time.LocalDate
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.time.Duration

private fun archive(vararg entries: Pair<String, String>): ByteArray {
    val bytes = ByteArrayOutputStream()
    ZipOutputStream(bytes).use { zip ->
        entries.forEach { (name, text) ->
            zip.putNextEntry(ZipEntry(name))
            zip.write(text.toByteArray())
            zip.closeEntry()
        }
    }
    return bytes.toByteArray()
}

class LibraryTest {
    @Test
    fun formatsToggleAndKeepLegacyFormat() {
        val legacy = Saved(1, Shelf.Read, 0, format = BookFormat.Paper)
        val both = legacy.toggledFormat(BookFormat.Ebook)

        assertEquals(listOf(BookFormat.Paper), legacy.owned())
        assertEquals(listOf(BookFormat.Paper, BookFormat.Ebook), both.owned())
        assertEquals(
            emptyList<BookFormat>(),
            both.toggledFormat(BookFormat.Paper)
                .toggledFormat(BookFormat.Ebook).owned(),
        )
    }

    private val serializer = JsonSerializer(LibraryState(), LibraryState.serializer())

    private fun decode(text: String) = runBlocking {
        serializer.readFrom(text.byteInputStream())
    }

    @Test
    fun savedIsbnStaysOptionalBothWays() {
        val old = """{"work":1,"shelf":"Read","updated":2}"""
        assertEquals("", json.decodeFromString<Saved>(old).isbn)
        assertEquals(old, json.encodeToString(Saved(1, Shelf.Read, 2)))
        val future = old.dropLast(1) + ""","isbn":"9780441013593","x":0}"""
        assertEquals("9780441013593", json.decodeFromString<Saved>(future).isbn)
    }

    @Test
    fun undecodableLibraryIsReportedAsCorruptSoItIsNeverOverwritten() {
        val stored = """{"entries":[{"work":1,"shelf":"Unknown","updated":0}]}"""
        assertThrows(CorruptionException::class.java) { decode(stored) }
        assertThrows(CorruptionException::class.java) { decode("{") }
    }

    @Test
    fun libraryStateRoundTripsThroughSerializer() {
        val state = LibraryState(
            entries = listOf(Saved(2, Shelf.Read, 0)),
            recent = listOf("dune"),
            dismissed = setOf(4),
            settings = Settings(margin = 16),
        )
        val output = ByteArrayOutputStream()
        runBlocking { serializer.writeTo(state, output) }
        assertEquals(state, decode(output.toString()))
        assertEquals(LibraryState(), decode("{}"))
    }

    @Test
    fun legacyPreferencesMigrateIntoTypedStates() {
        val entries = listOf(Saved(1, Shelf.Want, 3))
        val progress = mapOf(1 to Progress("1.epub", page = 2))
        val preferences = mutablePreferencesOf(
            stringPreferencesKey("entries") to json.encodeToString(entries),
            stringPreferencesKey("recent") to """["emma"]""",
            stringPreferencesKey("settings") to """{"theme":"Sepia","serif":false}""",
            stringPreferencesKey("dismissed") to "broken",
            stringPreferencesKey("progress") to json.encodeToString(progress),
            stringPreferencesKey("activity") to """{"2026-01-01":5}""",
        )
        val library = preferences.toLibraryState()
        assertEquals(entries, library.entries)
        assertEquals(listOf("emma"), library.recent)
        assertEquals(emptySet<Int>(), library.dismissed)
        assertEquals(Settings(serif = false), library.settings)
        val reading = preferences.toReadingState()
        assertEquals(ReadingState(progress, mapOf("2026-01-01" to 5)), reading)
        assertEquals(LibraryState(), mutablePreferencesOf().toLibraryState())
    }

    @Test
    fun suspendCatchingRethrowsCancellation() {
        assertThrows(CancellationException::class.java) {
            runSuspendCatching { throw CancellationException("stopped") }
        }
        assertEquals("x", runSuspendCatching { error("x") }.exceptionOrNull()?.message)
    }

    @Test
    fun mergeDropsProgressOutsideBooks() {
        val imported = mapOf(
            1 to Progress("../datastore/library"),
            2 to Progress("-2.epub"),
        )
        val merged = ReadingState().merge(Backup(progress = imported))
        assertEquals(mapOf(2 to Progress("-2.epub")), merged.progress)
    }

    @Test
    fun mergeJoinsBookmarksWithoutDuplicates() {
        val kept = Bookmark(section = 1, offset = 40, excerpt = "kept")
        val current = ReadingState(bookmarks = mapOf(2 to listOf(kept)))
        val imported = mapOf(
            2 to listOf(kept.copy(excerpt = "older"), Bookmark(page = 7)),
            3 to listOf(Bookmark(page = 1)),
        )
        val merged = current.merge(Backup(bookmarks = imported)).bookmarks
        val expected = mapOf(
            2 to listOf(kept, Bookmark(page = 7)),
            3 to listOf(Bookmark(page = 1)),
        )
        assertEquals(expected, merged)
    }

    @Test
    fun syncTakesNewerReadingPerBook() {
        val current = ReadingState(
            progress = mapOf(1 to Progress("1.epub", page = 3), 2 to Progress("2.epub")),
            highlights = mapOf(2 to listOf(Highlight(0, 1, 2, "deleted elsewhere"))),
            edited = mapOf(1 to 10, 2 to 5),
        )
        val peer = Backup(
            progress = mapOf(
                1 to Progress("1.epub", page = 1),
                2 to Progress("2.epub", 0, 9),
            ),
            edited = mapOf(1 to 4, 2 to 8),
        )
        val synced = current.synced(peer)
        assertEquals(Progress("1.epub", page = 3), synced.progress[1])
        assertEquals(Progress("2.epub", 0, 9), synced.progress[2])
        assertEquals(emptyMap<Int, List<Highlight>>(), synced.highlights)
        assertEquals(mapOf(1 to 10L, 2 to 8L), synced.edited)
    }

    @Test
    fun syncKeepsRemovedBooksRemoved() {
        val current = LibraryState(removed = mapOf(1 to 20))
        val peer =
            Backup(entries = listOf(Saved(1, Shelf.Read, 10), Saved(2, Shelf.Want, 10)))
        val synced = current.synced(peer)
        assertEquals(listOf(Saved(2, Shelf.Want, 10)), synced.entries)
        val readded = LibraryState(entries = listOf(Saved(1, Shelf.Want, 30)))
        assertEquals(1, readded.synced(Backup(removed = mapOf(1 to 20))).entries.size)
    }

    @Test
    fun redirectMovesBookmarks() {
        val (first, second) = Bookmark(page = 2) to Bookmark(page = 9)
        val stored = mapOf(5 to listOf(first), 42 to listOf(second))
        val alias = mapOf(5 to 42)
        val moved = ReadingState(bookmarks = stored).redirect(alias::get)
        assertEquals(mapOf(42 to listOf(first, second)), moved.bookmarks)
    }

    @Test
    fun redirectMovesListening() {
        val moved = ReadingState(listening = setOf(5, 9)).redirect(mapOf(5 to 42)::get)
        assertEquals(setOf(42, 9), moved.listening)
    }

    @Test
    fun mergeKeepsNetworkAndPrivacySettings() {
        val current = Settings(
            offline = true,
            onlineCovers = false,
            checkUpdates = false,
            catalogueSource = "owner/repo",
        )
        val imported = Settings(
            catalogueSource = "https://evil.example/manifest.json",
            providers = setOf("gutenberg"),
            backupFolder = "content://other",
        )
        val merged = LibraryState(settings = current)
            .merge(Backup(settings = imported.copy(margin = 44)))
        assertEquals(current.copy(margin = 44), merged.settings)
    }

    @Test
    fun staleBackupsKeepNewestDatedZips() {
        val today = LocalDate.of(2030, 1, 10)
        val dated = (0L..9).map { automaticBackupName(today.minusDays(it)) }
        val others = listOf("shelf-library.zip", "notes.txt")
        val stale = staleBackups((dated + others).shuffled(), kept = 3)
        assertEquals(dated.drop(3), stale)
    }

    @Test
    fun watchedFolderImportsNewBooksAndWholeAudiobookFolders() {
        fun file(name: String, folder: String = "") =
            FolderFile("$folder/$name", name, folder)
        val epub = file("Dune.epub")
        val known = file("Old.pdf")
        val loose = file("Solo.mp3")
        val chapterOne = file("01.mp3", "/Hobbit")
        val chapterTwo = file("02.mp3", "/Hobbit")
        val finished = file("01.mp3", "/Done")
        val boxed = listOf(file("One.m4b", "/Box"), file("Two.m4b", "/Box"))
        val audio = listOf(loose, chapterOne, chapterTwo, finished)
        val files = listOf(epub, known, file("cover.jpg")) + audio + boxed
        val seen = setOf(known.uri, chapterOne.uri, finished.uri)
        val groups = folderImports(files, seen)
        val expected =
            listOf(listOf(epub), listOf(loose), listOf(chapterOne, chapterTwo)) +
                boxed.map(::listOf)
        assertEquals(expected.toSet(), groups.toSet())
    }

    @Test
    fun restoredBackupKeepsTheWatchedFolder() {
        val current =
            LibraryState(settings = Settings(watchFolder = "content://tree/books"))
        val imported = Backup(settings = Settings(watchFolder = "content://x"))
        val restored = current.merge(imported)
        assertEquals("content://tree/books", restored.settings.watchFolder)
    }

    @Test
    fun failedBookExtractionLeavesNoFileAndRetries() {
        val directory = Files.createTempDirectory("books").toFile()
        val broken = object : InputStream() {
            private var sent = 0

            override fun read() = if (sent++ < 10) 1 else throw IOException("cut")
        }
        runCatching { extractBook(directory, "books/-2.epub", broken) }
        assertEquals(emptyList<String>(), directory.list()!!.toList())
        extractBook(directory, "books/-2.epub", "book".byteInputStream())
        assertEquals("book", directory.resolve("-2.epub").readText())
        directory.deleteRecursively()
    }

    @Test
    fun mergeClampsImportedReaderSettings() {
        val imported = Settings(
            fontScale = 9f,
            lineSpacing = -1f,
            paragraphSpacing = 5f,
            margin = -5,
        )
        val merged = LibraryState().merge(Backup(settings = imported)).settings
        assertEquals(FONT_SCALES.endInclusive, merged.fontScale)
        assertEquals(SPACING_RANGE.start, merged.lineSpacing)
        assertEquals(PARAGRAPH_SPACING_RANGE.endInclusive, merged.paragraphSpacing)
        assertEquals(MARGIN_RANGE.first, merged.margin)
        val wide = Backup(settings = Settings(lineSpacing = 50f, margin = 9999))
        val large = LibraryState().merge(wide).settings
        assertEquals(SPACING_RANGE.endInclusive, large.lineSpacing)
        assertEquals(MARGIN_RANGE.last, large.margin)
    }

    @Test
    fun redirectMovesBookFilesAndCovers() {
        val directory = Files.createTempDirectory("books").toFile()
        listOf("5-cover-100", "5.epub", "6-cover-200").forEach {
            directory.resolve(it).writeText("x")
        }
        moveBookFiles(directory) { if (it == 5) -9 else null }
        assertEquals(
            listOf("-9-cover-100", "-9.epub", "6-cover-200"),
            directory.list()!!.sorted(),
        )
        directory.deleteRecursively()
    }

    @Test
    fun redirectPointsProgressAtMovedFile() {
        val stored = mapOf(5 to Progress("5.epub", page = 3), 6 to Progress("6.pdf"))
        val moved = ReadingState(stored).redirect { if (it == 5) 42 else null }
        val expected = mapOf(42 to Progress("42.epub", page = 3), 6 to Progress("6.pdf"))
        assertEquals(expected, moved.progress)
    }

    @Test
    fun restoreWithoutLibraryJsonExtractsNothing() {
        val directory = Files.createTempDirectory("books").toFile()
        val missing = archive("books/1.epub" to "book")
        assertEquals(null, readArchive(missing.inputStream(), directory))
        val broken = archive("library.json" to "{", "books/1.epub" to "book")
        runCatching { readArchive(broken.inputStream(), directory) }
        assertEquals(emptyList<String>(), directory.list()!!.toList())
        val valid = archive("library.json" to "{}", "books/1.epub" to "book")
        assertEquals(Backup(), readArchive(valid.inputStream(), directory))
        assertEquals(listOf("1.epub"), directory.list()!!.toList())
        directory.deleteRecursively()
    }

    @Test
    fun oversizedBookExtractionStops() {
        val directory = Files.createTempDirectory("books").toFile()
        val endless = object : InputStream() {
            override fun read() = 1

            override fun read(buffer: ByteArray, offset: Int, length: Int) = length
        }
        runCatching { extractBook(directory, "books/3.epub", endless, limit = 1024) }
        assertEquals(emptyList<String>(), directory.list()!!.toList())
        directory.deleteRecursively()
    }

    @Test
    fun unknownEnumFallsBackToDefault() {
        val decoded = json.decodeFromString<Settings>("""{"theme":"Sepia","margin":12}""")
        assertEquals(Settings(margin = 12), decoded)
    }

    @Test
    fun readerFontKeepsLegacyTypeface() {
        assertEquals(ReaderFont.Serif, Settings().readerFont)
        assertEquals(ReaderFont.Sans, Settings(serif = false).readerFont)
        val chosen = Settings(serif = false, font = ReaderFont.Dyslexic)
        assertEquals(ReaderFont.Dyslexic, chosen.readerFont)
    }

    @Test
    fun settingsSurviveUnknownValues() {
        val decoded = decode("""{"settings":{"theme":"Sepia","serif":false}}""")
        assertEquals(Settings(serif = false), decoded.settings)
    }

    @Test
    fun habitTreatsNonPositiveGoalAsOne() {
        val today = LocalDate.of(2026, 1, 10)
        val activity = mapOf(today.toString() to 3, today.minusDays(1).toString() to 1)
        listOf(0, -5).forEach { goal ->
            val habit = habitOf(activity, goal, today)
            assertEquals(1, habit.goal)
            assertEquals(2, habit.streak)
        }
    }

    @Test
    fun datesEmitNewDayAfterMidnight() = runBlocking {
        val first = LocalDate.of(2026, 1, 10)
        val clock = listOf(first, first, first.plusDays(1)).iterator()
        val emitted = dates({ clock.next() }, Duration.ZERO).take(2).toList()
        assertEquals(listOf(first, first.plusDays(1)), emitted)
    }

    @Test
    fun habitCarriesItsDay() {
        val today = LocalDate.of(2026, 1, 10)
        val habit = habitOf(mapOf(today.minusDays(1).toString() to 5), 5, today)
        assertEquals(today, habit.day)
        assertEquals(listOf(0, 0, 0, 0, 0, 5, 0), habit.week)
    }

    @Test
    fun systemLanguageStoredAsAutomatic() {
        assertEquals("", storedLanguage("de", "de"))
        assertEquals("fr", storedLanguage("fr", "de"))
    }

    @Test
    fun mergeKeepsNewestEntryPerWork() {
        val current =
            listOf(Saved(1, Shelf.Read, 5, rating = 4), Saved(-7, Shelf.Want, 1))
        val imported = listOf(
            Saved(1, Shelf.Want, 3),
            Saved(2, Shelf.Reading, 1),
            Saved(-7, Shelf.Read, 9, "Own", "Me"),
        )
        val merged = LibraryState(current).merge(Backup(entries = imported))
        assertEquals(setOf(current[0], imported[1], imported[2]), merged.entries.toSet())
    }

    @Test
    fun mergeCombinesActivityProgressAndDismissed() {
        val current = Backup(
            progress = mapOf(1 to Progress("1.epub", page = 40)),
            activity = mapOf("2026-01-01" to 5, "2026-01-02" to 9),
            dismissed = setOf(3),
        )
        var library = LibraryState(settings = Settings(onboarded = true)).merge(current)
        var reading = ReadingState().merge(current)
        val imported = Backup(
            progress = mapOf(1 to Progress("1.epub", page = 2), 2 to Progress("2.pdf")),
            activity = mapOf("2026-01-01" to 7, "2026-01-03" to 1),
            dismissed = setOf(4),
            settings = Settings(dailyGoal = 30),
        )
        library = library.merge(imported)
        reading = reading.merge(imported)
        val expected = Backup(
            progress = mapOf(1 to Progress("1.epub", page = 40), 2 to Progress("2.pdf")),
            activity = mapOf("2026-01-01" to 7, "2026-01-02" to 9, "2026-01-03" to 1),
            dismissed = setOf(3, 4),
            settings = Settings(onboarded = true, dailyGoal = 30),
        )
        assertEquals(expected, backupOf(library, reading))
    }

    @Test
    fun streakSurvivesUntilTodayIsOver() {
        val today = LocalDate.of(2026, 3, 29)
        fun day(back: Long) = today.minusDays(back).toString()
        val activity = mapOf(day(1) to 10, day(2) to 12, day(3) to 2, day(4) to 10)
        assertEquals(
            2 to false,
            habitOf(activity, 10, today).let { it.streak to it.done },
        )
        val met = activity + (today.toString() to 10)
        assertEquals(3 to true, habitOf(met, 10, today).let { it.streak to it.done })
        assertEquals(0, habitOf(activity, 10, today.plusDays(1)).streak)
    }

    @Test
    fun reimportUnderNewExtensionPointsProgressAtKeptFile() {
        val progress = mapOf(7 to Progress("7.cbr", section = 2, page = 5))
        val updated = importedProgress(progress, work = 7, name = "7.cbz")
        assertEquals(Progress("7.cbz", section = 2, page = 5), updated[7])
        assertEquals(Progress("8.epub"), importedProgress(progress, 8, "8.epub")[8])
    }

    @Test
    fun openingReaderKeepsSpokenPositionOnItsPage() {
        val start = Progress("7.epub", section = 2, offset = 100, page = 4, pages = 50)
        val next = Progress("7.epub", section = 2, offset = 900)
        val spoken =
            Progress("7.epub", 2, offset = 420, page = 3, pages = 49, spoken = 30)
        val kept = keptPosition(spoken, start, next)
        assertEquals(spoken.copy(page = 4, pages = 50), kept)
        assertEquals(start, keptPosition(spoken.copy(offset = 900), start, next))
        assertEquals(start, keptPosition(spoken.copy(section = 1), start, next))
        assertEquals(start, keptPosition(spoken.copy(file = "7.pdf"), start, next))
        assertEquals(start, keptPosition(null, start, next))
        assertEquals(spoken.copy(page = 4, pages = 50), keptPosition(spoken, start, null))
    }

    @Test
    fun remembersOnlyBooksLeftWhilePlaying() {
        val started = ReadingState().listeningSwitched(from = null, to = 7)
        assertEquals(setOf(7), started.listening)
        assertEquals(setOf(8), started.listeningSwitched(from = 7, to = 8).listening)
        val stopped = started.listeningSwitched(from = 7, to = null)
        assertEquals(emptySet<Int>(), stopped.listening)
    }

    @Test
    fun pausingForgetsTheBookSoOpeningItDoesNotReadAloud() {
        val playing = Narration(work = 7, playing = true)
        val paused = playing.copy(playing = false)
        val started = ReadingState().listeningSwitched(from = null, to = playing.heard)
        val left = started.listeningSwitched(from = playing.heard, to = paused.heard)
        assertEquals(setOf(7), started.listening)
        assertEquals(emptySet<Int>(), left.listening)
    }

    @Test
    fun listeningCountsPagesTurnedNotJumps() {
        val before = Progress("7.epub", page = 10, pages = 50)
        assertEquals(1, listenedPages(before, before.copy(page = 11)))
        assertEquals(0, listenedPages(before, before))
        assertEquals(0, listenedPages(before, before.copy(page = 9)))
        assertEquals(0, listenedPages(before, before.copy(page = 30)))
        assertEquals(0, listenedPages(null, before))
    }

    @Test
    fun deleteOtherFormatsKeepsOnlyNewFileAndOtherWorks() {
        val directory = Files.createTempDirectory("books").toFile()
        val names = listOf("7.epub", "7.pdf", "70.epub", "7-cover-5")
        names.forEach { directory.resolve(it).writeText("x") }

        deleteOtherFormats(directory, work = 7, keep = "7.pdf")

        val remaining = directory.list().orEmpty().sorted()
        assertEquals(listOf("7-cover-5", "7.pdf", "70.epub"), remaining)
    }

    @Test
    fun redirectMovesAliasedWorks() {
        val stored = listOf(Saved(SYNTHETIC + 1, Shelf.Read, 5), Saved(7, Shelf.Want, 1))
        val moved = LibraryState(stored, dismissed = setOf(SYNTHETIC + 1))
            .redirect { if (it == SYNTHETIC + 1) 42 else null }
        assertEquals(listOf(42, 7), moved.entries.map { it.work })
        assertEquals(setOf(42), moved.dismissed)
    }

    @Test
    fun savedKeepsLibraryCover() {
        val cover = LibraryCover(DNB, "9783833911316")
        val book = Book(SYNTHETIC + 1, "T", libraryCover = cover)
        assertEquals(cover, book.toSaved(Shelf.Want).toBook().libraryCover)
        val stored = """{"work":1,"shelf":"Read","updated":0}"""
        assertEquals(null, json.decodeFromString<Saved>(stored).libraryCover)
    }

    @Test
    fun placingKeepsFileLanguageOverCatalogue() {
        val book = Book(SYNTHETIC + 1, "T", language = "en")
        val fresh = placed(book, Shelf.Want, null, now = 10)
        val tagged = fresh.copy(language = "de")
        assertEquals("en", fresh.language)
        assertEquals("de", placed(book, Shelf.Read, tagged, now = 20).language)
    }

    @Test
    fun placingTracksStartAndFinishDates() {
        val book = Book(SYNTHETIC + 1, "T")
        val wanted = placed(book, Shelf.Want, null, now = 10)
        assertEquals(0L to 0L, wanted.started to wanted.finished)
        val reading = placed(book, Shelf.Reading, wanted, now = 20)
        assertEquals(20L, reading.started)
        val again = placed(book, Shelf.Reading, reading.copy(rating = 4), now = 30)
        assertEquals(20L to 4, again.started to again.rating)
        val read = placed(book, Shelf.Read, again, now = 40)
        assertEquals(20L to 40L, read.started to read.finished)
        assertEquals(40L, placed(book, Shelf.Read, read, now = 50).finished)
        assertEquals(60L, placed(book, Shelf.Reading, read, now = 60).started)
    }

    @Test
    fun rereadingKeepsEarlierReads() {
        val book = Book(SYNTHETIC + 1, "T")
        val read = Saved(book.work, Shelf.Read, 5, started = 2, page = 80)
        val again = placed(book, Shelf.Reading, read, now = 10)
        assertEquals(listOf(PastRead(2, 5)), again.pastReads)
        assertEquals(Triple(10L, 0L, 0), again.run { Triple(started, finished, page) })
        val done = placed(book, Shelf.Read, again, now = 20)
        assertEquals(listOf(5L, 20L), done.reads().map { it.finished })
        assertEquals(listOf(PastRead(2, 5)), placed(book, Shelf.Want, done, 30).pastReads)
        val paused = placed(book, Shelf.Reading, placed(book, Shelf.Want, again, 30), 40)
        assertEquals(1, paused.pastReads.size)
        val stored = """{"work":1,"shelf":"Read","updated":0}"""
        assertTrue(json.decodeFromString<Saved>(stored).pastReads.isEmpty())
    }

    @Test
    fun placingKeepsFormatAndPage() {
        val book = Book(SYNTHETIC + 1, "T")
        val paper = placed(book, Shelf.Want, null, now = 1)
            .copy(format = BookFormat.Paper, page = 42)
        val read = placed(book, Shelf.Read, paper, now = 2)
        assertEquals(BookFormat.Paper to 42, read.format to read.page)
        val stored = """{"work":1,"shelf":"Read","updated":0}"""
        assertEquals(null, json.decodeFromString<Saved>(stored).format)
    }

    @Test
    fun placingKeepsLoanUntilReturned() {
        val book = Book(SYNTHETIC + 1, "T")
        val lent = placed(book, Shelf.Want, null, now = 1).lent(" Anna ", now = 2)
        val read = placed(book, Shelf.Read, lent, now = 3)
        assertEquals("Anna" to 2L, read.lentTo to read.lentOn)
        assertEquals("" to 0L, read.returned().run { lentTo to lentOn })
        val stored = """{"work":1,"shelf":"Read","updated":0}"""
        assertTrue(!json.decodeFromString<Saved>(stored).isLent)
    }

    @Test
    fun onlyPagesAheadCountAsRead() {
        assertEquals(12, pagesTurned(30, 42))
        assertEquals(0, pagesTurned(42, 30))
        assertEquals(42, pagesTurned(0, 42))
    }

    @Test
    fun editingKeepsLegacyFinishDate() {
        val entries = listOf(Saved(1, Shelf.Read, 5), Saved(2, Shelf.Reading, 6))
        val edited = entries.edited(1, now = 9) { it.copy(rating = 5) }
        assertEquals(Saved(1, Shelf.Read, 9, rating = 5, finished = 5), edited[0])
        assertEquals(entries[1], edited[1])
        val book = Book(1, "T")
        assertEquals(5L, placed(book, Shelf.Read, entries[0], now = 9).finished)
    }

    @Test
    fun placingKeepsReviewNotesAndLists() {
        val book = Book(SYNTHETIC + 1, "T")
        val previous = placed(book, Shelf.Want, null, now = 10)
            .copy(review = "Loved it", notes = "Lent to Anna", lists = listOf("Lent"))
        val read = placed(book, Shelf.Read, previous, now = 20)
        assertEquals(
            Triple("Loved it", "Lent to Anna", listOf("Lent")),
            Triple(read.review, read.notes, read.lists),
        )
    }

    @Test
    fun listsIgnoreCaseAndExtraSpaces() {
        val lists = withList(listOf("Favourites"), "  favourites ")
        assertEquals(listOf("Favourites"), lists)
        val spaced = withList(lists, " Lent  to\tAnna")
        assertEquals(listOf("Favourites", "Lent to Anna"), spaced)
        assertEquals(listOf("Favourites"), withList(lists, " , "))
        assertEquals(emptyList<String>(), toggledList(lists, "FAVOURITES"))
        assertEquals(listOf("Favourites", "Gift"), toggledList(lists, "Gift"))
    }

    @Test
    fun renamingListMergesAndDeletingKeepsBooks() {
        val entries = listOf(
            Saved(1, Shelf.Read, 1, lists = listOf("lent", "Gift")),
            Saved(2, Shelf.Want, 2, lists = listOf("Gift")),
            Saved(3, Shelf.Want, 3),
        )
        assertEquals(listOf("Gift", "lent"), entries.listNames())
        val renamed = entries.renamedList("LENT", "Gift")
        assertEquals(
            listOf(listOf("Gift"), listOf("Gift"), emptyList()),
            renamed.map {
                it.lists
            },
        )
        assertEquals(entries[2], renamed[2])
        val deleted = entries.renamedList("gift", null)
        assertEquals(
            listOf(listOf("lent"), emptyList(), emptyList()),
            deleted.map {
                it.lists
            },
        )
        assertEquals(3, deleted.size)
    }

    @Test
    fun bookListsGroupBooksByName() {
        val entries = listOf(
            Saved(1, Shelf.Read, 1, lists = listOf("Gift")),
            Saved(2, Shelf.Want, 2, lists = listOf("gift", "Lent")),
        )
        val lists = entries.bookLists()
        assertEquals(listOf("Gift", "Lent"), lists.map { it.name })
        assertEquals(
            listOf(listOf(1, 2), listOf(2)),
            lists.map { list ->
                list.books.map { it.work }
            },
        )
        assertEquals(listOf("Gift"), entries.commonLists())
        assertEquals(emptyList<String>(), emptyList<Saved>().commonLists())
    }

    @Test
    fun togglingListForSeveralBooksAddsThenRemoves() {
        val entries = listOf(
            Saved(1, Shelf.Read, 1, lists = listOf("Gift")),
            Saved(2, Shelf.Want, 2),
            Saved(3, Shelf.Want, 3),
        )
        val added = entries.toggledList(listOf(1, 2), "gift")
        assertEquals(
            listOf(listOf("Gift"), listOf("gift"), emptyList()),
            added.map {
                it.lists
            },
        )
        val removed = added.toggledList(listOf(1, 2), "GIFT")
        assertEquals(List(3) { emptyList<String>() }, removed.map { it.lists })
    }

    @Test
    fun listTextNamesEveryBook() {
        val books =
            listOf(
                Saved(1, Shelf.Read, 1, "Dune", "Frank Herbert"),
                Saved(2, Shelf.Want, 2, "Emma"),
            )
        assertEquals("Lent\n\n• Dune — Frank Herbert\n• Emma", listText("Lent", books))
    }

    @Test
    fun reimportingKnownContentKeepsTheBooksName() {
        val known = Saved(7, Shelf.Reading, 0, title = "River Song", author = "Ann Lee")
        val metadata = Metadata("Copy", "Someone")

        val name = importedName(known, metadata, "copy-of-river.txt", "")

        assertEquals(Metadata("River Song", "Ann Lee"), name)
    }

    @Test
    fun namesNewImportsFromMetadataOrFileName() {
        val tagged = importedName(null, Metadata("Harbour", "Bo"), "file.epub", "")
        val untagged = importedName(null, null, "harbour_lights.txt", "Cy")

        assertEquals(Metadata("Harbour", "Bo"), tagged)
        assertEquals(Metadata("harbour lights", "Cy"), untagged)
    }

    @Test
    fun takingABookOffItsShelfKeepsItRemovedAfterSync() {
        val book = Book(42, "Imported")
        val saved = LibraryState().withPlaced(book, Shelf.Read, now = 10)
        val removed = saved.withPlaced(book, null, now = 20)
        assertEquals(emptyList<Saved>(), removed.entries)
        assertEquals(mapOf(42 to 20L), removed.removed)
        val peer = Backup(entries = saved.entries)
        assertEquals(emptyList<Saved>(), removed.synced(peer).entries)
        assertEquals(removed, removed.withPlaced(Book(7, "Never saved"), null, now = 30))
    }

    @Test
    fun linkingMovesLocalBooksOntoCatalogueMatches() {
        val linked = Book(42, "Fox Runner", cover = 7)
        val find: BookFinder = { title, _ -> linked.takeIf { title == linked.title } }
        val imported = Saved(-5, Shelf.Reading, 1, "Fox Runner", "A", cover = 3)
        val stranger = Saved(-6, Shelf.Want, 1, "Unknown", "B")
        val entries = listOf(imported.copy(lists = listOf("Fav"), notes = "n"), stranger)
        val matches = catalogueMatches(entries, find)
        assertEquals(mapOf(-5 to linked), matches)

        val state = LibraryState(entries).linked(matches, now = 9)
        val moved = state.entries.first { it.work == 42 }
        val shelves = state.entries.associate { it.work to it.shelf }
        assertEquals(mapOf(42 to Shelf.Reading, -6 to Shelf.Want), shelves)
        assertEquals(7 to listOf("Fav"), moved.cover to moved.lists)
        assertEquals("n", moved.notes)
        assertEquals(emptyMap<Int, Book>(), catalogueMatches(state.entries, find))

        val reading = ReadingState(mapOf(-5 to Progress("-5.epub", page = 4)))
        val progress = reading.redirect { matches[it]?.work }.progress
        assertEquals(mapOf(42 to Progress("42.epub", page = 4)), progress)
    }

    @Test
    fun linkingKeepsTheCoverOfTheImportedFile() {
        val matches = mapOf(-5 to Book(42, "Fox Runner", cover = 7))
        val imported = Saved(-5, Shelf.Reading, 1, "Fox Runner", "A", cover = 3)
        val state = LibraryState(listOf(imported), covers = mapOf(-5 to ChosenCover()))
        val own = ChosenCover("42-cover-3", 9)
        assertEquals(mapOf(42 to own), state.linked(matches, now = 9).covers)

        val chosen = mapOf(42 to ChosenCover("https://images.example/c.jpg", 1))
        assertEquals(chosen, state.copy(covers = chosen).linked(matches, now = 9).covers)

        val coverless = LibraryState(listOf(imported.copy(cover = 0)))
        val linked = coverless.linked(matches, now = 9)
        assertEquals(emptyMap<Int, ChosenCover>(), linked.covers)
    }

    @Test
    fun linkingSkipsEntriesRemovedSinceMatching() {
        val matches = mapOf(-5 to Book(42, "Fox Runner"))
        val stranger = Saved(-6, Shelf.Want, 1, "Unknown", "B")
        val state = LibraryState(listOf(stranger)).linked(matches, now = 9)
        assertEquals(listOf(stranger), state.entries)
    }

    @Test
    fun syncAfterLinkingDropsTheImportedDuplicateOnBothDevices() {
        val book = Book(42, "Fox Runner")
        val imported = Saved(-5, Shelf.Reading, 5, "Fox Runner", "A")
        val linked = LibraryState(listOf(imported)).linked(mapOf(-5 to book), now = 9)
        assertEquals(mapOf(-5 to 42), linked.linked)
        assertEquals(9L, linked.removed[-5])

        val peer = LibraryState(listOf(imported.copy(updated = 6)))
        val here = linked.synced(backupOf(peer, ReadingState()))
        assertEquals(listOf(42), here.entries.map { it.work })

        val there = peer.synced(backupOf(linked, ReadingState()))
        assertEquals(
            listOf(42 to Shelf.Reading),
            there.entries.map {
                it.work to it.shelf
            },
        )
        assertEquals(mapOf(-5 to 42), there.linked)
    }

    @Test
    fun movingKeepsAnExistingFileAndDropsOnlyIdenticalImports() {
        val directory = Files.createTempDirectory("books").toFile()
        directory.resolve("42.epub").writeText("catalogue")
        directory.resolve("-5.epub").writeText("other")
        directory.resolve("43.epub").writeText("same")
        directory.resolve("-6.epub").writeText("same")
        moveBookFiles(directory, mapOf(-5 to 42, -6 to 43)::get)

        val names = directory.list().orEmpty().toSet()
        assertEquals(setOf("42.epub", "-5.epub", "43.epub"), names)
        assertEquals("catalogue", directory.resolve("42.epub").readText())
        directory.deleteRecursively()
    }

    @Test
    fun linkingSkipsMatchesWhoseCatalogueBookHasAnotherFile() {
        val matches = mapOf(-5 to Book(42, "A"), -6 to Book(43, "B"), -7 to Book(44, "C"))
        val files = mapOf(
            -5 to Progress("-5.epub"),
            42 to Progress("42.epub"),
            -6 to Progress("-6.pdf"),
            43 to Progress("43.pdf"),
            -7 to Progress("-7.epub"),
        )
        val kept = linkableMatches(matches, files) { first, _ -> first == "-6.pdf" }
        assertEquals(setOf(-6, -7), kept.keys)
    }

    @Test
    fun coverCheckKeyChangesWhenTheFileIsReplaced() {
        val file = Files.createTempFile("book", ".epub").toFile()
        file.writeText("first")
        val before = coverCheckKey(file)
        assertEquals(before, coverCheckKey(file))
        file.writeText("second, longer")
        assertNotEquals(before, coverCheckKey(file))
        file.delete()
    }
}
