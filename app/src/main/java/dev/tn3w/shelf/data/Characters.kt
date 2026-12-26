// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

private const val MIN_NAME = 3
private const val MIN_UNCASED_NAME = 2
private const val MIN_MENTIONS = 2
private const val LATEST = 3

class Person(val name: String, val first: Passage, val latest: List<Passage>)

fun List<Passage>.readUntil(section: Int, offset: Int) = takeWhile {
    it.section < section || (it.section == section && it.offset < offset)
}.map {
    if (it.section < section) return@map it
    Passage(it.text.take(offset - it.offset), section, it.offset, it.paragraph)
}

fun peopleIn(read: List<Passage>, known: List<String>): List<Person> {
    val paragraphs = paragraphsOf(read)
    val ordinary = paragraphs.flatMap { it.split(NOT_LETTERS) }
        .filter { it.firstOrNull()?.isLowerCase() == true }
        .toSet()
    fun isName(form: String): Boolean {
        val shortest = if (isCased(form)) MIN_NAME else MIN_UNCASED_NAME
        return form.length >= shortest && form.lowercase() !in ordinary
    }

    val parts = known.flatMap(::coreOf).groupingBy { it }.eachCount()
    val listed = known.map { name ->
        listOf(name) + coreOf(name).filter { parts[it] == 1 && it != name && isName(it) }
    }
    val covered = listed.flatten().toSet()
    val tagged = tagNames(paragraphs, quoteStyleOf(paragraphs)).keys
        .filter { coreOf(it).isNotEmpty() && coreOf(it).all(::isName) }
    val found = mergedNames(tagged).filter { forms -> forms.none(covered::contains) }
    return (listed.map { it to 1 } + found.map { it to MIN_MENTIONS })
        .mapNotNull { (forms, needed) -> personOf(forms, read, needed) }
        .sortedByDescending { (_, mentions) -> mentions }
        .map { (person) -> person }
        .distinctBy { it.name }
}

private val NOT_LETTERS = Regex("[^\\p{L}]+")

private fun personOf(
    forms: List<String>,
    read: List<Passage>,
    needed: Int,
): Pair<Person, Int>? {
    val seen = read.filter { passage -> forms.any { mentioned(passage.text, it) } }
    if (seen.size < needed || seen.isEmpty()) return null
    val name = forms.sortedByDescending { it.length }
        .first { form -> seen.any { mentioned(it.text, form) } }
    val latest = seen.drop(1).takeLast(LATEST).asReversed()
    return Person(name, seen.first(), latest) to seen.size
}
