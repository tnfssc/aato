package page.sharath.aato.driver

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.provider.Settings
import android.util.Log
import page.sharath.aato.AatoApp
import page.sharath.aato.core.MidChainGuard
import page.sharath.aato.core.StructuralUiSettle
import page.sharath.aato.core.SurfaceDriver
import page.sharath.aato.service.AatoAccessibilityService
import page.sharath.aato.service.AatoControlManager
import page.sharath.aato.service.AatoNotificationListener
import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Tier 1 Android SurfaceDriver built on AatoAccessibilityService + AndroidDataConnectors.
 */
class AndroidSurfaceDriver(
    private val context: Context,
    private val dataConnectors: AndroidDataConnectors = AndroidDataConnectors(context),
) : SurfaceDriver {
    private val app get() = AatoApp.instance
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    var approvedForNextAction: Boolean = false

    @Volatile
    var cancelled: Boolean = false

    private fun requireA11y(): AatoAccessibilityService {
        if (AatoControlManager.isDeviceLocked(context)) {
            throw IllegalStateException("Device is locked — Aato does not operate on the lockscreen.")
        }
        return AatoControlManager.ensureConnectedForRun(context)
            ?: throw IllegalStateException(
                if (app.prefs.bankingPausedByUser) {
                    "Aato Control is paused for banking. Resume it from the notification, Quick Settings, or Settings."
                } else {
                    "Aato Control (Accessibility Service) is not enabled. Enable it in Settings."
                },
            )
    }

    override fun getState(): SurfaceDriver.SurfaceState =
        AatoAccessibilityService.instance?.getCurrentState()
            ?: SurfaceDriver.SurfaceState("unknown", "", "", 0, context.resources.displayMetrics.widthPixels, context.resources.displayMetrics.heightPixels, false)

    override fun snapshot(includeAll: Boolean): SurfaceDriver.Snapshot =
        requireA11y().captureSnapshot(app.policy, includeAll)

    override fun screenshot(maxWidth: Int, quality: Int): SurfaceDriver.ScreenshotData =
        requireA11y().captureScreenshot(app.policy, File(context.filesDir, "memory/scratch"), maxWidth, quality)

    override fun tapRef(ref: String, longPress: Boolean): String {
        val approved = approvedForNextAction
        approvedForNextAction = false
        return requireA11y().tapRef(ref, app.policy, longPress, approved)
    }

    override fun clickRef(ref: String): String {
        val approved = approvedForNextAction
        approvedForNextAction = false
        return requireA11y().clickRef(ref, app.policy, approved)
    }

    override fun tapPoint(x: Int, y: Int, longPress: Boolean): String =
        requireA11y().tapPoint(x, y, app.policy, longPress)

    override fun typeInto(ref: String, text: String, clear: Boolean, submit: Boolean): String =
        requireA11y().typeInto(ref, text, clear, submit, app.policy)

    override fun swipe(direction: String, distanceRatio: Float, durationMs: Long): String =
        requireA11y().swipeSmart(direction, durationMs, app.policy)

    override fun swipeCoords(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): String =
        requireA11y().swipeCoords(x1, y1, x2, y2, durationMs, app.policy)

    override fun pressKey(key: String): String = requireA11y().pressKey(key)

    override fun tapText(query: String, exact: Boolean, scroll: Boolean): String {
        val approved = approvedForNextAction
        approvedForNextAction = false
        return requireA11y().tapText(query, exact, scroll, app.policy, approved)
    }

    override fun scrollToText(query: String, direction: String, maxSwipes: Int): String =
        requireA11y().scrollToText(query, direction, maxSwipes, app.policy)

    override fun readClipboard(): String {
        val result = AtomicReference("")
        val latch = CountDownLatch(1)
        mainHandler.post {
            runCatching {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val text = cm.primaryClip?.takeIf { it.itemCount > 0 }
                    ?.getItemAt(0)
                    ?.coerceToText(context)
                    ?.toString()
                    .orEmpty()
                result.set(text)
            }
            latch.countDown()
        }
        latch.await(2, TimeUnit.SECONDS)
        return result.get()
    }

    override fun writeClipboard(text: String): String {
        val result = AtomicReference("Failed to write clipboard")
        val latch = CountDownLatch(1)
        mainHandler.post {
            runCatching {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val clip = ClipData.newPlainText("aato", text).apply {
                    if (Build.VERSION.SDK_INT >= 33) {
                        description.extras = PersistableBundle().apply {
                            putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                        }
                    }
                }
                cm.setPrimaryClip(clip)
                result.set("Copied ${text.length} chars to clipboard")
            }.onFailure { t ->
                result.set("Failed to write clipboard: ${t.message ?: t.javaClass.simpleName}")
            }
            latch.countDown()
        }
        latch.await(2, TimeUnit.SECONDS)
        return result.get()
    }

    override fun getDeviceInfo(): String = dataConnectors.getDeviceInfo()

    override fun openSettingsPanel(panel: String): String {
        val normalized = panel.trim().lowercase(Locale.ROOT)
        val primaryAction = when (normalized) {
            "wifi", "internet" -> Settings.Panel.ACTION_INTERNET_CONNECTIVITY
            "bt", "bluetooth" -> Settings.ACTION_BLUETOOTH_SETTINGS
            "battery" -> Intent.ACTION_POWER_USAGE_SUMMARY
            "location" -> Settings.ACTION_LOCATION_SOURCE_SETTINGS
            "display" -> Settings.ACTION_DISPLAY_SETTINGS
            "notif", "notifications" -> if (Build.VERSION.SDK_INT >= 33) {
                Settings.ACTION_ALL_APPS_NOTIFICATION_SETTINGS
            } else {
                Settings.ACTION_SETTINGS
            }
            "sound", "volume" -> Settings.ACTION_SOUND_SETTINGS
            "accessibility", "a11y" -> Settings.ACTION_ACCESSIBILITY_SETTINGS
            "app", "apps" -> Settings.ACTION_APPLICATION_SETTINGS
            "storage" -> Settings.ACTION_INTERNAL_STORAGE_SETTINGS
            "date", "time" -> Settings.ACTION_DATE_SETTINGS
            "language", "keyboard" -> Settings.ACTION_LOCALE_SETTINGS
            "about" -> Settings.ACTION_DEVICE_INFO_SETTINGS
            "developer" -> Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS
            "network" -> Settings.ACTION_NETWORK_OPERATOR_SETTINGS
            "security" -> Settings.ACTION_SECURITY_SETTINGS
            "privacy" -> Settings.ACTION_PRIVACY_SETTINGS
            else -> Settings.ACTION_SETTINGS
        }
        val fallbackAction = when (normalized) {
            "wifi", "internet" -> Settings.ACTION_WIFI_SETTINGS
            "battery" -> Settings.ACTION_BATTERY_SAVER_SETTINGS
            "network" -> Settings.ACTION_WIRELESS_SETTINGS
            else -> Settings.ACTION_SETTINGS
        }
        val pm = context.packageManager
        val primaryIntent = Intent(primaryAction).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val started = if (primaryIntent.resolveActivity(pm) != null) {
            runCatching {
                context.startActivity(primaryIntent)
                true
            }.getOrDefault(false)
        } else {
            false
        } || runCatching {
            context.startActivity(Intent(fallbackAction).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        }.getOrDefault(false)
        return if (started) "Opened $normalized settings" else "Failed to open $normalized settings"
    }

    override fun openIntent(uri: String, packageName: String?): String {
        val targetPkg = packageName?.trim()?.takeIf { it.isNotEmpty() }
        if (targetPkg != null && app.policy.isBlocked(targetPkg)) {
            return "BLOCKED: Refusing to open $targetPkg (blocked by safety policy)."
        }
        val pm = context.packageManager
        val targetedIntent = Intent(Intent.ACTION_VIEW, Uri.parse(uri)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (targetPkg != null) setPackage(targetPkg)
        }
        if (targetPkg != null && targetedIntent.resolveActivity(pm) != null) {
            return runCatching {
                context.startActivity(targetedIntent)
                "Opened $uri in $targetPkg"
            }.getOrElse { t ->
                "Failed to open intent '$uri': ${t.message ?: t.javaClass.simpleName}"
            }
        }
        val genericIntent = Intent(Intent.ACTION_VIEW, Uri.parse(uri)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (genericIntent.resolveActivity(pm) == null) {
            return "Failed to open intent '$uri': no app can handle this link"
        }
        return runCatching {
            context.startActivity(genericIntent)
            "Opened $uri"
        }.getOrElse { t ->
            "Failed to open intent '$uri': ${t.message ?: t.javaClass.simpleName}"
        }
    }

    override fun getActiveNotifications(): String = AatoNotificationListener.listActiveJson()

    override fun replyNotification(key: String, text: String): String =
        AatoNotificationListener.replyToKey(key, text)

    override fun openApp(nameOrPackage: String): String {
        val query = nameOrPackage.trim()
        if (app.policy.isBlocked(query)) {
            return "BLOCKED: Refusing to open $query (blocked by safety policy)."
        }
        val pm = context.packageManager
        val resolvedPkg = if (query.contains('.') && pm.getLaunchIntentForPackage(query) != null) {
            query
        } else {
            listApps(query).firstOrNull()?.packageName
        } ?: return "App not found: $query (try `phone apps` to list installed apps)"

        if (app.policy.isBlocked(resolvedPkg)) {
            return "BLOCKED: Refusing to open $resolvedPkg (blocked by safety policy)."
        }
        val intent = pm.getLaunchIntentForPackage(resolvedPkg)
            ?: return "No launcher activity for $resolvedPkg"
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        return "Opened $resolvedPkg"
    }

    override fun openUrl(url: String): String {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        return "Opened $url"
    }

    override fun listApps(query: String?): List<SurfaceDriver.AppInfo> {
        val pm = context.packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val list = pm.queryIntentActivities(mainIntent, 0)
            .map {
                val pkg = it.activityInfo.packageName
                val label = it.loadLabel(pm).toString()
                SurfaceDriver.AppInfo(pkg, label)
            }
            .distinctBy { it.packageName }
            .filter { !app.policy.isBlocked(it.packageName) }

        if (query.isNullOrBlank()) {
            return list.sortedBy { it.label.lowercase() }
        }
        val q = query.trim().lowercase()
        val qCompact = q.replace(Regex("\\s+"), "")
        return list.mapNotNull { info ->
            val lbl = info.label.lowercase()
            val lblCompact = lbl.replace(Regex("\\s+"), "")
            val pkg = info.packageName.lowercase()
            val rank = when {
                lbl == q || pkg == q -> 0
                lbl.startsWith(q) -> 1
                lbl.contains(q) -> 2
                lblCompact.contains(qCompact) -> 3
                pkg.contains(q) || pkg.contains(qCompact) -> 4
                else -> -1
            }
            if (rank >= 0) rank to info else null
        }.sortedWith(compareBy<Pair<Int, SurfaceDriver.AppInfo>> { it.first }.thenBy { it.second.label.length }.thenBy { it.second.label.lowercase() })
            .map { it.second }
    }

    override fun waitFor(ms: Long?, text: String?, packageName: String?): String {
        if (text.isNullOrBlank() && packageName.isNullOrBlank()) {
            val dur = (ms ?: 600L).coerceIn(50L, 15_000L)
            val deadline = System.currentTimeMillis() + dur
            while (!cancelled && System.currentTimeMillis() < deadline) {
                val rem = (deadline - System.currentTimeMillis()).coerceAtMost(100L)
                if (rem > 0L) Thread.sleep(rem)
            }
            return if (cancelled) "Wait cancelled" else "Waited ${dur}ms"
        }
        val deadline = System.currentTimeMillis() + (ms ?: 5_000L).coerceIn(500L, 15_000L)
        while (!cancelled && System.currentTimeMillis() < deadline) {
            val st = getState()
            if (!packageName.isNullOrBlank() && st.packageName.contains(packageName, ignoreCase = true)) {
                return "App matched: ${st.packageName}"
            }
            if (!text.isNullOrBlank()) {
                // Scan accessibility windows directly WITHOUT suspending overlay (eliminates overlay strobe)
                if (AatoAccessibilityService.instance?.peekWindowsForText(text) == true) {
                    return "Text matched: \"$text\""
                }
            }
            Thread.sleep(150L)
        }
        return if (cancelled) "Wait cancelled" else "Wait timed out"
    }

    override fun peekStructuralDigest(): String? =
        AatoAccessibilityService.instance?.peekStructuralDigest()

    override fun peekWindowGuardState(): MidChainGuard.WindowGuardState? =
        AatoAccessibilityService.instance?.peekWindowGuardState()

    override fun waitForUiSettle(actionKind: String, beforeDigest: String?): String {
        val svc = AatoAccessibilityService.instance ?: return waitFor(ms = 320L)
        val budget = StructuralUiSettle.budgetForAction(actionKind)
        val res = StructuralUiSettle.waitUntilSettled(
            budget = budget,
            beforeDigest = beforeDigest,
            isCancelled = { cancelled },
            lastEventChangeMs = { svc.lastUiChangeEpochMs },
            observeDigest = { svc.peekStructuralDigest() },
        )
        Log.i(
            "AatoUiSettle",
            "action=$actionKind settled=${res.settled} ms=${res.elapsedMs} samples=${res.samples} changed=${res.changedFromBefore}",
        )
        return if (cancelled) "Settle cancelled" else "Settled(${res.settled}) in ${res.elapsedMs}ms"
    }

    override fun queryData(source: String, args: List<String>): SurfaceDriver.DataQueryResult =
        dataConnectors.query(source, args)
}
