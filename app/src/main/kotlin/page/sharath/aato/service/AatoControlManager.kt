package page.sharath.aato.service

import android.Manifest
import android.app.KeyguardManager
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.quicksettings.TileService
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import page.sharath.aato.AatoApp

/**
 * Coordinates Aato's OS control surfaces (Shizuku-only architecture — zero Accessibility Service):
 * - Lockscreen hard gate (`isDeviceLocked`)
 * - 1-tap Hide Developer Options (`DEVELOPMENT_SETTINGS_ENABLED` via `WRITE_SECURE_SETTINGS` without
 *   disabling `adb_wifi_enabled`, keeping the active `shizuku_server` alive)
 * - Notification Listener binding sync
 * - Post-run idle teardown (disconnects `UiAutomation` so `accessibility_enabled` returns to `0`
 *   and refreshes the live Notification Shade Dock)
 */
object AatoControlManager {
    private const val TAG = "AatoControlManager"
    private const val SECURE_ENABLED_NOTIF_LISTENERS = "enabled_notification_listeners"

    fun notifComponent(ctx: Context): ComponentName =
        ComponentName(ctx.packageName, AatoNotificationListener::class.java.name)

    fun isDeviceLocked(ctx: Context): Boolean {
        val km = ctx.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager ?: return false
        return km.isKeyguardLocked || km.isDeviceLocked
    }

    fun hasSecureSettingsPermission(ctx: Context): Boolean =
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.WRITE_SECURE_SETTINGS) ==
            PackageManager.PERMISSION_GRANTED

    /**
     * Returns true when `Settings.Global.DEVELOPMENT_SETTINGS_ENABLED` is `0` (Developer Options hidden).
     */
    fun isDeveloperOptionsHidden(ctx: Context): Boolean = runCatching {
        Settings.Global.getInt(ctx.contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 1) == 0
    }.getOrDefault(false)

    /**
     * Flips ONLY `Settings.Global.DEVELOPMENT_SETTINGS_ENABLED` (`0` = hidden, `1` = visible)
     * without touching `adb_enabled` or `adb_wifi_enabled`. On stock Android 12–16 this hides
     * Developer Options from apps checking `DEVELOPMENT_SETTINGS_ENABLED` while leaving an
     * already-running `shizuku_server` daemon alive.
     */
    fun setDeveloperOptionsHidden(ctx: Context, hide: Boolean): Boolean {
        val appCtx = ctx.applicationContext
        if (!hasSecureSettingsPermission(appCtx)) {
            if (!ShizukuGrantHelper.grantWriteSecureSettingsSync(appCtx)) {
                return false
            }
        }
        val ok = runCatching {
            Settings.Global.putInt(
                appCtx.contentResolver,
                Settings.Global.DEVELOPMENT_SETTINGS_ENABLED,
                if (hide) 0 else 1,
            )
            true
        }.onFailure { err ->
            Log.w(TAG, "Failed to update development_settings_enabled=$hide", err)
        }.getOrDefault(false)
        if (ok) {
            requestTileRefresh(appCtx)
            AatoShadeController.sync(appCtx)
        }
        return ok
    }

    fun isNotificationAccessGranted(ctx: Context): Boolean {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        val grantedByNm = runCatching {
            nm?.isNotificationListenerAccessGranted(notifComponent(ctx)) == true
        }.getOrDefault(false)
        if (grantedByNm) return true
        val grantedByCompat = runCatching {
            ctx.packageName in NotificationManagerCompat.getEnabledListenerPackages(ctx)
        }.getOrDefault(false)
        if (grantedByCompat) return true
        val raw = runCatching {
            Settings.Secure.getString(ctx.contentResolver, SECURE_ENABLED_NOTIF_LISTENERS)
        }.getOrNull().orEmpty()
        return raw.contains(ctx.packageName)
    }

    fun syncNotificationListenerBinding(ctx: Context): Boolean {
        val granted = isNotificationAccessGranted(ctx)
        if (granted && !AatoNotificationListener.connected.value) {
            runCatching {
                NotificationListenerService.requestRebind(notifComponent(ctx))
            }.onFailure { err ->
                Log.w(TAG, "requestRebind for AatoNotificationListener failed", err)
            }
        }
        return granted
    }

    fun openNotificationListenerSettingsForAato(ctx: Context) {
        val appCtx = ctx.applicationContext
        val key = notifComponent(appCtx).flattenToString()
        val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            putExtra(":settings:fragment_args_key", key)
            putExtra(
                ":settings:show_fragment_args",
                Bundle().apply { putString(":settings:fragment_args_key", key) },
            )
        }
        runCatching { appCtx.startActivity(intent) }
    }

    /**
     * Called whenever an agent run or MCP session ends, stops, or times out.
     * Immediately disconnects remote `UiAutomation` so `accessibility_enabled` returns to `0`
     * and restores the live Notification Shade Dock.
     */
    fun releaseAfterRunIfIdle(ctx: Context) {
        val agentRunning = AatoApp.instance.liveState.value.running
        val mcpRunning = AatoMcpService.state.value.running
        if (agentRunning || mcpRunning) return

        ShizukuControlClient.disconnectAutomationIfConnected()
        requestTileRefresh(ctx)
        AatoShadeController.sync(ctx)
    }

    fun requestTileRefresh(ctx: Context) {
        runCatching {
            TileService.requestListeningState(ctx, ComponentName(ctx, AatoTileService::class.java))
            TileService.requestListeningState(ctx, ComponentName(ctx, AatoDevHideTileService::class.java))
        }
    }
}
