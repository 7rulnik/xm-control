package app.xmcontrol.service

import android.graphics.drawable.Icon
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import app.xmcontrol.R
import app.xmcontrol.core.DeviceSession
import app.xmcontrol.core.GestureSettings

/** Quick Settings tile for the touch lock, usable from the lock screen with wet earbuds. */
class LockTileService : TileService() {
    override fun onStartListening() {
        render()
    }

    override fun onClick() {
        DeviceSession.setLocked(!GestureSettings.config.value.locked)
        render()
    }

    private fun render() {
        val tile = qsTile ?: return
        val locked = GestureSettings.config.value.locked
        tile.state = if (locked) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = "XM lock"
        tile.subtitle = if (locked) "Touch ignored" else "Off"
        tile.icon = Icon.createWithResource(this, R.drawable.ic_stat_buds)
        tile.updateTile()
    }
}
