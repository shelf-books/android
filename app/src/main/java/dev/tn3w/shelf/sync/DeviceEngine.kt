// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.sync

import bid.shlf.connect.Argon2id
import bid.shlf.connect.ClosedException
import bid.shlf.connect.Connection
import bid.shlf.connect.Endpoint
import bid.shlf.connect.Identity
import bid.shlf.connect.ProtocolException
import bid.shlf.connect.RelayServer
import bid.shlf.connect.hexBytes
import bid.shlf.connect.isSigned
import bid.shlf.connect.secureRandom
import dev.tn3w.shelf.data.Paired
import dev.tn3w.shelf.data.SyncChanges
import dev.tn3w.shelf.data.SyncDevice
import dev.tn3w.shelf.data.SyncEngine
import dev.tn3w.shelf.data.SyncError
import dev.tn3w.shelf.data.SyncException
import dev.tn3w.shelf.data.SyncItem
import dev.tn3w.shelf.data.SyncLibrary
import dev.tn3w.shelf.data.hashOf
import dev.tn3w.shelf.data.json
import dev.tn3w.shelf.data.pairingCodeIn
import dev.tn3w.shelf.data.runSuspendCatching
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap

internal const val SYNC_PROTOCOL = "shelf/sync/1"
internal const val PAIR_PROTOCOL = "shelf/pair/1"
private const val MESSAGE_LIMIT = 16 shl 20
private const val REQUEST_LIMIT = 1 shl 20
private const val PAIR_LIMIT = 64 shl 10
private const val FILE_LIMIT = 4L shl 30
private const val CHUNK = 64 shl 10
private const val CHANGES_PER_MESSAGE = 1000
private const val ANSWER_MILLIS = 20_000L
private const val SHORTEST_WAIT_MILLIS = 1_000L
private const val LONGEST_WAIT_MILLIS = 5 * 60_000L
private const val LASTING_NANOS = 60_000_000_000L
private const val NAME_LETTERS = 64
private const val CODE_LETTERS = 12
private const val ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
private const val VALID_MILLIS = 5 * 60_000L
private const val WRONG_ATTEMPTS = 10
private const val REFUSED = 1L
private val LIBRARY_ID = Regex("[0-9a-f-]{1,64}")
private val DEVICE_ID = Regex("[0-9a-f]{64}")

/** Those of iroh and one of Shelf. They only see who talks to whom and how much. */
val RELAYS = listOf("use1-1", "usw1-1", "euc1-1", "aps1-1")
    .map { RelayServer("$it.relay.n0.iroh.link") } + RelayServer("shlf.bid", "shelf")

@Serializable
private data class Request(
    val get: String,
    val library: String = "",
    val have: Have? = null,
    val sha256: String = "",
    /** Not zero by default, because the desktop needs it to be there. */
    val from: Long? = null,
)

@Serializable
private data class Changes(val changes: List<Stamped>)

@Serializable
private data class Size(val size: Long)

@Serializable
internal data class Hello(
    val id: String,
    val name: String,
    /** Shows that this device knows the code. Relays see the key it makes. */
    val proof: List<Int>? = null,
)

@Serializable
internal data class Libraries(@SerialName("libraries") val all: List<SyncLibrary>)

internal suspend inline fun <reified T> Connection.Stream.send(message: T) {
    val bytes = json.encodeToString(message).toByteArray()
    if (bytes.size > MESSAGE_LIMIT) throw IOException("message is too large")
    write(ByteBuffer.allocate(4).putInt(bytes.size).array() + bytes)
}

private suspend fun Connection.Stream.readFully(count: Int): ByteArray {
    val bytes = ByteBuffer.allocate(count)
    while (bytes.hasRemaining()) {
        bytes.put(read(bytes.remaining()) ?: throw ClosedException("cut off"))
    }
    return bytes.array()
}

