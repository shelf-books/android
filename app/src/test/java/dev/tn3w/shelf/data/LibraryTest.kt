// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import androidx.datastore.core.CorruptionException
import dev.tn3w.shelf.Narration
import dev.tn3w.shelf.R
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.time.LocalDate
import kotlin.time.Duration

class LibraryTest {
    @get:Rule
    val folder = TemporaryFolder()

    private fun archive(vararg entries: Pair<String, String>) =
        zip(folder.newFile(), entries.associate { it.first to it.second.toByteArray() })
            .inputStream()

    @Test
    fun fontScaleStepsDoNotDrift() {
        val scale = (1..3).fold(1f) { scale, _ -> steppedFontScale(scale, -0.1f) }
        val back = (1..3).fold(scale) { current, _ -> steppedFontScale(current, 0.1f) }
        assertEquals(1f, back)
        assertEquals(FONT_SCALES.endInclusive, steppedFontScale(1.8f, 0.1f))
    }

    @Test
    fun formatsToggle() {
        val paper = Saved(1, Shelf.Read, 0).toggledFormat(BookFormat.Paper)
        val both = paper.toggledFormat(BookFormat.Ebook)

        assertEquals(listOf(BookFormat.Paper), paper.formats)
        assertEquals(listOf(BookFormat.Paper, BookFormat.Ebook), both.formats)
        assertEquals(
            emptyList<BookFormat>(),
            both.toggledFormat(BookFormat.Paper).toggledFormat(BookFormat.Ebook).formats,
        )
    }

    @Test
    fun paperCopyOfANewBookGoesOnTheChosenShelf() {
        val book = bookOf(1, "Harbour of Glass", "Mira Oldenkamp")

        val saved = LibraryState().withPaper(book, Shelf.Want, now = 10).entries.single()

        assertEquals(Shelf.Want, saved.shelf)
        assertEquals("Harbour of Glass", saved.title)
        assertEquals(listOf(BookFormat.Paper), saved.formats)
    }

    @Test
    fun scannedFinishedBooksStayUndatedUntilTheyGetADate() {
        val book = bookOf(1, "Harbour of Glass", "Mira Oldenkamp")
        val now = System.currentTimeMillis()

        val scanned = LibraryState().withPaper(book, Shelf.Read, now)
        val rated = scanned.entries.edited(1, now) { it.copy(rating = 4) }
        val today = millisOf(LocalDate.now())
        val dated = rated.edited(1, now) { it.copy(finished = today) }

        assertNull(scanned.entries.single().finishedOn())
        assertNull(rated.single().finishedOn())
        assertEquals("", parseCsv(csvOf(rated))[1][5])
        assertEquals(LocalDate.now(), dated.single().finishedOn())
    }

    @Test
    fun paperCopyKeepsWhatIsSavedAndIsAddedOnce() {
        val ebook = Saved(
            1,
            Shelf.Read,
            5,
            "Harbour of Glass",
            rating = 4,
            finished = 3,
            formats = listOf(BookFormat.Ebook),
        )
        val library = LibraryState(listOf(ebook))

        val once = library.withPaper(ebook.toBook(), Shelf.Want, now = 10)
        val twice = once.withPaper(ebook.toBook(), Shelf.Want, now = 10)

        val both = listOf(BookFormat.Ebook, BookFormat.Paper)
        assertEquals(listOf(ebook.copy(updated = 10, formats = both)), once.entries)
        assertEquals(once, twice)
    }

    private val serializer = JsonSerializer(LibraryState(), LibraryState.serializer())

    private fun decode(text: String) = runBlocking {
        serializer.readFrom(text.byteInputStream())
    }

