// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package bid.shlf.connect

import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom

private typealias Element = LongArray
private typealias Point = Array<LongArray>

const val KEY_BYTES = 32
private const val LIMBS = 16
private val ONE = element(1)
private val A24 = element(0xdb41, 1)
private val D = element(
    0x78a3, 0x1359, 0x4dca, 0x75eb, 0xd8ab, 0x4141, 0x0a4d, 0x0070,
    0xe898, 0x7779, 0x4079, 0x8cc7, 0xfe73, 0x2b6f, 0x6cee, 0x5203,
)
private val D2 = element(
    0xf159, 0x26b2, 0x9b94, 0xebd6, 0xb156, 0x8283, 0x149a, 0x00e0,
    0xd130, 0xeef3, 0x80f2, 0x198e, 0xfce7, 0x56df, 0xd9dc, 0x2406,
)
private val ROOT_OF_MINUS_ONE = element(
    0xa0b0, 0x4a0e, 0x1b27, 0xc4ee, 0xe478, 0xad2f, 0x1806, 0x2f43,
    0xd7a7, 0x3dfb, 0x0099, 0x2b4d, 0xdf0b, 0x4fc1, 0x2480, 0x2b83,
)
private val BASE_X = element(
    0xd51a, 0x8f25, 0x2d60, 0xc956, 0xa7b2, 0x9525, 0xc760, 0x692c,
    0xdc5c, 0xfdd6, 0xe231, 0xc0a4, 0x53fe, 0xcd6e, 0x36d3, 0x2169,
)
private val BASE_Y = LongArray(LIMBS) { if (it == 0) 0x6658 else 0x6666 }
private val ORDER = BigInteger("27742317777372353535851937790883648493")
    .add(BigInteger.ONE.shiftLeft(252))
private val ORDER_BYTES = littleEndian(ORDER).map { it.toLong() and 0xFF }.toLongArray()

val secureRandom = SecureRandom()

fun randomBytes(count: Int) = ByteArray(count).also(secureRandom::nextBytes)

private fun element(vararg limbs: Long) = LongArray(LIMBS).also { limbs.copyInto(it) }

private fun littleEndian(number: BigInteger) = number.toByteArray().reversedArray()
    .copyOf(KEY_BYTES)

/**
 * X25519 and Ed25519 after TweetNaCl, because Android has them only since version 13.
 * Nothing here branches on a secret or uses one as an index, so timing tells nothing.
 */
object Curve25519 {
    fun publicOf(secret: ByteArray): ByteArray {
        val base = ByteArray(KEY_BYTES).also { it[0] = 9 }
        return multiply(secret, base)
    }

    fun shared(secret: ByteArray, other: ByteArray): ByteArray {
        val result = multiply(secret, other)
        require(result.any { it != 0.toByte() }) { "weak key" }
        return result
    }

    /** The Montgomery ladder. */
    private fun multiply(secret: ByteArray, point: ByteArray): ByteArray {
        val scalar = clamped(secret)
        val x = unpack(point)
        val a = element(1)
        val b = x.copyOf()
        val c = element()
        val d = element(1)
        for (index in 254 downTo 0) {
            val bit = bit(scalar, index)
            swap(a, b, bit)
            swap(c, d, bit)
            val e = a + c
            val f = b + d
            val g = a - c
            val h = b - d
            val ee = e * e
            val gg = g * g
            val eh = e * h
            val fg = f * g
            val sum = eh + fg
            val difference = eh - fg
            val gap = ee - gg
            (sum * sum).copyInto(b)
            (difference * difference * x).copyInto(d)
            (ee * gg).copyInto(a)
            (gap * (gap * A24 + ee)).copyInto(c)
            swap(a, b, bit)
            swap(c, d, bit)
        }
        return pack(a * inverse(c))
    }
}

/** An Ed25519 key. [seed] is the secret, [id] the public half. */
class Identity(val seed: ByteArray = randomBytes(KEY_BYTES)) {
    private val hash = sha512(seed)
    private val scalar = clamped(hash.copyOf(KEY_BYTES))
    val id: ByteArray = pack(timesBase(scalar))

