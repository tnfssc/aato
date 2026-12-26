package page.sharath.aato.service

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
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
        if (isLocked || AatoControlManager.isDeviceLocked(this)) {
            unlockAndRun { handleClickUnlocked() }
            return
        }
        handleClickUnlocked()
    }

    private fun handleClickUnlocked() {
        val connected = AatoAccessibilityService.connected.value
        val enabledInSettings = AatoControlManager.isServiceEnabledInSettings(this)
        val a11yCompEnabled = AatoControlManager.isAccessibilityComponentEnabled(this)
        if (connected || enabledInSettings || (a11yCompEnabled && !AatoApp.instance.prefs.bankingPausedByUser)) {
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
        AatoApp.instance.prefs.bankingPausedReasonApp = ""
        AatoControlManager.cancelPausedNotification(this)
        AatoControlManager.ensureAccessibilityComponentEnabled(this)
        AatoControlManager.resumeNotificationListener(this)
        val key = "$packageName/${AatoAccessibilityService::class.java.name}"
        val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(":settings:fragment_args_key", key)
            putExtra(
                ":settings:show_fragment_args",
                android.os.Bundle().apply { putString(":settings:fragment_args_key", key) },
            )
        }
        if (Build.VERSION.SDK_INT >= 34) {
            val pi = PendingIntent.getActivity(this, 4195, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            startActivityAndCollapse(pi)
        } else {
            @Suppress("DEPRECATION")
            @SuppressLint("StartActivityAndCollapseDeprecated")
            startActivityAndCollapse(intent)
        }
    }

    private fun refreshTile() {
        val tile = qsTile ?: return
        val prefs = AatoApp.instance.prefs
        val connected = AatoAccessibilityService.connected.value
        val compEnabled = AatoControlManager.isAccessibilityComponentEnabled(this)
        val onDemand = prefs.onDemandControlEnabled && AatoControlManager.hasSecureSettingsPermission(this)
        val bankingSafe = !connected && (!prefs.deepBankingShieldEnabled || !compEnabled)

        tile.state = if (bankingSafe) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.subtitle = when {
            onDemand && !connected -> "On-demand"
            bankingSafe -> "Hidden & safe"
            !connected -> "Paused"
            else -> "Tap to hide"
        }
        tile.updateTile()
    }
}
