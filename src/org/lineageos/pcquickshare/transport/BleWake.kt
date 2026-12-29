// SPDX-License-Identifier: Apache-2.0
package org.lineageos.pcquickshare.transport

import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.os.ParcelUuid
import android.util.Log
import java.security.SecureRandom

/**
 * While this computer looks for devices to send to: the Bluetooth LE advertisement Quick Share
 * senders make (service data for UUID FE2C, `FC 12 8E 01 42`, nine zeros, ten random bytes).
 * Android phones only publish their mDNS service while they see it, and it is what makes them
 * show "A device nearby is sharing". Without Bluetooth, only devices already visible are found.
 */
class BleWake(context: Context) {
    private val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
    private var advertiser: BluetoothLeAdvertiser? = null

    private val callback =
        object : AdvertiseCallback() {
            override fun onStartFailure(errorCode: Int) {
                Log.w(TAG, "BLE advertisement failed: $errorCode")
            }
        }

    @Synchronized
    fun start() {
        if (advertiser != null) return
        val leAdvertiser = runCatching { adapter?.takeIf { it.isEnabled }?.bluetoothLeAdvertiser }.getOrNull() ?: return
        // Not connectable: no flags field, so the 24 bytes of service data fit a legacy advertisement.
        val settings =
            AdvertiseSettings.Builder()
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                .setConnectable(false)
                .build()
        val data =
            AdvertiseData.Builder()
                .setIncludeDeviceName(false)
                .setIncludeTxPowerLevel(false)
                .addServiceData(SERVICE_UUID, buildServiceData())
                .build()
        runCatching { leAdvertiser.startAdvertising(settings, data, callback) }
            .onSuccess { advertiser = leAdvertiser }
            .onFailure { error -> Log.w(TAG, "BLE advertisement refused: ${error.message}") }
    }

    @Synchronized
    fun stop() {
        advertiser?.let { runCatching { it.stopAdvertising(callback) } }
        advertiser = null
    }

    private fun buildServiceData(): ByteArray = PREFIX + ByteArray(ZEROS) + ByteArray(RANDOM_BYTES).also(RANDOM::nextBytes)

    private companion object {
        const val TAG = "PcQuickShare"
        val SERVICE_UUID: ParcelUuid = ParcelUuid.fromString("0000fe2c-0000-1000-8000-00805f9b34fb")
        val PREFIX = byteArrayOf(0xFC.toByte(), 0x12, 0x8E.toByte(), 0x01, 0x42)
        const val ZEROS = 9
        const val RANDOM_BYTES = 10
        val RANDOM = SecureRandom()
    }
}
