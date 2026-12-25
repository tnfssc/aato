package page.sharath.aato.service

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.quicksettings.TileService
import android.util.Log
import android.view.accessibility.AccessibilityManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import page.sharath.aato.AatoApp
import page.sharath.aato.R
import page.sharath.aato.core.AccessibilityListCodec
import page.sharath.aato.core.BankingAppMatcher
import page.sharath.aato.ui.MainActivity
import page.sharath.aato.ui.ResumeControlActivity

/**
 * Coordinates Aato's sensitive OS service lifecycles for full-class banking compatibility and
 * lockscreen privacy:
 *
 * 1. **Lockscreen Hard Gate**: detects keyguard / device lock state (`isDeviceLocked`) so Aato
 *    never draws overlays, binds Accessibility on demand, or reads/touches the lockscreen.
 * 2. **Deep Component Teardown (Zero ADB required)**: during Banking Safe pause or On-Demand idle,
 *    disables Aato's own `AatoAccessibilityService` and `AatoNotificationListener` components in
 *    `PackageManager` (`COMPONENT_ENABLED_STATE_DISABLED`), removing them from
 *    `getEnabledAccessibilityServiceList()`, `getInstalledAccessibilityServiceList()`,
 *    `queryIntentServices()`, and `getPackageInfo(GET_SERVICES)`.
 * 3. **Notification Listener Pause/Resume**: unbinds `AatoNotificationListener` (and removes it from
 *    `enabled_notification_listeners` when `WRITE_SECURE_SETTINGS` is granted), restoring cleanly
 *    via `requestRebind()` on resume.
 * 4. **On-Demand Screen Control**: when `WRITE_SECURE_SETTINGS` is granted once via ADB/Shizuku,
 *    keeps Screen Control off & hidden while idle and transparently enables it only for active tasks.
 */
object AatoControlManager {
    private const val TAG = "AatoControlManager"
    const val CHANNEL_BANKING_PAUSED = "aato_banking_paused_v2"
    private const val LEGACY_CHANNEL_BANKING_PAUSED = "aato_banking_paused"
    private const val NOTIF_PAUSED_ID = 4190
    private const val SECURE_ENABLED_NOTIF_LISTENERS = "enabled_notification_listeners"

    private val lock = Any()

    fun a11yComponent(ctx: Context): ComponentName =
        ComponentName(ctx.packageName, AatoAccessibilityService::class.java.name)

    fun notifComponent(ctx: Context): ComponentName =
        ComponentName(ctx.packageName, AatoNotificationListener::class.java.name)

    fun isDeviceLocked(ctx: Context): Boolean {
        val km = ctx.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager ?: return false
        return km.isKeyguardLocked || km.isDeviceLocked
    }

