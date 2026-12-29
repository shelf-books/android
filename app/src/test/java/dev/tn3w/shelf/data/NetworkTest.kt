// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class NetworkTest {
    @Test
    fun suspendCatchingKeepsExceptions() {
        val result = runSuspendCatching { throw IOException("offline") }
        assertTrue(result.exceptionOrNull() is IOException)
    }

    @Test(expected = CancellationException::class)
    fun suspendCatchingRethrowsCancellation() {
        runSuspendCatching { throw CancellationException("left") }
    }

    @Test(expected = StackOverflowError::class)
    fun suspendCatchingRethrowsErrors() {
        runSuspendCatching { throw StackOverflowError() }
    }

    @Test
    fun downloadsHaveNoCallTimeout() {
        val request = Request("https://example.invalid/a")
        assertEquals(120L, http.prepared(request).timeoutSeconds)
        assertNull(downloadClient.prepared(request).timeoutSeconds)
    }

    @Test
    fun releaseDownloadsComeFromTheMirror() {
        val github = "https://github.com/$REPOSITORY/releases/download/v9.9.9/shelf.apk"
        assertEquals("${DOWNLOAD_MIRROR}v9.9.9/shelf.apk", mirrored(github))

        val former = "https://github.com/tn3w/Shelf/releases/download/v9.9.9/shelf.apk"
        assertEquals("${DOWNLOAD_MIRROR}v9.9.9/shelf.apk", mirrored(former))

        val catalogue = "https://github.com/$CATALOGUE_REPOSITORY/releases/download/c/m"
        assertEquals("${DOWNLOAD_MIRROR}c/m", mirrored(catalogue))

        val other = "https://github.com/someone/fork/releases/download/v1/shelf.apk"
        assertEquals(other, mirrored(other))
        assertEquals("https://api.github.com/x", mirrored("https://api.github.com/x"))
    }

    @Test(expected = OfflineException::class)
    fun offlineModeStopsRequestsBeforeConnecting() {
        networkAllowed = false
        runBlocking { downloadClient.fetch("https://example.invalid/voices.json") }
    }
}
