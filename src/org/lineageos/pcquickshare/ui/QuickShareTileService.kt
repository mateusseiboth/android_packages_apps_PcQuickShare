// SPDX-License-Identifier: Apache-2.0
package org.lineageos.pcquickshare.ui

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.text.format.DateFormat
import org.lineageos.pcquickshare.R
import org.lineageos.pcquickshare.core.Availability
import org.lineageos.pcquickshare.core.Visibility
import org.lineageos.pcquickshare.service.QuickShareService

/** The Quick Settings tile: a tap makes this computer visible to everyone for 10 minutes, or hides it. */
class QuickShareTileService : TileService() {
    private var stopObserving: () -> Unit = {}

    override fun onStartListening() {
        super.onStartListening()
        stopObserving = Visibility.observe(contentResolver, ::updateTile)
        updateTile()
    }

    override fun onStopListening() {
        stopObserving()
        stopObserving = {}
        super.onStopListening()
    }

    override fun onClick() {
        if (!Availability.isAllowed(this)) return
        val toggles: Map<Boolean, () -> Unit> =
            mapOf(true to { Visibility.hide(contentResolver) }, false to { Visibility.showForTenMinutes(contentResolver) })
        toggles.getValue(Visibility.isVisible(contentResolver)).invoke()
        QuickShareService.refresh(this)
        updateTile()
    }

    private fun updateTile() {
        val tile = qsTile ?: return
        val until = Visibility.visibleUntil(contentResolver)
        val isVisible = until > System.currentTimeMillis()
        tile.state = tileStateOf(isVisible)
        tile.subtitle = subtitleOf(isVisible, until)
        tile.updateTile()
    }

    private fun tileStateOf(isVisible: Boolean): Int {
        if (!Availability.isAllowed(this)) return Tile.STATE_UNAVAILABLE
        return if (isVisible) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
    }

    private fun subtitleOf(isVisible: Boolean, until: Long): String {
        if (!isVisible) return getString(R.string.visibility_off)
        return getString(R.string.tile_until, DateFormat.getTimeFormat(this).format(until))
    }
}
