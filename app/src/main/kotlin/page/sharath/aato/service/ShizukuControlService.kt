package page.sharath.aato.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.app.UiAutomation
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.annotation.Keep
import org.json.JSONArray
import org.json.JSONObject
import page.sharath.aato.core.MidChainGuard
import page.sharath.aato.core.PolicyGuard
import page.sharath.aato.core.ScreenTreePruner
import page.sharath.aato.core.ScrollHelper
import page.sharath.aato.core.SetOfMarkLayout
import page.sharath.aato.core.StructuralUiSettle
import page.sharath.aato.core.SurfaceDriver
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.lang.reflect.InvocationTargetException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
import kotlin.system.exitProcess

/**
 * Tier-2 Zero-Accessibility Shizuku UserService (`UID 2000` shell process).
 *
 * Uses Android's privileged `UiAutomation` + `UiAutomationConnection` directly so aato NEVER
 * writes to `Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES` and keeps `AatoAccessibilityService`
 * permanently disabled & hidden in `PackageManager`.
 *
 * Key properties empirically verified on Android 16 (API 36):
 * - `ENABLED_ACCESSIBILITY_SERVICES` stays empty & `getEnabledAccessibilityServiceList()` stays
 *   empty even DURING active runs (`BANK_FULL_RASP_PASSED`).
 * - Immediately disconnects `UiAutomation` when idle (`disconnectAutomation()` + 45s safety
 *   watchdog) so `Settings.Secure.ACCESSIBILITY_ENABLED` returns to `0`.
 * - Full parity with `:core` (`PolicyGuard`, `ScreenTreePruner`, `ScrollHelper`, `SetOfMarkLayout`,
 *   `StructuralUiSettle`, `MidChainGuard`).
 */
@Keep
class ShizukuControlService : IShizukuControlService.Stub {

    private val ctx: Context?
    private val policy = PolicyGuard()
    private val uaLock = Any()

    private var handlerThread: HandlerThread? = null
    private var uiAutomation: UiAutomation? = null
    private var uiAutomationConnection: Any? = null
    private var lastDisconnectAtMs: Long = 0L

    @Volatile
    private var lastKnownScreenSize: Pair<Int, Int>? = null

    private val watchdogExec = Executors.newSingleThreadScheduledExecutor()
    private var idleDisconnectTask: ScheduledFuture<*>? = null

    private val refBounds = ConcurrentHashMap<String, SurfaceDriver.Bounds>()
    private val refLabels = ConcurrentHashMap<String, String>()
    private val refPackages = ConcurrentHashMap<String, String>()
    private val refNodes = ConcurrentHashMap<String, AccessibilityNodeInfo>()
    private val refMeta = ConcurrentHashMap<String, Pair<String, String>>()
    private val appLabelCache = ConcurrentHashMap<String, String>()

    @Volatile
    private var lastPrunedElements: List<SurfaceDriver.ElementInfo> = emptyList()

    @Volatile
    private var lastForegroundPackage: String = ""

    @Keep
    constructor() : super() {
        this.ctx = null
    }

    @Keep
    constructor(context: Context) : super() {
        this.ctx = context
    }

    override fun destroy() {
        disconnectAutomation()
        runCatching { watchdogExec.shutdownNow() }
        exitProcess(0)
    }

    override fun ping(): String = "pong:uid=${Process.myUid()}:api=${Build.VERSION.SDK_INT}"

    private fun scheduleIdleDisconnect() {
        synchronized(uaLock) {
            idleDisconnectTask?.cancel(false)
            idleDisconnectTask = watchdogExec.schedule(
                { disconnectAutomation() },
                IDLE_DISCONNECT_MS,
                TimeUnit.MILLISECONDS,
            )
        }
    }

    private fun unwrapCause(t: Throwable): Throwable {
        var cur: Throwable = t
        var hops = 0
        while (cur is InvocationTargetException && cur.targetException != null && hops < 6) {
            cur = cur.targetException
            hops++
        }
        return cur
    }

    /**
     * Ensures no non-parcelable checked exception (such as `InvocationTargetException` or
     * `ReflectiveOperationException`) ever escapes across AIDL Binder — Android's
     * `Parcel.writeException` cannot serialize checked exceptions and silently drops them into an
     * empty reply parcel (`null` return on the client).
     */
    private inline fun <T> runBinderSafe(opName: String, block: () -> T): T = try {
        block()
    } catch (e: SecurityException) {
        throw e
    } catch (e: IllegalStateException) {
        throw e
    } catch (e: IllegalArgumentException) {
        throw e
    } catch (t: Throwable) {
        val root = unwrapCause(t)
        Log.w(TAG, "$opName failed", root)
        throw IllegalStateException("$opName failed: ${root.javaClass.simpleName}: ${root.message ?: "unknown"}")
    }

    private fun isDisconnectedAutomationError(t: Throwable): Boolean {
        val root = unwrapCause(t)
        val msg = root.message.orEmpty().lowercase(Locale.ROOT)
        return msg.contains("not connected") ||
            msg.contains("already disconnected") ||
            msg.contains("error while connecting") ||
            msg.contains("uiautomation") ||
            root is android.os.DeadObjectException
    }

    private inline fun <T> withUiAutomation(block: (UiAutomation) -> T): T {
        val firstUa = ensureUiAutomation()
        return try {
            block(firstUa)
        } catch (t: Throwable) {
            if (!isDisconnectedAutomationError(t)) throw t
            Log.w(TAG, "UiAutomation call failed with disconnect error; reconnecting once", unwrapCause(t))
            disconnectAutomation()
            val retryUa = ensureUiAutomation()
            block(retryUa)
        }
    }

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi", "BlockedPrivateApi", "SoonBlockedPrivateApi")
    private fun cleanupConnectionHandles(ua: UiAutomation?, conn: Any?, ht: HandlerThread?) {
        if (ua != null) {
            runCatching {
                val m = UiAutomation::class.java.getDeclaredMethod("disconnect").apply { isAccessible = true }
                m.invoke(ua)
            }.onFailure { Log.w(TAG, "UiAutomation.disconnect failed", unwrapCause(it)) }
        }
        if (conn != null) {
            runCatching {
                val m = conn.javaClass.getDeclaredMethod("disconnect").apply { isAccessible = true }
                m.invoke(conn)
            }
            runCatching {
                val m = conn.javaClass.getDeclaredMethod("shutdown").apply { isAccessible = true }
                m.invoke(conn)
            }
        }
        if (ht != null) {
            runCatching { ht.quitSafely() }
        }
    }

