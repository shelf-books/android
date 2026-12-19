package dev.tn3w.shelf.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class DistinctTonesTest {
    private fun tone(hue: Float) = hsl(hue, 0.6f, 0.4f).let { CoverTone(it, it) }

    @Test
    fun neighbouringTilesAvoidTheSameHue() {
        val blue = tone(220f)
        val otherBlue = tone(215f)
        val orange = tone(30f)
        val green = tone(120f)

        val tiles = listOf(listOf(blue), listOf(otherBlue, orange), listOf(blue, green))

        val chosen = distinctTones(tiles + listOf(emptyList()))

        assertEquals(listOf(blue, orange, green, null), chosen)
    }
}
