// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

private const val WHITE = -0x1
private const val BLACK = -0x1000000
private const val CREAM = -0x0a1420

class AreaTest {
    private fun sheet(paper: Int, vararg printed: Pair<Int, Int>) =
        IntArray(10 * 20) { if (it % 10 to it / 10 in printed) BLACK else paper }

    @Test
    fun findsThePrintedPartOfAPage() {
        val expected = Area(0.2f, 0.1f, 0.8f, 0.9f)
        for (paper in listOf(WHITE, CREAM)) {
            assertEquals(expected, printedArea(sheet(paper, 7 to 2, 2 to 17), width = 10))
        }
    }

    @Test
    fun ignoresPaperGrainAndBlankPages() {
        val grain = IntArray(200) { if (it % 7 == 0) WHITE - 0x050505 else WHITE }

        assertNull(printedArea(sheet(WHITE), width = 10))
        assertNull(printedArea(grain, width = 10))
    }

    @Test
    fun cropsAllPagesAlikeDespiteAFullPagePicture() {
        val left = Area(0.1f, 0.1f, 0.8f, 0.9f)
        val right = Area(0.2f, 0.1f, 0.9f, 0.9f)
        val pages = List(5) { listOf(left, right) }.flatten() + Area()

        assertEquals(Area(0.1f, 0.1f, 0.9f, 0.9f), commonArea(pages))
    }

    @Test
    fun widensTheCropRatherThanCuttingAPage() {
        val common = Area(0.1f, 0.1f, 0.9f, 0.9f)
        val table = Area(0.3f, 0.2f, 0.95f, 0.5f)

        assertEquals(Area(0.1f, 0.1f, 0.95f, 0.9f), table.union(common))
        assertEquals(common, Area(0.2f, 0.2f, 0.8f, 0.8f).union(common))
    }

    @Test
    fun keepsWholePagesWithoutAnythingPrinted() {
        assertEquals(Area(), commonArea(emptyList()))
    }
}
