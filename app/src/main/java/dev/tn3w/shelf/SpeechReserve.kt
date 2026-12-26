// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf

import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal sealed interface Piece {
    val tag: Int
}

internal class Sound(override val tag: Int, val samples: FloatArray) : Piece

internal class Marker(override val tag: Int, val index: Int, val start: Boolean) : Piece

private val Piece.frames get() = (this as? Sound)?.samples?.size ?: 0

internal class SpeechReserve(private val full: Int, private val refill: Int) {
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val pieces = ArrayDeque<Piece>()
    private var filling = true

    @Volatile var frames = 0
        private set

    fun put(piece: Piece, isWanted: () -> Boolean): Boolean = lock.withLock {
        while (!filling && isWanted()) changed.await()
        if (!isWanted()) return false
        pieces += piece
        resize(frames + piece.frames)
        true
    }

    fun take(waitMillis: Long): Piece? = lock.withLock {
        if (pieces.isEmpty()) changed.await(waitMillis, TimeUnit.MILLISECONDS)
        pieces.removeFirstOrNull()?.also { resize(frames - it.frames) }
    }

    fun clear() = lock.withLock {
        pieces.clear()
        resize(0)
    }

    private fun resize(size: Int) {
        frames = size
        if (frames >= full) filling = false
        if (frames <= refill) filling = true
        changed.signalAll()
    }
}
