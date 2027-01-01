package page.sharath.aato.service

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast

/**
 * 1-tap Quick Settings tile to toggle Android's `development_settings_enabled` flag
 * without stopping an already-running Shizuku daemon.
 */
class AatoDevHideTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    override fun onClick() {
        super.onClick()
        val currentlyHidden = AatoControlManager.isDeveloperOptionsHidden(this)
        val wantHidden = !currentlyHidden
        val appCtx = applicationContext
        Thread {
            val ok = AatoControlManager.setDeveloperOptionsHidden(appCtx, wantHidden)
            val msg = when {
                ok && wantHidden -> "Developer Options hidden"
                ok -> "Developer Options visible"
                else -> "Start & connect Shizuku first"
            }
            mainExecutor.execute {
                refreshTile()
                Toast.makeText(appCtx, msg, Toast.LENGTH_SHORT).show()
            }
        }.start()
    }

    private fun refreshTile() {
        val hidden = AatoControlManager.isDeveloperOptionsHidden(this)
        qsTile?.apply {
            state = if (hidden) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            subtitle = if (hidden) "Hidden" else "Visible"
            updateTile()
        }
    }
}
