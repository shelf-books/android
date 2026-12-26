// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.ui

import dev.tn3w.shelf.data.Settings
import org.junit.Assert.assertEquals
import org.junit.Test

class CoverModeTest {
    @Test
    fun everyModeRoundTrips() {
        CoverMode.entries.forEach { mode ->
            val settings = Settings().withCovers(mode)
            assertEquals(mode, coverMode(settings, fastSupported = true))
        }
    }

    @Test
    fun fastFallsBackToOriginalWithoutAvif() {
        val settings = Settings().withCovers(CoverMode.Fast)
        assertEquals(CoverMode.Original, coverMode(settings, fastSupported = false))
    }

    @Test
    fun offIgnoresProxy() {
        val settings = Settings(onlineCovers = false, coverProxy = true)
        assertEquals(CoverMode.Off, coverMode(settings, fastSupported = true))
    }

    @Test
    fun toggledAddsAndRemoves() {
        assertEquals(listOf("a", "b"), listOf("a").toggled("b"))
        assertEquals(listOf("a"), listOf("a", "b").toggled("b"))
    }
}
