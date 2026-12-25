package page.sharath.aato.service

import android.app.PendingIntent
import android.content.Intent
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import page.sharath.aato.AatoApp

/**
 * Dedicated Quick Settings tile for one-tap Banking Safe Mode:
 * - While Screen Control is active: pauses Accessibility immediately (`disableSelf()` or
 *   `WRITE_SECURE_SETTINGS`) so banking apps open cleanly without digging into Settings.
 * - While paused: re-enables immediately if `WRITE_SECURE_SETTINGS` is granted, or opens
 *   Android's Accessibility Settings directly in one tap.
 */
class AatoBankingTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    override fun onClick() {
        super.onClick()
        val connected = AatoAccessibilityService.connected.value
        val enabledInSettings = AatoControlManager.isServiceEnabledInSettings(this)
        if (connected || enabledInSettings) {
            AatoControlManager.pauseForBanking(this)
            refreshTile()
            return
        }

        if (AatoControlManager.hasSecureSettingsPermission(this)) {
            AatoControlManager.resumeControl(this)
            refreshTile()
            return
        }

        AatoApp.instance.prefs.bankingPausedByUser = false
        AatoControlManager.cancelPausedNotification(this)
        val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val pi = PendingIntent.getActivity(this, 4195, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        startActivityAndCollapse(pi)
    }

    private fun refreshTile() {
        val tile = qsTile ?: return
        val prefs = AatoApp.instance.prefs
        val connected = AatoAccessibilityService.connected.value
        val onDemand = prefs.onDemandControlEnabled && AatoControlManager.hasSecureSettingsPermission(this)
        val bankingSafe = !connected

        tile.state = if (bankingSafe) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.subtitle = when {
            onDemand && !connected -> "On-demand"
            bankingSafe -> "Control paused"
            else -> "Tap to pause"
        }
        tile.updateTile()
    }
}
