// SPDX-License-Identifier: Apache-2.0
package org.lineageos.pcquickshare.service

import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.IBinder
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.lineageos.pcquickshare.QuickShare
import org.lineageos.pcquickshare.core.Availability
import org.lineageos.pcquickshare.core.Notifier
import org.lineageos.pcquickshare.core.Visibility
import org.lineageos.pcquickshare.transport.LanAdvertiser

/**
 * Runs while this computer is visible or a transfer is open: a foreground service
 * (`connectedDevice`). While visible it keeps the TCP server and the mDNS service up and hides
 * this computer again when the 10 minutes end; transfers already accepted go on after that.
 */
class QuickShareService : Service() {
    private lateinit var advertiser: LanAdvertiser
    private var multicastLock: WifiManager.MulticastLock? = null
    private var expiry: Job? = null
    private var stopObserving: () -> Unit = {}

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val until = Visibility.visibleUntil(contentResolver)
        startForeground(Notifier.SERVICE_NOTIFICATION_ID, Notifier.buildServiceNotification(this, until), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        advertiser = LanAdvertiser(this, QuickShare.endpoint, QuickShare::startIncoming)
        stopObserving = Visibility.observe(contentResolver, ::update)
        multicastLock =
            getSystemService(WifiManager::class.java)?.createMulticastLock("pcquickshare")?.apply {
                setReferenceCounted(false)
                acquire()
            }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        update()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopObserving()
        expiry?.cancel()
        advertiser.stop()
        multicastLock?.release()
        super.onDestroy()
    }

    private fun update() {
        val isAllowed = Availability.isAllowed(this)
        val until = Visibility.visibleUntil(contentResolver)
        val isVisible = isAllowed && until > System.currentTimeMillis()
        expiry?.cancel()
        if (!isVisible) {
            advertiser.stop()
            stopWhenIdle()
            return
        }
        advertiser.start()
        expiry = QuickShare.scope.launch {
            delay(until - System.currentTimeMillis())
            Visibility.hide(contentResolver)
        }
        getSystemService(NotificationManager::class.java)
            .notify(Notifier.SERVICE_NOTIFICATION_ID, Notifier.buildServiceNotification(this, until))
    }

    private fun stopWhenIdle() {
        if (QuickShare.activeCount > 0) {
            getSystemService(NotificationManager::class.java)
                .notify(Notifier.SERVICE_NOTIFICATION_ID, Notifier.buildServiceNotification(this, 0L))
            return
        }
        stopSelf()
    }

    companion object {
        /** Starts, updates or stops the service after a change of visibility or of the transfers. */
        fun refresh(context: Context) {
            val intent = Intent(context, QuickShareService::class.java)
            val isNeeded = Visibility.isVisible(context.contentResolver) || QuickShare.activeCount > 0
            if (!isNeeded) {
                context.stopService(intent)
                return
            }
            context.startForegroundService(intent)
        }
    }
}
