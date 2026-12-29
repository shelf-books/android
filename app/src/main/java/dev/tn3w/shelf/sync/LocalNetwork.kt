// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf.sync

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdManager.PROTOCOL_DNS_SD
import android.net.nsd.NsdServiceInfo
import android.util.Log
import bid.shlf.connect.Neighbours
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import java.net.InetSocketAddress

private const val SERVICE = "_shelf._udp"

/** Finds devices by mDNS. Without permission for it, the relays are still there. */
internal class LocalNetwork(context: Context) : Neighbours {
    private val manager = context.getSystemService(NsdManager::class.java)
    private var announced: NsdManager.RegistrationListener? = null

    private fun failed(what: String, code: Int) {
        Log.i("LocalNetwork", "Cannot $what: $code")
    }

    override fun announce(name: String, port: Int) {
        val service = NsdServiceInfo()
        service.serviceName = name
        service.serviceType = SERVICE
        service.port = port
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(service: NsdServiceInfo) = Unit

            override fun onServiceUnregistered(service: NsdServiceInfo) = Unit

            override fun onRegistrationFailed(service: NsdServiceInfo, code: Int) =
                failed("announce", code)

            override fun onUnregistrationFailed(service: NsdServiceInfo, code: Int) =
                failed("leave", code)
        }
        runCatching { manager.registerService(service, PROTOCOL_DNS_SD, listener) }
            .onSuccess { announced = listener }
    }

    override fun addressesOf(name: String) = callbackFlow {
        val listener = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(service: NsdServiceInfo) {
                if (service.serviceName.equals(name, ignoreCase = true)) {
                    resolve(service) { trySend(it) }
                }
            }

            override fun onServiceLost(service: NsdServiceInfo) = Unit

            override fun onDiscoveryStarted(type: String) = Unit

            override fun onDiscoveryStopped(type: String) = Unit

            override fun onStartDiscoveryFailed(type: String, code: Int) =
                failed("search", code)

            override fun onStopDiscoveryFailed(type: String, code: Int) =
                failed("stop searching", code)
        }
        val search = runCatching {
            manager.discoverServices(SERVICE, PROTOCOL_DNS_SD, listener)
        }
        awaitClose {
            if (search.isSuccess) runCatching { manager.stopServiceDiscovery(listener) }
        }
    }

    // Its replacement is only in Android 14 and newer.
    @Suppress("DEPRECATION")
    private fun resolve(service: NsdServiceInfo, found: (InetSocketAddress) -> Unit) {
        val listener = object : NsdManager.ResolveListener {
            override fun onServiceResolved(service: NsdServiceInfo) {
                service.host?.let { found(InetSocketAddress(it, service.port)) }
            }

            override fun onResolveFailed(service: NsdServiceInfo, code: Int) =
                failed("resolve", code)
        }
        runCatching { manager.resolveService(service, listener) }
    }

    override fun close() {
        announced?.let { runCatching { manager.unregisterService(it) } }
    }
}
