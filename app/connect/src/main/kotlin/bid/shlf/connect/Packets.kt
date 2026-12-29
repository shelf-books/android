// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package bid.shlf.connect

import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.util.TreeMap
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal const val TAG_BYTES = 16
internal const val NUMBER_BYTES = 4
private const val NONCE_BYTES = 12
private const val AES_BYTES = 16
private const val SAMPLE_BYTES = 16
private const val MOST_RANGES = 32
private const val JOINED_BYTES = 4096
private const val MOST_PIECES = 2048
private val INITIAL_SALT = hexBytes("38762cf7f55934b34d179ae6a4c80cadccbb7f0a")

internal fun ByteBuffer.variable(): Long {
    val first = number(1)
    var value = (first and 0x3F).toLong()
    repeat((1 shl (first shr 6)) - 1) { value = (value shl 8) or number(1).toLong() }
    return value
}

internal fun Writer.variable(value: Long) = apply {
    when {
        value < 1L shl 6 -> number(value.toInt(), 1)
        value < 1L shl 14 -> number(value.toInt() or (1 shl 14), 2)
        value < 1L shl 30 -> number(value.toInt() or (2 shl 30), 4)
        else -> number((value ushr 32).toInt() or (3 shl 30), 4).number(value.toInt(), 4)
    }
}

/** The secrets of both sides for the first packets, known to everyone who sees them. */
internal fun initialSecrets(destination: ByteArray): Pair<ByteArray, ByteArray> {
    val secret = hmac(INITIAL_SALT, destination)
    return expandLabel(secret, "client in") to expandLabel(secret, "server in")
}

/** Encrypts or decrypts the packets of one direction. */
internal class Shield(private val secret: ByteArray, headerKey: ByteArray? = null) {
    private val key =
        SecretKeySpec(expandLabel(secret, "quic key", length = AES_BYTES), "AES")
    private val start = expandLabel(secret, "quic iv", length = NONCE_BYTES)
    private val headerKey =
        headerKey ?: expandLabel(secret, "quic hp", length = AES_BYTES)
    private val packets = Cipher.getInstance("AES/GCM/NoPadding")

    // Each block is a single one, as QUIC demands, so this mode hides nothing less.
    // nosemgrep: java.lang.security.audit.crypto.ecb-cipher.ecb-cipher
    private val headers = Cipher.getInstance("AES/ECB/NoPadding").apply {
        init(Cipher.ENCRYPT_MODE, SecretKeySpec(this@Shield.headerKey, "AES"))
    }

    fun next() = Shield(expandLabel(secret, "quic ku"), headerKey)

    private fun prepare(mode: Int, number: Long, header: ByteArray, path: Long) {
        val unique = Writer().number(path.toInt(), 4).number((number ushr 32).toInt(), 4)
            .number(number.toInt(), 4).toByteArray()
        val nonce = ByteArray(NONCE_BYTES) {
            (start[it].toInt() xor unique[it].toInt()).toByte()
        }
        packets.init(mode, key, GCMParameterSpec(8 * TAG_BYTES, nonce))
        packets.updateAAD(header)
    }

    /** [header] ends with the packet number, which each path counts on its own. */
    fun seal(
        number: Long,
        header: ByteArray,
        content: ByteArray,
        path: Long = 0,
    ): ByteArray {
        prepare(Cipher.ENCRYPT_MODE, number, header, path)
        val packet = header + packets.doFinal(content)
        cover(packet, header.size - NUMBER_BYTES, NUMBER_BYTES)
        return packet
    }

    fun open(
        number: Long,
        header: ByteArray,
        content: ByteArray,
        path: Long = 0,
    ): ByteArray? {
        prepare(Cipher.DECRYPT_MODE, number, header, path)
        return try {
            packets.doFinal(content)
        } catch (_: GeneralSecurityException) {
            null
        }
    }

    private fun mask(packet: ByteArray, numberAt: Int): ByteArray =
        headers.doFinal(packet, numberAt + NUMBER_BYTES, SAMPLE_BYTES)

    private fun coverFirst(packet: ByteArray, mask: ByteArray) {
        val covered = if (packet[0] < 0) 0x0F else 0x1F
        packet[0] = (packet[0].toInt() xor (mask[0].toInt() and covered)).toByte()
    }

