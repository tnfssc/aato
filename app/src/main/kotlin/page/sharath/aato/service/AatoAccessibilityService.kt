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
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import page.sharath.aato.AatoApp
import page.sharath.aato.core.AutoVisionHeuristics
import page.sharath.aato.core.BankingGuardPolicy
import page.sharath.aato.core.LiveTargetResolver
import page.sharath.aato.core.MidChainGuard
import page.sharath.aato.core.OverlayInputHoldGate
import page.sharath.aato.core.PolicyGuard
import page.sharath.aato.core.ScreenTreePruner
import page.sharath.aato.core.ScrollHelper
import page.sharath.aato.core.SetOfMarkLayout
import page.sharath.aato.core.StructuralUiSettle
import page.sharath.aato.core.SurfaceDriver
import page.sharath.aato.core.TextInputHelper
import page.sharath.aato.core.WindowScreenshotPlanner
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicReferenceArray
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Tier 1 on-device Android OS observation & control service.
 *
 * Hardened against real-world banking, super-app, Flutter, React Native, and WebView failure modes:
 * - Suspends overlay windows around tap/swipe gestures and display-fallback screenshots (zero `FLAG_WINDOW_IS_OBSCURED` rejections)
 * - Uses `WindowManager.maximumWindowMetrics.bounds` for exact full-screen dimensions
 * - Unified `0..1000` normalized coordinate mapping for vision taps/swipes
 * - Container-aware smart scrolling (finds actual scrollable feed/carousel/WebView, avoids sticky footers)
 * - Clips bounds strictly to visible screen rect and walks clickable ancestors on fallback
 */
class AatoAccessibilityService : AccessibilityService() {
    private val ui = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    private val screenshotExecutor = Executors.newFixedThreadPool(4)

    private val refBounds = ConcurrentHashMap<String, SurfaceDriver.Bounds>()
    private val refLabels = ConcurrentHashMap<String, String>()
    private val refPackages = ConcurrentHashMap<String, String>()
    private val refNodes = ConcurrentHashMap<String, AccessibilityNodeInfo>()
    private val refMeta = ConcurrentHashMap<String, Pair<String, String>>()
    private val appLabelCache = ConcurrentHashMap<String, String>()

    @Volatile
    var lastUiChangeEpochMs: Long = 0L
        private set

    private val uiEventLock = ReentrantLock()
    private val uiEventSignal = uiEventLock.newCondition()

    @Volatile
    var uiEventSeq: Long = 0L
        private set

    private fun notifyUiEventChanged(nowMs: Long) {
        lastUiChangeEpochMs = nowMs
        uiEventLock.withLock {
            uiEventSeq++
            uiEventSignal.signalAll()
        }
    }

    fun awaitUiEventOrTimeout(maxWaitMs: Long, sinceSeq: Long) {
        if (maxWaitMs <= 0L) return
        uiEventLock.withLock {
            if (uiEventSeq != sinceSeq) return
            runCatching { uiEventSignal.await(maxWaitMs, TimeUnit.MILLISECONDS) }
        }
    }

    @Volatile
    var lastForegroundPackage: String = ""
        private set

    @Volatile
    var lastForegroundClass: String = ""
        private set

    @Volatile
    private var lastScreenshotAtMs: Long = 0L

    private val lastWindowScreenshotAtMs = ConcurrentHashMap<Int, Long>()

    private data class PendingClipboardRestore(
        val runnable: Runnable,
        val originalClip: ClipData?,
    )

    private val pendingClipboardCleanup = AtomicReference<PendingClipboardRestore?>(null)

    @Volatile
    var automationProfileActive: Boolean = false
        private set

    // Typed as Any? so API 31-32 class verification never references API 33 InputMethod directly.
    @Volatile
    private var imeBridge: Any? = null

    @Volatile
    private var bankingPromptDismissedForPkg: String? = null

    private val bankingPauseTriggered = AtomicBoolean(false)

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
            if (!locked) {
                ui.postDelayed({ evaluateCurrentForeground(forceReevaluate = true) }, 220L)
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        bankingPauseTriggered.set(false)
        bankingPromptDismissedForPkg = null
        overlay = AatoOverlayController(this) {
            AatoAgentService.stopActiveRun(this)
        }
        instance = this
        _connected.value = true
        val activeNow = AatoApp.instance.liveState.value.running || AatoMcpService.state.value.running
        // Defensively restore SHOW_MODE_AUTO on connect in case a prior unclean reboot left SHOW_MODE_HIDDEN persisted.
        if (!activeNow) {
            runCatching { softKeyboardController.setShowMode(SHOW_MODE_AUTO) }
        }
        // In On-Demand Mode, if Accessibility connected while completely idle (e.g., after a reboot
        // or accidental manual toggle), immediately tear down & hide so strict UPI/banking apps
        // like Google Pay India never observe an idle Accessibility Service.
        if (!activeNow && AatoControlManager.shouldTearDownOnConnect(this)) {
            AatoControlManager.disableService(this, disableComponent = AatoApp.instance.prefs.deepBankingShieldEnabled)
            return
        }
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
        evaluateCurrentForeground(forceReevaluate = true)
    }

