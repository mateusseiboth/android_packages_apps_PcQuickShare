// SPDX-License-Identifier: Apache-2.0
package org.lineageos.pcquickshare.core

import android.content.Context
import android.os.Build
import android.provider.Settings
import java.security.SecureRandom
import org.lineageos.pcquickshare.protocol.DeviceType
import org.lineageos.pcquickshare.protocol.EndpointInfo

/**
 * This computer as other devices see it: a random 4-character endpoint id (new each time the app
 * starts, as Android does), the device name from Settings > About, and the laptop icon.
 */
class LocalEndpoint(val id: String, private val context: Context) {
    val name: String
        get() = Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME) ?: Build.MODEL

    val info: EndpointInfo
        get() = EndpointInfo(name, DeviceType.LAPTOP)

    companion object {
        private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
        private const val ID_LENGTH = 4
        private val RANDOM = SecureRandom()

        fun create(context: Context): LocalEndpoint = LocalEndpoint(buildId(), context.applicationContext)

        private fun buildId(): String = String(CharArray(ID_LENGTH) { ALPHABET[RANDOM.nextInt(ALPHABET.length)] })
    }
}
