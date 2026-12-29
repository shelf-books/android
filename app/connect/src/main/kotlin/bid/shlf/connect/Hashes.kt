// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package bid.shlf.connect

import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

const val HASH_BYTES = 32
private const val BLAKE2_BLOCK = 128
private const val BLAKE2_HASH = 64
private const val BLAKE3_BLOCK = 64
private const val CHUNK_START = 1
private const val CHUNK_END = 2
private const val ROOT = 8
private const val DERIVE_CONTEXT = 32
private const val DERIVE_MATERIAL = 64
private const val BLOCK_WORDS = 128
private const val SLICES = 4
private const val ARGON2ID = 2
private const val ARGON2_VERSION = 0x13
private const val LOW = 0xFFFFFFFFL

private val BLAKE2_START = listOf(
    0x6a09e667f3bcc908u, 0xbb67ae8584caa73bu, 0x3c6ef372fe94f82bu, 0xa54ff53a5f1d36f1u,
    0x510e527fade682d1u, 0x9b05688c2b3e6c1fu, 0x1f83d9abfb41bd6bu, 0x5be0cd19137e2179u,
).map(ULong::toLong).toLongArray()
private val BLAKE3_START = BLAKE2_START.map { (it ushr 32).toInt() }.toIntArray()
private val BLAKE2_ORDER = listOf(
    "0123456789abcdef", "ea489fd61c02b753", "b8c052fdae367194", "7931dcbe265a40f8",
    "905724afe1bc683d", "2c6a0b834d75fe19", "c51fed4a0763928b", "db7ec13950f4862a",
    "6fe9b308c2d714a5", "a2847615fb9e3cd0", "0123456789abcdef", "ea489fd61c02b753",
).map { row -> row.map { it.digitToInt(16) }.toIntArray() }
private val BLAKE3_ORDER =
    intArrayOf(2, 6, 3, 10, 7, 0, 4, 13, 1, 11, 12, 5, 9, 14, 15, 8)

/** The columns and diagonals that BLAKE mixes, four numbers each. */
private val LANES = listOf("048c", "159d", "26ae", "37bf", "05af", "16bc", "278d", "349e")
    .map { lane -> lane.map { it.digitToInt(16) }.toIntArray() }

fun hmac(key: ByteArray, message: ByteArray): ByteArray =
    Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(if (key.isEmpty()) ByteArray(HASH_BYTES) else key, algorithm))
        doFinal(message)
    }

/** HKDF-Expand-Label of TLS 1.3. */
fun expandLabel(
    secret: ByteArray,
    label: String,
    context: ByteArray = byteArrayOf(),
    length: Int = HASH_BYTES,
): ByteArray {
    val name = "tls13 $label".toByteArray()
    val information = byteArrayOf(0, length.toByte(), name.size.toByte()) + name +
        context.size.toByte() + context
    return hmac(secret, information + 1).copyOf(length)
}

fun blake2b(input: ByteArray, length: Int = BLAKE2_HASH): ByteArray {
    val state = BLAKE2_START.copyOf()
    state[0] = state[0] xor (0x01010000L or length.toLong())
    val blocks = maxOf(1, (input.size + BLAKE2_BLOCK - 1) / BLAKE2_BLOCK)
    val padded = ByteBuffer.wrap(input.copyOf(blocks * BLAKE2_BLOCK))
        .order(ByteOrder.LITTLE_ENDIAN).asLongBuffer()
    val words = LongArray(16)
    for (block in 1..blocks) {
        padded.get(words)
        val v = state + BLAKE2_START
        v[12] = v[12] xor minOf(block * BLAKE2_BLOCK, input.size).toLong()
        if (block == blocks) v[14] = v[14].inv()
        for (order in BLAKE2_ORDER) mixBlake2(v, words, order)
        for (index in state.indices) {
            state[index] = state[index] xor v[index] xor v[index + 8]
        }
    }
    return littleEndian(state).copyOf(length)
}

