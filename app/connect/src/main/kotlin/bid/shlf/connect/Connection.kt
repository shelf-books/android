// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package bid.shlf.connect

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.util.TreeMap

internal const val DATAGRAM_BYTES = 1200
internal const val ID_BYTES = 8
private const val RESET_TOKEN_BYTES = 16
private const val VERSION = 1
private const val IDLE_MILLIS = 30_000.0
private const val KEEP_ALIVE_MILLIS = 8_000.0
private const val PATH_IDLE_MILLIS = 15_000.0
private const val ACK_DELAY_MILLIS = 25.0
private const val ACK_DELAY_EXPONENT = 3
private const val REORDERED_PACKETS = 3
private const val STREAM_WINDOW = 1L shl 20
private const val CONNECTION_WINDOW = 8L shl 20
private const val HANDSHAKE_WINDOW = 64L shl 10
private const val STREAMS = 100L
private const val OUTBOX_BYTES = 256 shl 10
private const val EARLY_PACKETS = 10
private const val HIGHEST_PATH = 7L
private const val LAST_PATH = 255L
private const val ADDRESSES = 32
private const val FIRST_ROUTES = 4
private const val LONGEST_ID = 20
private const val PROBES_PER_SECOND = 64
private const val ROUNDS_PER_SECOND = 4
private const val RETIRED_PER_SECOND = 64
private const val FAREWELLS = 3
private const val CHALLENGE_BYTES = 8
private const val CHALLENGE = 0x1a
private const val ANSWER = 0x1b
private const val PACKETS_PER_KEY = 1L shl 22
private const val LARGEST_NUMBER = (1L shl 62) - 1
private const val PROTOCOL_VIOLATION = 10L
private const val APPLICATION_ERROR = 12L
private const val REASON_LETTERS = 100
private val PING = byteArrayOf(1)

/** Frames that need no acknowledgement. */
private val QUIET = setOf(0, 2, 3, 0x1c, 0x1d, 0x3e, 0x3f)

/** Frames that only try a path, so they do not move the connection there. */
private val TRYING = setOf(0, 0x18, CHALLENGE, ANSWER)

private object Parameter {
    const val FIRST_DESTINATION = 0L
    const val IDLE = 1L
    const val RESET_TOKEN = 2L
    const val DATAGRAM = 3L
    const val DATA = 4L
    const val OWN_STREAM = 5L
    const val OTHER_STREAM = 6L
    const val STREAMS = 8L
    const val DELAY_EXPONENT = 10L
    const val SOURCE = 15L
    const val HIGHEST_PATH = 0x3eL
    const val OBSERVED = 0x9f81a176L
    const val ADDRESSES = 0x3d7f91120401L
}

/** A way datagrams take to another device: its address, or a relay. */
interface Route {
    /** Null for a relay. */
    val address: InetSocketAddress? get() = null

    fun send(datagram: ByteArray)
}

class ClosedException(reason: String) : IOException(reason)

/**
 * QUIC version 1, RFC 9000 to 9002, with what sync needs of it: streams in both
 * directions, over any [Route]. With [expected] this side opens the connection.
 *
 * With [direct] it starts anywhere, for example at a relay, and then looks for a direct way
 * through the routers of both sides, as iroh does: both send to all addresses of the other
 * at the same time, so each router takes what arrives for an answer.
 *
 * Everything runs on [loop], one thing at a time, so nothing here needs a lock.
 */
