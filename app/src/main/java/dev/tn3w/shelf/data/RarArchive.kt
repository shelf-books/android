// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import java.io.File
import java.io.OutputStream

private const val BUFFER_BYTES = 1 shl 16

internal class RarArchive(file: File) : AutoCloseable {
    private val handle: Long

    init {
        check(SpeakerModel.available) { "native library missing" }
        handle = open(file.path)
        check(handle != 0L) { "not a RAR archive" }
    }

    fun next(): String? = next(handle)?.decodeToString()

    fun copyTo(output: OutputStream) {
        val buffer = ByteArray(BUFFER_BYTES)
        while (true) {
            val count = read(handle, buffer)
            if (count <= 0) return
            output.write(buffer, 0, count)
        }
    }

    override fun close() = release(handle)

    private companion object {
        @JvmStatic private external fun open(path: String): Long

        @JvmStatic private external fun release(handle: Long)

        @JvmStatic private external fun next(handle: Long): ByteArray?

        @JvmStatic private external fun read(handle: Long, buffer: ByteArray): Int
    }
}
