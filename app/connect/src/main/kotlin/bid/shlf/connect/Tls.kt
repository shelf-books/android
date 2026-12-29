// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package bid.shlf.connect

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.security.MessageDigest

private const val CLIENT_HELLO = 1
private const val SERVER_HELLO = 2
private const val SESSION_TICKET = 4
private const val ENCRYPTED_EXTENSIONS = 8
private const val CERTIFICATE = 11
private const val CERTIFICATE_REQUEST = 13
private const val CERTIFICATE_VERIFY = 15
private const val FINISHED = 20
private const val MESSAGE_HASH = 254

private const val SERVER_NAME = 0
private const val GROUPS = 10
private const val SIGNATURES = 13
private const val PROTOCOLS = 16
private const val CLIENT_KEY_TYPE = 19
private const val SERVER_KEY_TYPE = 20
private const val VERSIONS = 43
private const val KEY_SHARE = 51
private const val TRANSPORT = 57

private const val TLS12 = 0x0303
private const val TLS13 = 0x0304
private const val AES_128_GCM_SHA256 = 0x1301
private const val X25519 = 0x001d
private const val ED25519 = 0x0807
private const val RAW_KEY = 2

/** What servers with an ordinary certificate sign with. */
private val CERTIFICATE_SIGNATURES =
    listOf(0x0403, 0x0503, 0x0804, 0x0805, 0x0806, ED25519)
private const val HANDSHAKE_HEADER = 4
private const val MESSAGE_LIMIT = 16 * 1024
private const val PROOF_PADDING = 64

/** An Ed25519 key in DER form is always this and the 32 bytes of the key. */
private val DER_START = hexBytes("302a300506032b6570032100")

/** Instead of a random number in a hello, this asks for another one. */
private val RETRY = sha256("HelloRetryRequest".toByteArray())

enum class Level { Initial, Handshake, Data }

class ProtocolException(message: String) : IOException(message)

fun hexBytes(text: String) = text.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

fun sha256(bytes: ByteArray): ByteArray =
    MessageDigest.getInstance("SHA-256").digest(bytes)

internal class Writer : ByteArrayOutputStream() {
    fun number(value: Int, bytes: Int) = apply {
        for (shift in bytes - 1 downTo 0) write(value ushr (8 * shift))
    }

    fun bytes(bytes: ByteArray) = apply { write(bytes, 0, bytes.size) }

    /** What [content] writes, after its length. */
    fun sized(lengthBytes: Int, content: Writer.() -> Unit) = apply {
        val inner = Writer().apply(content).toByteArray()
        number(inner.size, lengthBytes).bytes(inner)
    }
}

internal fun ByteBuffer.number(bytes: Int): Int {
    if (remaining() < bytes) throw ProtocolException("cut off")
    var value = 0
    repeat(bytes) { value = (value shl 8) or (get().toInt() and 0xFF) }
    return value
}

internal fun ByteBuffer.bytes(count: Int): ByteArray {
    if (count !in 0..remaining()) throw ProtocolException("cut off")
    return ByteArray(count).also { get(it) }
}

internal fun ByteBuffer.sized(lengthBytes: Int): ByteBuffer =
    ByteBuffer.wrap(bytes(number(lengthBytes)))

private fun ByteBuffer.numbers(bytes: Int) = buildList {
    while (hasRemaining()) add(number(bytes))
}

/**
 * The handshake of TLS 1.3 as iroh does it: one cipher, no certificates, and both sides
 * prove an Ed25519 key. With [expected] this is the client, and the server must have it.
 *
 * With [host] it is a client of an ordinary server, whose certificate is NOT checked. That
 * is only for asking a relay which address it sees. A wrong answer costs nothing but the
 * direct way, as the other device still has to prove its key there.
 */
