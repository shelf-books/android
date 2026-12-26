// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import kotlin.math.abs

private const val MIN_CONTRAST = 24
private const val BREATHING_SPACE = 0.02f
private const val OUTLIERS = 5

internal data class Area(
    val left: Float = 0f,
    val top: Float = 0f,
    val right: Float = 1f,
    val bottom: Float = 1f,
) {
    fun union(other: Area) = Area(
        minOf(left, other.left),
        minOf(top, other.top),
        maxOf(right, other.right),
        maxOf(bottom, other.bottom),
    )

    fun padded() = Area(
        maxOf(0f, left - BREATHING_SPACE),
        maxOf(0f, top - BREATHING_SPACE),
        minOf(1f, right + BREATHING_SPACE),
        minOf(1f, bottom + BREATHING_SPACE),
    )
}

private fun contrast(first: Int, second: Int): Int {
    fun difference(shift: Int) =
        abs((first shr shift and 0xFF) - (second shr shift and 0xFF))
    return maxOf(difference(0), difference(8), difference(16))
}

internal fun printedArea(pixels: IntArray, width: Int): Area? {
    val counts = pixels.asIterable().groupingBy { it }.eachCount()
    val paper = counts.maxByOrNull { it.value }?.key ?: return null
    val inks = counts.keys.filter { contrast(it, paper) >= MIN_CONTRAST }.toSet()
    val printed = pixels.indices.filter { pixels[it] in inks }
    if (printed.isEmpty()) return null

    val height = (pixels.size / width).toFloat()
    return Area(
        printed.minOf { it % width } / width.toFloat(),
        printed.first() / width / height,
        (printed.maxOf { it % width } + 1) / width.toFloat(),
        (printed.last() / width + 1) / height,
    )
}

internal fun commonArea(areas: List<Area>): Area {
    if (areas.isEmpty()) return Area()
    val ignored = areas.size / OUTLIERS
    return Area(
        areas.map { it.left }.sorted()[ignored],
        areas.map { it.top }.sorted()[ignored],
        areas.map { it.right }.sortedDescending()[ignored],
        areas.map { it.bottom }.sortedDescending()[ignored],
    )
}