    private fun teardownAutomationLocked() {
        idleDisconnectTask?.cancel(false)
        idleDisconnectTask = null
        clearCachedNodes()
        val ua = uiAutomation
        val conn = uiAutomationConnection
        val ht = handlerThread
        uiAutomation = null
        uiAutomationConnection = null
        handlerThread = null
        if (ua != null || conn != null || ht != null) {
            cleanupConnectionHandles(ua, conn, ht)
            lastDisconnectAtMs = SystemClock.elapsedRealtime()
        }
    }

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi", "BlockedPrivateApi", "SoonBlockedPrivateApi")
    private fun ensureUiAutomation(): UiAutomation = synchronized(uaLock) {
        scheduleIdleDisconnect()
        val existing = uiAutomation
        if (existing != null) {
            val healthy = runCatching { existing.serviceInfo != null }.getOrDefault(false)
            if (healthy) return@synchronized existing
            Log.w(TAG, "Cached UiAutomation unhealthy/disconnected; tearing down before reconnect")
            teardownAutomationLocked()
        }

        // Brief settle after disconnect so Android 12 / HarmonyOS AMS finishes async unregistration
        val sinceDisconnect = SystemClock.elapsedRealtime() - lastDisconnectAtMs
        if (lastDisconnectAtMs > 0L && sinceDisconnect in 0L until POST_DISCONNECT_SETTLE_MS) {
            runCatching { Thread.sleep(POST_DISCONNECT_SETTLE_MS - sinceDisconnect) }
        }

        val retryBackoffsMs = longArrayOf(250L, 600L)
        var lastError: Throwable? = null
        for (attempt in 0..retryBackoffsMs.size) {
            var ht: HandlerThread? = null
            var conn: Any? = null
            var ua: UiAutomation? = null
            try {
                ht = HandlerThread("aato-shizuku-uiauto").apply { start() }
                val connCls = Class.forName("android.app.UiAutomationConnection")
                conn = connCls.getDeclaredConstructor().newInstance()
                val iConnCls = Class.forName("android.app.IUiAutomationConnection")
                val ctor = UiAutomation::class.java.getDeclaredConstructor(Looper::class.java, iConnCls).apply {
                    isAccessible = true
                }
                ua = ctor.newInstance(ht.looper, conn)
                val connectMethod = runCatching {
                    UiAutomation::class.java.getDeclaredMethod("connect", Int::class.javaPrimitiveType).apply {
                        isAccessible = true
                    }
                }.getOrNull()
                if (connectMethod != null) {
                    connectMethod.invoke(ua, 0)
                } else {
                    val noArg = UiAutomation::class.java.getDeclaredMethod("connect").apply { isAccessible = true }
                    noArg.invoke(ua)
                }

                runCatching {
                    val info = ua.serviceInfo
                    if (info != null) {
                        info.flags = info.flags or
                            AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                            AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                            AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
                        info.feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC or
                            AccessibilityServiceInfo.FEEDBACK_SPOKEN
                        ua.serviceInfo = info
                    }
                }
                runCatching { Thread.sleep(50L) }
                handlerThread = ht
                uiAutomationConnection = conn
                uiAutomation = ua
                return@synchronized ua
            } catch (t: Throwable) {
                val root = unwrapCause(t)
                lastError = root
                Log.w(TAG, "ensureUiAutomation attempt ${attempt + 1} failed: ${root.javaClass.simpleName}: ${root.message}")
                cleanupConnectionHandles(ua, conn, ht)
                lastDisconnectAtMs = SystemClock.elapsedRealtime()
                if (attempt < retryBackoffsMs.size) {
                    runCatching { Thread.sleep(retryBackoffsMs[attempt]) }
                }
            }
        }
        val err = lastError
        throw IllegalStateException(
            "UiAutomation connect failed: ${err?.javaClass?.simpleName ?: "Unknown"}: ${err?.message ?: "unavailable"}",
        )
    }

    override fun disconnectAutomation() = synchronized(uaLock) {
        teardownAutomationLocked()
    }

    private fun isDeviceLocked(): Boolean {
        val c = ctx
        if (c != null) {
            val locked = runCatching {
                val km = c.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
                km != null && (km.isKeyguardLocked || km.isDeviceLocked)
            }.getOrDefault(false)
            if (locked) return true
        }
        return false
    }

    private fun screenSize(): Pair<Int, Int> {
        val c = ctx
        if (c != null) {
            // Query live display bounds via DisplayManager + display context so tablet rotation
            // (portrait <-> landscape on MatePad, foldables, etc.) is always reflected immediately.
            val fromDisplayCtx = runCatching {
                val dm = c.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
                val display = dm?.getDisplay(Display.DEFAULT_DISPLAY)
                val wm = if (display != null) {
                    c.createDisplayContext(display).getSystemService(WindowManager::class.java)
                } else {
                    c.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
                }
                val b = wm?.maximumWindowMetrics?.bounds
                if (b != null && b.width() > 0 && b.height() > 0) b.width() to b.height() else null
            }.getOrNull()
            if (fromDisplayCtx != null) {
                lastKnownScreenSize = fromDisplayCtx
                return fromDisplayCtx
            }
        }
        // Fallback via `wm size` + live display rotation when running in a headless app_process
        val parsed = runCatching {
            val proc = Runtime.getRuntime().exec(arrayOf("wm", "size"))
            val out = BufferedReader(InputStreamReader(proc.inputStream)).readText()
            proc.waitFor(2, TimeUnit.SECONDS)
            val matches = Regex("(\\d+)x(\\d+)").findAll(out).toList()
            val m = matches.lastOrNull()
            if (m != null) {
                var w = m.groupValues[1].toInt()
                var h = m.groupValues[2].toInt()
                val rot = runCatching {
                    val dm = c?.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
                    dm?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation
                }.getOrNull()
                if ((rot == Surface.ROTATION_90 || rot == Surface.ROTATION_270) && w > 0 && h > 0) {
                    val tmp = w
                    w = h
                    h = tmp
                }
                w to h
            } else {
                null
            }
        }.getOrNull()
        val pair = parsed ?: lastKnownScreenSize ?: (1080 to 2400)
        lastKnownScreenSize = pair
        return pair
    }

    private fun isRealAppPackage(pkg: String): Boolean =
        pkg.isNotBlank() &&
            pkg != "android" &&
            pkg != "com.android.systemui" &&
            !pkg.contains("inputmethod", ignoreCase = true)

    private fun resolveAppLabel(pkg: String): String {
        if (pkg.isBlank()) return ""
        appLabelCache[pkg]?.let { return it }
        val label = ctx?.let { c ->
            runCatching {
                val ai = c.packageManager.getApplicationInfo(pkg, 0)
                c.packageManager.getApplicationLabel(ai).toString().trim()
            }.getOrNull()
        }.orEmpty().ifBlank { pkg.substringAfterLast('.') }
        appLabelCache[pkg] = label
        return label
    }

    private fun clearCachedNodes() {
        refBounds.clear()
        refLabels.clear()
        refPackages.clear()
        refNodes.clear()
        refMeta.clear()
        lastPrunedElements = emptyList()
    }

    private fun buildState(
        wins: List<AccessibilityWindowInfo>,
        sw: Int,
        sh: Int,
        prefetchedRoots: MutableMap<Int, AccessibilityNodeInfo>,
        ownPackageName: String = "",
    ): SurfaceDriver.SurfaceState {
        var activeAppPkg = ""
        var topAppPkg = ""
        var topAppLayer = Int.MIN_VALUE
        var imeVisible = false
        val screenRect = Rect(0, 0, sw, sh)
        val imeRect = Rect()
        for (w in wins) {
            if (w.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) {
                w.getBoundsInScreen(imeRect)
                if (imeRect.width() > 0 && imeRect.height() >= 80 && Rect.intersects(imeRect, screenRect)) {
                    imeVisible = true
                }
            }
            if (w.type == AccessibilityWindowInfo.TYPE_APPLICATION) {
                val root = prefetchedRoots.getOrPut(w.id) { w.root ?: continue }
                val rootPkg = root.packageName?.toString().orEmpty()
                if (isRealAppPackage(rootPkg) && (ownPackageName.isBlank() || rootPkg != ownPackageName)) {
                    if (w.layer >= topAppLayer) {
                        topAppLayer = w.layer
                        topAppPkg = rootPkg
                    }
                    if (w.isActive) activeAppPkg = rootPkg
                }
            }
        }
        val pkg = activeAppPkg.ifBlank { topAppPkg }.ifBlank { lastForegroundPackage }
        if (pkg.isNotBlank()) lastForegroundPackage = pkg
        return SurfaceDriver.SurfaceState(
            packageName = pkg,
            activityName = "",
            appLabel = resolveAppLabel(pkg),
            displayId = Display.DEFAULT_DISPLAY,
            width = sw,
            height = sh,
            imeVisible = imeVisible,
        )
    }

