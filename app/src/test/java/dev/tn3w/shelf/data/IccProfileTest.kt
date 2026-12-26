// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream

class IccProfileTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val signature =
        "\u0000\u0000\u0000\u000CjP  \r\n\u0087\n".toByteArray(Charsets.ISO_8859_1)

    private fun jpeg2000WithIccProfile() = ByteArrayOutputStream().also { bytes ->
        DataOutputStream(bytes).apply {
            write(signature)
            writeInt(8 + 22 + 27)
            writeBytes("jp2h")
            writeInt(22)
            writeBytes("ihdr")
            writeInt(1)
            writeInt(1)
            writeShort(3)
            write(ByteArray(4))
            writeInt(27)
            writeBytes("colr")
            write(byteArrayOf(2, 0, 0))
            write(ByteArray(16))
        }
    }.toByteArray()

    @Test
    fun iccProfileIsReplacedInPlace() {
        val file = folder.newFile()
        val original = jpeg2000WithIccProfile()
        file.writeBytes(original)

        replaceJpegIccProfiles(file)

        val stored = file.readBytes()
        assertEquals(original.size, stored.size)
        assertFalse(original.contentEquals(stored))
    }

    @Test
    fun fileWithoutJpeg2000IsLeftUntouched() {
        val file = folder.newFile()
        val original = "%PDF-1.7 no images".toByteArray()
        file.writeBytes(original)

        replaceJpegIccProfiles(file)

        assertArrayEquals(original, file.readBytes())
    }
}
