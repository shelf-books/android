// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package bid.shlf.connect

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flatMapMerge
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentHashMap

private const val HANDSHAKE_MILLIS = 15_000L
private const val LINGER_MILLIS = 3_000L
private const val UNUSED_MILLIS = 60_000L
private const val FIRST_WAIT_MILLIS = 1_000L
private const val LONGEST_WAIT_MILLIS = 60_000L
private const val SOCKET_BYTES = 2 shl 20

/** More than any network passes on in one piece. */
internal const val LARGEST_DATAGRAM = 2048
private const val STRANGERS = 64
private const val STRANGERS_PER_ADDRESS = 8
private const val WAITING_CONNECTIONS = 64
private const val LONGEST_ID = 20
private const val WAITING_DATAGRAMS = 4096
private const val FIRST_PUNCH_MILLIS = 5_000L
private const val ASK_MILLIS = 3_000L
private const val ADDRESS_VALID_MILLIS = 10_000L
private const val ADDRESS_PORT = 7842
private const val ADDRESS_PROTOCOL = "/iroh-qad/0"
private const val LONG_ID_AT = 6
private const val BASE32 = "abcdefghijklmnopqrstuvwxyz234567"

/** Finds other devices in the local network and shows them this one. */
interface Neighbours {
    fun announce(name: String, port: Int)

    fun addressesOf(name: String): Flow<InetSocketAddress>

    fun close()

    object None : Neighbours {
        override fun announce(name: String, port: Int) = Unit

        override fun addressesOf(name: String) = emptyFlow<InetSocketAddress>()

        override fun close() = Unit
    }
}

/** The name of a device in the local network, as iroh writes it. */
internal fun localName(id: ByteArray): String {
    val bits = id.joinToString("") { (it.toInt() and 0xFF).toString(2).padStart(8, '0') }
    return bits.chunked(5).joinToString("") { "${BASE32[it.padEnd(5, '0').toInt(2)]}" }
}

