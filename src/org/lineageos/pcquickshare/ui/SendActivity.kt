// SPDX-License-Identifier: Apache-2.0
package org.lineageos.pcquickshare.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import org.lineageos.pcquickshare.QuickShare
import org.lineageos.pcquickshare.R
import org.lineageos.pcquickshare.core.Availability
import org.lineageos.pcquickshare.transfer.Failure
import org.lineageos.pcquickshare.transfer.OutboundSession
import org.lineageos.pcquickshare.transfer.TransferState
import org.lineageos.pcquickshare.transport.BleWake
import org.lineageos.pcquickshare.transport.LanBrowser
import org.lineageos.pcquickshare.transport.NearbyDevice
import org.lineageos.pcui.scroll.desktopScroll

/**
 * "Quick Share" in the share menu: looks for nearby devices while it is open (mDNS, plus the
 * Bluetooth advertisement that makes phones show up), sends to the one picked and shows the PIN,
 * the other person's answer and the progress. Closing it does not stop a transfer: its
 * notification goes on.
 */
class SendActivity : ComponentActivity() {
    private lateinit var shared: SharedItems
    private lateinit var browser: LanBrowser
    private lateinit var wake: BleWake
    private val devices = mutableStateMapOf<String, NearbyDevice>()
    private var session by mutableStateOf<OutboundSession?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        shared = SharedItems.fromIntent(intent)
        if (!Availability.isAllowed(this)) {
            closeWithMessage(R.string.use_google_quick_share)
            return
        }
        if (shared.isEmpty) {
            closeWithMessage(R.string.nothing_to_send)
            return
        }
        val executor = ContextCompat.getMainExecutor(this)
        browser =
            LanBrowser(
                this,
                QuickShare.endpoint.id,
                executor,
                onFound = { device -> devices[device.endpointId] = device },
                onLost = { endpointId -> devices.remove(endpointId) },
            )
        wake = BleWake(this)
        setContent { QuickShareTheme { SendScreen() } }
    }

    override fun onStart() {
        super.onStart()
        if (!::browser.isInitialized || session != null) return
        browser.start()
        wake.start()
    }

    override fun onStop() {
        stopLooking()
        super.onStop()
    }

    private fun stopLooking() {
        if (!::browser.isInitialized) return
        browser.stop()
        wake.stop()
    }

    private fun send(device: NearbyDevice) {
        stopLooking()
        val files = shared.openFiles(contentResolver)
        session = QuickShare.startOutgoing(device, files, shared.buildTexts())
    }

    private fun closeWithMessage(message: Int) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        finish()
    }

    @Composable
    private fun SendScreen() {
        Column(modifier = Modifier.padding(24.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineSmall)
            val current = session
            if (current == null) DeviceList() else Progress(current)
        }
    }

    @Composable
    private fun DeviceList() {
        Text(stringResource(R.string.looking_for_devices), style = MaterialTheme.typography.bodyMedium)
        val deviceList = rememberLazyListState()
        LazyColumn(Modifier.desktopScroll(deviceList), state = deviceList) {
            items(devices.values.sortedBy { it.name }, key = { it.endpointId }) { device ->
                Text(
                    device.name,
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.fillMaxWidth().clickable { send(device) }.padding(vertical = 12.dp),
                )
            }
        }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            TextButton(onClick = ::finish) { Text(stringResource(R.string.cancel)) }
        }
    }

    @Composable
    private fun Progress(current: OutboundSession) {
        val state by current.state.collectAsState()
        Text(describe(state, current.peerName), style = MaterialTheme.typography.bodyLarge)
        (state as? TransferState.Transferring)?.let { progress ->
            LinearProgressIndicator(
                progress = { progress.doneBytes.toFloat() / progress.totalBytes.coerceAtLeast(1) },
                modifier = Modifier.fillMaxWidth(),
            )
        }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
            if (!state.isFinal) TextButton(onClick = current::cancel) { Text(stringResource(R.string.cancel)) }
            TextButton(onClick = ::finish) { Text(stringResource(R.string.close)) }
        }
    }

    @Composable
    private fun describe(state: TransferState, peer: String): String =
        when (state) {
            is TransferState.Connecting -> stringResource(R.string.connecting_to, peer)
            is TransferState.AwaitingConsent -> stringResource(R.string.waiting_with_pin, peer, state.pin)
            is TransferState.Transferring -> stringResource(R.string.sending_to, peer)
            is TransferState.Finished -> stringResource(R.string.sent_to, peer)
            is TransferState.Failed -> stringResource(R.string.send_failed_reason, peer, stringResource(FAILURE_TEXTS.getValue(state.failure)))
        }

    companion object {
        private val FAILURE_TEXTS: Map<Failure, Int> =
            mapOf(
                Failure.DECLINED to R.string.failure_rejected,
                Failure.REJECTED to R.string.failure_rejected,
                Failure.NOT_ENOUGH_SPACE to R.string.failure_space,
                Failure.UNSUPPORTED to R.string.failure_unsupported,
                Failure.TIMED_OUT to R.string.failure_timeout,
                Failure.CANCELLED to R.string.failure_cancelled,
                Failure.CONNECTION_LOST to R.string.failure_connection,
            )

        /** The send window for files picked in Quick Share's own window. */
        fun buildIntent(context: Context, uris: List<Uri>): Intent =
            Intent(context, SendActivity::class.java)
                .setAction(Intent.ACTION_SEND_MULTIPLE)
                .setType("*/*")
                .putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
}
