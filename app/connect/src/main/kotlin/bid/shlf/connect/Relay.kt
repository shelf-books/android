// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package bid.shlf.connect

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.util.Base64
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

private const val CONNECT_MILLIS = 10_000
private const val SILENCE_MILLIS = 45_000
private const val HTTPS = 443
private const val HEAD_LIMIT = 16 * 1024
private const val FRAME_LIMIT = 1 shl 20
private const val WAITING_FRAMES = 512
private const val CHALLENGE_BYTES = 16
private const val BINARY = 2
private const val CLOSE = 8
private const val PING = 9
private const val PONG = 10
private const val VERSION = "iroh-relay-v3"
private const val SIGNING = "iroh-relay handshake v3 challenge signature"

private object Frame {
    const val CHALLENGE = 0
    const val ANSWER = 1
    const val WELCOME = 2
    const val SEND = 4
    const val RECEIVE = 6
    const val RECEIVE_MANY = 7
    const val PING = 9
    const val PONG = 10
}

/** For what may fail because a connection is already gone, where nothing is left to do. */
internal inline fun unlessBroken(work: () -> Unit) {
    try {
        work()
    } catch (_: IOException) {
        return
    }
}

/** A server that passes datagrams on between devices that cannot reach each other. */
data class RelayServer(val host: String, val token: String? = null)

/** A connection to a relay of iroh. It cannot read what it passes on. */
internal class Relay private constructor(
    private val socket: SSLSocket,
    private val identity: Identity,
) {
    private val input = DataInputStream(BufferedInputStream(socket.inputStream))
    private val output = socket.outputStream
    private val outbox = Channel<ByteArray>(WAITING_FRAMES, BufferOverflow.DROP_OLDEST)

    @Volatile var lastUsed = System.nanoTime()
        private set
    lateinit var closed: Job
        private set

    /** Reaches [device] through this relay. */
    data class Path(val relay: Relay, val device: String) : Route {
        override fun send(datagram: ByteArray) {
            val frame = byteArrayOf(Frame.SEND.toByte()) + hexBytes(device) + 0 + datagram
            relay.lastUsed = System.nanoTime()
            relay.outbox.trySend(frame)
        }
    }

    fun close() {
        outbox.close()
        unlessBroken { socket.close() }
    }

    /** Passes on what arrives until the connection ends. */
    fun run(scope: CoroutineScope, receive: suspend (ByteArray, Path) -> Unit) {
        closed = scope.launch(Dispatchers.IO) {
            val writer = launch {
                unlessBroken { for (frame in outbox) write(BINARY, frame) }
                close()
            }
            unlessBroken {
                while (true) handle(ByteBuffer.wrap(readMessage()), receive)
            }
            close()
            writer.join()
        }
    }

    private suspend fun handle(
        frame: ByteBuffer,
        receive: suspend (ByteArray, Path) -> Unit,
    ) {
        val type = frame.number(1)
        if (type == Frame.PING) {
            outbox.trySend(byteArrayOf(Frame.PONG.toByte()) + frame.bytes(8))
        }
        if (type != Frame.RECEIVE && type != Frame.RECEIVE_MANY) return
        val path = Path(this, frame.bytes(KEY_BYTES).toHexString())
        frame.number(1)
        val size = if (type == Frame.RECEIVE_MANY) frame.number(2) else frame.remaining()
        lastUsed = System.nanoTime()
        while (size > 0 && frame.hasRemaining()) {
            receive(frame.bytes(minOf(size, frame.remaining())), path)
        }
    }

    // WebSocket, RFC 6455

    @Synchronized
    private fun write(type: Int, content: ByteArray) {
        val head = Writer().number(0x80 or type, 1)
        when {
            content.size < 126 -> head.number(0x80 or content.size, 1)
            content.size < 1 shl 16 -> head.number(0x80 or 126, 1).number(content.size, 2)
            else -> head.number(0x80 or 127, 1).number(0, 4).number(content.size, 4)
        }
        val mask = randomBytes(4)
        val masked = ByteArray(content.size) {
            (content[it].toInt() xor mask[it % 4].toInt()).toByte()
        }
        output.write(head.bytes(mask).bytes(masked).toByteArray())
        output.flush()
    }

    private fun readMessage(): ByteArray {
        val message = Writer()
        while (true) {
            val first = input.readUnsignedByte()
            val size = when (val short = input.readUnsignedByte() and 0x7F) {
                126 -> input.readUnsignedShort().toLong()
                127 -> input.readLong()
                else -> short.toLong()
            }
            ensure(size in 0..FRAME_LIMIT - message.size(), "relay sends too much")
            val content = ByteArray(size.toInt()).also(input::readFully)
            when (first and 0x0F) {
                CLOSE -> throw IOException("relay closed")

                PING -> write(PONG, content)

                PONG -> Unit

                else -> {
                    message.bytes(content)
                    if (first and 0x80 != 0) return message.toByteArray()
                }
            }
        }
    }

    private fun enter(server: RelayServer) {
        val key = Base64.getEncoder().encodeToString(randomBytes(16))
        val request = listOfNotNull(
            "GET /relay HTTP/1.1",
            "Host: ${server.host}",
            "Connection: Upgrade",
            "Upgrade: websocket",
            "Sec-WebSocket-Version: 13",
            "Sec-WebSocket-Key: $key",
            "Sec-WebSocket-Protocol: $VERSION",
            server.token?.let { "Authorization: Bearer $it" },
        )
        output.write(request.joinToString("\r\n", postfix = "\r\n\r\n").toByteArray())
        output.flush()
        val head = readHead().lines()
        ensure(head.first().split(' ').getOrNull(1) == "101", "relay refuses")
        prove("https://${server.host}/")
    }

    private fun readHead(): String {
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) {
            head.append(input.readUnsignedByte().toChar())
            ensure(head.length < HEAD_LIMIT, "relay sends too much")
        }
        return head.toString()
    }

    /** Signs the number of the relay, with its address so it can use that nowhere else. */
    private fun prove(address: String) {
        val frame = ByteBuffer.wrap(readMessage())
        ensure(frame.number(1) == Frame.CHALLENGE, "relay asks nothing")
        val challenge = frame.bytes(CHALLENGE_BYTES)
        val message = blake3Key(SIGNING, challenge + address.toByteArray())
        val signature = identity.sign(message)
        val answer = Writer().number(Frame.ANSWER, 1).bytes(identity.id)
        write(BINARY, answer.sized(1) { bytes(signature) }.toByteArray())
        val isWelcome = ByteBuffer.wrap(readMessage()).number(1) == Frame.WELCOME
        ensure(isWelcome, "relay refuses")
    }

    companion object {
        /** Blocks until the relay has let this device in. */
        fun open(server: RelayServer, identity: Identity): Relay {
            val plain = Socket()
            try {
                plain.connect(InetSocketAddress(server.host, HTTPS), CONNECT_MILLIS)
                plain.soTimeout = CONNECT_MILLIS
                plain.tcpNoDelay = true
                val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
                val socket = factory.createSocket(plain, server.host, HTTPS, true)
                // Without this Java accepts the certificate of any other server.
                (socket as SSLSocket).sslParameters = socket.sslParameters.apply {
                    endpointIdentificationAlgorithm = "HTTPS"
                }
                val relay = Relay(socket, identity)
                relay.enter(server)
                socket.soTimeout = SILENCE_MILLIS
                return relay
            } catch (error: Exception) {
                plain.close()
                throw error as? IOException ?: IOException(error)
            }
        }
    }
}