private fun mixBlake2(v: LongArray, words: LongArray, order: IntArray) {
    LANES.forEachIndexed { index, (a, b, c, d) ->
        v[a] += v[b] + words[order[2 * index]]
        v[d] = (v[d] xor v[a]).rotateRight(32)
        v[c] += v[d]
        v[b] = (v[b] xor v[c]).rotateRight(24)
        v[a] += v[b] + words[order[2 * index + 1]]
        v[d] = (v[d] xor v[a]).rotateRight(16)
        v[c] += v[d]
        v[b] = (v[b] xor v[c]).rotateRight(63)
    }
}

private fun littleEndian(words: LongArray): ByteArray {
    val bytes = ByteBuffer.allocate(words.size * Long.SIZE_BYTES)
    bytes.order(ByteOrder.LITTLE_ENDIAN).asLongBuffer().put(words)
    return bytes.array()
}

/** `derive_key` of BLAKE3, for up to 1,024 bytes. */
fun blake3Key(context: String, material: ByteArray): ByteArray {
    val key = blake3Chunk(BLAKE3_START, context.toByteArray(), DERIVE_CONTEXT)
    val derived = blake3Chunk(key, material, DERIVE_MATERIAL)
    val bytes = ByteBuffer.allocate(HASH_BYTES).order(ByteOrder.LITTLE_ENDIAN)
    derived.forEach(bytes::putInt)
    return bytes.array()
}

private fun blake3Chunk(key: IntArray, input: ByteArray, flags: Int): IntArray {
    require(input.size in 1..1024)
    var chain = key
    val blocks = (input.size + BLAKE3_BLOCK - 1) / BLAKE3_BLOCK
    val padded = ByteBuffer.wrap(input.copyOf(blocks * BLAKE3_BLOCK))
        .order(ByteOrder.LITTLE_ENDIAN).asIntBuffer()
    for (block in 0 until blocks) {
        val words = IntArray(16).also { padded.get(it) }
        val start = if (block == 0) CHUNK_START else 0
        val end = if (block == blocks - 1) CHUNK_END or ROOT else 0
        val length = minOf(BLAKE3_BLOCK, input.size - block * BLAKE3_BLOCK)
        val v = chain + BLAKE3_START.copyOf(4) +
            intArrayOf(0, 0, length, flags or start or end)
        mixBlake3(v, words)
        chain = IntArray(8) { v[it] xor v[it + 8] }
    }
    return chain
}

private fun mixBlake3(v: IntArray, message: IntArray) {
    var words = message
    repeat(7) {
        LANES.forEachIndexed { index, (a, b, c, d) ->
            v[a] += v[b] + words[2 * index]
            v[d] = (v[d] xor v[a]).rotateRight(16)
            v[c] += v[d]
            v[b] = (v[b] xor v[c]).rotateRight(12)
            v[a] += v[b] + words[2 * index + 1]
            v[d] = (v[d] xor v[a]).rotateRight(8)
            v[c] += v[d]
            v[b] = (v[b] xor v[c]).rotateRight(7)
        }
        val last = words
        words = IntArray(16) { last[BLAKE3_ORDER[it]] }
    }
}

/** Argon2id with one lane. [blocks] is the memory in KiB, a multiple of 4. */
class Argon2id(private val blocks: Int, private val passes: Int) {
    private val memory = LongArray(blocks * BLOCK_WORDS)
    private val segment = blocks / SLICES
    private val work = LongArray(BLOCK_WORDS)
    private val mixed = LongArray(BLOCK_WORDS)

    fun hash(password: ByteArray, salt: ByteArray, length: Int = HASH_BYTES): ByteArray {
        val head = numbers(1, length, blocks, passes, ARGON2_VERSION, ARGON2ID)
        val start = blake2b(
            head + numbers(password.size) + password + numbers(salt.size) + salt +
                numbers(0, 0),
        )
        for (block in 0..1) {
            val bytes = longHash(start + numbers(block, 0), BLOCK_WORDS * Long.SIZE_BYTES)
            val words = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            words.asLongBuffer().get(memory, block * BLOCK_WORDS, BLOCK_WORDS)
        }
        for (pass in 0 until passes) {
            for (slice in 0 until SLICES) fill(pass, slice)
        }
        val last = memory.copyOfRange(memory.size - BLOCK_WORDS, memory.size)
        return longHash(littleEndian(last), length)
    }

