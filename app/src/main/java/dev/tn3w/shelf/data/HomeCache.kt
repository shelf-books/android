// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import kotlinx.serialization.Serializable
import java.io.File
import kotlin.random.Random

@Serializable
class HomeRows(val seed: Long, val rows: List<HomeRow> = emptyList())

class HomeCache(private val file: File) {
    fun read() = runCatching { json.decodeFromString<HomeRows>(file.readText()) }
        .getOrElse { HomeRows(Random.nextLong()) }

    fun write(home: HomeRows) = runCatching {
        replaceFile(file) { it.writeText(json.encodeToString(home)) }
    }
}
