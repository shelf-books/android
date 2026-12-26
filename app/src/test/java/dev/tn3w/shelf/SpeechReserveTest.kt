// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

private const val FRAME = 10

class SpeechReserveTest {
    private val reserve = SpeechReserve(full = 3 * FRAME, refill = FRAME)

    @Volatile private var wanted = true

    private fun put() = reserve.put(Sound(1, FloatArray(FRAME))) { wanted }

    private fun putLater() = CompletableFuture.supplyAsync(::put)

    private fun CompletableFuture<Boolean>.isWaiting() = try {
        get(100, TimeUnit.MILLISECONDS)
        false
    } catch (_: TimeoutException) {
        true
    }

    @Test
    fun keepsGeneratingUntilFullAndResumesOnlyWhenRunningLow() {
        repeat(3) { assertTrue(put()) }
        val next = putLater()
        reserve.take(0)
        assertTrue(next.isWaiting())
        reserve.take(0)
        assertTrue(next.get(1, TimeUnit.SECONDS))
        assertEquals(2 * FRAME, reserve.frames)
    }

    @Test
    fun skippingDropsTheReserveAndReleasesTheGenerator() {
        repeat(3) { put() }
        val next = putLater()
        assertTrue(next.isWaiting())
        wanted = false
        reserve.clear()
        assertFalse(next.get(1, TimeUnit.SECONDS))
        assertEquals(0, reserve.frames)
        assertNull(reserve.take(0))
    }

    @Test
    fun keepsMarkersInOrderWithTheSpeech() {
        reserve.put(Marker(1, 7, start = true)) { true }
        put()
        reserve.put(Marker(1, 7, start = false)) { true }
        val pieces = List(3) { reserve.take(0) }
        assertTrue((pieces[0] as Marker).start)
        assertTrue(pieces[1] is Sound)
        assertFalse((pieces[2] as Marker).start)
    }
}