    fun sign(message: ByteArray): ByteArray {
        val nonce = reduce(sha512(hash.copyOfRange(KEY_BYTES, 2 * KEY_BYTES), message))
        val point = pack(timesBase(nonce))
        val factor = reduce(sha512(point, id, message))
        val sum = LongArray(2 * KEY_BYTES)
        for (index in 0 until KEY_BYTES) sum[index] = unsigned(nonce, index)
        for (i in 0 until KEY_BYTES) {
            for (j in 0 until KEY_BYTES) {
                sum[i + j] += unsigned(factor, i) * unsigned(scalar, j)
            }
        }
        return point + modulo(sum)
    }
}

fun isSigned(id: ByteArray, message: ByteArray, signature: ByteArray): Boolean {
    if (id.size != KEY_BYTES || signature.size != 2 * KEY_BYTES) return false
    val point = signature.copyOf(KEY_BYTES)
    val answer = signature.copyOfRange(KEY_BYTES, 2 * KEY_BYTES)
    if (BigInteger(1, answer.reversedArray()) >= ORDER) return false
    val key = negated(id)?.takeUnless(::isWeak) ?: return false
    val factor = reduce(sha512(point, id, message))
    val expected = times(key, factor)
    add(expected, timesBase(answer))
    return MessageDigest.isEqual(point, pack(expected))
}

/** For a few points everyone can make signatures that fit many messages. */
private fun isWeak(point: Point): Boolean {
    val multiple = Array(4) { point[it].copyOf() }
    repeat(3) { add(multiple, multiple) }
    return pack(multiple[0]).all { it == 0.toByte() }
}

private fun sha512(vararg parts: ByteArray): ByteArray {
    val digest = MessageDigest.getInstance("SHA-512")
    parts.forEach(digest::update)
    return digest.digest()
}

private fun unsigned(bytes: ByteArray, index: Int) = bytes[index].toLong() and 0xFF

private fun bit(bytes: ByteArray, index: Int) =
    (bytes[index shr 3].toInt() shr (index and 7)) and 1

private fun clamped(secret: ByteArray) = secret.copyOf().also {
    it[0] = (it[0].toInt() and 248).toByte()
    it[31] = ((it[31].toInt() and 127) or 64).toByte()
}

private operator fun Element.plus(other: Element) = LongArray(LIMBS) {
    this[it] +
        other[it]
}

private operator fun Element.minus(other: Element) =
    LongArray(LIMBS) { this[it] - other[it] }

private operator fun Element.times(other: Element): Element {
    val wide = LongArray(2 * LIMBS)
    for (i in 0 until LIMBS) {
        for (j in 0 until LIMBS) wide[i + j] += this[i] * other[j]
    }
    val result = LongArray(LIMBS) { wide[it] + 38 * wide[it + LIMBS] }
    carry(result)
    carry(result)
    return result
}

private fun carry(element: Element) {
    for (index in 0 until LIMBS) {
        element[index] += 1L shl 16
        val over = element[index] shr 16
        if (index < LIMBS - 1) element[index + 1] += over - 1
        if (index == LIMBS - 1) element[0] += 38 * (over - 1)
        element[index] -= over shl 16
    }
}

private fun swap(a: Element, b: Element, bit: Int) {
    val mask = -bit.toLong()
    for (index in 0 until LIMBS) {
        val change = mask and (a[index] xor b[index])
        a[index] = a[index] xor change
        b[index] = b[index] xor change
    }
}

private fun power(element: Element, highest: Int, skipped: Set<Int>): Element {
    var result = element
    for (index in highest downTo 0) {
        result *= result
        if (index !in skipped) result *= element
    }
    return result
}

private fun inverse(element: Element) = power(element, 253, setOf(2, 4))

private fun unpack(bytes: ByteArray) = LongArray(LIMBS) {
    unsigned(bytes, 2 * it) + (unsigned(bytes, 2 * it + 1) shl 8)
}.also { it[15] = it[15] and 0x7fff }