class Connection internal constructor(
    scope: CoroutineScope,
    private val loop: CoroutineDispatcher,
    identity: Identity,
    expected: ByteArray?,
    protocols: Set<String>,
    internal val firstDestination: ByteArray = randomBytes(ID_BYTES),
    host: String? = null,
    private val direct: ((InetSocketAddress) -> Route)? = null,
) {
    private val isClient = expected != null || host != null

    /** The last byte is the path, so any packet shows where it belongs. */
    internal val ownId = randomBytes(ID_BYTES - 1) + 0
    private val traffic = Level.entries.associateWith { Traffic() }
    private val data = traffic.getValue(Level.Data)
    private val paths = TreeMap<Long, Path>()
    private val first = pathOf(0).apply {
        otherId = firstDestination
        otherIdNumber = 0
        lastReceived = now()
        lastSent = now()
    }
    private val handshakes = listOf(Level.Initial, Level.Handshake)
        .associateWith { Space(it, first, traffic.getValue(it)) }
    private val tls =
        Tls(identity, expected, host, protocols, parameters(host), ::queueHandshake) {
                level,
                sending,
                receiving,
            ->
            traffic.getValue(level).sending = Shield(sending)
            traffic.getValue(level).receiving = Shield(receiving)
        }

    private val changed = MutableStateFlow(0L)
    private val woken = Channel<Unit>(Channel.CONFLATED)
    private var closed: IOException? = null
    private var farewell: ByteArray? = null
    private var farewells = 0
    private var isConfirmed = false
    private var hasOtherId = false

    private var isRouted = false
    private var firstDatagram: ByteArray? = null
    private var bytesReceived = 0L
    private var bytesSent = 0L
    internal var isAddressValid = isClient
        private set
    private val early = mutableListOf<Triple<Level, ByteArray, Route>>()

    private var phase = 0
    private var lastReceiving: Shield? = null
    private var sentWithKey = 0L

    private var lastReceived = now()

    private var ownHighestPath = HIGHEST_PATH
    private var otherHighestPath = 0L
    private var highestPathWithId = 0L
    private var isPunching = false
    private var ownAddresses = emptyList<InetSocketAddress>()
    private val announced = mutableMapOf<InetSocketAddress, Long>()
    private var announcements = 0L
    private val otherAddresses = TreeMap<Long, InetSocketAddress>()
    private var round = 0L
    private var wantsRound = false
    private val probes = mutableListOf<Probe>()
    private val probing = Budget(PROBES_PER_SECOND)
    private val rounds = Budget(ROUNDS_PER_SECOND)
    private val retiring = Budget(RETIRED_PER_SECOND)

    private class Answer(val token: ByteArray, val path: Path, val most: Int)

    /** Only the newest for each route, or one packet could ask for hundreds. */
    private val answers = mutableMapOf<Route, Answer>()

    private val streams = TreeMap<Long, Stream>()
    private val incoming = ArrayDeque<Stream>()
    private var opened = 0L
    private var accepted = 0L
    private var openLimit = 0L
    private var acceptLimit = STREAMS
    private var sendLimit = 0L
    private var sentData = 0L
    internal var receiveLimit = CONNECTION_WINDOW
        private set
    private var receivedData = 0L
    private var consumedData = 0L
    private var delayExponent = ACK_DELAY_EXPONENT
    private var firstStreamLimitOwn = 0L
    private var firstStreamLimitOther = 0L

    val isClosed get() = closed != null
    val peer get() = tls.peer
    val protocol get() = tls.protocol

    /** Whether data goes to the other device without a relay. */
    @Volatile var isDirect = false
        private set

    /** Where the other side sees this device. */
    internal var observed: InetSocketAddress? = null
        private set

    init {
        val (client, server) = initialSecrets(firstDestination)
        val initial = traffic.getValue(Level.Initial)
        initial.sending = Shield(if (isClient) client else server)
        initial.receiving = Shield(if (isClient) server else client)
        if (isClient) tls.start()
        scope.launch(loop) {
            while (closed == null) {
                val wait =
                    (nextDeadline() - now()).coerceIn(0.0, IDLE_MILLIS).toLong() + 1
                withTimeoutOrNull(wait) { woken.receive() }
                handled { checkTimes() }
                // Otherwise its own change would wake it at once, forever.
                woken.tryReceive()
            }
        }
    }

    private fun now() = System.nanoTime() / 1e6

    private fun pathOf(id: Long) = paths.getOrPut(id) { Path(id, data) }

    /** Where data goes: directly if that works, or else through a relay. */
    private fun active() = paths.values.filter { it.isOpen && it.isValid }
        .minWithOrNull(compareBy({ it.isSilent }, { !it.isDirect })) ?: first

    private fun spaces() = handshakes.values +
        paths.values.filter { it.isOpen || it === first }.map { it.space }

    private fun parameters(host: String?) = Writer().apply {
        fun parameter(id: Long, bytes: ByteArray) =
            variable(id).variable(bytes.size.toLong()).bytes(bytes)

        fun parameter(id: Long, value: Long) =
            parameter(id, Writer().variable(value).toByteArray())
        parameter(Parameter.IDLE, IDLE_MILLIS.toLong())
        parameter(Parameter.DATAGRAM, LARGEST_DATAGRAM.toLong())
        parameter(Parameter.DATA, CONNECTION_WINDOW)
        parameter(Parameter.OWN_STREAM, STREAM_WINDOW)
        parameter(Parameter.OTHER_STREAM, STREAM_WINDOW)
        parameter(Parameter.STREAMS, STREAMS)
        parameter(Parameter.SOURCE, ownId)
        if (!isClient) parameter(Parameter.FIRST_DESTINATION, firstDestination)
        if (host != null) parameter(Parameter.OBSERVED, 1)
        if (direct == null) return@apply
        parameter(Parameter.HIGHEST_PATH, HIGHEST_PATH)
        parameter(Parameter.ADDRESSES, byteArrayOf(ADDRESSES.toByte()))
    }.toByteArray()

    private fun readParameters() {
        val buffer = ByteBuffer.wrap(tls.peerParameters)
        val values = buildMap {
            while (buffer.hasRemaining()) {
                val id = buffer.variable()
                put(id, buffer.bytes(buffer.variable().toInt()))
            }
        }

        fun number(id: Long) = values[id]?.let { ByteBuffer.wrap(it).variable() } ?: 0
        ensure(values[Parameter.SOURCE].contentEquals(first.otherId), "wrong source")
        val destination = values[Parameter.FIRST_DESTINATION]
        ensure(!isClient || destination.contentEquals(firstDestination), "wrong start")
        sendLimit = number(Parameter.DATA)
        firstStreamLimitOwn = number(Parameter.OTHER_STREAM)
        firstStreamLimitOther = number(Parameter.OWN_STREAM)
        openLimit = number(Parameter.STREAMS)
        delayExponent = number(Parameter.DELAY_EXPONENT).toInt().takeIf { it in 1..20 }
            ?: ACK_DELAY_EXPONENT
        first.resetToken = values[Parameter.RESET_TOKEN]
        isPunching = direct != null && Parameter.HIGHEST_PATH in values &&
            Parameter.ADDRESSES in values
        if (!isPunching) return
        otherHighestPath = number(Parameter.HIGHEST_PATH)
        issueIds()
    }

    /** Runs [work] and sends what follows from it. A mistake of the other side ends all. */
    private fun handled(work: () -> Unit) {
        try {
            work()
            flush()
        } catch (error: IOException) {
            end(PROTOCOL_VIOLATION, error.message.orEmpty(), isApplication = false)
        } catch (error: RuntimeException) {
            // Frames that are cut off end up here.
            end(PROTOCOL_VIOLATION, error.message.orEmpty(), isApplication = false)
        }
        isDirect = isRouted && active().isDirect
        changed.update { it + 1 }
        woken.trySend(Unit)
    }

    internal suspend fun <T : Any> until(check: () -> T?): T = withContext(loop) {
        while (true) {
            val seen = changed.value
            check()?.let { return@withContext it }
            closed?.let { throw ClosedException(it.message.orEmpty()) }
            changed.first { it != seen }
        }
        error("never ends without a result")
    }

    internal suspend fun <T> act(work: () -> T): T = withContext(loop) {
        val result = work()
        handled { }
        result
    }

    /** A new way to try. The first one that answers is kept. */
    internal suspend fun add(route: Route) = act {
        if (isRouted || route in first.routes) return@act
        first.routes += route
        firstDatagram?.let(route::send)
    }

    /** Looks for a direct way if there is none, now that this device is at [own]. */
    internal suspend fun punch(own: List<InetSocketAddress>) = act {
        if (!isPunching || active().isDirect) return@act
        ownAddresses = own.take(ADDRESSES)
        if (isClient) wantsRound = true else announce()
    }

    suspend fun awaitReady() {
        until { true.takeIf { tls.isDone } }
    }

    suspend fun awaitClosed() = withContext(loop) {
        while (closed == null) {
            val seen = changed.value
            changed.first { it != seen }
        }
    }

    suspend fun open(): Stream = until {
        if (!tls.isDone || opened >= openLimit) return@until null
        val id = 4 * opened++ + if (isClient) 0 else 1
        Stream(this, id, firstStreamLimitOwn).also { streams[id] = it }
    }

    suspend fun accept(): Stream =
        until { incoming.removeFirstOrNull()?.also(::admit) }.also { act { } }

    private fun admit(stream: Stream) {
        stream.isAccepted = true
        if (stream.id !in streams) allowAnother()
    }

    suspend fun close(code: Long = 0, reason: String = "") = withContext(loop) {
        if (closed == null) end(code, reason, isApplication = true)
        changed.update { it + 1 }
        woken.trySend(Unit)
        Unit
    }

    private fun end(code: Long, reason: String, isApplication: Boolean) {
        if (closed != null) return
        closed = ClosedException(reason)
        val space = (handshakes.values + active().space)
            .lastOrNull { it.traffic.sending != null } ?: return
        // Before the handshake is over, others could read why the app closed.
        val isData = space.level == Level.Data
        val isTold = isApplication && isData
        val frame = Writer().number(if (isTold) 0x1d else 0x1c, 1)
        frame.variable(if (isApplication && !isTold) APPLICATION_ERROR else code)
        if (!isTold) frame.variable(0)
        val text = if (isData) reason.take(REASON_LETTERS) else ""
        frame.variable(text.toByteArray().size.toLong()).bytes(text.toByteArray())
        farewell = seal(space, frame.toByteArray()).also { transmit(space.path, it) }
    }

    private fun queueHandshake(level: Level, message: ByteArray) {
        val space = traffic.getValue(level)
        for (part in message.asList().chunked(DATAGRAM_BYTES - 200)) {
            val frame = Writer().number(6, 1).variable(space.handshakeSent)
            space.queue += frame.variable(part.size.toLong()).bytes(part.toByteArray())
                .toByteArray()
            space.handshakeSent += part.size
        }
    }

    // Receiving

    internal fun receive(datagram: ByteArray, route: Route) {
        if (closed != null) {
            if (farewells++ < FAREWELLS) farewell?.let(route::send)
            return
        }
        bytesReceived += datagram.size
        handled { readPackets(datagram, route) }
    }

    private class Header(
        val level: Level,
        val source: ByteArray?,
        val numberAt: Int,
        val end: Int,
    )

    private fun readPackets(datagram: ByteArray, route: Route) {
        var start = 0
        while (start < datagram.size && closed == null) {
            // Anyone can send something broken, so that must not end the connection.
            val header = runCatching { headerAt(start, datagram) }.getOrNull() ?: return
            val packet = datagram.copyOfRange(start, header.end)
            readPacket(header.level, packet, header.numberAt, header.source, route)
            start = header.end
        }
    }

    private fun headerAt(start: Int, datagram: ByteArray): Header? {
        val buffer = ByteBuffer.wrap(datagram, start, datagram.size - start).slice()
        val first = buffer.get()
        if (first >= 0) return Header(Level.Data, null, 1 + ID_BYTES, datagram.size)
        val level = levelOf(first)
        if (level == null || buffer.number(4) != VERSION) return null
        buffer.sized(1)
        val source = buffer.sized(1).array()
        if (source.size > LONGEST_ID) return null
        if (level == Level.Initial) buffer.bytes(buffer.variable().toInt())
        val length = buffer.variable()
        if (length > buffer.remaining()) return null
        val numberAt = buffer.position()
        return Header(level, source, numberAt, start + numberAt + length.toInt())
    }

    private fun levelOf(first: Byte) = when ((first.toInt() shr 4) and 3) {
        0 -> Level.Initial
        2 -> Level.Handshake
        else -> null
    }

    private fun readPacket(
        level: Level,
        packet: ByteArray,
        numberAt: Int,
        source: ByteArray?,
        route: Route,
    ) {
        if (packet.size < numberAt + NUMBER_BYTES + TAG_BYTES) return
        val space = spaceOf(level, packet) ?: return
        val shield = space.traffic.receiving
        if (shield == null) {
            // Its keys may only come with a packet that is still on its way.
            val isEarly = !tls.isDone && level != Level.Initial
            if (isEarly &&
                early.size < EARLY_PACKETS
            ) {
                early += Triple(level, packet, route)
            }
            return
        }
        val original = packet.copyOf()
        val length = shield.uncover(packet, numberAt)
        val end = ByteBuffer.wrap(packet, numberAt, length).slice().run {
            var value = 0L
            while (hasRemaining()) value = (value shl 8) or number(1).toLong()
            value
        }
        val number = wholeNumber(end, length, space.arrivals.highest)
        val header = packet.copyOf(numberAt + length)
        val content = packet.copyOfRange(numberAt + length, packet.size)
        val plain = if (level == Level.Data) {
            openData(space.path.id, number, header, content)
        } else {
            shield.open(number, header, content)
        }
        if (plain == null) return checkReset(original)
        if (!isClient && level == Level.Initial) answerOver(route)
        val isNewest = number > space.arrivals.highest
        if (!space.arrivals.add(number)) return
        arrived(space, source, route)
        val isTrying = readFrames(space, ByteBuffer.wrap(plain), route, packet.size)
        val mayMove = !isClient && level == Level.Data && isNewest && !isTrying
        if (mayMove) follow(space.path, route)
        readEarly()
    }

    /** The first way may only work in one direction, so the client chooses. */
    private fun answerOver(route: Route) {
        if (route in first.routes || first.routes.size >= FIRST_ROUTES) return
        first.routes += route
    }

    /**
     * A client may move, for example to another network. Anyone could have copied its
     * packet, so it has to answer there first.
     */
    private fun follow(path: Path, route: Route) {
        val isKnown = route in path.routes ||
            probes.any { it.path === path && it.route == route }
        if (isKnown || path.isAbandoned || probes.size >= ADDRESSES) return
        probes += Probe(route, path, now())
    }

    private fun spaceOf(level: Level, packet: ByteArray): Space? {
        if (level != Level.Data) return handshakes[level]
        val path = paths[packet[ID_BYTES].toLong() and 0xFF] ?: return null
        val isKnown = path.isOpen || path === first || (!isClient && path.otherId != null)
        return path.space.takeIf { isKnown && !path.isAbandoned }
    }

    private fun arrived(space: Space, source: ByteArray?, route: Route) {
        val path = space.path
        lastReceived = now()
        path.lastReceived = lastReceived
        if (!hasOtherId && source != null) {
            hasOtherId = true
            first.otherId = source
        }
        if (!isAddressValid && space.level == Level.Handshake) {
            isAddressValid = true
            forget(Level.Initial)
            path.take(route)
        }
        if (path === first && !isRouted) {
            isRouted = true
            path.take(route)
        }
        if (path.isOpen) return
        path.take(route)
        path.lastSent = now()
        probes += Probe(route, path, now())
    }

    private fun readEarly() {
        val ready = early.filter { (level) ->
            traffic.getValue(level).receiving != null
        }
        early.removeAll(ready)
        for ((level, packet, route) in ready) {
            val numberAt = headerAt(0, packet)?.numberAt ?: continue
            readPacket(level, packet, numberAt, null, route)
        }
    }

    private fun openData(
        path: Long,
        number: Long,
        header: ByteArray,
        content: ByteArray,
    ): ByteArray? {
        val shield = data.receiving ?: return null
        val packetPhase = (header[0].toInt() shr 2) and 1
        if (packetPhase == phase) return shield.open(number, header, content, path)
        lastReceiving?.open(number, header, content, path)?.let { return it }
        val plain = shield.next().open(number, header, content, path)
        if (plain != null) changeKeys()
        return plain
    }

    private fun changeKeys() {
        lastReceiving = data.receiving
        data.receiving = data.receiving?.next()
        data.sending = data.sending?.next()
        phase = 1 - phase
        sentWithKey = 0
    }

    /** The other device forgot this connection, for example because it started again. */
    private fun checkReset(packet: ByteArray) {
        val end = packet.takeLast(RESET_TOKEN_BYTES).toByteArray()
        if (paths.values.none { end.contentEquals(it.resetToken) }) return
        closed = ClosedException("reset")
    }

    /** Whether they only try a path. */
    private fun readFrames(
        space: Space,
        frames: ByteBuffer,
        route: Route,
        size: Int,
    ): Boolean {
        var asksForAnswer = false
        var isTrying = true
        while (frames.hasRemaining()) {
            val type = frames.variable().toInt()
            if (type !in QUIET) asksForAnswer = true
            if (type !in TRYING) isTrying = false
            if (space.level == Level.Data) {
                readFrame(space.path, type, frames, route, size)
            } else {
                readHandshakeFrame(space, type, frames)
            }
            if (closed != null) return isTrying
        }
        if (!asksForAnswer) return isTrying
        space.toAcknowledge++
        val delay = if (space.level == Level.Data) ACK_DELAY_MILLIS else 0.0
        space.acknowledgeAt = minOf(space.acknowledgeAt, now() + delay)
        return isTrying
    }

    private fun readHandshakeFrame(space: Space, type: Int, frames: ByteBuffer) {
        when (type) {
            0, 1 -> Unit
            2, 3 -> readAcknowledgement(space, frames, type == 3)
            6 -> readHandshake(space, frames)
            0x1c -> readClose(frames, isApplication = false)
            else -> throw ProtocolException("frame $type is too early")
        }
    }

    private fun readFrame(
        path: Path,
        type: Int,
        frames: ByteBuffer,
        route: Route,
        size: Int,
    ) {
        when (type) {
            0, 1 -> Unit

            2, 3 -> readAcknowledgement(first.space, frames, type == 3)

            4 -> {
                val stream = streamFor(frames.variable())
                frames.variable()
                val end = frames.variable()
                stream?.reset(end)
            }

            5 -> streamFor(frames.variable()).also { frames.variable() }?.stopSending()

            6 -> readHandshake(first.space, frames)

            7 -> frames.bytes(frames.variable().toInt())

            in 8..15 -> readStream(type, frames)

            16 -> sendLimit = maxOf(sendLimit, frames.variable())

            17 -> {
                val stream = streamFor(frames.variable())
                val limit = frames.variable()
                stream?.let { it.sendLimit = maxOf(it.sendLimit, limit) }
            }

            18 -> openLimit = maxOf(openLimit, frames.variable())

            19, 20, 22, 23, 25 -> frames.variable()

            21 -> repeat(2) { frames.variable() }

            24 -> readNewId(first, frames)

            CHALLENGE -> {
                // Whoever faked an address must not have much sent there.
                val answer = Answer(frames.bytes(CHALLENGE_BYTES), path, 3 * size)
                if (route in answers || answers.size < ADDRESSES) answers[route] = answer
            }

            ANSWER -> readAnswer(frames.bytes(CHALLENGE_BYTES), route)

            0x1c, 0x1d -> readClose(frames, type == 0x1d)

            0x1e -> confirm()

            PathFrame.OBSERVED, PathFrame.OBSERVED + 1 -> {
                frames.variable()
                observed = frames.address(type != PathFrame.OBSERVED)
            }

            else -> readPathFrame(type, frames)
        }
    }

    private fun readPathFrame(type: Int, frames: ByteBuffer) {
        ensure(isPunching, "unknown frame $type")
        val number = frames.variable()
        when (type) {
            PathFrame.ACKNOWLEDGE, PathFrame.ACKNOWLEDGE_MARKS -> {
                val hasMarks = type == PathFrame.ACKNOWLEDGE_MARKS
                readAcknowledgement(known(number).space, frames, hasMarks)
            }

            PathFrame.ABANDON -> {
                frames.variable()
                abandon(known(number))
            }

            PathFrame.NEW_ID -> readNewId(known(number), frames)

            PathFrame.HIGHEST_PATH -> {
                otherHighestPath = maxOf(otherHighestPath, number)
                issueIds()
            }

            PathFrame.BACKUP, PathFrame.AVAILABLE, PathFrame.RETIRE_ID,
            PathFrame.IDS_BLOCKED,
            -> frames.variable()

            PathFrame.PATHS_BLOCKED, PathFrame.REMOVE_ADDRESS ->
                if (type == PathFrame.REMOVE_ADDRESS) otherAddresses.remove(number)

            PathFrame.ADD_ADDRESS, PathFrame.ADD_ADDRESS + 1 ->
                readAddress(number, frames.address(type != PathFrame.ADD_ADDRESS))

            PathFrame.REACH_OUT, PathFrame.REACH_OUT + 1 ->
                readReachOut(number, frames.address(type != PathFrame.REACH_OUT))

            else -> throw ProtocolException("unknown frame $type")
        }
    }

    private fun known(path: Long): Path {
        ensure(path <= ownHighestPath, "unknown path")
        return pathOf(path)
    }

    private fun confirm() {
        isConfirmed = true
        forget(Level.Initial)
        forget(Level.Handshake)
        first.unanswered = 0
    }

    private fun forget(level: Level) {
        handshakes.getValue(level).forget()
    }

    private fun readClose(frames: ByteBuffer, isApplication: Boolean) {
        frames.variable()
        if (!isApplication) frames.variable()
        val reason = frames.bytes(frames.variable().toInt()).decodeToString()
        closed = ClosedException(reason.ifEmpty { "closed" })
    }

    private fun readHandshake(space: Space, frames: ByteBuffer) {
        val offset = frames.variable()
        val bytes = frames.bytes(frames.variable().toInt())
        val end = offset + bytes.size
        val handshake = space.traffic.handshake
        ensure(end <= handshake.position + HANDSHAKE_WINDOW, "handshake too long")
        handshake.add(offset, bytes)
        val wasDone = tls.isDone
        while (true) tls.receive(space.level, handshake.next() ?: break)
        if (wasDone || !tls.isDone) return
        readParameters()
        if (isClient) return
        confirm()
        data.queue += byteArrayOf(0x1e)
    }

    private fun readNewId(path: Path, frames: ByteBuffer) {
        val number = frames.variable()
        val retired = frames.variable()
        ensure(retired <= number, "invalid connection ID")
        val id = frames.sized(1).array()
        val token = frames.bytes(RESET_TOKEN_BYTES)
        ensure(id.size in 1..LONGEST_ID, "invalid connection ID")
        if (path.isAbandoned) return
        val spares = path.spareIds
        if (number > path.otherIdNumber && number >= retired) {
            // This side asks for two at most, and more would only cost memory.
            ensure(spares.size < 8, "too many connection IDs")
            spares[number] = id to token
        }
        while (spares.isNotEmpty() && spares.firstKey() < retired) {
            retire(path, spares.pollFirstEntry()!!.key)
        }
        if (path.otherIdNumber >= retired) return
        val next = spares.pollFirstEntry() ?: throw ProtocolException("no connection ID")
        if (path.otherId != null) retire(path, path.otherIdNumber)
        path.otherIdNumber = next.key
        path.otherId = next.value.first
        path.resetToken = next.value.second
    }

    private fun retire(path: Path, number: Long) {
        ensure(retiring.take(now()), "too many connection IDs")
        val frame = when (path) {
            first -> Writer().number(25, 1)
            else -> Writer().variable(PathFrame.RETIRE_ID.toLong()).variable(path.id)
        }
        send(frame.variable(number))
    }

    // Paths

    private fun send(type: Int, vararg numbers: Long) {
        val frame = Writer().variable(type.toLong())
        numbers.forEach(frame::variable)
        send(frame)
    }

    /** The other side needs an ID for each path before it can use that. */
    private fun issueIds() {
        while (highestPathWithId < minOf(ownHighestPath, otherHighestPath)) {
            val path = ++highestPathWithId
            pathOf(path)
            val frame = Writer().variable(PathFrame.NEW_ID.toLong()).variable(path)
            frame.variable(0).variable(0)
            frame.sized(1) { bytes(ownId.copyOf(ID_BYTES - 1)).number(path.toInt(), 1) }
            send(frame.bytes(randomBytes(RESET_TOKEN_BYTES)))
        }
    }

    private fun abandon(path: Path) {
        if (path.isAbandoned) return
        val wasOpen = path.isOpen
        path.isAbandoned = true
        probes.removeAll { it.path === path }
        data.queue.addAll(0, path.space.takeSent())
        send(PathFrame.ABANDON, path.id, 0)
        if (wasOpen && paths.values.none { it.isOpen }) {
            closed = ClosedException("no way left")
        }
        if (ownHighestPath == LAST_PATH) return
        send(PathFrame.HIGHEST_PATH, ++ownHighestPath)
        issueIds()
    }

    private fun announce() {
        for (address in announced.keys - ownAddresses.toSet()) {
            send(PathFrame.REMOVE_ADDRESS, announced.remove(address)!!)
        }
        for (address in ownAddresses - announced.keys) {
            announced[address] = announcements
            send(addressFrame(PathFrame.ADD_ADDRESS, announcements++, address))
        }
    }

    private fun readAddress(number: Long, address: InetSocketAddress) {
        ensure(isClient, "only a server has addresses")
        if (!address.isReachable()) return
        if (number !in otherAddresses && otherAddresses.size >= ADDRESSES) return
        if (otherAddresses.put(number, address) != address) wantsRound = true
    }

    /** From now on the client tries to reach this device, and the other way round. */
    private fun readReachOut(number: Long, address: InetSocketAddress) {
        ensure(!isClient, "only a client reaches out")
        // Until the app asks for a direct way, the client may not learn where this is.
        if (ownAddresses.isEmpty() || number < round) return
        if (number > round) probes.removeAll { it.path == null }
        round = number
        if (!address.isReachable()) return
        val route = direct!!(address)
        if (probes.size >= ADDRESSES || probes.any { it.route == route }) return
        probes += Probe(route, null, now())
    }

    private fun startRound() {
        wantsRound = false
        if (paths.values.any { it.isOpen && it.isDirect }) return
        round++
        probes.clear()
        for (address in ownAddresses) {
            send(addressFrame(PathFrame.REACH_OUT, round, address))
        }
        otherAddresses.values.toSet()
            .mapTo(probes) { Probe(direct!!(it), null, now()) }
    }

    private fun sendProbes() {
        for (probe in probes.filter { it.at <= now() }) {
            if (!probing.take(now())) {
                probe.at = probing.next
                continue
            }
            if (probe.left > 0) {
                challenge(probe)
                continue
            }
            probes -= probe
            val path = probe.path ?: continue
            if (!path.isValid && probe.route in path.routes) abandon(path)
        }
    }

    private fun challenge(probe: Probe) {
        val token = randomBytes(CHALLENGE_BYTES)
        probe.next(now(), token)
        val frame = byteArrayOf(CHALLENGE.toByte()) + token
        val path = probe.path ?: active()
        // A new path must also be wide enough.
        val isNew = probe.path != null && !path.isValid
        val size = if (isNew) roomIn(path.space) else frame.size
        probe.route.send(seal(path.space, frame.copyOf(size)))
    }

    private fun sendAnswers() {
        val waiting = answers.toMap()
        answers.clear()
        for ((route, answer) in waiting) {
            val space = answer.path.space
            if (data.sending == null || answer.path.isAbandoned) continue
            val room = roomIn(space)
            val size = minOf(room, answer.most - (DATAGRAM_BYTES - room))
            val frame = byteArrayOf(ANSWER.toByte()) + answer.token
            route.send(seal(space, frame.copyOf(maxOf(size, frame.size))))
            probeBack(route)
        }
    }

    private fun probeBack(route: Route) {
        val hasDirect = paths.values.any { it.isOpen && it.isDirect }
        if (!isClient || !isPunching || hasDirect || route.address == null) return
        // It came through, so an answer probably also does.
        if (probes.size >= ADDRESSES) return
        val probe = probes.find { it.route == route }
            ?: Probe(route, null, now()).also(probes::add)
        probe.at = now()
    }

    private fun readAnswer(token: ByteArray, route: Route) {
        val probe =
            probes.find { it.route == route && it.sentAt(token) != null } ?: return
        val sentAt = probe.sentAt(token) ?: return
        probes -= probe
        if (probe.path == null) return openPath(probe.route)
        probe.path.isValid = true
        probe.path.take(route)
        // Without this, losing a new path would be noticed only after seconds.
        probe.path.measure(now() - sentAt, 0.0)
        if (route.address != null) probes.removeAll { it.path == null }
    }

    /** Only a client opens paths, or both would open the same one. */
    private fun openPath(route: Route) {
        val isNeeded = paths.values.none { it.isOpen && it.isDirect }
        if (!isClient || !isNeeded) return
        val path = paths.values.firstOrNull {
            !it.isOpen && !it.isAbandoned && it.otherId != null
        } ?: return
        path.take(route)
        path.lastReceived = now()
        path.lastSent = now()
        probes += Probe(route, path, now())
    }

    private fun readAcknowledgement(
        space: Space,
        frames: ByteBuffer,
        countsMarks: Boolean,
    ) {
        val path = space.path
        val highest = frames.variable()
        val delay = frames.variable()
        val more = frames.variable()
        ensure(highest < space.nextNumber, "acknowledges what was never sent")
        var top = highest
        var bottom = top - frames.variable()
        val newest = space.sent[highest]
        var acknowledged = 0
        for (index in 0..more) {
            ensure(bottom >= 0, "invalid acknowledgement")
            val range = space.sent.subMap(bottom, true, top, true)
            acknowledged += range.values.sumOf { it.size }
            range.clear()
            if (index == more) break
            top = bottom - frames.variable() - 2
            bottom = top - frames.variable()
        }
        if (countsMarks) repeat(3) { frames.variable() }
        space.highestAcknowledged = maxOf(space.highestAcknowledged, highest)
        if (acknowledged == 0) return
        if (newest != null) {
            val waited = minOf(ACK_DELAY_MILLIS, (delay shl delayExponent) / 1000.0)
            val isData = space.level == Level.Data
            path.measure(now() - newest.time, if (isData) waited else 0.0)
        }
        path.inFlight -= acknowledged
        path.unanswered = 0
        path.grow(acknowledged, newest?.time ?: 0.0)
        findLost(space)
    }

    private fun findLost(space: Space) {
        space.lostAt = Double.MAX_VALUE
        val patience = maxOf(1.125 * space.path.roundTrip, 1.0)
        val now = now()
        val lost = mutableListOf<Sent>()
        for ((number, packet) in space.sent.headMap(space.highestAcknowledged).toMap()) {
            val isOvertaken = number <= space.highestAcknowledged - REORDERED_PACKETS
            if (!isOvertaken && packet.time + patience > now) {
                space.lostAt = minOf(space.lostAt, packet.time + patience)
                continue
            }
            space.sent.remove(number)
            lost += packet
        }
        if (lost.isEmpty()) return
        space.path.inFlight -= lost.sumOf { it.size }
        space.traffic.queue.addAll(0, lost.flatMap { it.frames })
        space.path.shrink(lost.last().time, now)
    }

    // Streams

    private fun streamFor(id: Long): Stream? {
        ensure(id and 2 == 0L, "unknown kind of stream")
        val isOwn = (id and 1 == 0L) == isClient
        val number = id / 4
        streams[id]?.let { return it }
        if (isOwn) {
            ensure(number < opened, "stream was never opened")
            return null
        }
        ensure(number < acceptLimit, "too many streams")
        while (accepted <= number) {
            val next = 4 * accepted++ + (id and 1)
            val stream = Stream(this, next, firstStreamLimitOther)
            streams[next] = stream
            incoming += stream
        }
        return streams[id]
    }

    private fun readStream(type: Int, frames: ByteBuffer) {
        val stream = streamFor(frames.variable())
        val offset = if (type and 4 != 0) frames.variable() else 0
        val size = if (type and 2 != 0) frames.variable().toInt() else frames.remaining()
        val bytes = frames.bytes(size)
        val end = offset + bytes.size
        stream?.receive(offset, bytes, end.takeIf { type and 1 != 0 })
    }

    internal fun countReceived(bytes: Long) {
        receivedData += bytes
        ensure(receivedData <= receiveLimit, "too much data")
    }

    internal fun countConsumed(bytes: Long) {
        consumedData += bytes
        if (receiveLimit - consumedData > CONNECTION_WINDOW / 2) return
        receiveLimit = consumedData + CONNECTION_WINDOW
        send(Writer().number(16, 1).variable(receiveLimit))
    }

    internal fun send(frame: Writer) {
        data.queue += frame.toByteArray()
    }

    internal fun forget(stream: Stream) {
        if (streams.remove(stream.id) == null) return
        val isOwn = (stream.id and 1 == 0L) == isClient
        // Otherwise streams nobody has accepted yet could pile up without end.
        if (!isOwn && stream.isAccepted) allowAnother()
    }

    private fun allowAnother() {
        acceptLimit++
        send(Writer().number(18, 1).variable(acceptLimit))
    }

    // Sending

    private fun flush() {
        if (closed != null) return
        sendAnswers()
        if (roundAt() <= now() && rounds.take(now())) startRound()
        sendProbes()
        for (space in spaces()) {
            while (true) {
                if (space.traffic.sending == null || !isAllowed()) break
                val frames = framesFor(space) ?: break
                sendPacket(space, frames.first, frames.second)
            }
        }
    }

    private fun roundAt() =
        if (wantsRound && ownAddresses.isNotEmpty()) rounds.at else Double.MAX_VALUE

    /** Until a client has answered, it may be someone else whose address was faked. */
    private fun isAllowed() =
        isAddressValid || bytesSent + DATAGRAM_BYTES <= 3 * bytesReceived

    private fun roomIn(space: Space): Int {
        val header = if (space.level == Level.Data) 1 else 10 + ID_BYTES
        return DATAGRAM_BYTES - header - space.path.otherId!!.size - NUMBER_BYTES -
            TAG_BYTES
    }

    /** What the next packet holds, with its frames that must arrive, or null for none. */
    private fun framesFor(space: Space): Pair<ByteArray, List<ByteArray>>? {
        val path = space.path
        val isData = space.level == Level.Data
        val mayAdd = path.inFlight + DATAGRAM_BYTES <= path.window || path.pings > 0
        val isDue = space.toAcknowledge > 1 || now() >= space.acknowledgeAt
        // Other paths than the active one are only kept open.
        val isActive = !isData || path === active()
        val queue = space.traffic.queue
        val hasMore = when {
            !isActive -> path.pings > 0
            queue.isNotEmpty() -> true
            else -> isData && streams.values.any { it.canSend(sendLimit - sentData) }
        }
        if (!isDue && !(mayAdd && hasMore)) return null
        val packet = Writer()
        if (space.toAcknowledge > 0) {
            space.arrivals.writeTo(packet, 0, path.id.takeIf { path !== first })
        }
        space.toAcknowledge = 0
        space.acknowledgeAt = Double.MAX_VALUE
        val frames = mutableListOf<ByteArray>()
        if (!mayAdd || !hasMore) return packet.toByteArray() to frames
        if (!isActive) return packet.bytes(PING).toByteArray() to listOf(PING)
        val room = roomIn(space)
        while (true) {
            val next = queue.firstOrNull() ?: break
            if (packet.size() > 0 && packet.size() + next.size > room) break
            frames += queue.removeFirst()
            packet.bytes(next)
        }
        if (isData) addStreams(packet, frames, room)
        return packet.toByteArray() to frames
    }

    private fun addStreams(packet: Writer, frames: MutableList<ByteArray>, room: Int) {
        for (stream in streams.values.toList()) {
            val allowed = sendLimit - sentData
            if (!stream.canSend(allowed)) continue
            val frame = stream.nextFrame(room - packet.size(), allowed) ?: return
            sentData += frame.second
            frames += frame.first
            packet.bytes(frame.first)
        }
    }

    private fun sendPacket(space: Space, content: ByteArray, frames: List<ByteArray>) {
        val number = space.nextNumber
        // The first packets are padded, so that no path is chosen that is too narrow.
        val isPadded = space.level == Level.Initial
        val datagram =
            seal(space, if (isPadded) content.copyOf(roomIn(space)) else content)
        if (frames.isNotEmpty()) {
            space.sent[number] = Sent(now(), datagram.size, frames)
            space.lastSent = now()
            space.path.inFlight += datagram.size
            if (space.path.pings > 0) space.path.pings--
        }
        if (isClient && isPadded) firstDatagram = datagram
        transmit(space.path, datagram)
        if (isClient && space.level == Level.Handshake) {
            forget(Level.Initial)
        }
    }

    private fun seal(space: Space, content: ByteArray): ByteArray {
        val isData = space.level == Level.Data
        val otherId = space.path.otherId!!
        if (isData && ++sentWithKey > PACKETS_PER_KEY) changeKeys()
        val number = space.nextNumber++
        val header = Writer()
        if (isData) {
            header.number(0x43 or (phase shl 2), 1).bytes(otherId)
        } else {
            header.number(if (space.level == Level.Initial) 0xC3 else 0xE3, 1)
            header.number(VERSION, 4).sized(1) {
                bytes(otherId)
            }.sized(1) { bytes(ownId) }
            if (space.level == Level.Initial) header.variable(0)
            val length = NUMBER_BYTES + content.size + TAG_BYTES
            header.number(length or (1 shl 14), 2)
        }
        header.number(number.toInt(), NUMBER_BYTES)
        val shield = space.traffic.sending!!
        return shield.seal(number, header.toByteArray(), content, space.path.id)
    }

    private fun transmit(path: Path, datagram: ByteArray) {
        bytesSent += datagram.size * path.routes.size
        path.lastSent = now()
        path.routes.toList().forEach { it.send(datagram) }
    }

    // Time

    private fun probeDelay(space: Space): Double {
        val path = space.path
        val delay = if (space.level == Level.Data) ACK_DELAY_MILLIS else 0.0
        val wait = path.roundTrip + maxOf(4 * path.variation, 1.0) + delay
        return wait * (1 shl minOf(path.unanswered, 10))
    }

    private fun probeAt(space: Space): Double {
        if (space.traffic.sending == null) return Double.MAX_VALUE
        // Without this both sides could wait for each other during the handshake.
        val isWaiting = isClient && !isConfirmed && space.level != Level.Data
        if (space.sent.isEmpty() && !isWaiting) return Double.MAX_VALUE
        return (if (space.sent.isEmpty()) space.path.lastSent else space.lastSent) +
            probeDelay(space)
    }

    /** When a path that nothing arrives on is given up, if there is another one. */
    private fun idleAt(path: Path) = when {
        paths.values.count { it.isOpen } < 2 -> Double.MAX_VALUE
        path.isDirect -> path.lastReceived + PATH_IDLE_MILLIS
        else -> path.lastReceived + IDLE_MILLIS
    }

    private fun nextDeadline(): Double {
        if (!isAllowed()) return lastReceived + IDLE_MILLIS
        val times = spaces().flatMap {
            listOf(it.lostAt, it.acknowledgeAt, probeAt(it))
        } + probes.map { it.at } + roundAt()
        val open = paths.values.filter { it.isOpen && tls.isDone }
        val quiet = open.flatMap { listOf(it.lastUsed + KEEP_ALIVE_MILLIS, idleAt(it)) }
        return minOf(
            times.min(), quiet.minOrNull() ?: times.min(),
            lastReceived + IDLE_MILLIS,
        )
    }

    private fun checkTimes() {
        val now = now()
        if (now >= lastReceived + IDLE_MILLIS) {
            closed = ClosedException("timeout")
            return
        }
        for (space in spaces()) {
            if (now >= space.lostAt) findLost(space)
            if (now >= probeAt(space)) probe(space)
        }
        if (!tls.isDone) return
        for (path in paths.values.filter { it.isOpen }) {
            if (now >= idleAt(path)) abandon(path)
            if (now < path.lastUsed + KEEP_ALIVE_MILLIS) continue
            path.pings = maxOf(path.pings, 1)
            if (path === active()) data.queue += PING
        }
    }

    /** Asks whether anything arrives by sending the oldest again. */
    private fun probe(space: Space) {
        val path = space.path
        path.unanswered++
        path.pings = 2
        space.lastSent = now()
        val queue = space.traffic.queue
        if (space.level == Level.Data && path !== active()) {
            queue.addAll(0, space.takeSent())
            return
        }
        val oldest = space.sent.pollFirstEntry()?.value
        path.inFlight -= oldest?.size ?: 0
        queue.addAll(0, oldest?.frames ?: listOf(PING))
    }

    /** One of many conversations on a connection. */
    class Stream internal constructor(
        private val connection: Connection,
        internal val id: Long,
        internal var sendLimit: Long,
    ) {
        internal var isAccepted = false
        private var inbox = Assembler()
        private var highest = 0L
        private var size: Long? = null
        private var limit = STREAM_WINDOW
        private var isStopped = false
        private var isReset = false
        private val outbox = ArrayDeque<ByteBuffer>()
        private var waiting = 0
        private var sent = 0L
        private var isFinishing = false
        private var isFinished = false

        internal fun receive(offset: Long, bytes: ByteArray, end: Long?) {
            val last = offset + bytes.size
            ensure(last <= LARGEST_NUMBER && last <= limit, "too much data in a stream")
            val known = size
            ensure(known == null || last <= known, "more than the end of a stream")
            if (end != null) {
                ensure((known ?: end) == end && end >= highest, "a stream ends twice")
                size = end
            }
            if (last > highest) {
                val added = last - highest
                highest = last
                connection.countReceived(added)
                if (isStopped) connection.countConsumed(added)
            }
            if (!isStopped && !isReset) inbox.add(offset, bytes)
            forgetIfDone()
        }

        internal fun reset(end: Long) {
            // Counting it twice would let the other side send more and more.
            if (isReset) return
            receive(end, byteArrayOf(), end)
            if (!isStopped) connection.countConsumed(end - inbox.position)
            isReset = true
            inbox = Assembler()
            forgetIfDone()
        }

        /** The next bytes, or null at the end. */
        suspend fun read(most: Int): ByteArray? = connection.until {
            if (isReset || isStopped) throw ClosedException("stream was reset")
            val bytes = Writer()
            // One packet at a time would be too slow for the other side.
            while (bytes.size() < most) {
                bytes.bytes(inbox.next(most - bytes.size()) ?: break)
            }
            if (bytes.size() > 0) {
                consumed(bytes.size().toLong())
                return@until bytes.toByteArray()
            }
            byteArrayOf().takeIf { inbox.position == size }
        }.takeIf { it.isNotEmpty() }.also { connection.act { forgetIfDone() } }

        private fun consumed(bytes: Long) {
            connection.countConsumed(bytes)
            if (size != null || limit - inbox.position > STREAM_WINDOW / 2) return
            limit = inbox.position + STREAM_WINDOW
            connection.send(Writer().number(17, 1).variable(id).variable(limit))
        }

        suspend fun write(bytes: ByteArray) {
            for (start in bytes.indices step OUTBOX_BYTES) {
                val end = minOf(bytes.size, start + OUTBOX_BYTES)
                connection.until { true.takeIf { waiting < OUTBOX_BYTES || isFinished } }
                connection.act {
                    if (isFinished || isFinishing) throw ClosedException("stream is over")
                    outbox += ByteBuffer.wrap(bytes, start, end - start).slice()
                    waiting += end - start
                }
            }
        }

        /** Tells the other side that nothing more comes. */
        suspend fun finish() = connection.act { isFinishing = true }

        /** Tells the other side that nobody reads any more. */
        suspend fun stop() = connection.act {
            val isOver = isStopped || isReset || inbox.position == size
            if (isOver) return@act
            isStopped = true
            connection.countConsumed(highest - inbox.position)
            inbox = Assembler()
            connection.send(Writer().number(5, 1).variable(id).variable(0))
            forgetIfDone()
        }

        internal fun stopSending() {
            if (isFinished) return
            isFinished = true
            outbox.clear()
            waiting = 0
            val frame = Writer().number(4, 1).variable(id).variable(0)
            connection.send(frame.variable(sent))
            forgetIfDone()
        }

        internal fun canSend(allowed: Long): Boolean {
            if (isFinished) return false
            if (waiting == 0) return isFinishing
            return allowed > 0 && sent < sendLimit
        }

        /** A frame that fits into [room], and how much data it holds. */
        internal fun nextFrame(room: Int, allowed: Long): Pair<ByteArray, Int>? {
            val header = Writer().variable(id).variable(sent)
            val space = room - header.size() - 3
            if (space <= 0) return null
            val most = minOf(space.toLong(), waiting.toLong(), allowed, sendLimit - sent)
            val bytes = take(most.toInt())
            val isLast = isFinishing && waiting == 0
            val frame = Writer().number(if (isLast) 0x0F else 0x0E, 1)
            frame.bytes(header.toByteArray()).variable(bytes.size.toLong()).bytes(bytes)
            sent += bytes.size
            isFinished = isLast
            if (isLast) forgetIfDone()
            return frame.toByteArray() to bytes.size
        }

        private fun take(count: Int): ByteArray {
            val result = ByteBuffer.allocate(maxOf(count, 0))
            while (result.hasRemaining()) {
                val first = outbox.first()
                val part = ByteArray(minOf(first.remaining(), result.remaining()))
                first.get(part)
                result.put(part)
                if (!first.hasRemaining()) outbox.removeFirst()
            }
            waiting -= result.capacity()
            return result.array()
        }

        private fun forgetIfDone() {
            val isRead = isReset || inbox.position == size || (isStopped && size != null)
            if (isRead && isFinished) connection.forget(this)
        }
    }
}
