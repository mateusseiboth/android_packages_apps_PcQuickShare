// SPDX-License-Identifier: Apache-2.0
package org.lineageos.pcquickshare.protocol

import com.google.android.gms.nearby.sharing.Protocol.ConnectionResponseFrame as ShareResponse
import com.google.android.gms.nearby.sharing.Protocol.Frame as ShareFrame
import com.google.android.gms.nearby.sharing.Protocol.IntroductionFrame
import com.google.android.gms.nearby.sharing.Protocol.PairedKeyEncryptionFrame
import com.google.android.gms.nearby.sharing.Protocol.PairedKeyResultFrame
import com.google.android.gms.nearby.sharing.Protocol.V1Frame as ShareV1Frame
import com.google.location.nearby.connections.proto.OfflineWireFormatsProto.ConnectionRequestFrame
import com.google.location.nearby.connections.proto.OfflineWireFormatsProto.ConnectionResponseFrame
import com.google.location.nearby.connections.proto.OfflineWireFormatsProto.DisconnectionFrame
import com.google.location.nearby.connections.proto.OfflineWireFormatsProto.KeepAliveFrame
import com.google.location.nearby.connections.proto.OfflineWireFormatsProto.OfflineFrame
import com.google.location.nearby.connections.proto.OfflineWireFormatsProto.OsInfo
import com.google.location.nearby.connections.proto.OfflineWireFormatsProto.PayloadTransferFrame
import com.google.location.nearby.connections.proto.OfflineWireFormatsProto.PayloadTransferFrame.PayloadChunk
import com.google.location.nearby.connections.proto.OfflineWireFormatsProto.PayloadTransferFrame.PayloadHeader
import com.google.location.nearby.connections.proto.OfflineWireFormatsProto.V1Frame
import com.google.protobuf.ByteString
import java.security.SecureRandom

/** Builders of the Nearby Connections frames (the transport layer). */
object OfflineFrames {
    const val LAST_CHUNK = 1

    private fun wrap(type: V1Frame.FrameType, fill: V1Frame.Builder.() -> Unit): OfflineFrame =
        OfflineFrame.newBuilder()
            .setVersion(OfflineFrame.Version.V1)
            .setV1(V1Frame.newBuilder().setType(type).apply(fill))
            .build()

    /** The client's first frame: who it is and the mediums it can use (only the LAN here). */
    fun buildConnectionRequest(endpointId: String, info: EndpointInfo): OfflineFrame =
        wrap(V1Frame.FrameType.CONNECTION_REQUEST) {
            setConnectionRequest(
                ConnectionRequestFrame.newBuilder()
                    .setEndpointId(endpointId)
                    .setEndpointName(info.name.orEmpty())
                    .setEndpointInfo(ByteString.copyFrom(info.encode()))
                    .addMediums(ConnectionRequestFrame.Medium.WIFI_LAN)
            )
        }

    /**
     * The last plaintext frame, sent by both sides. The OS type is the one rquickshare reports for
     * a computer: Android and ChromeOS make phones expect mediums this app does not offer.
     */
    fun buildConnectionAccept(): OfflineFrame =
        wrap(V1Frame.FrameType.CONNECTION_RESPONSE) {
            setConnectionResponse(
                ConnectionResponseFrame.newBuilder()
                    .setResponse(ConnectionResponseFrame.ResponseStatus.ACCEPT)
                    .setStatus(0)
                    .setOsInfo(OsInfo.newBuilder().setType(OsInfo.OsType.LINUX))
            )
        }

    fun buildKeepAlive(isAck: Boolean): OfflineFrame =
        wrap(V1Frame.FrameType.KEEP_ALIVE) { setKeepAlive(KeepAliveFrame.newBuilder().setAck(isAck)) }

    fun buildDisconnection(): OfflineFrame =
        wrap(V1Frame.FrameType.DISCONNECTION) { setDisconnection(DisconnectionFrame.getDefaultInstance()) }

