// SPDX-License-Identifier: Apache-2.0
package org.lineageos.pcquickshare.protocol

import com.google.security.cryptauth.lib.securegcm.ukey2.AlertException
import com.google.security.cryptauth.lib.securegcm.ukey2.D2DConnectionContextV1
import com.google.security.cryptauth.lib.securegcm.ukey2.D2DHandshakeContext
import kotlin.math.abs

/** The keys of one connection and the PIN both people see. */
class Handshake(val context: D2DConnectionContextV1, val pin: String)

/**
 * The UKEY2 key exchange (P256_SHA512, next protocol AES_256_CBC-HMAC_SHA256), with AOSP's own
 * implementation: beto-rust's UKEY2 through `ukey2_jni`. Three messages, each a whole
 * `Ukey2Message`: ClientInit, ServerInit, ClientFinished. A message it refuses is answered with
 * the alert UKEY2 prescribes before the connection closes.
 */
object Ukey2 {
    /** Quick Share derives its PIN from a 32-byte authentication string. */
    private const val AUTH_STRING_BYTES = 32

    /** The receiving side (server). */
    fun respond(stream: FrameStream): Handshake {
        val handshake = D2DHandshakeContext.forResponder()
        parseOrAlert(handshake, stream, stream.read())
        stream.write(handshake.nextHandshakeMessage)
        parseOrAlert(handshake, stream, stream.read())
        return finish(handshake)
    }

    /** The sending side (client). */
    fun initiate(stream: FrameStream): Handshake {
        val handshake = D2DHandshakeContext.forInitiator()
        stream.write(handshake.nextHandshakeMessage)
        parseOrAlert(handshake, stream, stream.read())
        stream.write(handshake.nextHandshakeMessage)
        return finish(handshake)
    }

    private fun parseOrAlert(handshake: D2DHandshakeContext, stream: FrameStream, message: ByteArray) {
        try {
            handshake.parseHandshakeMessage(message)
        } catch (alert: AlertException) {
            alert.alertMessageToSend?.let { runCatching { stream.write(it) } }
            throw ProtocolError("UKEY2 refused: ${alert.message}")
        }
    }

    private fun finish(handshake: D2DHandshakeContext): Handshake {
        if (!handshake.isHandshakeComplete) throw ProtocolError("UKEY2 not complete")
        val pin = Pin.fromAuthString(handshake.getVerificationString(AUTH_STRING_BYTES))
        return Handshake(handshake.toConnectionContext(), pin)
    }
}

/** Quick Share's 4-digit PIN from the UKEY2 authentication string (Chromium's algorithm). */
object Pin {
    private const val MODULO = 9973
    private const val MULTIPLIER = 31

    fun fromAuthString(auth: ByteArray): String {
        var hash = 0
        var multiplier = 1
        for (byte in auth) {
            hash = (hash + byte * multiplier) % MODULO
            multiplier = (multiplier * MULTIPLIER) % MODULO
        }
        return abs(hash).toString().padStart(4, '0')
    }
}
