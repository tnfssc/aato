package page.sharath.aato.service

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import android.service.quicksettings.TileService
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import page.sharath.aato.AatoApp
import page.sharath.aato.R
import page.sharath.aato.core.AccessibilityListCodec
import page.sharath.aato.core.BankingAppMatcher
import page.sharath.aato.ui.MainActivity

/**
 * Coordinates Aato's Accessibility Service lifecycle for banking app compatibility:
 *
 * 1. **On-Demand Screen Control** (when `WRITE_SECURE_SETTINGS` is granted once via ADB/Shizuku):
 *    keeps `AatoAccessibilityService` completely disabled while idle so strict banking apps see
 *    zero active accessibility services, and transparently binds it for active runs / MCP calls.
 * 2. **One-Tap & Auto-Pause** (works on every device with zero ADB permissions):
 *    calls `AccessibilityService.disableSelf()` (or `Settings.Secure` removal) and posts a clean,
 *    non-intrusive notification to resume Screen Control with one tap after banking.
 */
object AatoControlManager {
    private const val TAG = "AatoControlManager"
    const val CHANNEL_BANKING_PAUSED = "aato_banking_paused"
    private const val NOTIF_PAUSED_ID = 4190

    private val lock = Any()

    fun hasSecureSettingsPermission(ctx: Context): Boolean =
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.WRITE_SECURE_SETTINGS) ==
            PackageManager.PERMISSION_GRANTED

    fun adbGrantCommand(ctx: Context): String =
        "adb shell pm grant ${ctx.packageName} android.permission.WRITE_SECURE_SETTINGS"

    fun isServiceEnabledInSettings(ctx: Context): Boolean {
        val raw = runCatching {
            Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        }.getOrNull()
        return AccessibilityListCodec.containsService(
            raw = raw,
            packageName = ctx.packageName,
            className = AatoAccessibilityService::class.java.name,
        )
    }

    fun isProtectedBankingApp(ctx: Context, packageName: String, appLabel: String = ""): Boolean {
        if (packageName.isBlank() || packageName == ctx.packageName) return false
        val prefs = AatoApp.instance.prefs
        return BankingAppMatcher.isProtected(
            packageName = packageName,
            appLabel = appLabel,
            extraProtected = prefs.bankingExtraPackages,
            excluded = prefs.bankingExcludedPackages,
        )
    }

    fun enableServiceViaSecureSettings(ctx: Context): Boolean {
        if (!hasSecureSettingsPermission(ctx)) return false
        return synchronized(lock) {
            runCatching {
                val cr = ctx.contentResolver
                val existing = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
                val updated = AccessibilityListCodec.addService(
                    raw = existing,
                    packageName = ctx.packageName,
                    className = AatoAccessibilityService::class.java.name,
                )
                Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, updated)
                Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
                AatoApp.instance.prefs.bankingPausedByUser = false
                cancelPausedNotification(ctx)
                requestTileRefresh(ctx)
                true
            }.onFailure { err ->
                Log.w(TAG, "Failed to enable accessibility service via WRITE_SECURE_SETTINGS", err)
            }.getOrDefault(false)
        }
    }

    fun disableService(ctx: Context): Boolean = synchronized(lock) {
        AatoAccessibilityService.instance?.overlay?.hideAll()
        if (hasSecureSettingsPermission(ctx)) {
            val ok = runCatching {
                val cr = ctx.contentResolver
                val existing = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
                val removal = AccessibilityListCodec.removeService(
                    raw = existing,
                    packageName = ctx.packageName,
                    className = AatoAccessibilityService::class.java.name,
                )
                Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, removal.updatedValue)
                Settings.Secure.putInt(
                    cr,
                    Settings.Secure.ACCESSIBILITY_ENABLED,
                    if (removal.hasRemainingServices) 1 else 0,
                )
                true
            }.onFailure { err ->
                Log.w(TAG, "Failed to disable accessibility service via WRITE_SECURE_SETTINGS", err)
            }.getOrDefault(false)
            if (ok) {
                requestTileRefresh(ctx)
                return@synchronized true
            }
        }
        val svc = AatoAccessibilityService.instance
        if (svc != null) {
            runCatching { svc.disableSelf() }
            requestTileRefresh(ctx)
            return@synchronized true
        }
        false
    }

    /**
     * Ensures `AatoAccessibilityService` is bound and ready for an active run or MCP call.
     * In On-Demand Mode (with `WRITE_SECURE_SETTINGS`), transparently enables the service and
     * waits for `onServiceConnected()` up to [timeoutMs].
     */
    fun ensureConnectedForRun(ctx: Context, timeoutMs: Long = 3_500L): AatoAccessibilityService? {
        AatoAccessibilityService.instance?.let { svc ->
            svc.setAutomationProfileActive(true)
            return svc
        }
        val prefs = AatoApp.instance.prefs
        if (!prefs.onDemandControlEnabled || !hasSecureSettingsPermission(ctx)) {
            return null
        }
        if (!enableServiceViaSecureSettings(ctx)) return null
        val deadline = System.currentTimeMillis() + timeoutMs.coerceIn(500L, 8_000L)
        while (System.currentTimeMillis() < deadline) {
            val svc = AatoAccessibilityService.instance
            if (svc != null) {
                svc.setAutomationProfileActive(true)
                return svc
            }
            runCatching { Thread.sleep(60L) }
        }
        return AatoAccessibilityService.instance?.also { it.setAutomationProfileActive(true) }
    }

    /**
     * Called when an agent run or MCP session ends, stops, times out, or pauses for user takeover.
     * Always drops high-risk runtime flags (`FLAG_REQUEST_FILTER_KEY_EVENTS`, etc.) when idle,
     * and disables the service completely if On-Demand Mode is active.
     */
    fun releaseAfterRunIfIdle(ctx: Context) {
        val agentRunning = AatoApp.instance.liveState.value.running
        val mcpRunning = AatoMcpService.state.value.running
        if (agentRunning || mcpRunning) return

        AatoAccessibilityService.instance?.setAutomationProfileActive(false)
        val prefs = AatoApp.instance.prefs
        if (prefs.onDemandControlEnabled && hasSecureSettingsPermission(ctx)) {
            disableService(ctx)
        }
    }

    /**
     * Pauses Screen Control immediately for banking apps (works both with and without ADB).
     * Posts a clean notification so the user can resume in one tap when done.
     */
    fun pauseForBanking(ctx: Context, reasonAppLabel: String? = null, postNotification: Boolean = true): Boolean {
        val app = AatoApp.instance
        if (app.liveState.value.running) {
            AatoAgentService.stopActiveRun(ctx)
        }
        app.prefs.bankingPausedByUser = true
        val disabled = disableService(ctx)
        if (postNotification) {
            postPausedNotification(ctx, reasonAppLabel)
        }
        requestTileRefresh(ctx)
        return disabled
    }

    /**
     * Resumes Screen Control from Banking Safe pause.
     * Re-enables immediately via `WRITE_SECURE_SETTINGS` if granted, otherwise opens Android's
     * Accessibility Settings screen directly.
     */
    fun resumeControl(ctx: Context): Boolean {
        AatoApp.instance.prefs.bankingPausedByUser = false
        cancelPausedNotification(ctx)
        if (hasSecureSettingsPermission(ctx)) {
            val ok = enableServiceViaSecureSettings(ctx)
            requestTileRefresh(ctx)
            return ok
        }
        runCatching {
            ctx.startActivity(
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
        requestTileRefresh(ctx)
        return false
    }

    fun onServiceConnected(ctx: Context) {
        AatoApp.instance.prefs.bankingPausedByUser = false
        cancelPausedNotification(ctx)
        requestTileRefresh(ctx)
    }

    fun onServiceDisconnected(ctx: Context) {
        requestTileRefresh(ctx)
    }

    fun requestTileRefresh(ctx: Context) {
        runCatching {
            TileService.requestListeningState(ctx, ComponentName(ctx, AatoTileService::class.java))
            TileService.requestListeningState(ctx, ComponentName(ctx, AatoBankingTileService::class.java))
        }
    }

    fun cancelPausedNotification(ctx: Context) {
        runCatching {
            ctx.getSystemService(NotificationManager::class.java)?.cancel(NOTIF_PAUSED_ID)
        }
    }

    private fun postPausedNotification(ctx: Context, reasonAppLabel: String?) {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_BANKING_PAUSED,
            "Banking safe mode",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Quick resume control when Aato Screen Control is paused for banking apps."
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)

        val canAutoResume = hasSecureSettingsPermission(ctx)
        val resumePi = if (canAutoResume) {
            PendingIntent.getBroadcast(
                ctx,
                4191,
                Intent(ctx, AatoActionReceiver::class.java).setAction(AatoActionReceiver.ACTION_RESUME_CONTROL),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        } else {
            PendingIntent.getActivity(
                ctx,
                4192,
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        }

        val openSettingsPi = PendingIntent.getActivity(
            ctx,
            4193,
            Intent(ctx, MainActivity::class.java)
                .putExtra(MainActivity.EXTRA_OPEN_SHEET, "banking")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val title = if (!reasonAppLabel.isNullOrBlank()) {
            "Paused for $reasonAppLabel"
        } else {
            "Screen Control paused"
        }
        val body = if (canAutoResume) {
            "Banking safe · Tap Resume when done"
        } else {
            "Banking safe · Tap to re-enable in Accessibility"
        }

        val notif = NotificationCompat.Builder(ctx, CHANNEL_BANKING_PAUSED)
            .setSmallIcon(R.drawable.ic_aato_notification)
            .setColor(0xFF34D399.toInt())
            .setContentTitle(title)
            .setContentText(body)
            .setOnlyAlertOnce(true)
            .setAutoCancel(true)
            .setContentIntent(resumePi)
            .addAction(0, if (canAutoResume) "Resume" else "Re-enable", resumePi)
            .addAction(0, "Settings", openSettingsPi)
            .build()

        runCatching { nm.notify(NOTIF_PAUSED_ID, notif) }
    }
}
