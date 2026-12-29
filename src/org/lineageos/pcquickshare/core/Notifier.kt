// SPDX-License-Identifier: Apache-2.0
package org.lineageos.pcquickshare.core

import android.app.DownloadManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.text.format.DateFormat
import org.lineageos.pcquickshare.R
import org.lineageos.pcquickshare.service.ActionReceiver
import org.lineageos.pcquickshare.transfer.Attachment
import org.lineageos.pcquickshare.transfer.Failure
import org.lineageos.pcquickshare.transfer.FileAttachment
import org.lineageos.pcquickshare.transfer.ReceivedFile
import org.lineageos.pcquickshare.transfer.ReceivedText
import org.lineageos.pcquickshare.transfer.Session
import org.lineageos.pcquickshare.transfer.TextKind
import org.lineageos.pcquickshare.transfer.TransferState
import org.lineageos.pcquickshare.ui.MainActivity

/**
 * The notifications: the visible/sharing one of the foreground service, one per transfer (the
 * question with Accept and Decline, progress with Cancel, then what arrived or why it failed).
 */
object Notifier {
    const val SERVICE_NOTIFICATION_ID = 1
    private const val SESSION_NOTIFICATION_BASE = 1000
    private const val CHANNEL_INCOMING = "incoming"
    private const val CHANNEL_TRANSFERS = "transfers"
    private const val CHANNEL_VISIBILITY = "visibility"
    private const val CONSENT_TIMEOUT_MS = 60_000L

    private val FAILURE_TEXTS: Map<Failure, Int> =
        mapOf(
            Failure.REJECTED to R.string.failure_rejected,
            Failure.NOT_ENOUGH_SPACE to R.string.failure_space,
            Failure.UNSUPPORTED to R.string.failure_unsupported,
            Failure.TIMED_OUT to R.string.failure_timeout,
            Failure.CANCELLED to R.string.failure_cancelled,
            Failure.CONNECTION_LOST to R.string.failure_connection,
        )

    fun createChannels(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannels(
            listOf(
                NotificationChannel(CHANNEL_INCOMING, context.getString(R.string.channel_incoming), NotificationManager.IMPORTANCE_HIGH),
                NotificationChannel(CHANNEL_TRANSFERS, context.getString(R.string.channel_transfers), NotificationManager.IMPORTANCE_LOW),
                NotificationChannel(CHANNEL_VISIBILITY, context.getString(R.string.channel_visibility), NotificationManager.IMPORTANCE_MIN),
            )
        )
    }

    /** The foreground service's notification: visible until when, or that transfers run. */
    fun buildServiceNotification(context: Context, visibleUntil: Long): Notification {
        val isVisible = visibleUntil > System.currentTimeMillis()
        val builder = base(context, CHANNEL_VISIBILITY).setOngoing(true).setContentIntent(openApp(context))
        if (!isVisible) return builder.setContentText(context.getString(R.string.transfers_running)).build()
        val time = DateFormat.getTimeFormat(context).format(visibleUntil)
        return builder
            .setContentText(context.getString(R.string.visible_until, time))
            .addAction(action(context, R.string.turn_off, ActionReceiver.ACTION_HIDE, 0))
            .build()
    }

    fun showSession(context: Context, session: Session, state: TransferState) {
        val manager = context.getSystemService(NotificationManager::class.java)
        val id = SESSION_NOTIFICATION_BASE + session.id
        val notification = buildSession(context, session, state)
        if (notification == null) {
            manager.cancel(id)
            return
        }
        manager.notify(id, notification)
    }

    private fun buildSession(context: Context, session: Session, state: TransferState): Notification? =
        when (state) {
            is TransferState.Connecting -> null
            is TransferState.AwaitingConsent -> buildConsent(context, session, state)
            is TransferState.Transferring -> buildProgress(context, session, state)
            is TransferState.Finished -> buildFinished(context, session, state)
            is TransferState.Failed -> buildFailed(context, session, state.failure)
        }

    private fun buildConsent(context: Context, session: Session, state: TransferState.AwaitingConsent): Notification {
        if (!session.isIncoming) {
            return base(context, CHANNEL_TRANSFERS)
                .setContentTitle(context.getString(R.string.waiting_for, session.peerName))
                .setContentText(context.getString(R.string.pin, state.pin))
                .setOngoing(true)
                .addAction(action(context, R.string.cancel, ActionReceiver.ACTION_CANCEL, session.id))
                .build()
        }
        val summary = describe(context, state.attachments)
        return base(context, CHANNEL_INCOMING)
            .setContentTitle(context.getString(R.string.incoming_title, session.peerName))
            .setContentText(context.getString(R.string.incoming_text, summary, state.pin))
            .setOngoing(true)
            .setTimeoutAfter(CONSENT_TIMEOUT_MS)
            .addAction(action(context, R.string.decline, ActionReceiver.ACTION_DECLINE, session.id))
            .addAction(action(context, R.string.accept, ActionReceiver.ACTION_ACCEPT, session.id))
            .build()
    }

