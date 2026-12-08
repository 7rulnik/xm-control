package app.sonybuds.service

import android.graphics.drawable.Icon
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import app.sonybuds.R
import app.sonybuds.core.BudsSession
import app.sonybuds.core.GestureSettings

/** Quick Settings tile for the touch lock, usable from the lock screen with wet earbuds. */
class LockTileService : TileService() {
    override fun onStartListening() {
        render()
    }

    override fun onClick() {
        BudsSession.setLocked(!GestureSettings.config.value.locked)
        render()
    }

    private fun render() {
        val tile = qsTile ?: return
        val locked = GestureSettings.config.value.locked
        tile.state = if (locked) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = "Buds lock"
        tile.subtitle = if (locked) "Touch ignored" else "Off"
        tile.icon = Icon.createWithResource(this, R.drawable.ic_stat_buds)
        tile.updateTile()
    }
}
