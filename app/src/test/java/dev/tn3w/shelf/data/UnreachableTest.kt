// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.UnknownHostException

class UnreachableTest {
    @Test
    fun blockedStatusesSayBlocked() {
        val url = "https://example.org/search"
        assertEquals(Unreachable.Blocked, unreachable(HttpException(403, url)))
        assertEquals(Unreachable.Blocked, unreachable(HttpException(451, url)))
        assertEquals(Unreachable.Down, unreachable(HttpException(503, url)))
    }

    @Test
    fun missingNetworkSaysOffline() {
        val error = UnknownHostException("example.org")
        assertEquals(Unreachable.Offline, unreachable(error))
        assertEquals(Unreachable.Offline, unreachable(ConnectException("refused")))
    }

    @Test
    fun otherErrorsSayDown() {
        assertEquals(Unreachable.Down, unreachable(IOException("reset")))
        assertEquals(Unreachable.Down, unreachable(null))
    }
}
