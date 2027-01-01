package page.sharath.aato.driver

import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import page.sharath.aato.AatoApp
import page.sharath.aato.core.AppCatalogHelper
import page.sharath.aato.core.MidChainGuard
import page.sharath.aato.core.StructuralUiSettle
import page.sharath.aato.core.SurfaceDriver
import page.sharath.aato.service.AatoAccessibilityService
import page.sharath.aato.service.AatoControlManager
import page.sharath.aato.service.AatoNotificationListener
import page.sharath.aato.service.ShizukuControlClient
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

    private fun useShizuku(): Boolean = ShizukuControlClient.isEnabledInPrefs()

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

    override fun getState(): SurfaceDriver.SurfaceState {
        if (useShizuku()) return ShizukuControlClient.getState(context)
        return AatoAccessibilityService.instance?.getCurrentState()
            ?: SurfaceDriver.SurfaceState("unknown", "", "", 0, context.resources.displayMetrics.widthPixels, context.resources.displayMetrics.heightPixels, false)
    }

    override fun snapshot(includeAll: Boolean): SurfaceDriver.Snapshot {
        if (useShizuku()) return ShizukuControlClient.snapshot(context, includeAll)
        return requireA11y().captureSnapshot(app.policy, includeAll)
    }

    override fun screenshot(maxWidth: Int, quality: Int): SurfaceDriver.ScreenshotData {
        if (useShizuku()) {
            return ShizukuControlClient.screenshot(context, File(context.filesDir, "memory/scratch"), maxWidth, quality)
        }
        return requireA11y().captureScreenshot(app.policy, File(context.filesDir, "memory/scratch"), maxWidth, quality) { cancelled }
    }

    override fun zoomScreenshot(
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        maxWidth: Int,
        quality: Int,
    ): SurfaceDriver.ScreenshotData {
        if (useShizuku()) {
            return ShizukuControlClient.zoomScreenshot(
                context,
                File(context.filesDir, "memory/scratch"),
                x1,
                y1,
                x2,
                y2,
                maxWidth,
                quality,
            )
        }
        return requireA11y().captureZoomScreenshot(
            policy = app.policy,
            scratchDir = File(context.filesDir, "memory/scratch"),
            x1 = x1,
            y1 = y1,
            x2 = x2,
            y2 = y2,
            maxWidth = maxWidth,
            quality = quality,
            isCancelled = { cancelled },
        )
    }

    override fun tapRef(ref: String, longPress: Boolean): String {
        val approved = approvedForNextAction
        approvedForNextAction = false
        if (useShizuku()) return ShizukuControlClient.requireService(context).tapRef(ref, longPress, approved)
        return requireA11y().tapRef(ref, app.policy, longPress, approved) { cancelled }
    }

    override fun clickRef(ref: String): String {
        val approved = approvedForNextAction
        approvedForNextAction = false
        if (useShizuku()) return ShizukuControlClient.requireService(context).clickRef(ref, approved)
        return requireA11y().clickRef(ref, app.policy, approved) { cancelled }
    }

    override fun tapPoint(x: Int, y: Int, longPress: Boolean): String {
        if (useShizuku()) return ShizukuControlClient.requireService(context).tapPoint(x, y, longPress)
        return requireA11y().tapPoint(x, y, app.policy, longPress) { cancelled }
    }

    override fun typeInto(ref: String, text: String, clear: Boolean, submit: Boolean): String {
        if (useShizuku()) return ShizukuControlClient.requireService(context).typeInto(ref, text, clear, submit)
        return requireA11y().typeInto(ref, text, clear, submit, app.policy) { cancelled }
    }

    override fun swipe(direction: String, distanceRatio: Float, durationMs: Long): String {
        if (useShizuku()) return ShizukuControlClient.requireService(context).swipe(direction, distanceRatio, durationMs, null)
        return requireA11y().swipeSmart(direction, durationMs, app.policy, isCancelled = { cancelled })
    }

    override fun swipeRef(ref: String, direction: String, durationMs: Long): String {
        if (useShizuku()) return ShizukuControlClient.requireService(context).swipe(direction, 0.55f, durationMs, ref)
        return requireA11y().swipeSmart(direction, durationMs, app.policy, targetRef = ref, isCancelled = { cancelled })
    }

    override fun swipeCoords(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): String {
        if (useShizuku()) return ShizukuControlClient.requireService(context).swipeCoords(x1, y1, x2, y2, durationMs)
        return requireA11y().swipeCoords(x1, y1, x2, y2, durationMs, app.policy) { cancelled }
    }

    override fun pressKey(key: String): String {
        if (useShizuku()) return ShizukuControlClient.requireService(context).pressKey(key)
        return requireA11y().pressKey(key) { cancelled }
    }

    override fun tapText(query: String, exact: Boolean, scroll: Boolean): String {
        val approved = approvedForNextAction
        approvedForNextAction = false
        if (useShizuku()) return ShizukuControlClient.requireService(context).tapText(query, exact, scroll, approved)
        return requireA11y().tapText(query, exact, scroll, app.policy, approved) { cancelled }
    }

    override fun scrollToText(query: String, direction: String, maxSwipes: Int, ref: String?): String {
        if (useShizuku()) return ShizukuControlClient.requireService(context).scrollToText(query, direction, maxSwipes, ref)
        return requireA11y().scrollToText(query, direction, maxSwipes, app.policy, targetRef = ref) { cancelled }
    }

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

    companion object {
        private const val APP_CACHE_TTL_MS = 5 * 60 * 1_000L
        private val appCacheLock = Any()

        @Volatile
        private var cachedInstalledApps: List<SurfaceDriver.AppInfo>? = null

        @Volatile
        private var cachedInstalledAppsAtMs: Long = 0L

        @Volatile
        private var packageInvalidatorRegistered: Boolean = false

        private fun invalidateInstalledAppsCache() {
            cachedInstalledApps = null
            cachedInstalledAppsAtMs = 0L
        }

        private fun ensurePackageInvalidator(context: Context) {
            if (packageInvalidatorRegistered) return
            synchronized(appCacheLock) {
                if (packageInvalidatorRegistered) return
                val appCtx = context.applicationContext
                val receiver = object : BroadcastReceiver() {
                    override fun onReceive(c: Context?, intent: Intent?) {
                        invalidateInstalledAppsCache()
                    }
                }
                val pkgFilter = IntentFilter().apply {
                    addAction(Intent.ACTION_PACKAGE_ADDED)
                    addAction(Intent.ACTION_PACKAGE_REMOVED)
                    addAction(Intent.ACTION_PACKAGE_CHANGED)
                    addAction(Intent.ACTION_PACKAGE_REPLACED)
                    addDataScheme("package")
                }
                val localeFilter = IntentFilter(Intent.ACTION_LOCALE_CHANGED)
                runCatching {
                    ContextCompat.registerReceiver(appCtx, receiver, pkgFilter, ContextCompat.RECEIVER_NOT_EXPORTED)
                    ContextCompat.registerReceiver(appCtx, receiver, localeFilter, ContextCompat.RECEIVER_NOT_EXPORTED)
                    packageInvalidatorRegistered = true
                }
            }
        }
    }

    private fun getCachedInstalledApps(): List<SurfaceDriver.AppInfo> {
        ensurePackageInvalidator(context)
        val now = System.currentTimeMillis()
        val existing = cachedInstalledApps
        if (existing != null && (now - cachedInstalledAppsAtMs) < APP_CACHE_TTL_MS) {
            return existing
        }
        return synchronized(appCacheLock) {
            val fresh = cachedInstalledApps
            val checkNow = System.currentTimeMillis()
            if (fresh != null && (checkNow - cachedInstalledAppsAtMs) < APP_CACHE_TTL_MS) {
                return@synchronized fresh
            }
            val pm = context.packageManager
            val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val seen = HashSet<String>(128)
            val built = ArrayList<SurfaceDriver.AppInfo>(128)
            for (ri in pm.queryIntentActivities(mainIntent, 0)) {
                val pkg = ri.activityInfo?.packageName ?: continue
                if (!seen.add(pkg)) continue
                val label = runCatching { ri.loadLabel(pm).toString() }.getOrDefault(pkg)
                built.add(SurfaceDriver.AppInfo(pkg, label))
            }
            cachedInstalledApps = built
            cachedInstalledAppsAtMs = System.currentTimeMillis()
            built
        }
    }

    private fun buildLaunchIntent(pkg: String): Intent? {
        val pm = context.packageManager
        pm.getLaunchIntentForPackage(pkg)?.let { return it }
        val mainIntent = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setPackage(pkg)
        val ri = pm.resolveActivity(mainIntent, 0) ?: return null
        return Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setClassName(ri.activityInfo.packageName, ri.activityInfo.name)
    }

    override fun openApp(nameOrPackage: String): String {
        val query = nameOrPackage.trim()
        if (app.policy.isBlocked(query)) {
            return "BLOCKED: Refusing to open $query (blocked by safety policy)."
        }
        val resolvedPkg = if (query.contains('.') && buildLaunchIntent(query) != null) {
            query
        } else {
            listApps(query).firstOrNull()?.packageName
        } ?: return "App not found: $query (try `phone apps` to list installed apps)"

        if (app.policy.isBlocked(resolvedPkg)) {
            return "BLOCKED: Refusing to open $resolvedPkg (blocked by safety policy)."
        }
        val intent = buildLaunchIntent(resolvedPkg)
            ?: return "No launcher activity for $resolvedPkg"
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        val launchErr = runCatching {
            context.startActivity(intent)
            null
        }.getOrElse { t -> t.message ?: t.javaClass.simpleName }
        if (launchErr != null) {
            return "Could not open $resolvedPkg: $launchErr"
        }

        if (useShizuku()) {
            val lr = ShizukuControlClient.waitForAppLaunch(context, resolvedPkg)
            return when {
                lr == null -> "Opened $resolvedPkg"
                lr.ready -> "Opened $resolvedPkg (ready in ${lr.elapsedMs}ms)"
                else -> "Opened $resolvedPkg (${lr.stage} in ${lr.elapsedMs}ms)"
            }
        }
        val svc = AatoAccessibilityService.instance
        if (svc == null || AatoControlManager.isDeviceLocked(context)) {
            return "Opened $resolvedPkg"
        }
        val lr = svc.waitForAppLaunch(resolvedPkg) { cancelled }
        return when {
            lr.stage == "cancelled" -> "Open cancelled"
            lr.ready -> "Opened $resolvedPkg (ready in ${lr.elapsedMs}ms)"
            else -> "Opened $resolvedPkg (${lr.stage} in ${lr.elapsedMs}ms)"
        }
    }

    override fun openUrl(url: String): String {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        return "Opened $url"
    }

    override fun listApps(query: String?): List<SurfaceDriver.AppInfo> =
        AppCatalogHelper.filterAndRank(
            apps = getCachedInstalledApps(),
            query = query,
            isBlocked = { app.policy.isBlocked(it) },
        )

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
                val matched = if (useShizuku()) {
                    runCatching { ShizukuControlClient.ensureService(context, 1_500L)?.peekWindowsForText(text) == true }
                        .getOrDefault(false)
                } else {
                    AatoAccessibilityService.instance?.peekWindowsForText(text) == true
                }
                if (matched) {
                    return "Text matched: \"$text\""
                }
            }
            Thread.sleep(150L)
        }
        return if (cancelled) "Wait cancelled" else "Wait timed out"
    }

    override fun peekStructuralDigest(): String? {
        if (useShizuku()) {
            return runCatching { ShizukuControlClient.ensureService(context, 1_500L)?.peekStructuralDigest() }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
        }
        return AatoAccessibilityService.instance?.peekStructuralDigest()
    }

    override fun peekWindowGuardState(): MidChainGuard.WindowGuardState? {
        if (useShizuku()) return ShizukuControlClient.peekWindowGuardState(context)
        return AatoAccessibilityService.instance?.peekWindowGuardState()
    }

    override fun waitForUiSettle(actionKind: String, beforeDigest: String?): String {
        if (useShizuku()) {
            val budget = StructuralUiSettle.budgetForAction(actionKind)
            val deadline = System.currentTimeMillis() + budget.maxWaitMs.coerceAtMost(900L)
            var last = beforeDigest.orEmpty()
            var stableCount = 0
            while (!cancelled && System.currentTimeMillis() < deadline) {
                Thread.sleep(100L)
                val cur = peekStructuralDigest().orEmpty()
                if (cur.isNotEmpty() && cur == last && cur != beforeDigest) {
                    stableCount++
                    if (stableCount >= 2) break
                } else {
                    stableCount = 0
                    last = cur
                }
            }
            return if (cancelled) "Settle cancelled" else "Settled(shizuku)"
        }
        val svc = AatoAccessibilityService.instance ?: return waitFor(ms = 320L)
        val budget = StructuralUiSettle.budgetForAction(actionKind)
        val res = StructuralUiSettle.waitUntilSettledObserved(
            budget = budget,
            beforeDigest = beforeDigest,
            isCancelled = { cancelled },
            lastEventChangeMs = { svc.lastUiChangeEpochMs },
            observe = { svc.peekStructuralObservation() },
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
