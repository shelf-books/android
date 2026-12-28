// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import java.io.File

class HomeCache(private val file: File) {
    fun read() = runCatching { json.decodeFromString<List<HomeRow>>(file.readText()) }
        .getOrDefault(emptyList())

    fun write(rows: List<HomeRow>) = runCatching {
        replaceFile(file) { it.writeText(json.encodeToString(rows)) }
    }
}
