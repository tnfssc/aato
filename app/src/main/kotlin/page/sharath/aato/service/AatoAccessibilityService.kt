package page.sharath.aato.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.util.Base64
import android.util.Log
import android.view.Display
import android.view.KeyEvent
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import page.sharath.aato.AatoApp
import page.sharath.aato.core.LiveTargetResolver
import page.sharath.aato.core.MidChainGuard
import page.sharath.aato.core.PolicyGuard
import page.sharath.aato.core.ScreenTreePruner
import page.sharath.aato.core.StructuralUiSettle
import page.sharath.aato.core.SurfaceDriver
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Tier 1 on-device Android OS observation & control service.
 *
 * Hardened against real-world banking, super-app, Flutter, React Native, and WebView failure modes:
 * - Suspends overlay windows around every snap/screenshot/tap/swipe (zero `FLAG_WINDOW_IS_OBSCURED` rejections)
 * - Uses `WindowManager.maximumWindowMetrics.bounds` for exact full-screen dimensions
 * - Unified `0..1000` normalized coordinate mapping for vision taps/swipes
 * - Container-aware smart scrolling (finds actual scrollable feed/carousel/WebView, avoids sticky footers)
 * - Clips bounds strictly to visible screen rect and walks clickable ancestors on fallback
 */
class AatoAccessibilityService : AccessibilityService() {
    private val ui = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()

    private val refBounds = ConcurrentHashMap<String, SurfaceDriver.Bounds>()
    private val refLabels = ConcurrentHashMap<String, String>()
    private val refPackages = ConcurrentHashMap<String, String>()
    private val refNodes = ConcurrentHashMap<String, AccessibilityNodeInfo>()
    private val refMeta = ConcurrentHashMap<String, Pair<String, String>>()
    private val appLabelCache = ConcurrentHashMap<String, String>()

    @Volatile
    var lastUiChangeEpochMs: Long = 0L
        private set

    @Volatile
    var lastForegroundPackage: String = ""
        private set

    @Volatile
    var lastForegroundClass: String = ""
        private set

    @Volatile
    private var lastScreenshotAtMs: Long = 0L

    @Volatile
    var automationProfileActive: Boolean = false
        private set

    lateinit var overlay: AatoOverlayController
        private set

