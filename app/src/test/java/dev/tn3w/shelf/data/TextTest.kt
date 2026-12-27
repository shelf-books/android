// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

private fun millis(date: String) =
    LocalDate.parse(date).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()

class TextTest {
    @Test
    fun tokenizeFoldsAccentsCaseAndApostrophes() {
        assertEquals(listOf("dont", "panic", "ca", "va"), tokenize("Don't Panic! Ça va"))
        assertEquals(listOf("ete", "strasse"), tokenize("éte Straße"))
        assertEquals(listOf("muller", "o", "neill"), tokenize("Müller O-Neill"))
        assertEquals(listOf("zolw", "prilis"), tokenize("Żółw příliš"))
        assertEquals(
            listOf("hjalp", "oszi", "stiinte", "isik", "durdica"),
            tokenize("Hjælp Őszi Științe Işık Đurđica"),
        )
        assertEquals(listOf("채식주의자", "한강"), tokenize("채식주의자 - 한강"))
    }

    @Test
    fun sharpSMatchesItsSpellingWithTwoLetters() {
        val spellings = "Schloß SCHLOẞ Schloss"
        assertEquals(List(3) { "schloss" }, tokenize(spellings))
        val long = "a".repeat(23) + "ßb"
        assertEquals(listOf("a".repeat(23) + "ss", "b"), tokenize(long))
    }

    @Test
    fun tokenizeMatchesBuilderForJapaneseAndBaltic() {
        assertEquals(listOf("ノル", "ルウ", "ウェ", "ェイ", "イの", "の森"), tokenize("ノルウェイの森"))
        assertEquals(
            listOf("ハリ", "リー", "ポッ", "ッタ", "ター", "ーと", "と賢", "賢者", "者の", "の石"),
            tokenize("ハリー・ポッターと賢者の石"),
        )
        assertEquals(listOf("1q84", "村上", "上春", "春樹"), tokenize("1Q84 村上春樹"))
        assertEquals(listOf("harry", "猫"), tokenize("Ｈａｒｒｙ 猫"))
        assertEquals(listOf("dveselu", "putenis"), tokenize("Dvēseļu putenis"))
        assertEquals(listOf("zalgirio", "musis"), tokenize("Žalgirio mūšis"))
        assertEquals(listOf("채식주의자"), tokenize("채식주의자"))
        assertEquals(listOf("ежик", "в", "тумане"), tokenize("Ёжик в тумане"))
        assertEquals(
            listOf("వేయి", "పడగలు", "విశ్వనాథ"),
            tokenize("వేయి పడగలు - విశ్వనాథ"),
        )
        assertEquals(listOf("गोदान", "प्रेमचंद"), tokenize("गोदान - प्रेमचंद"))
    }

    @Test
    fun tokenizeMatchesBuilderForGreekArabicHebrewAndUkrainian() {
        assertEquals(
            listOf("ο", "τελευταιοσ", "πειρασμοσ"),
            tokenize("Ο Τελευταίος Πειρασμός"),
        )
        assertEquals(listOf("οδυσσεια", "ωδη"), tokenize("Ὀδύσσεια· ᾠδή"))
        assertEquals(listOf("اولاد", "حارتنا"), tokenize("أَوْلَاد حَارَتِنَا"))
        assertEquals(listOf("مدينه", "مصطفي", "الي"), tokenize("مدينة مصطفى، إلى"))
        assertEquals(listOf("كتاب"), tokenize("كتـــاب"))
        assertEquals(listOf("בראשית", "סיפור"), tokenize("בְּרֵאשִׁית: סיפור"))
        assertEquals(listOf("її", "тіні", "ґанок"), tokenize("Її Тіні, ґанок"))
        assertEquals(listOf("на", "дрини", "ћуприја"), tokenize("На Дрини ћуприја"))
    }

    @Test
    fun tokenizeSplitsLongTokens() {
        assertEquals(listOf("a".repeat(24), "a".repeat(6)), tokenize("a".repeat(30)))
    }

    @Test
    fun articlesCoverAllCatalogueLanguages() {
        val expected = listOf("the", "a", "an", "der", "die", "das", "le", "la", "les")
        assertTrue(ARTICLES.containsAll(expected + listOf("el", "los", "las")))
    }

    @Test
    fun mainTitleStopsAtBreak() {
        assertEquals("Dune", mainTitle("Dune: Messiah"))
        assertEquals("Circe ", mainTitle("Circe (novel)"))
        assertEquals("Emma", mainTitle("Emma"))
    }

