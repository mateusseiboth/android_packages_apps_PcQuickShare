// SPDX-License-Identifier: Apache-2.0
package org.lineageos.pcquickshare.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import org.lineageos.pcquickshare.QuickShare
import org.lineageos.pcquickshare.core.Visibility
import org.lineageos.pcquickshare.transfer.Session

/** The notifications' buttons: Accept, Decline, Cancel and Turn off. */
class ActionReceiver : BroadcastReceiver() {
    private val sessionActions: Map<String, (Session) -> Unit> =
        mapOf(
            ACTION_ACCEPT to Session::accept,
            ACTION_DECLINE to Session::decline,
            ACTION_CANCEL to Session::cancel,
        )

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action == ACTION_HIDE) {
            Visibility.hide(context.contentResolver)
            QuickShareService.refresh(context)
            return
        }
        val session = QuickShare.findSession(intent.getIntExtra(EXTRA_SESSION_ID, 0)) ?: return
        sessionActions[action]?.invoke(session)
    }

    companion object {
        const val ACTION_ACCEPT = "org.lineageos.pcquickshare.action.ACCEPT"
        const val ACTION_DECLINE = "org.lineageos.pcquickshare.action.DECLINE"
        const val ACTION_CANCEL = "org.lineageos.pcquickshare.action.CANCEL"
        const val ACTION_HIDE = "org.lineageos.pcquickshare.action.HIDE"
        const val EXTRA_SESSION_ID = "session_id"
    }
}
