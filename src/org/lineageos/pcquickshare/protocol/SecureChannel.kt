// SPDX-License-Identifier: Apache-2.0
package org.lineageos.pcquickshare.protocol

import android.util.Log
import com.google.android.gms.nearby.sharing.Protocol.Frame as ShareFrame
import com.google.location.nearby.connections.proto.OfflineWireFormatsProto.OfflineFrame
import com.google.location.nearby.connections.proto.OfflineWireFormatsProto.PayloadTransferFrame
import com.google.location.nearby.connections.proto.OfflineWireFormatsProto.PayloadTransferFrame.PayloadHeader
import com.google.location.nearby.connections.proto.OfflineWireFormatsProto.V1Frame
import com.google.security.cryptauth.lib.securegcm.ukey2.D2DConnectionContextV1
import java.io.ByteArrayOutputStream
import java.io.EOFException

/** What a session does with the frames that reach it through the channel. */
interface ChannelListener {
    /** A Nearby Share frame (a BYTES payload that is not a text attachment). */
    fun onShareFrame(frame: ShareFrame)

    /** A whole BYTES payload the session announced as an attachment (text, links). */
    fun onBytesAttachment(payloadId: Long, bytes: ByteArray)

    /** One chunk of a FILE payload. */
    fun onFileChunk(header: PayloadHeader, chunk: PayloadTransferFrame.PayloadChunk)

    /** The other side said goodbye or closed the connection. */
    fun onDisconnected()
}

/**
 * The encrypted part of a connection: every frame is an OfflineFrame inside a D2D message inside a
 * SecureMessage (AES-256-CBC and HMAC-SHA256, with sequence numbers), all done by the UKEY2
 * connection context. Above it, the payload layer: BYTES payloads are put back together (5 MiB at
 * most), FILE chunks go to the session as they come. Keep-alives are answered here.
 */
class SecureChannel(
    private val stream: FrameStream,
    private val context: D2DConnectionContextV1,
    private val listener: ChannelListener,
) {
    private val sendLock = Any()
    private val bytesPayloads = HashMap<Long, ByteArrayOutputStream>()
    private val attachmentIds = HashSet<Long>()

    @Volatile var isOpen = true
        private set

    /** Frame type -> what to do with it. Types not listed are logged and skipped. */
    private val handlers: Map<V1Frame.FrameType, (V1Frame) -> Unit> =
        mapOf(
            V1Frame.FrameType.PAYLOAD_TRANSFER to ::onPayloadTransfer,
            V1Frame.FrameType.KEEP_ALIVE to ::onKeepAlive,
            V1Frame.FrameType.DISCONNECTION to ::onDisconnection,
            V1Frame.FrameType.BANDWIDTH_UPGRADE_NEGOTIATION to ::onBandwidthUpgrade,
        )

    fun send(frame: OfflineFrame) =
        synchronized(sendLock) { stream.write(context.encodeMessageToPeer(frame.toByteArray(), null)) }

    fun sendShareFrame(frame: ShareFrame) = sendBytes(ShareFrames.randomPayloadId(), frame.toByteArray())

    /** A BYTES payload as Android sends one: the whole body, then an empty last chunk. */
    fun sendBytes(payloadId: Long, bytes: ByteArray) {
        val type = PayloadHeader.PayloadType.BYTES
        val size = bytes.size.toLong()
        send(OfflineFrames.buildPayloadChunk(type, payloadId, size, 0, bytes, 0))
        send(OfflineFrames.buildPayloadChunk(type, payloadId, size, size, ByteArray(0), OfflineFrames.LAST_CHUNK))
    }

    fun sendFileChunk(payloadId: Long, totalSize: Long, offset: Long, body: ByteArray, isLast: Boolean) {
        val flags = if (isLast) OfflineFrames.LAST_CHUNK else 0
        send(OfflineFrames.buildPayloadChunk(PayloadHeader.PayloadType.FILE, payloadId, totalSize, offset, body, flags))
    }

    /** BYTES payloads with this id are attachments for the session, not Nearby Share frames. */
    fun expectBytesAttachment(payloadId: Long) = synchronized(attachmentIds) { attachmentIds.add(payloadId) }

    /** Reads and handles frames until the connection ends; then tells the listener once. */
    fun runReader() {
        try {
            while (isOpen) {
                val frame = OfflineFrames.parse(context.decodeMessageFromPeer(stream.read(), null))
                val type = OfflineFrames.typeOf(frame)
                handlers[type]?.invoke(frame.v1) ?: Log.i(TAG, "frame $type skipped")
            }
        } catch (_: EOFException) {
            // The other side closed the connection.
        } finally {
            close()
            listener.onDisconnected()
        }
    }

    fun sendDisconnectionAndClose() {
        if (!isOpen) return
        runCatching { send(OfflineFrames.buildDisconnection()) }
        close()
    }

    fun close() {
        isOpen = false
        stream.close()
    }

    private fun onKeepAlive(frame: V1Frame) {
        if (!frame.keepAlive.ack) send(OfflineFrames.buildKeepAlive(isAck = true))
    }

    private fun onDisconnection(@Suppress("UNUSED_PARAMETER") frame: V1Frame) = close()

    /**
     * A peer asking to move to another network (Wi-Fi hotspot or Direct) is ignored: this app never
     * joins a network or an address a peer names (SafeBreach's QuickShell attack).
     */
    private fun onBandwidthUpgrade(@Suppress("UNUSED_PARAMETER") frame: V1Frame) {
        Log.i(TAG, "bandwidth upgrade ignored")
    }

    private fun onPayloadTransfer(frame: V1Frame) {
        val transfer = frame.payloadTransfer
        if (transfer.packetType != PayloadTransferFrame.PacketType.DATA) return
        val header = transfer.payloadHeader
        val chunk = transfer.payloadChunk
        when (header.type) {
            PayloadHeader.PayloadType.BYTES -> onBytesChunk(header, chunk)
            PayloadHeader.PayloadType.FILE -> listener.onFileChunk(header, chunk)
            else -> throw ProtocolError("payload type ${header.type}")
        }
    }

    private fun onBytesChunk(header: PayloadHeader, chunk: PayloadTransferFrame.PayloadChunk) {
        if (header.totalSize > FrameStream.MAX_FRAME_BYTES) throw ProtocolError("bytes payload of ${header.totalSize}")
        val buffer = bytesPayloads.getOrPut(header.id) { ByteArrayOutputStream() }
        if (chunk.offset != buffer.size().toLong()) throw ProtocolError("bytes payload chunk at ${chunk.offset}")
        chunk.body.writeTo(buffer)
        if (buffer.size() > header.totalSize) throw ProtocolError("bytes payload longer than announced")
        if (chunk.flags and OfflineFrames.LAST_CHUNK == 0) return
        bytesPayloads.remove(header.id)
        deliverBytes(header.id, buffer.toByteArray())
    }

    private fun deliverBytes(payloadId: Long, bytes: ByteArray) {
        val isAttachment = synchronized(attachmentIds) { attachmentIds.remove(payloadId) }
        if (isAttachment) {
            listener.onBytesAttachment(payloadId, bytes)
            return
        }
        listener.onShareFrame(ShareFrames.parse(bytes))
    }

    private companion object {
        const val TAG = "PcQuickShare"
    }
}