    fun hasSecureSettingsPermission(ctx: Context): Boolean =
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.WRITE_SECURE_SETTINGS) ==
            PackageManager.PERMISSION_GRANTED

    fun adbGrantCommand(ctx: Context): String =
        "adb shell pm grant ${ctx.packageName} android.permission.WRITE_SECURE_SETTINGS"

    fun isAccessibilityComponentEnabled(ctx: Context): Boolean {
        val state = runCatching {
            ctx.packageManager.getComponentEnabledSetting(a11yComponent(ctx))
        }.getOrDefault(PackageManager.COMPONENT_ENABLED_STATE_DEFAULT)
        return state != PackageManager.COMPONENT_ENABLED_STATE_DISABLED &&
            state != PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER
    }

    fun isNotificationComponentEnabled(ctx: Context): Boolean {
        val state = runCatching {
            ctx.packageManager.getComponentEnabledSetting(notifComponent(ctx))
        }.getOrDefault(PackageManager.COMPONENT_ENABLED_STATE_DEFAULT)
        return state != PackageManager.COMPONENT_ENABLED_STATE_DISABLED &&
            state != PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER
    }

    fun ensureAccessibilityComponentEnabled(ctx: Context, waitForAms: Boolean = false): Boolean = synchronized(lock) {
        val cn = a11yComponent(ctx)
        if (!isAccessibilityComponentEnabled(ctx)) {
            runCatching {
                ctx.packageManager.setComponentEnabledSetting(
                    cn,
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                    PackageManager.DONT_KILL_APP,
                )
            }.onFailure { Log.w(TAG, "Failed to enable accessibility component", it) }
        }
        if (waitForAms) {
            // Wait until AccessibilityManagerService itself has refreshed its installed-service cache
            // (PackageManager updates first; AMS processes ACTION_PACKAGE_CHANGED asynchronously).
            val am = ctx.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
            val deadline = System.currentTimeMillis() + 1_800L
            while (System.currentTimeMillis() < deadline) {
                val inAms = runCatching {
                    am?.installedAccessibilityServiceList?.any { info ->
                        val si = info.resolveInfo?.serviceInfo
                        si?.packageName == ctx.packageName && si.name == AatoAccessibilityService::class.java.name
                    } == true
                }.getOrDefault(false)
                if (inAms) break
                runCatching { Thread.sleep(40L) }
            }
        }
        isAccessibilityComponentEnabled(ctx)
    }

    fun disableAccessibilityComponent(ctx: Context) = synchronized(lock) {
        val cn = a11yComponent(ctx)
        if (isAccessibilityComponentEnabled(ctx)) {
            runCatching {
                ctx.packageManager.setComponentEnabledSetting(
                    cn,
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                    PackageManager.DONT_KILL_APP,
                )
            }.onFailure { Log.w(TAG, "Failed to disable accessibility component", it) }
        }
    }

    fun ensureNotificationComponentEnabled(ctx: Context, waitForPm: Boolean = false): Boolean = synchronized(lock) {
        val cn = notifComponent(ctx)
        if (!isNotificationComponentEnabled(ctx)) {
            runCatching {
                ctx.packageManager.setComponentEnabledSetting(
                    cn,
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                    PackageManager.DONT_KILL_APP,
                )
            }.onFailure { Log.w(TAG, "Failed to enable notification listener component", it) }
            if (waitForPm) {
                val intent = Intent(NotificationListenerService.SERVICE_INTERFACE).setPackage(ctx.packageName)
                val deadline = System.currentTimeMillis() + 400L
                while (System.currentTimeMillis() < deadline) {
                    val found = runCatching {
                        ctx.packageManager.queryIntentServices(intent, 0).isNotEmpty()
                    }.getOrDefault(false)
                    if (found) break
                    runCatching { Thread.sleep(25L) }
                }
            }
        }
        isNotificationComponentEnabled(ctx)
    }

    fun disableNotificationComponent(ctx: Context) = synchronized(lock) {
        val cn = notifComponent(ctx)
        if (isNotificationComponentEnabled(ctx)) {
            runCatching {
                ctx.packageManager.setComponentEnabledSetting(
                    cn,
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                    PackageManager.DONT_KILL_APP,
                )
            }.onFailure { Log.w(TAG, "Failed to disable notification listener component", it) }
        }
    }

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

    fun isNotifListenerEnabledInSettings(ctx: Context): Boolean {
        val raw = runCatching {
            Settings.Secure.getString(ctx.contentResolver, SECURE_ENABLED_NOTIF_LISTENERS)
        }.getOrNull()
        return AccessibilityListCodec.containsService(
            raw = raw,
            packageName = ctx.packageName,
            className = AatoNotificationListener::class.java.name,
        )
    }

    /**
     * Authoritative check for Notification Access on Android 15/16.
     * Uses `NotificationManager.isNotificationListenerAccessGranted` (API 27+) and
     * `NotificationManagerCompat.getEnabledListenerPackages` rather than relying solely on the
     * in-memory `onListenerConnected()` flag or restricted `Settings.Secure` strings.
     */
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
        return isNotifListenerEnabledInSettings(ctx)
    }

    /**
     * If Notification Access is granted in Android Settings but `AatoNotificationListener` is not
     * currently bound (common after APK updates, Doze, or component re-enabling), requests an
     * immediate OS rebind via `NotificationListenerService.requestRebind()`.
     */
    fun syncNotificationListenerBinding(ctx: Context): Boolean {
        val prefs = AatoApp.instance.prefs
        if (prefs.bankingPausedByUser && prefs.pauseNotificationsInBankingSafe) {
            return false
        }
        val granted = isNotificationAccessGranted(ctx)
        if (granted) {
            ensureNotificationComponentEnabled(ctx)
            if (!AatoNotificationListener.connected.value) {
                runCatching {
                    NotificationListenerService.requestRebind(notifComponent(ctx))
                }.onFailure { err ->
                    Log.w(TAG, "requestRebind for AatoNotificationListener failed", err)
                }
            }
        }
        return granted
    }

    /**
     * Opens Android's Accessibility Settings with `:settings:fragment_args_key` deep-link extras
     * so Pixel/AOSP/OneUI jump straight to & highlight "Aato Control".
     */
    fun openAccessibilitySettingsForAato(ctx: Context) {
        ensureAccessibilityComponentEnabled(ctx)
        val key = "${ctx.packageName}/${AatoAccessibilityService::class.java.name}"
        val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(":settings:fragment_args_key", key)
            putExtra(
                ":settings:show_fragment_args",
                Bundle().apply { putString(":settings:fragment_args_key", key) },
            )
        }
        runCatching { ctx.startActivity(intent) }
    }

    fun openNotificationListenerSettingsForAato(ctx: Context) {
        ensureNotificationComponentEnabled(ctx)
        val key = "${ctx.packageName}/${AatoNotificationListener::class.java.name}"
        val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(":settings:fragment_args_key", key)
            putExtra(
                ":settings:show_fragment_args",
                Bundle().apply { putString(":settings:fragment_args_key", key) },
            )
        }
        runCatching { ctx.startActivity(intent) }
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
            ensureAccessibilityComponentEnabled(ctx, waitForAms = true)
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

    fun disableService(
        ctx: Context,
        disableComponent: Boolean = AatoApp.instance.prefs.deepBankingShieldEnabled,
    ): Boolean = synchronized(lock) {
        AatoAccessibilityService.instance?.overlay?.hideAll()
        var disabled = false
        if (hasSecureSettingsPermission(ctx)) {
            disabled = runCatching {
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
        }
        if (!disabled) {
            val svc = AatoAccessibilityService.instance
            if (svc != null) {
                runCatching { svc.disableSelf() }
                disabled = true
            }
        }
        if (disableComponent) {
            disableAccessibilityComponent(ctx)
            disabled = true
        }
        requestTileRefresh(ctx)
        disabled
    }

    fun pauseNotificationListener(
        ctx: Context,
        disableComponent: Boolean = AatoApp.instance.prefs.deepBankingShieldEnabled,
    ) = synchronized(lock) {
        val prefs = AatoApp.instance.prefs
        val currentlyGranted = AatoNotificationListener.connected.value || isNotificationAccessGranted(ctx)
        if (currentlyGranted) {
            prefs.wasNotifListenerEnabledBeforePause = true
        }
        runCatching { AatoNotificationListener.instance?.requestUnbind() }
        if (hasSecureSettingsPermission(ctx)) {
            runCatching {
                val cr = ctx.contentResolver
                val existing = Settings.Secure.getString(cr, SECURE_ENABLED_NOTIF_LISTENERS)
                val removal = AccessibilityListCodec.removeService(
                    raw = existing,
                    packageName = ctx.packageName,
                    className = AatoNotificationListener::class.java.name,
                )
                if (removal.removed) {
                    Settings.Secure.putString(cr, SECURE_ENABLED_NOTIF_LISTENERS, removal.updatedValue)
                }
            }.onFailure { err ->
                Log.w(TAG, "Failed to remove notification listener via WRITE_SECURE_SETTINGS", err)
            }
        }
        if (disableComponent) {
            disableNotificationComponent(ctx)
        }
    }

    fun resumeNotificationListener(ctx: Context) = synchronized(lock) {
        val prefs = AatoApp.instance.prefs
        ensureNotificationComponentEnabled(ctx)
        if (prefs.wasNotifListenerEnabledBeforePause) {
            if (hasSecureSettingsPermission(ctx)) {
                runCatching {
                    val cr = ctx.contentResolver
                    val existing = Settings.Secure.getString(cr, SECURE_ENABLED_NOTIF_LISTENERS)
                    val updated = AccessibilityListCodec.addService(
                        raw = existing,
                        packageName = ctx.packageName,
                        className = AatoNotificationListener::class.java.name,
                    )
                    Settings.Secure.putString(cr, SECURE_ENABLED_NOTIF_LISTENERS, updated)
                }.onFailure { err ->
                    Log.w(TAG, "Failed to restore notification listener via WRITE_SECURE_SETTINGS", err)
                }
            }
            runCatching { NotificationListenerService.requestRebind(notifComponent(ctx)) }
            prefs.wasNotifListenerEnabledBeforePause = false
        }
    }

    /**
     * Ensures `AatoAccessibilityService` is bound and ready for an active run or MCP call.
     * Refuses while the device is on the lockscreen.
     * In On-Demand Mode (with `WRITE_SECURE_SETTINGS`), re-enables the component and binds
     * the service transparently up to [timeoutMs].
     */
    fun ensureConnectedForRun(ctx: Context, timeoutMs: Long = 3_500L): AatoAccessibilityService? {
        if (isDeviceLocked(ctx)) return null

        val prefs = AatoApp.instance.prefs
        val hasPerm = hasSecureSettingsPermission(ctx)
        if (hasPerm && !prefs.onDemandExplicitlyConfigured && !prefs.onDemandControlEnabled) {
            prefs.onDemandControlEnabled = true
        }

        AatoAccessibilityService.instance?.let { svc ->
            svc.setAutomationProfileActive(true)
            return svc
        }
        if (!prefs.onDemandControlEnabled || !hasPerm) {
            return null
        }
        if (!enableServiceViaSecureSettings(ctx)) return null
        val deadline = System.currentTimeMillis() + timeoutMs.coerceIn(500L, 8_000L)
        var retried = false
        val startMs = System.currentTimeMillis()
        while (System.currentTimeMillis() < deadline) {
            val svc = AatoAccessibilityService.instance
            if (svc != null) {
                svc.setAutomationProfileActive(true)
                return svc
            }
            if (!retried && System.currentTimeMillis() - startMs > 900L) {
                retried = true
                enableServiceViaSecureSettings(ctx)
            }
            runCatching { Thread.sleep(60L) }
        }
        return AatoAccessibilityService.instance?.also { it.setAutomationProfileActive(true) }
    }

    /**
     * Called when an agent run or MCP session ends, stops, times out, or pauses for user takeover.
     * Always drops high-risk runtime flags (`FLAG_REQUEST_FILTER_KEY_EVENTS`, etc.) when idle,
     * and tears down Accessibility (plus its PackageManager component when Deep Shield is on)
     * whenever On-Demand Mode is active.
     */
    fun releaseAfterRunIfIdle(ctx: Context) {
        val agentRunning = AatoApp.instance.liveState.value.running
        val mcpRunning = AatoMcpService.state.value.running
        if (agentRunning || mcpRunning) return

        AatoAccessibilityService.instance?.setAutomationProfileActive(false)
        val prefs = AatoApp.instance.prefs
        if (prefs.onDemandControlEnabled && hasSecureSettingsPermission(ctx)) {
            disableService(ctx, disableComponent = prefs.deepBankingShieldEnabled)
        }
    }

    /**
     * Pauses ALL sensitive Aato background surfaces immediately for banking apps (works both
     * with and without ADB):
     * - Stops active agent run if running
     * - Disables `AatoAccessibilityService` (+ PackageManager component when Deep Shield is on)
     * - Unbinds & disables `AatoNotificationListener` when enabled
     * - Posts a clean 1-tap Resume notification
     */
    fun pauseForBanking(ctx: Context, reasonAppLabel: String? = null, postNotification: Boolean = true): Boolean {
        val app = AatoApp.instance
        if (app.liveState.value.running) {
            AatoAgentService.stopActiveRun(ctx)
        }
        app.prefs.bankingPausedByUser = true
        app.prefs.bankingPausedReasonApp = reasonAppLabel.orEmpty()
        val deep = app.prefs.deepBankingShieldEnabled
        val disabled = disableService(ctx, disableComponent = deep)
        if (app.prefs.pauseNotificationsInBankingSafe) {
            pauseNotificationListener(ctx, disableComponent = deep)
        }
        if (postNotification) {
            postPausedNotification(ctx, reasonAppLabel)
        }
        requestTileRefresh(ctx)
        return disabled
    }

    /**
     * Resumes Screen Control & Notification Listener from Banking Safe pause.
     * Re-enables components first, then immediately restores bindings via `WRITE_SECURE_SETTINGS`
     * if granted, or deep-links straight to Aato Control in Android Accessibility Settings.
     */
    fun resumeControl(ctx: Context): Boolean {
        AatoApp.instance.prefs.bankingPausedByUser = false
        AatoApp.instance.prefs.bankingPausedReasonApp = ""
        ensureAccessibilityComponentEnabled(ctx)
        resumeNotificationListener(ctx)
        if (hasSecureSettingsPermission(ctx)) {
            val ok = enableServiceViaSecureSettings(ctx)
            if (ok) cancelPausedNotification(ctx)
            requestTileRefresh(ctx)
            return ok
        }
        // Keep the paused notification until onServiceConnected() confirms Aato Control is back on
        openAccessibilitySettingsForAato(ctx)
        requestTileRefresh(ctx)
        return false
    }

    fun onServiceConnected(ctx: Context) {
        AatoApp.instance.prefs.bankingPausedByUser = false
        AatoApp.instance.prefs.bankingPausedReasonApp = ""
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
        runCatching { nm.deleteNotificationChannel(LEGACY_CHANNEL_BANKING_PAUSED) }
        val channel = NotificationChannel(
            CHANNEL_BANKING_PAUSED,
            "Screen Control paused",
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = "Quick 1-tap shortcut to turn Aato Screen Control back on after banking."
            setSound(null, null)
            enableVibration(false)
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)

        // Direct Activity PendingIntent so Android 15/16 never blocks Accessibility Settings launch
        val resumePi = PendingIntent.getActivity(
            ctx,
            4191,
            Intent(ctx, ResumeControlActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val dismissPi = PendingIntent.getBroadcast(
            ctx,
            4192,
            Intent(ctx, AatoActionReceiver::class.java)
                .setAction(AatoActionReceiver.ACTION_DISMISS_PAUSED_NOTIF),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val canAutoResume = hasSecureSettingsPermission(ctx)
        val title = if (!reasonAppLabel.isNullOrBlank()) {
            "Control paused for $reasonAppLabel"
        } else {
            "Screen Control paused"
        }
        val body = if (canAutoResume) {
            "Safe for banking apps · Tap to turn Control right back on"
        } else {
            "Safe for banking apps · Tap to jump straight to Aato Control"
        }

        val notif = NotificationCompat.Builder(ctx, CHANNEL_BANKING_PAUSED)
            .setSmallIcon(R.drawable.ic_aato_notification)
            .setColor(0xFF34D399.toInt())
            .setContentTitle(title)
            .setContentText(body)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setAutoCancel(canAutoResume)
            .setContentIntent(resumePi)
            .addAction(0, if (canAutoResume) "Turn Control on" else "Turn back on", resumePi)
            .addAction(0, "Dismiss", dismissPi)
            .build()

        runCatching { nm.notify(NOTIF_PAUSED_ID, notif) }
    }
}
