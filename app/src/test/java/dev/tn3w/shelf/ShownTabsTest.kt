// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf

import dev.tn3w.shelf.data.Settings
import org.junit.Assert.assertEquals
import org.junit.Test

class ShownTabsTest {
    @Test
    fun onlyExploreIsHiddenWithoutSuggestions() {
        val all = shownTabs(Settings())
        val own = shownTabs(Settings(suggestions = false))

        assertEquals(listOf(ExploreRoute), (all - own.toSet()).map { it.value.route })
        assertEquals(all.filter { it.value.route != ExploreRoute }, own)
    }
}