    fun buildPayloadChunk(
        type: PayloadHeader.PayloadType,
        payloadId: Long,
        totalSize: Long,
        offset: Long,
        body: ByteArray,
        flags: Int,
    ): OfflineFrame =
        wrap(V1Frame.FrameType.PAYLOAD_TRANSFER) {
            setPayloadTransfer(
                PayloadTransferFrame.newBuilder()
                    .setPacketType(PayloadTransferFrame.PacketType.DATA)
                    .setPayloadHeader(
                        PayloadHeader.newBuilder()
                            .setId(payloadId)
                            .setType(type)
                            .setTotalSize(totalSize)
                            .setIsSensitive(false)
                    )
                    .setPayloadChunk(
                        PayloadChunk.newBuilder().setOffset(offset).setFlags(flags).setBody(ByteString.copyFrom(body))
                    )
            )
        }

    fun parse(bytes: ByteArray): OfflineFrame = OfflineFrame.parseFrom(bytes)

    /** The frame type, or a protocol error when the frame has none. */
    fun typeOf(frame: OfflineFrame): V1Frame.FrameType {
        if (frame.version != OfflineFrame.Version.V1 || !frame.hasV1()) throw ProtocolError("offline frame without v1")
        return frame.v1.type
    }

    fun require(frame: OfflineFrame, type: V1Frame.FrameType): V1Frame {
        if (typeOf(frame) != type) throw ProtocolError("expected $type, got ${frame.v1.type}")
        return frame.v1
    }
}

/** Builders of the Nearby Share frames (the sharing layer, inside BYTES payloads). */
object ShareFrames {
    private val RANDOM = SecureRandom()

    // Without a Google account there is no certificate to sign with: random bytes of the sizes
    // Android sends, answered with UNABLE, as NearDrop and rquickshare do.
    private const val SECRET_ID_HASH_BYTES = 6
    private const val SIGNED_DATA_BYTES = 72

    private fun wrap(type: ShareV1Frame.FrameType, fill: ShareV1Frame.Builder.() -> Unit): ShareFrame =
        ShareFrame.newBuilder()
            .setVersion(ShareFrame.Version.V1)
            .setV1(ShareV1Frame.newBuilder().setType(type).apply(fill))
            .build()

    fun buildPairedKeyEncryption(): ShareFrame =
        wrap(ShareV1Frame.FrameType.PAIRED_KEY_ENCRYPTION) {
            setPairedKeyEncryption(
                PairedKeyEncryptionFrame.newBuilder()
                    .setSecretIdHash(ByteString.copyFrom(randomBytes(SECRET_ID_HASH_BYTES)))
                    .setSignedData(ByteString.copyFrom(randomBytes(SIGNED_DATA_BYTES)))
            )
        }

    fun buildPairedKeyResult(): ShareFrame =
        wrap(ShareV1Frame.FrameType.PAIRED_KEY_RESULT) {
            setPairedKeyResult(PairedKeyResultFrame.newBuilder().setStatus(PairedKeyResultFrame.Status.UNABLE))
        }

    fun buildResponse(status: ShareResponse.Status): ShareFrame =
        wrap(ShareV1Frame.FrameType.RESPONSE) { setConnectionResponse(ShareResponse.newBuilder().setStatus(status)) }

    fun buildCancel(): ShareFrame = wrap(ShareV1Frame.FrameType.CANCEL) {}

    fun buildIntroduction(introduction: IntroductionFrame): ShareFrame =
        wrap(ShareV1Frame.FrameType.INTRODUCTION) { setIntroduction(introduction) }

    fun parse(bytes: ByteArray): ShareFrame = ShareFrame.parseFrom(bytes)

    fun typeOf(frame: ShareFrame): ShareV1Frame.FrameType {
        if (frame.version != ShareFrame.Version.V1 || !frame.hasV1()) throw ProtocolError("sharing frame without v1")
        return frame.v1.type
    }

    fun randomPayloadId(): Long = RANDOM.nextLong()

    private fun randomBytes(count: Int): ByteArray = ByteArray(count).also(RANDOM::nextBytes)
}
