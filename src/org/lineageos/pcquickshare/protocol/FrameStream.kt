// SPDX-License-Identifier: Apache-2.0
package org.lineageos.pcquickshare.protocol

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.Socket

/** What breaks a connection on our side: a frame the protocol does not allow. */
class ProtocolError(message: String) : IOException(message)

/**
 * One TCP connection, message by message: every message is prefixed with its length, 4 bytes big
 * endian. Messages over 5 MiB are refused (Android's own limit is lower).
 */
class FrameStream(private val socket: Socket) : Closeable {
    private val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
    private val output = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))
    private val writeLock = Any()

    fun read(): ByteArray {
        val length = input.readInt()
        if (length < 0 || length > MAX_FRAME_BYTES) throw ProtocolError("frame of $length bytes")
        return ByteArray(length).also(input::readFully)
    }

    fun write(message: ByteArray) =
        synchronized(writeLock) {
            output.writeInt(message.size)
            output.write(message)
            output.flush()
        }

    /** How long a read may wait before the connection counts as lost. */
    fun setReadTimeout(millis: Int) {
        socket.soTimeout = millis
    }

    override fun close() {
        runCatching { socket.close() }
    }

    companion object {
        const val MAX_FRAME_BYTES = 5 * 1024 * 1024
    }
}