    private fun stateToJson(state: SurfaceDriver.SurfaceState): JSONObject = JSONObject().apply {
        put("packageName", state.packageName)
        put("activityName", state.activityName)
        put("appLabel", state.appLabel)
        put("displayId", state.displayId)
        put("width", state.width)
        put("height", state.height)
        put("imeVisible", state.imeVisible)
    }

    override fun getStateJson(): String = runBinderSafe("getStateJson") {
        val (sw, sh) = screenSize()
        if (isDeviceLocked()) {
            return@runBinderSafe stateToJson(
                SurfaceDriver.SurfaceState("", "", "", Display.DEFAULT_DISPLAY, sw, sh, false),
            ).toString()
        }
        val wins = withUiAutomation { ua -> ua.windows.orEmpty() }
        val roots = HashMap<Int, AccessibilityNodeInfo>(wins.size.coerceAtLeast(4))
        val st = buildState(wins, sw, sh, roots)
        stateToJson(st).toString()
    }

    override fun captureSnapshotJson(includeAll: Boolean, ownPackageName: String?): String = runBinderSafe("captureSnapshotJson") {
        val t0 = System.nanoTime()
        val ownPkg = ownPackageName.orEmpty()
        val (sw, sh) = screenSize()
        if (isDeviceLocked()) {
            return@runBinderSafe buildBlockedSnapshotJson(
                SurfaceDriver.SurfaceState("", "", "", Display.DEFAULT_DISPLAY, sw, sh, false),
                (System.nanoTime() - t0) / 1e6,
                "Device is locked — aato does not operate on the lockscreen.",
            )
        }
        val rawWins = withUiAutomation { ua -> ua.windows.orEmpty() }
        val prefetchedRoots = HashMap<Int, AccessibilityNodeInfo>(rawWins.size.coerceAtLeast(4))
        val state = buildState(rawWins, sw, sh, prefetchedRoots, ownPackageName = "")
        if (ownPkg.isNotBlank() && state.packageName == ownPkg && !includeAll) {
            return@runBinderSafe buildBlockedSnapshotJson(
                state,
                (System.nanoTime() - t0) / 1e6,
                "Foreground window is aato's own chat UI. Your conversation history is already in your messages — do NOT inspect or scroll aato itself. Use `phone open <app>` or `data ...` instead.",
            )
        }
        if (policy.isBlocked(state.packageName)) {
            return@runBinderSafe buildBlockedSnapshotJson(
                state,
                (System.nanoTime() - t0) / 1e6,
                "Access to ${state.appLabel.ifBlank { state.packageName }} is blocked by aato's safety policy.",
            )
        }

        clearCachedNodes()
        val wins = rawWins.sortedWith(
            compareByDescending<AccessibilityWindowInfo> { it.layer }
                .thenByDescending { it.type == AccessibilityWindowInfo.TYPE_SYSTEM }
                .thenByDescending { it.isFocused }
                .thenByDescending { it.isActive },
        )
        val rawWindows = mutableListOf<ScreenTreePruner.RawWindow>()
        val nodeMap = HashMap<Long, AccessibilityNodeInfo>(256)
        val seq = longArrayOf(0L)
        var totalRawVisited = 0
        val webViewHydrated = booleanArrayOf(false)
        val screenRect = Rect(0, 0, sw, sh)

        for (win in wins) {
            if (win.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY ||
                win.type == AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER
            ) continue
            val root = prefetchedRoots[win.id] ?: win.root ?: continue
            val winPkg = root.packageName?.toString().orEmpty()
            if (policy.isBlocked(winPkg)) continue
            val winBounds = Rect()
            win.getBoundsInScreen(winBounds)
            val kind = mapWindowKind(win.type)
            if (!includeAll && kind == ScreenTreePruner.WindowKind.INPUT_METHOD) {
                rawWindows.add(
                    ScreenTreePruner.RawWindow(
                        windowId = win.id,
                        packageName = winPkg,
                        kind = kind,
                        layer = win.layer,
                        isActive = win.isActive,
                        isFocused = win.isFocused,
                        bounds = SurfaceDriver.Bounds(winBounds.left, winBounds.top, winBounds.right, winBounds.bottom),
                        root = null,
                    ),
                )
                continue
            }
            if (!includeAll && ScreenTreePruner.isThinSystemBarChrome(
                    kind = kind,
                    packageName = winPkg,
                    isFocused = win.isFocused,
                    bounds = SurfaceDriver.Bounds(winBounds.left, winBounds.top, winBounds.right, winBounds.bottom),
                    screenWidth = sw,
                    screenHeight = sh,
                )
            ) continue

            val ancestors = HashSet<AccessibilityNodeInfo>()
            val winRawCount = intArrayOf(0)
            val rawRoot = convertNodeToRaw(
                node = root,
                screenRect = screenRect,
                includeAll = includeAll,
                depth = 0,
                ancestors = ancestors,
                nodeMap = nodeMap,
                seq = seq,
                rawCount = winRawCount,
                webViewHydrated = webViewHydrated,
                maxRawNodes = if (includeAll) 3_000 else 1_800,
            )
            totalRawVisited += winRawCount[0]
            if (rawRoot != null) {
                rawWindows.add(
                    ScreenTreePruner.RawWindow(
                        windowId = win.id,
                        packageName = winPkg,
                        kind = kind,
                        layer = win.layer,
                        isActive = win.isActive,
                        isFocused = win.isFocused,
                        bounds = SurfaceDriver.Bounds(winBounds.left, winBounds.top, winBounds.right, winBounds.bottom),
                        root = rawRoot,
                    ),
                )
            }
        }

        val pruned = ScreenTreePruner.prune(
            windows = rawWindows,
            screenWidth = sw,
            screenHeight = sh,
            includeAll = includeAll,
        )

        val elArr = JSONArray()
        val cachedEls = ArrayList<SurfaceDriver.ElementInfo>(pruned.elements.size)
        for (pe in pruned.elements) {
            val el = pe.element
            cachedEls.add(el)
            refBounds[el.ref] = el.bounds
            refLabels[el.ref] = el.text.ifEmpty { el.contentDesc }
            refPackages[el.ref] = pe.sourcePackage
            refMeta[el.ref] = el.stableUid to el.viewId
            nodeMap[pe.sourceIdentityHash]?.let { src ->
                runCatching { AccessibilityNodeInfo(src) }.getOrNull()?.let { copy ->
                    refNodes[el.ref] = copy
                }
            }
            elArr.put(
                JSONObject().apply {
                    put("ref", el.ref)
                    put("className", el.className)
                    put("text", el.text)
                    put("contentDesc", el.contentDesc)
                    put("viewId", el.viewId)
                    put("left", el.bounds.left)
                    put("top", el.bounds.top)
                    put("right", el.bounds.right)
                    put("bottom", el.bounds.bottom)
                    put("clickable", el.clickable)
                    put("editable", el.editable)
                    put("scrollable", el.scrollable)
                    put("checkable", el.checkable)
                    put("checked", el.checked)
                    put("password", el.password)
                    put("sensitive", el.sensitive)
                    put("enabled", el.enabled)
                    put("focused", el.focused)
                    put("hint", el.hint)
                    put("stateDesc", el.stateDesc)
                    put("windowLayer", el.windowLayer)
                    put("windowType", el.windowType)
                    put("stableUid", el.stableUid)
                    put("scrollAxes", el.scrollAxes)
                },
            )
        }
        lastPrunedElements = cachedEls

        val elapsedMs = (System.nanoTime() - t0) / 1e6
        JSONObject().apply {
            put("state", stateToJson(state))
            put("elements", elArr)
            put("elapsedMs", elapsedMs)
            put("rawNodeCount", totalRawVisited)
            put("blockedByPolicy", false)
            put("droppedByBudget", pruned.stats.droppedByBudget)
        }.toString()
    }