/** Reaches other devices by their public key, and is reached by its own. */
class Endpoint(
    private val identity: Identity,
    private val protocols: Set<String>,
    private val relays: List<RelayServer>,
    private val neighbours: Neighbours = Neighbours.None,
) {
    /** Whatever a relay or another device sends, the app must go on. */
    private val survival =
        CoroutineExceptionHandler { _, error -> error.printStackTrace() }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + survival)
    private val loop = Dispatchers.Default.limitedParallelism(1)
    private val socket = DatagramSocket()
    private val connections = mutableMapOf<String, Connection>()
    private val arrived = Channel<Pair<ByteArray, Route>>(WAITING_DATAGRAMS)
    private val incoming = Channel<Connection>(WAITING_CONNECTIONS)
    private val links = ConcurrentHashMap<RelayServer, Deferred<Relay>>()

    /** Those who have not proven their key yet, the oldest first, and where they are. */
    private val strangers = LinkedHashMap<Connection, Any>()
    private val asking = Mutex()
    private var seen: InetSocketAddress? = null
    private var seenAt = 0L
    val port get() = socket.localPort

    private inner class Direct(override val address: InetSocketAddress) : Route {
        override fun send(datagram: ByteArray) {
            // A full buffer or a network that just went away only loses this one.
            unlessBroken { socket.send(DatagramPacket(datagram, datagram.size, address)) }
        }

        override fun equals(other: Any?) = other is Direct && other.address == address

        override fun hashCode() = address.hashCode()
    }

    init {
        unlessBroken {
            socket.receiveBufferSize = SOCKET_BYTES
            socket.sendBufferSize = SOCKET_BYTES
            socket.broadcast = false
        }
        neighbours.announce(localName(identity.id), port)
        scope.launch(Dispatchers.IO) { listen() }
        scope.launch(loop) {
            for ((datagram, route) in arrived) receive(datagram, route)
        }
        if (relays.isNotEmpty()) scope.launch { stayAtHome() }
    }

    private suspend fun listen() {
        val packet = DatagramPacket(ByteArray(LARGEST_DATAGRAM), LARGEST_DATAGRAM)
        while (!socket.isClosed) {
            packet.length = LARGEST_DATAGRAM
            if (runCatching { socket.receive(packet) }.isFailure) {
                delay(100)
                continue
            }
            val route = Direct(packet.socketAddress as InetSocketAddress)
            // Waiting here would lose what arrives in the meantime.
            arrived.trySend(packet.data.copyOf(packet.length) to route)
        }
    }

    private suspend fun receive(datagram: ByteArray, route: Route) = withContext(loop) {
        val isLong = datagram.isNotEmpty() && datagram[0] < 0
        val start = if (isLong) LONG_ID_AT else 1
        val size = if (isLong) datagram.getOrNull(LONG_ID_AT - 1)?.toInt() else ID_BYTES
        if (size == null || size < 0 || datagram.size < start + size) return@withContext
        val id = datagram.copyOfRange(start, start + size)
        val known = connections[nameOf(id)]
        if (known != null) return@withContext known.receive(datagram, route)
        welcome(id, datagram, route)
    }

    private fun welcome(id: ByteArray, datagram: ByteArray, route: Route) {
        val isFirst = datagram[0].toInt() and 0xF0 == 0xC0 &&
            datagram.copyOfRange(1, LONG_ID_AT - 1).contentEquals(byteArrayOf(0, 0, 0, 1))
        val isValid = isFirst && datagram.size >= DATAGRAM_BYTES &&
            id.size in ID_BYTES..LONGEST_ID
        val place: Any = route.address?.address ?: route
        if (!isValid || protocols.isEmpty() || !hasRoomFor(place)) return
        val connection = Connection(
            scope, loop, identity, null, protocols, id, direct = ::Direct,
        )
        remember(connection, id)
        strangers[connection] = place
        scope.launch(loop) {
            val isReady = withTimeoutOrNull(HANDSHAKE_MILLIS) {
                runCatching { connection.awaitReady() }.isSuccess
            }
            strangers -= connection
            val isTaken = isReady == true && incoming.trySend(connection).isSuccess
            if (!isTaken) connection.close()
        }
        connection.receive(datagram, route)
    }

    /** Someone with faked addresses would otherwise lock out everyone else. */
    private fun hasRoomFor(place: Any): Boolean {
        if (strangers.values.count { it == place } >= STRANGERS_PER_ADDRESS) return false
        if (strangers.size < STRANGERS) return true
        val oldest = strangers.keys.find { !it.isAddressValid } ?: return false
        strangers -= oldest
        scope.launch(loop) { oldest.close() }
        return true
    }

    /** Connections write a path into the last byte. */
    private fun nameOf(id: ByteArray) = id.copyOf(ID_BYTES - 1).toHexString()

    private fun remember(connection: Connection, vararg others: ByteArray) {
        val names = (others.toList() + connection.ownId).map(::nameOf)
        names.forEach { connections[it] = connection }
        scope.launch(loop) {
            connection.awaitClosed()
            // The other side may have missed that it was closed.
            if (connection.isAddressValid) delay(LINGER_MILLIS)
            connections -= names.toSet()
        }
    }

    suspend fun accept(): Connection = incoming.receive()

    /** Tries the local network and all relays at once and starts with what answers first. */
    suspend fun connect(device: ByteArray, protocol: String): Connection {
        val connection = Connection(
            scope, loop, identity, device, setOf(protocol), direct = ::Direct,
        )
        withContext(loop) { remember(connection) }
        val search = scope.launch {
            launch {
                neighbours.addressesOf(localName(device)).collect { address ->
                    connection.add(Direct(address))
                }
            }
            for (server in relays) {
                launch {
                    val relay = runCatching { link(server) }.getOrNull() ?: return@launch
                    connection.add(Relay.Path(relay, device.toHexString()))
                }
            }
        }
        try {
            withTimeoutOrNull(HANDSHAKE_MILLIS) { connection.awaitReady() }
                ?: throw ClosedException("nobody answers")
            goDirect(connection)
            return connection
        } catch (error: IOException) {
            connection.close()
            throw error
        } finally {
            search.cancel()
        }
    }

    // Direct connections

    /**
     * Goes on until there is a direct way, also after that was lost. The other device
     * learns the addresses of this one, so accepted connections need the app to ask.
     */
    fun goDirect(connection: Connection) {
        scope.launch { stayDirect(connection) }
    }

    private suspend fun stayDirect(connection: Connection) = coroutineScope {
        val trying = launch {
            var wait = FIRST_PUNCH_MILLIS
            while (true) {
                if (!connection.isDirect) punch(connection)
                delay(wait)
                wait = when {
                    connection.isDirect -> FIRST_PUNCH_MILLIS
                    else -> minOf(2 * wait, LONGEST_WAIT_MILLIS)
                }
            }
        }
        connection.awaitClosed()
        trying.cancel()
    }

    private suspend fun punch(connection: Connection) {
        val local = localAddresses()
        connection.punch(local)
        // Asking a relay takes a moment, and often it is not needed.
        val public = publicAddress() ?: return
        if (public !in local) connection.punch(local + public)
    }

    private fun localAddresses() = runCatching {
        NetworkInterface.getNetworkInterfaces().asSequence()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.asSequence() }
            .filterNot { it.isLinkLocalAddress || it.isMulticastAddress }
            .map {
                InetSocketAddress(InetAddress.getByAddress(it.address), port)
            }.toList()
    }.getOrDefault(emptyList())

    /** The address the router of this network gave this device, as a relay sees it. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun publicAddress() = asking.withLock {
        val age = System.nanoTime() - seenAt
        if (seen != null && age < ADDRESS_VALID_MILLIS * 1_000_000) return@withLock seen
        // Some relays never answer this, so the first one that does is enough.
        seen = relays.asFlow().flatMapMerge { flow { emit(ask(it)) } }
            .firstOrNull { it != null }
        seenAt = System.nanoTime()
        seen
    }

    private suspend fun ask(server: RelayServer): InetSocketAddress? {
        val address = withContext(Dispatchers.IO) {
            runCatching {
                InetAddress.getAllByName(server.host).first { it is Inet4Address }
            }
                .getOrNull()
        } ?: return null
        val connection = Connection(
            scope, loop, identity, null, setOf(ADDRESS_PROTOCOL), host = server.host,
        )
        withContext(loop) { remember(connection) }
        connection.add(Direct(InetSocketAddress(address, ADDRESS_PORT)))
        return try {
            withTimeoutOrNull(ASK_MILLIS) { connection.until { connection.observed } }
        } catch (_: IOException) {
            null
        } finally {
            withContext(NonCancellable) { connection.close() }
        }
    }

    // Relays

    /** The connection to a relay, a new one if there is none. */
    private suspend fun link(server: RelayServer): Relay {
        val link = links.computeIfAbsent(server) {
            scope.async(Dispatchers.IO) { Relay.open(server, identity).also(::serve) }
        }
        return try {
            link.await().also { if (it.closed.isCompleted) throw IOException("closed") }
        } catch (error: IOException) {
            links.remove(server, link)
            throw error
        }
    }

    private fun serve(relay: Relay) = relay.run(scope) { datagram, path ->
        receive(datagram, path)
    }

    /** Others look for this device at every relay, so it is enough to be at one. */
    private suspend fun stayAtHome() {
        var wait = FIRST_WAIT_MILLIS
        while (true) {
            val home = nearest()
            val relay = home?.let { runCatching { link(it) }.getOrNull() }
            if (relay != null) wait = FIRST_WAIT_MILLIS
            while (relay?.closed?.isActive == true) {
                withTimeoutOrNull(UNUSED_MILLIS) { relay.closed.join() }
                closeUnused(home)
            }
            delay(wait)
            wait = minOf(2 * wait, LONGEST_WAIT_MILLIS)
        }
    }

    private suspend fun nearest(): RelayServer? {
        val first = CompletableDeferred<RelayServer?>()
        val tries = relays.map { server ->
            scope.async {
                runCatching { link(server) }.onSuccess { first.complete(server) }
            }
        }
        scope.launch {
            tries.forEach { it.await() }
            first.complete(null)
        }
        return first.await()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun closeUnused(home: RelayServer) {
        for ((server, link) in links) {
            if (server == home || !link.isCompleted) continue
            val relay = runCatching { link.getCompleted() }.getOrNull()
            val unused = System.nanoTime() - (relay?.lastUsed ?: 0)
            if (unused < UNUSED_MILLIS * 1_000_000) continue
            links.remove(server, link)
            relay?.close()
        }
    }

    suspend fun close() {
        withContext(loop) { connections.values.toSet().forEach { it.close() } }
        incoming.close()
        // What was just written still has to leave.
        delay(100)
        links.values.forEach { link ->
            runCatching { link.await() }.onSuccess { it.close() }
        }
        neighbours.close()
        socket.close()
        scope.cancel()
    }
}
