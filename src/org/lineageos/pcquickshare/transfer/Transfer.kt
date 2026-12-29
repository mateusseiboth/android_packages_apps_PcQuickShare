// SPDX-License-Identifier: Apache-2.0
package org.lineageos.pcquickshare.transfer

import android.net.Uri
import kotlinx.coroutines.flow.StateFlow

/** Why a transfer did not finish. */
enum class Failure {
    /** The person on this computer said no (no notification for it). */
    DECLINED,
    /** The other person said no. */
    REJECTED,
    NOT_ENOUGH_SPACE,
    UNSUPPORTED,
    TIMED_OUT,
    CANCELLED,
    CONNECTION_LOST,
}

enum class TextKind {
    TEXT,
    URL,
    ADDRESS,
    PHONE_NUMBER,
}

/** One item of an introduction: a file or a text, each with its payload id. */
sealed interface Attachment {
    val payloadId: Long
    val size: Long
}

data class FileAttachment(override val payloadId: Long, val name: String, override val size: Long, val mimeType: String) : Attachment

data class TextAttachment(override val payloadId: Long, val title: String, val kind: TextKind, override val size: Long) : Attachment

/** What arrived, for the notification that ends a transfer. */
sealed interface ReceivedItem

data class ReceivedFile(val uri: Uri, val mimeType: String) : ReceivedItem

data class ReceivedText(val text: String, val kind: TextKind) : ReceivedItem

sealed interface TransferState {
    val isFinal: Boolean
        get() = false

    data object Connecting : TransferState

    /** Incoming: the person decides. Outgoing: the other person decides. Both see the same PIN. */
    data class AwaitingConsent(val pin: String, val attachments: List<Attachment>) : TransferState

    data class Transferring(val doneBytes: Long, val totalBytes: Long) : TransferState

    data class Finished(val items: List<ReceivedItem>) : TransferState {
        override val isFinal: Boolean
            get() = true
    }

    data class Failed(val failure: Failure) : TransferState {
        override val isFinal: Boolean
            get() = true
    }
}

/** One connection with another device, in either direction. */
interface Session {
    val id: Int
    val isIncoming: Boolean
    val peerName: String
    val state: StateFlow<TransferState>

    fun accept() = Unit

    fun decline() = Unit

    fun cancel()
}
