package page.sharath.aato.service

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import page.sharath.aato.AatoApp
import page.sharath.aato.ui.MainActivity
import page.sharath.aato.ui.SummonActivity

/** Quick Settings tile that opens Aato's floating multi-chat drawer right over any app (or SummonActivity fallback). */
class AatoTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        val connected = AatoAccessibilityService.connected.value
        val live = AatoApp.instance.liveState.value
        val needsYou = AatoApp.instance.chats.chats.value.any { it.pendingAsk }
        val prefs = AatoApp.instance.prefs
        val shizukuReady = ShizukuControlClient.isReady()
        val onDemandReady = prefs.onDemandControlEnabled && AatoControlManager.hasSecureSettingsPermission(this)
        qsTile?.apply {
            state = if (connected || shizukuReady || onDemandReady) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            subtitle = when {
                live.running -> "Working…"
                needsYou -> "Needs you"
                shizukuReady -> "Zero-A11y"
                connected -> "Ready"
                onDemandReady -> "On-demand"
                prefs.bankingPausedByUser -> "Paused"
                else -> "Setup"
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
        val a11y = AatoAccessibilityService.instance
        if (a11y != null) {
            runCatching { a11y.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE) }
            val targetChat = AatoApp.instance.chats.chats.value.firstOrNull { it.pendingAsk }?.id
                ?: AatoApp.instance.chats.activeChatId.value
            if (MainActivity.isForeground) {
                AatoApp.instance.chats.selectChat(targetChat)
                return
            }
            // Wait briefly for the shade collapse animation so the floating drawer cleanly acquires IME focus
            Handler(Looper.getMainLooper()).postDelayed({
                if (!MainActivity.isForeground) {
                    AatoAccessibilityService.instance?.overlay?.openFloatingChatDrawer(targetChat, focusInput = true)
                }
            }, 220L)
            return
        }
        val intent = Intent(this, SummonActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 34) {
            val pi = PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            startActivityAndCollapse(pi)
        } else {
            @Suppress("DEPRECATION")
            @SuppressLint("StartActivityAndCollapseDeprecated")
            startActivityAndCollapse(intent)
        }
    }
}
