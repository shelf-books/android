// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class SyncEngineTest {
    @Test
    fun typedCodeIsReadForgivingly() {
        val typed = listOf("K7QM-2XRD-9HTA", " k7qm 2xrd 9hta ", "K7QM2XRD9HTA")
        assertEquals(List(3) { "K7QM2XRD9HTA" }, typed.map(::pairingCodeIn))
        assertEquals("0011110ABCDE", pairingCodeIn("oO-iIlL-0abcde"))
    }

    @Test
    fun codeOfAnotherLengthOrAlphabetIsRefused() {
        val wrong = listOf("", "K7QM-2XRD-9HT", "K7QM-2XRD-9HTAA", "K7QM-2XRD-9HTU")
        assertEquals(List(4) { null }, wrong.map(::pairingCodeIn))
        assertNull(pairingCodeIn("https://example.org/pair#K7QM2XRD9HTA"))
        assertNull(pairingCodeIn("content://books/K7QM2XRD9HTA"))
    }

    @Test
    fun linkIsReducedToItsCodeUnlessItNamesARelay() {
        val link = "https://app.shlf.bid/pair#k7qm-2xrd-9hta"
        assertEquals("K7QM2XRD9HTA", pairingCodeIn(link))
        val relay = "&relay=https://relay.example.org/a-b"
        val expected = "https://app.shlf.bid/pair#K7QM2XRD9HTA$relay"
        assertEquals(expected, pairingCodeIn(link + relay))
    }

    @Test
    fun wrongCodeIsAFixedWord() {
        val engine = FakeSyncEngine(FakeNetwork(), "phone")
        val failure = assertThrows(SyncException::class.java) {
            engine.pair("000000000000")
        }
        assertEquals(SyncError.WrongCode, failure.error)
        assertEquals(emptyList<SyncDevice>(), engine.devices())
        assertNull(SyncException("something new").error)
    }

    @Test
    fun pairedDevicesAreListedUntilTheyAreRemoved() {
        val engine = FakeSyncEngine(FakeNetwork(), "phone")
        assertEquals("Desk", engine.pair("K7QM2XRD9HTA").device)
        val computer = engine.devices().single()
        assertEquals("Desk", computer.name)
        engine.remove(computer.id)
        assertEquals(emptyList<SyncDevice>(), engine.devices())
    }

    @Test
    fun changesAreAskedForUntilNothingIsLeft() {
        val engine = SyncEngine { request ->
            val asked = Regex(""""pc":(\d+)""").find(request)?.groupValues?.get(1)
            val number = (asked?.toInt() ?: 0) + 1
            val fields = """{"item":"work:$number","fields":{"rating":$number}}"""
            val some = fields.takeIf { number <= 3 }.orEmpty()
            """{"ok":{"changes":[$some],"after":{"pc":${minOf(number, 3)}}}}"""
        }
        val all = engine.changes("home", emptyMap(), 1_000)
        assertEquals(listOf("work:1", "work:2", "work:3"), all.changes.map { it.item })
        assertEquals(mapOf("pc" to 3L), all.after)
    }
}