    private fun fill(pass: Int, slice: Int) {
        val isFixed = pass == 0 && slice < SLICES / 2
        val input = LongArray(BLOCK_WORDS)
        longArrayOf(pass.toLong(), 0, slice.toLong(), blocks.toLong(), passes.toLong(), 2)
            .copyInto(input)
        var addresses = LongArray(BLOCK_WORDS)
        for (index in 0 until segment) {
            if (isFixed && index % BLOCK_WORDS == 0) {
                input[6]++
                addresses = addressBlock(input)
            }
            val current = slice * segment + index
            if (pass == 0 && current < 2) continue
            val previous = (current + blocks - 1) % blocks
            val random = when {
                isFixed -> addresses[index % BLOCK_WORDS]
                else -> memory[previous * BLOCK_WORDS]
            }
            val reference = reference(pass, slice, index, random and LOW)
            compress(memory, previous, memory, reference)
            store(current, pass > 0)
        }
    }

    private fun addressBlock(input: LongArray): LongArray {
        val zero = LongArray(BLOCK_WORDS)
        compress(zero, 0, input, 0)
        val once = mixed.copyOf()
        compress(zero, 0, once, 0)
        return mixed.copyOf()
    }

    private fun reference(pass: Int, slice: Int, index: Int, random: Long): Int {
        val finished = if (pass == 0) slice * segment else blocks - segment
        val area = finished + index - 1
        val squared = (random * random) ushr 32
        val relative = area - 1 - ((area * squared) ushr 32).toInt()
        val start = if (pass == 0) 0 else (slice + 1) * segment
        return (start + relative) % blocks
    }

    private fun compress(a: LongArray, first: Int, b: LongArray, second: Int) {
        val left = first * BLOCK_WORDS
        val right = second * BLOCK_WORDS
        for (index in 0 until BLOCK_WORDS) {
            work[index] = a[left + index] xor b[right + index]
            mixed[index] = work[index]
        }
        for (row in 0 until 8) permute(16 * row, 1, 2)
        for (column in 0 until 8) permute(2 * column, 1, 16)
        for (index in 0 until BLOCK_WORDS) mixed[index] = mixed[index] xor work[index]
    }

    private fun store(block: Int, keeps: Boolean) {
        val start = block * BLOCK_WORDS
        for (index in 0 until BLOCK_WORDS) {
            val old = if (keeps) memory[start + index] else 0
            memory[start + index] = mixed[index] xor old
        }
    }

    /** Eight pairs of numbers, [step] apart, are the 16 numbers of a BLAKE2 round. */
    private fun permute(start: Int, next: Int, step: Int) {
        for (lane in LANES) {
            val a = start + (lane[0] shr 1) * step + (lane[0] and 1) * next
            val b = start + (lane[1] shr 1) * step + (lane[1] and 1) * next
            val c = start + (lane[2] shr 1) * step + (lane[2] and 1) * next
            val d = start + (lane[3] shr 1) * step + (lane[3] and 1) * next
            half(a, b, c, d, 32, 24)
            half(a, b, c, d, 16, 63)
        }
    }

    private fun half(a: Int, b: Int, c: Int, d: Int, first: Int, second: Int) {
        val v = mixed
        v[a] += v[b] + 2 * (v[a] and LOW) * (v[b] and LOW)
        v[d] = (v[d] xor v[a]).rotateRight(first)
        v[c] += v[d] + 2 * (v[c] and LOW) * (v[d] and LOW)
        v[b] = (v[b] xor v[c]).rotateRight(second)
    }

    private fun longHash(input: ByteArray, length: Int): ByteArray {
        val named = numbers(length) + input
        if (length <= BLAKE2_HASH) return blake2b(named, length)
        var last = blake2b(named)
        val result = ByteBuffer.allocate(length)
        while (result.remaining() > BLAKE2_HASH) {
            result.put(last, 0, BLAKE2_HASH / 2)
            last = blake2b(last, minOf(BLAKE2_HASH, result.remaining()))
        }
        return result.put(last).array()
    }

    private fun numbers(vararg values: Int): ByteArray {
        val bytes = ByteBuffer.allocate(values.size * Int.SIZE_BYTES)
        bytes.order(ByteOrder.LITTLE_ENDIAN).asIntBuffer().put(values)
        return bytes.array()
    }
}