    private fun buildProgress(context: Context, session: Session, state: TransferState.Transferring): Notification {
        val title = if (session.isIncoming) R.string.receiving_from else R.string.sending_to
        val percent = (state.doneBytes * 100 / state.totalBytes.coerceAtLeast(1)).toInt()
        return base(context, CHANNEL_TRANSFERS)
            .setContentTitle(context.getString(title, session.peerName))
            .setProgress(100, percent, false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(action(context, R.string.cancel, ActionReceiver.ACTION_CANCEL, session.id))
            .build()
    }

    private fun buildFinished(context: Context, session: Session, state: TransferState.Finished): Notification {
        if (!session.isIncoming) {
            return base(context, CHANNEL_TRANSFERS).setContentTitle(context.getString(R.string.sent_to, session.peerName)).setAutoCancel(true).build()
        }
        val files = state.items.filterIsInstance<ReceivedFile>()
        val texts = state.items.filterIsInstance<ReceivedText>()
        texts.filter { it.kind != TextKind.URL }.forEach { copyToClipboard(context, it.text) }
        val builder =
            base(context, CHANNEL_TRANSFERS)
                .setContentTitle(context.getString(R.string.received_from, session.peerName))
                .setContentText(describeReceived(context, files.size, texts))
                .setAutoCancel(true)
        files.takeIf { it.isNotEmpty() }?.let { builder.setContentIntent(activity(context, buildOpenFiles(it), session.id)) }
        texts.firstOrNull { it.kind == TextKind.URL }?.let { link ->
            val open = Intent(Intent.ACTION_VIEW, Uri.parse(link.text)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            builder.addAction(Notification.Action.Builder(null, context.getString(R.string.open), activity(context, open, session.id)).build())
        }
        return builder.build()
    }

    private fun buildFailed(context: Context, session: Session, failure: Failure): Notification? {
        val text = FAILURE_TEXTS[failure] ?: return null
        val title = if (session.isIncoming) R.string.receive_failed else R.string.send_failed
        return base(context, CHANNEL_TRANSFERS)
            .setContentTitle(context.getString(title, session.peerName))
            .setContentText(context.getString(text))
            .setAutoCancel(true)
            .build()
    }

    /** "photo.jpg", "3 files", the link's title or "Text". */
    private fun describe(context: Context, attachments: List<Attachment>): String {
        val files = attachments.filterIsInstance<FileAttachment>()
        if (files.size == 1 && attachments.size == 1) return files.first().name
        if (files.isNotEmpty()) return context.resources.getQuantityString(R.plurals.files, attachments.size, attachments.size)
        return context.getString(R.string.text)
    }

    private fun describeReceived(context: Context, fileCount: Int, texts: List<ReceivedText>): String {
        if (fileCount > 0) return context.resources.getQuantityString(R.plurals.files_saved, fileCount, fileCount)
        if (texts.any { it.kind == TextKind.URL }) return context.getString(R.string.link_received)
        return context.getString(R.string.text_copied)
    }

    private fun buildOpenFiles(files: List<ReceivedFile>): Intent {
        val single = files.singleOrNull()
            ?: return Intent(DownloadManager.ACTION_VIEW_DOWNLOADS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return Intent(Intent.ACTION_VIEW)
            .setDataAndType(single.uri, single.mimeType)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    private fun copyToClipboard(context: Context, text: String) {
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        clipboard.setPrimaryClip(ClipData.newPlainText(context.getString(R.string.app_name), text))
    }

    private fun base(context: Context, channel: String): Notification.Builder =
        Notification.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_quickshare)
            .setContentTitle(context.getString(R.string.app_name))

    private fun openApp(context: Context): PendingIntent =
        PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)

    private fun activity(context: Context, intent: Intent, sessionId: Int): PendingIntent =
        PendingIntent.getActivity(context, sessionId, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun action(context: Context, label: Int, actionName: String, sessionId: Int): Notification.Action {
        val intent =
            Intent(context, ActionReceiver::class.java)
                .setAction(actionName)
                .putExtra(ActionReceiver.EXTRA_SESSION_ID, sessionId)
        val pending = PendingIntent.getBroadcast(context, sessionId, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Action.Builder(null, context.getString(label), pending).build()
    }
}
