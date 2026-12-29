// SPDX-License-Identifier: Apache-2.0
package org.lineageos.pcquickshare.transfer

import android.util.Log
import com.google.android.gms.nearby.sharing.Protocol.ConnectionResponseFrame as ShareResponse
import com.google.android.gms.nearby.sharing.Protocol.FileMetadata
import com.google.android.gms.nearby.sharing.Protocol.Frame as ShareFrame
import com.google.android.gms.nearby.sharing.Protocol.IntroductionFrame
import com.google.android.gms.nearby.sharing.Protocol.TextMetadata
import com.google.android.gms.nearby.sharing.Protocol.V1Frame as ShareV1Frame
import com.google.location.nearby.connections.proto.OfflineWireFormatsProto.ConnectionResponseFrame
import com.google.location.nearby.connections.proto.OfflineWireFormatsProto.PayloadTransferFrame
import com.google.location.nearby.connections.proto.OfflineWireFormatsProto.PayloadTransferFrame.PayloadHeader
import com.google.location.nearby.connections.proto.OfflineWireFormatsProto.V1Frame
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.lineageos.pcquickshare.core.LocalEndpoint
import org.lineageos.pcquickshare.protocol.ChannelListener
import org.lineageos.pcquickshare.protocol.FrameStream
import org.lineageos.pcquickshare.protocol.OfflineFrames
import org.lineageos.pcquickshare.protocol.ProtocolError
import org.lineageos.pcquickshare.protocol.SecureChannel
import org.lineageos.pcquickshare.protocol.ShareFrames
import org.lineageos.pcquickshare.protocol.Ukey2
import org.lineageos.pcquickshare.transport.NearbyDevice

/** A file to send, already open (the sharing app's grant may end when its window closes). */
class OutgoingFile(val name: String, val size: Long, val mimeType: String, val input: InputStream)

/** Text or a link to send. */
class OutgoingText(val text: String, val kind: TextKind, val title: String)

/**
 * This computer sending to a device (we are the client): connection request, UKEY2, plaintext
 * connection responses, paired key encryption and result, the introduction; after the other person
 * accepts, the files in 512 KiB chunks and the texts as BYTES payloads.
 */
