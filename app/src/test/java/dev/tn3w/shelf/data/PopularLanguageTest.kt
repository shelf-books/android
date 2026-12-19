package dev.tn3w.shelf.data

import org.junit.Assert.assertEquals
import org.junit.Test

private val ROMANCE = listOf("fantasy")

class PopularLanguageTest {
    @Test
    fun popularPrefersTitlesInTheCatalogueLanguage() {
        val books = listOf(
            Fixture(1, "Um casamento arranjado", "Ana Autora", ROMANCE, score = 9),
            Fixture(2, "The Arranged Marriage", "Bea Writer", ROMANCE, score = 1),
        )
        val shelfCatalogue = catalogue(books)
        val tag = shelfCatalogue.tagBySlug.getValue("fantasy").id

        val popular = Recommender(shelfCatalogue).popular(2, tag)

        assertEquals(listOf(2, 1), popular.map { it.work })
    }
}
