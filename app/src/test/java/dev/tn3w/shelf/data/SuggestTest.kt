// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

@Serializable
private class SharedBook(
    val id: Int,
    val title: String,
    val authors: List<Int>,
    val year: Int,
    val editions: Int,
    val tags: List<String>,
    @SerialName("is_unfit") val isUnfit: Boolean = false,
)

@Serializable
private class SharedReading(
    val id: Int,
    val state: String,
    val rating: Int,
    val time: Long,
    val dismissed: Boolean = false,
) {
    fun toOwn() = OwnBook(
        id, Shelf.entries.find { it.name == state }, rating, dismissed, time,
    )
}

@Serializable
private data class SharedReason(
    val kind: String,
    val series: String = "",
    val after: Int = 0,
    val to: Int = 0,
    val both: List<Int> = emptyList(),
    val tags: List<String> = emptyList(),
)

@Serializable
private data class SharedSuggestion(val id: Int, val reason: SharedReason)

@Serializable
private class SharedCase(
    val name: String,
    val limit: Int,
    val readings: List<SharedReading>,
    val expected: List<SharedSuggestion>,
)

/** The same file as in the site, which Shelf for desktop shares its code with. */
@Serializable
private class SharedFile(
    val tags: List<List<String>>,
    val series: Map<String, List<Int>>,
    val books: List<SharedBook>,
    val cases: List<SharedCase>,
)

private class SharedSource(private val shared: SharedFile) : Source {
    override val tags = shared.tags.mapIndexed { id, (slug, category) ->
        Tag(id, slug, slug, category)
    }
    override val count = shared.books.size

    override fun tagged(tag: Int) = shared.books.indices
        .filter { tags[tag].slug in shared.books[it].tags }
        .toIntArray()

    override fun at(place: Int) = shared.books[place].run {
        val own = this@SharedSource.tags.filter { it.slug in tags }.map { it.id }
        Title(id, title, authors, year, editions, own, isUnfit)
    }

    override fun find(work: Int) =
        shared.books.indexOfFirst { it.id == work }.takeIf { it >= 0 }?.let(::at)

    override fun series(work: Int) = shared.series.entries
        .find { work in it.value }
        ?.let { (name, volumes) -> Series(name, volumes) }
}

private fun Suggestion.toShared() = SharedSuggestion(
    work,
    when (val reason = reason) {
        is Because.Next -> SharedReason("next", reason.series, reason.after)

        is Because.Alike ->
            SharedReason("alike", to = reason.to, tags = reason.tags.map { it.slug })

        is Because.Joins ->
            SharedReason("joins", both = reason.both, tags = reason.tags.map { it.slug })
    },
)

class SuggestTest {
    @Test
    fun readersGetTheBooksOfTheSharedFile() {
        val file = File("src/test/samples/recommend.json")
        val shared = Json.decodeFromString<SharedFile>(file.readText())
        val suggester = Suggester(SharedSource(shared))
        for (case in shared.cases) {
            val books = case.readings.map { it.toOwn() }
            val found = suggester.suggest(books, case.limit)
            val reversed = suggester.suggest(books.reversed(), case.limit)
            assertEquals(case.name, case.expected, found.map { it.toShared() })
            assertEquals(case.name, found, reversed)
        }
    }
}
