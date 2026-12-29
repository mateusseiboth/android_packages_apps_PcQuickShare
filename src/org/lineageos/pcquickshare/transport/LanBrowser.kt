// SPDX-License-Identifier: Apache-2.0
package org.lineageos.pcquickshare.transport

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import java.net.InetAddress
import java.util.concurrent.Executor
import org.lineageos.pcquickshare.protocol.DeviceType
import org.lineageos.pcquickshare.protocol.EndpointInfo
import org.lineageos.pcquickshare.protocol.ServiceName

/** A visible Quick Share device on the local network. */
data class NearbyDevice(
    val endpointId: String,
    val name: String,
    val type: DeviceType,
    val addresses: List<InetAddress>,
    val port: Int,
)

/**
 * Finds visible devices: mDNS discovery of `_FC9F5ED42C8A._tcp`, then a service info callback per
 * service for its addresses, port and TXT record. Devices that hide their name (contacts only)
 * are left out: without a Google account there is no way to address them.
 */
class LanBrowser(
    context: Context,
    private val ownEndpointId: String,
    private val executor: Executor,
    private val onFound: (NearbyDevice) -> Unit,
    private val onLost: (String) -> Unit,
) {
    private val nsd = context.getSystemService(NsdManager::class.java)
    private var discovery: NsdManager.DiscoveryListener? = null
    private val callbacks = HashMap<String, NsdManager.ServiceInfoCallback>()

    @Synchronized
    fun start() {
        if (discovery != null) return
        val listener =
            object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(serviceType: String?) = Unit

                override fun onDiscoveryStopped(serviceType: String?) = Unit

                override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {
                    Log.w(TAG, "mDNS discovery failed: $errorCode")
                }

                override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) = Unit

                override fun onServiceFound(serviceInfo: NsdServiceInfo) = watch(serviceInfo)

                override fun onServiceLost(serviceInfo: NsdServiceInfo) = forget(serviceInfo.serviceName)
            }
        runCatching { nsd.discoverServices(ServiceName.TYPE, NsdManager.PROTOCOL_DNS_SD, listener) }
            .onSuccess { discovery = listener }
            .onFailure { error -> Log.w(TAG, "mDNS discovery refused: ${error.message}") }
    }

    @Synchronized
    fun stop() {
        discovery?.let { listener -> runCatching { nsd.stopServiceDiscovery(listener) } }
        discovery = null
        callbacks.values.forEach { callback -> runCatching { nsd.unregisterServiceInfoCallback(callback) } }
        callbacks.clear()
    }

    @Synchronized
    private fun watch(service: NsdServiceInfo) {
        val endpointId = ServiceName.parseEndpointId(service.serviceName) ?: return
        if (endpointId == ownEndpointId || callbacks.containsKey(service.serviceName)) return
        val callback =
            object : NsdManager.ServiceInfoCallback {
                override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                    Log.w(TAG, "mDNS resolve failed: $errorCode")
                }

                override fun onServiceUpdated(serviceInfo: NsdServiceInfo) {
                    buildDevice(endpointId, serviceInfo)?.let(onFound)
                }

                override fun onServiceLost() = onLost(endpointId)

                override fun onServiceInfoCallbackUnregistered() = Unit
            }
        runCatching { nsd.registerServiceInfoCallback(service, executor, callback) }
            .onSuccess { callbacks[service.serviceName] = callback }
    }

    @Synchronized
    private fun forget(serviceName: String) {
        callbacks.remove(serviceName)?.let { callback -> runCatching { nsd.unregisterServiceInfoCallback(callback) } }
        ServiceName.parseEndpointId(serviceName)?.let(onLost)
    }

    private fun buildDevice(endpointId: String, service: NsdServiceInfo): NearbyDevice? {
        val encoded = service.attributes[ServiceName.TXT_ENDPOINT_INFO] ?: return null
        val info = EndpointInfo.decodeBase64(String(encoded, Charsets.US_ASCII)) ?: return null
        val name = info.name ?: return null
        if (service.hostAddresses.isEmpty() || service.port <= 0) return null
        return NearbyDevice(endpointId, name, info.type, service.hostAddresses, service.port)
    }

    private companion object {
        const val TAG = "PcQuickShare"
    }
}
