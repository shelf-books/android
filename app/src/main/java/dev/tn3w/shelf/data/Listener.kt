// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import android.os.Process
import java.io.File
import java.math.BigInteger
import java.nio.ShortBuffer
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

const val LISTENING_RATE = 16_000
const val WINDOW_SAMPLES = 30 * LISTENING_RATE
private const val SHORTEST_CUT = 18 * LISTENING_RATE
private const val CUT_STEP = LISTENING_RATE / 10
private const val CROSSINGS = 8
private const val MAX_TOKENS = 448
private const val MAX_CHARACTER_BYTES = 4
private const val SPOKEN_LANGUAGE = -1

class Heard(val text: String, val millis: List<Long>) {
    fun words(from: Long) = wordsOf(text).map { TimedWord(it.text, from + millis[it.at]) }
}

class Listener private constructor(
    private var handle: Long,
    private val tokenizer: Tokenizer,
) : AutoCloseable {
    private val prompt = intArrayOf(
        checkNotNull(tokenizer.id("<|startoftranscript|>")),
        SPOKEN_LANGUAGE,
        checkNotNull(tokenizer.id("<|transcribe|>")),
        checkNotNull(tokenizer.id("<|notimestamps|>")),
    )
    private val tokens = IntArray(MAX_TOKENS)
    private val millis = IntArray(MAX_TOKENS)

    fun hear(samples: FloatArray, count: Int): Heard {
        val found = withPriority(Process.THREAD_PRIORITY_BACKGROUND) {
            transcribe(handle, samples, count, prompt, tokens, millis)
        }
        return heardOf(tokens.take(found).map(tokenizer::bytes), millis.take(found))
    }

    override fun close() {
        if (handle != 0L) release(handle)
        handle = 0
    }

    companion object {
        fun open(file: File, threads: Int): Listener? {
            if (!SpeakerModel.available) return null
            val tokenizer = Tokenizer.from(ggufMetadata(file))
            val handle = withPriority(Process.THREAD_PRIORITY_BACKGROUND) {
                load(file.path, threads)
            }
            return if (handle == 0L) null else Listener(handle, tokenizer)
        }

        @JvmStatic private external fun load(path: String, threads: Int): Long

        @JvmStatic private external fun release(handle: Long)

        @JvmStatic
        private external fun transcribe(
            handle: Long,
            samples: FloatArray,
            count: Int,
            prompt: IntArray,
            tokens: IntArray,
            millis: IntArray,
        ): Int
    }
}

internal fun heardOf(tokens: List<ByteArray>, millis: List<Int>): Heard {
    val text = StringBuilder()
    val times = mutableListOf<Long>()
    var pending = ByteArray(0)
    for ((token, time) in tokens.zip(millis)) {
        pending += token
        val complete =
            runCatching { pending.decodeToString(throwOnInvalidSequence = true) }
        if (complete.isFailure && pending.size < MAX_CHARACTER_BYTES) continue
        val characters = complete.getOrDefault("")
        text.append(characters)
        repeat(characters.length) { times += time.toLong() }
        pending = ByteArray(0)
    }
    return Heard(text.toString(), times)
}

class Resampler(val rate: Int, val channels: Int) {
    private val shared = BigInteger.valueOf(rate.toLong())
        .gcd(BigInteger.valueOf(LISTENING_RATE.toLong())).toInt()
    private val step = rate / shared
    private val phases = LISTENING_RATE / shared
    private val cutoff = minOf(1.0, LISTENING_RATE.toDouble() / rate)
    private val reach = ceil(CROSSINGS / cutoff).toInt()
    private val filters = Array(phases) { filter(it.toDouble() / phases) }
    private var history = FloatArray(reach)
    private var position = reach.toLong() * phases

    private fun filter(fraction: Double): FloatArray {
        val weights = DoubleArray(2 * reach) { index ->
            val distance = (index - reach + 1 - fraction) * cutoff
            val window = 0.5 + 0.5 * cos(PI * (distance / CROSSINGS).coerceIn(-1.0, 1.0))
            val angle = PI * distance
            window * if (distance == 0.0) 1.0 else sin(angle) / angle
        }
        val total = weights.sum()
        return FloatArray(weights.size) { (weights[it] / total).toFloat() }
    }

    fun resample(pcm: ShortBuffer): FloatArray {
        val fresh = FloatArray(pcm.remaining() / channels) {
            var sum = 0f
            repeat(channels) { sum += pcm.get() }
            sum / channels / Short.MAX_VALUE
        }
        val input = history + fresh
        val last = (input.size - reach - 1L) * phases
        if (position > last) return FloatArray(0).also { history = input }
        val output = FloatArray(((last - position) / step).toInt() + 1) { sample(input) }
        val used = (position / phases).toInt() - reach
        history = input.copyOfRange(used, input.size)
        position -= used.toLong() * phases
        return output
    }

    private fun sample(input: FloatArray): Float {
        val filter = filters[(position % phases).toInt()]
        val start = (position / phases).toInt() - reach + 1
        var sum = 0f
        for (index in filter.indices) sum += filter[index] * input[start + index]
        position += step
        return sum
    }
}

fun level(samples: FloatArray, from: Int, until: Int): Float {
    var sum = 0f
    for (index in from until until) sum += samples[index] * samples[index]
    return sqrt(sum / (until - from).coerceAtLeast(1))
}

fun quietestCut(samples: FloatArray, count: Int): Int {
    if (count < WINDOW_SAMPLES) return count
    return (SHORTEST_CUT..count - 2 * CUT_STEP step CUT_STEP)
        .minBy { level(samples, it, it + 2 * CUT_STEP) } + CUT_STEP
}

fun samplesOf(millis: Long) = (millis * (LISTENING_RATE / 1000)).toInt()

fun millisOf(samples: Int) = (samples / (LISTENING_RATE / 1000f)).roundToInt().toLong()
