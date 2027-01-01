package page.sharath.aato.service

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import page.sharath.aato.AatoApp
import page.sharath.aato.ui.SummonActivity

/** Quick Settings tile that opens Aato's translucent command sheet right over any app. */
class AatoTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        val live = AatoApp.instance.liveState.value
        val needsYou = AatoApp.instance.chats.chats.value.any { it.pendingAsk }
        val shizukuReady = ShizukuControlClient.isReady()
        qsTile?.apply {
            state = if (shizukuReady) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            subtitle = when {
                live.running -> "Working…"
                needsYou -> "Needs you"
                shizukuReady -> "Ready"
                else -> "Start Shizuku"
            }
            updateTile()
        }
    }

    override fun onClick() {
        super.onClick()
        if (isLocked || AatoControlManager.isDeviceLocked(this)) {
            unlockAndRun { handleTileClickUnlocked() }
            return
        }
        handleTileClickUnlocked()
    }

    private fun handleTileClickUnlocked() {
        val intent = Intent(this, SummonActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        if (Build.VERSION.SDK_INT >= 34) {
            val pi = PendingIntent.getActivity(
                this,
                0,
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            startActivityAndCollapse(pi)
        } else {
            @Suppress("DEPRECATION")
            @SuppressLint("StartActivityAndCollapseDeprecated")
            startActivityAndCollapse(intent)
        }
    }
}