    /**
     * Dynamically toggles runtime `AccessibilityServiceInfo` (`flags`, `eventTypes`, `feedbackType`)
     * so high-risk flags (`FLAG_REQUEST_FILTER_KEY_EVENTS`, `FLAG_INCLUDE_NOT_IMPORTANT_VIEWS`,
     * `FLAG_REPORT_VIEW_IDS`), content/view cache-invalidation events, and `FEEDBACK_SPOKEN`
     * (virtual Compose/`ExploreByTouchHelper` nodes) are ONLY active during an agent or MCP run.
     */
    fun setAutomationProfileActive(active: Boolean) {
        automationProfileActive = active
        val info = serviceInfo ?: return
        val prefs = AatoApp.instance.prefs
        val needWindowsIdle = prefs.floatingBubbleEnabled ||
            prefs.autoPauseForBankingApps ||
            prefs.hideOverlayInBankingApps
        val desiredFlags = if (active) {
            var flags = AccessibilityServiceInfo.DEFAULT or
                AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS or
                AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
            if (Build.VERSION.SDK_INT >= 33) {
                flags = flags or AccessibilityServiceInfo.FLAG_INPUT_METHOD_EDITOR
            }
            flags
        } else {
            val base = AccessibilityServiceInfo.DEFAULT
            if (needWindowsIdle) {
                base or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            } else {
                base
            }
        }
        val desiredEvents = if (active) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                AccessibilityEvent.TYPE_WINDOWS_CHANGED or
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
                AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED or
                AccessibilityEvent.TYPE_VIEW_SCROLLED or
                AccessibilityEvent.TYPE_VIEW_SELECTED
        } else {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                AccessibilityEvent.TYPE_WINDOWS_CHANGED
        }
        val desiredFeedback = if (active) {
            AccessibilityServiceInfo.FEEDBACK_GENERIC or AccessibilityServiceInfo.FEEDBACK_SPOKEN
        } else {
            AccessibilityServiceInfo.FEEDBACK_GENERIC
        }
        if (info.flags != desiredFlags || info.eventTypes != desiredEvents || info.feedbackType != desiredFeedback) {
            info.flags = desiredFlags
            info.eventTypes = desiredEvents
            info.feedbackType = desiredFeedback
            runCatching { serviceInfo = info }
        }
        syncSoftKeyboardShowMode()
    }

    fun syncSoftKeyboardShowMode() {
        val locked = AatoControlManager.isDeviceLocked(this)
        val inOwn = page.sharath.aato.ui.MainActivity.isForeground ||
            (::overlay.isInitialized && overlay.isInOwnApp)
        val overlayHold = ::overlay.isInitialized && overlay.isUserInputHoldActive
        val protectedApp = ::overlay.isInitialized && overlay.isInProtectedApp
        val hide = TextInputHelper.shouldHideSoftKeyboard(
            automationActive = automationProfileActive,
            inOwnApp = inOwn,
            overlayInputHoldActive = overlayHold,
            inProtectedApp = protectedApp,
            deviceLocked = locked,
        )
        val desired = if (hide) SHOW_MODE_HIDDEN else SHOW_MODE_AUTO
        runCatching {
            if (softKeyboardController.showMode != desired) {
                softKeyboardController.setShowMode(desired)
            }
        }
    }

    @RequiresApi(33)
    override fun onCreateInputMethod(): android.accessibilityservice.InputMethod {
        val ime = AatoAccessibilityIme(this)
        imeBridge = ime
        return ime
    }

    private fun isRealAppPackage(pkg: String): Boolean =
        pkg.isNotBlank() &&
            pkg != "android" &&
            pkg != "com.android.systemui" &&
            !pkg.contains("inputmethod", ignoreCase = true)

    fun isLiveSessionActive(): Boolean {
        if (AatoApp.instance.liveState.value.running) return true
        if (AatoMcpService.state.value.running) return true
        if (::overlay.isInitialized && overlay.isLiveInteractiveSession()) return true
        return false
    }

    fun dismissBankingPromptForCurrentApp() {
        val curPkg = resolveActiveApplicationPackage().ifBlank { lastForegroundPackage }
        if (curPkg.isNotBlank() && curPkg != packageName) {
            bankingPromptDismissedForPkg = curPkg
        }
        AatoControlManager.cancelLiveBankingPromptNotification(this)
        if (::overlay.isInitialized) {
            val label = resolveAppLabel(curPkg)
            overlay.setProtectedAppState(
                protectedNow = AatoApp.instance.prefs.hideOverlayInBankingApps,
                showLivePrompt = false,
                appPackage = curPkg,
                appLabel = label,
            )
        }
    }

    fun onLiveSessionEnded() {
        ui.post {
            if (AatoControlManager.isDeviceLocked(this)) return@post
            if (!isLiveSessionActive() && AatoControlManager.syncOnDemandIdleState(this)) {
                return@post
            }
            evaluateCurrentForeground(forceReevaluate = true)
        }
    }

    private fun resolveActiveApplicationPackage(): String {
        var activeAppPkg = ""
        var topAppPkg = ""
        var topAppLayer = Int.MIN_VALUE
        val wins = runCatching { windows }.getOrNull() ?: return ""
        for (w in wins) {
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
        return activeAppPkg.ifBlank { topAppPkg }
    }

    private fun evaluateCurrentForeground(forceReevaluate: Boolean = false) {
        if (AatoControlManager.isDeviceLocked(this)) return
        val pkg = resolveActiveApplicationPackage().ifBlank { lastForegroundPackage }
        if (pkg.isBlank()) return
        if (pkg == packageName && page.sharath.aato.ui.MainActivity.isForeground) {
            clearProtectedBankingState(pkg, lastForegroundClass)
            return
        }
        if (isRealAppPackage(pkg) && pkg != packageName) {
            handleForegroundPackageChanged(pkg, "", forceReevaluate = forceReevaluate)
        }
    }

    private fun clearProtectedBankingState(pkg: String, cls: String) {
        lastForegroundPackage = pkg
        if (cls.isNotEmpty()) lastForegroundClass = cls
        bankingPromptDismissedForPkg = null
        bankingPauseTriggered.set(false)
        AatoControlManager.cancelLiveBankingPromptNotification(this)
        if (::overlay.isInitialized) {
            overlay.setProtectedAppState(
                protectedNow = false,
                showLivePrompt = false,
                appPackage = "",
                appLabel = "",
            )
        }
    }

    private fun handleForegroundPackageChanged(
        pkg: String,
        cls: String,
        forceReevaluate: Boolean = false,
    ) {
        val label = resolveAppLabel(pkg)
        val isBank = AatoControlManager.isProtectedBankingApp(this, pkg, label)
        if (!forceReevaluate && !isBank && pkg == lastForegroundPackage && cls.isEmpty()) return

        lastForegroundPackage = pkg
        if (cls.isNotEmpty()) lastForegroundClass = cls

        val prefs = AatoApp.instance.prefs
        val decision = BankingGuardPolicy.evaluate(
            packageName = pkg,
            isProtectedBankingApp = isBank,
            isLiveSession = isLiveSessionActive(),
            autoPauseEnabled = prefs.autoPauseForBankingApps,
            hideOverlayEnabled = prefs.hideOverlayInBankingApps,
            dismissedForPackage = bankingPromptDismissedForPkg,
        )

        if (decision.shouldClearDismissal) {
            bankingPromptDismissedForPkg = null
            bankingPauseTriggered.set(false)
            AatoControlManager.cancelLiveBankingPromptNotification(this)
        }

        if (::overlay.isInitialized) {
            overlay.setProtectedAppState(
                protectedNow = decision.shouldHideIdleOverlay,
                showLivePrompt = decision.shouldShowLivePrompt,
                appPackage = if (isBank) pkg else "",
                appLabel = if (isBank) label else "",
            )
        }

        when (decision.action) {
            BankingGuardPolicy.Action.AUTO_PAUSE -> {
                if (bankingPauseTriggered.compareAndSet(false, true)) {
                    setAutomationProfileActive(false)
                    AatoControlManager.cancelLiveBankingPromptNotification(this)
                    AatoControlManager.pauseForBanking(this, reasonAppLabel = label, postNotification = true)
                }
            }
            BankingGuardPolicy.Action.OFFER_LIVE_PAUSE -> {
                // If an overlay live surface (Skydive bar, Ask card, Drawer) is visible, its inline
                // "Turn off" strip handles it; otherwise post a live banking prompt notification
                // (e.g., headless MCP session or minimized overlay) so the user always has the option.
                val hasOverlaySurface = ::overlay.isInitialized && overlay.hasVisibleLiveSurface()
                if (!hasOverlaySurface) {
                    AatoControlManager.postLiveBankingPromptNotification(this, label)
                } else {
                    AatoControlManager.cancelLiveBankingPromptNotification(this)
                }
            }
            BankingGuardPolicy.Action.CLEAR,
            BankingGuardPolicy.Action.HIDE_IDLE_OVERLAY,
            BankingGuardPolicy.Action.KEEP_LIVE_DISMISSED,
            -> {
                AatoControlManager.cancelLiveBankingPromptNotification(this)
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val eventType = event.eventType
        // Content/view events are subscribed while active solely to drive Android's native
        // AccessibilityCache invalidation; return immediately without main-thread Binder IPCs
        // or resetting StructuralUiSettle's quiet window on animations, clocks, or PiP video.
        if (eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            eventType != AccessibilityEvent.TYPE_WINDOWS_CHANGED
        ) {
            return
        }
        val locked = AatoControlManager.isDeviceLocked(this)
        if (::overlay.isInitialized) {
            overlay.setOnLockscreen(locked)
        }
        if (locked) return
        when (eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                notifyUiEventChanged(System.currentTimeMillis())
                val pkg = event.packageName?.toString().orEmpty()
                val cls = event.className?.toString().orEmpty()
                // Ignore SystemUI, Android system, IME windows, and our own TYPE_ACCESSIBILITY_OVERLAY events
                val isImeWin = pkg.isNotBlank() &&
                    windows?.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD && it.root?.packageName?.toString() == pkg } == true
                if (isRealAppPackage(pkg) && !isImeWin && pkg != packageName) {
                    handleForegroundPackageChanged(pkg, cls)
                } else if (pkg == packageName && page.sharath.aato.ui.MainActivity.isForeground) {
                    clearProtectedBankingState(pkg, cls)
                } else {
                    val activePkg = resolveActiveApplicationPackage()
                    if (isRealAppPackage(activePkg) && activePkg != packageName) {
                        val activeLabel = resolveAppLabel(activePkg)
                        if (activePkg != lastForegroundPackage || AatoControlManager.isProtectedBankingApp(this, activePkg, activeLabel)) {
                            handleForegroundPackageChanged(activePkg, "", forceReevaluate = true)
                        }
                    }
                }
            }
            AccessibilityEvent.TYPE_WINDOWS_CHANGED -> {
                notifyUiEventChanged(System.currentTimeMillis())
                if (::overlay.isInitialized && !page.sharath.aato.ui.MainActivity.isForeground) {
                    val imeOpen = windows?.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD } == true
                    overlay.onExternalImeChanged(imeOpen)
                }
                val activePkg = resolveActiveApplicationPackage()
                if (activePkg == packageName && page.sharath.aato.ui.MainActivity.isForeground) {
                    clearProtectedBankingState(activePkg, "")
                } else if (isRealAppPackage(activePkg) && activePkg != packageName) {
                    val activeLabel = resolveAppLabel(activePkg)
                    if (activePkg != lastForegroundPackage || AatoControlManager.isProtectedBankingApp(this, activePkg, activeLabel)) {
                        handleForegroundPackageChanged(activePkg, "", forceReevaluate = true)
                    }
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

    override fun onUnbind(intent: Intent?): Boolean {
        runCatching { softKeyboardController.setShowMode(SHOW_MODE_AUTO) }
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        runCatching { softKeyboardController.setShowMode(SHOW_MODE_AUTO) }
        imeBridge = null
        bankingPauseTriggered.set(false)
        bankingPromptDismissedForPkg = null
        AatoControlManager.cancelLiveBankingPromptNotification(this)
        if (lockReceiverRegistered) {
            runCatching { unregisterReceiver(screenLockReceiver) }
            lockReceiverRegistered = false
        }
        if (::overlay.isInitialized) runCatching { overlay.destroy() }
        pendingClipboardCleanup.getAndSet(null)?.let { ui.removeCallbacks(it.runnable) }
        clearCachedNodes()
        appLabelCache.clear()
        runCatching { executor.shutdownNow() }
        runCatching { screenshotExecutor.shutdownNow() }
        lastWindowScreenshotAtMs.clear()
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
        val screenRect = Rect(0, 0, sw, sh)
        val imeRect = Rect()
        val wins = windows
        if (wins != null) {
            for (w in wins) {
                if (w.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) {
                    w.getBoundsInScreen(imeRect)
                    if (imeRect.width() > 0 && imeRect.height() >= 80 && Rect.intersects(imeRect, screenRect)) {
                        imeVisible = true
                    }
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
        captureSnapshotInternal(policy, includeAll)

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
            val seen = HashSet<AccessibilityNodeInfo>()
            stack.addLast(root)
            var visited = 0
            while (stack.isNotEmpty() && visited < 2000) {
                val node = stack.removeLast()
                if (!seen.add(node)) continue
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

    private fun buildStateFromWindows(
        wins: List<AccessibilityWindowInfo>,
        sw: Int,
        sh: Int,
        prefetchedRoots: MutableMap<Int, AccessibilityNodeInfo>,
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
                if (isRealAppPackage(rootPkg) && (rootPkg != packageName || page.sharath.aato.ui.MainActivity.isForeground)) {
                    if (w.layer >= topAppLayer) {
                        topAppLayer = w.layer
                        topAppPkg = rootPkg
                    }
                    if (w.isActive) activeAppPkg = rootPkg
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
        val (sw, sh) = screenSize()
        val rawWins = windows ?: emptyList()
        val prefetchedRoots = HashMap<Int, AccessibilityNodeInfo>(rawWins.size.coerceAtLeast(4))
        val state = buildStateFromWindows(rawWins, sw, sh, prefetchedRoots)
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
            if (!includeAll && isThinSystemBarChrome(kind, winPkg, win.isFocused, winBounds, sw, sh)) {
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
            droppedByBudget = pruned.stats.droppedByBudget,
        )
        Log.i(
            "AatoPerception",
            "pkg=${state.packageName} includeAll=$includeAll raw=$totalRawVisited kept=${elements.size} (I=${pruned.stats.keptInteractive},C=${pruned.stats.keptContext}) collapsed=${pruned.stats.collapsedCardChildren} droppedBudget=${pruned.stats.droppedByBudget} imeSkipped=${pruned.stats.imeWindowSkipped} ms=${String.format(java.util.Locale.ROOT, "%.1f", elapsedMs)}",
        )
        return snap
    }

    private fun isThinSystemBarChrome(
        kind: ScreenTreePruner.WindowKind,
        winPkg: String,
        isFocused: Boolean,
        winBounds: Rect,
        screenWidth: Int,
        screenHeight: Int,
    ): Boolean = ScreenTreePruner.isThinSystemBarChrome(
        kind = kind,
        packageName = winPkg,
        isFocused = isFocused,
        bounds = SurfaceDriver.Bounds(winBounds.left, winBounds.top, winBounds.right, winBounds.bottom),
        screenWidth = screenWidth,
        screenHeight = screenHeight,
    )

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
            val rawHint = node.hintText?.toString()?.trim().orEmpty()
            val rawStateDesc = node.stateDescription?.toString()?.trim().orEmpty()
            val text = policy.redactSensitiveText(rawText)
            val desc = policy.redactSensitiveText(rawDesc)
            val hint = policy.redactSensitiveText(rawHint)
            val stateDesc = policy.redactSensitiveText(rawStateDesc)
            val viewId = node.viewIdResourceName.orEmpty()

            val actions = node.actionList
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
                scrollAxes = scrollAxes,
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
        isCancelled: () -> Boolean = { false },
    ): SurfaceDriver.ScreenshotData {
        if (AatoControlManager.isDeviceLocked(this)) {
            return SurfaceDriver.ScreenshotData(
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
            return SurfaceDriver.ScreenshotData(
                mimeType = "image/jpeg",
                base64 = "",
                width = 0,
                height = 0,
                isFlagSecureBlack = false,
                error = "Foreground window is Aato's own chat UI. Open the target app with `phone open <app>` first before taking a screenshot.",
            )
        }
        if (policy.isBlocked(state.packageName)) {
            return SurfaceDriver.ScreenshotData(
                mimeType = "image/jpeg",
                base64 = "",
                width = 0,
                height = 0,
                isFlagSecureBlack = false,
                error = "Screenshot blocked: ${state.packageName} is in Aato's blocked apps list.",
            )
        }

        val snapForSom = runCatching { captureSnapshotInternal(policy, includeAll = false) }.getOrNull()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val windowComposite = tryCaptureWindowCompositeApi34(
                state = state,
                snapForSom = snapForSom,
                scratchDir = scratchDir,
                maxWidth = maxWidth,
                quality = quality,
            )
            if (windowComposite != null) return windowComposite
        }

        val tFallbackStart = System.currentTimeMillis()
        val gap = tFallbackStart - lastScreenshotAtMs
        if (gap in 0 until 360L) {
            runCatching { Thread.sleep(360L - gap) }
        }

        val tCapStart = System.currentTimeMillis()
        val steeredScreenshotResult = {
            RawCaptureAttempt(
                bitmap = null,
                errorResult = SurfaceDriver.ScreenshotData(
                    mimeType = "image/jpeg",
                    base64 = "",
                    width = 0,
                    height = 0,
                    isFlagSecureBlack = false,
                    error = "Paused and skipped screenshot: user sent a steering message — read the user's new instruction before acting.",
                ),
                errorCode = -1,
            )
        }
        val cancelledScreenshotResult = {
            RawCaptureAttempt(
                bitmap = null,
                errorResult = SurfaceDriver.ScreenshotData(
                    mimeType = "image/jpeg",
                    base64 = "",
                    width = 0,
                    height = 0,
                    isFlagSecureBlack = false,
                    error = "Screenshot cancelled",
                ),
                errorCode = -1,
            )
        }
        var rawAttempt = overlay.withOverlaySuspended(
            settleMs = 45L,
            isCancelled = isCancelled,
            onSteered = steeredScreenshotResult,
            onCancelled = cancelledScreenshotResult,
        ) {
            captureRawBitmapOnce()
        }
        if (rawAttempt.errorCode == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
            runCatching { Thread.sleep(400L) }
            rawAttempt = overlay.withOverlaySuspended(
                settleMs = 45L,
                isCancelled = isCancelled,
                onSteered = steeredScreenshotResult,
                onCancelled = cancelledScreenshotResult,
            ) {
                captureRawBitmapOnce()
            }
        }
        val tCapDone = System.currentTimeMillis()
        val sw = rawAttempt.bitmap ?: return rawAttempt.errorResult ?: SurfaceDriver.ScreenshotData(
            mimeType = "image/jpeg",
            base64 = "",
            width = 0,
            height = 0,
            isFlagSecureBlack = false,
            error = "Screenshot failed: missing bitmap",
        )
        val out = processCapturedBitmap(
            sourceBmp = sw,
            state = state,
            snapForSom = snapForSom,
            scratchDir = scratchDir,
            maxWidth = maxWidth,
            quality = quality,
            origW = sw.width.coerceAtLeast(1),
            origH = sw.height.coerceAtLeast(1),
            alreadyScaled = false,
            checkCenterBlackHeuristic = true,
        )
        val tEnd = System.currentTimeMillis()
        Log.d(
            "AatoShot",
            "mode=display_fallback waitMs=${tCapStart - tFallbackStart} capMs=${tCapDone - tCapStart} procMs=${tEnd - tCapDone} totalMs=${tEnd - tFallbackStart} err=${out.error.orEmpty()}",
        )
        return out
    }

    /**
     * Captures a full-resolution cropped close-up of `[x1, y1, x2, y2]` in global `0..1000`
     * coordinates with crisp global `0..1000` border axis ticks so tiny controls stay razor sharp
     * and directly tappable without coordinate guesswork.
     */
    fun captureZoomScreenshot(
        policy: PolicyGuard,
        scratchDir: File,
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        maxWidth: Int = 720,
        quality: Int = 82,
        isCancelled: () -> Boolean = { false },
    ): SurfaceDriver.ScreenshotData {
        if (AatoControlManager.isDeviceLocked(this)) {
            return SurfaceDriver.ScreenshotData(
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
            return SurfaceDriver.ScreenshotData(
                mimeType = "image/jpeg",
                base64 = "",
                width = 0,
                height = 0,
                isFlagSecureBlack = false,
                error = "Foreground window is Aato's own chat UI. Open the target app with `phone open <app>` first before zooming.",
            )
        }
        if (policy.isBlocked(state.packageName)) {
            return SurfaceDriver.ScreenshotData(
                mimeType = "image/jpeg",
                base64 = "",
                width = 0,
                height = 0,
                isFlagSecureBlack = false,
                error = "Screenshot blocked: ${state.packageName} is in Aato's blocked apps list.",
            )
        }

        val snapForZoom = runCatching { captureSnapshotInternal(policy, includeAll = false) }.getOrNull()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val zoomedWindowComposite = tryCaptureZoomWindowCompositeApi34(
                state = state,
                snapForZoom = snapForZoom,
                scratchDir = scratchDir,
                x1 = x1,
                y1 = y1,
                x2 = x2,
                y2 = y2,
                maxWidth = maxWidth,
                quality = quality,
            )
            if (zoomedWindowComposite != null) return zoomedWindowComposite
        }

        val tStart = System.currentTimeMillis()
        val gap = tStart - lastScreenshotAtMs
        if (gap in 0 until 360L) {
            runCatching { Thread.sleep(360L - gap) }
        }
        val steeredZoomResult = {
            RawCaptureAttempt(
                bitmap = null,
                errorResult = SurfaceDriver.ScreenshotData(
                    mimeType = "image/jpeg",
                    base64 = "",
                    width = 0,
                    height = 0,
                    isFlagSecureBlack = false,
                    error = "Paused and skipped zoom screenshot: user sent a steering message — read the user's new instruction before acting.",
                ),
                errorCode = -1,
            )
        }
        val cancelledZoomResult = {
            RawCaptureAttempt(
                bitmap = null,
                errorResult = SurfaceDriver.ScreenshotData(
                    mimeType = "image/jpeg",
                    base64 = "",
                    width = 0,
                    height = 0,
                    isFlagSecureBlack = false,
                    error = "Zoom screenshot cancelled",
                ),
                errorCode = -1,
            )
        }
        var rawAttempt = overlay.withOverlaySuspended(
            settleMs = 45L,
            isCancelled = isCancelled,
            onSteered = steeredZoomResult,
            onCancelled = cancelledZoomResult,
        ) {
            captureRawBitmapOnce()
        }
        if (rawAttempt.errorCode == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
            runCatching { Thread.sleep(400L) }
            rawAttempt = overlay.withOverlaySuspended(
                settleMs = 45L,
                isCancelled = isCancelled,
                onSteered = steeredZoomResult,
                onCancelled = cancelledZoomResult,
            ) {
                captureRawBitmapOnce()
            }
        }
        val fullBmp = rawAttempt.bitmap ?: return rawAttempt.errorResult ?: SurfaceDriver.ScreenshotData(
            mimeType = "image/jpeg",
            base64 = "",
            width = 0,
            height = 0,
            isFlagSecureBlack = false,
            error = "Zoom screenshot failed: missing bitmap",
        )
        var cropBmp: Bitmap? = null
        try {
            if (sampleCenterNonBlackRatio(fullBmp) < 0.03) {
                return SurfaceDriver.ScreenshotData(
                    mimeType = "image/jpeg",
                    base64 = "",
                    width = 0,
                    height = 0,
                    isFlagSecureBlack = true,
                    notice = "App window (${state.packageName}) is protected by FLAG_SECURE (black screenshot). Use `phone snap`, `data` connectors, or call `ask`.",
                )
            }
            val origW = fullBmp.width.coerceAtLeast(1)
            val origH = fullBmp.height.coerceAtLeast(1)
            val region = AutoVisionHeuristics.computeZoomRegion(x1, y1, x2, y2, origW, origH)
            cropBmp = Bitmap.createBitmap(
                fullBmp,
                region.pxLeft,
                region.pxTop,
                region.pxWidth.coerceAtMost(origW - region.pxLeft).coerceAtLeast(1),
                region.pxHeight.coerceAtMost(origH - region.pxTop).coerceAtLeast(1),
            )
            fullBmp.recycle()
            return finalizeZoomCropBitmap(
                cropBmp = cropBmp,
                region = region,
                origW = origW,
                origH = origH,
                snapForZoom = snapForZoom,
                scratchDir = scratchDir,
                maxWidth = maxWidth,
                quality = quality,
            )
        } catch (t: Throwable) {
            return SurfaceDriver.ScreenshotData(
                mimeType = "image/jpeg",
                base64 = "",
                width = 0,
                height = 0,
                isFlagSecureBlack = false,
                error = "Zoom screenshot failed: ${t.message ?: t.javaClass.simpleName}",
            )
        } finally {
            if (!fullBmp.isRecycled) fullBmp.recycle()
            if (cropBmp != null && !cropBmp.isRecycled) cropBmp.recycle()
        }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun tryCaptureZoomWindowCompositeApi34(
        state: SurfaceDriver.SurfaceState,
        snapForZoom: SurfaceDriver.Snapshot?,
        scratchDir: File,
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        maxWidth: Int,
        quality: Int,
    ): SurfaceDriver.ScreenshotData? {
        val (displayW, displayH) = screenSize()
        val rawWindows = runCatching { windows }.getOrNull() ?: return null
        val specs = ArrayList<WindowScreenshotPlanner.WindowSpec>(rawWindows.size)
        val rect = Rect()
        for (win in rawWindows) {
            runCatching {
                win.getBoundsInScreen(rect)
                val pkg = runCatching { win.root?.packageName?.toString().orEmpty() }.getOrDefault("")
                specs.add(
                    WindowScreenshotPlanner.WindowSpec(
                        id = win.id,
                        type = mapWindowType(win.type),
                        layer = win.layer,
                        displayId = win.displayId,
                        bounds = WindowScreenshotPlanner.RectI(rect.left, rect.top, rect.right, rect.bottom),
                        packageName = pkg,
                    ),
                )
            }
        }
        val plan = WindowScreenshotPlanner.plan(
            windows = specs,
            displayWidth = displayW,
            displayHeight = displayH,
            targetDisplayId = Display.DEFAULT_DISPLAY,
            maxWidth = displayW,
        )
        if (plan is WindowScreenshotPlanner.ScreenshotPlan.FallbackToDisplay) return null
        val compositePlan = plan as WindowScreenshotPlanner.ScreenshotPlan.UseWindowComposite

        val now = System.currentTimeMillis()
        var maxWaitMs = 0L
        for (spec in compositePlan.windows) {
            val prev = lastWindowScreenshotAtMs[spec.id] ?: continue
            val gap = now - prev
            if (gap in 0 until 350L) {
                val need = 350L - gap
                if (need > maxWaitMs) maxWaitMs = need
            }
        }
        if (maxWaitMs > 0L) {
            runCatching { Thread.sleep(maxWaitMs) }
        }

        val outcomes = AtomicReferenceArray<WindowCaptureOutcome?>(compositePlan.windows.size)
        val allIndices = compositePlan.windows.indices.toList()
        if (!captureWindowBatchApi34(compositePlan.windows, allIndices, outcomes)) {
            recycleWindowOutcomes(outcomes)
            return null
        }

        var hasSecure = false
        for (i in 0 until outcomes.length()) {
            if (outcomes.get(i) is WindowCaptureOutcome.SecureBlocked) {
                hasSecure = true
                break
            }
        }
        if (!hasSecure) {
            val retryIndices = ArrayList<Int>()
            for (i in 0 until outcomes.length()) {
                val item = outcomes.get(i)
                if (item is WindowCaptureOutcome.Failed && item.errorCode == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
                    retryIndices.add(i)
                }
            }
            if (retryIndices.isNotEmpty()) {
                runCatching { Thread.sleep(380L) }
                if (!captureWindowBatchApi34(compositePlan.windows, retryIndices, outcomes)) {
                    recycleWindowOutcomes(outcomes)
                    return null
                }
            }
        }

        for (i in 0 until outcomes.length()) {
            val item = outcomes.get(i)
            if (item is WindowCaptureOutcome.SecureBlocked) {
                recycleWindowOutcomes(outcomes)
                val pkg = item.spec.packageName.ifBlank { state.packageName }
                return SurfaceDriver.ScreenshotData(
                    mimeType = "image/jpeg",
                    base64 = "",
                    width = 0,
                    height = 0,
                    isFlagSecureBlack = true,
                    notice = "App window ($pkg) is protected by FLAG_SECURE. Use `phone snap`, `data` connectors, or call `ask`.",
                )
            }
        }

        val capturedRects = ArrayList<WindowScreenshotPlanner.RectI>(outcomes.length())
        for (i in 0 until outcomes.length()) {
            val item = outcomes.get(i)
            val spec = compositePlan.windows[i]
            if (item is WindowCaptureOutcome.Captured) {
                capturedRects.add(spec.bounds)
            } else if (!WindowScreenshotPlanner.isThinSystemBarChrome(spec, displayW, displayH)) {
                recycleWindowOutcomes(outcomes)
                return null
            }
        }
        val displayRect = WindowScreenshotPlanner.RectI(0, 0, displayW, displayH)
        val capturedCoverage = WindowScreenshotPlanner.computeUnionArea(capturedRects, displayRect).toDouble() /
            (displayW.toLong() * displayH.toLong()).coerceAtLeast(1L).toDouble()
        if (capturedCoverage < WindowScreenshotPlanner.DEFAULT_MIN_COVERAGE_RATIO) {
            recycleWindowOutcomes(outcomes)
            return null
        }

        val region = AutoVisionHeuristics.computeZoomRegion(x1, y1, x2, y2, displayW, displayH)
        var cropBmp: Bitmap? = null
        try {
            cropBmp = Bitmap.createBitmap(region.pxWidth, region.pxHeight, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(cropBmp)
            canvas.drawColor(Color.BLACK)
            canvas.translate(-region.pxLeft.toFloat(), -region.pxTop.toFloat())
            val filterPaint = Paint(Paint.FILTER_BITMAP_FLAG)
            val dstRect = RectF()
            for (i in 0 until outcomes.length()) {
                val item = outcomes.getAndSet(i, null) as? WindowCaptureOutcome.Captured ?: continue
                val bmp = item.bitmap
                try {
                    val placement = WindowScreenshotPlanner.computePlacement(
                        window = item.spec,
                        bufferWidth = bmp.width,
                        bufferHeight = bmp.height,
                        displayWidth = displayW,
                        displayHeight = displayH,
                    )
                    dstRect.set(
                        placement.left.toFloat(),
                        placement.top.toFloat(),
                        placement.right.toFloat(),
                        placement.bottom.toFloat(),
                    )
                    canvas.drawBitmap(bmp, null, dstRect, filterPaint)
                } finally {
                    if (!bmp.isRecycled) bmp.recycle()
                }
            }
            return finalizeZoomCropBitmap(
                cropBmp = cropBmp,
                region = region,
                origW = displayW,
                origH = displayH,
                snapForZoom = snapForZoom,
                scratchDir = scratchDir,
                maxWidth = maxWidth,
                quality = quality,
            )
        } catch (_: Throwable) {
            recycleWindowOutcomes(outcomes)
            return null
        } finally {
            if (cropBmp != null && !cropBmp.isRecycled) cropBmp.recycle()
        }
    }

    private fun finalizeZoomCropBitmap(
        cropBmp: Bitmap,
        region: AutoVisionHeuristics.ZoomRegion,
        origW: Int,
        origH: Int,
        snapForZoom: SurfaceDriver.Snapshot?,
        scratchDir: File,
        maxWidth: Int,
        quality: Int,
    ): SurfaceDriver.ScreenshotData {
        val leftBarW = 44
        val topBarH = 28
        val srcW = cropBmp.width.coerceAtLeast(1)
        val srcH = cropBmp.height.coerceAtLeast(1)
        val maxContentW = (maxWidth - leftBarW).coerceAtLeast(180)
        var contentW = when {
            srcW > maxContentW -> maxContentW
            srcW < 280 -> minOf(maxContentW, srcW * 2)
            else -> srcW
        }
        var contentH = Math.round(srcH * (contentW.toDouble() / srcW.toDouble())).toInt().coerceAtLeast(80)
        val maxContentH = 1400
        if (contentH > maxContentH) {
            val scale = maxContentH.toDouble() / contentH.toDouble()
            contentH = maxContentH
            contentW = Math.round(contentW * scale).toInt().coerceAtLeast(120)
        }

        val outW = leftBarW + contentW
        val outH = topBarH + contentH
        var annotated: Bitmap? = null
        try {
            annotated = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(annotated)
            canvas.drawColor(Color.parseColor("#0F172A"))
            canvas.drawBitmap(
                cropBmp,
                null,
                Rect(leftBarW, topBarH, outW, outH),
                Paint(Paint.FILTER_BITMAP_FLAG),
            )

            drawZoomCoordinateAxes(
                canvas = canvas,
                region = region,
                origW = origW,
                origH = origH,
                leftBarW = leftBarW,
                topBarH = topBarH,
                contentW = contentW,
                contentH = contentH,
            )

            val baos = ByteArrayOutputStream()
            annotated.compress(Bitmap.CompressFormat.JPEG, quality, baos)
            val bytes = baos.toByteArray()

            scratchDir.mkdirs()
            val shotFile = File(scratchDir, "shot-${System.currentTimeMillis()}.jpg")
            runCatching { shotFile.writeBytes(bytes) }
            runCatching {
                executor.execute {
                    runCatching {
                        scratchDir.listFiles { f -> f.isFile && f.name.startsWith("shot-") && f.name.endsWith(".jpg") }
                            ?.sortedByDescending { it.lastModified() }
                            ?.drop(12)
                            ?.forEach { it.delete() }
                    }
                }
            }

            return SurfaceDriver.ScreenshotData(
                mimeType = "image/jpeg",
                base64 = Base64.encodeToString(bytes, Base64.NO_WRAP),
                width = outW,
                height = outH,
                savedPath = "/memory/scratch/${shotFile.name}",
                snapshotText = snapForZoom?.let { AutoVisionHeuristics.formatZoomLegend(it, region) },
            )
        } finally {
            if (annotated != null && !annotated.isRecycled) annotated.recycle()
        }
    }

    private fun drawZoomCoordinateAxes(
        canvas: Canvas,
        region: AutoVisionHeuristics.ZoomRegion,
        origW: Int,
        origH: Int,
        leftBarW: Int,
        topBarH: Int,
        contentW: Int,
        contentH: Int,
    ) {
        val outW = leftBarW + contentW
        val outH = topBarH + contentH
        val cropSpanW = (region.pxRight - region.pxLeft).coerceAtLeast(1).toDouble()
        val cropSpanH = (region.pxBottom - region.pxTop).coerceAtLeast(1).toDouble()

        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#38BDF8")
            style = Paint.Style.STROKE
            strokeWidth = 1.5f
        }
        val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#38BDF8")
            strokeWidth = 2f
        }
        val gridDarkPaint = Paint().apply {
            color = Color.argb(45, 0, 0, 0)
            strokeWidth = 1f
        }
        val gridLightPaint = Paint().apply {
            color = Color.argb(65, 255, 255, 255)
            strokeWidth = 1f
        }
        val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 12f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
        val yLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 12f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            textAlign = Paint.Align.RIGHT
        }
        val cornerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#94A3B8")
            textSize = 10f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }

        // Crisp border separating rulers from screen pixels
        canvas.drawLine(leftBarW.toFloat(), topBarH.toFloat(), outW.toFloat(), topBarH.toFloat(), borderPaint)
        canvas.drawLine(leftBarW.toFloat(), topBarH.toFloat(), leftBarW.toFloat(), outH.toFloat(), borderPaint)
        canvas.drawText("0..1k", leftBarW / 2f, topBarH / 2f + 4f, cornerPaint)

        // Top X-axis ticks in global 0..1000 coordinates
        val xTicks = AutoVisionHeuristics.chooseAxisTicks(region.x1, region.x2)
        var lastXLabelRight = Float.NEGATIVE_INFINITY
        for (gx in xTicks) {
            val srcPx = (gx.toDouble() * origW) / 1000.0
            val frac = ((srcPx - region.pxLeft) / cropSpanW).coerceIn(0.0, 1.0)
            val cx = (leftBarW + frac * contentW).toFloat()
            canvas.drawLine(cx, (topBarH - 7).toFloat(), cx, topBarH.toFloat(), tickPaint)
            if (frac in 0.01..0.99) {
                canvas.drawLine(cx + 1f, topBarH.toFloat(), cx + 1f, outH.toFloat(), gridDarkPaint)
                canvas.drawLine(cx, topBarH.toFloat(), cx, outH.toFloat(), gridLightPaint)
            }
            val text = gx.toString()
            val halfW = labelPaint.measureText(text) / 2f
            val tx = cx.coerceIn(leftBarW + halfW + 2f, outW - halfW - 2f)
            if (tx - halfW >= lastXLabelRight + 6f) {
                canvas.drawText(text, tx, (topBarH - 10).toFloat(), labelPaint)
                lastXLabelRight = tx + halfW
            }
        }

        // Left Y-axis ticks in global 0..1000 coordinates
        val yTicks = AutoVisionHeuristics.chooseAxisTicks(region.y1, region.y2)
        var lastYLabelBottom = Float.NEGATIVE_INFINITY
        for (gy in yTicks) {
            val srcPy = (gy.toDouble() * origH) / 1000.0
            val frac = ((srcPy - region.pxTop) / cropSpanH).coerceIn(0.0, 1.0)
            val cy = (topBarH + frac * contentH).toFloat()
            canvas.drawLine((leftBarW - 7).toFloat(), cy, leftBarW.toFloat(), cy, tickPaint)
            if (frac in 0.01..0.99) {
                canvas.drawLine(leftBarW.toFloat(), cy + 1f, outW.toFloat(), cy + 1f, gridDarkPaint)
                canvas.drawLine(leftBarW.toFloat(), cy, outW.toFloat(), cy, gridLightPaint)
            }
            val text = gy.toString()
            val ty = (cy + 4f).coerceIn(topBarH + 11f, outH - 3f)
            if (ty - 12f >= lastYLabelBottom + 4f) {
                canvas.drawText(text, (leftBarW - 9).toFloat(), ty, yLabelPaint)
                lastYLabelBottom = ty
            }
        }
    }

    private sealed class WindowCaptureOutcome {
        data class Captured(val spec: WindowScreenshotPlanner.WindowSpec, val bitmap: Bitmap) : WindowCaptureOutcome()
        data class SecureBlocked(val spec: WindowScreenshotPlanner.WindowSpec) : WindowCaptureOutcome()
        data class Failed(val spec: WindowScreenshotPlanner.WindowSpec, val errorCode: Int) : WindowCaptureOutcome()
    }

    private fun mapWindowType(type: Int): WindowScreenshotPlanner.WindowType = when (type) {
        AccessibilityWindowInfo.TYPE_APPLICATION -> WindowScreenshotPlanner.WindowType.APPLICATION
        AccessibilityWindowInfo.TYPE_SYSTEM -> WindowScreenshotPlanner.WindowType.SYSTEM
        AccessibilityWindowInfo.TYPE_INPUT_METHOD -> WindowScreenshotPlanner.WindowType.INPUT_METHOD
        AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> WindowScreenshotPlanner.WindowType.ACCESSIBILITY_OVERLAY
        AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER -> WindowScreenshotPlanner.WindowType.SPLIT_SCREEN_DIVIDER
        else -> WindowScreenshotPlanner.WindowType.OTHER
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun captureWindowBatchApi34(
        specs: List<WindowScreenshotPlanner.WindowSpec>,
        indices: List<Int>,
        outcomes: AtomicReferenceArray<WindowCaptureOutcome?>,
    ): Boolean {
        val latch = CountDownLatch(indices.size)
        val timedOut = AtomicBoolean(false)
        for (idx in indices) {
            val spec = specs[idx]
            try {
                takeScreenshotOfWindow(
                    spec.id,
                    screenshotExecutor,
                    object : TakeScreenshotCallback {
                        override fun onSuccess(result: ScreenshotResult) {
                            try {
                                result.hardwareBuffer.use { hb ->
                                    val hw = Bitmap.wrapHardwareBuffer(hb, result.colorSpace)
                                    if (hw == null) {
                                        outcomes.set(idx, WindowCaptureOutcome.Failed(spec, -1))
                                        return
                                    }
                                    val sw = try {
                                        hw.copy(Bitmap.Config.ARGB_8888, false)
                                    } finally {
                                        if (!hw.isRecycled) hw.recycle()
                                    }
                                    if (sw == null) {
                                        outcomes.set(idx, WindowCaptureOutcome.Failed(spec, -1))
                                        return
                                    }
                                    outcomes.set(idx, WindowCaptureOutcome.Captured(spec, sw))
                                    if (timedOut.get()) {
                                        val late = outcomes.getAndSet(idx, null)
                                        if (late is WindowCaptureOutcome.Captured && !late.bitmap.isRecycled) {
                                            late.bitmap.recycle()
                                        }
                                    }
                                }
                            } catch (_: Throwable) {
                                outcomes.set(idx, WindowCaptureOutcome.Failed(spec, -1))
                            } finally {
                                lastWindowScreenshotAtMs[spec.id] = System.currentTimeMillis()
                                latch.countDown()
                            }
                        }

                        override fun onFailure(errorCode: Int) {
                            lastWindowScreenshotAtMs[spec.id] = System.currentTimeMillis()
                            outcomes.set(
                                idx,
                                if (errorCode == ERROR_TAKE_SCREENSHOT_SECURE_WINDOW) {
                                    WindowCaptureOutcome.SecureBlocked(spec)
                                } else {
                                    WindowCaptureOutcome.Failed(spec, errorCode)
                                },
                            )
                            latch.countDown()
                        }
                    },
                )
            } catch (_: Throwable) {
                outcomes.set(idx, WindowCaptureOutcome.Failed(spec, -1))
                latch.countDown()
            }
        }
        val completed = latch.await(3, TimeUnit.SECONDS)
        if (!completed) {
            timedOut.set(true)
            return false
        }
        return true
    }

    private fun recycleWindowOutcomes(outcomes: AtomicReferenceArray<WindowCaptureOutcome?>) {
        for (i in 0 until outcomes.length()) {
            val item = outcomes.getAndSet(i, null)
            if (item is WindowCaptureOutcome.Captured && !item.bitmap.isRecycled) {
                item.bitmap.recycle()
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun tryCaptureWindowCompositeApi34(
        state: SurfaceDriver.SurfaceState,
        snapForSom: SurfaceDriver.Snapshot?,
        scratchDir: File,
        maxWidth: Int,
        quality: Int,
    ): SurfaceDriver.ScreenshotData? {
        val tStart = System.currentTimeMillis()
        val (displayW, displayH) = screenSize()
        val rawWindows = runCatching { windows }.getOrNull() ?: return null
        val specs = ArrayList<WindowScreenshotPlanner.WindowSpec>(rawWindows.size)
        val rect = Rect()
        for (win in rawWindows) {
            runCatching {
                win.getBoundsInScreen(rect)
                val pkg = runCatching { win.root?.packageName?.toString().orEmpty() }.getOrDefault("")
                specs.add(
                    WindowScreenshotPlanner.WindowSpec(
                        id = win.id,
                        type = mapWindowType(win.type),
                        layer = win.layer,
                        displayId = win.displayId,
                        bounds = WindowScreenshotPlanner.RectI(rect.left, rect.top, rect.right, rect.bottom),
                        packageName = pkg,
                    )
                )
            }
        }

        val plan = WindowScreenshotPlanner.plan(
            windows = specs,
            displayWidth = displayW,
            displayHeight = displayH,
            targetDisplayId = Display.DEFAULT_DISPLAY,
            maxWidth = maxWidth,
        )
        val tPlan = System.currentTimeMillis()
        if (plan is WindowScreenshotPlanner.ScreenshotPlan.FallbackToDisplay) {
            Log.d(
                "AatoShot",
                "mode=display_fallback reason=${plan.reason} cov=${Math.round(plan.coverageRatio * 100)}% wins=${specs.size} planMs=${tPlan - tStart}",
            )
            return null
        }
        val compositePlan = plan as WindowScreenshotPlanner.ScreenshotPlan.UseWindowComposite

        if (lastWindowScreenshotAtMs.size > 64) {
            val cutoff = tPlan - 10_000L
            lastWindowScreenshotAtMs.entries.removeIf { it.value < cutoff }
        }
        var maxWaitMs = 0L
        for (spec in compositePlan.windows) {
            val prev = lastWindowScreenshotAtMs[spec.id] ?: continue
            val gap = tPlan - prev
            if (gap in 0 until 350L) {
                val need = 350L - gap
                if (need > maxWaitMs) maxWaitMs = need
            }
        }
        if (maxWaitMs > 0L) {
            runCatching { Thread.sleep(maxWaitMs) }
        }
        val tCapStart = System.currentTimeMillis()

        val outcomes = AtomicReferenceArray<WindowCaptureOutcome?>(compositePlan.windows.size)
        val allIndices = compositePlan.windows.indices.toList()
        if (!captureWindowBatchApi34(compositePlan.windows, allIndices, outcomes)) {
            recycleWindowOutcomes(outcomes)
            Log.d("AatoShot", "mode=display_fallback reason=window_timeout wins=${compositePlan.windows.size}")
            return null
        }

        var hasSecure = false
        for (i in 0 until outcomes.length()) {
            if (outcomes.get(i) is WindowCaptureOutcome.SecureBlocked) {
                hasSecure = true
                break
            }
        }
        if (!hasSecure) {
            val retryIndices = ArrayList<Int>()
            for (i in 0 until outcomes.length()) {
                val item = outcomes.get(i)
                if (item is WindowCaptureOutcome.Failed && item.errorCode == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
                    retryIndices.add(i)
                }
            }
            if (retryIndices.isNotEmpty()) {
                runCatching { Thread.sleep(380L) }
                if (!captureWindowBatchApi34(compositePlan.windows, retryIndices, outcomes)) {
                    recycleWindowOutcomes(outcomes)
                    Log.d("AatoShot", "mode=display_fallback reason=window_retry_timeout wins=${compositePlan.windows.size}")
                    return null
                }
            }
        }
        val tCapDone = System.currentTimeMillis()

        var secureBlocked: WindowCaptureOutcome.SecureBlocked? = null
        for (i in 0 until outcomes.length()) {
            val item = outcomes.get(i)
            if (item is WindowCaptureOutcome.SecureBlocked) {
                secureBlocked = item
                break
            }
        }
        if (secureBlocked != null) {
            recycleWindowOutcomes(outcomes)
            val pkg = secureBlocked.spec.packageName.ifBlank { state.packageName }
            Log.d(
                "AatoShot",
                "mode=window_composite secure_blocked=true pkg=$pkg waitMs=${tCapStart - tPlan} capMs=${tCapDone - tCapStart} totalMs=${tCapDone - tStart}",
            )
            return SurfaceDriver.ScreenshotData(
                mimeType = "image/jpeg",
                base64 = "",
                width = 0,
                height = 0,
                isFlagSecureBlack = true,
                notice = "App window ($pkg) is protected by FLAG_SECURE. Use `phone snap`, `data` connectors, or call `ask`.",
            )
        }

        val capturedRects = ArrayList<WindowScreenshotPlanner.RectI>(outcomes.length())
        for (i in 0 until outcomes.length()) {
            val item = outcomes.get(i)
            val spec = compositePlan.windows[i]
            if (item is WindowCaptureOutcome.Captured) {
                capturedRects.add(spec.bounds)
            } else if (!WindowScreenshotPlanner.isThinSystemBarChrome(spec, displayW, displayH)) {
                val code = (item as? WindowCaptureOutcome.Failed)?.errorCode ?: -99
                recycleWindowOutcomes(outcomes)
                Log.d("AatoShot", "mode=display_fallback reason=required_window_failed type=${spec.type} code=$code")
                return null
            }
        }

        val displayRect = WindowScreenshotPlanner.RectI(0, 0, displayW, displayH)
        val capturedArea = WindowScreenshotPlanner.computeUnionArea(capturedRects, displayRect)
        val capturedCoverage = capturedArea.toDouble() / (displayW.toLong() * displayH.toLong()).toDouble()
        if (capturedCoverage < WindowScreenshotPlanner.DEFAULT_MIN_COVERAGE_RATIO) {
            recycleWindowOutcomes(outcomes)
            Log.d(
                "AatoShot",
                "mode=display_fallback reason=captured_coverage_below_threshold cov=${Math.round(capturedCoverage * 100)}%",
            )
            return null
        }

        var composite: Bitmap? = null
        try {
            composite = Bitmap.createBitmap(
                compositePlan.targetWidth,
                compositePlan.targetHeight,
                Bitmap.Config.ARGB_8888,
            )
            val canvas = Canvas(composite)
            canvas.drawColor(Color.BLACK)
            val filterPaint = Paint(Paint.FILTER_BITMAP_FLAG)
            val dstRect = RectF()
            for (i in 0 until outcomes.length()) {
                val item = outcomes.getAndSet(i, null) as? WindowCaptureOutcome.Captured ?: continue
                val bmp = item.bitmap
                try {
                    val placement = WindowScreenshotPlanner.computePlacement(
                        window = item.spec,
                        bufferWidth = bmp.width,
                        bufferHeight = bmp.height,
                        displayWidth = displayW,
                        displayHeight = displayH,
                    )
                    val target = WindowScreenshotPlanner.mapToTargetRect(
                        screenRect = placement,
                        displayWidth = displayW,
                        displayHeight = displayH,
                        targetWidth = compositePlan.targetWidth,
                        targetHeight = compositePlan.targetHeight,
                    )
                    dstRect.set(target.left, target.top, target.right, target.bottom)
                    canvas.drawBitmap(bmp, null, dstRect, filterPaint)
                } finally {
                    if (!bmp.isRecycled) bmp.recycle()
                }
            }
        } catch (t: Throwable) {
            if (composite != null && !composite.isRecycled) composite.recycle()
            recycleWindowOutcomes(outcomes)
            Log.d("AatoShot", "mode=display_fallback reason=composite_error err=${t.javaClass.simpleName}")
            return null
        }
        val tCompDone = System.currentTimeMillis()
        val out = processCapturedBitmap(
            sourceBmp = composite,
            state = state,
            snapForSom = snapForSom,
            scratchDir = scratchDir,
            maxWidth = maxWidth,
            quality = quality,
            origW = displayW,
            origH = displayH,
            alreadyScaled = true,
            checkCenterBlackHeuristic = false,
        )
        val tEnd = System.currentTimeMillis()
        Log.d(
            "AatoShot",
            "mode=window_composite wins=${capturedRects.size}/${compositePlan.windows.size} cov=${Math.round(capturedCoverage * 100)}% planMs=${tPlan - tStart} waitMs=${tCapStart - tPlan} capMs=${tCapDone - tCapStart} compMs=${tCompDone - tCapDone} procMs=${tEnd - tCompDone} totalMs=${tEnd - tStart}",
        )
        return out
    }

    private data class RawCaptureAttempt(
        val bitmap: Bitmap?,
        val errorResult: SurfaceDriver.ScreenshotData?,
        val errorCode: Int,
    )

    private fun captureRawBitmapOnce(): RawCaptureAttempt {
        val latch = CountDownLatch(1)
        val resultRef = AtomicReference<RawCaptureAttempt?>()
        val timedOut = AtomicBoolean(false)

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
                                    RawCaptureAttempt(
                                        bitmap = null,
                                        errorResult = SurfaceDriver.ScreenshotData(
                                            mimeType = "image/jpeg",
                                            base64 = "",
                                            width = 0,
                                            height = 0,
                                            isFlagSecureBlack = false,
                                            error = "Empty hardware buffer",
                                        ),
                                        errorCode = -1,
                                    )
                                )
                                return
                            }
                            val sw = try {
                                hw.copy(Bitmap.Config.ARGB_8888, false)
                            } finally {
                                if (!hw.isRecycled) hw.recycle()
                            }
                            if (sw == null) {
                                resultRef.set(
                                    RawCaptureAttempt(
                                        bitmap = null,
                                        errorResult = SurfaceDriver.ScreenshotData(
                                            mimeType = "image/jpeg",
                                            base64 = "",
                                            width = 0,
                                            height = 0,
                                            isFlagSecureBlack = false,
                                            error = "Failed to copy hardware screenshot bitmap",
                                        ),
                                        errorCode = -1,
                                    )
                                )
                                return
                            }
                            resultRef.set(RawCaptureAttempt(bitmap = sw, errorResult = null, errorCode = 0))
                            if (timedOut.get()) {
                                resultRef.getAndSet(null)?.bitmap?.let { if (!it.isRecycled) it.recycle() }
                            }
                        }
                    } catch (t: Throwable) {
                        resultRef.set(
                            RawCaptureAttempt(
                                bitmap = null,
                                errorResult = SurfaceDriver.ScreenshotData(
                                    mimeType = "image/jpeg",
                                    base64 = "",
                                    width = 0,
                                    height = 0,
                                    isFlagSecureBlack = false,
                                    error = "Screenshot failed: ${t.message ?: t.javaClass.simpleName}",
                                ),
                                errorCode = -1,
                            )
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
                    resultRef.set(RawCaptureAttempt(bitmap = null, errorResult = data, errorCode = errorCode))
                    latch.countDown()
                }
            },
        )
        val completed = latch.await(5, TimeUnit.SECONDS)
        if (!completed) {
            timedOut.set(true)
            resultRef.getAndSet(null)?.bitmap?.let { if (!it.isRecycled) it.recycle() }
            return RawCaptureAttempt(
                bitmap = null,
                errorResult = SurfaceDriver.ScreenshotData(
                    mimeType = "image/jpeg",
                    base64 = "",
                    width = 0,
                    height = 0,
                    isFlagSecureBlack = false,
                    error = "Screenshot timed out",
                ),
                errorCode = -2,
            )
        }
        return resultRef.get() ?: RawCaptureAttempt(
            bitmap = null,
            errorResult = SurfaceDriver.ScreenshotData(
                mimeType = "image/jpeg",
                base64 = "",
                width = 0,
                height = 0,
                isFlagSecureBlack = false,
                error = "Screenshot timed out",
            ),
            errorCode = -2,
        )
    }

    private fun processCapturedBitmap(
        sourceBmp: Bitmap,
        state: SurfaceDriver.SurfaceState,
        snapForSom: SurfaceDriver.Snapshot?,
        scratchDir: File,
        maxWidth: Int,
        quality: Int,
        origW: Int = sourceBmp.width.coerceAtLeast(1),
        origH: Int = sourceBmp.height.coerceAtLeast(1),
        alreadyScaled: Boolean = false,
        checkCenterBlackHeuristic: Boolean = true,
    ): SurfaceDriver.ScreenshotData {
        var mutableBmp: Bitmap? = null
        try {
            if (checkCenterBlackHeuristic) {
                val nonBlackRatio = sampleCenterNonBlackRatio(sourceBmp)
                if (nonBlackRatio < 0.03) {
                    return SurfaceDriver.ScreenshotData(
                        mimeType = "image/jpeg",
                        base64 = "",
                        width = 0,
                        height = 0,
                        isFlagSecureBlack = true,
                        notice = "App window (${state.packageName}) is protected by FLAG_SECURE (black screenshot). Use `phone snap`, `data` connectors, or call `ask`.",
                    )
                }
            }

            mutableBmp = if (alreadyScaled) {
                sourceBmp
            } else {
                val targetW = if (origW > maxWidth) maxWidth else origW
                val targetH = if (origW > maxWidth) {
                    Math.round(origH * (maxWidth.toFloat() / origW.toFloat())).coerceAtLeast(1)
                } else {
                    origH
                }
                val scaled = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
                Canvas(scaled).drawBitmap(
                    sourceBmp,
                    null,
                    Rect(0, 0, targetW, targetH),
                    Paint(Paint.FILTER_BITMAP_FLAG),
                )
                sourceBmp.recycle()
                scaled
            }

            scratchDir.mkdirs()
            val shotFile = File(scratchDir, "shot-${System.currentTimeMillis()}.jpg")
            runCatching {
                ByteArrayOutputStream().use { rawOut ->
                    mutableBmp.compress(Bitmap.CompressFormat.JPEG, quality, rawOut)
                    shotFile.writeBytes(rawOut.toByteArray())
                }
            }
            runCatching {
                executor.execute {
                    runCatching {
                        scratchDir.listFiles { f -> f.isFile && f.name.startsWith("shot-") && f.name.endsWith(".jpg") }
                            ?.sortedByDescending { it.lastModified() }
                            ?.drop(12)
                            ?.forEach { it.delete() }
                    }
                }
            }

            if (snapForSom != null && snapForSom.elements.isNotEmpty()) {
                drawSetOfMark(mutableBmp, origW, origH, snapForSom.elements)
            }

            val baos = ByteArrayOutputStream()
            mutableBmp.compress(Bitmap.CompressFormat.JPEG, quality, baos)
            val bytes = baos.toByteArray()
            val w = mutableBmp.width
            val h = mutableBmp.height

            return SurfaceDriver.ScreenshotData(
                mimeType = "image/jpeg",
                base64 = Base64.encodeToString(bytes, Base64.NO_WRAP),
                width = w,
                height = h,
                savedPath = "/memory/scratch/${shotFile.name}",
                snapshotText = snapForSom?.takeIf { !it.blockedByPolicy }?.toCompactLegend(),
            )
        } catch (t: Throwable) {
            return SurfaceDriver.ScreenshotData(
                mimeType = "image/jpeg",
                base64 = "",
                width = 0,
                height = 0,
                isFlagSecureBlack = false,
                error = "Screenshot failed: ${t.message ?: t.javaClass.simpleName}",
            )
        } finally {
            if (!sourceBmp.isRecycled) sourceBmp.recycle()
            if (mutableBmp != null && !mutableBmp.isRecycled) mutableBmp.recycle()
        }
    }

    /**
     * Lightweight read-only structural SHA-256 digest without suspending overlays.
     * Used by [StructuralUiSettle] to wait until slow screens finish settling cleanly.
     */
    fun peekStructuralDigest(): String = peekStructuralObservation().digest

    /**
     * Prefetched structural observation with splash-overlay and loading-spinner detection
     * for [StructuralUiSettle.waitUntilSettledObserved] and [waitForAppLaunch].
     */
    fun peekStructuralObservation(): StructuralUiSettle.DigestObservation {
        if (AatoControlManager.isDeviceLocked(this)) {
            return StructuralUiSettle.DigestObservation(digest = "")
        }
        val (sw, sh) = screenSize()
        val screenRect = Rect(0, 0, sw, sh)
        val wins = (windows ?: emptyList()).sortedWith(
            compareByDescending<AccessibilityWindowInfo> { it.isActive }
                .thenByDescending { it.layer },
        )
        val digestNodes = ArrayList<StructuralUiSettle.DigestNode>(96)
        var topPkg = ""
        var interactiveCount = 0
        var meaningfulCount = 0
        var hasLoadingIndicator = false
        var hasSplashOverlay = false
        var visited = 0

        for (win in wins) {
            if (win.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY ||
                win.type == AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER ||
                win.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD
            ) continue
            val winTitle = win.title?.toString().orEmpty()
            val root = win.root ?: continue
            val winPkg = root.packageName?.toString().orEmpty()
            val winBounds = Rect()
            win.getBoundsInScreen(winBounds)
            val kind = mapWindowKind(win.type)
            if (isThinSystemBarChrome(kind, winPkg, win.isFocused, winBounds, sw, sh)) {
                continue
            }
            if (winTitle.startsWith("Splash Screen ", ignoreCase = true)) {
                hasSplashOverlay = true
            }
            if (topPkg.isBlank() &&
                win.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                isRealAppPackage(winPkg) &&
                (winPkg != packageName || page.sharath.aato.ui.MainActivity.isForeground)
            ) {
                topPkg = winPkg
            }
            val kindName = kind.name
            val stack = ArrayDeque<AccessibilityNodeInfo>()
            val seen = HashSet<AccessibilityNodeInfo>()
            stack.addLast(root)
            val rawR = Rect()
            while (stack.isNotEmpty() && visited < 360) {
                val node = stack.removeLast()
                if (!seen.add(node)) continue
                visited++
                if (!node.isVisibleToUser) continue
                node.getBoundsInScreen(rawR)
                val hasPositiveBounds = rawR.width() > 0 && rawR.height() > 0
                if (hasPositiveBounds && !Rect.intersects(rawR, screenRect)) {
                    // Prune completely off-screen subtrees (e.g. off-screen ScrollView/RecyclerView cards)
                    // so settle polling never burns hundreds of cold Binder IPCs on off-screen nodes.
                    continue
                }
                val clipped = Rect(rawR)
                val visibleRect = clipped.intersect(screenRect) && clipped.width() >= 4 && clipped.height() >= 4
                if (visibleRect) {
                    val cls = node.className?.toString().orEmpty()
                    val shortCls = cls.substringAfterLast('.')
                    if (cls == "android.window.SplashScreenView") {
                        hasSplashOverlay = true
                    }
                    if (shortCls == "ProgressBar" || shortCls.endsWith("ProgressBar")) {
                        hasLoadingIndicator = true
                    }
                    val text = node.text?.toString()?.trim().orEmpty()
                    val desc = node.contentDescription?.toString()?.trim().orEmpty()
                    val stateDesc = node.stateDescription?.toString()?.trim().orEmpty()
                    val clickable = node.isClickable
                    val editable = node.isEditable
                    val scrollable = node.isScrollable
                    val checkable = node.isCheckable
                    val isInteractive = clickable || editable || checkable
                    val isNoisyMeter = shortCls.endsWith("ProgressBar") || shortCls.endsWith("SeekBar")
                    if (isInteractive) interactiveCount++
                    if (text.isNotEmpty() || desc.isNotEmpty() || isInteractive) {
                        meaningfulCount++
                        if (!isNoisyMeter || isInteractive || text.isNotEmpty()) {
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
                                    className = cls,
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
                }
                val cc = node.childCount
                for (i in cc - 1 downTo 0) {
                    node.getChild(i)?.let { stack.addLast(it) }
                }
            }
        }
        val effectivePkg = topPkg.ifBlank { lastForegroundPackage }
        return StructuralUiSettle.DigestObservation(
            digest = StructuralUiSettle.computeNodesDigest(effectivePkg, digestNodes),
            packageName = effectivePkg,
            interactiveCount = interactiveCount,
            meaningfulCount = meaningfulCount,
            hasLoadingIndicator = hasLoadingIndicator,
            hasSplashOverlay = hasSplashOverlay,
        )
    }

    /**
     * Waits through a 3-stage Tier 1 launch gate (target window handoff -> past splash/spinner ->
     * short structural settle) after `startActivity` for [targetPackage].
     */
    fun waitForAppLaunch(
        targetPackage: String,
        isCancelled: () -> Boolean = { false },
    ): StructuralUiSettle.LaunchResult {
        if (!automationProfileActive) {
            setAutomationProfileActive(true)
        }
        val res = StructuralUiSettle.waitForAppLaunch(
            targetPackage = targetPackage,
            isCancelled = isCancelled,
            lastEventChangeMs = { lastUiChangeEpochMs },
            sleepMs = { dt ->
                val t0 = System.currentTimeMillis()
                val seq = uiEventSeq
                awaitUiEventOrTimeout(dt, seq)
                val elapsed = System.currentTimeMillis() - t0
                val minGap = dt.coerceAtMost(25L)
                if (elapsed < minGap && !isCancelled()) {
                    runCatching { Thread.sleep(minGap - elapsed) }
                }
            },
            observe = { peekStructuralObservation() },
        )
        Log.i(
            "AatoUiSettle",
            "launch pkg=$targetPackage stage=${res.stage} ready=${res.ready} settled=${res.settled} ms=${res.elapsedMs} samples=${res.samples} finalPkg=${res.finalPackage}",
        )
        return res
    }

    /**
     * Lightweight read-only window-layer snapshot for [MidChainGuard] (no overlay suspend).
     */
    fun peekWindowGuardState(): MidChainGuard.WindowGuardState {
        val (sw, sh) = screenSize()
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
            if (isThinSystemBarChrome(kind, winPkg, win.isFocused, winRect, sw, sh)) {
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
        val hasSystemDialog = ordered.any { MidChainGuard.isBlockingSystemDialog(it.third, it.second, it.first.isFocused) }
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
            if (isThinSystemBarChrome(kind, winPkg, win.isFocused, winBounds, sw, sh)) {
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

    fun tapRef(
        ref: String,
        policy: PolicyGuard,
        longPress: Boolean,
        approved: Boolean,
        isCancelled: () -> Boolean = { false },
    ): String {
        if (AatoControlManager.isDeviceLocked(this)) return "BLOCKED: Device is locked — Aato does not operate on the lockscreen."
        val bounds = refBounds[ref] ?: return "Error: unknown ref $ref (run `phone snap` first)"
        val pkg = refPackages[ref].orEmpty()
        val label = refLabels[ref].orEmpty()
        policy.checkActionAllowed(pkg, label, approved)?.let { return "BLOCKED: $it" }

        val (sw, sh) = screenSize()
        val cachedNode = refNodes[ref]
        val meta = refMeta[ref]
        var cachedNodeVisible = false
        var cachedNodeBounds: SurfaceDriver.Bounds? = null
        var cachedLiveText = ""
        var cachedLiveDesc = ""
        var cachedWindowLayer = -1

        if (cachedNode != null && cachedNode.refresh() && cachedNode.isVisibleToUser) {
            cachedNodeVisible = true
            val liveRect = Rect()
            cachedNode.getBoundsInScreen(liveRect)
            cachedNodeBounds = SurfaceDriver.Bounds(liveRect.left, liveRect.top, liveRect.right, liveRect.bottom)
            cachedWindowLayer = runCatching { cachedNode.window?.layer }.getOrNull() ?: -1
            val (liveT, liveD) = extractLiveNodeLabels(cachedNode, label, policy)
            cachedLiveText = liveT
            cachedLiveDesc = liveD
        }

        val liveEls = runCatching { peekLiveElementsForSnap(policy) }.getOrDefault(emptyList())
        val resolution = LiveTargetResolver.resolveTapRef(
            ref = ref,
            expectedLabel = label,
            expectedUid = meta?.first.orEmpty(),
            expectedViewId = meta?.second.orEmpty(),
            expectedBounds = bounds,
            hasCachedNode = cachedNode != null,
            cachedNodeVisible = cachedNodeVisible,
            cachedNodeBounds = cachedNodeBounds,
            cachedNodeLiveText = cachedLiveText,
            cachedNodeLiveContentDesc = cachedLiveDesc,
            cachedNodeWindowLayer = cachedWindowLayer,
            liveElements = liveEls,
            screenWidth = sw,
            screenHeight = sh,
        )

        val resolved = when (resolution) {
            is LiveTargetResolver.TapRefResolution.Missing -> {
                Log.w(
                    "AatoTargetSnap",
                    "ref=$ref fail_closed label=\"$label\" cachedVisible=$cachedNodeVisible liveText=\"$cachedLiveText\"",
                )
                return resolution.reason
            }
            is LiveTargetResolver.TapRefResolution.Resolved -> resolution
        }

        if (resolved.recoveredStrategy != null) {
            Log.i(
                "AatoTargetSnap",
                "ref=$ref recovered=${resolved.recoveredStrategy} label=\"$label\" px=(${resolved.pixelX},${resolved.pixelY})",
            )
        }
        if (resolved.safeTapPoint.occludedCenter) {
            Log.i(
                "AatoTargetSnap",
                "ref=$ref occluded_center avoided=${resolved.safeTapPoint.avoidedCount} center=(${resolved.bounds.centerX},${resolved.bounds.centerY}) safe=(${resolved.pixelX},${resolved.pixelY})",
            )
        }

        val cx = resolved.pixelX.toFloat().coerceIn(2f, (sw - 2).toFloat())
        val cy = resolved.pixelY.toFloat().coerceIn(2f, (sh - 2).toFloat())

        var tappedOk = false
        val result = overlay.withOverlaySuspended(
            settleMs = 55L,
            isCancelled = isCancelled,
            onSteered = { "Paused and skipped action: user sent a steering message — read the user's new instruction before acting." },
            onCancelled = { "Tap cancelled" },
        ) {
            val ok = dispatchTapGesture(cx, cy, if (longPress) 650L else 75L)
            if (ok) {
                tappedOk = true
                return@withOverlaySuspended "Tapped $ref \"$label\" at (${cx.toInt()},${cy.toInt()})"
            }
            if (!longPress && resolved.usedCachedNode) {
                val clicked = performClickableAncestorAction(cachedNode)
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

    /**
     * Reads live redacted text & contentDescription from a refreshed [AccessibilityNodeInfo],
     * mirroring [ScreenTreePruner]'s DFS non-interactive descendant collapse for clickable cards.
     */
    private fun extractLiveNodeLabels(
        node: AccessibilityNodeInfo,
        expectedLabel: String,
        policy: PolicyGuard,
    ): Pair<String, String> {
        val rawText = node.text?.toString()?.trim().orEmpty().ifEmpty { node.hintText?.toString()?.trim().orEmpty() }
        val rawDesc = node.contentDescription?.toString()?.trim().orEmpty()
        val ownText = policy.redactSensitiveText(rawText)
        val ownDesc = policy.redactSensitiveText(rawDesc)

        if (LiveTargetResolver.isNodeLabelStillValid(expectedLabel, ownText, ownDesc) ||
            node.childCount <= 0 ||
            node.isEditable ||
            node.isScrollable
        ) {
            return ownText to ownDesc
        }

        val mergedParts = ArrayList<String>(5)
        val seenLower = HashSet<String>(8)
        fun addUnique(raw: String) {
            val cleaned = policy.redactSensitiveText(raw.trim()).replace('\n', ' ').trim()
            if (cleaned.isEmpty()) return
            val lower = cleaned.lowercase(java.util.Locale.ROOT)
            if (seenLower.any { it == lower || (lower.length >= 4 && it.contains(lower)) }) return
            if (mergedParts.size < 5) {
                mergedParts.add(cleaned)
                seenLower.add(lower)
            }
        }
        addUnique(ownText)
        addUnique(ownDesc)

        val stack = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        val visited = HashSet<AccessibilityNodeInfo>()
        visited.add(node)
        for (i in node.childCount - 1 downTo 0) {
            node.getChild(i)?.let { stack.addLast(it to 1) }
        }
        var steps = 0
        while (stack.isNotEmpty() && steps < 40 && mergedParts.size < 5) {
            val (child, depth) = stack.removeLast()
            if (!visited.add(child)) continue
            steps++
            if (!child.isVisibleToUser) continue
            val childInteractive = child.isClickable ||
                child.isEditable ||
                child.isCheckable ||
                child.isScrollable ||
                child.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }
            if (childInteractive) continue
            val cText = child.text?.toString()?.trim().orEmpty().ifEmpty { child.hintText?.toString()?.trim().orEmpty() }
            val cDesc = child.contentDescription?.toString()?.trim().orEmpty()
            if (cText.isNotEmpty() || cDesc.isNotEmpty()) {
                addUnique(cText.ifEmpty { cDesc })
            }
            if (depth < 6) {
                for (i in child.childCount - 1 downTo 0) {
                    child.getChild(i)?.let { stack.addLast(it to depth + 1) }
                }
            }
        }
        val mergedText = mergedParts.joinToString(" · ").take(140)
        return mergedText.ifEmpty { ownText } to ownDesc
    }

    fun clickRef(
        ref: String,
        policy: PolicyGuard,
        approved: Boolean,
        isCancelled: () -> Boolean = { false },
    ): String {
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
        return tapRef(ref, policy, longPress = false, approved = approved, isCancelled = isCancelled)
    }

    fun tapPoint(
        x: Int,
        y: Int,
        policy: PolicyGuard,
        longPress: Boolean,
        isCancelled: () -> Boolean = { false },
    ): String {
        if (AatoControlManager.isDeviceLocked(this)) return "BLOCKED: Device is locked — Aato does not operate on the lockscreen."
        val st = getCurrentState()
        if (policy.isBlocked(st.packageName)) return "BLOCKED: ${st.packageName} is restricted."
        val (px, py) = resolvePoint(x, y)
        var tappedOk = false
        val result = overlay.withOverlaySuspended(
            settleMs = 55L,
            isCancelled = isCancelled,
            onSteered = { "Paused and skipped action: user sent a steering message — read the user's new instruction before acting." },
            onCancelled = { "Tap cancelled" },
        ) {
            val ok = dispatchTapGesture(px, py, if (longPress) 650L else 75L)
            tappedOk = ok
            if (ok) "Tapped ($x,$y) -> px(${px.toInt()},${py.toInt()})" else "Tap failed at ($x,$y)"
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
        isCancelled: () -> Boolean = { false },
    ): String {
        if (AatoControlManager.isDeviceLocked(this)) return "BLOCKED: Device is locked — Aato does not operate on the lockscreen."
        val needle = query.trim()
        if (needle.isEmpty()) return "Error: query cannot be empty"
        val snap = captureSnapshot(policy, includeAll = false)
        if (snap.blockedByPolicy) return snap.toCompactText()
        findBestTextMatch(snap.elements, needle, exact)?.let { match ->
            return tapRef(match.ref, policy, longPress = false, approved = approved, isCancelled = isCancelled)
        }
        if (!scroll) return "Text not found: \"$needle\""

        var prevFp = scrollTargetFingerprint(targetRef = null, horizontal = false, policy = policy)
        for (attempt in 1..10) {
            if (isCancelled()) return "Tap cancelled"
            val swipeRes = swipeSmart("up", 420L, policy, isCancelled = isCancelled)
            if (swipeRes.startsWith("Paused and skipped") || swipeRes.endsWith("cancelled", ignoreCase = true)) {
                return swipeRes
            }
            runCatching { Thread.sleep(200L) }
            val nextSnap = captureSnapshot(policy, includeAll = false)
            if (nextSnap.blockedByPolicy) return nextSnap.toCompactText()
            findBestTextMatch(nextSnap.elements, needle, exact)?.let { match ->
                return tapRef(match.ref, policy, longPress = false, approved = approved, isCancelled = isCancelled)
            }
            val nextFp = scrollTargetFingerprint(targetRef = null, horizontal = false, policy = policy)
            if (prevFp.isNotEmpty() && !ScrollHelper.didScrollMove(prevFp, nextFp)) break
            prevFp = nextFp
        }
        return "Text not found after scrolling: \"$needle\""
    }

    fun scrollToText(
        query: String,
        direction: String,
        maxSwipes: Int,
        policy: PolicyGuard,
        targetRef: String? = null,
        isCancelled: () -> Boolean = { false },
    ): String {
        if (AatoControlManager.isDeviceLocked(this)) return "BLOCKED: Device is locked — Aato does not operate on the lockscreen."
        val needle = query.trim()
        if (needle.isEmpty()) return "Error: query cannot be empty"
        if (peekWindowsForText(needle)) return "Found \"$needle\" on current screen"

        val swipeDir = ScrollHelper.SwipeDirection.fromSwipeArg(direction)
            ?: return "Unknown scroll_to direction: $direction (use up|down|left|right)"
        val limit = maxSwipes.coerceIn(1, 20)
        var prevFp = scrollTargetFingerprint(targetRef = targetRef, horizontal = swipeDir.isHorizontal, policy = policy)
        for (attempt in 1..limit) {
            if (isCancelled()) return "Scroll cancelled"
            val res = swipeSmart(swipeDir.wireName, 420L, policy, targetRef = targetRef, isCancelled = isCancelled)
            if (res.startsWith("Error:") || res.startsWith("BLOCKED:") || res.startsWith("Paused and skipped") || res.endsWith("cancelled", ignoreCase = true)) {
                return res
            }
            runCatching { Thread.sleep(200L) }
            if (peekWindowsForText(needle)) {
                return "Found \"$needle\" after $attempt swipe(s)"
            }
            val nextFp = scrollTargetFingerprint(targetRef = targetRef, horizontal = swipeDir.isHorizontal, policy = policy)
            if (prevFp.isNotEmpty() && !ScrollHelper.didScrollMove(prevFp, nextFp)) break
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

    fun typeInto(
        ref: String,
        text: String,
        clear: Boolean,
        submit: Boolean,
        policy: PolicyGuard,
        isCancelled: () -> Boolean = { false },
    ): String {
        if (AatoControlManager.isDeviceLocked(this)) {
            return "BLOCKED: Device is locked — Aato does not operate on the lockscreen."
        }
        when (overlay.awaitOverlayInputHold(isCancelled)) {
            OverlayInputHoldGate.Outcome.CANCELLED -> return "Type cancelled"
            OverlayInputHoldGate.Outcome.SKIPPED_BY_STEER -> {
                return "Paused and skipped action: user sent a steering message — read the user's new instruction before acting."
            }
            OverlayInputHoldGate.Outcome.PROCEED -> Unit
        }
        if (!automationProfileActive) {
            setAutomationProfileActive(true)
            runCatching { Thread.sleep(45L) }
        }
        val st = getCurrentState()
        if (policy.isBlocked(st.packageName)) return "BLOCKED: ${st.packageName} is restricted."

        val (sw, sh) = screenSize()
        val explicitRef = !ref.equals("@focused", ignoreCase = true)
        var targetPkg = st.packageName
        var tapBoundsForWrapper: SurfaceDriver.Bounds? = null

        var targetNode: AccessibilityNodeInfo? = if (!explicitRef) {
            findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: findFirstEditableInWindows()
        } else {
            val pkg = refPackages[ref].orEmpty().ifBlank { st.packageName }
            targetPkg = pkg
            val label = refLabels[ref].orEmpty()
            policy.checkActionAllowed(pkg, label, approvedForStep = false)?.let { return "BLOCKED: $it" }

            val cached = refNodes[ref]
            val cachedBounds = refBounds[ref]
            if (cached == null && cachedBounds == null) {
                return "Error: unknown ref $ref (run `phone snap` first)"
            }
            val live = cached?.takeIf { it.refresh() && it.isVisibleToUser }
            if (live != null) {
                if (isNodeEditable(live)) {
                    live
                } else {
                    // Wrapper ref (Compose TextField / Flutter / custom search row): find editable child first,
                    // otherwise remember live bounds to tap and focus without hijacking an unrelated field!
                    findEditableDescendant(live, maxDepth = 4) ?: run {
                        val r = Rect()
                        live.getBoundsInScreen(r)
                        tapBoundsForWrapper = ScrollHelper.clipBoundsToScreen(
                            SurfaceDriver.Bounds(r.left, r.top, r.right, r.bottom),
                            sw,
                            sh,
                        ) ?: cachedBounds
                        live
                    }
                }
            } else {
                // Drifted ref recovery (same strategy as tapRef)
                val meta = refMeta[ref]
                var recoveredBounds = cachedBounds
                if (meta != null && cachedBounds != null) {
                    val liveEls = runCatching { peekLiveElementsForSnap(policy) }.getOrDefault(emptyList())
                    val recovered = LiveTargetResolver.resolveDriftedRef(
                        expectedUid = meta.first,
                        expectedViewId = meta.second,
                        expectedLabel = label,
                        liveElements = liveEls,
                        screenWidth = sw,
                        screenHeight = sh,
                        expectedBounds = cachedBounds,
                    )
                    if (recovered != null) {
                        recoveredBounds = recovered.element.bounds
                    }
                }
                tapBoundsForWrapper = recoveredBounds?.let { ScrollHelper.clipBoundsToScreen(it, sw, sh) ?: it }
                null
            }
        }

        val ime = if (Build.VERSION.SDK_INT >= 33) imeBridge as? AatoAccessibilityIme else null
        val genBeforeFocus = if (Build.VERSION.SDK_INT >= 33) ime?.inputGeneration ?: 0L else 0L
        val prevFocused = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)

        // Ensure targetNode (or wrapper) actually holds input focus before typing
        val needsWrapperTap = tapBoundsForWrapper != null && (targetNode == null || !isNodeEditable(targetNode))
        val needsFocus = needsWrapperTap ||
            targetNode == null ||
            !targetNode.refresh() ||
            !targetNode.isFocused ||
            (Build.VERSION.SDK_INT >= 33 && ime?.hasLiveConnectionFor(targetPkg) != true)

        if (needsFocus) {
            if (!needsWrapperTap && targetNode != null) {
                targetNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                runCatching { Thread.sleep(50L) }
            }
            val focusedAfterAction = targetNode != null &&
                targetNode.refresh() &&
                targetNode.isFocused &&
                (Build.VERSION.SDK_INT < 33 || ime?.hasLiveConnectionFor(targetPkg) == true)

            if (!focusedAfterAction) {
                val liveTapBounds = tapBoundsForWrapper ?: targetNode?.let { n ->
                    val r = Rect()
                    n.getBoundsInScreen(r)
                    ScrollHelper.clipBoundsToScreen(SurfaceDriver.Bounds(r.left, r.top, r.right, r.bottom), sw, sh)
                } ?: refBounds[ref]?.let { ScrollHelper.clipBoundsToScreen(it, sw, sh) }

                if (liveTapBounds != null) {
                    val interrupted = overlay.withOverlaySuspended(
                        settleMs = 35L,
                        isCancelled = isCancelled,
                        onSteered = { "Paused and skipped action: user sent a steering message — read the user's new instruction before acting." },
                        onCancelled = { "Type cancelled" },
                    ) {
                        dispatchTapGesture(liveTapBounds.centerX.toFloat(), liveTapBounds.centerY.toFloat(), 65L)
                        null
                    }
                    if (interrupted != null) return interrupted
                }
                // Wait up to 360ms for FOCUS_INPUT or API 33+ InputMethod.onStartInput to attach
                for (poll in 0 until 9) {
                    if (isCancelled()) return "Type cancelled"
                    runCatching { Thread.sleep(40L) }
                    val newFocus = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                    val icReady = Build.VERSION.SDK_INT >= 33 &&
                        ime != null &&
                        ime.hasLiveConnectionFor(targetPkg) &&
                        (!needsWrapperTap || ime.inputGeneration != genBeforeFocus || (newFocus != null && newFocus != prevFocused))
                    if (newFocus != null && (!needsWrapperTap || newFocus != prevFocused || icReady)) {
                        targetNode = newFocus
                        if (icReady || Build.VERSION.SDK_INT < 33) break
                    } else if (icReady) {
                        break
                    }
                }
            }
        }

        if (targetNode == null && (Build.VERSION.SDK_INT < 33 || ime?.hasLiveConnectionFor(targetPkg) != true)) {
            return "Error: no editable field for $ref (tap the input field or run `phone snap` first)"
        }

        var ok = false
        var usedPath = ""

        // Path 1 (API 33+ Primary): AccessibilityInputConnection (works natively on EditText, WebView, Compose, Flutter)
        if (Build.VERSION.SDK_INT >= 33 && ime != null && ime.hasLiveConnectionFor(targetPkg)) {
            targetNode?.refresh()
            val beforeText = targetNode?.text?.toString()
            val beforeHint = targetNode?.isShowingHintText == true
            val hintText = targetNode?.hintText?.toString()
            val isPwd = targetNode?.isPassword == true
            val expectedAfter = if (clear || isPwd) {
                text
            } else {
                TextInputHelper.resolveTextForSetText(beforeText, hintText, beforeHint, text, clear = false, isPassword = false)
            }
            val dispatched = ime.commitTextToFocused(text = text, clear = clear, expectedPackage = targetPkg)
            if (dispatched) {
                // Verify via surrounding text or node refresh (up to 120ms) without double-typing on success
                if (isPwd) {
                    ok = true
                } else {
                    for (attempt in 0 until 4) {
                        if (attempt > 0) runCatching { Thread.sleep(40L) }
                        val surr = ime.currentSurroundingText()
                        if (surr != null && TextInputHelper.didSetTextApply(
                                beforeText = beforeText,
                                beforeShowingHint = beforeHint,
                                afterText = surr,
                                afterShowingHint = false,
                                requestedText = expectedAfter,
                                clear = clear,
                                isPassword = false,
                                hintText = hintText,
                            )
                        ) {
                            ok = true
                            break
                        }
                        if (targetNode != null && targetNode.refresh()) {
                            if (TextInputHelper.didSetTextApply(
                                    beforeText = beforeText,
                                    beforeShowingHint = beforeHint,
                                    afterText = targetNode.text?.toString(),
                                    afterShowingHint = targetNode.isShowingHintText,
                                    requestedText = expectedAfter,
                                    clear = clear,
                                    isPassword = false,
                                    hintText = hintText,
                                )
                            ) {
                                ok = true
                                break
                            }
                        }
                    }
                    // If node readback is opaque (e.g. Flutter canvas) and surrounding text matched or wasn't stale, trust IC commit
                    if (!ok && targetNode == null) ok = true
                }
                if (ok) usedPath = "ime"
            }
        }

        // Path 2 (API 31-32 or IC fallback): Verified ACTION_SET_TEXT
        if (!ok && targetNode != null) {
            ok = tryVerifiedSetText(targetNode, text, clear)
            if (ok) usedPath = "set_text"
        }

        // Path 3 (Last resort when non-empty text failed both IC & ACTION_SET_TEXT): Safe clipboard ACTION_PASTE
        if (!ok && text.isNotEmpty() && targetNode != null) {
            targetNode.refresh()
            val beforeText = targetNode.text?.toString()
            val beforeHint = targetNode.isShowingHintText
            val hintText = targetNode.hintText?.toString()
            val isPwd = targetNode.isPassword
            val canPaste = isNodeEditable(targetNode) ||
                targetNode.actionList.any { it.id == AccessibilityNodeInfo.ACTION_PASTE }
            if (canPaste) {
                val existingLen = TextInputHelper.effectiveTextLength(
                    text = beforeText,
                    hintText = hintText,
                    isShowingHintText = beforeHint,
                )
                if (existingLen > 0) {
                    val selArgs = Bundle().apply {
                        if (clear) {
                            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, existingLen)
                        } else {
                            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, existingLen)
                            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, existingLen)
                        }
                    }
                    targetNode.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs)
                    runCatching { Thread.sleep(25L) }
                }

                val priorPending = pendingClipboardCleanup.getAndSet(null)
                priorPending?.let { ui.removeCallbacks(it.runnable) }

                val priorRef = AtomicReference<ClipData?>(priorPending?.originalClip)
                val clipSetOk = AtomicBoolean(false)
                val clipSetLatch = CountDownLatch(1)
                ui.post {
                    runCatching {
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        if (priorPending == null) {
                            priorRef.set(cm.primaryClip)
                        }
                        val clip = ClipData.newPlainText("aato", text).apply {
                            if (Build.VERSION.SDK_INT >= 33) {
                                description.extras = PersistableBundle().apply {
                                    putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                                }
                            }
                        }
                        cm.setPrimaryClip(clip)
                        clipSetOk.set(true)
                    }
                    clipSetLatch.countDown()
                }
                val setReady = clipSetLatch.await(1, TimeUnit.SECONDS) && clipSetOk.get()

                if (setReady) {
                    val pasteAccepted = targetNode.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                    if (pasteAccepted) {
                        if (isPwd) {
                            ok = true
                        } else {
                            val expected = TextInputHelper.resolveTextForSetText(beforeText, hintText, beforeHint, text, clear, false)
                            for (attempt in 0 until 4) {
                                if (attempt > 0) runCatching { Thread.sleep(30L) }
                                targetNode.refresh()
                                if (TextInputHelper.didSetTextApply(
                                        beforeText = beforeText,
                                        beforeShowingHint = beforeHint,
                                        afterText = targetNode.text?.toString(),
                                        afterShowingHint = targetNode.isShowingHintText,
                                        requestedText = expected,
                                        clear = clear,
                                        isPassword = false,
                                        hintText = hintText,
                                    )
                                ) {
                                    ok = true
                                    break
                                }
                            }
                        }
                        if (ok) usedPath = "paste"
                    }

                    // Restore original clipboard ONLY when readable (never call clearPrimaryClip when background
                    // Android 10+ denied primaryClip read and returned null, which would wipe the user's clipboard!).
                    val prior = priorRef.get()
                    if (prior != null) {
                        lateinit var entry: PendingClipboardRestore
                        val cleanup = Runnable {
                            pendingClipboardCleanup.compareAndSet(entry, null)
                            runCatching {
                                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                cm.setPrimaryClip(prior)
                            }
                        }
                        entry = PendingClipboardRestore(cleanup, prior)
                        pendingClipboardCleanup.getAndSet(entry)?.let { ui.removeCallbacks(it.runnable) }
                        ui.postDelayed(cleanup, 450L)
                    }
                }
            }
        }

        if (!ok) {
            return "Failed to type into $ref (try tapping it first)"
        }

        if (submit) {
            runCatching { Thread.sleep(55L) }
            val (subOk, subLabel) = submitFocusedEditor(targetNode, targetPkg)
            return if (subOk) {
                "Typed and submitted into $ref ($usedPath/$subLabel)"
            } else {
                "Failed to submit after typing into $ref"
            }
        }
        return if (clear && text.isEmpty()) "Cleared $ref ($usedPath)" else "Typed into $ref ($usedPath)"
    }

    private fun submitFocusedEditor(targetNode: AccessibilityNodeInfo?, expectedPkg: String?): Pair<Boolean, String> {
        if (Build.VERSION.SDK_INT >= 33) {
            val ime = imeBridge as? AatoAccessibilityIme
            if (ime != null && ime.hasLiveConnectionFor(expectedPkg)) {
                val res = ime.submitFocused(expectedPkg)
                if (res.dispatched) return true to res.label
            }
        }
        val focusNode = targetNode?.takeIf { it.refresh() } ?: findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focusNode != null && focusNode.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)) {
            return true to "ACTION_IME_ENTER"
        }
        return false to "NONE"
    }

    private fun isNodeEditable(n: AccessibilityNodeInfo): Boolean =
        n.isEditable ||
            n.className?.toString()?.contains("EditText") == true ||
            n.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT }

    private fun findEditableDescendant(root: AccessibilityNodeInfo, maxDepth: Int): AccessibilityNodeInfo? {
        val queue = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        queue.addLast(root to 0)
        var visited = 0
        while (queue.isNotEmpty() && visited < 80) {
            val (n, d) = queue.removeFirst()
            visited++
            if (d > 0 && n.isVisibleToUser && isNodeEditable(n)) return n
            if (d < maxDepth) {
                for (i in 0 until n.childCount) {
                    n.getChild(i)?.let { queue.addLast(it to d + 1) }
                }
            }
        }
        return null
    }

    private fun tryVerifiedSetText(targetNode: AccessibilityNodeInfo, text: String, clear: Boolean): Boolean {
        targetNode.refresh()
        val beforeText = targetNode.text?.toString()
        val beforeHint = targetNode.isShowingHintText
        val hintText = targetNode.hintText?.toString()
        val isPwd = targetNode.isPassword
        val desired = TextInputHelper.resolveTextForSetText(
            existingText = beforeText,
            hintText = hintText,
            isShowingHintText = beforeHint,
            newText = text,
            clear = clear,
            isPassword = isPwd,
        )
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, desired)
        }
        val accepted = targetNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (!accepted) return false
        if (isPwd) return true

        // Poll up to 125ms (0, 25, 50, 75, 100, 125ms) so async Compose / WebView / Flutter AX trees
        // finish committing ACTION_SET_TEXT before declaring a silent no-op and falling back.
        for (attempt in 0 until 6) {
            if (attempt > 0) runCatching { Thread.sleep(25L) }
            targetNode.refresh()
            if (TextInputHelper.didSetTextApply(
                    beforeText = beforeText,
                    beforeShowingHint = beforeHint,
                    afterText = targetNode.text?.toString(),
                    afterShowingHint = targetNode.isShowingHintText,
                    requestedText = desired,
                    clear = clear,
                    isPassword = false,
                    hintText = hintText,
                )
            ) {
                return true
            }
        }
        return false
    }

    private fun findFirstEditableInWindows(): AccessibilityNodeInfo? {
        val wins = (windows ?: emptyList())
            .filter {
                it.type == AccessibilityWindowInfo.TYPE_APPLICATION ||
                    (it.type == AccessibilityWindowInfo.TYPE_SYSTEM && it.isFocused)
            }
            .sortedWith(compareByDescending<AccessibilityWindowInfo> { it.layer }.thenByDescending { it.isFocused })
        val roots = wins.mapNotNull { it.root }.ifEmpty { listOfNotNull(rootInActiveWindow) }
        for (root in roots) {
            val stack = ArrayDeque<AccessibilityNodeInfo>()
            stack.addLast(root)
            var visited = 0
            while (stack.isNotEmpty() && visited < 400) {
                val n = stack.removeLast()
                visited++
                if (n.isVisibleToUser && isNodeEditable(n)) {
                    return n
                }
                for (i in n.childCount - 1 downTo 0) {
                    n.getChild(i)?.let { stack.addLast(it) }
                }
            }
        }
        return null
    }

    /**
     * Container-aware smart swipe:
     * - Suspends overlays so zero touches are dropped as obscured
     * - Targets the largest visible scrollable feed / WebView (for up/down) or horizontal carousel (for left/right)
     * - Safely avoids sticky top headers and bottom navigation bars
     * - Resolves explicit `@ref` targets (walking up to the enclosing scrollable container if `@ref` is an item inside a list/carousel)
     * - Auto-selects the best scrollable container ranked by window Z-order, focus, axis match, and area
     * - Verifies scroll movement against the target container's own subtree (not fixed headers) before firing a11y fallback
     */
    fun swipeSmart(
        direction: String,
        durationMs: Long,
        policy: PolicyGuard,
        targetRef: String? = null,
        isCancelled: () -> Boolean = { false },
    ): String {
        if (AatoControlManager.isDeviceLocked(this)) return "BLOCKED: Device is locked — Aato does not operate on the lockscreen."
        val swipeDir = ScrollHelper.SwipeDirection.fromSwipeArg(direction)
            ?: return "Unknown swipe direction: $direction (use up|down|left|right)"
        val dir = swipeDir.wireName
        var feedbackCoords: Quad? = null
        val result = overlay.withOverlaySuspended(
            settleMs = 55L,
            isCancelled = isCancelled,
            onSteered = { "Paused and skipped action: user sent a steering message — read the user's new instruction before acting." },
            onCancelled = { "Swipe cancelled" },
        ) {
            val st = getCurrentState()
            if (policy.isBlocked(st.packageName)) return@withOverlaySuspended "BLOCKED: ${st.packageName} is restricted."

            val (sw, sh) = screenSize()
            val resolved: Pair<AccessibilityNodeInfo?, SurfaceDriver.Bounds> = if (targetRef != null) {
                val refPkg = refPackages[targetRef].orEmpty()
                if (refPkg.isNotBlank() && policy.isBlocked(refPkg)) {
                    return@withOverlaySuspended "BLOCKED: $refPkg is restricted."
                }
                resolveScrollTarget(targetRef, swipeDir.isHorizontal, sw, sh, policy)
                    ?: return@withOverlaySuspended "Error: unknown ref $targetRef (run `phone snap` first)"
            } else {
                val auto = findBestScrollContainer(horizontal = swipeDir.isHorizontal, sw = sw, sh = sh)
                if (auto != null) {
                    auto.first to auto.second
                } else {
                    null to SurfaceDriver.Bounds(
                        (sw * 0.12f).toInt(),
                        (sh * 0.20f).toInt(),
                        (sw * 0.88f).toInt(),
                        (sh * 0.76f).toInt(),
                    )
                }
            }

            val containerNode = resolved.first
            val box = resolved.second
            val swipeQuad = ScrollHelper.computeSwipeQuad(box, swipeDir, sw, sh)
            val quad = Quad(swipeQuad.x1, swipeQuad.y1, swipeQuad.x2, swipeQuad.y2)
            val (x1, y1, x2, y2) = quad

            val beforeFp = containerSubtreeFingerprint(containerNode, swipeDir.isHorizontal, sw, sh)
            val ok = dispatchSwipeGesture(x1, y1, x2, y2, durationMs.coerceIn(240L, 1200L), settleHoldMs = 65L)
            if (ok) {
                feedbackCoords = quad
                runCatching { Thread.sleep(150L) }
            }
            val afterFp = containerSubtreeFingerprint(containerNode, swipeDir.isHorizontal, sw, sh)
            val moved = ScrollHelper.didScrollMove(beforeFp, afterFp)

            if ((!ok || !moved) && containerNode != null) {
                val action = when (swipeDir) {
                    ScrollHelper.SwipeDirection.UP -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                    ScrollHelper.SwipeDirection.DOWN -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                    ScrollHelper.SwipeDirection.LEFT -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id
                    ScrollHelper.SwipeDirection.RIGHT -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id
                }
                val fallbackAction = if (swipeDir == ScrollHelper.SwipeDirection.UP || swipeDir == ScrollHelper.SwipeDirection.LEFT) {
                    AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                } else {
                    AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                }
                if (containerNode.refresh() &&
                    (containerNode.performAction(action) || containerNode.performAction(fallbackAction))
                ) {
                    feedbackCoords = quad
                    // Let Android ScrollView/RecyclerView smooth-scroll animation start before `--snap` settle observes it
                    runCatching { Thread.sleep(180L) }
                    val refNote = if (targetRef != null) " inside $targetRef" else ""
                    return@withOverlaySuspended "Scrolled $dir$refNote via accessibility fallback"
                }
            }
            if (ok) {
                val refNote = if (targetRef != null) " inside $targetRef" else ""
                "Swiped $dir$refNote (${x1.toInt()},${y1.toInt()})->(${x2.toInt()},${y2.toInt()})"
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

    private fun resolveScrollTarget(
        ref: String,
        horizontal: Boolean,
        sw: Int,
        sh: Int,
        policy: PolicyGuard,
    ): Pair<AccessibilityNodeInfo?, SurfaceDriver.Bounds>? {
        val fallbackBounds = refBounds[ref] ?: return null
        val cachedNode = refNodes[ref]
        val liveNode = cachedNode?.takeIf { it.refresh() && it.isVisibleToUser }

        if (liveNode != null) {
            val enclosing = findEnclosingScrollable(liveNode, horizontal, sh)
            val chosen = enclosing ?: liveNode
            val r = Rect()
            chosen.getBoundsInScreen(r)
            val clipped = ScrollHelper.clipBoundsToScreen(SurfaceDriver.Bounds(r.left, r.top, r.right, r.bottom), sw, sh)
            if (clipped != null && clipped.width >= 40 && clipped.height >= 40) {
                return (if (enclosing != null) enclosing else chosen.takeIf { isNodeScrollable(it) }) to clipped
            }
        }

        // Fallback to drifted ref recovery if cached node went stale
        val meta = refMeta[ref]
        val label = refLabels[ref].orEmpty()
        var targetBounds = fallbackBounds
        if (meta != null) {
            val liveEls = runCatching { peekLiveElementsForSnap(policy) }.getOrDefault(emptyList())
            val recovered = LiveTargetResolver.resolveDriftedRef(
                expectedUid = meta.first,
                expectedViewId = meta.second,
                expectedLabel = label,
                liveElements = liveEls,
                screenWidth = sw,
                screenHeight = sh,
                expectedBounds = fallbackBounds,
            )
            if (recovered != null) {
                targetBounds = recovered.element.bounds
            }
        }
        val clipped = ScrollHelper.clipBoundsToScreen(targetBounds, sw, sh) ?: targetBounds
        return null to clipped
    }

    private fun isNodeScrollable(n: AccessibilityNodeInfo): Boolean {
        val cls = n.className?.toString().orEmpty()
        return n.isScrollable ||
            cls.contains("ScrollView") ||
            cls.contains("RecyclerView") ||
            cls.contains("WebView") ||
            cls.contains("ViewPager") ||
            n.actionList.any {
                it.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD ||
                    it.id == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD ||
                    it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.id ||
                    it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id ||
                    it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id ||
                    it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id
            }
    }

    private fun findEnclosingScrollable(node: AccessibilityNodeInfo, horizontal: Boolean, sh: Int): AccessibilityNodeInfo? {
        var cur: AccessibilityNodeInfo? = node
        var anyScrollable: AccessibilityNodeInfo? = null
        var depth = 0
        val r = Rect()
        while (cur != null && depth <= 6) {
            if (cur.refresh() && cur.isVisibleToUser && isNodeScrollable(cur)) {
                cur.getBoundsInScreen(r)
                val acts = cur.actionList
                val axis = ScrollHelper.inferAxes(
                    className = cur.className?.toString().orEmpty(),
                    bounds = SurfaceDriver.Bounds(r.left, r.top, r.right, r.bottom),
                    screenHeight = sh,
                    canScrollUp = acts.any { it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.id },
                    canScrollDown = acts.any { it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id },
                    canScrollLeft = acts.any { it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id },
                    canScrollRight = acts.any { it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id },
                )
                if (ScrollHelper.axisMatches(axis, horizontal)) return cur
                if (anyScrollable == null) anyScrollable = cur
            }
            cur = cur.parent
            depth++
        }
        return anyScrollable
    }

    private fun findBestScrollContainer(horizontal: Boolean, sw: Int, sh: Int): Pair<AccessibilityNodeInfo, SurfaceDriver.Bounds>? {
        val candidates = mutableListOf<ScrollHelper.ScrollCandidate>()
        val nodeById = HashMap<Long, AccessibilityNodeInfo>()
        var nextId = 1L
        val wins = windows ?: emptyList()
        val r = Rect()
        for (win in wins) {
            val kind = mapWindowKind(win.type)
            if (kind != ScreenTreePruner.WindowKind.APPLICATION &&
                !(kind == ScreenTreePruner.WindowKind.SYSTEM && win.isFocused)
            ) {
                continue
            }
            val root = win.root ?: continue
            val stack = ArrayDeque<AccessibilityNodeInfo>()
            val seen = HashSet<AccessibilityNodeInfo>()
            stack.addLast(root)
            var visited = 0
            while (stack.isNotEmpty() && visited < 1_500) {
                val n = stack.removeLast()
                if (!seen.add(n)) continue
                visited++
                for (i in n.childCount - 1 downTo 0) n.getChild(i)?.let { stack.addLast(it) }
                if (!n.isVisibleToUser) continue
                if (!isNodeScrollable(n)) continue

                n.getBoundsInScreen(r)
                val acts = n.actionList
                val id = nextId++
                nodeById[id] = n
                candidates.add(
                    ScrollHelper.ScrollCandidate(
                        id = id,
                        windowLayer = win.layer,
                        windowFocused = win.isFocused,
                        windowActive = win.isActive,
                        windowKind = kind,
                        className = n.className?.toString().orEmpty(),
                        bounds = SurfaceDriver.Bounds(r.left, r.top, r.right, r.bottom),
                        isScrollable = n.isScrollable,
                        canScrollForward = acts.any { it.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD },
                        canScrollBackward = acts.any { it.id == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD },
                        canScrollUp = acts.any { it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.id },
                        canScrollDown = acts.any { it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id },
                        canScrollLeft = acts.any { it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id },
                        canScrollRight = acts.any { it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id },
                    ),
                )
            }
        }
        val selected = ScrollHelper.selectBestContainer(
            candidates = candidates,
            horizontal = horizontal,
            screenWidth = sw,
            screenHeight = sh,
        ) ?: return null
        val node = nodeById[selected.candidate.id] ?: return null
        return node to selected.clippedBounds
    }

    fun swipeCoords(
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        durationMs: Long,
        policy: PolicyGuard,
        isCancelled: () -> Boolean = { false },
    ): String {
        if (AatoControlManager.isDeviceLocked(this)) return "BLOCKED: Device is locked — Aato does not operate on the lockscreen."
        val st = getCurrentState()
        if (policy.isBlocked(st.packageName)) return "BLOCKED: ${st.packageName} is restricted."
        val (px1, py1) = resolvePoint(x1, y1)
        val (px2, py2) = resolvePoint(x2, y2)
        var swipedOk = false
        val result = overlay.withOverlaySuspended(
            settleMs = 55L,
            isCancelled = isCancelled,
            onSteered = { "Paused and skipped action: user sent a steering message — read the user's new instruction before acting." },
            onCancelled = { "Swipe cancelled" },
        ) {
            val ok = dispatchSwipeGesture(px1, py1, px2, py2, durationMs.coerceIn(120L, 1500L))
            swipedOk = ok
            if (ok) "Swiped (${px1.toInt()},${py1.toInt()})->(${px2.toInt()},${py2.toInt()})" else "Swipe cancelled"
        }
        if (swipedOk && AatoApp.instance.prefs.touchRipplesEnabled) {
            overlay.showSwipeFeedback(px1, py1, px2, py2)
        }
        return result
    }

    fun pressKey(key: String, isCancelled: () -> Boolean = { false }): String {
        if (AatoControlManager.isDeviceLocked(this)) return "BLOCKED: Device is locked — Aato does not operate on the lockscreen."
        if (key.equals("enter", ignoreCase = true)) {
            when (overlay.awaitOverlayInputHold(isCancelled)) {
                OverlayInputHoldGate.Outcome.CANCELLED -> return "Key cancelled"
                OverlayInputHoldGate.Outcome.SKIPPED_BY_STEER -> {
                    return "Paused and skipped action: user sent a steering message — read the user's new instruction before acting."
                }
                OverlayInputHoldGate.Outcome.PROCEED -> Unit
            }
        }
        val ok = when (key.lowercase()) {
            "back" -> performGlobalAction(GLOBAL_ACTION_BACK)
            "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
            "recents" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
            "notifications" -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
            "quick_settings" -> performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
            "enter" -> submitFocusedEditor(null, getCurrentState().packageName).first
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

    private fun scrollTargetFingerprint(targetRef: String?, horizontal: Boolean, policy: PolicyGuard): String {
        val (sw, sh) = screenSize()
        val container = if (targetRef != null) {
            resolveScrollTarget(targetRef, horizontal, sw, sh, policy)?.first
        } else {
            findBestScrollContainer(horizontal = horizontal, sw = sw, sh = sh)?.first
        }
        return containerSubtreeFingerprint(container, horizontal, sw, sh)
    }

    /**
     * Fingerprints visible labels and (left, top) coordinates inside [container] so static headers
     * outside the scrolling list never cause false no-op detection (double-scroll overshoot or
     * premature scroll_to/tap_text abort).
     */
    private fun containerSubtreeFingerprint(
        container: AccessibilityNodeInfo?,
        fallbackHorizontal: Boolean,
        sw: Int,
        sh: Int,
    ): String {
        val targetRoot = when {
            container != null && container.refresh() -> container
            container != null -> findBestScrollContainer(fallbackHorizontal, sw, sh)?.first ?: rootInActiveWindow
            else -> findBestScrollContainer(fallbackHorizontal, sw, sh)?.first ?: rootInActiveWindow
        } ?: return ""

        val screenRect = Rect(0, 0, sw, sh)
        val items = ArrayList<ScrollHelper.FingerprintItem>(ScrollHelper.DEFAULT_FINGERPRINT_LIMIT)
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.addLast(targetRoot)
        val r = Rect()
        val limit = if (container != null) ScrollHelper.DEFAULT_FINGERPRINT_LIMIT else 96
        while (stack.isNotEmpty() && items.size < limit) {
            val n = stack.removeLast()
            for (i in n.childCount - 1 downTo 0) n.getChild(i)?.let { stack.addLast(it) }
            if (!n.isVisibleToUser) continue
            val t = n.text?.toString()?.trim().orEmpty().ifEmpty { n.contentDescription?.toString()?.trim().orEmpty() }
            if (t.isNotEmpty()) {
                n.getBoundsInScreen(r)
                if (r.width() > 0 && r.height() > 0 && Rect.intersects(r, screenRect)) {
                    items.add(ScrollHelper.FingerprintItem(t, r.left, r.top))
                }
            }
        }
        return ScrollHelper.buildFingerprint(items, maxItems = limit)
    }

    /** Draws crisp Set-of-Mark `@eN` pills on interactive elements so vision models never guess pixel coords. */
    private fun drawSetOfMark(bmp: Bitmap, origW: Int, origH: Int, elements: List<SurfaceDriver.ElementInfo>) {
        val canvas = Canvas(bmp)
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
        val charWidthPx = maxOf(textPaint.measureText("0"), textPaint.measureText("@e00") / 4f)
        val layout = SetOfMarkLayout.plan(
            elements = elements,
            origWidth = origW,
            origHeight = origH,
            bitmapWidth = bmp.width,
            bitmapHeight = bmp.height,
            charWidthPx = charWidthPx,
            lineHeightPx = textPaint.textSize,
        )
        // Draw element outlines before pills so borders from wrapping cards never cross over smaller badges.
        val rect = RectF()
        for (badge in layout.placed) {
            rect.set(badge.box.left, badge.box.top, badge.box.right, badge.box.bottom)
            canvas.drawRoundRect(rect, 4f, 4f, boxPaint)
        }
        for (badge in layout.placed) {
            rect.set(badge.tagRect.left, badge.tagRect.top, badge.tagRect.right, badge.tagRect.bottom)
            canvas.drawRoundRect(rect, 4f, 4f, pillPaint)
            canvas.drawText(badge.ref, rect.left + 4f, rect.bottom - 4f, textPaint)
        }
    }

    private fun dispatchSwipeGesture(
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        durationMs: Long,
        settleHoldMs: Long = 0L,
    ): Boolean {
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        val useHold = settleHoldMs > 0L
        val stroke1 = GestureDescription.StrokeDescription(path, 0, durationMs, useHold)
        val gd1 = GestureDescription.Builder()
            .addStroke(stroke1)
            .build()
        val latch = CountDownLatch(1)
        var completed = false
        val dispatched = dispatchGesture(
            gd1,
            object : GestureResultCallback() {
                override fun onCompleted(d: GestureDescription?) {
                    if (!useHold) {
                        completed = true
                        latch.countDown()
                        return
                    }
                    // Brief zero-velocity hold at endpoint kills OverScroller fling overshoot so
                    // scrolling moves predictably page-by-page without skipping items.
                    val holdPath = Path().apply {
                        moveTo(x2, y2)
                        lineTo(x2, y2)
                    }
                    val gd2 = GestureDescription.Builder()
                        .addStroke(stroke1.continueStroke(holdPath, 0L, settleHoldMs, false))
                        .build()
                    val dispatched2 = dispatchGesture(
                        gd2,
                        object : GestureResultCallback() {
                            override fun onCompleted(d2: GestureDescription?) { completed = true; latch.countDown() }
                            override fun onCancelled(d2: GestureDescription?) { latch.countDown() }
                        },
                        null,
                    )
                    if (!dispatched2) latch.countDown()
                }
                override fun onCancelled(d: GestureDescription?) { latch.countDown() }
            },
            null,
        )
        if (dispatched) latch.await(4, TimeUnit.SECONDS)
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