internal suspend inline fun <reified T> Connection.Stream.next(limit: Int): T {
    val size = ByteBuffer.wrap(readFully(4)).int
    ensure(size in 0..limit, "message is too large")
    val text = readFully(size).decodeToString()
    return runCatching { json.decodeFromString<T>(text) }
        .getOrElse { throw ProtocolException("unknown message") }
}

internal fun ensure(isMet: Boolean, problem: String) {
    if (!isMet) throw ProtocolException(problem)
}

/**
 * Made from the code on both sides. Whoever sees its public half would have to try codes,
 * so each try costs memory and time.
 */
internal fun temporaryKey(code: String): Identity {
    val argon2 = Argon2id(blocks = 64 * 1024, passes = 3)
    return Identity(argon2.hash(code.toByteArray(), "shelf pairing 1".toByteArray()))
}

internal fun proofOf(id: ByteArray) = "shelf pairing 1 ${id.toHexString()}".toByteArray()

/**
 * Keeps libraries the same as on all paired devices, together with the desktop app.
 *
 * Each device opens a connection to each other one and asks through it. So two paired
 * devices have two connections, and neither has to know which one the other keeps.
 */
internal class DeviceEngine(
    private val directory: File,
    private val name: String,
    private val open: (Identity, Set<String>) -> Endpoint,
) : SyncEngine {
    private class Peer(var job: Job? = null) {
        @Volatile var connection: Connection? = null

        @Volatile var isClockOff = false
        val isConnected get() = connection?.isClosed == false
    }

    private class Session(val endpoint: Endpoint) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val peers = ConcurrentHashMap<String, Peer>()

        /** The connections others opened to this device. */
        val answering: MutableSet<Connection> = ConcurrentHashMap.newKeySet()
    }

    private val devices: Devices
    private val identity get() = devices.identity
    private val id: String
    private val stores = ConcurrentHashMap<String, Store>()

    /** What each device has of each library, so nothing goes back to where it was. */
    private val known = ConcurrentHashMap<Pair<String, String>, Have>()
    private val changed = MutableStateFlow(0L)

    /** Counts the reasons to try to connect again. */
    private val awake = MutableStateFlow(0L)

    @Volatile private var session: Session? = null

    init {
        directory.mkdirs()
        devices = Devices(directory.resolve("devices.json"))
        id = identity.id.toHexString()
    }

    private fun store(library: String): Store {
        // The id can come from another device and becomes the name of a file.
        if (!LIBRARY_ID.matches(library)) throw IOException("not an id: $library")
        return stores.computeIfAbsent(library) {
            Store(directory.resolve("$library.jsonl"), id)
        }
    }

    override suspend fun start() {
        if (session != null) return
        val started = Session(open(identity, setOf(SYNC_PROTOCOL)))
        session = started
        started.scope.launch { listen(started) }
        devices.list().forEach { stayConnected(it.id) }
    }

    override suspend fun stop() {
        val stopped = session ?: return
        session = null
        stopped.scope.cancel()
        stopped.endpoint.close()
    }

    override fun devices(): List<SyncDevice> = devices.list().map { device ->
        val peer = session?.peers?.get(device.id)
        val isConnected = peer?.isConnected == true
        device.copy(
            connected = isConnected,
            seen = if (isConnected) System.currentTimeMillis() else device.seen,
            clockOff = peer?.isClockOff == true,
        )
    }

    override fun remove(device: String) {
        devices.remove(device)
        val session = session ?: return
        session.peers.remove(device)?.job?.cancel()
        session.answering.filter { it.peer.toHexString() == device }
            .forEach { session.scope.launch { it.close(REFUSED, "refused") } }
    }

    override fun set(library: String, changes: List<SyncItem>) {
        if (devices.isReadOnly(library)) throw SyncException(SyncError.ReadOnly)
        store(library).set(changes)
        changed.update { it + 1 }
    }

    override suspend fun changes(library: String, after: Map<String, Long>): SyncChanges {
        val have = after + (id to Long.MAX_VALUE)
        val found = missing(library, have, Int.MAX_VALUE)
        val items = found.map { SyncItem(it.item, it.set) }
        return SyncChanges(items, have.advanced(found))
    }

    /** Waits until this device has changes that are not in [have]. */
    private suspend fun missing(library: String, have: Have, limit: Int): List<Stamped> {
        while (true) {
            val seen = changed.value
            val found = store(library).missing(have, limit)
            if (found.isNotEmpty()) return found
            changed.first { it != seen }
        }
    }

    // Pairing

    override suspend fun pair(code: String): Paired = withContext(Dispatchers.IO) {
        val letters = pairingCodeIn(code)?.substringAfterLast('#')?.substringBefore('&')
            ?: throw SyncException(SyncError.WrongCode)
        val key = temporaryKey(letters)
        val running = session?.endpoint
        val endpoint = running ?: open(identity, emptySet())
        try {
            join(endpoint, key)
        } finally {
            if (running == null) withContext(NonCancellable) { endpoint.close() }
        }
    }

    private suspend fun join(endpoint: Endpoint, key: Identity): Paired {
        val greeting = withTimeoutOrNull(ANSWER_MILLIS) {
            runSuspendCatching { greet(endpoint, key) }.getOrNull()
        }
        val (connection, stream, hello) =
            greeting ?: throw SyncException(SyncError.WrongCode)
        val libraries = try {
            stream.next<Libraries>(PAIR_LIMIT).all
        } catch (_: IOException) {
            // The other device waits until this one has its answer.
            connection.close()
            throw SyncException(SyncError.Refused)
        }
        libraries.forEach { store(it.id) }
        val computer = printable(hello.name)
        devices.add(hello.id, computer, libraries, isReceived = true)
        connection.close()
        stayConnected(hello.id)
        return Paired(computer, libraries)
    }

    private suspend fun greet(
        endpoint: Endpoint,
        key: Identity,
    ): Triple<Connection, Connection.Stream, Hello> {
        val connection = endpoint.connect(key.id, PAIR_PROTOCOL)
        try {
            val stream = connection.open()
            val proof = key.sign(proofOf(identity.id)).map { it.toInt() and 0xFF }
            stream.send(Hello(id, name, proof))
            val hello = stream.next<Hello>(PAIR_LIMIT)
            ensure(DEVICE_ID.matches(hello.id), "not an id")
            return Triple(connection, stream, hello)
        } catch (error: IOException) {
            connection.close()
            throw error
        }
    }

    private class Guest(
        val connection: Connection,
        val stream: Connection.Stream,
        val name: String,
    )

    override suspend fun offer(
        show: (String) -> Unit,
        choose: suspend (String) -> List<SyncLibrary>,
    ): String = withContext(Dispatchers.IO) {
        val code = List(CODE_LETTERS) { ALPHABET[secureRandom.nextInt(ALPHABET.length)] }
            .joinToString("")
        val key = temporaryKey(code)
        val endpoint = open(key, setOf(PAIR_PROTOCOL))
        try {
            show(code)
            val guest = withTimeoutOrNull(VALID_MILLIS) { waitForGuest(endpoint, key) }
                ?: throw SyncException(SyncError.WrongCode)
            welcome(guest, choose(guest.name))
            guest.name
        } finally {
            withContext(NonCancellable) { endpoint.close() }
        }
    }

    private suspend fun waitForGuest(endpoint: Endpoint, key: Identity): Guest? {
        repeat(WRONG_ATTEMPTS) {
            val connection = endpoint.accept()
            val guest = withTimeoutOrNull(ANSWER_MILLIS) {
                runSuspendCatching { greeted(connection, key) }.getOrNull()
            }
            if (guest != null) return guest
            connection.close()
        }
        return null
    }

    private suspend fun greeted(connection: Connection, key: Identity): Guest {
        val stream = connection.accept()
        val hello = stream.next<Hello>(PAIR_LIMIT)
        val proof = hello.proof.orEmpty().map(Int::toByte).toByteArray()
        // Relays and the local network see the temporary key, so being able to connect to
        // it shows nothing.
        val knowsCode = isSigned(key.id, proofOf(connection.peer), proof)
        ensure(knowsCode, "does not know the code")
        stream.send(Hello(id, name))
        return Guest(connection, stream, printable(hello.name))
    }

    private suspend fun welcome(guest: Guest, libraries: List<SyncLibrary>) {
        val device = guest.connection.peer.toHexString()
        if (libraries.isNotEmpty()) {
            devices.add(device, guest.name, libraries, isReceived = false)
            guest.stream.send(Libraries(libraries))
        }
        // Closing here could lose the answer, so the guest closes once it has it.
        guest.stream.finish()
        withTimeoutOrNull(ANSWER_MILLIS) { guest.connection.awaitClosed() }
        if (libraries.isEmpty()) throw SyncException(SyncError.Refused)
        stayConnected(device)
    }

    private fun printable(name: String) =
        name.filterNot(Char::isISOControl).take(NAME_LETTERS)

    // Asking others

    private fun stayConnected(device: String) {
        val session = session ?: return
        val peer = Peer()
        session.peers.put(device, peer)?.job?.cancel()
        peer.job = session.scope.launch { reconnect(session.endpoint, device, peer) }
    }

    private suspend fun reconnect(endpoint: Endpoint, device: String, peer: Peer) {
        var wait = SHORTEST_WAIT_MILLIS
        while (true) {
            val seen = awake.value
            val start = System.nanoTime()
            val error = runSuspendCatching { ask(endpoint, device, peer) }
                .exceptionOrNull()
            peer.isClockOff = (error as? SyncException)?.error == SyncError.ClockOff
            // A connection that never lasts would otherwise be tried every second.
            if (System.nanoTime() - start > LASTING_NANOS) wait = SHORTEST_WAIT_MILLIS
            val woken = withTimeoutOrNull(wait) {
                // Otherwise two devices that both fail would wake each other forever.
                if (error != null) awaitCancellation()
                awake.first { it != seen }
            }
            wait = when (woken) {
                null -> minOf(2 * wait, LONGEST_WAIT_MILLIS)
                else -> SHORTEST_WAIT_MILLIS
            }
        }
    }

    /**
     * Asks a device for its changes as long as the connection lasts. A device that is not
     * there is no error.
     */
    private suspend fun ask(endpoint: Endpoint, device: String, peer: Peer) {
        val connection = try {
            endpoint.connect(hexBytes(device), SYNC_PROTOCOL)
        } catch (_: IOException) {
            return
        }
        peer.connection = connection
        try {
            coroutineScope {
                for (library in devices.sources(device)) {
                    launch { pull(connection, device, library) }
                }
                connection.awaitClosed()
                coroutineContext.cancelChildren()
            }
        } catch (error: IOException) {
            if (!connection.isClosed) throw error
        } finally {
            withContext(NonCancellable) {
                connection.close()
                devices.saw(device)
            }
        }
    }

    private suspend fun pull(connection: Connection, device: String, library: String) {
        val stream = connection.open()
        stream.send(Request("changes", library, store(library).have()))
        while (true) {
            val received = stream.next<Changes>(MESSAGE_LIMIT).changes
            if (library !in devices.sources(device)) {
                throw SyncException(SyncError.Refused)
            }
            val readers = devices.readers(library)
            val changes = received.filter { it.device !in readers }
            store(library).merge(changes)
            known.compute(device to library) { _, have ->
                have.orEmpty().advanced(changes)
            }
            changed.update { it + 1 }
        }
    }

    // Answering others

    private suspend fun listen(session: Session) {
        while (true) {
            val connection = session.endpoint.accept()
            session.scope.launch {
                session.answering += connection
                runSuspendCatching { serve(session.endpoint, connection) }
                session.answering -= connection
            }
        }
    }

    private suspend fun serve(endpoint: Endpoint, connection: Connection) =
        coroutineScope {
            val device = connection.peer.toHexString()
            if (devices.isPaired(device)) {
                awake.update { it + 1 }
                endpoint.goDirect(connection)
            }
            while (devices.isPaired(device)) {
                val stream = connection.accept()
                launch {
                    runSuspendCatching { answer(device, stream) }
                    runSuspendCatching { stream.finish() }
                }
            }
            coroutineContext.cancelChildren()
            connection.close(REFUSED, "refused")
        }

    private suspend fun answer(device: String, stream: Connection.Stream) {
        val request = stream.next<Request>(REQUEST_LIMIT)
        when (request.get) {
            "changes" -> sendChanges(device, request, stream)
            "file" -> sendFile(device, request, stream)
        }
    }

    private suspend fun sendChanges(
        device: String,
        request: Request,
        stream: Connection.Stream,
    ) {
        val library = request.library
        var have = request.have ?: return
        if (library !in devices.libraries(device)) return
        val key = device to library
        known[key] = have
        while (true) {
            val found = missing(library, have, CHANGES_PER_MESSAGE)
            if (library !in devices.libraries(device)) return
            have = have.advanced(found)
            val new = found.filter { it.number > (known[key]?.get(it.device) ?: 0) }
            if (new.isNotEmpty()) stream.send(Changes(new))
        }
    }

    private suspend fun sendFile(
        device: String,
        request: Request,
        stream: Connection.Stream,
    ) {
        val file = devices.file(request.sha256) ?: return
        val mayGet = devices.libraries(device).any { store(it).hasFile(request.sha256) }
        if (!mayGet) return
        file.inputStream().use { input ->
            stream.send(Size(file.length()))
            input.channel.position(request.from ?: 0)
            val buffer = ByteArray(CHUNK)
            while (devices.isPaired(device)) {
                val count = input.read(buffer)
                if (count < 0) return
                stream.write(buffer.copyOf(count))
            }
        }
    }

    // Files

    override fun shareFile(file: File) = devices.addFile(hashOf(file), file.path)

    override suspend fun fetchFile(sha256: String, target: File) =
        withContext(Dispatchers.IO) {
            val part = File("${target.path}.part")
            val connections = session?.peers?.values.orEmpty()
                .filter { it.isConnected }.mapNotNull { it.connection }
            var problem = when {
                connections.isEmpty() -> SyncError.Offline
                else -> SyncError.NotFound
            }
            for (connection in connections) {
                try {
                    download(connection, sha256, part)
                    if (hashOf(part) == sha256) return@withContext rename(part, target)
                    part.delete()
                } catch (error: SyncException) {
                    if (error.error == SyncError.Offline) problem = error.error
                }
            }
            throw SyncException(problem)
        }

    private fun rename(part: File, target: File) {
        if (!part.renameTo(target)) throw IOException("cannot replace ${target.name}")
    }

    private suspend fun download(connection: Connection, sha256: String, part: File) {
        var done = part.length()
        val stream = offline { connection.open() }
        try {
            offline { stream.send(Request("file", sha256 = sha256, from = done)) }
            val size = runSuspendCatching { stream.next<Size>(CHUNK).size }.getOrElse {
                val isLost = connection.isClosed
                throw SyncException(
                    if (isLost) SyncError.Offline else SyncError.NotFound,
                )
            }
            if (size > FILE_LIMIT) throw SyncException(SyncError.NotFound)
            FileOutputStream(part, true).use { output ->
                while (done < size) {
                    val most = minOf(CHUNK.toLong(), size - done).toInt()
                    val bytes = offline { stream.read(most) }
                        ?: throw SyncException(SyncError.Offline)
                    output.write(bytes)
                    done += bytes.size
                }
                output.fd.sync()
            }
        } finally {
            withContext(NonCancellable) { runCatching { stream.stop() } }
        }
    }

    private suspend fun <T> offline(work: suspend () -> T) = try {
        work()
    } catch (_: IOException) {
        throw SyncException(SyncError.Offline)
    }
}
