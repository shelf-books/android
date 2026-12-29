// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package bid.shlf.connect

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import kotlin.random.Random

private const val PROTOCOL = "test/1"

class ConnectionTest {
    private val scope = CoroutineScope(Dispatchers.Default)
    private val loop = Dispatchers.Default.limitedParallelism(1)
    private val server = Identity()
    private val client = Identity()

    /** A network that loses, delays and changes some datagrams. */
    private inner class Wire(
        private val loss: Double = 0.0,
        private val damage: Double = 0.0,
        private val jitterMillis: Long = 0,
        expected: ByteArray = server.id,
    ) {
        private val random = Random(7)
        val one = Connection(scope, loop, client, expected, setOf(PROTOCOL))
        lateinit var other: Connection
        private val toOther: Route = route { datagram, back ->
            if (!::other.isInitialized) {
                val destination = datagram.copyOfRange(6, 6 + ID_BYTES)
                other =
                    Connection(scope, loop, server, null, setOf(PROTOCOL), destination)
            }
            other.receive(datagram, back)
        }
        private val toOne: Route = route { datagram, _ -> one.receive(datagram, toOther) }

        private fun route(arrive: (ByteArray, Route) -> Unit) = object : Route {
            override fun send(datagram: ByteArray) {
                if (random.nextDouble() < loss) return
                val copy = datagram.copyOf()
                if (random.nextDouble() < damage) copy[random.nextInt(copy.size)]++
                scope.launch(loop) {
                    delay(2 + random.nextLong(jitterMillis + 1))
                    arrive(copy, toOne)
                }
            }
        }

        suspend fun connect() = apply {
            one.add(toOther)
            one.awaitReady()
            other.awaitReady()
        }
    }

    @After
    fun stop() = scope.cancel()

    private fun test(work: suspend CoroutineScope.() -> Unit) = runBlocking {
        withTimeout(8_000) { work() }
    }

    private suspend fun Connection.Stream.all(): ByteArray {
        val bytes = ByteArrayOutputStream()
        while (true) bytes.write(read(1 shl 20) ?: return bytes.toByteArray())
    }

    private suspend fun exchange(wire: Wire, size: Int) {
        val question = Random(1).nextBytes(size)
        scope.launch {
            val stream = wire.other.accept()
            val bytes = stream.all()
            stream.write(bytes.reversedArray())
            stream.finish()
        }
        val stream = wire.one.open()
        stream.write(question)
        stream.finish()
        assertArrayEquals(question.reversedArray(), stream.all())
    }

    @Test
    fun bothSidesKnowEachOther() = test {
        val wire = Wire().connect()
        assertArrayEquals(server.id, wire.one.peer)
        assertArrayEquals(client.id, wire.other.peer)
        exchange(wire, 3)
        wire.one.close(3, "bye")
        wire.other.awaitClosed()
        val error = runCatching { wire.other.accept() }.exceptionOrNull()
        assertEquals("bye", error?.message)
    }

    @Test
    fun anotherKeyIsRefused() {
        assertThrows(ClosedException::class.java) {
            test { Wire(expected = Identity().id).connect() }
        }
    }

    @Test
    fun largeDataPassesEveryWindow() = test { exchange(Wire().connect(), 20 shl 20) }

    @Test
    fun badNetworksOnlySlowThingsDown() = test {
        val wire = Wire(loss = 0.1, damage = 0.02, jitterMillis = 5).connect()
        exchange(wire, 100_000)
    }

    @Test
    fun manyStreamsAreReused() = test {
        val wire = Wire().connect()
        repeat(30) {
            (1..10).map { async { wire.one.open() } }.awaitAll().forEach { ask ->
                ask.write(byteArrayOf(1))
                ask.finish()
                val answer = wire.other.accept()
                assertArrayEquals(byteArrayOf(1), answer.all())
                answer.finish()
                assertNull(ask.read(9))
            }
        }
    }

    @Test
    fun whoStopsReadingEndsTheStream() = test {
        val wire = Wire().connect()
        val stream = wire.one.open()
        stream.write(byteArrayOf(1))
        val answer = wire.other.accept()
        val writing =
            async { runCatching { while (true) answer.write(ByteArray(99_999)) } }
        assertEquals(10, stream.read(10)?.size)
        stream.stop()
        assertTrue(writing.await().exceptionOrNull() is ClosedException)
        exchange(wire, 3 shl 20)
    }
}
