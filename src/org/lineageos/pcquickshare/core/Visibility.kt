// SPDX-License-Identifier: Apache-2.0
package org.lineageos.pcquickshare.core

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.UserHandle
import android.os.UserManager
import android.provider.Settings

/**
 * Who can see this computer: nobody (the default) or everyone nearby for 10 minutes, as Quick Share
 * on a phone offers. "Contacts" and "Your devices" need the Google account's certificates, so they
 * are not offered. Stored as the moment visibility ends (epoch ms, 0 = off) in the person's secure
 * settings, so Settings and SystemUI can read it; a copy of the key belongs in their code when they
 * show it.
 */
object Visibility {
    const val KEY_VISIBLE_UNTIL = "pc_quickshare_visible_until"
    const val DURATION_MS = 10 * 60 * 1000L

    fun visibleUntil(resolver: ContentResolver): Long = Settings.Secure.getLong(resolver, KEY_VISIBLE_UNTIL, 0L)

    fun isVisible(resolver: ContentResolver): Boolean = visibleUntil(resolver) > System.currentTimeMillis()

    fun showForTenMinutes(resolver: ContentResolver) {
        Settings.Secure.putLong(resolver, KEY_VISIBLE_UNTIL, System.currentTimeMillis() + DURATION_MS)
    }

    fun hide(resolver: ContentResolver) {
        Settings.Secure.putLong(resolver, KEY_VISIBLE_UNTIL, 0L)
    }

    /** Calls [onChanged] on the main thread after every change; returns what stops it. */
    fun observe(resolver: ContentResolver, onChanged: () -> Unit): () -> Unit {
        val observer =
            object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean) = onChanged()
            }
        resolver.registerContentObserver(Settings.Secure.getUriFor(KEY_VISIBLE_UNTIL), false, observer)
        return { resolver.unregisterContentObserver(observer) }
    }
}

/**
 * Whether this app may run here. Not in the headless system user (the login screen), and not where
 * Google Play services brings its own Quick Share (the Google apps edition hides this app; this
 * covers an install that did not come through the add-on).
 */
object Availability {
    private const val GMS_PACKAGE = "com.google.android.gms"
    private const val GOOGLE_RECEIVE_ACTION = "com.google.android.gms.RECEIVE_NEARBY"

    fun isAllowed(context: Context): Boolean = !isLoginUser() && !hasGoogleQuickShare(context)

    fun hasGoogleQuickShare(context: Context): Boolean =
        context.packageManager
            .queryIntentActivities(Intent(GOOGLE_RECEIVE_ACTION).setType("*/*"), 0)
            .any { it.activityInfo.packageName == GMS_PACKAGE }

    private fun isLoginUser(): Boolean = UserManager.isHeadlessSystemUserMode() && Process.myUserHandle() == UserHandle.SYSTEM
}