class OutboundSession(
    override val id: Int,
    private val device: NearbyDevice,
    private val endpoint: LocalEndpoint,
    private val files: List<OutgoingFile>,
    private val texts: List<OutgoingText>,
    private val scope: CoroutineScope,
    private val onChanged: (Session) -> Unit,
) : Session, ChannelListener {
    private enum class Stage { PAIRED_KEY_ENCRYPTION, PAIRED_KEY_RESULT, RESPONSE, SENDING, DONE }

    override val isIncoming = false
    override val peerName: String = device.name

    private val mutableState = MutableStateFlow<TransferState>(TransferState.Connecting)
    override val state: StateFlow<TransferState> = mutableState

    private lateinit var stream: FrameStream
    private lateinit var channel: SecureChannel
    @Volatile private var stage = Stage.PAIRED_KEY_ENCRYPTION
    private var pin = ""
    private val filePayloadIds = files.map { ShareFrames.randomPayloadId() }
    private val textPayloadIds = texts.map { ShareFrames.randomPayloadId() }
    private val totalBytes = files.sumOf { it.size } + texts.sumOf { it.text.toByteArray().size.toLong() }
    private var sentBytes = 0L
    private var lastProgressAt = 0L
    private var keepAlive: Job? = null
    private var sender: Job? = null

    private val stageHandlers: Map<Stage, (ShareFrame) -> Unit> =
        mapOf(
            Stage.PAIRED_KEY_ENCRYPTION to ::onPairedKeyEncryption,
            Stage.PAIRED_KEY_RESULT to ::onPairedKeyResult,
            Stage.RESPONSE to ::onResponse,
        )

    /** The other person's answer -> why it failed (ACCEPT is handled before). */
    private val refusals: Map<ShareResponse.Status, Failure> =
        mapOf(
            ShareResponse.Status.NOT_ENOUGH_SPACE to Failure.NOT_ENOUGH_SPACE,
            ShareResponse.Status.UNSUPPORTED_ATTACHMENT_TYPE to Failure.UNSUPPORTED,
            ShareResponse.Status.TIMED_OUT to Failure.TIMED_OUT,
        )

    fun run() {
        runCatching { connect() }.onFailure { error ->
            Log.w(TAG, "outgoing connection ended: ${error.message}")
            abort(Failure.CONNECTION_LOST)
        }
    }

    private fun connect() {
        stream = FrameStream(openSocket())
        stream.setReadTimeout(HANDSHAKE_TIMEOUT_MS)
        stream.write(OfflineFrames.buildConnectionRequest(endpoint.id, endpoint.info).toByteArray())
        val handshake = Ukey2.initiate(stream)
        pin = handshake.pin
        stream.write(OfflineFrames.buildConnectionAccept().toByteArray())
        val response = OfflineFrames.require(OfflineFrames.parse(stream.read()), V1Frame.FrameType.CONNECTION_RESPONSE).connectionResponse
        if (response.response != ConnectionResponseFrame.ResponseStatus.ACCEPT) {
            abort(Failure.REJECTED)
            return
        }
        channel = SecureChannel(stream, handshake.context, this)
        // The other person may take a while to answer: keep-alives every 10 s keep reads coming.
        stream.setReadTimeout(IDLE_TIMEOUT_MS)
        channel.sendShareFrame(ShareFrames.buildPairedKeyEncryption())
        keepAlive = scope.launch { sendKeepAlives() }
        channel.runReader()
    }

    /** The first address of the device that answers (IPv4 first). */
    private fun openSocket(): Socket {
        val addresses = device.addresses.sortedBy { it.address.size }
        for (address in addresses) {
            val socket = Socket()
            val isConnected = runCatching { socket.connect(InetSocketAddress(address, device.port), CONNECT_TIMEOUT_MS) }.isSuccess
            if (isConnected) return socket
            runCatching { socket.close() }
        }
        throw ProtocolError("no address of ${device.name} answered")
    }

    override fun onShareFrame(frame: ShareFrame) {
        val type = ShareFrames.typeOf(frame)
        if (type == ShareV1Frame.FrameType.CANCEL) {
            abort(Failure.CANCELLED)
            return
        }
        stageHandlers[stage]?.invoke(frame) ?: Log.i(TAG, "sharing frame $type skipped in $stage")
    }

    private fun onPairedKeyEncryption(@Suppress("UNUSED_PARAMETER") frame: ShareFrame) {
        channel.sendShareFrame(ShareFrames.buildPairedKeyResult())
        stage = Stage.PAIRED_KEY_RESULT
    }

    private fun onPairedKeyResult(@Suppress("UNUSED_PARAMETER") frame: ShareFrame) {
        channel.sendShareFrame(ShareFrames.buildIntroduction(buildIntroduction()))
        stage = Stage.RESPONSE
        setState(TransferState.AwaitingConsent(pin, emptyList()))
    }

    private fun onResponse(frame: ShareFrame) {
        if (ShareFrames.typeOf(frame) != ShareV1Frame.FrameType.RESPONSE) return
        val status = frame.v1.connectionResponse.status
        if (status != ShareResponse.Status.ACCEPT) {
            abort(refusals[status] ?: Failure.REJECTED)
            return
        }
        stage = Stage.SENDING
        setState(TransferState.Transferring(0, totalBytes))
        sender = scope.launch { runCatching { sendAll() }.onFailure { abort(Failure.CONNECTION_LOST) } }
    }

    private fun buildIntroduction(): IntroductionFrame =
        IntroductionFrame.newBuilder()
            .addAllFileMetadata(files.mapIndexed { index, file -> buildFileMetadata(file, filePayloadIds[index]) })
            .addAllTextMetadata(texts.mapIndexed { index, text -> buildTextMetadata(text, textPayloadIds[index]) })
            .build()

    private suspend fun sendAll() {
        files.forEachIndexed { index, file -> sendFile(file, filePayloadIds[index]) }
        texts.forEachIndexed { index, text ->
            val bytes = text.text.toByteArray()
            channel.sendBytes(textPayloadIds[index], bytes)
            sentBytes += bytes.size
        }
        stage = Stage.DONE
        setState(TransferState.Finished(emptyList()))
        // The receiver closes once it has everything; close ourselves if it does not.
        delay(GOODBYE_GRACE_MS)
        channel.sendDisconnectionAndClose()
    }

    private fun sendFile(file: OutgoingFile, payloadId: Long) {
        file.input.use { input ->
            val buffer = ByteArray(CHUNK_BYTES)
            var offset = 0L
            while (offset < file.size) {
                val count = input.read(buffer, 0, minOf(CHUNK_BYTES.toLong(), file.size - offset).toInt())
                if (count < 0) throw ProtocolError("${file.name} ended early")
                channel.sendFileChunk(payloadId, file.size, offset, buffer.copyOf(count), isLast = false)
                offset += count
                sentBytes += count
                reportProgress()
            }
            channel.sendFileChunk(payloadId, file.size, offset, ByteArray(0), isLast = true)
        }
    }

    override fun cancel() {
        scope.launch {
            if (::channel.isInitialized) runCatching { channel.sendShareFrame(ShareFrames.buildCancel()) }
            abort(Failure.CANCELLED)
        }
    }

    // A sender receives no payloads.
    override fun onBytesAttachment(payloadId: Long, bytes: ByteArray) = Unit

    override fun onFileChunk(header: PayloadHeader, chunk: PayloadTransferFrame.PayloadChunk) =
        throw ProtocolError("file payload sent to the sender")

    override fun onDisconnected() {
        keepAlive?.cancel()
        if (stage != Stage.DONE) abort(Failure.CONNECTION_LOST)
    }

    @Synchronized
    private fun abort(failure: Failure) {
        if (mutableState.value.isFinal) return
        sender?.cancel()
        files.forEach { runCatching { it.input.close() } }
        if (::channel.isInitialized) channel.sendDisconnectionAndClose()
        if (::stream.isInitialized) stream.close()
        setState(TransferState.Failed(failure))
    }

    private suspend fun sendKeepAlives() {
        while (channel.isOpen) {
            delay(KEEP_ALIVE_INTERVAL_MS)
            runCatching { channel.send(OfflineFrames.buildKeepAlive(isAck = false)) }
        }
    }

    private fun reportProgress() {
        val now = System.currentTimeMillis()
        if (now - lastProgressAt < PROGRESS_INTERVAL_MS) return
        lastProgressAt = now
        setState(TransferState.Transferring(sentBytes, totalBytes))
    }

    private fun setState(state: TransferState) {
        if (mutableState.value.isFinal) return
        mutableState.value = state
        onChanged(this)
    }

    private companion object {
        const val TAG = "PcQuickShare"
        const val CONNECT_TIMEOUT_MS = 10_000
        const val HANDSHAKE_TIMEOUT_MS = 15_000
        const val IDLE_TIMEOUT_MS = 30_000
        const val KEEP_ALIVE_INTERVAL_MS = 10_000L
        const val PROGRESS_INTERVAL_MS = 500L
        const val GOODBYE_GRACE_MS = 5_000L
        const val CHUNK_BYTES = 512 * 1024

        /** MIME type prefix -> the icon the receiver shows. */
        val FILE_TYPES: List<Pair<String, FileMetadata.Type>> =
            listOf(
                "image/" to FileMetadata.Type.IMAGE,
                "video/" to FileMetadata.Type.VIDEO,
                "audio/" to FileMetadata.Type.AUDIO,
                "application/vnd.android.package-archive" to FileMetadata.Type.ANDROID_APP,
            )

        val TEXT_TYPES: Map<TextKind, TextMetadata.Type> =
            mapOf(
                TextKind.TEXT to TextMetadata.Type.TEXT,
                TextKind.URL to TextMetadata.Type.URL,
                TextKind.ADDRESS to TextMetadata.Type.ADDRESS,
                TextKind.PHONE_NUMBER to TextMetadata.Type.PHONE_NUMBER,
            )

        fun buildFileMetadata(file: OutgoingFile, payloadId: Long): FileMetadata =
            FileMetadata.newBuilder()
                .setName(file.name)
                .setSize(file.size)
                .setMimeType(file.mimeType)
                .setPayloadId(payloadId)
                .setId(payloadId)
                .setType(FILE_TYPES.firstOrNull { file.mimeType.startsWith(it.first) }?.second ?: FileMetadata.Type.UNKNOWN)
                .build()

        fun buildTextMetadata(text: OutgoingText, payloadId: Long): TextMetadata =
            TextMetadata.newBuilder()
                .setTextTitle(text.title)
                .setType(TEXT_TYPES.getValue(text.kind))
                .setSize(text.text.toByteArray().size.toLong())
                .setPayloadId(payloadId)
                .setId(payloadId)
                .build()
    }
}
