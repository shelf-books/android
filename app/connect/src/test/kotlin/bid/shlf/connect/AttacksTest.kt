// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package bid.shlf.connect

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.random.Random

private const val PROTOCOL = "test/1"
private const val CHALLENGE = 0x1a

/** What other devices, relays and strangers may send must not do any harm. */
class AttacksTest {
    private val scope = CoroutineScope(Dispatchers.Default)
    private val loop = Dispatchers.Default.limitedParallelism(1)
    private val key = Identity()
    private val toServer = Place(1) { datagram, place -> server.receive(datagram, place) }
    private val toClient = Place(2) { datagram, _ -> client.receive(datagram, toServer) }
    private val client = Connection(scope, loop, Identity(), key.id, setOf(PROTOCOL))
    private val server =
        Connection(scope, loop, key, null, setOf(PROTOCOL), client.firstDestination)

    /** Keeps what is sent there and passes it on. */
    private inner class Place(
        number: Int,
        private val arrive: (ByteArray, Route) -> Unit = { _, _ -> },
    ) : Route {
        override val address = InetSocketAddress("192.0.2.$number", 4000)
        val sent = CopyOnWriteArrayList<ByteArray>()

        @Volatile var isBlocked = false

        override fun send(datagram: ByteArray) {
            sent += datagram
            if (isBlocked) return
            scope.launch(loop) {
                delay(1)
                arrive(datagram, toClient)
            }
        }
    }

    private fun test(work: suspend CoroutineScope.() -> Unit) = runBlocking {
        withTimeout(8_000) { work() }
    }

    private suspend fun connect() {
        client.add(toServer)
        client.awaitReady()
        server.awaitReady()
        exchange()
    }

    private suspend fun exchange() {
        val asking = client.open()
        asking.write(byteArrayOf(1, 2, 3))
        asking.finish()
        val answering = server.accept()
        assertArrayEquals(byteArrayOf(1, 2, 3), answering.read(9))
        assertNull(answering.read(9))
        answering.finish()
        assertNull(asking.read(9))
    }

    /** Sends frames as they are, which this side would never do. */
    private suspend fun Connection.sendRaw(content: Writer.() -> Unit) =
        act { send(Writer().apply(content)) }

    @After
    fun stop() = scope.cancel()

    @Test
    fun manyChallengesGetOneSmallAnswer() = test {
        connect()
        delay(100)
        toClient.sent.clear()
        client.sendRaw { repeat(100) { number(CHALLENGE, 1).bytes(ByteArray(8)) } }
        delay(100)
        assertTrue(toClient.sent.size <= 3)
        toClient.sent.clear()
        client.sendRaw { number(CHALLENGE, 1).bytes(ByteArray(8)) }
        delay(100)
        assertTrue(toClient.sent.sumOf { it.size } < 300)
    }

    @Test
    fun brokenPacketsDoNotEndAConnection() = test {
        connect()
        val random = Random(5)
        val real = (toServer.sent + toClient.sent).toList()
        withContext(loop) {
            for (connection in listOf(client, server)) {
                for (size in 0..60) {
                    val short = random.nextBytes(size)
                    connection.receive(short, toServer)
                    connection.receive(real.last().copyOf(size), toServer)
                }
                repeat(3_000) {
                    val changed = real.random(random).copyOf()
                    changed[random.nextInt(changed.size)] = random.nextInt().toByte()
                    val cut = changed.copyOf(random.nextInt(changed.size) + 1)
                    connection.receive(if (it % 2 == 0) changed else cut, toServer)
                }
            }
        }
        assertFalse(client.isClosed || server.isClosed)
        exchange()
    }

    @Test
    fun aCopiedPacketDoesNotMoveTheConnection() = test {
        connect()
        toServer.isBlocked = true
        toServer.sent.clear()
        client.sendRaw { number(1, 1) }
        val copied = toServer.sent.first()
        toServer.isBlocked = false
        val attacker = Place(3)
        toClient.sent.clear()
        withContext(loop) { server.receive(copied, attacker) }
        server.sendRaw { bytes(ByteArray(1_000) { 1 }) }
        delay(100)
        assertTrue(toClient.sent.any { it.size > 1_000 })
        // Only the question whether it is the client.
        assertTrue(attacker.sent.all { it.size < 100 })
        exchange()
    }