    private var lockReceiverRegistered = false
    private val screenLockReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val locked = when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> true
                Intent.ACTION_USER_PRESENT, Intent.ACTION_USER_UNLOCKED -> AatoControlManager.isDeviceLocked(this@AatoAccessibilityService)
                else -> AatoControlManager.isDeviceLocked(this@AatoAccessibilityService)
            }
            if (::overlay.isInitialized) {
                overlay.setOnLockscreen(locked)
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        overlay = AatoOverlayController(this) {
            AatoAgentService.stopActiveRun(this)
        }
        instance = this
        _connected.value = true
        val activeNow = AatoApp.instance.liveState.value.running || AatoMcpService.state.value.running
        setAutomationProfileActive(activeNow)
        AatoControlManager.onServiceConnected(this)
        val pending = AatoApp.instance.consumePendingPrompt()
        if (pending != null) {
            ui.postDelayed({
                AatoAgentService.sendPrompt(
                    context = applicationContext,
                    prompt = pending.prompt,
                    chatId = pending.chatId,
                    imageBase64 = pending.imageBase64,
                    imageMime = pending.imageMime,
                    approveNextAction = pending.approveNextAction,
                    resumingFromBackground = !page.sharath.aato.ui.MainActivity.isForeground,
                    alreadyAppended = true,
                )
            }, 350L)
        }
        val lockFilter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_USER_UNLOCKED)
        }
        runCatching {
            ContextCompat.registerReceiver(this, screenLockReceiver, lockFilter, ContextCompat.RECEIVER_EXPORTED)
            lockReceiverRegistered = true
        }
        overlay.setOnLockscreen(AatoControlManager.isDeviceLocked(this))
        overlay.setInOwnApp(page.sharath.aato.ui.MainActivity.isForeground)
        val curPkg = getCurrentState().packageName
        if (curPkg.isNotBlank() && curPkg != packageName) {
            val isBank = AatoControlManager.isProtectedBankingApp(this, curPkg, resolveAppLabel(curPkg))
            overlay.setInProtectedApp(isBank && AatoApp.instance.prefs.hideOverlayInBankingApps)
        }
    }

    /**
     * Dynamically toggles runtime `AccessibilityServiceInfo.flags` so high-risk flags like
     * `FLAG_REQUEST_FILTER_KEY_EVENTS` (Volume-Down kill switch), `FLAG_INCLUDE_NOT_IMPORTANT_VIEWS`,
     * and `FLAG_REPORT_VIEW_IDS` are ONLY active while an agent run or MCP server is actually running.
     */
    fun setAutomationProfileActive(active: Boolean) {
        automationProfileActive = active
        val info = serviceInfo ?: return
        val desiredFlags = if (active) {
            AccessibilityServiceInfo.DEFAULT or
                AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS or
                AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
        } else {
            val base = AccessibilityServiceInfo.DEFAULT
            if (AatoApp.instance.prefs.floatingBubbleEnabled) {
                base or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            } else {
                base
            }
        }
        if (info.flags != desiredFlags) {
            info.flags = desiredFlags
            runCatching { serviceInfo = info }
        }
    }

    private fun isRealAppPackage(pkg: String): Boolean =
        pkg.isNotBlank() &&
            pkg != "android" &&
            pkg != "com.android.systemui" &&
            !pkg.contains("inputmethod", ignoreCase = true)

    private fun handleForegroundPackageChanged(pkg: String, cls: String) {
        if (pkg == lastForegroundPackage && cls.isEmpty()) return
        lastForegroundPackage = pkg
        if (cls.isNotEmpty()) lastForegroundClass = cls
        val label = resolveAppLabel(pkg)
        val isBank = AatoControlManager.isProtectedBankingApp(this, pkg, label)
        if (::overlay.isInitialized) {
            overlay.setInProtectedApp(isBank && AatoApp.instance.prefs.hideOverlayInBankingApps)
        }
        val idle = !AatoApp.instance.liveState.value.running && !AatoMcpService.state.value.running
        if (isBank && idle && AatoApp.instance.prefs.autoPauseForBankingApps) {
            AatoControlManager.pauseForBanking(this, reasonAppLabel = label)
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val locked = AatoControlManager.isDeviceLocked(this)
        if (::overlay.isInitialized) {
            overlay.setOnLockscreen(locked)
        }
        if (locked) return
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                lastUiChangeEpochMs = System.currentTimeMillis()
                val pkg = event.packageName?.toString().orEmpty()
                // Ignore SystemUI, Android system, IME windows, and our own TYPE_ACCESSIBILITY_OVERLAY events
                val isImeWin = pkg.isNotBlank() &&
                    windows?.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD && it.root?.packageName?.toString() == pkg } == true
                if (isRealAppPackage(pkg) && !isImeWin && pkg != packageName) {
                    handleForegroundPackageChanged(pkg, event.className?.toString().orEmpty())
                } else if (pkg == packageName && page.sharath.aato.ui.MainActivity.isForeground) {
                    lastForegroundPackage = pkg
                    lastForegroundClass = event.className?.toString().orEmpty()
                    if (::overlay.isInitialized) {
                        overlay.setInProtectedApp(false)
                    }
                }
            }
            AccessibilityEvent.TYPE_WINDOWS_CHANGED -> {
                lastUiChangeEpochMs = System.currentTimeMillis()
                if (::overlay.isInitialized && !page.sharath.aato.ui.MainActivity.isForeground) {
                    val imeOpen = windows?.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD } == true
                    overlay.onExternalImeChanged(imeOpen)
                }
            }
        }
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (AatoControlManager.isDeviceLocked(this)) return super.onKeyEvent(event)
        if (event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN &&
            event.action == KeyEvent.ACTION_DOWN
        ) {
            val agentRunning = AatoApp.instance.liveState.value.running
            val mcpRunning = AatoMcpService.state.value.running
            val liveVoice = ::overlay.isInitialized && overlay.isLiveVoiceActive
            if (agentRunning || mcpRunning || liveVoice) {
                if (liveVoice) overlay.stopLiveVoiceMode()
                if (agentRunning) AatoAgentService.stopActiveRun(this)
                if (mcpRunning) AatoMcpService.stopFromKillSwitch(this)
                return true
            }
        }
        return super.onKeyEvent(event)
    }

    override fun onInterrupt() {}

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::overlay.isInitialized) {
            overlay.onScreenMetricsChanged()
        }
    }

    override fun onDestroy() {
        if (lockReceiverRegistered) {
            runCatching { unregisterReceiver(screenLockReceiver) }
            lockReceiverRegistered = false
        }
        if (::overlay.isInitialized) runCatching { overlay.destroy() }
        clearCachedNodes()
        appLabelCache.clear()
        runCatching { executor.shutdownNow() }
        if (instance === this) instance = null
        _connected.value = false
        AatoControlManager.onServiceDisconnected(this)
        super.onDestroy()
    }

    private fun screenSize(): Pair<Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val b = wm.maximumWindowMetrics.bounds
        return b.width().coerceAtLeast(1) to b.height().coerceAtLeast(1)
    }

    fun getCurrentState(): SurfaceDriver.SurfaceState {
        val (sw, sh) = screenSize()
        var activeAppPkg = ""
        var topAppPkg = ""
        var topAppLayer = Int.MIN_VALUE
        var imeVisible = false
        val wins = windows
        if (wins != null) {
            for (w in wins) {
                if (w.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) {
                    imeVisible = true
                }
                if (w.type == AccessibilityWindowInfo.TYPE_APPLICATION) {
                    val rootPkg = w.root?.packageName?.toString().orEmpty()
                    if (isRealAppPackage(rootPkg) && (rootPkg != packageName || page.sharath.aato.ui.MainActivity.isForeground)) {
                        if (w.layer >= topAppLayer) {
                            topAppLayer = w.layer
                            topAppPkg = rootPkg
                        }
                        if (w.isActive) activeAppPkg = rootPkg
                    }
                }
            }
        }
        val pkg = activeAppPkg.ifBlank { topAppPkg }.ifBlank { lastForegroundPackage }
        val appLabel = resolveAppLabel(pkg)
        return SurfaceDriver.SurfaceState(
            packageName = pkg,
            activityName = lastForegroundClass,
            appLabel = appLabel,
            displayId = Display.DEFAULT_DISPLAY,
            width = sw,
            height = sh,
            imeVisible = imeVisible,
        )
    }

    fun captureSnapshot(policy: PolicyGuard, includeAll: Boolean = false): SurfaceDriver.Snapshot =
        overlay.withOverlaySuspended(settleMs = 35L) {
            captureSnapshotInternal(policy, includeAll)
        }

    /**
     * Lightweight read-only scan across live accessibility windows WITHOUT suspending overlays.
     * Used by `waitFor(text)` and `scrollToText()` to prevent floating overlay strobing.
     */
    fun peekWindowsForText(query: String): Boolean {
        if (AatoControlManager.isDeviceLocked(this)) return false
        val needle = query.trim()
        if (needle.isEmpty()) return false
        val wins = windows ?: return false
        for (win in wins) {
            if (win.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) continue
            val root = win.root ?: continue
            val stack = ArrayDeque<AccessibilityNodeInfo>()
            stack.addLast(root)
            var visited = 0
            while (stack.isNotEmpty() && visited < 2000) {
                val node = stack.removeLast()
                visited++
                if (node.isVisibleToUser) {
                    val t = node.text?.toString()
                    if (!t.isNullOrBlank() && t.contains(needle, ignoreCase = true)) return true
                    val d = node.contentDescription?.toString()
                    if (!d.isNullOrBlank() && d.contains(needle, ignoreCase = true)) return true
                    val h = node.hintText?.toString()
                    if (!h.isNullOrBlank() && h.contains(needle, ignoreCase = true)) return true
                }
                for (i in node.childCount - 1 downTo 0) {
                    node.getChild(i)?.let { stack.addLast(it) }
                }
            }
        }
        return false
    }

    private fun captureSnapshotInternal(policy: PolicyGuard, includeAll: Boolean): SurfaceDriver.Snapshot {
        val t0 = System.nanoTime()
        if (AatoControlManager.isDeviceLocked(this)) {
            return SurfaceDriver.Snapshot(
                state = getCurrentState(),
                elements = emptyList(),
                elapsedMs = (System.nanoTime() - t0) / 1e6,
                rawNodeCount = 0,
                blockedByPolicy = true,
                policyNotice = "Device is locked. Aato never inspects or interacts with the lockscreen.",
            )
        }
        if (!automationProfileActive) {
            setAutomationProfileActive(true)
            runCatching { Thread.sleep(50L) }
        }
        val state = getCurrentState()
        if (state.packageName == packageName && !includeAll) {
            return SurfaceDriver.Snapshot(
                state = state,
                elements = emptyList(),
                elapsedMs = (System.nanoTime() - t0) / 1e6,
                rawNodeCount = 0,
                blockedByPolicy = true,
                policyNotice = "Foreground window is Aato's own chat UI. Your conversation history is already in your messages — do NOT inspect or scroll Aato itself. Use `phone open <app>` or `data ...` instead.",
            )
        }
        if (policy.isBlocked(state.packageName)) {
            return SurfaceDriver.Snapshot(
                state = state,
                elements = emptyList(),
                elapsedMs = (System.nanoTime() - t0) / 1e6,
                rawNodeCount = 0,
                blockedByPolicy = true,
                policyNotice = "Access to ${state.appLabel.ifBlank { state.packageName }} is blocked by Aato's safety policy.",
            )
        }

        val (sw, sh) = screenSize()

        clearCachedNodes()
        val wins = (windows ?: emptyList()).sortedWith(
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
            val root = win.root ?: continue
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
            if (!includeAll && isThinSystemBarChrome(kind, winPkg, win.isFocused, winBounds, sh)) {
                continue
            }

            val ancestors = HashSet<AccessibilityNodeInfo>()
            val winRawCount = intArrayOf(0)
            val rawRoot = convertNodeToRaw(
                node = root,
                winPkg = winPkg,
                policy = policy,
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

        val elements = ArrayList<SurfaceDriver.ElementInfo>(pruned.elements.size)
        for (pe in pruned.elements) {
            val el = pe.element
            elements.add(el)
            refBounds[el.ref] = el.bounds
            refLabels[el.ref] = el.text.ifEmpty { el.contentDesc }
            refPackages[el.ref] = pe.sourcePackage
            refMeta[el.ref] = el.stableUid to el.viewId
            nodeMap[pe.sourceIdentityHash]?.let { srcNode ->
                refNodes[el.ref] = AccessibilityNodeInfo(srcNode)
            }
        }

        val elapsedMs = (System.nanoTime() - t0) / 1e6
        val snap = SurfaceDriver.Snapshot(
            state = state,
            elements = elements,
            elapsedMs = elapsedMs,
            rawNodeCount = totalRawVisited,
        )
        Log.i(
            "AatoPerception",
            "pkg=${state.packageName} includeAll=$includeAll raw=$totalRawVisited kept=${elements.size} (I=${pruned.stats.keptInteractive},C=${pruned.stats.keptContext}) collapsed=${pruned.stats.collapsedCardChildren} droppedBudget=${pruned.stats.droppedByBudget} imeSkipped=${pruned.stats.imeWindowSkipped} chars=${snap.toCompactText().length} ms=${String.format(java.util.Locale.ROOT, "%.1f", elapsedMs)}",
        )
        return snap
    }

    private fun isThinSystemBarChrome(
        kind: ScreenTreePruner.WindowKind,
        winPkg: String,
        isFocused: Boolean,
        winBounds: Rect,
        screenHeight: Int,
    ): Boolean {
        if (kind != ScreenTreePruner.WindowKind.SYSTEM || winPkg != "com.android.systemui") return false
        if (isFocused) return false
        return winBounds.bottom <= screenHeight / 8 || winBounds.top >= (screenHeight * 7) / 8
    }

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
        winPkg: String,
        policy: PolicyGuard,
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
                runCatching { Thread.sleep(180L) }
                node.refresh()
                cc = node.childCount
            }

            val rawR = Rect()
            node.getBoundsInScreen(rawR)
            val bounds = SurfaceDriver.Bounds(rawR.left, rawR.top, rawR.right, rawR.bottom)

            val rawText = node.text?.toString()?.trim().orEmpty()
            val rawDesc = node.contentDescription?.toString()?.trim().orEmpty()
            val hint = node.hintText?.toString()?.trim().orEmpty()
            val stateDesc = node.stateDescription?.toString()?.trim().orEmpty()
            val text = policy.redactSensitiveText(rawText)
            val desc = policy.redactSensitiveText(rawDesc)
            val viewId = node.viewIdResourceName.orEmpty()

            val actions = node.actionList
            val hasClickAction = node.isClickable || actions.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }
            val hasScrollAction = node.isScrollable || actions.any {
                it.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD || it.id == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            }
            val isEditable = node.isEditable || clsName.contains("EditText")
            val checkedNow = if (Build.VERSION.SDK_INT >= 36) {
                node.checked == AccessibilityNodeInfo.CHECKED_STATE_TRUE
            } else {
                @Suppress("DEPRECATION")
                node.isChecked
            }

            val children = if (cc > 0) {
                val list = ArrayList<ScreenTreePruner.RawScreenNode>(cc.coerceAtMost(64))
                // Cap per-scrollable-container budget so tall lists/WebViews never starve sibling bottom bars.
                val subBudgetLimit = if (hasScrollAction && !includeAll) {
                    (rawCount[0] + (maxRawNodes / 2).coerceAtLeast(600)).coerceAtMost(maxRawNodes)
                } else {
                    maxRawNodes
                }
                var visibleCollected = 0
                val childRect = Rect()
                for (i in 0 until cc) {
                    if (rawCount[0] >= subBudgetLimit) break
                    if (hasScrollAction && !includeAll && visibleCollected >= 80) break
                    val child = node.getChild(i) ?: continue
                    if (!includeAll) {
                        if (!child.isVisibleToUser) continue
                        if (hasScrollAction) {
                            child.getBoundsInScreen(childRect)
                            if (childRect.width() > 0 && childRect.height() > 0 && !Rect.intersects(childRect, screenRect)) {
                                continue
                            }
                        }
                    }
                    val converted = convertNodeToRaw(
                        node = child,
                        winPkg = winPkg,
                        policy = policy,
                        screenRect = screenRect,
                        includeAll = includeAll,
                        depth = depth + 1,
                        ancestors = ancestors,
                        nodeMap = nodeMap,
                        seq = seq,
                        rawCount = rawCount,
                        webViewHydrated = webViewHydrated,
                        maxRawNodes = subBudgetLimit,
                    )
                    if (converted != null) {
                        list.add(converted)
                        visibleCollected++
                    }
                }
                list
            } else {
                emptyList()
            }

            val idHash = ++seq[0]
            nodeMap[idHash] = node
            return ScreenTreePruner.RawScreenNode(
                identityHash = idHash,
                className = clsName,
                text = text,
                contentDesc = desc,
                hint = hint,
                stateDesc = stateDesc,
                viewId = viewId,
                packageName = node.packageName?.toString().orEmpty().ifBlank { winPkg },
                bounds = bounds,
                clickable = hasClickAction,
                editable = isEditable,
                scrollable = hasScrollAction,
                checkable = node.isCheckable,
                checked = checkedNow,
                enabled = node.isEnabled,
                focused = node.isFocused,
                visibleToUser = node.isVisibleToUser,
                password = node.isPassword,
                sensitive = Build.VERSION.SDK_INT >= 34 && node.isAccessibilityDataSensitive,
                children = children,
            )
        } finally {
            ancestors.remove(node)
        }
    }

    fun captureScreenshot(
        policy: PolicyGuard,
        scratchDir: File,
        maxWidth: Int = 540,
        quality: Int = 75,
    ): SurfaceDriver.ScreenshotData = overlay.withOverlaySuspended(settleMs = 55L) {
        if (AatoControlManager.isDeviceLocked(this)) {
            return@withOverlaySuspended SurfaceDriver.ScreenshotData(
                mimeType = "image/jpeg",
                base64 = "",
                width = 0,
                height = 0,
                isFlagSecureBlack = false,
                error = "Device is locked. Aato never captures screenshots on the lockscreen.",
            )
        }
        val state = getCurrentState()
        if (state.packageName == packageName) {
            return@withOverlaySuspended SurfaceDriver.ScreenshotData(
                mimeType = "image/jpeg",
                base64 = "",
                width = 0,
                height = 0,
                isFlagSecureBlack = false,
                error = "Foreground window is Aato's own chat UI. Open the target app with `phone open <app>` first before taking a screenshot.",
            )
        }
        if (policy.isBlocked(state.packageName)) {
            return@withOverlaySuspended SurfaceDriver.ScreenshotData(
                mimeType = "image/jpeg",
                base64 = "",
                width = 0,
                height = 0,
                isFlagSecureBlack = false,
                error = "Screenshot blocked: ${state.packageName} is in Aato's blocked apps list.",
            )
        }

        // Refresh refs before taking screenshot so Set-of-Mark annotations match live `@eN` tags
        val snapForSom = runCatching { captureSnapshotInternal(policy, includeAll = false) }.getOrNull()

        // Enforce Android's minimum screenshot interval (650ms) to prevent ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT
        val gap = System.currentTimeMillis() - lastScreenshotAtMs
        if (gap in 0 until 650L) {
            runCatching { Thread.sleep(650L - gap) }
        }

        var attempt = takeScreenshotOnce(state, snapForSom, scratchDir, maxWidth, quality)
        if (attempt.second == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
            runCatching { Thread.sleep(600L) }
            attempt = takeScreenshotOnce(state, snapForSom, scratchDir, maxWidth, quality)
        }
        attempt.first
    }

    private fun takeScreenshotOnce(
        state: SurfaceDriver.SurfaceState,
        snapForSom: SurfaceDriver.Snapshot?,
        scratchDir: File,
        maxWidth: Int,
        quality: Int,
    ): Pair<SurfaceDriver.ScreenshotData, Int> {
        val latch = CountDownLatch(1)
        val resultRef = AtomicReference<Pair<SurfaceDriver.ScreenshotData, Int>?>()

        takeScreenshot(
            Display.DEFAULT_DISPLAY,
            executor,
            object : TakeScreenshotCallback {
                override fun onSuccess(result: ScreenshotResult) {
                    try {
                        result.hardwareBuffer.use { hb ->
                            val hw = Bitmap.wrapHardwareBuffer(hb, result.colorSpace)
                            if (hw == null) {
                                resultRef.set(
                                    SurfaceDriver.ScreenshotData(
                                        mimeType = "image/jpeg",
                                        base64 = "",
                                        width = 0,
                                        height = 0,
                                        isFlagSecureBlack = false,
                                        error = "Empty hardware buffer",
                                    ) to -1
                                )
                                return
                            }
                            val sw = hw.copy(Bitmap.Config.ARGB_8888, false)
                            hw.recycle()

                            val nonBlackRatio = sampleCenterNonBlackRatio(sw)
                            if (nonBlackRatio < 0.03) {
                                sw.recycle()
                                resultRef.set(
                                    SurfaceDriver.ScreenshotData(
                                        mimeType = "image/jpeg",
                                        base64 = "",
                                        width = 0,
                                        height = 0,
                                        isFlagSecureBlack = true,
                                        notice = "App window (${state.packageName}) is protected by FLAG_SECURE (black screenshot). Use `phone snap`, `data` connectors, or call `ask`.",
                                    ) to 0
                                )
                                return
                            }

                            val origW = sw.width.coerceAtLeast(1)
                            val origH = sw.height.coerceAtLeast(1)
                            val scaled = if (sw.width > maxWidth) {
                                val nh = Math.round(sw.height * (maxWidth.toFloat() / sw.width.toFloat()))
                                val s = Bitmap.createScaledBitmap(sw, maxWidth, nh, true)
                                sw.recycle()
                                s
                            } else {
                                sw
                            }

                            // Save clean raw screenshot to scratch (and prune oldest beyond 12), then overlay Set-of-Mark `@eN` tags
                            scratchDir.mkdirs()
                            val shotFile = File(scratchDir, "shot-${System.currentTimeMillis()}.jpg")
                            runCatching {
                                ByteArrayOutputStream().use { rawOut ->
                                    scaled.compress(Bitmap.CompressFormat.JPEG, quality, rawOut)
                                    shotFile.writeBytes(rawOut.toByteArray())
                                }
                                scratchDir.listFiles { f -> f.isFile && f.name.startsWith("shot-") && f.name.endsWith(".jpg") }
                                    ?.sortedByDescending { it.lastModified() }
                                    ?.drop(12)
                                    ?.forEach { it.delete() }
                            }

                            val somBmp = scaled.copy(Bitmap.Config.ARGB_8888, true)
                            scaled.recycle()
                            if (snapForSom != null && snapForSom.elements.isNotEmpty()) {
                                drawSetOfMark(somBmp, origW, origH, snapForSom.elements)
                            }

                            val baos = ByteArrayOutputStream()
                            somBmp.compress(Bitmap.CompressFormat.JPEG, quality, baos)
                            val bytes = baos.toByteArray()
                            val w = somBmp.width
                            val h = somBmp.height
                            somBmp.recycle()

                            resultRef.set(
                                SurfaceDriver.ScreenshotData(
                                    mimeType = "image/jpeg",
                                    base64 = Base64.encodeToString(bytes, Base64.NO_WRAP),
                                    width = w,
                                    height = h,
                                    savedPath = "/memory/scratch/${shotFile.name}",
                                ) to 0
                            )
                        }
                    } catch (t: Throwable) {
                        resultRef.set(
                            SurfaceDriver.ScreenshotData(
                                mimeType = "image/jpeg",
                                base64 = "",
                                width = 0,
                                height = 0,
                                isFlagSecureBlack = false,
                                error = "Screenshot failed: ${t.message ?: t.javaClass.simpleName}",
                            ) to -1
                        )
                    } finally {
                        lastScreenshotAtMs = System.currentTimeMillis()
                        latch.countDown()
                    }
                }

                override fun onFailure(errorCode: Int) {
                    lastScreenshotAtMs = System.currentTimeMillis()
                    val data = if (errorCode == ERROR_TAKE_SCREENSHOT_SECURE_WINDOW) {
                        SurfaceDriver.ScreenshotData(
                            mimeType = "image/jpeg",
                            base64 = "",
                            width = 0,
                            height = 0,
                            isFlagSecureBlack = true,
                            notice = "Blocked by FLAG_SECURE window",
                        )
                    } else {
                        val msg = when (errorCode) {
                            ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> "Rate-limited by Android screenshot interval"
                            else -> "Screenshot error code $errorCode"
                        }
                        SurfaceDriver.ScreenshotData(
                            mimeType = "image/jpeg",
                            base64 = "",
                            width = 0,
                            height = 0,
                            isFlagSecureBlack = false,
                            error = msg,
                        )
                    }
                    resultRef.set(data to errorCode)
                    latch.countDown()
                }
            },
        )
        latch.await(5, TimeUnit.SECONDS)
        return resultRef.get() ?: (
            SurfaceDriver.ScreenshotData(
                mimeType = "image/jpeg",
                base64 = "",
                width = 0,
                height = 0,
                isFlagSecureBlack = false,
                error = "Screenshot timed out",
            ) to -2
        )
    }

    /**
     * Lightweight read-only structural SHA-256 digest without suspending overlays.
     * Used by [StructuralUiSettle] to wait until slow screens finish settling cleanly.
     */
    fun peekStructuralDigest(): String {
        if (AatoControlManager.isDeviceLocked(this)) return ""
        val (sw, sh) = screenSize()
        val screenRect = Rect(0, 0, sw, sh)
        val wins = (windows ?: emptyList()).sortedByDescending { it.layer }
        val digestNodes = ArrayList<StructuralUiSettle.DigestNode>(96)
        var topPkg = lastForegroundPackage
        var topPkgAssigned = false
        var visited = 0

        for (win in wins) {
            if (win.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY ||
                win.type == AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER ||
                win.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD
            ) continue
            val root = win.root ?: continue
            val winPkg = root.packageName?.toString().orEmpty()
            val winBounds = Rect()
            win.getBoundsInScreen(winBounds)
            val kind = mapWindowKind(win.type)
            if (isThinSystemBarChrome(kind, winPkg, win.isFocused, winBounds, sh)) {
                continue
            }
            if (!topPkgAssigned && winPkg.isNotBlank() && winPkg != packageName && win.type == AccessibilityWindowInfo.TYPE_APPLICATION) {
                topPkg = winPkg
                topPkgAssigned = true
            }
            val kindName = kind.name
            val stack = ArrayDeque<AccessibilityNodeInfo>()
            stack.addLast(root)
            val rawR = Rect()
            while (stack.isNotEmpty() && visited < 360) {
                val node = stack.removeLast()
                visited++
                if (!node.isVisibleToUser) continue
                node.getBoundsInScreen(rawR)
                val clipped = Rect(rawR)
                val visibleRect = clipped.intersect(screenRect) && clipped.width() >= 4 && clipped.height() >= 4
                if (visibleRect) {
                    val text = node.text?.toString()?.trim().orEmpty()
                    val desc = node.contentDescription?.toString()?.trim().orEmpty()
                    val stateDesc = node.stateDescription?.toString()?.trim().orEmpty()
                    val clickable = node.isClickable
                    val editable = node.isEditable
                    val scrollable = node.isScrollable
                    val checkable = node.isCheckable
                    if (text.isNotEmpty() || desc.isNotEmpty() || clickable || editable || checkable) {
                        val checkedNow = if (Build.VERSION.SDK_INT >= 36) {
                            node.checked == AccessibilityNodeInfo.CHECKED_STATE_TRUE
                        } else {
                            @Suppress("DEPRECATION")
                            node.isChecked
                        }
                        digestNodes.add(
                            StructuralUiSettle.DigestNode(
                                windowType = kindName,
                                windowLayer = win.layer,
                                className = node.className?.toString().orEmpty(),
                                viewId = node.viewIdResourceName.orEmpty(),
                                text = text,
                                contentDesc = desc,
                                stateDesc = stateDesc,
                                normLeft = (clipped.left * 1000) / sw,
                                normTop = (clipped.top * 1000) / sh,
                                normRight = (clipped.right * 1000) / sw,
                                normBottom = (clipped.bottom * 1000) / sh,
                                clickable = clickable,
                                editable = editable,
                                scrollable = scrollable,
                                checkable = checkable,
                                checked = checkedNow,
                                enabled = node.isEnabled,
                            ),
                        )
                    }
                }
                val cc = node.childCount
                for (i in cc - 1 downTo 0) {
                    node.getChild(i)?.let { stack.addLast(it) }
                }
            }
        }
        return StructuralUiSettle.computeNodesDigest(topPkg, digestNodes)
    }

    /**
     * Lightweight read-only window-layer snapshot for [MidChainGuard] (no overlay suspend).
     */
    fun peekWindowGuardState(): MidChainGuard.WindowGuardState {
        val (_, sh) = screenSize()
        val wins = windows ?: emptyList()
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
            if (isThinSystemBarChrome(kind, winPkg, win.isFocused, winRect, sh)) {
                continue
            }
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
        val hasSystemDialog = ordered.any { it.third == ScreenTreePruner.WindowKind.SYSTEM }
        val hasHigherLayerPopup = activeApp != null && ordered.any { (w, _, k) ->
            w.id != activeApp.first.id && (w.layer > activeApp.first.layer || k == ScreenTreePruner.WindowKind.SYSTEM)
        }
        return MidChainGuard.WindowGuardState(
            activePackage = activeApp?.second?.ifBlank { lastForegroundPackage } ?: lastForegroundPackage,
            topWindowPackage = top?.second.orEmpty(),
            highestNonImeLayer = top?.first?.layer ?: 0,
            hasSystemDialog = hasSystemDialog,
            hasHigherLayerPopup = hasHigherLayerPopup,
            windowCount = ordered.size,
        )
    }

    /**
     * Read-only live element scan for silent off-target button snapping (no overlay suspend).
     */
    private fun peekLiveElementsForSnap(policy: PolicyGuard): List<SurfaceDriver.ElementInfo> {
        val (sw, sh) = screenSize()
        val screenRect = Rect(0, 0, sw, sh)
        val wins = (windows ?: emptyList()).sortedWith(
            compareByDescending<AccessibilityWindowInfo> { it.layer }
                .thenByDescending { it.type == AccessibilityWindowInfo.TYPE_SYSTEM }
                .thenByDescending { it.isFocused }
                .thenByDescending { it.isActive },
        )
        val rawWindows = mutableListOf<ScreenTreePruner.RawWindow>()
        val nodeMap = HashMap<Long, AccessibilityNodeInfo>(128)
        val seq = longArrayOf(0L)
        val webViewHydrated = booleanArrayOf(true) // Never sleep 180ms during a tap snap
        for (win in wins) {
            if (win.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY ||
                win.type == AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER ||
                win.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD
            ) continue
            val root = win.root ?: continue
            val winPkg = root.packageName?.toString().orEmpty()
            if (winPkg == packageName || policy.isBlocked(winPkg)) continue
            val winBounds = Rect()
            win.getBoundsInScreen(winBounds)
            val kind = mapWindowKind(win.type)
            if (isThinSystemBarChrome(kind, winPkg, win.isFocused, winBounds, sh)) {
                continue
            }
            val ancestors = HashSet<AccessibilityNodeInfo>()
            val winRaw = intArrayOf(0)
            val rawRoot = convertNodeToRaw(
                node = root,
                winPkg = winPkg,
                policy = policy,
                screenRect = screenRect,
                includeAll = false,
                depth = 0,
                ancestors = ancestors,
                nodeMap = nodeMap,
                seq = seq,
                rawCount = winRaw,
                webViewHydrated = webViewHydrated,
                maxRawNodes = 900,
            )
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
        return ScreenTreePruner.prune(rawWindows, sw, sh, includeAll = false).elements.map { it.element }
    }

    /** Maps normalized 0..1000 coords to physical pixels (passes through raw px if > 1000). */
    private fun resolvePoint(rawX: Int, rawY: Int): Pair<Float, Float> {
        val (sw, sh) = screenSize()
        val px = if (rawX in 0..1000 && rawY in 0..1000) {
            (rawX / 1000f) * sw
        } else {
            rawX.toFloat()
        }
        val py = if (rawX in 0..1000 && rawY in 0..1000) {
            (rawY / 1000f) * sh
        } else {
            rawY.toFloat()
        }
        return px.coerceIn(2f, (sw - 2).toFloat()) to py.coerceIn(2f, (sh - 2).toFloat())
    }

    fun tapRef(ref: String, policy: PolicyGuard, longPress: Boolean, approved: Boolean): String {
        if (AatoControlManager.isDeviceLocked(this)) return "BLOCKED: Device is locked — Aato does not operate on the lockscreen."
        val bounds = refBounds[ref] ?: return "Error: unknown ref $ref (run `phone snap` first)"
        val pkg = refPackages[ref].orEmpty()
        val label = refLabels[ref].orEmpty()
        policy.checkActionAllowed(pkg, label, approved)?.let { return "BLOCKED: $it" }

        val (sw, sh) = screenSize()
        var targetBounds = bounds
        val cachedNode = refNodes[ref]
        if (cachedNode != null && cachedNode.refresh() && cachedNode.isVisibleToUser) {
            val liveRect = Rect()
            cachedNode.getBoundsInScreen(liveRect)
            val clipped = Rect(liveRect)
            if (clipped.intersect(Rect(0, 0, sw, sh)) && clipped.width() >= 4 && clipped.height() >= 4) {
                targetBounds = SurfaceDriver.Bounds(clipped.left, clipped.top, clipped.right, clipped.bottom)
            }
        } else {
            val meta = refMeta[ref]
            if (meta != null) {
                val liveEls = runCatching { peekLiveElementsForSnap(policy) }.getOrDefault(emptyList())
                val recovered = LiveTargetResolver.resolveDriftedRef(
                    expectedUid = meta.first,
                    expectedViewId = meta.second,
                    expectedLabel = label,
                    liveElements = liveEls,
                    screenWidth = sw,
                    screenHeight = sh,
                    expectedBounds = bounds,
                )
                if (recovered != null) {
                    targetBounds = recovered.element.bounds
                    Log.i("AatoTargetSnap", "ref=$ref recovered=${recovered.strategy} label=\"$label\" px=(${recovered.pixelCenterX},${recovered.pixelCenterY})")
                }
            }
        }
        val cx = targetBounds.centerX.toFloat().coerceIn(2f, (sw - 2).toFloat())
        val cy = targetBounds.centerY.toFloat().coerceIn(2f, (sh - 2).toFloat())

        var tappedOk = false
        val result = overlay.withOverlaySuspended(settleMs = 55L) {
            val ok = dispatchTapGesture(cx, cy, if (longPress) 650L else 75L)
            if (ok) {
                tappedOk = true
                return@withOverlaySuspended "Tapped $ref \"$label\" at (${cx.toInt()},${cy.toInt()})"
            }
            if (!longPress) {
                val clicked = performClickableAncestorAction(refNodes[ref])
                if (clicked) {
                    tappedOk = true
                    return@withOverlaySuspended "Clicked $ref \"$label\" via accessibility action"
                }
            }
            "Tap failed at (${cx.toInt()},${cy.toInt()})"
        }
        if (tappedOk && AatoApp.instance.prefs.touchRipplesEnabled) {
            overlay.showTapFeedback(cx, cy, longPress)
        }
        return result
    }

    fun clickRef(ref: String, policy: PolicyGuard, approved: Boolean): String {
        if (AatoControlManager.isDeviceLocked(this)) return "BLOCKED: Device is locked — Aato does not operate on the lockscreen."
        val node = refNodes[ref] ?: return "Error: unknown ref $ref (run `phone snap` first)"
        val pkg = refPackages[ref].orEmpty()
        val label = refLabels[ref].orEmpty()
        policy.checkActionAllowed(pkg, label, approved)?.let { return "BLOCKED: $it" }
        val clicked = performClickableAncestorAction(node)
        if (clicked) {
            if (AatoApp.instance.prefs.touchRipplesEnabled) {
                refBounds[ref]?.let { b -> overlay.showTapFeedback(b.centerX.toFloat(), b.centerY.toFloat(), false) }
            }
            return "Clicked $ref \"$label\" via accessibility action"
        }
        return tapRef(ref, policy, longPress = false, approved = approved)
    }

    fun tapPoint(x: Int, y: Int, policy: PolicyGuard, longPress: Boolean): String {
        if (AatoControlManager.isDeviceLocked(this)) return "BLOCKED: Device is locked — Aato does not operate on the lockscreen."
        val st = getCurrentState()
        if (policy.isBlocked(st.packageName)) return "BLOCKED: ${st.packageName} is restricted."
        val (rawPx, rawPy) = resolvePoint(x, y)
        var px = rawPx
        var py = rawPy
        var snapNote = ""
        if (x in 0..1000 && y in 0..1000) {
            val (sw, sh) = screenSize()
            val liveEls = runCatching { peekLiveElementsForSnap(policy) }.getOrDefault(emptyList())
            val snapped = LiveTargetResolver.snapCoordinate(x, y, liveEls, sw, sh)
            if (snapped != null && snapped.strategy == LiveTargetResolver.SnapStrategy.NEAREST_INTERACTIVE) {
                px = snapped.pixelCenterX.toFloat()
                py = snapped.pixelCenterY.toFloat()
                val snapLabel = snapped.element.text.ifBlank { snapped.element.contentDesc }.take(40)
                snapNote = " (snapped to \"$snapLabel\" dist=${String.format(java.util.Locale.ROOT, "%.1f", snapped.distanceNorm)})"
                Log.i(
                    "AatoTargetSnap",
                    "raw=($x,$y) snappedPx=(${px.toInt()},${py.toInt()}) label=\"$snapLabel\" dist=${String.format(java.util.Locale.ROOT, "%.1f", snapped.distanceNorm)}",
                )
            }
        }
        var tappedOk = false
        val result = overlay.withOverlaySuspended(settleMs = 55L) {
            val ok = dispatchTapGesture(px, py, if (longPress) 650L else 75L)
            tappedOk = ok
            if (ok) "Tapped ($x,$y) -> px(${px.toInt()},${py.toInt()})$snapNote" else "Tap failed at ($x,$y)"
        }
        if (tappedOk && AatoApp.instance.prefs.touchRipplesEnabled) {
            overlay.showTapFeedback(px, py, longPress)
        }
        return result
    }

    fun tapText(
        query: String,
        exact: Boolean,
        scroll: Boolean,
        policy: PolicyGuard,
        approved: Boolean,
    ): String {
        if (AatoControlManager.isDeviceLocked(this)) return "BLOCKED: Device is locked — Aato does not operate on the lockscreen."
        val needle = query.trim()
        if (needle.isEmpty()) return "Error: query cannot be empty"
        val snap = captureSnapshot(policy, includeAll = false)
        if (snap.blockedByPolicy) return snap.toCompactText()
        findBestTextMatch(snap.elements, needle, exact)?.let { match ->
            return tapRef(match.ref, policy, longPress = false, approved = approved)
        }
        if (!scroll) return "Text not found: \"$needle\""

        var prevFp = visibleTreeFingerprint()
        for (attempt in 1..5) {
            swipeSmart("up", 420L, policy)
            runCatching { Thread.sleep(200L) }
            val nextSnap = captureSnapshot(policy, includeAll = false)
            if (nextSnap.blockedByPolicy) return nextSnap.toCompactText()
            findBestTextMatch(nextSnap.elements, needle, exact)?.let { match ->
                return tapRef(match.ref, policy, longPress = false, approved = approved)
            }
            val nextFp = visibleTreeFingerprint()
            if (prevFp.isNotEmpty() && prevFp == nextFp) break
            prevFp = nextFp
        }
        return "Text not found after scrolling: \"$needle\""
    }

    fun scrollToText(
        query: String,
        direction: String,
        maxSwipes: Int,
        policy: PolicyGuard,
    ): String {
        if (AatoControlManager.isDeviceLocked(this)) return "BLOCKED: Device is locked — Aato does not operate on the lockscreen."
        val needle = query.trim()
        if (needle.isEmpty()) return "Error: query cannot be empty"
        if (peekWindowsForText(needle)) return "Found \"$needle\" on current screen"

        val limit = maxSwipes.coerceIn(1, 20)
        var prevFp = visibleTreeFingerprint()
        for (attempt in 1..limit) {
            swipeSmart(direction, 420L, policy)
            runCatching { Thread.sleep(200L) }
            if (peekWindowsForText(needle)) {
                return "Found \"$needle\" after $attempt swipe(s)"
            }
            val nextFp = visibleTreeFingerprint()
            if (prevFp.isNotEmpty() && prevFp == nextFp) break
            prevFp = nextFp
        }
        return "Text \"$needle\" not found after scrolling $direction"
    }

    private fun findBestTextMatch(
        elements: List<SurfaceDriver.ElementInfo>,
        query: String,
        exact: Boolean,
    ): SurfaceDriver.ElementInfo? {
        val candidates = elements.filter { e ->
            if (exact) {
                e.text.equals(query, ignoreCase = true) ||
                    e.contentDesc.equals(query, ignoreCase = true) ||
                    e.text.split(" · ").any { it.trim().equals(query, ignoreCase = true) }
            } else {
                e.text.contains(query, ignoreCase = true) || e.contentDesc.contains(query, ignoreCase = true)
            }
        }
        if (candidates.isEmpty()) return null
        return candidates.minWithOrNull(
            compareBy<SurfaceDriver.ElementInfo>(
                { if (it.clickable || it.editable || it.checkable) 0 else 1 },
                { if (it.text.equals(query, ignoreCase = true) || it.contentDesc.equals(query, ignoreCase = true)) 0 else 1 },
                { (it.text.ifBlank { it.contentDesc }).length },
            )
        )
    }

    private fun performClickableAncestorAction(node: AccessibilityNodeInfo?): Boolean {
        var cur = node ?: return false
        var depth = 0
        while (depth < 5) {
            if (cur.refresh() && (cur.isClickable || cur.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK })) {
                if (cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            }
            val parent = cur.parent ?: break
            cur = parent
            depth++
        }
        return false
    }

    fun typeInto(ref: String, text: String, clear: Boolean, submit: Boolean, policy: PolicyGuard): String =
        overlay.withOverlaySuspended(settleMs = 35L) {
            if (AatoControlManager.isDeviceLocked(this)) {
                return@withOverlaySuspended "BLOCKED: Device is locked — Aato does not operate on the lockscreen."
            }
            val st = getCurrentState()
            if (policy.isBlocked(st.packageName)) return@withOverlaySuspended "BLOCKED: ${st.packageName} is restricted."

            val node: AccessibilityNodeInfo? = if (ref.equals("@focused", ignoreCase = true)) {
                findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: findFirstEditableInActiveWindow()
            } else {
                val mapped = refNodes[ref]
                if (mapped != null) {
                    val pkg = refPackages[ref].orEmpty()
                    if (policy.isBlocked(pkg)) return@withOverlaySuspended "BLOCKED: $pkg is restricted."
                    mapped.refresh()
                    if (mapped.isEditable) mapped else findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: mapped
                } else {
                    findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: findFirstEditableInActiveWindow()
                }
            }
            if (node == null) return@withOverlaySuspended "Error: no editable field for $ref (tap the input field or run `phone snap` first)"

            node.refresh()
            node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            if (clear) {
                val emptyArgs = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "")
                }
                node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, emptyArgs)
            }

            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }
            var targetNode = node
            var ok = targetNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)

            if (!ok) {
                val bounds = refBounds[ref] ?: Rect().also { node.getBoundsInScreen(it) }.let {
                    if (it.width() > 0 && it.height() > 0) SurfaceDriver.Bounds(it.left, it.top, it.right, it.bottom) else null
                }
                if (bounds != null) {
                    dispatchTapGesture(bounds.centerX.toFloat(), bounds.centerY.toFloat(), 65L)
                }
                // Poll FOCUS_INPUT every 50ms up to 350ms so WebViews / Compose / Flutter finish focusing
                var focusedNode: AccessibilityNodeInfo? = null
                for (poll in 0 until 7) {
                    runCatching { Thread.sleep(50L) }
                    val candidate = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                    if (candidate != null) {
                        focusedNode = candidate
                        break
                    }
                }
                if (focusedNode != null) {
                    targetNode = focusedNode
                    targetNode.refresh()
                    if (clear) {
                        val emptyArgs = Bundle().apply {
                            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "")
                        }
                        targetNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, emptyArgs)
                    }
                    ok = targetNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                }
            }

            if (!ok) {
                val pasted = AtomicBoolean(false)
                val latch = CountDownLatch(1)
                ui.post {
                    if (clear) {
                        targetNode.refresh()
                        val existingLen = targetNode.text?.length ?: 0
                        if (existingLen > 0) {
                            val selArgs = Bundle().apply {
                                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, existingLen)
                            }
                            targetNode.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs)
                        }
                    }
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    val prior = cm.primaryClip
                    val clip = ClipData.newPlainText("aato", text).apply {
                        if (Build.VERSION.SDK_INT >= 33) {
                            description.extras = PersistableBundle().apply {
                                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                            }
                        }
                    }
                    cm.setPrimaryClip(clip)
                    pasted.set(targetNode.performAction(AccessibilityNodeInfo.ACTION_PASTE))
                    if (prior != null) {
                        ui.postDelayed({ runCatching { cm.setPrimaryClip(prior) } }, 450L)
                    } else {
                        ui.postDelayed({ runCatching { cm.clearPrimaryClip() } }, 450L)
                    }
                    latch.countDown()
                }
                latch.await(2, TimeUnit.SECONDS)
                ok = pasted.get()
            }

            if (ok && submit) {
                targetNode.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            }
            if (ok) "Typed into $ref" else "Failed to type into $ref (try tapping it first)"
        }

    private fun findFirstEditableInActiveWindow(): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.addLast(root)
        while (stack.isNotEmpty()) {
            val n = stack.removeLast()
            if (n.isVisibleToUser && (n.isEditable || n.className?.toString()?.contains("EditText") == true)) {
                return n
            }
            for (i in n.childCount - 1 downTo 0) {
                n.getChild(i)?.let { stack.addLast(it) }
            }
        }
        return null
    }

    /**
     * Container-aware smart swipe:
     * - Suspends overlays so zero touches are dropped as obscured
     * - Targets the largest visible scrollable feed / WebView (for up/down) or horizontal carousel (for left/right)
     * - Safely avoids sticky top headers and bottom navigation bars
     * - Falls back to AccessibilityNodeInfo ACTION_SCROLL_FORWARD/BACKWARD if gesture is cancelled
     */
    fun swipeSmart(direction: String, durationMs: Long, policy: PolicyGuard): String {
        if (AatoControlManager.isDeviceLocked(this)) return "BLOCKED: Device is locked — Aato does not operate on the lockscreen."
        var feedbackCoords: Quad? = null
        val result = overlay.withOverlaySuspended(settleMs = 55L) {
            val st = getCurrentState()
            if (policy.isBlocked(st.packageName)) return@withOverlaySuspended "BLOCKED: ${st.packageName} is restricted."

            val (sw, sh) = screenSize()
            val dir = direction.lowercase()
            val isHorizontal = dir == "left" || dir == "right"
            val container = findBestScrollContainer(horizontal = isHorizontal, sw = sw, sh = sh)

            val box = container?.second ?: Rect(
                (sw * 0.12f).toInt(),
                (sh * 0.20f).toInt(),
                (sw * 0.88f).toInt(),
                (sh * 0.76f).toInt(),
            )
            val cx = box.centerX().toFloat().coerceIn(20f, (sw - 20).toFloat())
            val cy = box.centerY().toFloat().coerceIn(20f, (sh - 20).toFloat())

            val quad = when (dir) {
                "up", "down_scroll" -> {
                    val topY = (box.top + box.height() * 0.22f).coerceIn(sh * 0.14f, sh * 0.80f)
                    val botY = (box.top + box.height() * 0.78f).coerceIn(topY + 120f, sh * 0.82f)
                    Quad(cx, botY, cx, topY)
                }
                "down", "up_scroll" -> {
                    val topY = (box.top + box.height() * 0.22f).coerceIn(sh * 0.14f, sh * 0.80f)
                    val botY = (box.top + box.height() * 0.78f).coerceIn(topY + 120f, sh * 0.82f)
                    Quad(cx, topY, cx, botY)
                }
                "left" -> {
                    val lx = (box.left + box.width() * 0.18f).coerceIn(20f, sw - 20f)
                    val rx = (box.left + box.width() * 0.82f).coerceIn(lx + 100f, sw - 20f)
                    Quad(rx, cy, lx, cy)
                }
                "right" -> {
                    val lx = (box.left + box.width() * 0.18f).coerceIn(20f, sw - 20f)
                    val rx = (box.left + box.width() * 0.82f).coerceIn(lx + 100f, sw - 20f)
                    Quad(lx, cy, rx, cy)
                }
                else -> return@withOverlaySuspended "Unknown swipe direction: $direction (use up|down|left|right)"
            }
            val (x1, y1, x2, y2) = quad

            val beforeFp = visibleTreeFingerprint()
            val ok = dispatchSwipeGesture(x1, y1, x2, y2, durationMs.coerceIn(240L, 1200L))
            if (ok) {
                feedbackCoords = quad
                runCatching { Thread.sleep(150L) }
            }
            val afterFp = visibleTreeFingerprint()
            val moved = beforeFp.isNotEmpty() && beforeFp != afterFp

            if ((!ok || !moved) && container != null) {
                val action = when (dir) {
                    "up", "down_scroll" -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                    "down", "up_scroll" -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                    "left" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id
                    "right" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id
                    else -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                }
                val fallbackAction = if (dir == "up" || dir == "down_scroll" || dir == "left") {
                    AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                } else {
                    AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                }
                if (container.first.refresh() &&
                    (container.first.performAction(action) || container.first.performAction(fallbackAction))
                ) {
                    feedbackCoords = quad
                    return@withOverlaySuspended "Scrolled $dir via accessibility fallback"
                }
            }
            if (ok) {
                "Swiped $dir (${x1.toInt()},${y1.toInt()})->(${x2.toInt()},${y2.toInt()})"
            } else {
                "Swipe cancelled"
            }
        }
        feedbackCoords?.let { q ->
            if (AatoApp.instance.prefs.touchRipplesEnabled) {
                overlay.showSwipeFeedback(q.x1, q.y1, q.x2, q.y2)
            }
        }
        return result
    }

    private data class Quad(val x1: Float, val y1: Float, val x2: Float, val y2: Float)

    private fun findBestScrollContainer(horizontal: Boolean, sw: Int, sh: Int): Pair<AccessibilityNodeInfo, Rect>? {
        val screenRect = Rect(0, 0, sw, sh)
        val candidates = mutableListOf<Pair<AccessibilityNodeInfo, Rect>>()
        val wins = windows ?: emptyList()
        for (win in wins) {
            if (win.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
            val root = win.root ?: continue
            val stack = ArrayDeque<AccessibilityNodeInfo>()
            stack.addLast(root)
            while (stack.isNotEmpty()) {
                val n = stack.removeLast()
                for (i in n.childCount - 1 downTo 0) n.getChild(i)?.let { stack.addLast(it) }
                if (!n.isVisibleToUser) continue
                val cls = n.className?.toString().orEmpty()
                val isScroll = n.isScrollable ||
                    cls.contains("ScrollView") ||
                    cls.contains("RecyclerView") ||
                    cls.contains("WebView") ||
                    cls.contains("ViewPager") ||
                    n.actionList.any {
                        it.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD ||
                            it.id == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD ||
                            it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id ||
                            it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id
                    }
                if (!isScroll) continue

                val r = Rect()
                n.getBoundsInScreen(r)
                if (!r.intersect(screenRect)) continue
                if (r.width() < 80 || r.height() < 80) continue

                val looksHorizontal = cls.contains("HorizontalScrollView") ||
                    cls.contains("ViewPager") ||
                    n.actionList.any {
                        it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id ||
                            it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id
                    } ||
                    (r.width() > r.height() * 1.4f && r.height() < sh * 0.55f)

                if (horizontal == looksHorizontal) {
                    candidates.add(n to r)
                }
            }
        }
        return candidates.maxByOrNull { (_, r) -> r.width().toLong() * r.height().toLong() }
    }

    fun swipeCoords(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long, policy: PolicyGuard): String {
        if (AatoControlManager.isDeviceLocked(this)) return "BLOCKED: Device is locked — Aato does not operate on the lockscreen."
        val st = getCurrentState()
        if (policy.isBlocked(st.packageName)) return "BLOCKED: ${st.packageName} is restricted."
        val (px1, py1) = resolvePoint(x1, y1)
        val (px2, py2) = resolvePoint(x2, y2)
        var swipedOk = false
        val result = overlay.withOverlaySuspended(settleMs = 55L) {
            val ok = dispatchSwipeGesture(px1, py1, px2, py2, durationMs.coerceIn(120L, 1500L))
            swipedOk = ok
            if (ok) "Swiped (${px1.toInt()},${py1.toInt()})->(${px2.toInt()},${py2.toInt()})" else "Swipe cancelled"
        }
        if (swipedOk && AatoApp.instance.prefs.touchRipplesEnabled) {
            overlay.showSwipeFeedback(px1, py1, px2, py2)
        }
        return result
    }

    fun pressKey(key: String): String {
        if (AatoControlManager.isDeviceLocked(this)) return "BLOCKED: Device is locked — Aato does not operate on the lockscreen."
        val ok = when (key.lowercase()) {
            "back" -> performGlobalAction(GLOBAL_ACTION_BACK)
            "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
            "recents" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
            "notifications" -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
            "quick_settings" -> performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
            "enter" -> findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                ?.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id) == true
            else -> return "Unsupported key: $key (use back|home|recents|notifications|enter)"
        }
        return if (ok) "Pressed $key" else "Failed key $key"
    }

    private fun dispatchTapGesture(x: Float, y: Float, durationMs: Long): Boolean {
        val (_, sh) = screenSize()
        // Include a 1px micro-vector so OEM InputDispatchers (ColorOS/OneUI/MIUI) & Flutter never drop zero-length taps
        val path = Path().apply {
            moveTo(x, y)
            lineTo(x, (y + 1f).coerceAtMost((sh - 1).toFloat()))
        }
        val gd = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
            .build()
        val latch = CountDownLatch(1)
        var completed = false
        val dispatched = dispatchGesture(
            gd,
            object : GestureResultCallback() {
                override fun onCompleted(d: GestureDescription?) { completed = true; latch.countDown() }
                override fun onCancelled(d: GestureDescription?) { latch.countDown() }
            },
            null,
        )
        if (dispatched) latch.await(3, TimeUnit.SECONDS)
        return completed
    }

    /** Lightweight fingerprint of visible labels + positions to verify whether a scroll actually moved content. */
    private fun visibleTreeFingerprint(): String {
        val root = rootInActiveWindow ?: return ""
        val sb = StringBuilder()
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.addLast(root)
        var count = 0
        val r = Rect()
        while (stack.isNotEmpty() && count < 28) {
            val n = stack.removeLast()
            for (i in n.childCount - 1 downTo 0) n.getChild(i)?.let { stack.addLast(it) }
            if (!n.isVisibleToUser) continue
            val t = n.text?.toString()?.trim().orEmpty().ifEmpty { n.contentDescription?.toString()?.trim().orEmpty() }
            if (t.isNotEmpty()) {
                n.getBoundsInScreen(r)
                sb.append(t.take(24)).append('@').append(r.top / 20).append(';')
                count++
            }
        }
        return sb.toString()
    }

    /** Draws crisp Set-of-Mark `@eN` pills on interactive elements so vision models never guess pixel coords. */
    private fun drawSetOfMark(bmp: Bitmap, origW: Int, origH: Int, elements: List<SurfaceDriver.ElementInfo>) {
        val canvas = Canvas(bmp)
        val sx = bmp.width.toFloat() / origW.toFloat()
        val sy = bmp.height.toFloat() / origH.toFloat()
        val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.5f
            color = Color.argb(175, 52, 211, 153)
        }
        val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.argb(225, 14, 14, 20)
        }
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(52, 211, 153)
            textSize = (bmp.width * 0.022f).coerceIn(11f, 16f)
            typeface = Typeface.MONOSPACE
            isFakeBoldText = true
        }
        val placedTags = mutableListOf<RectF>()
        var drawn = 0
        for (e in elements) {
            if (!e.clickable && !e.editable && !e.checkable) continue
            val l = (e.bounds.left * sx).coerceIn(1f, bmp.width - 2f)
            val t = (e.bounds.top * sy).coerceIn(1f, bmp.height - 2f)
            val r = (e.bounds.right * sx).coerceIn(l + 4f, bmp.width - 1f)
            val b = (e.bounds.bottom * sy).coerceIn(t + 4f, bmp.height - 1f)
            if ((r - l) > bmp.width * 0.96f && (b - t) > bmp.height * 0.78f) continue

            val tag = e.ref
            val tw = textPaint.measureText(tag)
            val th = textPaint.textSize
            val tagRect = RectF(l, t, (l + tw + 8f).coerceAtMost(bmp.width - 1f), (t + th + 6f).coerceAtMost(bmp.height - 1f))
            if (placedTags.any { RectF.intersects(it, tagRect) }) continue
            placedTags.add(tagRect)

            canvas.drawRoundRect(RectF(l, t, r, b), 4f, 4f, boxPaint)
            canvas.drawRoundRect(tagRect, 4f, 4f, pillPaint)
            canvas.drawText(tag, tagRect.left + 4f, tagRect.bottom - 4f, textPaint)
            drawn++
            if (drawn >= 45) break
        }
    }

    private fun dispatchSwipeGesture(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long): Boolean {
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        val gd = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
            .build()
        val latch = CountDownLatch(1)
        var completed = false
        val dispatched = dispatchGesture(
            gd,
            object : GestureResultCallback() {
                override fun onCompleted(d: GestureDescription?) { completed = true; latch.countDown() }
                override fun onCancelled(d: GestureDescription?) { latch.countDown() }
            },
            null,
        )
        if (dispatched) latch.await(3, TimeUnit.SECONDS)
        return completed
    }

    private fun sampleCenterNonBlackRatio(bmp: Bitmap): Double {
        val w = bmp.width
        val h = bmp.height
        val y0 = (h * 0.15).toInt()
        val y1 = (h * 0.85).toInt()
        val x0 = (w * 0.1).toInt()
        val x1 = (w * 0.9).toInt()
        var total = 0
        var nonBlack = 0
        val step = 24
        var y = y0
        while (y < y1) {
            var x = x0
            while (x < x1) {
                total++
                if ((bmp.getPixel(x, y) and 0x00FFFFFF) != 0) nonBlack++
                x += step
            }
            y += step
        }
        return if (total == 0) 0.0 else nonBlack.toDouble() / total.toDouble()
    }

    private fun resolveAppLabel(pkg: String): String {
        if (pkg.isBlank()) return ""
        return appLabelCache.computeIfAbsent(pkg) {
            runCatching {
                val ai = packageManager.getApplicationInfo(pkg, 0)
                packageManager.getApplicationLabel(ai).toString()
            }.getOrDefault(pkg)
        }
    }

    private fun clearCachedNodes() {
        refNodes.clear()
        refBounds.clear()
        refLabels.clear()
        refPackages.clear()
        refMeta.clear()
    }

    companion object {
        @Volatile
        var instance: AatoAccessibilityService? = null
            private set

        private val _connected = MutableStateFlow(false)
        val connected: StateFlow<Boolean> = _connected.asStateFlow()
    }
}