    @Test
    fun savedDetailsStayOptionalBothWays() {
        val old = """{"work":1,"shelf":"Read","updated":2}"""
        assertEquals(Saved(1, Shelf.Read, 2), json.decodeFromString<Saved>(old))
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
        assertEquals(ReadingState(), json.decodeFromString<ReadingState>("{}"))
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
    fun importsKeepOnlyKnownCovers() {
        val kept = mapOf(
            1 to ChosenCover("1-cover-5", 2),
            2 to ChosenCover("$COVERS/b/id/7-L.jpg", 2),
            3 to ChosenCover("", 2),
        )
        val unknown = listOf(
            "https://tracker.example/pixel.png",
            "$COVERS.tracker.example/b/id/7-L.jpg",
            "$COVERS@tracker.example/7-L.jpg",
            "http://covers.openlibrary.org/b/id/7-L.jpg",
            "../datastore/library",
        ).mapIndexed { index, image -> index + 10 to ChosenCover(image, 2) }
        val current = LibraryState(covers = mapOf(10 to ChosenCover("10-cover-1", 1)))
        val backup = Backup(covers = kept + unknown)
        assertEquals(current.covers + kept, current.merge(backup).covers)
        assertEquals(current.covers + kept, current.synced(backup).covers)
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
    fun mergeKeepsNetworkAndPrivacySettings() {
        val current = Settings(
            offline = true,
            onlineCovers = false,
            checkUpdates = false,
            catalogueSource = "owner/repo",
            watchFolder = "content://tree/books",
        )
        val imported = Settings(
            catalogueSource = "https://evil.example/manifest.json",
            providers = setOf("gutenberg"),
            backupFolder = "content://other",
            watchFolder = "content://x",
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
    fun failedBookExtractionLeavesNoFileAndRetries() {
        val directory = folder.newFolder()
        val broken = object : InputStream() {
            private var sent = 0

            override fun read() = if (sent++ < 10) 1 else throw IOException("cut")
        }
        runCatching { extractBook(directory, "books/-2.epub", broken) }
        assertEquals(emptyList<String>(), directory.list()!!.toList())
        extractBook(directory, "books/-2.epub", "book".byteInputStream())
        assertEquals("book", directory.resolve("-2.epub").readText())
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
        val directory = folder.newFolder()
        listOf("5-cover-100", "5.epub", "6-cover-200").forEach {
            directory.resolve(it).writeText("x")
        }
        moveBookFiles(directory) { if (it == 5) -9 else null }
        assertEquals(
            listOf("-9-cover-100", "-9.epub", "6-cover-200"),
            directory.list()!!.sorted(),
        )
    }

    @Test
    fun redirectMovesProgressBookmarksAndListening() {
        val (first, second) = Bookmark(page = 2) to Bookmark(page = 9)
        val state = ReadingState(
            mapOf(5 to Progress("5.epub", page = 3), 6 to Progress("6.pdf")),
            bookmarks = mapOf(5 to listOf(first), 42 to listOf(second)),
            listening = setOf(5, 9),
        )
        val moved = state.redirect(mapOf(5 to 42)::get)
        val expected = mapOf(42 to Progress("42.epub", page = 3), 6 to Progress("6.pdf"))
        assertEquals(expected, moved.progress)
        assertEquals(mapOf(42 to listOf(first, second)), moved.bookmarks)
        assertEquals(setOf(42, 9), moved.listening)
    }

    @Test
    fun restoreWithoutLibraryJsonExtractsNothing() {
        val directory = folder.newFolder()
        val missing = archive("books/1.epub" to "book")
        assertEquals(null, readArchive(missing, directory))
        val broken = archive("library.json" to "{", "books/1.epub" to "book")
        runCatching { readArchive(broken, directory) }
        assertEquals(emptyList<String>(), directory.list()!!.toList())
        val valid = archive("library.json" to "{}", "books/1.epub" to "book")
        assertEquals(Backup(), readArchive(valid, directory))
        assertEquals(listOf("1.epub"), directory.list()!!.toList())
    }

    @Test
    fun oversizedBookExtractionStops() {
        val directory = folder.newFolder()
        val endless = object : InputStream() {
            override fun read() = 1

            override fun read(buffer: ByteArray, offset: Int, length: Int) = length
        }
        runCatching { extractBook(directory, "books/3.epub", endless, limit = 1024) }
        assertEquals(emptyList<String>(), directory.list()!!.toList())
    }

    @Test
    fun settingsSurviveUnknownValues() {
        val decoded = decode("""{"settings":{"theme":"Sepia","margin":12}}""")
        assertEquals(Settings(margin = 12), decoded.settings)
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
    fun habitWithoutStreakAsksToStartOne() {
        val today = LocalDate.of(2026, 1, 10)
        val started = habitOf(mapOf(today.toString() to 7), 10, today)
        assertEquals(R.plurals.start_streak to 3, started.messagePlural())

        val yesterday = today.minusDays(1).toString()
        val kept = habitOf(mapOf(yesterday to 10, today.toString() to 7), 10, today)
        assertEquals(R.plurals.pages_left to 3, kept.messagePlural())
        val waiting = habitOf(mapOf(yesterday to 10), 10, today)
        assertEquals(R.plurals.keep_streak to 10, waiting.messagePlural())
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
    fun pausingForgetsTheBookSoOpeningItDoesNotReadAloud() {
        val playing = Narration(work = 7, playing = true)
        val paused = playing.copy(playing = false)
        val started = ReadingState().listeningSwitched(from = null, to = playing.heard)
        val left = started.listeningSwitched(from = playing.heard, to = paused.heard)
        val switched = started.listeningSwitched(from = playing.heard, to = 8)
        assertEquals(setOf(7), started.listening)
        assertEquals(setOf(8), switched.listening)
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
        val directory = folder.newFolder()
        val names = listOf("7.epub", "7.pdf", "70.epub", "7-cover-5")
        names.forEach { directory.resolve(it).writeText("x") }

        deleteOtherFormats(directory, work = 7, keep = "7.pdf")

        val remaining = directory.list().orEmpty().sorted()
        assertEquals(listOf("7-cover-5", "7.pdf", "70.epub"), remaining)
    }

    @Test
    fun otherContentIsFoundInAnyFormatOfTheSameWork() {
        val directory = folder.newFolder()
        val imported = directory.resolve("-3.epub").apply { writeText("new") }
        directory.resolve("70.epub").writeText("other work")
        directory.resolve("7-cover-5").writeText("cover")
        assertFalse(hasOtherContent(directory, work = 7, imported))

        directory.resolve("7.epub").writeText("new")
        assertFalse(hasOtherContent(directory, work = 7, imported))

        directory.resolve("7.pdf").writeText("old")
        assertTrue(hasOtherContent(directory, work = 7, imported))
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
    }

    @Test
    fun placingKeepsLoanUntilReturned() {
        val book = Book(SYNTHETIC + 1, "T")
        val lent = placed(book, Shelf.Want, null, now = 1).lent(" Anna ", now = 2)
        val read = placed(book, Shelf.Read, lent, now = 3)
        assertEquals("Anna" to 2L, read.lentTo to read.lentOn)
        assertEquals("" to 0L, read.returned().run { lentTo to lentOn })
    }

    @Test
    fun onlyPagesAheadCountAsRead() {
        assertEquals(12, pagesTurned(30, 42))
        assertEquals(0, pagesTurned(42, 30))
        assertEquals(42, pagesTurned(0, 42))
    }

    @Test
    fun paperBooksShowProgressOnceTheirPageCountIsKnown() {
        val paper = Saved(1, Shelf.Reading, 1, formats = listOf(BookFormat.Paper))
        assertNull(paper.copy(page = 50).fraction(null))
        assertNull(paper.copy(pages = 200).fraction(null))
        val quarter = paper.copy(page = 50, pages = 200)
        assertEquals(0.25f, quarter.fraction(null))
        assertNull(quarter.copy(formats = emptyList()).fraction(null))
        assertEquals(1f, paper.copy(page = 200, pages = 200).fraction(null))
        assertEquals(1f, paper.copy(page = 210, pages = 200).fraction(null))
    }

    @Test
    fun furthestOfFileAndPaperCounts() {
        val formats = listOf(BookFormat.Paper)
        val paper = Saved(1, Shelf.Reading, 1, formats = formats, page = 50, pages = 200)
        assertEquals(0.25f, paper.fraction(Progress("1.epub")))
        assertEquals(0.25f, paper.fraction(Progress("1.epub", page = 9, pages = 100)))
        assertEquals(0.5f, paper.fraction(Progress("1.epub", page = 49, pages = 100)))
    }

    @Test
    fun rereadingKeepsThePageCount() {
        val book = Book(SYNTHETIC + 1, "T")
        val read = placed(book, Shelf.Read, null, now = 1).copy(page = 200, pages = 200)
        val again = placed(book, Shelf.Reading, read, now = 2)
        assertEquals(0 to 200, again.page to again.pages)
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
    fun placingKeepsPersonalDetails() {
        val book = Book(SYNTHETIC + 1, "T")
        val previous = placed(book, Shelf.Want, null, now = 10)
            .copy(
                review = "Loved it",
                notes = "Lent to Anna",
                lists = listOf("Lent"),
                formats = listOf(BookFormat.Paper),
                page = 42,
            )
        val read = placed(book, Shelf.Read, previous, now = 20)
        val expected = previous.copy(shelf = Shelf.Read, updated = 20, finished = 20)
        assertEquals(expected, read)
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
            renamed.map { it.lists },
        )
        assertEquals(entries[2], renamed[2])
        val deleted = entries.renamedList("gift", null)
        assertEquals(
            listOf(listOf("lent"), emptyList(), emptyList()),
            deleted.map { it.lists },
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
            lists.map { list -> list.books.map { it.work } },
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
            added.map { it.lists },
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
    fun booksFromOtherDevicesGetTheCoverOfTheCatalogue() {
        val arrived = Saved(42, Shelf.Reading, 10, "Fox Runner", "A")
        val online = arrived.copy(work = 43)
        val covered = arrived.copy(work = 44, cover = 3)
        val own = arrived.copy(work = -5)
        val unknown = arrived.copy(work = 45)
        val library = LibraryState(listOf(arrived, online, covered, own, unknown))
        assertEquals(setOf(42, 43, 45), library.withoutCover())

        val address = LibraryCover(5, "43/en")
        val found = library.withCovers(
            listOf(
                Book(42, "Renamed", cover = 7),
                Book(43, "Renamed", libraryCover = address),
                Book(44, "Renamed", cover = 9),
            ),
        )
        val expected =
            listOf(arrived.copy(cover = 7), online.copy(libraryCover = address))
        assertEquals(expected + listOf(covered, own, unknown), found.entries)
        assertEquals(setOf(45), found.withoutCover())
    }

    @Test
    fun linkingMovesLocalBooksOntoCatalogueMatches() = runBlocking {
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
    fun linkingKeepsTheFurthestPositionAndAllHighlights() {
        val read = Progress("42.pdf", page = 48, pages = 440)
        val reopened = Progress("-5.pdf", page = 0, pages = 440)
        val old = Highlight(48, 0, 4, "lamp", created = 1)
        val new = Highlight(2, 0, 3, "fox", created = 2)
        val alias = mapOf(-5 to 42)::get
        for (progress in listOf(
            mapOf(42 to read, -5 to reopened),
            mapOf(-5 to reopened, 42 to read),
        )) {
            val highlights = mapOf(42 to listOf(old), -5 to listOf(new))
            val linked = ReadingState(progress, highlights = highlights).redirect(alias)
            assertEquals(mapOf(42 to read), linked.progress)
            assertEquals(mapOf(42 to listOf(old, new)), linked.highlights)
        }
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
            there.entries.map { it.work to it.shelf },
        )
        assertEquals(mapOf(-5 to 42), there.linked)
    }

    @Test
    fun movingKeepsAnExistingFileAndDropsOnlyIdenticalImports() {
        val directory = folder.newFolder()
        directory.resolve("42.epub").writeText("catalogue")
        directory.resolve("-5.epub").writeText("other")
        directory.resolve("43.epub").writeText("same")
        directory.resolve("-6.epub").writeText("same")
        moveBookFiles(directory, mapOf(-5 to 42, -6 to 43)::get)

        val names = directory.list().orEmpty().toSet()
        assertEquals(setOf("42.epub", "-5.epub", "43.epub"), names)
        assertEquals("catalogue", directory.resolve("42.epub").readText())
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
        val file = folder.newFile()
        file.writeText("first")
        val before = coverCheckKey(file)
        assertEquals(before, coverCheckKey(file))
        file.writeText("second, longer")
        assertNotEquals(before, coverCheckKey(file))
    }

    @Test
    fun readingABookMovesItOnlyFromTheWantShelf() {
        val shelves = Shelf.entries.associateWith(::shelfOnRead)
        val expected = Shelf.entries.associateWith { it } + (Shelf.Want to Shelf.Reading)
        assertEquals(expected, shelves)
    }
}
