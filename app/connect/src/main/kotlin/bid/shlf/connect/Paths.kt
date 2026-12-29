// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package bid.shlf.connect

import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.util.TreeMap
import kotlin.math.abs

private const val FIRST_ROUND_TRIP_MILLIS = 333.0
private const val FIRST_WINDOW = 10 * DATAGRAM_BYTES
private const val LEAST_WINDOW = 2 * DATAGRAM_BYTES
private const val LARGEST_WINDOW = 8 shl 20
private const val UNANSWERED = 3
private const val IPV4_BYTES = 4
private const val IPV6_BYTES = 16
internal const val PROBES = 9
private const val FIRST_PROBE_MILLIS = 33.0
private const val LONGEST_PROBE_MILLIS = 2_000.0
private const val SECOND_MILLIS = 1_000.0
private val BROADCAST = InetAddress.getByName("255.255.255.255")

/** Frames of multipath QUIC, and those iroh added to get through routers. */
internal object PathFrame {
    const val ACKNOWLEDGE = 0x3e
    const val ACKNOWLEDGE_MARKS = 0x3f
    const val ABANDON = 0x3e75
    const val BACKUP = 0x3e76
    const val AVAILABLE = 0x3e77
    const val NEW_ID = 0x3e78
    const val RETIRE_ID = 0x3e79
    const val HIGHEST_PATH = 0x3e7a
    const val PATHS_BLOCKED = 0x3e7b
    const val IDS_BLOCKED = 0x3e7c
    const val ADD_ADDRESS = 0x3d7f90
    const val REACH_OUT = 0x3d7f92
    const val REMOVE_ADDRESS = 0x3d7f94
    const val OBSERVED = 0x9f81a6
}

/** The type of these frames is one higher for IPv6. */
internal fun addressFrame(type: Int, number: Long, address: InetSocketAddress): Writer {
    val bytes = address.address.address
    val isLong = bytes.size == IPV6_BYTES
    return Writer().variable(type + if (isLong) 1L else 0L).variable(number)
        .bytes(bytes).number(address.port, 2)
}

internal fun ByteBuffer.address(isLong: Boolean): InetSocketAddress {
    val bytes = bytes(if (isLong) IPV6_BYTES else IPV4_BYTES)
    return InetSocketAddress(InetAddress.getByAddress(bytes), number(2))
}

/** Whether another device may ask this one to send there. */
internal fun InetSocketAddress.isReachable() = port != 0 && address != BROADCAST &&
    !address.isLoopbackAddress && !address.isAnyLocalAddress &&
    !address.isMulticastAddress

/** Lets something happen [most] times in a second. */
internal class Budget(private val most: Int) {
    private var left = most
    private var end = 0.0

    /** When it may happen again. */
    val at get() = if (left > 0) 0.0 else end
    val next get() = end

    fun take(now: Double): Boolean {
        if (now >= end) {
            end = now + SECOND_MILLIS
            left = most
        }
        if (left == 0) return false
        left--
        return true
    }
}

internal class Sent(val time: Double, val size: Int, val frames: List<ByteArray>)

/** What all packets of a level have in common, whichever path they take. */
internal class Traffic {
    var sending: Shield? = null
    var receiving: Shield? = null
    val queue = ArrayDeque<ByteArray>()
    val handshake = Assembler()
    var handshakeSent = 0L
}

/** Packets of each level, and of each path, have their own numbers. */
internal class Space(val level: Level, val path: Path, val traffic: Traffic) {
    var nextNumber = 0L
    val arrivals = Arrivals()
    val sent = TreeMap<Long, Sent>()
    var highestAcknowledged = -1L
    var toAcknowledge = 0
    var acknowledgeAt = Double.MAX_VALUE
    var lostAt = Double.MAX_VALUE
    var lastSent = 0.0

    /** Takes back what is still on its way, to send it again or not at all. */
    fun takeSent(): List<ByteArray> {
        val packets = sent.values.toList()
        sent.clear()
        lostAt = Double.MAX_VALUE
        path.inFlight -= packets.sumOf { it.size }
        return packets.flatMap { it.frames }
    }

    fun forget() {
        takeSent()
        traffic.sending = null
        traffic.receiving = null
        traffic.queue.clear()
        toAcknowledge = 0
        acknowledgeAt = Double.MAX_VALUE
    }
}

/** One of the ways of a connection, with its own speed. The first is there from the start. */
internal class Path(val id: Long, traffic: Traffic) {
    val space = Space(Level.Data, this, traffic)
    val routes = mutableListOf<Route>()
    var isValid = id == 0L
    var isAbandoned = false
    val isOpen get() = routes.isNotEmpty() && !isAbandoned
    val isDirect get() = routes.any { it.address != null }

    var otherId: ByteArray? = null
    var otherIdNumber = -1L
    var resetToken: ByteArray? = null
    val spareIds = TreeMap<Long, Pair<ByteArray, ByteArray>>()

    var roundTrip = FIRST_ROUND_TRIP_MILLIS
        private set
    var variation = FIRST_ROUND_TRIP_MILLIS / 2
        private set
    private var isMeasured = false
    var inFlight = 0
    var window = FIRST_WINDOW
        private set
    private var threshold = Int.MAX_VALUE
    private var recoveryStart = -1.0
    var pings = 0
    var unanswered = 0
    val isSilent get() = unanswered >= UNANSWERED
    var lastReceived = 0.0
    var lastSent = 0.0
    val lastUsed get() = maxOf(lastReceived, lastSent)

    fun take(route: Route) {
        routes.clear()
        routes += route
    }

    fun measure(sample: Double, delay: Double) {
        if (!isMeasured) {
            isMeasured = true
            roundTrip = sample
            variation = sample / 2
            return
        }
        val adjusted = maxOf(sample - delay, minOf(sample, 1.0))
        variation = 0.75 * variation + 0.25 * abs(roundTrip - adjusted)
        roundTrip = 0.875 * roundTrip + 0.125 * adjusted
    }

    fun grow(bytes: Int, sentAt: Double) {
        if (sentAt < recoveryStart) return
        val slowly = 1L * DATAGRAM_BYTES * bytes / window
        window += if (window < threshold) bytes else slowly.toInt()
        window = window.coerceAtMost(LARGEST_WINDOW)
    }

    fun shrink(sentAt: Double, now: Double) {
        if (sentAt <= recoveryStart) return
        recoveryStart = now
        window = maxOf(window / 2, LEAST_WINDOW)
        threshold = window
    }
}

/** Asks for an answer over [route], for a [path] that is new or to find one. */
internal class Probe(val route: Route, val path: Path?, var at: Double) {
    var left = PROBES
        private set
    private val sent = mutableListOf<Pair<ByteArray, Double>>()

    fun sentAt(token: ByteArray) = sent.find { it.first.contentEquals(token) }?.second

    fun next(now: Double, token: ByteArray) {
        sent += token to now
        val wait = FIRST_PROBE_MILLIS * (1 shl (PROBES - left))
        at = now + minOf(wait, LONGEST_PROBE_MILLIS)
        left--
    }
}
