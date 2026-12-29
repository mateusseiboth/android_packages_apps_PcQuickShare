// SPDX-License-Identifier: Apache-2.0
package org.lineageos.pcquickshare.transport

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread
import org.lineageos.pcquickshare.core.LocalEndpoint
import org.lineageos.pcquickshare.protocol.Base64Url
import org.lineageos.pcquickshare.protocol.ServiceName

/**
 * Makes this computer visible on the local network while it is visible: a TCP server on a free
 * port and its mDNS service (`_FC9F5ED42C8A._tcp`, the endpoint info in the TXT record `n`).
 * Stopping closes the port and withdraws the service; transfers already running go on.
 */
class LanAdvertiser(
    context: Context,
    private val endpoint: LocalEndpoint,
    private val onConnection: (Socket) -> Unit,
) {
    private val nsd = context.getSystemService(NsdManager::class.java)
    private var server: ServerSocket? = null
    private var registration: NsdManager.RegistrationListener? = null

    val isRunning: Boolean
        @Synchronized get() = server != null

    @Synchronized
    fun start() {
        if (server != null) return
        val socket = ServerSocket(0)
        server = socket
        thread(name = "PcQuickShare-accept", isDaemon = true) { acceptConnections(socket) }
        register(socket.localPort)
    }

    @Synchronized
    fun stop() {
        registration?.let { listener -> runCatching { nsd.unregisterService(listener) } }
        registration = null
        server?.let { socket -> runCatching { socket.close() } }
        server = null
    }

    private fun acceptConnections(socket: ServerSocket) {
        while (!socket.isClosed) {
            val client = runCatching { socket.accept() }.getOrNull() ?: return
            onConnection(client)
        }
    }

    private fun register(port: Int) {
        val info =
            NsdServiceInfo().apply {
                serviceName = ServiceName.build(endpoint.id)
                serviceType = ServiceName.TYPE
                setPort(port)
                setAttribute(ServiceName.TXT_ENDPOINT_INFO, Base64Url.encode(endpoint.info.encode()))
            }
        val listener =
            object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(serviceInfo: NsdServiceInfo) = Unit

                override fun onRegistrationFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) {
                    Log.w(TAG, "mDNS registration failed: $errorCode")
                }

                override fun onServiceUnregistered(serviceInfo: NsdServiceInfo?) = Unit

                override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) = Unit
            }
        runCatching { nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener) }
            .onSuccess { registration = listener }
            .onFailure { error -> Log.w(TAG, "mDNS registration refused: ${error.message}") }
    }

    private companion object {
        const val TAG = "PcQuickShare"
    }
}
