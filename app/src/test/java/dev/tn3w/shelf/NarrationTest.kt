// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NarrationTest {
    private val system = Narration(work = 1, count = 3)

    @Test
    fun installedNaturalVoiceReplacesSystemVoice() {
        assertTrue(system.lacksVoice(naturalInstalled = true))
        assertFalse(system.lacksVoice(naturalInstalled = false))
    }

    @Test
    fun missingVoiceWithoutNaturalVoiceIsKept() {
        assertFalse(system.copy(missingVoice = true).lacksVoice(naturalInstalled = false))
    }

    @Test
    fun naturalOrLoadingNarrationIsKept() {
        assertFalse(system.copy(natural = true).lacksVoice(naturalInstalled = true))
        val loading = Narration(work = 1, loading = true)
        assertFalse(loading.lacksVoice(naturalInstalled = true))
    }

    @Test
    fun keepsTheProcessorAwakeOnlyWhilePlaying() {
        assertTrue(system.copy(playing = true).needsProcessor)
        assertFalse(system.needsProcessor)
        assertFalse(system.copy(playing = true, failed = true).needsProcessor)
    }
}
