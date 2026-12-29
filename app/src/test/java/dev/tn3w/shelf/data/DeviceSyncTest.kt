// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

private const val NOW = 1_800_000_000_000
private const val TODAY = "2027-01-15"
private const val STORY = "Ida rowed out. The grey water slept. Morning came at last."
private val ENTRY = Saved(
    work = 7,
    shelf = Shelf.Read,
    updated = 5_000,
    title = "The Grey Water",
    author = "Ida Example",
    rating = 4,
    isbn = "9780000000002",
    added = 1_000,
    started = 2_000,
    finished = 3_000,
    review = "Calm",
    notes = "From Ole",
    lists = listOf("Summer", "At sea"),
    formats = listOf(BookFormat.Paper, BookFormat.Ebook),
    page = 12,
    pastReads = listOf(PastRead(100, 200), PastRead(0, 900)),
    language = "en",
    lentTo = "Mia",
    lentOn = 4_000,
    pages = 240,
)

private class Contents(vararg files: String) : BookContents {
    val files = files.toMutableSet()

    override fun versionOf(name: String) = name.takeIf { it in files }

    override fun hashOf(name: String) =
        name.hashCode().toUInt().toString(16).padStart(64, '0')

    override fun textOf(name: String): BookText? {
        if (name !in files) return null
        val pieces = listOf(SourceText(STORY, place = 0 to 0))
        return BookText(listOf(FileText("one.xhtml", 1, pieces)))
    }
}

private class Device(
    network: FakeNetwork,
    name: String,
    val contents: Contents = Contents("7.epub"),
) {
    private val engine = FakeSyncEngine(network, name)
    private var after = emptyMap<String, Long>()
    private var ids = 0

    /** Without the notes of the first exchange that nothing here is removed. */
    val sent get() = engine.sent.filter { it.fields != fields("removed" to null) }
    var state = SyncState(LibraryState(), ReadingState(), SyncMemory(name, TODAY))
    val entry get() = state.library.entries.single()

    fun library(change: LibraryState.() -> LibraryState) {
        state = state.copy(library = state.library.change())
    }

    fun reading(change: ReadingState.() -> ReadingState) {
        state = state.copy(reading = state.reading.change())
    }

    fun receive(vararg items: SyncItem) = exchange(items.toList())

    fun sync() {
        engine.sent.clear()
        exchange(emptyList())
        val answer = engine.changesNow(after)
        after = answer.after
        exchange(answer.changes)
    }

    private fun exchange(received: List<SyncItem>) {
        val (next, changes) = state.exchanged(received, contents, NOW) { "new${ids++}" }
        state = next
        engine.set("home", changes)
    }
}

private fun fields(vararg fields: Pair<String, Any?>) =
    fields.associate { (name, value) ->
        name to when (value) {
            is Number -> JsonPrimitive(value)
            is Boolean -> JsonPrimitive(value)
            is String -> JsonPrimitive(value)
            else -> JsonNull
        }
    }

class DeviceSyncTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val network = FakeNetwork()
    private val phone = Device(network, "a")
    private val computer = Device(network, "b")

    private fun syncBoth() {
        phone.sync()
        computer.sync()
        phone.sync()
    }

    private fun assertQuiet() {
        for (device in listOf(phone, computer)) {
            device.sync()
            assertEquals(emptyList<SyncItem>(), device.sent)
        }
    }

    private fun pairWithNotes() {
        phone.library { copy(entries = listOf(ENTRY)) }
        phone.reading {
            copy(
                progress = mapOf(7 to Progress("7.epub", offset = 15, pages = 10)),
                edited = mapOf(7 to 6_000),
                bookmarks = mapOf(7 to listOf(Bookmark(0, 15, 2, "The grey"))),
                highlights = mapOf(
                    7 to listOf(Highlight(0, 19, 29, "grey water", created = 5_500)),
                ),
            )
        }
        computer.reading { copy(progress = mapOf(7 to Progress("7.epub", pages = 100))) }
        syncBoth()
    }

    @Test
    fun itemsNameEveryWork() {
        assertEquals("work:7", bookItem(7))
        assertEquals("book:2147483648", bookItem(Int.MIN_VALUE))
        for (work in listOf(1, Int.MAX_VALUE, -1, Int.MIN_VALUE)) {
            assertEquals(work, workOf(bookItem(work)))
        }
        for (item in listOf("work:0", "work:2147483648", "book:2147483649", "book:x")) {
            assertNull(item, workOf(item))
        }
    }

    @Test
    fun aWholeEntrySurvivesTheRoundTrip() {
        phone.library { copy(entries = listOf(ENTRY)) }
        syncBoth()
        assertEquals(ENTRY.copy(updated = 3_000), computer.entry)
        assertEquals(ENTRY, phone.entry)
        assertQuiet()
    }

    @Test
    fun oldDataKeepsItsAgeAndLeavesOutEmptyFields() {
        val unread = Saved(8, Shelf.Want, NOW + 5, "Low Tide")
        phone.library { copy(entries = listOf(ENTRY, unread), dismissed = setOf(9)) }
        phone.sync()
        assertEquals(5_000L, phone.sent.single { it.item == "work:7" }.time)
        val wanted = phone.sent.single { it.item == "work:8" }
        assertEquals(NOW, wanted.time)
        assertEquals(setOf("title", "shelf"), wanted.fields.keys)
        assertEquals(
            SyncItem("work:9", fields("dismissed" to true), 0),
            phone.sent.single { it.item == "work:9" },
        )
    }

    @Test
    fun laterChangesSendOnlyWhatChanged() {
        phone.library { copy(entries = listOf(ENTRY)) }
        syncBoth()
        phone.library {
            copy(entries = entries.edited(7, NOW) { it.copy(rating = 5, notes = "") })
        }
        phone.sync()
        val change = SyncItem("work:7", fields("rating" to 5, "notes" to null))
        assertEquals(listOf(change), phone.sent)
        computer.sync()
        assertEquals(5 to "", computer.entry.run { rating to notes })
        assertEquals(NOW, computer.entry.updated)
        assertQuiet()
    }

    @Test
    fun pairingTwoLibrariesKeepsTheNewestOfEachField() {
        val older = ENTRY.copy(updated = 4_000, rating = 1, lists = listOf("Winter"))
        phone.library { copy(entries = listOf(ENTRY.copy(review = ""))) }
        computer.library {
            copy(entries = listOf(older, Saved(-5, Shelf.Want, 1, "Own Notes")))
        }
        syncBoth()
        val merged = phone.state.library.entries.first { it.work == 7 }
        assertEquals(4, merged.rating)
        assertEquals("Calm", merged.review)
        assertEquals(setOf("Summer", "At sea", "Winter"), merged.lists.toSet())
        val titles = phone.state.library.entries.map { it.title }.toSet()
        assertEquals(setOf("The Grey Water", "Own Notes"), titles)
        assertEquals(titles, computer.state.library.entries.map { it.title }.toSet())
        assertQuiet()
    }

    @Test
    fun changesOnBothSidesSurviveAndTheUnsentOneWins() {
        phone.library { copy(entries = listOf(ENTRY)) }
        syncBoth()
        phone.library { copy(entries = entries.edited(7, NOW) { it.copy(rating = 2) }) }
        phone.receive(SyncItem("work:7", fields("rating" to 5, "notes" to "Desk")))
        assertEquals(2 to "Desk", phone.entry.run { rating to notes })
    }

    @Test
    fun removedBooksComeBackOnlyWhenAddedAgain() {
        pairWithNotes()
        computer.library { copy(entries = emptyList()) }
        computer.sync()
        assertTrue(SyncItem("work:7", fields("removed" to true)) in computer.sent)
        phone.sync()
        assertTrue(phone.state.library.entries.isEmpty())
        assertEquals(NOW, phone.state.library.removed[7])

        phone.receive(SyncItem("work:7", fields("notes" to "Later")))
        assertTrue(phone.state.library.entries.isEmpty())
        phone.receive(SyncItem("work:7", fields("removed" to null)))
        assertEquals("The Grey Water" to "Later", phone.entry.run { title to notes })
        assertTrue(phone.entry.updated > NOW)
    }

    @Test
    fun combiningLibrariesKeepsWhatOnlyOneHasRemoved() {
        val network = FakeNetwork()
        val computer = Device(network, "computer")
        computer.library { copy(entries = listOf(ENTRY)) }
        computer.sync()
        computer.library { copy(entries = emptyList()) }
        computer.sync()

        val phone = Device(network, "phone")
        phone.library { copy(entries = listOf(ENTRY)) }
        phone.sync()
        computer.sync()
        phone.sync()
        assertEquals("The Grey Water", phone.entry.title)
        assertEquals("The Grey Water", computer.entry.title)

        computer.library { copy(entries = emptyList()) }
        computer.sync()
        phone.sync()
        assertTrue(phone.state.library.entries.isEmpty())
    }

    @Test
    fun aBookAddedAgainForgetsItsOldFields() {
        phone.library { copy(entries = listOf(ENTRY)) }
        syncBoth()
        phone.library { copy(entries = emptyList()) }
        phone.sync()
        val again = Saved(7, Shelf.Want, NOW, ENTRY.title, ENTRY.author, added = NOW)
        phone.library { copy(entries = listOf(again)) }
        phone.sync()
        val change = phone.sent.single().fields
        assertEquals(JsonNull, change["removed"])
        assertEquals(JsonNull, change["rating"])
        computer.sync()
        assertEquals(again.copy(updated = NOW), computer.entry.copy(updated = NOW))
        assertQuiet()
    }

    @Test
    fun listsIgnoreCaseAndTakeTheLatestSpelling() {
        val lists = { name: String -> listOf(ENTRY.copy(lists = listOf(name))) }
        phone.library { copy(entries = lists("Été")) }
        syncBoth()
        computer.library { copy(entries = lists("ÉTÉ")) }
        computer.sync()
        assertEquals(
            listOf(SyncItem("work:7", fields("list:été" to "ÉTÉ"))),
            computer.sent,
        )
        phone.sync()
        assertEquals(listOf("ÉTÉ"), phone.entry.lists)
        phone.library { copy(entries = listOf(ENTRY.copy(lists = emptyList()))) }
        syncBoth()
        assertTrue(computer.entry.lists.isEmpty())
    }

    @Test
    fun aFinishedBookWithoutDateStaysWithoutDate() {
        val undated = ENTRY.copy(finished = UNKNOWN_DATE, pastReads = emptyList())
        phone.library { copy(entries = listOf(undated)) }
        phone.sync()
        assertFalse("finished" in phone.sent.single().fields)
        computer.sync()
        assertEquals(UNKNOWN_DATE, computer.entry.finished)
        assertQuiet()

        val old = Device(FakeNetwork(), "c")
        old.library { copy(entries = listOf(ENTRY.copy(finished = 0))) }
        old.sync()
        assertEquals(JsonPrimitive(5_000L), old.sent.single().fields["finished"])
    }

    @Test
    fun pagesReadAddUpAndThoseBeforePairingCountOnce() {
        phone.reading { copy(activity = mapOf("2027-01-01" to 30, TODAY to 4)) }
        computer.reading { copy(activity = mapOf("2027-01-01" to 20, TODAY to 9)) }
        syncBoth()
        val before = mapOf("2027-01-01" to 30, TODAY to 9)
        assertEquals(before, phone.state.reading.activity)
        assertEquals(before, computer.state.reading.activity)

        phone.reading { copy(activity = activity + (TODAY to 12)) }
        computer.reading { copy(activity = activity + (TODAY to 14)) }
        syncBoth()
        computer.sync()
        assertEquals(17, phone.state.reading.activity[TODAY])
        assertEquals(17, computer.state.reading.activity[TODAY])
        assertQuiet()

        phone.reading { copy(activity = activity + ("2027-01-01" to 35)) }
        phone.sync()
        assertEquals(
            listOf(SyncItem("day:2027-01-01:before", fields("pages" to 35))),
            phone.sent,
        )
    }

    @Test
    fun daysThatAreNoDatesAreIgnored() {
        phone.receive(
            SyncItem("day:soon:c", fields("pages" to 3)),
            SyncItem("day:2027-1-5:c", fields("pages" to 3)),
            SyncItem("day:2027-01-05", fields("pages" to 3)),
        )
        assertTrue(phone.state.reading.activity.isEmpty())
    }

    @Test
    fun placesAndNotesArriveInTheOtherLayout() {
        pairWithNotes()
        val reading = computer.state.reading
        val progress = reading.progress.getValue(7)
        assertEquals(0 to 15, progress.section to progress.offset)
        assertEquals(25, progress.page)
        val mark = reading.bookmarks.getValue(7).single()
        assertEquals(15 to "The grey", mark.offset to mark.excerpt)
        assertEquals(
            phone.state.reading.highlights.getValue(7),
            reading.highlights.getValue(7),
        )
        assertQuiet()
    }

    @Test
    fun positionsAreSentWhenTheyMoveButNeverForABookOnlyOpened() {
        pairWithNotes()
        computer.reading {
            copy(progress = mapOf(7 to progress.getValue(7).copy(page = 40, pages = 90)))
        }
        assertQuiet()
        computer.reading { copy(progress = mapOf(7 to Progress("7.epub", offset = 37))) }
        computer.sync()
        assertEquals(setOf("position"), computer.sent.single().fields.keys)
        phone.sync()
        assertEquals(37, phone.state.reading.progress.getValue(7).offset)

        phone.reading { copy(progress = mapOf(7 to Progress("7.epub"))) }
        phone.sync()
        assertTrue(phone.sent.isEmpty())
    }

    @Test
    fun positionsAndNotesWaitForTheirFile() {
        phone.library { copy(entries = listOf(ENTRY)) }
        computer.contents.files.clear()
        pairWithNotes()
        assertTrue(computer.state.reading.highlights.isEmpty())
        assertEquals(0, computer.state.reading.progress.getValue(7).offset)
        assertQuiet()

        computer.contents.files += "7.epub"
        computer.sync()
        assertTrue(computer.sent.all { it.fields.keys == setOf("file") })
        val reading = computer.state.reading
        assertEquals(15, reading.progress.getValue(7).offset)
        assertEquals("grey water", reading.highlights.getValue(7).single().text)
        assertTrue(computer.state.memory.waiting.isEmpty())
    }

    @Test
    fun aPdfThatJustArrivedOpensWhereItWasRead() {
        phone.contents.files += "7.pdf"
        phone.library { copy(entries = listOf(ENTRY)) }
        val read = Progress("7.pdf", section = 11, page = 11, pages = 337)
        phone.reading { copy(progress = mapOf(7 to read)) }
        syncBoth()
        computer.contents.files += "7.pdf"
        computer.reading { copy(progress = mapOf(7 to Progress("7.pdf"))) }
        computer.sync()
        assertEquals(11, computer.state.reading.progress.getValue(7).page)
        assertEquals(337, computer.state.reading.progress.getValue(7).pages)
        assertQuiet()
    }

    @Test
    fun aFileIsAlwaysSentWithItsType() {
        fun open(device: Device, name: String) {
            device.contents.files += name
            device.reading { copy(progress = mapOf(7 to Progress(name))) }
        }

        fun sentFile() = phone.sent.single().fields
        phone.library { copy(entries = listOf(ENTRY)) }
        open(phone, "7.epub")
        phone.sync()
        assertEquals(JsonPrimitive("epub"), sentFile()["fileType"])
        open(phone, "7.pdf")
        phone.sync()
        assertEquals(setOf("file", "fileType"), sentFile().keys)
        assertEquals(JsonPrimitive("pdf"), sentFile()["fileType"])
        open(phone, "8.pdf")
        phone.sync()
        assertEquals(setOf("file", "fileType"), sentFile().keys)

        computer.sync()
        assertQuiet()
        open(computer, "7.epub")
        computer.sync()
        phone.sync()
        val known = phone.state.memory.items.getValue("work:7")
        assertEquals(JsonPrimitive("epub"), known["fileType"])
        assertQuiet()
    }

    @Test
    fun aBookWithoutShelfIsWantedAndOneWithoutTitleWaits() {
        val added = fields("title" to "Low Tide", "file" to "ab", "fileType" to "epub")
        phone.receive(SyncItem("work:8", added))
        assertEquals(Shelf.Want to "Low Tide", phone.entry.run { shelf to title })
        phone.receive(SyncItem("work:9", fields("rating" to 3)))
        assertEquals(8, phone.entry.work)
        phone.sync()
        assertTrue(phone.sent.isEmpty())

        phone.receive(SyncItem("work:8", fields("shelf" to "Read")))
        assertEquals(Shelf.Read, phone.entry.shelf)
        phone.receive(SyncItem("work:8", fields("shelf" to null)))
        assertEquals(Shelf.Want, phone.entry.shelf)
        phone.sync()
        assertTrue(phone.sent.isEmpty())
    }

    @Test
    fun marksFromBeforePairingHaveTheSameIdEverywhere() {
        pairWithNotes()
        val highlight = markId("work:7", 0, 19, 29, "grey water")
        assertEquals(
            highlight,
            phone.state.reading.highlights.getValue(7).single().id,
        )
        val bookmark = phone.state.reading.bookmarks.getValue(7).single()
        assertEquals(markId("work:7", 0, 15), bookmark.id)

        phone.reading {
            copy(bookmarks = mapOf(7 to bookmarks.getValue(7) + Bookmark(0, 37)))
        }
        phone.sync()
        assertEquals(listOf("bookmark:new0"), phone.sent.map { it.item })
    }

    @Test
    fun marksThatLostTheirIdInTheFolderAreRecognised() {
        pairWithNotes()
        phone.reading {
            copy(
                highlights = highlights.mapValues { (_, marks) ->
                    marks.map { it.copy(id = "", note = "Again") }
                },
                bookmarks = bookmarks.mapValues { (_, marks) ->
                    marks.map { it.copy(id = "") }
                },
            )
        }
        phone.sync()
        val item = "highlight:${markId("work:7", 0, 19, 29, "grey water")}"
        assertEquals(listOf(SyncItem(item, fields("note" to "Again"))), phone.sent)
    }

    @Test
    fun removedMarksDisappearAndComeBackWhenRestored() {
        pairWithNotes()
        val marks = phone.state.reading.highlights
        phone.reading { copy(highlights = emptyMap()) }
        phone.sync()
        assertEquals(fields("removed" to true), phone.sent.single().fields)
        computer.sync()
        assertTrue(computer.state.reading.highlights.isEmpty())
        phone.reading { copy(highlights = marks) }
        syncBoth()
        assertEquals(marks, computer.state.reading.highlights)
        assertQuiet()
    }

    @Test
    fun bookmarksWithOnlyAPageAreToldApartByIt() {
        fun idOf(mark: Bookmark): String {
            val device = Device(FakeNetwork(), "c")
            device.reading { copy(bookmarks = mapOf(-5 to listOf(mark))) }
            device.receive()
            return device.state.reading.bookmarks.getValue(-5).single().id
        }
        assertEquals("2ab0341817060c18b48be5f787457eb8", idOf(Bookmark(page = 3)))
        val seventh = "9b0564779d278bd006174ba0058f3b89"
        assertEquals(seventh, idOf(Bookmark(page = 7)))
        assertEquals(seventh, idOf(Bookmark(section = 7, page = 7)))
        val long = listOf(Bookmark(7, 40, 7), Bookmark(7, 90, 7)).map(::idOf)
        assertEquals(3, (long + seventh).toSet().size)
    }

    @Test
    fun bookmarksInComicsNameTheirPage() {
        val comics = listOf(phone, computer)
        comics.forEach {
            it.contents.files += "7.cbz"
            it.library { copy(entries = listOf(ENTRY)) }
            it.reading {
                copy(progress = mapOf(7 to Progress("7.cbz", page = 0, pages = 20)))
            }
        }
        phone.reading {
            copy(
                progress = mapOf(7 to Progress("7.cbz", 11, 2_500, 11, 20)),
                bookmarks = mapOf(7 to listOf(Bookmark(page = 3), Bookmark(page = 4))),
            )
        }
        syncBoth()
        val reading = computer.state.reading
        assertEquals(listOf(3, 4), reading.bookmarks.getValue(7).map { it.page }.sorted())
        assertEquals(11, reading.progress.getValue(7).page)
        assertEquals(2_500, phone.state.reading.progress.getValue(7).offset)
        assertQuiet()
    }

    @Test
    fun wordsSyncByLanguageAndWord() {
        val word =
            SavedWord("Fjord", "en", "The fjord froze.", "bay", 7, "Ice", 5, 9, 1, 3)
        phone.reading { copy(words = listOf(word)) }
        phone.sync()
        val sent = phone.sent.single()
        assertEquals("word:en:fjord" to 9L, sent.item to sent.time)
        computer.sync()
        assertEquals(word.copy(updated = NOW), computer.state.reading.words.single())
        computer.reading { copy(words = listOf(word.forgotten())) }
        syncBoth()
        computer.sync()
        phone.sync()
        assertTrue(phone.state.reading.words.single().removed)
        assertQuiet()
    }

    @Test
    fun coversAreAPictureOrAnAddress() {
        val image = coverName(7, 5)
        phone.contents.files += image
        phone.library {
            copy(entries = listOf(ENTRY), covers = mapOf(7 to ChosenCover(image, 40)))
        }
        phone.sync()
        val cover = phone.sent.single { "cover" in it.fields }
        assertEquals(40L, cover.time)
        assertEquals(JsonNull, cover.fields["coverUrl"])
        computer.sync()
        val received = computer.state.library.covers.getValue(7).image
        assertTrue(received, isCover(received))
        assertQuiet()

        val address = "https://covers.openlibrary.org/b/id/1-L.jpg"
        assertTrue(isCoverAddress(address))
        computer.library { copy(covers = mapOf(7 to ChosenCover(address, NOW))) }
        computer.sync()
        assertEquals(
            fields("cover" to null, "coverUrl" to address),
            computer.sent.single().fields,
        )
        phone.sync()
        assertEquals(address, phone.state.library.covers.getValue(7).image)
        assertQuiet()
    }

    @Test
    fun aBookLinkedToTheCatalogueMovesEverywhere() {
        val own = ENTRY.copy(work = -5)
        phone.library { copy(entries = listOf(own)) }
        syncBoth()
        assertEquals(-5, computer.entry.work)
        phone.library { redirect(NOW) { work -> 7.takeIf { work == -5 } } }
        phone.sync()
        val merged = phone.sent.single { it.item == "book:5" }
        assertEquals(fields("same" to "work:7"), merged.fields)
        computer.sync()
        assertEquals(7, computer.entry.work)
        assertEquals(mapOf(-5 to 7), computer.state.library.linked)
        phone.sync()
        assertQuiet()
        assertEquals(7, phone.entry.work)
    }

    @Test
    fun hiddenBooksSyncInBothDirections() {
        phone.library { copy(dismissed = setOf(9)) }
        syncBoth()
        assertEquals(setOf(9), computer.state.library.dismissed)
        assertTrue(computer.state.library.entries.isEmpty())
        computer.library { copy(dismissed = emptySet()) }
        syncBoth()
        computer.sync()
        phone.sync()
        assertTrue(phone.state.library.dismissed.isEmpty())
        assertQuiet()
    }

    @Test
    fun unknownItemsAndFieldsChangeNothing() {
        phone.library { copy(entries = listOf(ENTRY)) }
        syncBoth()
        phone.receive(
            SyncItem("copy:1", fields("place" to "Attic")),
            SyncItem("work:7", fields("mood" to "blue", "rating" to "many")),
            SyncItem("work:x", fields("title" to "Nothing")),
            SyncItem("word:en:sea", fields("word" to "tide")),
            SyncItem("work:8", fields("title" to "Later", "shelf" to "Loaned")),
        )
        assertEquals(ENTRY.copy(rating = 0), phone.entry.copy(updated = ENTRY.updated))
        assertQuiet()
        phone.receive(SyncItem("work:8", fields("shelf" to "Want")))
        assertEquals(setOf(7, 8), phone.state.library.entries.map { it.work }.toSet())
    }

    @Test
    fun memorySurvivesStorageAndOldBackupsStayReadable() {
        pairWithNotes()
        val stored = json.encodeToString(phone.state.memory)
        assertEquals(phone.state.memory, json.decodeFromString<SyncMemory>(stored))
        val old = """{"bookmarks":{"7":[{"offset":15}]},
            "highlights":{"7":[{"section":0,"start":1,"end":2,"text":"I"}]}}"""
        val backup = json.decodeFromString<Backup>(old)
        assertEquals("", backup.highlights.getValue(7).single().id)
        assertEquals("", backup.bookmarks.getValue(7).single().id)
    }

    @Test
    fun storedBooksAreHashedAndReadAgainOnlyWhenTheyChange() {
        val file = folder.newFile("7.txt").apply { writeText("abc") }
        val stored = StoredContents(folder.root)
        val hash = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        assertEquals(hash, stored.hashOf("7.txt"))
        val text = stored.textOf("7.txt")
        assertEquals("abc", text?.positionOf(0, 0)?.quote)
        assertSame(text, stored.textOf("7.txt"))
        file.writeText("Ida rowed")
        assertEquals("Idarowed", stored.textOf("7.txt")?.positionOf(0, 0)?.quote)
        assertNull(stored.versionOf("8.txt"))
        assertNull(stored.textOf("8.txt"))
    }

    @Test
    fun aPositionNobodyUnderstandsIsLeftAlone() {
        pairWithNotes()
        val strange = buildJsonObject { put("second", 90) }
        val before = phone.state.reading.progress
        phone.receive(SyncItem("work:7", mapOf("position" to JsonPrimitive("page 3"))))
        assertEquals(before, phone.state.reading.progress)
        phone.receive(SyncItem("work:7", mapOf("position" to strange)))
        assertNotEquals(null, phone.state.memory.items.getValue("work:7")["position"])
    }
}