    private fun buildBlockedSnapshotJson(
        state: SurfaceDriver.SurfaceState,
        elapsedMs: Double,
        notice: String,
    ): String = JSONObject().apply {
        put("state", stateToJson(state))
        put("elements", JSONArray())
        put("elapsedMs", elapsedMs)
        put("rawNodeCount", 0)
        put("blockedByPolicy", true)
        put("policyNotice", notice)
        put("droppedByBudget", 0)
    }.toString()

    private fun mapWindowKind(type: Int): ScreenTreePruner.WindowKind = when (type) {
        AccessibilityWindowInfo.TYPE_APPLICATION -> ScreenTreePruner.WindowKind.APPLICATION
        AccessibilityWindowInfo.TYPE_SYSTEM -> ScreenTreePruner.WindowKind.SYSTEM
        AccessibilityWindowInfo.TYPE_INPUT_METHOD -> ScreenTreePruner.WindowKind.INPUT_METHOD
        AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> ScreenTreePruner.WindowKind.ACCESSIBILITY_OVERLAY
        AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER -> ScreenTreePruner.WindowKind.SPLIT_SCREEN_DIVIDER
        else -> ScreenTreePruner.WindowKind.OTHER
    }

    private fun convertNodeToRaw(
        node: AccessibilityNodeInfo,
        screenRect: Rect,
        includeAll: Boolean,
        depth: Int,
        ancestors: HashSet<AccessibilityNodeInfo>,
        nodeMap: HashMap<Long, AccessibilityNodeInfo>,
        seq: LongArray,
        rawCount: IntArray,
        webViewHydrated: BooleanArray,
        maxRawNodes: Int,
    ): ScreenTreePruner.RawScreenNode? {
        if (depth > ScreenTreePruner.MAX_DEPTH || rawCount[0] >= maxRawNodes) return null
        if (!includeAll && depth > 0 && !node.isVisibleToUser) return null
        if (!ancestors.add(node)) return null
        try {
            rawCount[0]++
            var cc = node.childCount
            val clsName = node.className?.toString().orEmpty()
            if (cc == 0 && !webViewHydrated[0] && clsName == "android.webkit.WebView") {
                webViewHydrated[0] = true
                runCatching { Thread.sleep(160L) }
                node.refresh()
                cc = node.childCount
            }

            val rawR = Rect()
            node.getBoundsInScreen(rawR)
            val bounds = SurfaceDriver.Bounds(rawR.left, rawR.top, rawR.right, rawR.bottom)

            val rawText = node.text?.toString()?.trim().orEmpty()
            val rawDesc = node.contentDescription?.toString()?.trim().orEmpty()
            val rawHint = node.hintText?.toString()?.trim().orEmpty()
            val rawStateDesc = node.stateDescription?.toString()?.trim().orEmpty()
            val text = policy.redactSensitiveText(rawText)
            val desc = policy.redactSensitiveText(rawDesc)
            val hint = policy.redactSensitiveText(rawHint)
            val stateDesc = policy.redactSensitiveText(rawStateDesc)
            val viewId = node.viewIdResourceName.orEmpty()

            val actions = runCatching { node.actionList }.getOrNull().orEmpty()
            val hasClickAction = node.isClickable || actions.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }
            val canScrollUp = actions.any { it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.id }
            val canScrollDown = actions.any { it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id }
            val canScrollLeft = actions.any { it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id }
            val canScrollRight = actions.any { it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id }
            val hasScrollAction = node.isScrollable ||
                canScrollUp || canScrollDown || canScrollLeft || canScrollRight ||
                actions.any {
                    it.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD || it.id == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                }
            val scrollAxes = if (hasScrollAction) {
                ScrollHelper.axisFlagSuffix(
                    ScrollHelper.inferAxes(
                        className = clsName,
                        bounds = bounds,
                        screenHeight = screenRect.height(),
                        canScrollUp = canScrollUp,
                        canScrollDown = canScrollDown,
                        canScrollLeft = canScrollLeft,
                        canScrollRight = canScrollRight,
                    ),
                )
            } else {
                ""
            }

            val isSensitive = if (Build.VERSION.SDK_INT >= 34) {
                runCatching { node.isAccessibilityDataSensitive }.getOrDefault(false)
            } else {
                false
            }
            val isPassword = node.isPassword

            val nodeId = ++seq[0]
            nodeMap[nodeId] = node

            val childList = if (cc > 0) ArrayList<ScreenTreePruner.RawScreenNode>(cc) else emptyList()
            if (cc > 0) {
                for (i in 0 until cc) {
                    val child = node.getChild(i) ?: continue
                    val converted = convertNodeToRaw(
                        node = child,
                        screenRect = screenRect,
                        includeAll = includeAll,
                        depth = depth + 1,
                        ancestors = ancestors,
                        nodeMap = nodeMap,
                        seq = seq,
                        rawCount = rawCount,
                        webViewHydrated = webViewHydrated,
                        maxRawNodes = maxRawNodes,
                    )
                    if (converted != null) (childList as ArrayList).add(converted)
                }
            }

            val checkedNow = if (Build.VERSION.SDK_INT >= 36) {
                node.checked == AccessibilityNodeInfo.CHECKED_STATE_TRUE
            } else {
                @Suppress("DEPRECATION")
                node.isChecked
            }

            return ScreenTreePruner.RawScreenNode(
                identityHash = nodeId,
                className = clsName,
                text = if (isPassword) "" else text,
                contentDesc = if (isPassword) "" else desc,
                hint = if (isPassword) "" else hint,
                stateDesc = stateDesc,
                viewId = viewId,
                packageName = node.packageName?.toString().orEmpty(),
                bounds = bounds,
                visibleToUser = node.isVisibleToUser,
                clickable = hasClickAction,
                editable = node.isEditable || clsName.contains("EditText"),
                scrollable = hasScrollAction,
                checkable = node.isCheckable,
                checked = checkedNow,
                password = isPassword,
                sensitive = isSensitive,
                enabled = node.isEnabled,
                focused = node.isFocused,
                scrollAxes = scrollAxes,
                children = childList,
            )
        } finally {
            ancestors.remove(node)
        }
    }

    private fun captureViaScreencap(): Bitmap? {
        var proc: java.lang.Process? = null
        return try {
            proc = ProcessBuilder("/system/bin/screencap", "-p").start()
            val out = ByteArrayOutputStream()
            val reader = Thread {
                runCatching {
                    val buf = ByteArray(16_384)
                    val input = proc.inputStream
                    var total = 0
                    while (total < MAX_SCREENCAP_BYTES) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        total += n
                    }
                }
            }.apply { start() }
            val finished = proc.waitFor(4, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                reader.join(300)
                return null
            }
            reader.join(500)
            val bytes = out.toByteArray()
            if (proc.exitValue() != 0 || bytes.size < 64) {
                null
            } else {
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "screencap -p fallback failed", t)
            null
        } finally {
            runCatching { proc?.destroy() }
        }
    }

    /**
     * Captures the screen via `UiAutomation.takeScreenshot()` first, automatically reconnecting
     * on stale automation errors, and falling back to UID 2000 `/system/bin/screencap -p` when
     * OEM frameworks (e.g. HarmonyOS tablets / multi-window) return null from `takeScreenshot()`.
     */
    private fun captureScreenBitmap(): Bitmap? {
        val fromUa = runCatching {
            withUiAutomation { ua -> ua.takeScreenshot() }
        }.onFailure { err ->
            Log.w(TAG, "UiAutomation.takeScreenshot failed; trying screencap fallback", unwrapCause(err))
        }.getOrNull()
        if (fromUa != null) return fromUa
        return captureViaScreencap()
    }

    override fun captureScreenshotJpeg(maxWidth: Int, quality: Int): ByteArray {
        if (isDeviceLocked()) return ByteArray(0)
        val raw = captureScreenBitmap() ?: return ByteArray(0)
        var swBitmap: Bitmap? = null
        var scaled: Bitmap? = null
        var mutable: Bitmap? = null
        try {
            // UiAutomation.takeScreenshot() returns Bitmap.Config.HARDWARE on Android 12–16;
            // software scaling & Canvas drawing require copying to ARGB_8888 first.
            swBitmap = if (raw.config == Bitmap.Config.HARDWARE) {
                raw.copy(Bitmap.Config.ARGB_8888, false) ?: return ByteArray(0)
            } else {
                raw
            }
            val targetW = maxWidth.coerceIn(240, 1440).coerceAtMost(swBitmap.width)
            val scale = targetW.toFloat() / swBitmap.width.coerceAtLeast(1).toFloat()
            val targetH = (swBitmap.height * scale).roundToInt().coerceAtLeast(1)
            scaled = if (targetW < swBitmap.width) {
                Bitmap.createScaledBitmap(swBitmap, targetW, targetH, true)
            } else {
                swBitmap.copy(Bitmap.Config.ARGB_8888, true)
            }
            mutable = if (scaled.isMutable) {
                scaled
            } else {
                scaled.copy(Bitmap.Config.ARGB_8888, true)
            }
            val out = ByteArrayOutputStream()
            mutable.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(40, 95), out)
            return out.toByteArray()
        } catch (t: Throwable) {
            Log.w(TAG, "captureScreenshotJpeg failed", t)
            return ByteArray(0)
        } finally {
            if (mutable != null && mutable !== scaled && mutable !== swBitmap && mutable !== raw) mutable.recycle()
            if (scaled != null && scaled !== swBitmap && scaled !== raw) scaled.recycle()
            if (swBitmap != null && swBitmap !== raw) swBitmap.recycle()
            raw.recycle()
        }
    }

    override fun captureZoomScreenshotJpeg(
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        maxWidth: Int,
        quality: Int,
    ): ByteArray {
        if (isDeviceLocked()) return ByteArray(0)
        val raw = captureScreenBitmap() ?: return ByteArray(0)
        var swBitmap: Bitmap? = null
        var crop: Bitmap? = null
        var finalBm: Bitmap? = null
        try {
            swBitmap = if (raw.config == Bitmap.Config.HARDWARE) {
                raw.copy(Bitmap.Config.ARGB_8888, false) ?: return ByteArray(0)
            } else {
                raw
            }
            val w = swBitmap.width
            val h = swBitmap.height
            val (px1, py1) = resolvePoint(x1, y1, w, h)
            val (px2, py2) = resolvePoint(x2, y2, w, h)
            val left = minOf(px1, px2).roundToInt().coerceIn(0, (w - 2).coerceAtLeast(0))
            val top = minOf(py1, py2).roundToInt().coerceIn(0, (h - 2).coerceAtLeast(0))
            val right = maxOf(px1, px2).roundToInt().coerceIn(left + 2, w)
            val bottom = maxOf(py1, py2).roundToInt().coerceIn(top + 2, h)
            crop = Bitmap.createBitmap(swBitmap, left, top, right - left, bottom - top)
            val targetW = maxWidth.coerceIn(240, 1440).coerceAtMost(crop.width)
            val scale = targetW.toFloat() / crop.width.coerceAtLeast(1).toFloat()
            val targetH = (crop.height * scale).roundToInt().coerceAtLeast(1)
            finalBm = if (targetW < crop.width) {
                Bitmap.createScaledBitmap(crop, targetW, targetH, true)
            } else {
                crop
            }
            val out = ByteArrayOutputStream()
            finalBm.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(40, 95), out)
            return out.toByteArray()
        } catch (t: Throwable) {
            Log.w(TAG, "captureZoomScreenshotJpeg failed", t)
            return ByteArray(0)
        } finally {
            if (finalBm != null && finalBm !== crop) finalBm.recycle()
            if (crop != null && crop !== swBitmap) crop.recycle()
            if (swBitmap != null && swBitmap !== raw) swBitmap.recycle()
            raw.recycle()
        }
    }

    private fun resolvePoint(rawX: Int, rawY: Int, sw: Int, sh: Int): Pair<Float, Float> {
        val px = if (rawX in 0..1000 && rawY in 0..1000) (rawX / 1000f) * sw else rawX.toFloat()
        val py = if (rawX in 0..1000 && rawY in 0..1000) (rawY / 1000f) * sh else rawY.toFloat()
        return px.coerceIn(1f, (sw - 2).toFloat()) to py.coerceIn(1f, (sh - 2).toFloat())
    }

    private fun injectTouchTap(ua: UiAutomation, x: Float, y: Float, longPress: Boolean): Boolean {
        val downTime = SystemClock.uptimeMillis()
        val holdMs = if (longPress) 650L else 55L
        val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x, y, 0).apply {
            source = InputDevice.SOURCE_TOUCHSCREEN
        }
        val okDown = runCatching { ua.injectInputEvent(down, true) }.getOrDefault(false)
        down.recycle()
        if (!okDown) return false

        if (longPress) {
            runCatching { Thread.sleep(holdMs) }
        } else {
            runCatching { Thread.sleep(24L) }
            val move = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, x, y + 0.5f, 0).apply {
                source = InputDevice.SOURCE_TOUCHSCREEN
            }
            runCatching { ua.injectInputEvent(move, true) }
            move.recycle()
            runCatching { Thread.sleep(24L) }
        }

        val up = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x, y, 0).apply {
            source = InputDevice.SOURCE_TOUCHSCREEN
        }
        val okUp = runCatching { ua.injectInputEvent(up, true) }.getOrDefault(false)
        up.recycle()
        return okUp
    }

    private fun injectSmoothSwipe(
        ua: UiAutomation,
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        durationMs: Long,
    ): Boolean {
        val dur = durationMs.coerceIn(80L, 2_500L)
        val steps = (dur / 16L).toInt().coerceIn(8, 45)
        val stepDelay = (dur / steps).coerceAtLeast(8L)
        val downTime = SystemClock.uptimeMillis()

        val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x1, y1, 0).apply {
            source = InputDevice.SOURCE_TOUCHSCREEN
        }
        if (!runCatching { ua.injectInputEvent(down, true) }.getOrDefault(false)) {
            down.recycle()
            return false
        }
        down.recycle()

        for (i in 1..steps) {
            runCatching { Thread.sleep(stepDelay) }
            val t = i.toFloat() / steps.toFloat()
            // Smooth ease-out curve to avoid overshoot fling glitches
            val eased = 1f - (1f - t) * (1f - t)
            val cx = x1 + (x2 - x1) * eased
            val cy = y1 + (y2 - y1) * eased
            val move = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, cx, cy, 0).apply {
                source = InputDevice.SOURCE_TOUCHSCREEN
            }
            runCatching { ua.injectInputEvent(move, true) }
            move.recycle()
        }

        // Brief dwell at destination to prevent residual inertial fling on lists
        runCatching { Thread.sleep(35L) }
        val up = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x2, y2, 0).apply {
            source = InputDevice.SOURCE_TOUCHSCREEN
        }
        val okUp = runCatching { ua.injectInputEvent(up, true) }.getOrDefault(false)
        up.recycle()
        return okUp
    }

    private fun injectKeyCode(ua: UiAutomation, keyCode: Int): Boolean {
        val now = SystemClock.uptimeMillis()
        val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD)
        val up = KeyEvent(now, now + 20L, KeyEvent.ACTION_UP, keyCode, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD)
        val ok1 = runCatching { ua.injectInputEvent(down, true) }.getOrDefault(false)
        val ok2 = runCatching { ua.injectInputEvent(up, true) }.getOrDefault(false)
        return ok1 && ok2
    }

    override fun tapRef(ref: String, longPress: Boolean, approved: Boolean): String = runBinderSafe("tapRef") {
        if (isDeviceLocked()) return@runBinderSafe "BLOCKED: Device is locked — aato does not operate on the lockscreen."
        val key = ref.trim()
        val label = refLabels[key].orEmpty()
        val pkg = refPackages[key].orEmpty()
        policy.checkActionAllowed(pkg, label, approved)?.let { reason ->
            return@runBinderSafe "BLOCKED: $reason"
        }
        val (sw, sh) = screenSize()
        var bounds = refBounds[key]
        val node = refNodes[key]
        if (node != null && runCatching { node.refresh() }.getOrDefault(false)) {
            val r = Rect()
            node.getBoundsInScreen(r)
            if (r.width() > 0 && r.height() > 0) {
                bounds = SurfaceDriver.Bounds(r.left, r.top, r.right, r.bottom)
                refBounds[key] = bounds
            }
        }
        if (bounds == null) return@runBinderSafe "Unknown ref $key (run `phone snap` first)"

        val cx = bounds.centerX.toFloat().coerceIn(2f, (sw - 2).toFloat())
        val cy = bounds.centerY.toFloat().coerceIn(2f, (sh - 2).toFloat())
        val ok = withUiAutomation { ua -> injectTouchTap(ua, cx, cy, longPress) }
        if (!ok && node != null && !longPress) {
            val clicked = performClickOnNodeOrAncestor(node)
            if (clicked) return@runBinderSafe "Clicked $key ($label)"
        }
        if (ok) {
            "${if (longPress) "Long-pressed" else "Tapped"} $key (${label.take(40)}) at (${cx.roundToInt()},${cy.roundToInt()})"
        } else {
            "Failed to tap $key"
        }
    }

    private fun performClickOnNodeOrAncestor(node: AccessibilityNodeInfo): Boolean {
        var cur: AccessibilityNodeInfo? = node
        var hops = 0
        while (cur != null && hops < 6) {
            val acts = runCatching { cur.actionList }.getOrNull().orEmpty()
            if (cur.isClickable || acts.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }) {
                if (runCatching { cur.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)) {
                    return true
                }
            }
            cur = runCatching { cur.parent }.getOrNull()
            hops++
        }
        return false
    }

    override fun clickRef(ref: String, approved: Boolean): String = runBinderSafe("clickRef") {
        if (isDeviceLocked()) return@runBinderSafe "BLOCKED: Device is locked — aato does not operate on the lockscreen."
        val key = ref.trim()
        val label = refLabels[key].orEmpty()
        val pkg = refPackages[key].orEmpty()
        policy.checkActionAllowed(pkg, label, approved)?.let { reason ->
            return@runBinderSafe "BLOCKED: $reason"
        }
        val node = refNodes[key]
        if (node != null && runCatching { node.refresh() }.getOrDefault(false)) {
            if (performClickOnNodeOrAncestor(node)) {
                return@runBinderSafe "Clicked $key (${label.take(40)})"
            }
        }
        tapRef(key, longPress = false, approved = true)
    }

    override fun tapPoint(x: Int, y: Int, longPress: Boolean): String = runBinderSafe("tapPoint") {
        if (isDeviceLocked()) return@runBinderSafe "BLOCKED: Device is locked — aato does not operate on the lockscreen."
        val (sw, sh) = screenSize()
        val (px, py) = resolvePoint(x, y, sw, sh)
        val ok = withUiAutomation { ua -> injectTouchTap(ua, px, py, longPress) }
        if (ok) {
            "${if (longPress) "Long-pressed" else "Tapped"} (${px.roundToInt()},${py.roundToInt()})"
        } else {
            "Failed to tap ($x,$y)"
        }
    }

    override fun typeInto(ref: String, text: String, clear: Boolean, submit: Boolean): String = runBinderSafe("typeInto") {
        if (isDeviceLocked()) return@runBinderSafe "BLOCKED: Device is locked — aato does not operate on the lockscreen."
        val ua = ensureUiAutomation()
        val key = ref.trim()
        val (sw, sh) = screenSize()
        val node = refNodes[key]
        val bounds = refBounds[key]
        if (node == null && bounds == null) return@runBinderSafe "Unknown ref $key (run `phone snap` first)"

        if (node != null) {
            runCatching { node.refresh() }
            runCatching { node.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
            runCatching { node.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
        } else if (bounds != null) {
            injectTouchTap(ua, bounds.centerX.toFloat().coerceIn(2f, (sw - 2).toFloat()), bounds.centerY.toFloat().coerceIn(2f, (sh - 2).toFloat()), false)
        }
        runCatching { Thread.sleep(120L) }

        var landed = false
        if (node != null) {
            val targetText = if (clear) {
                text
            } else {
                val cur = node.text?.toString().orEmpty()
                val hint = node.hintText?.toString().orEmpty()
                if (cur.isEmpty() || cur == hint) text else "$cur$text"
            }
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, targetText)
            }
            landed = runCatching { node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) }.getOrDefault(false)
        }

        if (!landed) {
            if (clear) {
                // Select-all + backspace fallback
                injectKeyCode(ua, KeyEvent.KEYCODE_DEL)
            }
            // Escape spaces for `input text` shell fallback (UID 2000!)
            val escaped = text.replace(" ", "%s")
            val proc = runCatching { Runtime.getRuntime().exec(arrayOf("input", "text", escaped)) }.getOrNull()
            landed = proc?.waitFor() == 0
        }

        if (submit) {
            runCatching { Thread.sleep(80L) }
            val imeOk = node != null && runCatching {
                node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            }.getOrDefault(false)
            if (!imeOk) {
                injectKeyCode(ua, KeyEvent.KEYCODE_ENTER)
            }
        }
        if (landed) {
            "Typed ${text.length} chars into $key${if (submit) " + submitted" else ""}"
        } else {
            "Failed to type into $key"
        }
    }

    override fun swipe(direction: String, distanceRatio: Float, durationMs: Long, targetRef: String?): String = runBinderSafe("swipe") {
        if (isDeviceLocked()) return@runBinderSafe "BLOCKED: Device is locked — aato does not operate on the lockscreen."
        val (sw, sh) = screenSize()
        val dir = direction.trim().lowercase(Locale.ROOT)
        val rect = targetRef?.takeIf { it.isNotBlank() }?.let { refBounds[it] }
            ?: SurfaceDriver.Bounds(
                (sw * 0.1f).roundToInt(),
                (sh * 0.18f).roundToInt(),
                (sw * 0.9f).roundToInt(),
                (sh * 0.82f).roundToInt(),
            )
        val ratio = distanceRatio.coerceIn(0.25f, 0.85f)
        val cx = rect.centerX.toFloat().coerceIn(20f, (sw - 20).toFloat())
        val cy = rect.centerY.toFloat().coerceIn(20f, (sh - 20).toFloat())
        val spanY = (rect.height * ratio).coerceAtLeast(sh * 0.2f)
        val spanX = (rect.width * ratio).coerceAtLeast(sw * 0.25f)

        val (x1, y1, x2, y2) = when (dir) {
            "up" -> listOf(cx, (cy + spanY / 2f).coerceAtMost(sh - 40f), cx, (cy - spanY / 2f).coerceAtLeast(40f))
            "down" -> listOf(cx, (cy - spanY / 2f).coerceAtLeast(40f), cx, (cy + spanY / 2f).coerceAtMost(sh - 40f))
            "left" -> listOf((cx + spanX / 2f).coerceAtMost(sw - 30f), cy, (cx - spanX / 2f).coerceAtLeast(30f), cy)
            "right" -> listOf((cx - spanX / 2f).coerceAtLeast(30f), cy, (cx + spanX / 2f).coerceAtMost(sw - 30f), cy)
            else -> return@runBinderSafe "Unsupported swipe direction: $direction"
        }
        val ok = withUiAutomation { ua -> injectSmoothSwipe(ua, x1, y1, x2, y2, durationMs.coerceIn(180L, 1_200L)) }
        if (ok) "Swiped $dir" else "Failed to swipe $dir"
    }

    override fun swipeCoords(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): String = runBinderSafe("swipeCoords") {
        if (isDeviceLocked()) return@runBinderSafe "BLOCKED: Device is locked — aato does not operate on the lockscreen."
        val (sw, sh) = screenSize()
        val (px1, py1) = resolvePoint(x1, y1, sw, sh)
        val (px2, py2) = resolvePoint(x2, y2, sw, sh)
        val ok = withUiAutomation { ua -> injectSmoothSwipe(ua, px1, py1, px2, py2, durationMs) }
        if (ok) "Swiped ($x1,$y1)->($x2,$y2)" else "Failed to swipe ($x1,$y1)->($x2,$y2)"
    }

    override fun pressKey(key: String): String = runBinderSafe("pressKey") {
        if (isDeviceLocked()) return@runBinderSafe "BLOCKED: Device is locked — aato does not operate on the lockscreen."
        val normalized = key.trim().lowercase(Locale.ROOT)
        val ok = withUiAutomation { ua ->
            when (normalized) {
                "back" -> ua.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                "home" -> ua.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
                "recents" -> ua.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS)
                "notifications" -> ua.performGlobalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)
                "quick_settings" -> ua.performGlobalAction(AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS)
                "enter" -> injectKeyCode(ua, KeyEvent.KEYCODE_ENTER)
                "del", "backspace" -> injectKeyCode(ua, KeyEvent.KEYCODE_DEL)
                "tab" -> injectKeyCode(ua, KeyEvent.KEYCODE_TAB)
                "escape", "esc" -> injectKeyCode(ua, KeyEvent.KEYCODE_ESCAPE)
                else -> return@runBinderSafe "Unsupported key: $key (use back|home|recents|notifications|enter)"
            }
        }
        if (ok) "Pressed $key" else "Failed key $key"
    }

    override fun tapText(query: String, exact: Boolean, scroll: Boolean, approved: Boolean): String = runBinderSafe("tapText") {
        if (isDeviceLocked()) return@runBinderSafe "BLOCKED: Device is locked — aato does not operate on the lockscreen."
        val needle = query.trim()
        if (needle.isEmpty()) return@runBinderSafe "Empty query"
        val attempts = if (scroll) 5 else 1
        for (i in 0 until attempts) {
            val found = findNodeMatchingText(needle, exact)
            if (found != null) {
                val pkg = found.packageName?.toString().orEmpty()
                val label = found.text?.toString()?.ifBlank { found.contentDescription?.toString() }.orEmpty()
                policy.checkActionAllowed(pkg, label, approved)?.let { reason ->
                    return@runBinderSafe "BLOCKED: $reason"
                }
                val r = Rect()
                found.getBoundsInScreen(r)
                val (sw, sh) = screenSize()
                val ok = withUiAutomation { ua ->
                    injectTouchTap(
                        ua,
                        r.centerX().toFloat().coerceIn(2f, (sw - 2).toFloat()),
                        r.centerY().toFloat().coerceIn(2f, (sh - 2).toFloat()),
                        false,
                    )
                }
                return@runBinderSafe if (ok) "Tapped \"$needle\"" else "Failed to tap \"$needle\""
            }
            if (i < attempts - 1) {
                swipe("up", 0.55f, 360L, null)
                runCatching { Thread.sleep(280L) }
            }
        }
        "Text not found: \"$needle\""
    }

    override fun scrollToText(query: String, direction: String, maxSwipes: Int, targetRef: String?): String = runBinderSafe("scrollToText") {
        if (isDeviceLocked()) return@runBinderSafe "BLOCKED: Device is locked — aato does not operate on the lockscreen."
        val needle = query.trim()
        if (needle.isEmpty()) return@runBinderSafe "Empty query"
        if (peekWindowsForText(needle)) return@runBinderSafe "Found \"$needle\" on screen"
        val limit = maxSwipes.coerceIn(1, 15)
        for (i in 1..limit) {
            swipe(direction, 0.55f, 360L, targetRef)
            runCatching { Thread.sleep(300L) }
            if (peekWindowsForText(needle)) return@runBinderSafe "Found \"$needle\" after $i swipe(s)"
        }
        "Text not found after $limit swipe(s): \"$needle\""
    }

    private fun findNodeMatchingText(query: String, exact: Boolean): AccessibilityNodeInfo? {
        val wins = withUiAutomation { ua -> ua.windows.orEmpty() }
        for (win in wins) {
            if (win.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) continue
            val root = win.root ?: continue
            val stack = ArrayDeque<AccessibilityNodeInfo>()
            val seen = HashSet<AccessibilityNodeInfo>()
            stack.addLast(root)
            var visited = 0
            while (stack.isNotEmpty() && visited < 2000) {
                val n = stack.removeLast()
                if (!seen.add(n)) continue
                visited++
                if (n.isVisibleToUser) {
                    val t = n.text?.toString()?.trim().orEmpty()
                    val d = n.contentDescription?.toString()?.trim().orEmpty()
                    val matches = if (exact) {
                        t.equals(query, ignoreCase = true) || d.equals(query, ignoreCase = true)
                    } else {
                        t.contains(query, ignoreCase = true) || d.contains(query, ignoreCase = true)
                    }
                    if (matches) return n
                }
                for (i in n.childCount - 1 downTo 0) {
                    n.getChild(i)?.let { stack.addLast(it) }
                }
            }
        }
        return null
    }

    override fun peekWindowsForText(query: String): Boolean {
        if (isDeviceLocked()) return false
        val needle = query.trim()
        if (needle.isEmpty()) return false
        return findNodeMatchingText(needle, exact = false) != null
    }

    private fun peekStructuralObservationInternal(): StructuralUiSettle.DigestObservation {
        val (sw, sh) = screenSize()
        val wins = withUiAutomation { ua -> ua.windows.orEmpty() }
        val roots = HashMap<Int, AccessibilityNodeInfo>(wins.size.coerceAtLeast(4))
        val st = buildState(wins, sw, sh, roots)
        val sb = StringBuilder(256)
        sb.append(st.packageName).append('|').append(wins.size)
        var interactiveCount = 0
        var nodeCount = 0
        var hasLoading = false
        for (w in wins) {
            if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION && w.type != AccessibilityWindowInfo.TYPE_SYSTEM) continue
            val root = roots[w.id] ?: w.root ?: continue
            val stack = ArrayDeque<AccessibilityNodeInfo>()
            stack.addLast(root)
            var visited = 0
            while (stack.isNotEmpty() && visited < 220) {
                val n = stack.removeLast()
                visited++
                if (!n.isVisibleToUser) continue
                nodeCount++
                if (n.isClickable || n.isEditable || n.isCheckable) interactiveCount++
                val cls = n.className?.toString().orEmpty()
                if (cls.contains("ProgressBar", ignoreCase = true)) hasLoading = true
                val txt = n.text?.toString()?.trim().orEmpty()
                if (txt.isNotEmpty() && sb.length < 220) {
                    sb.append('|').append(txt.take(24))
                }
                for (i in n.childCount - 1 downTo 0) {
                    n.getChild(i)?.let { stack.addLast(it) }
                }
            }
        }
        return StructuralUiSettle.DigestObservation(
            digest = sb.toString().hashCode().toString(16),
            packageName = st.packageName,
            interactiveCount = interactiveCount,
            meaningfulCount = nodeCount,
            hasLoadingIndicator = hasLoading,
        )
    }

    override fun peekStructuralDigest(): String = runBinderSafe("peekStructuralDigest") {
        if (isDeviceLocked()) return@runBinderSafe ""
        peekStructuralObservationInternal().digest
    }

    override fun peekWindowGuardStateJson(): String = runBinderSafe("peekWindowGuardStateJson") {
        val (sw, sh) = screenSize()
        val wins = withUiAutomation { ua -> ua.windows.orEmpty() }
        val relevant = mutableListOf<Triple<AccessibilityWindowInfo, String, ScreenTreePruner.WindowKind>>()
        val winRect = Rect()
        for (win in wins) {
            if (win.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY ||
                win.type == AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER ||
                win.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD
            ) continue
            val root = win.root ?: continue
            val winPkg = root.packageName?.toString().orEmpty()
            win.getBoundsInScreen(winRect)
            val kind = mapWindowKind(win.type)
            if (ScreenTreePruner.isThinSystemBarChrome(
                    kind,
                    winPkg,
                    win.isFocused,
                    SurfaceDriver.Bounds(winRect.left, winRect.top, winRect.right, winRect.bottom),
                    sw,
                    sh,
                )
            ) continue
            relevant.add(Triple(win, winPkg, kind))
        }
        val ordered = relevant.sortedWith(
            compareByDescending<Triple<AccessibilityWindowInfo, String, ScreenTreePruner.WindowKind>> { it.first.layer }
                .thenByDescending { it.third == ScreenTreePruner.WindowKind.SYSTEM }
                .thenByDescending { it.first.isFocused }
                .thenByDescending { it.first.isActive },
        )
        val activeApp = ordered.firstOrNull { it.third == ScreenTreePruner.WindowKind.APPLICATION && it.first.isActive && it.first.isFocused }
            ?: ordered.firstOrNull { it.third == ScreenTreePruner.WindowKind.APPLICATION && it.first.isActive }
            ?: ordered.firstOrNull { it.third == ScreenTreePruner.WindowKind.APPLICATION }
        val top = ordered.firstOrNull()
        val hasSystemDialog = ordered.any { MidChainGuard.isBlockingSystemDialog(it.third, it.second, it.first.isFocused) }
        val hasHigherLayerPopup = activeApp != null && ordered.any { (w, _, k) ->
            w.id != activeApp.first.id && (w.layer > activeApp.first.layer || k == ScreenTreePruner.WindowKind.SYSTEM)
        }
        JSONObject().apply {
            put("activePackage", activeApp?.second?.ifBlank { lastForegroundPackage } ?: lastForegroundPackage)
            put("topWindowPackage", top?.second.orEmpty())
            put("highestNonImeLayer", top?.first?.layer ?: 0)
            put("hasSystemDialog", hasSystemDialog)
            put("hasHigherLayerPopup", hasHigherLayerPopup)
            put("windowCount", ordered.size)
        }.toString()
    }

    override fun waitForAppLaunchJson(targetPackage: String, timeoutMs: Long): String = runBinderSafe("waitForAppLaunchJson") {
        val res = StructuralUiSettle.waitForAppLaunch(
            targetPackage = targetPackage,
            isCancelled = { false },
            lastEventChangeMs = { 0L },
            observe = { peekStructuralObservationInternal() },
        )
        JSONObject().apply {
            put("targetReached", res.targetReached)
            put("ready", res.ready)
            put("settled", res.settled)
            put("stage", res.stage)
            put("elapsedMs", res.elapsedMs)
            put("samples", res.samples)
            put("finalPackage", res.finalPackage)
        }.toString()
    }

    companion object {
        private const val TAG = "ShizukuControlService"
        private const val IDLE_DISCONNECT_MS = 45_000L
        private const val POST_DISCONNECT_SETTLE_MS = 160L
        private const val MAX_SCREENCAP_BYTES = 24 * 1024 * 1024

        /**
         * Standalone UID 2000 verification entrypoint runnable directly via `app_process`:
         *   `CLASSPATH=<apk> app_process /system/bin page.sharath.aato.service.ShizukuControlService [tap_label]`
         */
        @JvmStatic
        fun main(args: Array<String>) {
            Looper.prepareMainLooper()
            val svc = ShizukuControlService()
            try {
                println("PING=${svc.ping()}")
                val snapStr = svc.captureSnapshotJson(false, "page.sharath.aato.dev")
                val snapJson = JSONObject(snapStr)
                val st = snapJson.getJSONObject("state")
                val els = snapJson.getJSONArray("elements")
                println(
                    "SNAP pkg=${st.getString("packageName")} size=${st.getInt("width")}x${st.getInt("height")} " +
                        "elements=${els.length()} ms=${String.format(Locale.ROOT, "%.1f", snapJson.getDouble("elapsedMs"))}",
                )
                val jpeg = svc.captureScreenshotJpeg(540, 75)
                println("SCREENSHOT bytes=${jpeg.size} jpegHeader=${jpeg.size >= 2 && jpeg[0] == 0xFF.toByte() && jpeg[1] == 0xD8.toByte()}")
                val targetLabel = args.firstOrNull()?.trim().orEmpty()
                if (targetLabel.isNotEmpty()) {
                    var matchedRef: String? = null
                    for (i in 0 until els.length()) {
                        val o = els.getJSONObject(i)
                        val txt = o.optString("text")
                        val desc = o.optString("contentDesc")
                        if (txt.contains(targetLabel, ignoreCase = true) || desc.contains(targetLabel, ignoreCase = true)) {
                            matchedRef = o.getString("ref")
                            break
                        }
                    }
                    if (matchedRef != null) {
                        println("TAP_REF($matchedRef)=${svc.tapRef(matchedRef, false, true)}")
                    } else {
                        println("TAP_TEXT($targetLabel)=${svc.tapText(targetLabel, false, false, true)}")
                    }
                }
                svc.disconnectAutomation()
                println("DISCONNECTED=true")
            } catch (t: Throwable) {
                t.printStackTrace(System.err)
                svc.disconnectAutomation()
                exitProcess(1)
            } finally {
                svc.disconnectAutomation()
            }
            exitProcess(0)
        }
    }
}