internal class Tls(
    private val identity: Identity,
    private val expected: ByteArray?,
    private val host: String?,
    private val protocols: Set<String>,
    private val parameters: ByteArray,
    private val send: (Level, ByteArray) -> Unit,
    private val install: (Level, sending: ByteArray, receiving: ByteArray) -> Unit,
) {
    private val isClient = expected != null || host != null
    private val secret = randomBytes(KEY_BYTES)
    private val transcript = ByteArrayOutputStream()
    private val waiting = Writer()
    private val steps = ArrayDeque<Triple<Level, Int, (ByteBuffer) -> Unit>>()
    private var master = byteArrayOf()
    private var clientSecret = byteArrayOf()
    private var serverSecret = byteArrayOf()
    private var clientData = byteArrayOf()
    private var serverData = byteArrayOf()
    lateinit var peer: ByteArray private set
    lateinit var peerParameters: ByteArray private set
    lateinit var protocol: String private set
    private var hasRetried = false
    val isDone get() = steps.isEmpty()

    init {
        if (isClient) {
            step(Level.Initial, SERVER_HELLO, ::readServerHello)
            step(Level.Handshake, ENCRYPTED_EXTENSIONS, ::readEncryptedExtensions)
            if (host == null) step(Level.Handshake, CERTIFICATE_REQUEST, ::readRequest)
        } else {
            step(Level.Initial, CLIENT_HELLO, ::readClientHello)
        }
        step(Level.Handshake, CERTIFICATE) { if (host == null) readKey(it) }
        step(Level.Handshake, CERTIFICATE_VERIFY) { if (host == null) readProof(it) }
        step(Level.Handshake, FINISHED, ::readFinished)
    }

    private fun step(level: Level, type: Int, read: (ByteBuffer) -> Unit) {
        steps += Triple(level, type, read)
    }

    fun start() = message(Level.Initial, CLIENT_HELLO) {
        number(TLS12, 2).bytes(randomBytes(KEY_BYTES)).number(0, 1)
        sized(2) { number(AES_128_GCM_SHA256, 2) }
        sized(1) { number(0, 1) }
        sized(2) {
            extension(VERSIONS) { sized(1) { number(TLS13, 2) } }
            extension(GROUPS) { sized(2) { number(X25519, 2) } }
            extension(KEY_SHARE) { sized(2) { keyShare() } }
            identification()
            extension(PROTOCOLS) {
                sized(2) {
                    protocols.forEach { sized(1) { bytes(it.toByteArray()) } }
                }
            }
            extension(TRANSPORT) { bytes(parameters) }
        }
    }

    private fun Writer.identification() {
        val signatures = if (host == null) listOf(ED25519) else CERTIFICATE_SIGNATURES
        extension(SIGNATURES) { sized(2) { signatures.forEach { number(it, 2) } } }
        if (host != null) {
            extension(SERVER_NAME) {
                sized(2) { number(0, 1).sized(2) { bytes(host.toByteArray()) } }
            }
            return
        }
        extension(CLIENT_KEY_TYPE) { sized(1) { number(RAW_KEY, 1) } }
        extension(SERVER_KEY_TYPE) { sized(1) { number(RAW_KEY, 1) } }
    }

    fun receive(level: Level, bytes: ByteArray) {
        waiting.bytes(bytes)
        val buffer = ByteBuffer.wrap(waiting.toByteArray())
        while (buffer.remaining() >= HANDSHAKE_HEADER) {
            buffer.mark()
            val type = buffer.number(1)
            val length = buffer.number(3)
            ensure(length <= MESSAGE_LIMIT, "message too long")
            if (buffer.remaining() < length) {
                buffer.reset()
                break
            }
            handle(level, type, buffer.bytes(length))
        }
        waiting.reset()
        waiting.bytes(buffer.bytes(buffer.remaining()))
    }

    private fun handle(level: Level, type: Int, body: ByteArray) {
        // A ticket would only make the next connection start faster.
        if (isDone && level == Level.Data && type == SESSION_TICKET) return
        val (expectedLevel, expectedType, read) =
            steps.firstOrNull() ?: throw ProtocolException("unexpected message")
        ensure(level == expectedLevel && type == expectedType, "unexpected message $type")
        // Proofs cover everything before them, hellos also themselves.
        val isHello = level == Level.Initial
        if (isHello) record(type, body)
        read(ByteBuffer.wrap(body))
        if (!isHello) record(type, body)
        // Only now, or a step that failed would count as done.
        steps.removeFirst()
        if (isDone) finish()
    }

    private fun record(type: Int, body: ByteArray) {
        transcript.write(Writer().number(type, 1).number(body.size, 3).toByteArray())
        transcript.write(body)
    }

    private fun hash() = sha256(transcript.toByteArray())

    private fun message(level: Level, type: Int, content: Writer.() -> Unit) {
        val body = Writer().apply(content).toByteArray()
        val message = Writer().number(type, 1).number(body.size, 3).bytes(body)
        transcript.write(message.toByteArray())
        send(level, message.toByteArray())
    }

    private fun Writer.extension(type: Int, content: Writer.() -> Unit) =
        number(type, 2).sized(2, content)

    private fun Writer.keyShare() =
        number(X25519, 2).sized(2) { bytes(Curve25519.publicOf(secret)) }

    private fun extensions(buffer: ByteBuffer): Map<Int, ByteBuffer> = buildMap {
        val list = buffer.sized(2)
        while (list.hasRemaining()) {
            val type = list.number(2)
            ensure(put(type, list.sized(2)) == null, "repeated extension")
        }
    }

    private fun Map<Int, ByteBuffer>.need(type: Int) =
        get(type) ?: throw ProtocolException("extension $type is missing")

    private fun readClientHello(hello: ByteBuffer) {
        hello.bytes(2 + KEY_BYTES)
        val session = hello.sized(1)
        ensure(!session.hasRemaining(), "session in QUIC")
        ensure(AES_128_GCM_SHA256 in hello.sized(2).numbers(2), "no common cipher")
        hello.sized(1)
        val extensions = extensions(hello)
        ensure(TLS13 in extensions.need(VERSIONS).sized(1).numbers(2), "not TLS 1.3")
        val signatures = extensions.need(SIGNATURES).sized(2).numbers(2)
        ensure(ED25519 in signatures, "no common signature")
        for (type in listOf(CLIENT_KEY_TYPE, SERVER_KEY_TYPE)) {
            ensure(RAW_KEY in extensions.need(type).sized(1).numbers(1), "wants names")
        }
        val offered = extensions.need(PROTOCOLS).sized(2)
        val names = buildList {
            while (offered.hasRemaining()) {
                add(offered.sized(1).let { it.bytes(it.remaining()) }.decodeToString())
            }
        }
        protocol = names.firstOrNull { it in protocols }
            ?: throw ProtocolException("no common protocol")
        peerParameters = extensions.need(TRANSPORT).let { it.bytes(it.remaining()) }
        val shares = extensions.need(KEY_SHARE).sized(2)
        var share: ByteArray? = null
        while (shares.hasRemaining()) {
            val group = shares.number(2)
            val key = shares.sized(2)
            if (group == X25519) share = key.bytes(key.remaining())
        }
        if (share != null) return answer(share)
        val groups = extensions.need(GROUPS).sized(2).numbers(2)
        ensure(X25519 in groups && !hasRetried, "no common key exchange")
        askForShare()
    }

    /** The client offered a key for another exchange, so it has to begin again. */
    private fun askForShare() {
        hasRetried = true
        val first = hash()
        transcript.reset()
        record(MESSAGE_HASH, first)
        message(Level.Initial, SERVER_HELLO) {
            number(TLS12, 2).bytes(RETRY).number(0, 1)
            number(AES_128_GCM_SHA256, 2).number(0, 1)
            sized(2) {
                extension(VERSIONS) { number(TLS13, 2) }
                extension(KEY_SHARE) { number(X25519, 2) }
            }
        }
        steps.add(1, steps.first())
    }

    private fun answer(share: ByteArray) {
        message(Level.Initial, SERVER_HELLO) {
            number(TLS12, 2).bytes(randomBytes(KEY_BYTES)).number(0, 1)
            number(AES_128_GCM_SHA256, 2).number(0, 1)
            sized(2) {
                extension(VERSIONS) { number(TLS13, 2) }
                extension(KEY_SHARE) { keyShare() }
            }
        }
        deriveHandshake(share)
        message(Level.Handshake, ENCRYPTED_EXTENSIONS) {
            sized(2) {
                extension(CLIENT_KEY_TYPE) { number(RAW_KEY, 1) }
                extension(SERVER_KEY_TYPE) { number(RAW_KEY, 1) }
                extension(PROTOCOLS) {
                    sized(2) { sized(1) { bytes(protocol.toByteArray()) } }
                }
                extension(TRANSPORT) { bytes(parameters) }
            }
        }
        message(Level.Handshake, CERTIFICATE_REQUEST) {
            number(0, 1)
            sized(2) { extension(SIGNATURES) { sized(2) { number(ED25519, 2) } } }
        }
        prove(serverSecret)
        deriveData()
    }

    private fun readServerHello(hello: ByteBuffer) {
        hello.bytes(2 + KEY_BYTES)
        ensure(!hello.sized(1).hasRemaining(), "session in QUIC")
        ensure(hello.number(2) == AES_128_GCM_SHA256, "no common cipher")
        hello.number(1)
        val extensions = extensions(hello)
        ensure(extensions.need(VERSIONS).number(2) == TLS13, "not TLS 1.3")
        val share = extensions.need(KEY_SHARE)
        ensure(share.number(2) == X25519, "no common key exchange")
        val key = share.sized(2)
        deriveHandshake(key.bytes(key.remaining()))
    }

    private fun readEncryptedExtensions(message: ByteBuffer) {
        val extensions = extensions(message)
        for (type in listOf(CLIENT_KEY_TYPE, SERVER_KEY_TYPE)) {
            if (host != null) break
            ensure(extensions.need(type).number(1) == RAW_KEY, "wants names")
        }
        val chosen = extensions.need(PROTOCOLS).sized(2).sized(1)
        protocol = chosen.bytes(chosen.remaining()).decodeToString()
        ensure(protocol in protocols, "no common protocol")
        peerParameters = extensions.need(TRANSPORT).let { it.bytes(it.remaining()) }
    }

    private fun readRequest(request: ByteBuffer) {
        ensure(!request.sized(1).hasRemaining(), "invalid request")
        val signatures = extensions(request).need(SIGNATURES).sized(2).numbers(2)
        ensure(ED25519 in signatures, "no common signature")
    }

    private fun readKey(message: ByteBuffer) {
        ensure(!message.sized(1).hasRemaining(), "invalid key")
        val entry = message.sized(3).sized(3)
        val key = entry.bytes(entry.remaining())
        val start = key.copyOf(DER_START.size)
        val id = key.drop(DER_START.size).toByteArray()
        ensure(start.contentEquals(DER_START) && id.size == KEY_BYTES, "invalid key")
        ensure(expected == null || expected.contentEquals(id), "another device answers")
        peer = id
    }

    private fun proofOf(side: String) = ByteArray(PROOF_PADDING) { ' '.code.toByte() } +
        "TLS 1.3, $side CertificateVerify".toByteArray() + 0 + hash()

    private fun readProof(message: ByteBuffer) {
        ensure(message.number(2) == ED25519, "no common signature")
        val signature = message.sized(2)
        val proof = proofOf(if (isClient) "server" else "client")
        val isValid = isSigned(peer, proof, signature.bytes(signature.remaining()))
        ensure(isValid, "invalid signature")
    }

    private fun finishedOf(secret: ByteArray) =
        hmac(expandLabel(secret, "finished"), hash())

    private fun readFinished(message: ByteBuffer) {
        val wanted = finishedOf(if (isClient) serverSecret else clientSecret)
        val given = message.bytes(message.remaining())
        ensure(MessageDigest.isEqual(wanted, given), "handshake was changed")
    }

    private fun prove(own: ByteArray) {
        if (host == null) proveKey()
        val finished = finishedOf(own)
        message(Level.Handshake, FINISHED) { bytes(finished) }
    }

    private fun proveKey() {
        message(Level.Handshake, CERTIFICATE) {
            number(0, 1).sized(3) {
                sized(3) { bytes(DER_START).bytes(identity.id) }.number(0, 2)
            }
        }
        val signature = identity.sign(proofOf(if (isClient) "client" else "server"))
        message(Level.Handshake, CERTIFICATE_VERIFY) {
            number(ED25519, 2).sized(2) { bytes(signature) }
        }
    }

    /** Data flows only once the other side has proven its key. */
    private fun finish() {
        if (!isClient) return install(Level.Data, serverData, clientData)
        deriveData()
        prove(clientSecret)
        install(Level.Data, clientData, serverData)
    }

    private fun deriveHandshake(share: ByteArray) {
        val nothing = sha256(byteArrayOf())
        val early = hmac(byteArrayOf(), ByteArray(HASH_BYTES))
        val shared = Curve25519.shared(secret, share)
        val handshake = hmac(expandLabel(early, "derived", nothing), shared)
        clientSecret = expandLabel(handshake, "c hs traffic", hash())
        serverSecret = expandLabel(handshake, "s hs traffic", hash())
        val derived = expandLabel(handshake, "derived", nothing)
        master = hmac(derived, ByteArray(HASH_BYTES))
        val (sending, receiving) = when {
            isClient -> clientSecret to serverSecret
            else -> serverSecret to clientSecret
        }
        install(Level.Handshake, sending, receiving)
    }

    private fun deriveData() {
        clientData = expandLabel(master, "c ap traffic", hash())
        serverData = expandLabel(master, "s ap traffic", hash())
    }
}

internal fun ensure(isMet: Boolean, problem: String) {
    if (!isMet) throw ProtocolException(problem)
}
