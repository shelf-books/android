// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
}
