// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.data

import java.security.KeyStore
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/** Requests of `src/main/rust/src/http.rs`. The caller chooses the number of a call. */
internal object NativeHttp {
    init {
        System.loadLibrary("shelfsync")
        trust(systemCertificates())
    }

    private fun systemCertificates(): Array<ByteArray> {
        val factory =
            TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        factory.init(null as KeyStore?)
        return factory.trustManagers.filterIsInstance<X509TrustManager>()
            .flatMap { it.acceptedIssuers.toList() }
            .map { it.encoded }
            .toTypedArray()
    }

    @JvmStatic private external fun trust(certificates: Array<ByteArray>)

    @JvmStatic external fun send(call: Long, request: String, body: ByteArray?): String

    @JvmStatic
    external fun read(call: Long, buffer: ByteArray, offset: Int, length: Int): Int

    @JvmStatic external fun close(call: Long)
}