    private fun coverNumber(packet: ByteArray, mask: ByteArray, at: Int, length: Int) {
        for (index in 0 until length) {
            packet[at + index] =
                (packet[at + index].toInt() xor mask[1 + index].toInt()).toByte()
        }
    }

    private fun cover(packet: ByteArray, numberAt: Int, length: Int) {
        val mask = mask(packet, numberAt)
        coverFirst(packet, mask)
        coverNumber(packet, mask, numberAt, length)
    }

    /** Makes the header of [packet] readable. Returns how long its number is. */
    fun uncover(packet: ByteArray, numberAt: Int): Int {
        val mask = mask(packet, numberAt)
        coverFirst(packet, mask)
        val length = (packet[0].toInt() and 3) + 1
        coverNumber(packet, mask, numberAt, length)
        return length
    }
}

/** Packets carry only the end of their number. */
internal fun wholeNumber(end: Long, bytes: Int, highest: Long): Long {
    val window = 1L shl (8 * bytes)
    val expected = highest + 1
    val candidate = (expected and -window) or end
    return when {
        candidate <= expected - window / 2 && candidate < (1L shl 62) - window ->
            candidate + window

        candidate > expected + window / 2 && candidate >= window -> candidate - window

        else -> candidate
    }
}

/** The numbers of the packets that arrived. */
internal class Arrivals {
    private val ranges = ArrayDeque<LongRange>()
    private var forgotten = -1L
    val highest get() = ranges.firstOrNull()?.last ?: -1

    /** Whether it is new. */
    fun add(number: Long): Boolean {
        if (number <= forgotten || ranges.any { number in it }) return false
        val above = ranges.firstOrNull { it.first == number + 1 }
        val below = ranges.firstOrNull { it.last == number - 1 }
        ranges.removeAll { it == above || it == below }
        val merged = (below?.first ?: number)..(above?.last ?: number)
        val place = ranges.indexOfFirst { it.last < merged.first }
        ranges.add(if (place < 0) ranges.size else place, merged)
        if (ranges.size > MOST_RANGES) forgotten = ranges.removeLast().last
        return true
    }

    fun writeTo(writer: Writer, delay: Long, path: Long? = null) {
        if (path == null) writer.number(2, 1)
        if (path != null) writer.variable(PathFrame.ACKNOWLEDGE.toLong()).variable(path)
        writer.variable(highest).variable(delay)
        writer.variable(ranges.size - 1L).variable(ranges[0].run { last - first })
        for ((higher, lower) in ranges.zipWithNext()) {
            writer.variable(higher.first - lower.last - 2)
            writer.variable(lower.last - lower.first)
        }
    }
}

/** Puts pieces that arrive in any order back together. */
internal class Assembler {
    private val pieces = TreeMap<Long, ByteArray>()
    var position = 0L
        private set

    /** Fills only what is missing, so nothing is kept twice. */
    fun add(offset: Long, bytes: ByteArray) {
        val end = offset + bytes.size
        var start = maxOf(offset, position)
        val before = pieces.floorEntry(start)
        if (before != null) start = maxOf(start, before.key + before.value.size)
        while (start < end) {
            val next = pieces.ceilingEntry(start)
            val stop = minOf(end, next?.key ?: end)
            val from = (start - offset).toInt()
            val part = bytes.copyOfRange(from, (stop - offset).toInt())
            if (part.isNotEmpty()) put(start, part)
            start = if (next == null) end else next.key + next.value.size
        }
    }

    private fun put(start: Long, bytes: ByteArray) {
        val before = pieces.lowerEntry(start)?.takeIf {
            it.key + it.value.size == start && it.value.size + bytes.size <= JOINED_BYTES
        }
        if (before != null) pieces[before.key] = before.value + bytes
        if (before == null) pieces[start] = bytes
        ensure(pieces.size <= MOST_PIECES, "too many pieces")
    }

    fun next(limit: Int = Int.MAX_VALUE): ByteArray? {
        val bytes = pieces.remove(position) ?: return null
        val end = minOf(bytes.size, limit)
        position += end
        if (end < bytes.size) pieces[position] = bytes.copyOfRange(end, bytes.size)
        return bytes.copyOf(end)
    }
}
