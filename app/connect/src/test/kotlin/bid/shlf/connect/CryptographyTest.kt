// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package bid.shlf.connect

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.KeyAgreement

/** The keys of Java are the last bytes of their DER form. */
private const val RAW = 32

class CryptographyTest {
    private fun text(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }

    @Test
    fun keysAgreeWithThoseOfJava() = repeat(20) {
        val pair = KeyPairGenerator.getInstance("X25519").generateKeyPair()
        val secret = randomBytes(RAW)
        val public = Curve25519.publicOf(secret)
        val prefix = pair.public.encoded.dropLast(RAW).toByteArray()
        val other = KeyFactory.getInstance("X25519")
            .generatePublic(X509EncodedKeySpec(prefix + public))
        val shared = KeyAgreement.getInstance("X25519").run {
            init(pair.private)
            doPhase(other, true)
            generateSecret()
        }
        val known = pair.public.encoded.takeLast(RAW).toByteArray()
        assertArrayEquals(shared, Curve25519.shared(secret, known))
    }

    @Test
    fun signaturesAgreeWithThoseOfJava() = repeat(20) { round ->
        val pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val encoded = pair.private.encoded
        val identity = Identity(encoded.takeLast(RAW).toByteArray())
        assertArrayEquals(pair.public.encoded.takeLast(RAW).toByteArray(), identity.id)
        val message = randomBytes(round * 7)
        val signature = Signature.getInstance("Ed25519").run {
            initSign(
                KeyFactory.getInstance("Ed25519")
                    .generatePrivate(PKCS8EncodedKeySpec(encoded)),
            )
            update(message)
            sign()
        }
        assertArrayEquals(signature, identity.sign(message))
        assertTrue(isSigned(identity.id, message, signature))
        assertFalse(isSigned(identity.id, message + 1, signature))
        assertFalse(isSigned(randomBytes(RAW), message, signature))
        signature[round] = (signature[round].toInt() xor 4).toByte()
        assertFalse(isSigned(identity.id, message, signature))
    }

    @Test
    fun hashesAgreeWithThoseOfTheDesktop() {
        val abc = "ba80a53f981c4d0d6a2797b69f12f6e94c212f14685ac4b74b12bb6fdbffa2d1" +
            "7d87c5392aab792dc252d5de4533cc9518d38aa8dbf1925ab92386edd4009923"
        assertEquals(abc, text(blake2b("abc".toByteArray())))
        val tide = "tide".repeat(50).toByteArray()
        val short = "0f1343d141453db224d10058924172c50e0c34d9"
        assertEquals(short, text(blake2b(tide, 20)))
        val salt = "f8f023b982d66419a221acd841b14fe5d83960c6d4a94ecc933ecb8b072b86e5"
        assertEquals(salt, text(blake3Key("shelf 1", "salt".toByteArray())))
        val long = "fa5754b5ec85cc7c337e769c5620a55a79bf371839008b4885a5272881332a1a"
        assertEquals(long, text(blake3Key("shelf 1", tide)))
    }

    @Test
    fun passwordsGiveTheSameKeyAsOnTheDesktop() {
        val argon2 = Argon2id(blocks = 64 * 1024, passes = 3)
        val salt = "shelf pairing 1".toByteArray()
        val secret = argon2.hash("0123456789AB".toByteArray(), salt)
        val key = "d52d9f8986c10ea176e0dff39a68ca0b3210d868037201c80876674ca7d3f109"
        assertEquals(key, text(Identity(secret).id))
    }

    /** With such a key, a signature made without any secret fits many messages. */
    @Test
    fun weakKeysSignNothing() {
        val identity = ByteArray(RAW).also { it[0] = 1 }
        val signature = identity + ByteArray(RAW)
        assertFalse(isSigned(identity, byteArrayOf(1), signature))
        // The same point under another name: 1 more than the prime.
        val otherName = ByteArray(RAW) { -1 }.also {
            it[0] = 0xEE.toByte()
            it[RAW - 1] = 0x7F
        }
        assertFalse(isSigned(otherName, byteArrayOf(1), signature))
    }
}
