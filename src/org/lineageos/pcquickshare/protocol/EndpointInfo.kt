// SPDX-License-Identifier: Apache-2.0
package org.lineageos.pcquickshare.protocol

import java.security.SecureRandom
import java.util.Base64

/** The icon a Quick Share device shows for another one (3 bits of the endpoint info). */
enum class DeviceType(val code: Int) {
    UNKNOWN(0),
    PHONE(1),
    TABLET(2),
    LAPTOP(3),
    CAR(4),
    FOLDABLE(5),
    XR(6);

    companion object {
        private val BY_CODE = entries.associateBy { it.code }

        fun fromCode(code: Int): DeviceType = BY_CODE[code] ?: UNKNOWN
    }
}

/**
 * The endpoint info: what a device says about itself in its mDNS TXT record `n` and in its
 * connection request. Byte 0 is `version(3) | hidden(1) | type(3) | reserved(1)`, then 16 bytes
 * that only mean something with a Google account (random here), then the name with a 1-byte
 * length. A hidden device (contacts only) sends no name.
 */
data class EndpointInfo(val name: String?, val type: DeviceType) {
    val isHidden: Boolean
        get() = name == null

    fun encode(): ByteArray {
        val header = byteArrayOf(((type.code and 7) shl 1).toByte())
        val metadataKey = ByteArray(METADATA_KEY_LENGTH).also(RANDOM::nextBytes)
        val nameBytes = encodeName(name.orEmpty())
        return header + metadataKey + byteArrayOf(nameBytes.size.toByte()) + nameBytes
    }

    companion object {
        private const val METADATA_KEY_LENGTH = 16
        private const val NAME_OFFSET = 1 + METADATA_KEY_LENGTH
        private const val HIDDEN_BIT = 0x10
        // The base64 endpoint info must fit one mDNS TXT entry ("n=" + value, 255 bytes at most).
        private const val MAX_NAME_BYTES = 160
        private val RANDOM = SecureRandom()

        fun decode(data: ByteArray): EndpointInfo? {
            if (data.size < NAME_OFFSET) return null
            val header = data[0].toInt() and 0xFF
            val type = DeviceType.fromCode((header shr 1) and 7)
            if (header and HIDDEN_BIT != 0) return EndpointInfo(null, type)
            if (data.size <= NAME_OFFSET) return null
            val length = data[NAME_OFFSET].toInt() and 0xFF
            if (data.size < NAME_OFFSET + 1 + length) return null
            return EndpointInfo(String(data, NAME_OFFSET + 1, length, Charsets.UTF_8), type)
        }

        fun decodeBase64(text: String): EndpointInfo? = Base64Url.decode(text)?.let(::decode)

        /** The name in UTF-8, cut at a character boundary to fit the TXT record. */
        private fun encodeName(name: String): ByteArray {
            var cut = name
            while (cut.toByteArray(Charsets.UTF_8).size > MAX_NAME_BYTES) cut = cut.dropLast(1)
            return cut.toByteArray(Charsets.UTF_8)
        }
    }
}

/**
 * The mDNS service of a visible device: type `_FC9F5ED42C8A._tcp` (the start of
 * SHA256("NearbySharing")), and a name made of `0x23`, the 4-character endpoint id, the 3-byte
 * service id hash and two zero bytes, in URL-safe base64.
 */
object ServiceName {
    const val TYPE = "_FC9F5ED42C8A._tcp"
    const val TXT_ENDPOINT_INFO = "n"
    private const val PCP: Byte = 0x23
    private val SERVICE_ID_HASH = byteArrayOf(0xFC.toByte(), 0x9F.toByte(), 0x5E)
    private const val ENDPOINT_ID_LENGTH = 4
    private const val NAME_LENGTH = 1 + ENDPOINT_ID_LENGTH + 3 + 2

    fun build(endpointId: String): String =
        Base64Url.encode(byteArrayOf(PCP) + endpointId.toByteArray(Charsets.US_ASCII) + SERVICE_ID_HASH + byteArrayOf(0, 0))

    /** The endpoint id in a service name, or null when the name is not a Quick Share one. */
    fun parseEndpointId(name: String): String? {
        val bytes = Base64Url.decode(name) ?: return null
        if (bytes.size < NAME_LENGTH || bytes[0] != PCP) return null
        if (!bytes.copyOfRange(1 + ENDPOINT_ID_LENGTH, 1 + ENDPOINT_ID_LENGTH + 3).contentEquals(SERVICE_ID_HASH)) return null
        return String(bytes, 1, ENDPOINT_ID_LENGTH, Charsets.US_ASCII)
    }
}

/** URL-safe base64 without padding, the form every Quick Share field uses. */
object Base64Url {
    fun encode(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    fun decode(text: String): ByteArray? = runCatching { Base64.getUrlDecoder().decode(text.trim()) }.getOrNull()
}
