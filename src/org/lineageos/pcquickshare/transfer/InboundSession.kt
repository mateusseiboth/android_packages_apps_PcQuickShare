// SPDX-License-Identifier: Apache-2.0
package org.lineageos.pcquickshare.transfer

import android.content.Context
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
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.lineageos.pcquickshare.core.Downloads
import org.lineageos.pcquickshare.core.FileSink
import org.lineageos.pcquickshare.protocol.ChannelListener
import org.lineageos.pcquickshare.protocol.EndpointInfo
import org.lineageos.pcquickshare.protocol.FrameStream
import org.lineageos.pcquickshare.protocol.OfflineFrames
import org.lineageos.pcquickshare.protocol.ProtocolError
import org.lineageos.pcquickshare.protocol.SecureChannel
import org.lineageos.pcquickshare.protocol.ShareFrames
import org.lineageos.pcquickshare.protocol.Ukey2

/**
 * A device sending to this computer (we are the server). Connection request, UKEY2, plaintext
 * connection responses, then encrypted: paired key encryption and result (no Google account:
 * UNABLE), the introduction, the person's answer, the payloads. Nothing is written before the
 * person accepts, and only the payloads the accepted introduction announced are written.
 */
class InboundSession(
    override val id: Int,
    socket: Socket,
    private val context: Context,
    private val scope: CoroutineScope,
    private val onChanged: (Session) -> Unit,
) : Session, ChannelListener {
    private enum class Stage { PAIRED_KEY_ENCRYPTION, PAIRED_KEY_RESULT, INTRODUCTION, CONSENT, RECEIVING, DONE }

    override val isIncoming = true

    @Volatile override var peerName: String = ""
        private set

    private val mutableState = MutableStateFlow<TransferState>(TransferState.Connecting)
    override val state: StateFlow<TransferState> = mutableState

    private val stream = FrameStream(socket)
    private lateinit var channel: SecureChannel
    @Volatile private var stage = Stage.PAIRED_KEY_ENCRYPTION
    private var pin = ""
    private var attachments: List<Attachment> = emptyList()
    private val sinks = ConcurrentHashMap<Long, FileSink>()
    private val pendingTexts = ConcurrentHashMap<Long, TextAttachment>()
    private val received = mutableListOf<ReceivedItem>()
    private var totalBytes = 0L
    private var doneBytes = 0L
    private var lastProgressAt = 0L
    private var keepAlive: Job? = null
    private val isAnswered = AtomicBoolean(false)

    /** Stage -> the Nearby Share frame it waits for. */
    private val stageHandlers: Map<Stage, (ShareFrame) -> Unit> =
        mapOf(
            Stage.PAIRED_KEY_ENCRYPTION to ::onPairedKeyEncryption,
            Stage.PAIRED_KEY_RESULT to ::onPairedKeyResult,
            Stage.INTRODUCTION to ::onIntroduction,
        )

    /** Runs the whole connection on the calling (IO) thread. */
    fun run() {
        runCatching { connect() }.onFailure { error ->
            Log.w(TAG, "incoming connection ended: ${error.message}")
            abort(Failure.CONNECTION_LOST)
        }
    }

    private fun connect() {
        stream.setReadTimeout(HANDSHAKE_TIMEOUT_MS)
        val request = OfflineFrames.require(OfflineFrames.parse(stream.read()), V1Frame.FrameType.CONNECTION_REQUEST).connectionRequest
        val sender = EndpointInfo.decode(request.endpointInfo.toByteArray())
        peerName = sender?.name ?: request.endpointName
        val handshake = Ukey2.respond(stream)
        pin = handshake.pin
        stream.write(OfflineFrames.buildConnectionAccept().toByteArray())
        val response = OfflineFrames.require(OfflineFrames.parse(stream.read()), V1Frame.FrameType.CONNECTION_RESPONSE).connectionResponse
        if (response.response != ConnectionResponseFrame.ResponseStatus.ACCEPT) throw ProtocolError("connection refused")
        channel = SecureChannel(stream, handshake.context, this)
        stream.setReadTimeout(IDLE_TIMEOUT_MS)
        channel.sendShareFrame(ShareFrames.buildPairedKeyEncryption())
        keepAlive = scope.launch { sendKeepAlives() }
        channel.runReader()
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
        stage = Stage.INTRODUCTION
    }

    private fun onIntroduction(frame: ShareFrame) {
        val introduction = frame.v1.introduction
        if (hasUnsupported(introduction)) {
            refuse(ShareResponse.Status.UNSUPPORTED_ATTACHMENT_TYPE, Failure.UNSUPPORTED)
            return
        }
        attachments = introduction.fileMetadataList.map { toFileAttachment(it) } + introduction.textMetadataList.map { toTextAttachment(it) }
        totalBytes = attachments.sumOf { it.size }
        if (attachments.isEmpty()) {
            refuse(ShareResponse.Status.UNSUPPORTED_ATTACHMENT_TYPE, Failure.UNSUPPORTED)
            return
        }
        if (!Downloads.hasSpaceFor(totalBytes)) {
            refuse(ShareResponse.Status.NOT_ENOUGH_SPACE, Failure.NOT_ENOUGH_SPACE)
            return
        }
        stage = Stage.CONSENT
        setState(TransferState.AwaitingConsent(pin, attachments))
        scope.launch { declineWhenUnanswered() }
    }

    /** Wi-Fi networks, apps and streams are not taken yet (Wi-Fi credentials come in a later stage). */
    private fun hasUnsupported(introduction: IntroductionFrame): Boolean =
        introduction.wifiCredentialsMetadataCount > 0 || introduction.appMetadataCount > 0 || introduction.streamMetadataCount > 0

    override fun accept() {
        if (!answer()) return
        scope.launch { openAndAccept() }
    }

    override fun decline() {
        if (!answer()) return
        scope.launch { refuse(ShareResponse.Status.REJECT, Failure.DECLINED) }
    }

    /** The first answer wins: a second tap, or the timeout after a tap, does nothing. */
    private fun answer(): Boolean = stage == Stage.CONSENT && isAnswered.compareAndSet(false, true)

    private fun openAndAccept() {
        runCatching { openSinks() }.onFailure { error ->
            Log.w(TAG, "cannot store the files: ${error.message}")
            refuse(ShareResponse.Status.NOT_ENOUGH_SPACE, Failure.NOT_ENOUGH_SPACE)
            return
        }
        stage = Stage.RECEIVING
        setState(TransferState.Transferring(0, totalBytes))
        runCatching { channel.sendShareFrame(ShareFrames.buildResponse(ShareResponse.Status.ACCEPT)) }
            .onFailure { abort(Failure.CONNECTION_LOST) }
    }

    override fun cancel() {
        scope.launch {
            runCatching { channel.sendShareFrame(ShareFrames.buildCancel()) }
            abort(Failure.CANCELLED)
        }
    }

    private fun openSinks() {
        attachments.filterIsInstance<FileAttachment>().forEach { file ->
            sinks[file.payloadId] = Downloads.createSink(context, file.name, file.mimeType, file.size)
        }
        attachments.filterIsInstance<TextAttachment>().forEach { text ->
            pendingTexts[text.payloadId] = text
            channel.expectBytesAttachment(text.payloadId)
        }
    }

    override fun onFileChunk(header: PayloadHeader, chunk: PayloadTransferFrame.PayloadChunk) {
        if (stage != Stage.RECEIVING) throw ProtocolError("file payload before consent")
        val sink = sinks[header.id] ?: throw ProtocolError("file payload ${header.id} was not announced")
        sink.write(chunk.offset, chunk.body)
        doneBytes += chunk.body.size()
        reportProgress()
        if (chunk.flags and OfflineFrames.LAST_CHUNK == 0) return
        sinks.remove(header.id)
        received += ReceivedFile(sink.finish(), sink.mimeType)
        finishWhenComplete()
    }

    override fun onBytesAttachment(payloadId: Long, bytes: ByteArray) {
        val text = pendingTexts.remove(payloadId) ?: return
        doneBytes += bytes.size
        received += ReceivedText(String(bytes, Charsets.UTF_8), text.kind)
        finishWhenComplete()
    }

    private fun finishWhenComplete() {
        if (sinks.isNotEmpty() || pendingTexts.isNotEmpty()) return
        stage = Stage.DONE
        setState(TransferState.Finished(received.toList()))
        channel.sendDisconnectionAndClose()
    }

    override fun onDisconnected() {
        keepAlive?.cancel()
        if (stage != Stage.DONE) abort(Failure.CONNECTION_LOST)
    }

    private fun refuse(status: ShareResponse.Status, failure: Failure) {
        runCatching { channel.sendShareFrame(ShareFrames.buildResponse(status)) }
        abort(failure)
    }

    /** Ends the connection, deletes what was partly written, and keeps the first reason given. */
    @Synchronized
    private fun abort(failure: Failure) {
        if (mutableState.value.isFinal) return
        sinks.values.forEach(FileSink::abort)
        sinks.clear()
        if (::channel.isInitialized) channel.sendDisconnectionAndClose() else stream.close()
        setState(TransferState.Failed(failure))
    }

    private suspend fun declineWhenUnanswered() {
        delay(CONSENT_TIMEOUT_MS)
        if (answer()) refuse(ShareResponse.Status.TIMED_OUT, Failure.TIMED_OUT)
    }

    private suspend fun sendKeepAlives() {
        while (channel.isOpen) {
            delay(KEEP_ALIVE_INTERVAL_MS)
            runCatching { channel.send(OfflineFrames.buildKeepAlive(isAck = false)) }
        }
    }

    /** At most twice a second, plus the last one. */
    private fun reportProgress() {
        val now = System.currentTimeMillis()
        if (now - lastProgressAt < PROGRESS_INTERVAL_MS && doneBytes < totalBytes) return
        lastProgressAt = now
        setState(TransferState.Transferring(doneBytes, totalBytes))
    }

    private fun setState(state: TransferState) {
        if (mutableState.value.isFinal) return
        mutableState.value = state
        onChanged(this)
    }

    private companion object {
        const val TAG = "PcQuickShare"
        const val HANDSHAKE_TIMEOUT_MS = 15_000
        const val IDLE_TIMEOUT_MS = 30_000
        const val CONSENT_TIMEOUT_MS = 60_000L
        const val KEEP_ALIVE_INTERVAL_MS = 10_000L
        const val PROGRESS_INTERVAL_MS = 500L

        val TEXT_KINDS: Map<TextMetadata.Type, TextKind> =
            mapOf(
                TextMetadata.Type.URL to TextKind.URL,
                TextMetadata.Type.ADDRESS to TextKind.ADDRESS,
                TextMetadata.Type.PHONE_NUMBER to TextKind.PHONE_NUMBER,
            )

        fun toFileAttachment(file: FileMetadata): Attachment =
            FileAttachment(file.payloadId, Downloads.sanitizeName(file.name), file.size, file.mimeType)

        fun toTextAttachment(text: TextMetadata): Attachment =
            TextAttachment(text.payloadId, text.textTitle, TEXT_KINDS[text.type] ?: TextKind.TEXT, text.size)
    }
}
