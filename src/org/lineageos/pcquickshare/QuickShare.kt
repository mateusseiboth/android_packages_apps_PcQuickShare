// SPDX-License-Identifier: Apache-2.0
package org.lineageos.pcquickshare

import android.app.Application
import android.content.Context
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.lineageos.pcquickshare.core.LocalEndpoint
import org.lineageos.pcquickshare.core.Notifier
import org.lineageos.pcquickshare.service.QuickShareService
import org.lineageos.pcquickshare.transfer.InboundSession
import org.lineageos.pcquickshare.transfer.OutboundSession
import org.lineageos.pcquickshare.transfer.OutgoingFile
import org.lineageos.pcquickshare.transfer.OutgoingText
import org.lineageos.pcquickshare.transfer.Session
import org.lineageos.pcquickshare.transport.NearbyDevice

class QuickShareApp : Application() {
    override fun onCreate() {
        super.onCreate()
        QuickShare.init(this)
        Notifier.createChannels(this)
    }
}

/**
 * The process-wide state: this computer's endpoint and the open transfers. Each transfer runs on
 * its own IO coroutine; every change of its state updates its notification, and the service stays
 * in the foreground while anything runs or this computer is visible.
 */
object QuickShare {
    /** More would only be someone flooding the port. */
    private const val MAX_INCOMING = 4

    lateinit var app: Context
        private set
    lateinit var endpoint: LocalEndpoint
        private set

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val ids = AtomicInteger(1)
    private val sessions = ConcurrentHashMap<Int, Session>()

    val activeCount: Int
        get() = sessions.size

    fun init(context: Context) {
        app = context.applicationContext
        endpoint = LocalEndpoint.create(app)
    }

    fun findSession(id: Int): Session? = sessions[id]

    fun startIncoming(socket: Socket) {
        if (sessions.values.count { it.isIncoming } >= MAX_INCOMING) {
            runCatching { socket.close() }
            return
        }
        val session = InboundSession(ids.getAndIncrement(), socket, app, scope, ::onChanged)
        track(session) { session.run() }
    }

    fun startOutgoing(device: NearbyDevice, files: List<OutgoingFile>, texts: List<OutgoingText>): OutboundSession {
        val session = OutboundSession(ids.getAndIncrement(), device, endpoint, files, texts, scope, ::onChanged)
        track(session) { session.run() }
        return session
    }

    private fun track(session: Session, body: () -> Unit) {
        sessions[session.id] = session
        QuickShareService.refresh(app)
        scope.launch {
            try {
                body()
            } finally {
                sessions.remove(session.id)
                QuickShareService.refresh(app)
            }
        }
    }

    private fun onChanged(session: Session) = Notifier.showSession(app, session, session.state.value)
}