    @Test
    fun readsGoodreadsExport() {
        val bom = Char(0xFEFF)
        val header = "Title,Author,My Rating,Exclusive Shelf,Date Read,Date Added"
        val csv = "$bom$header\r\n" +
            "\"Dune, Book \"\"One\"\"\",Frank Herbert,4,read,2020/01/02,2019/05/06\r\n" +
            "Circe,Madeline Miller,0,to-read,2020/02/02,2021/03/04\r\n" +
            ",Nobody,3,read,,\r\n"
        assertEquals(
            listOf(
                CsvBook(
                    "Dune, Book \"One\"",
                    "Frank Herbert",
                    Shelf.Read,
                    4,
                    millis("2020-01-02"),
                    finished = millis("2020-01-02"),
                ),
                CsvBook("Circe", "Madeline Miller", Shelf.Want, 0, millis("2021-03-04")),
            ),
            csvBooks(csv),
        )
    }

    @Test
    fun readsStoryGraphExport() {
        val before = System.currentTimeMillis()
        val csv = "Title,Authors,Read Status,Star Rating,Last Date Read\n" +
            "Project Hail Mary,\"Andy Weir, Someone\",currently-reading,4.5,\n" +
            "Paused Book,Someone,paused,,\n" +
            "Done,Someone,read,,2022/12/31"
        val books = csvBooks(csv)
        assertEquals(listOf("Andy Weir", "Someone", "Someone"), books.map { it.author })
        val shelves = books.map { it.shelf }
        assertEquals(listOf(Shelf.Reading, Shelf.Reading, Shelf.Read), shelves)
        assertEquals(listOf(5, 0, 0), books.map { it.rating })
        assertTrue(books[0].date >= before)
        assertEquals(millis("2022-12-31"), books[2].date)
    }

    @Test
    fun finishedBooksWithoutADateStayUndated() {
        val csv = "Title,Exclusive Shelf,Date Read,Date Added\n" +
            "Harbour of Glass,read,,2021/03/04\nThe Quiet Fen,to-read,,2021/03/04"
        val books = csvBooks(csv)
        assertEquals(listOf(UNKNOWN_DATE, 0L), books.map { it.finished })
        assertEquals(millis("2021-03-04"), books[0].date)
    }

    @Test
    fun keepsDidNotFinish() {
        val storyGraph = "Title,Read Status,Date Added\nDropped,did-not-finish,2022/12/31"
        val book = csvBooks(storyGraph).single()
        assertEquals(Shelf.Abandoned, book.shelf)
        assertEquals(millis("2022-12-31"), book.date)
        val goodreads = "Title,Exclusive Shelf,Bookshelves\nDune,dnf,\"dnf, sci-fi\""
        val dune = csvBooks(goodreads).single()
        assertEquals(Shelf.Abandoned to listOf("sci-fi"), dune.shelf to dune.lists)
        val saved = Saved(1, Shelf.Abandoned, millis("2023-04-05"), "T", "A")
        assertEquals(Shelf.Abandoned, csvBooks(csvOf(listOf(saved))).single().shelf)
    }

    @Test
    fun ignoresFilesWithoutRows() {
        assertEquals(emptyList<CsvBook>(), csvBooks(""))
        assertEquals(emptyList<CsvBook>(), csvBooks("Title,Author\n"))
    }

    @Test
    fun exportReadsBack() {
        val updated = millis("2023-04-05")
        val entries = listOf(
            Saved(
                1, Shelf.Read, updated, "Say \"hi\", world", "Ann Author",
                rating = 5, isbn = "9780441013593",
            ),
            Saved(2, Shelf.Want, updated, "Later", "Bob"),
        )
        val csv = csvOf(entries)
        assertTrue(csv.startsWith("\"Title\",\"Author\",\"ISBN\",\"My Rating\""))
        assertEquals(
            listOf(
                CsvBook(
                    "Say \"hi\", world", "Ann Author", Shelf.Read, 5, updated,
                    "9780441013593", finished = updated,
                ),
                CsvBook("Later", "Bob", Shelf.Want, 0, updated),
            ),
            csvBooks(csv),
        )
    }

    @Test
    fun multilineReviewsKeepRowsAligned() {
        val csv = """
            Title,Author,ISBN,My Rating,Exclusive Shelf,My Review
            Dune,Frank Herbert,="0441013597",5,read,"Great,
            ""spice"" saga"
            Emma,Jane Austen,="",3,to-read,
        """.trimIndent()
        assertEquals(
            listOf(
                listOf("Dune", "Frank Herbert", Shelf.Read, 5),
                listOf("Emma", "Jane Austen", Shelf.Want, 3),
            ),
            csvBooks(csv).map { listOf(it.title, it.author, it.shelf, it.rating) },
        )
    }