private fun pack(element: Element): ByteArray {
    val value = element.copyOf()
    repeat(3) { carry(value) }
    repeat(2) {
        val less = LongArray(LIMBS)
        less[0] = value[0] - 0xffed
        for (index in 1 until LIMBS) {
            val most = if (index == LIMBS - 1) 0x7fffL else 0xffffL
            less[index] = value[index] - most - ((less[index - 1] shr 16) and 1)
            less[index - 1] = less[index - 1] and 0xffff
        }
        val isLess = ((less[15] shr 16) and 1).toInt()
        less[15] = less[15] and 0xffff
        swap(value, less, 1 - isLess)
    }
    return ByteArray(KEY_BYTES) { (value[it / 2] shr (8 * (it % 2))).toByte() }
}

private fun add(p: Point, q: Point) {
    val a = (p[1] - p[0]) * (q[1] - q[0])
    val b = (p[0] + p[1]) * (q[0] + q[1])
    val c = p[3] * q[3] * D2
    val z = p[2] * q[2]
    val d = z + z
    val e = b - a
    val f = d - c
    val g = d + c
    val h = b + a
    p[0] = e * f
    p[1] = h * g
    p[2] = g * f
    p[3] = e * h
}

private fun times(point: Point, scalar: ByteArray): Point {
    val result = arrayOf(element(), element(1), element(1), element())
    val other = Array(4) { point[it].copyOf() }
    for (index in 255 downTo 0) {
        val bit = bit(scalar, index)
        for (part in 0 until 4) swap(result[part], other[part], bit)
        add(other, result)
        add(result, result)
        for (part in 0 until 4) swap(result[part], other[part], bit)
    }
    return result
}

private fun timesBase(scalar: ByteArray) =
    times(arrayOf(BASE_X, BASE_Y, ONE, BASE_X * BASE_Y), scalar)

private fun pack(point: Point): ByteArray {
    val inverse = inverse(point[2])
    val bytes = pack(point[1] * inverse)
    val sign = pack(point[0] * inverse)[0].toInt() and 1
    bytes[31] = (bytes[31].toInt() xor (sign shl 7)).toByte()
    return bytes
}

/** The point of a public key, negated, or null if it is none. */
private fun negated(id: ByteArray): Point? {
    val y = unpack(id)
    // The same point must not have two names.
    val isShortest = pack(y).last() == (id.last().toInt() and 0x7F).toByte() &&
        pack(y).dropLast(1) == id.dropLast(1)
    if (!isShortest) return null
    val squared = y * y
    val top = squared - ONE
    val bottom = squared * D + ONE
    val bottom2 = bottom * bottom
    val bottom6 = bottom2 * bottom2 * bottom2
    val base = bottom6 * top * bottom
    var x = power(base, 250, setOf(1)) * top * bottom2 * bottom
    if (!pack(x * x * bottom).contentEquals(pack(top))) x *= ROOT_OF_MINUS_ONE
    if (!pack(x * x * bottom).contentEquals(pack(top))) return null
    val isOdd = pack(x)[0].toInt() and 1
    if (isOdd == bit(id, 255)) x = element() - x
    return arrayOf(x, y, element(1), x * y)
}

private fun reduce(hash: ByteArray) = modulo(LongArray(hash.size) { unsigned(hash, it) })

/** Modulo the order of the base point. */
private fun modulo(value: LongArray): ByteArray {
    for (high in 63 downTo KEY_BYTES) {
        var carry = 0L
        for (index in high - KEY_BYTES until high - 12) {
            val order = ORDER_BYTES[index - (high - KEY_BYTES)]
            value[index] += carry - 16 * value[high] * order
            carry = (value[index] + 128) shr 8
            value[index] -= carry shl 8
        }
        value[high - 12] += carry
        value[high] = 0
    }
    var carry = 0L
    for (index in 0 until KEY_BYTES) {
        value[index] += carry - (value[31] shr 4) * ORDER_BYTES[index]
        carry = value[index] shr 8
        value[index] = value[index] and 255
    }
    for (index in 0 until KEY_BYTES) value[index] -= carry * ORDER_BYTES[index]
    val result = ByteArray(KEY_BYTES)
    for (index in 0 until KEY_BYTES) {
        if (index < 31) value[index + 1] += value[index] shr 8
        result[index] = value[index].toByte()
    }
    return result
}
