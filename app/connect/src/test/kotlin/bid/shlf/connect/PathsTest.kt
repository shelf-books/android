// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package bid.shlf.connect

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

private const val PROTOCOL = "test/1"

class PathsTest {
    private val scope = CoroutineScope(Dispatchers.Default)
    private val loop = Dispatchers.Default.limitedParallelism(1)
    private val relayed = AtomicInteger()

    @Volatile private var isBlocked = false

    /** A device behind a router that only lets in answers. */
    private inner class Device(number: Int, val changesPorts: Boolean = false) {
        val local = InetSocketAddress("10.0.$number.2", 4000)
        val public = InetSocketAddress("192.0.2.$number", 5000)
        val asked = mutableSetOf<InetSocketAddress>()
        lateinit var connection: Connection
        lateinit var other: Device

        private fun seenBy(target: InetSocketAddress) = when {
            changesPorts -> InetSocketAddress(public.address, 6000 + target.port % 1000)
            else -> public
        }

        inner class Direct(override val address: InetSocketAddress) : Route {
            override fun send(datagram: ByteArray) {
                asked += address
                val source = seenBy(address)
                val isLetIn = address == other.public && source in other.asked
                if (isBlocked || !isLetIn) return
                scope.launch(loop) {
                    delay(2)
                    other.connection.receive(datagram, other.Direct(source))
                }
            }

            override fun equals(other: Any?) = other is Direct && other.address == address

            override fun hashCode() = address.hashCode()
        }

        inner class Relayed : Route {
            override fun send(datagram: ByteArray) {
                relayed.addAndGet(datagram.size)
                scope.launch(loop) {
                    delay(20)
                    other.receive(datagram)
                }
            }
        }

        val relay = Relayed()

        fun receive(datagram: ByteArray) {
            connection.receive(datagram, relay)
        }

        suspend fun punch() = connection.punch(listOf(local, public))
    }

    private suspend fun connected(one: Device, two: Device) {
        one.other = two
        two.other = one
        val key = Identity()
        one.connection = Connection(
            scope,
            loop,
            Identity(),
            key.id,
            setOf(PROTOCOL),
            direct = one::Direct,
        )
        two.connection = Connection(
            scope,
            loop,
            key,
            null,
            setOf(PROTOCOL),
            one.connection.firstDestination,
            direct = two::Direct,
        )
        one.connection.add(one.relay)
        one.connection.awaitReady()
        two.connection.awaitReady()
        one.punch()
        two.punch()
    }

    private suspend fun exchange(one: Connection, two: Connection, size: Int) {
        val question = Random(1).nextBytes(size)
        val asking = one.open()
        scope.launch {
            asking.write(question)
            asking.finish()
        }
        val answering = two.accept()
        var received = byteArrayOf()
        while (true) received += answering.read(1 shl 20) ?: break
        assertArrayEquals(question, received)
        answering.finish()
    }

    private suspend fun until(check: () -> Boolean) {
        while (!check()) delay(10)
    }

    private fun test(work: suspend CoroutineScope.() -> Unit) = runBlocking {
        withTimeout(8_000) { work() }
    }

    @After
    fun stop() = scope.cancel()

    @Test
    fun dataTakesTheDirectWayThroughBothRouters() = test {
        val one = Device(1)
        val two = Device(2)
        connected(one, two)
        until { one.connection.isDirect && two.connection.isDirect }
        val before = relayed.get()
        exchange(one.connection, two.connection, 500_000)
        exchange(two.connection, one.connection, 500_000)
        assertTrue(relayed.get() - before < 20_000)
    }

    @Test
    fun theRelayTakesOverWhenTheDirectWayIsLost() = test {
        val one = Device(1)
        val two = Device(2)
        connected(one, two)
        until { one.connection.isDirect && two.connection.isDirect }
        isBlocked = true
        exchange(one.connection, two.connection, 200_000)
        exchange(two.connection, one.connection, 200_000)
        assertFalse(one.connection.isDirect || two.connection.isDirect)
        isBlocked = false
        until { one.connection.isDirect && two.connection.isDirect }
    }

    @Test
    fun withoutADirectWayTheRelayIsEnough() = test {
        val one = Device(1, changesPorts = true)
        val two = Device(2, changesPorts = true)
        connected(one, two)
        exchange(one.connection, two.connection, 200_000)
        assertFalse(one.connection.isDirect || two.connection.isDirect)
    }
}