    @Test
    fun aClientThatMovesIsFollowed() = test {
        connect()
        lateinit var moved: Place
        val back = Place(4) { datagram, _ -> client.receive(datagram, moved) }
        moved = Place(5) { datagram, _ -> server.receive(datagram, back) }
        toClient.isBlocked = true
        // As if a router had given the client another address.
        toServer.sent.clear()
        toServer.isBlocked = true
        client.sendRaw { number(1, 1) }
        toServer.sent.forEach(moved::send)
        delay(200)
        toClient.sent.clear()
        back.sent.clear()
        server.sendRaw { number(1, 1) }
        delay(100)
        assertTrue(back.sent.isNotEmpty() && toClient.sent.isEmpty())
    }

    @Test
    fun streamsNobodyAcceptedDoNotPileUp() = test {
        client.add(toServer)
        client.awaitReady()
        server.awaitReady()
        val opened = scope.launch {
            while (true) client.open().apply { finish() }.stop()
        }
        delay(500)
        opened.cancelAndJoin()
        var waiting = 0
        while (server.acceptOrNull() != null) waiting++
        assertTrue("$waiting streams", waiting in 1..200)
    }

    private suspend fun Connection.acceptOrNull() = withTimeoutOrNull(50) { accept() }

    @Test
    fun aStreamThatIsResetTwiceCountsOnce() = test {
        connect()
        // Each time this would allow the client to send 1000 bytes more.
        repeat(200) {
            client.sendRaw {
                repeat(100) { number(4, 1).variable(8).variable(0).variable(1000) }
            }
        }
        val before = server.receiveLimit
        exchange()
        assertEquals(before, server.receiveLimit)
        assertEquals(8L shl 20, server.receiveLimit)
    }

    @Test
    fun piecesAreKeptOnlyOnce() {
        val whole = Random(3).nextBytes(20_000)
        val random = Random(4)
        val assembler = Assembler()
        repeat(3_000) {
            val start = random.nextInt(whole.size)
            val end = minOf(whole.size, start + random.nextInt(300))
            assembler.add(start.toLong(), whole.copyOfRange(start, end))
        }
        assembler.add(0, whole)
        val result = Writer()
        while (true) result.bytes(assembler.next(700) ?: break)
        assertArrayEquals(whole, result.toByteArray())
    }

    @Test
    fun tooManyTinyPiecesAreRefused() {
        val assembler = Assembler()
        assertThrows(ProtocolException::class.java) {
            for (index in 1L..5_000) assembler.add(2 * index, byteArrayOf(1))
        }
    }

    @Test
    fun anEmptyRelayMessageIsOnlyAMistake() {
        assertThrows(ProtocolException::class.java) {
            ByteBuffer.wrap(byteArrayOf()).number(1)
        }
        assertThrows(ProtocolException::class.java) {
            ByteBuffer.wrap(byteArrayOf(1)).number(2)
        }
    }

    @Test
    fun onlyRealAddressesAreTried() {
        fun isTried(host: String, port: Int = 4000) =
            InetSocketAddress(InetAddress.getByName(host), port).isReachable()
        val real = listOf("192.168.0.7", "192.0.2.1", "2001:db8::1")
        real.forEach { assertTrue(it, isTried(it)) }
        assertFalse(isTried("192.0.2.1", port = 0))
        val local = listOf("127.0.0.1", "::1", "0.0.0.0", "::")
        val many = listOf("224.0.0.1", "ff02::1", "255.255.255.255")
        (local + many).forEach { assertFalse(it, isTried(it)) }
    }

    @Test
    fun aBudgetIsFilledEverySecond() {
        val budget = Budget(2)
        assertEquals(listOf(true, true, false), List(3) { budget.take(5.0) })
        assertEquals(1005.0, budget.at, 0.0)
        assertTrue(budget.take(1005.0))
    }

    @Test
    fun silentStrangersDoNotLockOutOthers() = test {
        val endpoint = Endpoint(key, setOf(PROTOCOL), emptyList())
        val here = InetAddress.getLoopbackAddress()
        val goal = InetSocketAddress(here, endpoint.port)
        // Each from another address, as if they were faked.
        val sockets = (1..100).map {
            DatagramSocket(InetSocketAddress(InetAddress.getByName("127.0.1.$it"), 0))
        }
        for (socket in sockets) {
            val hello = object : Route {
                override fun send(datagram: ByteArray) =
                    socket.send(DatagramPacket(datagram, datagram.size, goal))
            }
            Connection(scope, loop, Identity(), key.id, setOf(PROTOCOL)).add(hello)
        }
        delay(300)
        val neighbours = object : Neighbours by Neighbours.None {
            override fun addressesOf(name: String) = flowOf(goal)
        }
        val other = Endpoint(Identity(), emptySet(), emptyList(), neighbours)
        other.connect(key.id, PROTOCOL)
        endpoint.accept()
        sockets.forEach { it.close() }
        other.close()
        endpoint.close()
    }
}
