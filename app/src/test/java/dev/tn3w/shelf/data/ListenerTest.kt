// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

private const val CHUNK_SAMPLES = 4_000

class ListenerTest {
    @Test
    fun findsTheSpokenTextInARealRecording() {
        val model = System.getenv("SHELF_LISTENER_MODEL")?.let(::File)
        val audio = System.getenv("SHELF_AUDIOBOOK")?.let(::File)
        val book = System.getenv("SHELF_BOOK")?.let(::File)
        assumeTrue(listOf(model, audio, book).all { it?.exists() == true })

        val bytes = ByteBuffer.wrap(audio!!.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        val pcm = bytes.asShortBuffer()
        val total = pcm.limit() / (LISTENING_RATE / 1000L)
        fun sounds(from: Long) = sequence {
            val resampler = Resampler(LISTENING_RATE, 1)
            for (at in samplesOf(from) until pcm.limit() step CHUNK_SAMPLES) {
                val until = minOf(at + CHUNK_SAMPLES, pcm.limit())
                val part = pcm.duplicate().apply { limit(until).position(at) }
                yield(Sound(millisOf(at), resampler.resample(part)))
            }
        }

        val passages = allPassages(textOf(openDocument(book!!))!!)
        val timeline = Listener.open(model!!, 8)!!.use { listener ->
            ReadAlong(
                Alignment(passages),
                listOf(Track("", "", total)),
                { _, from -> sounds(from) },
                listener::hear,
            ).follow(Timeline(0, emptyList(), total)) { 0 }.last()
        }

        timeline.lines.forEach { println("LINE\t${it.millis}\t${it.end}\t${it.text}") }
        println("SHARE ${timeline.lines.size} of ${passages.size}")
        assertTrue(timeline.isComplete)
        assertTrue(timeline.lines.isNotEmpty())
    }
}