    @Test
    fun isbnsNormalizeToThirteenDigits() {
        val inputs = listOf(
            "0439023483", "=978-0-439-02348-1", "043902348x", "9791032305690",
            "9780439023482", "9800000000001", "=",
        )
        assertEquals(
            listOf("9780439023481", "9780439023481", "9780439023481", "9791032305690") +
                listOf(null, null, null),
            inputs.map(::normalizedIsbn),
        )
    }

    @Test
    fun goodreadsIsbnColumnsFallBackInOrder() {
        val csv = """
            Title,Author,ISBN,ISBN13,Exclusive Shelf
            Dune,Frank Herbert,="0441013597",="9780441013593",read
            Emma,Jane Austen,="0141439580",="",to-read
            Solo,Nobody,="",="",to-read
        """.trimIndent()
        assertEquals(
            listOf("9780441013593", "9780141439587", ""),
            csvBooks(csv).map { it.isbn },
        )
    }

    @Test
    fun missingColumnsFallBackToDefaults() {
        val book = csvBooks("Title\nSolo").single()
        assertEquals(
            listOf("Solo", "", Shelf.Want, 0),
            listOf(book.title, book.author, book.shelf, book.rating),
        )
    }

    @Test
    fun exportKeepsAddedDateAndGuardsFormulas() {
        val entries = listOf(
            Saved(
                1, Shelf.Read, millis("2023-04-05"), "=SUM(A1)", "+Ann",
                added = millis("2021-01-02"),
            ),
        )
        val row = csvOf(entries).lines()[1]
        assertTrue(row.startsWith("\"'=SUM(A1)\",\"'+Ann\""))
        assertTrue(row.contains("\"2021/01/02\""))
    }

    @Test
    fun exportGuardsTabAndCarriageReturnStarts() {
        val entries = listOf(Saved(1, Shelf.Read, 0, "\t=1", "\r=2"))
        val row = csvOf(entries).split("\n")[1]
        assertTrue(row.startsWith("\"'\t=1\",\"'\r=2\""))
    }

    @Test
    fun readsLoneCarriageReturnRows() {
        val csv = "Title,Author\rDune,Frank Herbert\rEmma,Jane Austen"
        assertEquals(listOf("Dune", "Emma"), csvBooks(csv).map { it.title })
    }

    @Test
    fun importClampsRating() {
        val csv = "Title,My Rating\nHigh,9\nLow,-3"
        assertEquals(listOf(5, 0), csvBooks(csv).map { it.rating })
    }

    @Test
    fun importsReviewsNotesAndCustomShelves() {
        val goodreads = "Title,Exclusive Shelf,Bookshelves,My Review,Private Notes\n" +
            "Dune,read,\"favourites, read, lent-to-anna\",Great<br/>saga,Signed copy"
        val book = csvBooks(goodreads).single()
        assertEquals(listOf("favourites", "lent-to-anna"), book.lists)
        assertEquals("Great\nsaga" to "Signed copy", book.review to book.notes)
        val storyGraph = "Title,Read Status,Tags,Review\nEmma,to-read,cozy,Fun"
        val story = csvBooks(storyGraph).single()
        assertEquals(listOf("cozy") to "Fun", story.lists to story.review)
    }

    @Test
    fun pageCountsImportAndExport() {
        val goodreads = "Title,Number of Pages\nThe Quiet Fen,320\nNight Ferry,\nLow,-3"
        assertEquals(listOf(320, 0, 0), csvBooks(goodreads).map { it.pages })
        val entries = listOf(
            Saved(1, Shelf.Reading, 0, "The Quiet Fen", pages = 320),
            Saved(2, Shelf.Reading, 0, "Night Ferry"),
        )
        assertEquals(listOf(320, 0), csvBooks(csvOf(entries)).map { it.pages })
    }

    @Test
    fun exportKeepsReviewNotesAndLists() {
        val entry = Saved(
            1, Shelf.Read, millis("2023-04-05"), "T", "A",
            review = "Line one\nline two",
            notes = "Lent",
            lists = listOf("Best", "Lent to Anna"),
        )
        val book = csvBooks(csvOf(listOf(entry))).single()
        assertEquals(
            Triple(entry.review, entry.notes, entry.lists),
            Triple(book.review, book.notes, book.lists),
        )
    }
}
