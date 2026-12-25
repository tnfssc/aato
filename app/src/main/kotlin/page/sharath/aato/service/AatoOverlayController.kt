package page.sharath.aato.service

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewOutlineProvider
import android.view.WindowInsets
import android.view.WindowInsetsAnimation
import android.view.WindowManager
import android.view.animation.PathInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.compose.ui.graphics.toArgb
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import page.sharath.aato.AatoApp
import page.sharath.aato.core.AgentSession
import page.sharath.aato.core.AsrClient
import page.sharath.aato.core.UtteranceFilter
import page.sharath.aato.data.StreamStore
import page.sharath.aato.ui.AatoHaptics
import page.sharath.aato.ui.MainActivity
import page.sharath.aato.ui.theme.AatoAccent
import page.sharath.aato.ui.theme.buildAatoPalette
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Bone-grade native `TYPE_ACCESSIBILITY_OVERLAY` controller across all 5 surfaces plus visual
 * action telemetry (`ActionTelemetryOverlay`).
 *
 * Strictly hidden while inside Aato's own `MainActivity` and synchronously detached via an atomic
 * reference-counted suspend guard during every `phone snap` / `screenshot` / `tap` / `swipe` so
 * banking apps never see `FLAG_WINDOW_IS_OBSCURED`:
 * 1. **Architectural Geometric Orb**: zero-allocation obsidian disc with Aato's open 255° orbital
 *    arc, auto-tucking idle edge handle, velocity-aware spring snap, and magnetic dismiss zone.
 * 2. **Live Run Dynamic Pill**: sleek centered compact capsule with pulsing emerald dot, live
 *    plan/status crossfade, tabular step counter, velocity-aware top/bottom spring snap, and
 *    integrated Stop circle.
 * 3. **Collapsible Takeover Island**: compact amber top bar with swipe-up-to-minimize into a tiny
 *    floating `"Continue ▸"` edge pill (plus swipe-down bottom Choice/Input cards).
 * 4. **Adaptive 2-Stage Flush-Bottom Floating Drawer**: frosted blur-behind obsidian sheet
 *    (40% empty / 70% active), frame-synced `WindowInsetsAnimation.Callback` IME tracking,
 *    incremental message diffing, and inline `AatoVoiceController` voice-to-text composer.
 * 5. **Completion Pill**: spring-entering swipe-to-fling toast with touch-paused auto-dismiss.
 */
class AatoOverlayController(
    private val service: AccessibilityService,
    private val onStopRequested: () -> Unit,
) {
    private val ui = Handler(Looper.getMainLooper())
    private val wm = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val dp = service.resources.displayMetrics.density
    private val hairlinePx = maxOf(1, (0.75f * dp).toInt())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val expoOut = PathInterpolator(0.22f, 1f, 0.36f, 1f)

    // Visual hands telemetry (100% non-touchable, auto-detaching)
    private val telemetryOverlay = ActionTelemetryOverlay(service, wm)

    // Atomic suspend depth guard (race-free across worker & main threads)
    private val suspendDepth = AtomicInteger(0)
    private val isSuspended: Boolean get() = suspendDepth.get() > 0

    // Surface 1: Architectural Floating Obsidian Orb + drag-to-dismiss zone
    private var orbView: ObsidianOrbView? = null
    private var orbLp: WindowManager.LayoutParams? = null
    private var orbSnapAnim: ValueAnimator? = null
    private var orbPulseAnim: ValueAnimator? = null
    private var orbTucked = false
    private var orbDragging = false
    private val orbIdleTuckRunnable = Runnable { tuckOrbIfIdle() }
    private var dismissZoneView: FrameLayout? = null
    private var dismissZoneCircle: FrameLayout? = null
    private var orbOnRight = AatoApp.instance.prefs.orbOnRight
    private var orbYFraction = AatoApp.instance.prefs.orbYFraction
    private var orbDismissedTemporarily = false
    private var externalImeVisible = false

    // Surface 2: Live run dynamic pill (compact centered capsule + Live Mic + Stop circle)
    private var dockView: FrameLayout? = null
    private var dockLp: WindowManager.LayoutParams? = null
    private var statusTitle: TextView? = null
    private var statusSub: TextView? = null
    private var stepBadge: TextView? = null
    private var liveDot: View? = null
    private var dockMicBtn: FrameLayout? = null
    private var dockMicGlyph: OverlayGlyphView? = null
    private var dotAnim: ValueAnimator? = null
    private var snapAnim: ValueAnimator? = null
    private var dockedAtTop = false

    // Surface 2b: Hands-Free Live Voice Pill (idle continuous VAD / Realtime steering surface)
    private var liveVoiceController: AatoVoiceController? = null
    @Volatile
    private var liveVoiceActive = false
    private var liveVoicePartial = ""
    private var liveVoiceStatus = "Live · listening"
    private var livePillView: FrameLayout? = null
    private var livePillLp: WindowManager.LayoutParams? = null
    private var livePillTitle: TextView? = null
    private var livePillSub: TextView? = null
    private var livePillDot: View? = null
    private var livePillMicBtn: FrameLayout? = null
    private var livePillDotAnim: ValueAnimator? = null
    private var livePillSnapAnim: ValueAnimator? = null

    val isLiveVoiceActive: Boolean
        get() = liveVoiceActive

    // Surface 3: Collapsible Ask Takeover island / minimized edge pill / Choice card
    private var askView: LinearLayout? = null
    private var askViewIsTop = false
    private var askMinPill: LinearLayout? = null
    private var askDotAnim: ValueAnimator? = null
    private var askSnapAnim: ValueAnimator? = null
    private var activeAskChatId: String? = null
    private var activeAskPayload: AgentSession.AskPayload? = null
    private var askMinimized = false

    // Surface 4: Adaptive 2-Stage Flush-Bottom Floating Drawer
    private var drawerRoot: FrameLayout? = null
    private var drawerPanel: LinearLayout? = null
    private var drawerPanelLp: FrameLayout.LayoutParams? = null
    private var drawerChatTabs: LinearLayout? = null
    private var drawerMessages: LinearLayout? = null
    private var drawerCliContainer: LinearLayout? = null
    private var drawerScroll: ScrollView? = null
    private var drawerInput: EditText? = null
    private var drawerSendWrap: FrameLayout? = null
    private var drawerSendGlyph: OverlayGlyphView? = null
    private var drawerStatusLabel: TextView? = null
    private var drawerSelectedChatId: String = ""
    private var drawerContextAppLabel: String = ""
    private var drawerExpanded: Boolean = false
    private var drawerImeBottomPx: Int = 0
    private var drawerImeAnimating: Boolean = false
    private var drawerHeightAnim: ValueAnimator? = null
    private var drawerDragSpring: ValueAnimator? = null
    private var lastRenderedTabsSig: String = ""
    private var lastRenderedMessageSig: String = ""
    private var lastRenderedCliSig: String = ""
    private var lastScrolledMessageId: String = ""
    private val expandedWhisperIds = mutableSetOf<String>()

    // Voice input inside Floating Drawer
    private var voiceController: AatoVoiceController? = null
    private var voiceListening = false
    private var voicePreText = ""
    private var voiceHintRunnable: Runnable? = null

    // Surface 5: Brief completion pill
    private var toastView: LinearLayout? = null
    private var toastSpringAnim: ValueAnimator? = null
    private val hideToastRunnable = Runnable { dismissCompletionBanner(immediate = false) }

    @Volatile
    private var isActiveSession = false
    @Volatile
    private var inOwnApp: Boolean? = null
    @Volatile
    private var inProtectedApp: Boolean = false
    @Volatile
    private var onLockscreen: Boolean = false

    private var activeRunChatId: String = ""
    private var lastStatus = "Working…"
    private var lastPlanSummary = ""
    private var lastPlanCompleted = 0
    private var lastPlanTotal = 0
    private var lastStep = 0
    private var lastCliCommand = ""
    private val recentCliLines = ArrayDeque<Triple<String, String, Int>>()

    private data class OverlayPalette(
        val isDark: Boolean,
        val sheet: Int,
        val surface: Int,
        val surfaceRaised: Int,
        val pillGlass: Int,
        val codeSurface: Int,
        val ink: Int,
        val subInk: Int,
        val muted: Int,
        val primary: Int,
        val onPrimary: Int,
        val sheetRim: Int,
        val surfaceBorder: Int,
        val dockRim: Int,
        val handle: Int,
        val scrimAlpha: Int,
        val emerald: Int,
        val emeraldTint: Int,
        val emeraldStroke: Int,
        val amber: Int,
        val amberTint: Int,
        val amberStroke: Int,
        val danger: Int,
        val dangerTint: Int,
        val dangerStroke: Int,
        val orbDisc: Int,
        val orbRim: Int,
    )

    private fun resolveOverlayPalette(): OverlayPalette {
        val prefs = AatoApp.instance.prefs
        val systemDark = (service.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val isDark = when (prefs.themeMode.lowercase()) {
            "light" -> false
            "system" -> systemDark
            else -> true
        }
        val accent = AatoAccent.fromId(prefs.accentPreset)
        val p = buildAatoPalette(dark = isDark, accent = accent)
        val sheetSolid = p.sheet.toArgb()
        val sheetTranslucent = Color.argb(
            if (isDark) 246 else 250,
            Color.red(sheetSolid),
            Color.green(sheetSolid),
            Color.blue(sheetSolid),
        )
        return OverlayPalette(
            isDark = isDark,
            sheet = sheetTranslucent,
            surface = p.surface.toArgb(),
            surfaceRaised = p.surfaceRaised.toArgb(),
            pillGlass = p.pillGlass.toArgb(),
            codeSurface = p.codeSurface.toArgb(),
            ink = p.ink.toArgb(),
            subInk = p.subInk.toArgb(),
            muted = p.muted.toArgb(),
            primary = p.primary.toArgb(),
            onPrimary = p.onPrimary.toArgb(),
            sheetRim = p.sheetRim.toArgb(),
            surfaceBorder = p.surfaceBorder.toArgb(),
            dockRim = p.dockRim.toArgb(),
            handle = p.handle.toArgb(),
            scrimAlpha = if (isDark) 124 else 82,
            emerald = p.emerald.toArgb(),
            emeraldTint = p.emeraldTint.toArgb(),
            emeraldStroke = p.emeraldStroke.toArgb(),
            amber = p.amber.toArgb(),
            amberTint = p.amberTint.toArgb(),
            amberStroke = p.amberStroke.toArgb(),
            danger = p.danger.toArgb(),
            dangerTint = p.dangerTint.toArgb(),
            dangerStroke = p.dangerStroke.toArgb(),
            orbDisc = if (isDark) 0xF5111216.toInt() else 0xFAFFFFFF.toInt(),
            orbRim = if (isDark) 0x24FFFFFF else 0x1A000000,
        )
    }

    init {
        scope.launch {
            AatoApp.instance.chats.chats.collectLatest {
                if (drawerRoot != null) refreshDrawerContent()
                refreshOrbVisual()
            }
        }
        scope.launch {
            AatoApp.instance.chats.activeEntries.collectLatest {
                if (drawerRoot != null) refreshDrawerContent()
            }
        }
        scope.launch {
            AatoApp.instance.liveState.collectLatest {
                if (drawerRoot != null) refreshDrawerContent()
                refreshOrbVisual()
            }
        }
        scope.launch {
            AatoApp.instance.prefs.version.collectLatest {
                refreshOrbVisual()
            }
        }
    }

    // -------------------------------------------------------------------------
    // Public API (100% compatible with existing callers + v1.0.0 additions)
    // -------------------------------------------------------------------------

    /** Driven directly by MainActivity.onResume/onPause so overlays never cover Aato's own UI. */
    fun setInOwnApp(nowOwn: Boolean) {
        if (nowOwn) orbDismissedTemporarily = false
        if (inOwnApp == nowOwn) {
            if (!nowOwn && !isActiveSession && orbView == null && drawerRoot == null) {
                ui.post { ensureIdleOrbIfAllowed() }
            }
            return
        }
        inOwnApp = nowOwn
        Log.d("AatoOverlay", "setInOwnApp=$nowOwn")
        ui.post {
            if (nowOwn) {
                telemetryOverlay.cancelImmediate()
                detachOrb(immediate = true)
                detachDismissZone(immediate = true)
                detachDock(immediate = true)
                detachLiveVoicePill(immediate = true)
                collapseDrawer(immediate = true)
                dismissCompletionBanner(immediate = true)
                removeAskViewsImmediate()
            } else {
                if (isSuspended || onLockscreen) return@post
                if (isActiveSession) {
                    if (dockView == null) attachDock()
                    startDotPulse()
                } else {
                    restoreAskSurfaceIfPending()
                    if (liveVoiceActive) {
                        if (livePillView == null) attachLiveVoicePill()
                    } else {
                        ensureIdleOrbIfAllowed()
                    }
                }
            }
        }
    }

    /**
     * Immediately detaches and suppresses ALL `TYPE_ACCESSIBILITY_OVERLAY` windows while the
     * device is on the lockscreen / keyguard.
     */
    fun setOnLockscreen(locked: Boolean) {
        if (onLockscreen == locked) return
        onLockscreen = locked
        Log.d("AatoOverlay", "setOnLockscreen=$locked")
        ui.post {
            if (locked) {
                stopLiveVoiceModeInternal(immediate = true)
                detachAllForSuspendOnMain()
            } else {
                if (isSuspended || inOwnApp == true) return@post
                if (isActiveSession) {
                    if (dockView == null) attachDock()
                    startDotPulse()
                } else {
                    restoreAskSurfaceIfPending()
                    if (liveVoiceActive) {
                        if (livePillView == null) attachLiveVoicePill()
                    } else {
                        ensureIdleOrbIfAllowed()
                    }
                }
            }
        }
    }

    /**
     * Suppresses idle `TYPE_ACCESSIBILITY_OVERLAY` windows (floating orb, dismiss zone, completion
     * toast, drawer) while a protected banking/payment app is in the foreground so users never hit
     * `FLAG_WINDOW_IS_OBSCURED` / tapjacking blocks when opening their bank manually.
     */
    fun setInProtectedApp(protectedNow: Boolean) {
        if (inProtectedApp == protectedNow) return
        inProtectedApp = protectedNow
        Log.d("AatoOverlay", "setInProtectedApp=$protectedNow")
        ui.post {
            if (protectedNow) {
                telemetryOverlay.cancelImmediate()
                stopLiveVoiceModeInternal(immediate = true)
                if (!isActiveSession) {
                    detachOrb(immediate = true)
                    detachDismissZone(immediate = true)
                    collapseDrawer(immediate = true)
                    dismissCompletionBanner(immediate = true)
                }
            } else {
                if (!isSuspended && !onLockscreen && inOwnApp != true && !isActiveSession) {
                    ensureIdleOrbIfAllowed()
                }
            }
        }
    }

    fun isAnyOverlayAttached(): Boolean =
        orbView?.isAttachedToWindow == true ||
            dockView?.isAttachedToWindow == true ||
            livePillView?.isAttachedToWindow == true ||
            askView?.isAttachedToWindow == true ||
            askMinPill?.isAttachedToWindow == true ||
            drawerRoot?.isAttachedToWindow == true ||
            toastView?.isAttachedToWindow == true ||
            dismissZoneView?.isAttachedToWindow == true

    fun setBubblePreferenceEnabled(enabled: Boolean) {
        orbDismissedTemporarily = false
        ui.post {
            if (!enabled) {
                detachOrb(immediate = false)
                detachDismissZone(immediate = false)
                collapseDrawer(immediate = false)
            } else {
                ensureIdleOrbIfAllowed()
            }
        }
        AatoAccessibilityService.instance?.let { svc ->
            if (!svc.automationProfileActive) svc.setAutomationProfileActive(false)
        }
    }

    fun onRunStarted(chatId: String, initialStatus: String = "Working…") {
        isActiveSession = true
        orbDismissedTemporarily = false
        activeRunChatId = chatId
        lastStatus = initialStatus
        lastPlanSummary = ""
        lastPlanCompleted = 0
        lastPlanTotal = 0
        lastStep = 0
        lastCliCommand = ""
        synchronized(recentCliLines) { recentCliLines.clear() }
        ui.post {
            dismissCompletionBanner(immediate = false)
            dismissAskOverlay(immediate = false)
            detachOrb(immediate = false)
            detachDismissZone(immediate = true)
            detachLiveVoicePill(immediate = true)
            if (inOwnApp != true && !isSuspended && !onLockscreen) {
                if (dockView == null) attachDock()
                stepBadge?.text = ""
                crossfadeText(statusTitle, initialStatus)
                updateDockSub(
                    if (liveVoiceActive) liveVoicePartial.ifBlank { liveVoiceStatus } else "Tap to steer · Drag to move",
                    monospace = false,
                )
                refreshDockMicVisual()
                startDotPulse()
            }
            if (drawerRoot != null) refreshDrawerContent()
        }
    }

    fun onRunStatus(chatId: String, status: String, step: Int = 0) {
        activeRunChatId = chatId
        lastStatus = status
        lastStep = step
        ui.post {
            val primary = lastPlanSummary.ifBlank { status }
            crossfadeText(statusTitle, primary)
            stepBadge?.text = formatStepCounter()
            if (drawerRoot != null && drawerSelectedChatId == chatId) {
                updateDrawerLiveStatusStrip()
            }
        }
    }

    fun onRunPlan(chatId: String, planLabel: String, completed: Int, total: Int) {
        activeRunChatId = chatId
        lastPlanCompleted = completed
        lastPlanTotal = total
        val cleanLabel = planLabel.trim()
        lastPlanSummary = when {
            total > 0 && cleanLabel.isNotBlank() -> {
                val activeIdx = (completed + 1).coerceAtMost(total)
                "Step $activeIdx of $total · $cleanLabel"
            }
            cleanLabel.isNotBlank() -> cleanLabel
            total > 0 -> "Step ${(completed + 1).coerceAtMost(total)} of $total"
            else -> ""
        }
        ui.post {
            val primary = lastPlanSummary.ifBlank { lastStatus }
            crossfadeText(statusTitle, primary)
            stepBadge?.text = formatStepCounter()
            if (drawerRoot != null && drawerSelectedChatId == chatId) {
                updateDrawerLiveStatusStrip()
            }
        }
    }

    fun onRunCli(command: String, preview: String, exitCode: Int) {
        val compactCmd = command.replace('\n', ' ').trim()
        lastCliCommand = if (compactCmd.isNotEmpty()) "$ ${compactCmd.take(46)}" else ""
        synchronized(recentCliLines) {
            recentCliLines.addLast(Triple(command, preview, exitCode))
            while (recentCliLines.size > 16) recentCliLines.removeFirst()
        }
        ui.post {
            if (!liveVoiceActive && lastCliCommand.isNotEmpty()) {
                updateDockSub(lastCliCommand, monospace = true)
            }
            if (drawerRoot != null) refreshDrawerCliTail()
        }
    }

    fun onRunAsk(chatId: String, payload: AgentSession.AskPayload) {
        isActiveSession = false
        orbDismissedTemporarily = false
        activeAskChatId = chatId
        activeAskPayload = payload
        askMinimized = false
        ui.post {
            detachDock(immediate = false)
            dismissCompletionBanner(immediate = false)
            if (inOwnApp != true && !isSuspended && !onLockscreen) {
                detachOrb(immediate = false)
                detachDismissZone(immediate = true)
                attachAskOverlay(chatId, payload)
            }
            if (drawerRoot != null) refreshDrawerContent()
        }
    }

    fun onRunDone(chatId: String, title: String, body: String) {
        isActiveSession = false
        lastPlanSummary = ""
        lastPlanCompleted = 0
        lastPlanTotal = 0
        lastCliCommand = ""
        ui.post {
            detachDock(immediate = false)
            dismissAskOverlay(immediate = false)
            if (inOwnApp != true && !isSuspended && !onLockscreen) {
                if (liveVoiceActive) {
                    attachLiveVoicePill()
                } else {
                    ensureIdleOrbIfAllowed()
                    showCompletionBanner(chatId, title, body)
                }
            }
            if (drawerRoot != null) refreshDrawerContent()
        }
    }

    fun onRunStopped() {
        isActiveSession = false
        lastPlanSummary = ""
        lastPlanCompleted = 0
        lastPlanTotal = 0
        lastCliCommand = ""
        ui.post {
            detachDock(immediate = false)
            dismissAskOverlay(immediate = false)
            if (inOwnApp != true && !isSuspended && !onLockscreen) {
                if (liveVoiceActive) attachLiveVoicePill() else ensureIdleOrbIfAllowed()
            }
            if (drawerRoot != null) refreshDrawerContent()
        }
    }

    fun showTapFeedback(x: Float, y: Float, longPress: Boolean = false) {
        if (inOwnApp == true || isSuspended || onLockscreen) return
        telemetryOverlay.showTap(x, y, longPress)
    }

    fun showSwipeFeedback(x1: Float, y1: Float, x2: Float, y2: Float) {
        if (inOwnApp == true || isSuspended || onLockscreen) return
        telemetryOverlay.showSwipe(x1, y1, x2, y2)
    }

    @JvmOverloads
    fun dismissAskOverlay(immediate: Boolean = false) {
        activeAskChatId = null
        activeAskPayload = null
        askMinimized = false
        runOnMain {
            detachAskViews(immediate = immediate)
            if (!isSuspended && inOwnApp != true && !isActiveSession && drawerRoot == null) {
                ensureIdleOrbIfAllowed()
            } else {
                refreshOrbVisual()
            }
        }
    }

    /**
     * Synchronously detaches ALL overlay windows (including telemetry) via an atomic suspend depth
     * counter so `snap`, `screenshot`, `tap`, and `swipe` are 100% unobscured.
     */
    fun <T> withOverlaySuspended(settleMs: Long = 40L, block: () -> T): T {
        suspendDepth.incrementAndGet()
        telemetryOverlay.cancelImmediate()

        val hadAny = dockView != null ||
            livePillView != null ||
            orbView != null ||
            askView != null ||
            askMinPill != null ||
            drawerRoot != null ||
            toastView != null ||
            dismissZoneView != null

        if (hadAny) {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                detachAllForSuspendOnMain()
            } else {
                val latch = CountDownLatch(1)
                ui.postAtFrontOfQueue {
                    detachAllForSuspendOnMain()
                    latch.countDown()
                }
                latch.await(400, TimeUnit.MILLISECONDS)
                if (settleMs > 0L) runCatching { Thread.sleep(settleMs) }
            }
        }

        return try {
            block()
        } finally {
            if (suspendDepth.decrementAndGet() == 0) {
                ui.post {
                    if (isSuspended || inOwnApp == true || onLockscreen) return@post
                    if (isActiveSession) {
                        val v = dockView
                        val lp = dockLp
                        if (v != null && lp != null && !v.isAttachedToWindow) {
                            runCatching { wm.addView(v, lp) }
                            refreshDockMicVisual()
                            startDotPulse()
                        } else if (v == null) {
                            attachDock()
                            startDotPulse()
                        }
                    } else {
                        restoreAskSurfaceIfPending()
                        if (liveVoiceActive) {
                            val lv = livePillView
                            val llp = livePillLp
                            if (lv != null && llp != null && !lv.isAttachedToWindow) {
                                runCatching { wm.addView(lv, llp) }
                                startLivePillDotPulse()
                            } else if (lv == null) {
                                attachLiveVoicePill()
                            }
                        } else {
                            ensureIdleOrbIfAllowed()
                        }
                    }
                }
            }
        }
    }

    private fun detachAllForSuspendOnMain() {
        telemetryOverlay.cancelImmediate()
        snapAnim?.cancel()
        orbSnapAnim?.cancel()
        askSnapAnim?.cancel()
        dismissCompletionBanner(immediate = true)
        detachDismissZone(immediate = true)
        dockView?.let { if (it.isAttachedToWindow) runCatching { wm.removeViewImmediate(it) } }
        livePillView?.let { if (it.isAttachedToWindow) runCatching { wm.removeViewImmediate(it) } }
        orbView?.let { if (it.isAttachedToWindow) runCatching { wm.removeViewImmediate(it) } }
        removeAskViewsImmediate()
        if (drawerRoot != null) collapseDrawer(immediate = true)
    }

    fun hideAll() {
        isActiveSession = false
        activeAskChatId = null
        activeAskPayload = null
        askMinimized = false
        telemetryOverlay.cancelImmediate()
        runOnMain {
            stopLiveVoiceModeInternal(immediate = true)
            detachDock(immediate = true)
            detachLiveVoicePill(immediate = true)
            detachOrb(immediate = true)
            detachDismissZone(immediate = true)
            collapseDrawer(immediate = true)
            dismissCompletionBanner(immediate = true)
            removeAskViewsImmediate()
        }
    }

    fun destroy() {
        hideAll()
        destroyVoiceController()
        destroyLiveVoiceController()
        scope.cancel()
    }

    /** Gently lifts the Floating Orb above the keyboard when typing in another app, then glides back down. */
    fun onExternalImeChanged(imeOpen: Boolean) {
        if (externalImeVisible == imeOpen) return
        externalImeVisible = imeOpen
        ui.post {
            val v = orbView ?: return@post
            val lp = orbLp ?: return@post
            if (!v.isAttachedToWindow) return@post
            val sh = screenHeightPx()
            val size = lp.width.takeIf { it > 0 } ?: px(52)
            val maxY = (sh - bottomRestOffsetPx() - size).coerceAtLeast(topRestOffsetPx())
            val restY = (sh * orbYFraction).toInt().coerceIn(topRestOffsetPx(), maxY)
            val targetY = if (imeOpen && restY > (sh * 0.42f).toInt()) {
                (sh * 0.28f).toInt().coerceAtLeast(topRestOffsetPx())
            } else {
                restY
            }
            if (targetY == lp.y) return@post
            orbSnapAnim?.cancel()
            orbSnapAnim = animateSpring(
                from = lp.y.toFloat(),
                to = targetY.toFloat(),
                onUpdate = { y ->
                    lp.y = y.toInt()
                    if (v.isAttachedToWindow) runCatching { wm.updateViewLayout(v, lp) }
                },
            )
        }
    }

    /** Re-clamps Floating Orb, Live Run Pill, and Drawer cleanly when display metrics change. */
    fun onScreenMetricsChanged() {
        ui.post {
            val sw = screenWidthPx()
            val sh = screenHeightPx()
            orbView?.let { v ->
                val lp = orbLp ?: return@let
                val size = lp.width.takeIf { it > 0 } ?: px(52)
                lp.x = orbRestX(sw, size, tucked = orbTucked)
                val maxY = (sh - bottomRestOffsetPx() - size).coerceAtLeast(topRestOffsetPx())
                lp.y = (sh * orbYFraction).toInt().coerceIn(topRestOffsetPx(), maxY)
                if (v.isAttachedToWindow) runCatching { wm.updateViewLayout(v, lp) }
            }
            dockView?.let { v ->
                val lp = dockLp ?: return@let
                val h = v.height.takeIf { it > 0 } ?: px(58)
                lp.width = computeDockCapsuleWidth(sw) + px(16)
                lp.y = if (dockedAtTop) topRestOffsetPx() else (sh - bottomRestOffsetPx() - h).coerceAtLeast(topRestOffsetPx())
                if (v.isAttachedToWindow) runCatching { wm.updateViewLayout(v, lp) }
            }
            if (drawerRoot != null) {
                applyDrawerLayoutForState(animate = false)
            }
            refreshOrbVisual()
        }
    }

    // -------------------------------------------------------------------------
    // Shared Native Craft Primitives (Bone Motion & Tactile Feedback)
    // -------------------------------------------------------------------------

    private fun isAnimationsEnabled(): Boolean {
        val scale = runCatching {
            Settings.Global.getFloat(service.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        }.getOrDefault(1f)
        return scale > 0f
    }

    /**
     * Bone's canonical analytical damped harmonic spring (`K = 230, Z = 0.9`).
     * Zero external dependencies, frame-rate independent, respects `ANIMATOR_DURATION_SCALE`.
     */
    private fun animateSpring(
        from: Float,
        to: Float,
        initialVelPxPerSec: Float = 0f,
        stiffness: Float = 230f,
        dampingRatio: Float = 0.9f,
        onUpdate: (Float) -> Unit,
        onEnd: (() -> Unit)? = null,
    ): ValueAnimator? {
        if (!isAnimationsEnabled() || (abs(from - to) < 0.5f && abs(initialVelPxPerSec) < 12f)) {
            onUpdate(to)
            onEnd?.invoke()
            return null
        }
        val omega = sqrt(stiffness.toDouble())
        val zeta = dampingRatio.toDouble().coerceIn(0.05, 0.999)
        val omegaD = omega * sqrt(1.0 - zeta * zeta)
        val x0 = (from - to).toDouble()
        val v0 = initialVelPxPerSec.toDouble()
        val a = x0
        val b = (v0 + zeta * omega * x0) / omegaD
        val startMs = SystemClock.uptimeMillis()
        var settled = false

        val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1200L
            addUpdateListener { va ->
                if (settled) return@addUpdateListener
                val t = ((SystemClock.uptimeMillis() - startMs) / 1000.0).coerceAtLeast(0.0)
                val decay = exp(-zeta * omega * t)
                val cosVal = cos(omegaD * t)
                val sinVal = sin(omegaD * t)
                val disp = decay * (a * cosVal + b * sinVal)
                val vel = decay * ((b * omegaD - a * zeta * omega) * cosVal - (a * omegaD + b * zeta * omega) * sinVal)
                if ((abs(disp) < 0.45 && abs(vel) < 10.0) || t >= 1.15) {
                    settled = true
                    onUpdate(to)
                    va.cancel()
                    onEnd?.invoke()
                } else {
                    onUpdate((to + disp).toFloat())
                }
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (!settled) {
                        settled = true
                        onUpdate(to)
                        onEnd?.invoke()
                    }
                }
            })
        }
        anim.start()
        return anim
    }

    /**
     * Silky 90ms press compression + Bone spring release for every interactive overlay view,
     * returning `false` so existing `OnClickListener`s fire untouched.
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun View.attachPressSpring(pressedScale: Float = 0.94f) {
        var releaseAnim: ValueAnimator? = null
        setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    releaseAnim?.cancel()
                    v.animate().cancel()
                    if (isAnimationsEnabled()) {
                        v.animate()
                            .scaleX(pressedScale)
                            .scaleY(pressedScale)
                            .setDuration(90L)
                            .setInterpolator(expoOut)
                            .start()
                    } else {
                        v.scaleX = pressedScale
                        v.scaleY = pressedScale
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate().cancel()
                    releaseAnim?.cancel()
                    val current = v.scaleX
                    releaseAnim = animateSpring(
                        from = current * 100f,
                        to = 100f,
                        stiffness = 280f,
                        dampingRatio = 0.85f,
                        onUpdate = { scaled ->
                            val s = scaled / 100f
                            v.scaleX = s
                            v.scaleY = s
                        },
                    )
                }
            }
            false
        }
    }

    private fun addRawMovement(vt: VelocityTracker?, ev: MotionEvent) {
        vt ?: return
        val copy = MotionEvent.obtain(ev)
        copy.setLocation(ev.rawX, ev.rawY)
        vt.addMovement(copy)
        copy.recycle()
    }

    private fun crossfadeText(tv: TextView?, next: String) {
        val view = tv ?: return
        if (view.text?.toString() == next) return
        if (!view.isAttachedToWindow || !isAnimationsEnabled()) {
            view.text = next
            return
        }
        view.animate().cancel()
        view.animate()
            .alpha(0.22f)
            .setDuration(65L)
            .setInterpolator(expoOut)
            .withEndAction {
                view.text = next
                view.animate()
                    .alpha(1f)
                    .setDuration(110L)
                    .setInterpolator(expoOut)
                    .start()
            }
            .start()
    }

    private fun screenWidthPx(): Int = wm.maximumWindowMetrics.bounds.width().coerceAtLeast(1)
    private fun screenHeightPx(): Int = wm.maximumWindowMetrics.bounds.height().coerceAtLeast(1)

    private fun bottomRestOffsetPx(): Int {
        val insets = wm.currentWindowMetrics.windowInsets
        val sys = insets.getInsetsIgnoringVisibility(WindowInsets.Type.systemGestures())
        val mand = insets.getInsetsIgnoringVisibility(WindowInsets.Type.mandatorySystemGestures())
        val nav = insets.getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars())
        val isGestureNav = mand.bottom > nav.bottom || sys.left > 0 || sys.right > 0
        val base = maxOf(mand.bottom, nav.bottom)
        return base + if (isGestureNav) px(16) else px(12)
    }

    private fun topRestOffsetPx(): Int {
        val status = wm.currentWindowMetrics.windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.statusBars()).top
        return status + px(10)
    }

    private inline fun runOnMain(crossinline block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            ui.post { block() }
        }
    }

    // -------------------------------------------------------------------------
    // Surface 1: Architectural Monochrome Geometric Orb + Dismiss Zone
    // -------------------------------------------------------------------------

    private fun orbRestX(sw: Int, size: Int, tucked: Boolean): Int {
        val marginX = if (tucked) 0 else px(10)
        return if (orbOnRight) (sw - size - marginX).coerceAtLeast(0) else marginX
    }

    private fun scheduleOrbIdleTuck() {
        ui.removeCallbacks(orbIdleTuckRunnable)
        val orb = orbView ?: return
        if (orb.needsYou || orbDragging) return
        ui.postDelayed(orbIdleTuckRunnable, 4_000L)
    }

    private fun tuckOrbIfIdle() {
        val orb = orbView ?: return
        val lp = orbLp ?: return
        if (!orb.isAttachedToWindow || orb.needsYou || orbDragging || orbTucked) return
        orbTucked = true
        val sw = screenWidthPx()
        val size = lp.width.takeIf { it > 0 } ?: px(52)
        val targetX = orbRestX(sw, size, tucked = true)
        orb.animate().alpha(0.74f).setDuration(260L).setInterpolator(expoOut).start()
        orbSnapAnim?.cancel()
        orbSnapAnim = animateSpring(
            from = lp.x.toFloat(),
            to = targetX.toFloat(),
            stiffness = 180f,
            dampingRatio = 0.92f,
            onUpdate = { x ->
                lp.x = x.toInt()
                if (orb.isAttachedToWindow) runCatching { wm.updateViewLayout(orb, lp) }
            },
        )
    }

    private fun untuckOrb() {
        ui.removeCallbacks(orbIdleTuckRunnable)
        val orb = orbView ?: return
        val lp = orbLp ?: return
        if (!orbTucked) return
        orbTucked = false
        orb.animate().alpha(if (orb.needsYou) 1.0f else 0.94f).setDuration(140L).setInterpolator(expoOut).start()
        if (!orbDragging && orb.isAttachedToWindow) {
            val sw = screenWidthPx()
            val size = lp.width.takeIf { it > 0 } ?: px(52)
            val targetX = orbRestX(sw, size, tucked = false)
            orbSnapAnim?.cancel()
            orbSnapAnim = animateSpring(
                from = lp.x.toFloat(),
                to = targetX.toFloat(),
                onUpdate = { x ->
                    lp.x = x.toInt()
                    if (orb.isAttachedToWindow) runCatching { wm.updateViewLayout(orb, lp) }
                },
            )
        }
    }

    private fun ensureIdleOrbIfAllowed() {
        if (isSuspended || onLockscreen || inOwnApp == true || inProtectedApp || isActiveSession || liveVoiceActive || drawerRoot != null || askView != null || askMinPill != null || orbDismissedTemporarily) return
        if (!AatoApp.instance.prefs.floatingBubbleEnabled) return
        if (orbView == null) attachOrb() else refreshOrbVisual()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachOrb() {
        if (orbView != null || isSuspended || onLockscreen || inOwnApp == true || inProtectedApp || isActiveSession || liveVoiceActive || drawerRoot != null || askView != null || askMinPill != null || orbDismissedTemporarily) return
        val size = px(52)
        val hasPendingAsk = activeAskPayload != null || AatoApp.instance.chats.chats.value.any { it.pendingAsk }
        orbTucked = false
        orbDragging = false

        val t = resolveOverlayPalette()
        val orb = ObsidianOrbView(service, dp, hairlinePx).apply {
            applyTheme(discColor = t.orbDisc, rimColor = t.orbRim)
            needsYou = hasPendingAsk
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setOval(0, 0, view.width, view.height)
                }
            }
            elevation = 10f * dp
            contentDescription = "Open Aato floating chat"
            alpha = if (hasPendingAsk) 1.0f else 0.94f
        }

        val sw = screenWidthPx()
        val sh = screenHeightPx()
        val initX = orbRestX(sw, size, tucked = false)
        val maxY = (sh - bottomRestOffsetPx() - size).coerceAtLeast(topRestOffsetPx())
        val initY = (sh * orbYFraction).toInt().coerceIn(topRestOffsetPx(), maxY)

        val lp = WindowManager.LayoutParams(
            size,
            size,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = initX
            y = initY
        }

        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var dragged = false
        var longPressed = false
        var overDismiss = false
        var vt: VelocityTracker? = null
        val longPressRunnable = Runnable {
            if (!dragged && orbDragging) {
                longPressed = true
                orbDragging = false
                AatoHaptics.confirm(orb)
                toggleLiveVoiceMode(orb)
            }
        }

        orb.setOnTouchListener { v, ev ->
            val curSw = screenWidthPx()
            val curSh = screenHeightPx()
            val dismissCenterX = curSw / 2f
            val dismissCenterY = (curSh - bottomRestOffsetPx() - px(38)).toFloat()
            val dismissRadius = px(78).toFloat()

            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    ui.removeCallbacks(orbIdleTuckRunnable)
                    ui.removeCallbacks(longPressRunnable)
                    orbSnapAnim?.cancel()
                    orbTucked = false
                    orbDragging = true
                    downX = ev.rawX
                    downY = ev.rawY
                    startX = lp.x
                    startY = lp.y
                    dragged = false
                    longPressed = false
                    overDismiss = false
                    vt?.recycle()
                    vt = VelocityTracker.obtain()
                    addRawMovement(vt, ev)
                    ui.postDelayed(longPressRunnable, 460L)
                    v.animate().scaleX(0.90f).scaleY(0.90f).alpha(1f).setDuration(90L).setInterpolator(expoOut).start()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (longPressed) return@setOnTouchListener true
                    addRawMovement(vt, ev)
                    val dx = ev.rawX - downX
                    val dy = ev.rawY - downY
                    if (!dragged && (abs(dx) > px(8) || abs(dy) > px(8))) {
                        dragged = true
                        ui.removeCallbacks(longPressRunnable)
                        showDismissZone()
                    }
                    if (dragged) {
                        val rawX = (startX + dx).coerceIn(0f, (curSw - size).toFloat())
                        val rawY = (startY + dy).coerceIn(topRestOffsetPx().toFloat(), (curSh - bottomRestOffsetPx() - size).toFloat())
                        val orbCx = rawX + size / 2f
                        val orbCy = rawY + size / 2f
                        val dist = hypot((orbCx - dismissCenterX).toDouble(), (orbCy - dismissCenterY).toDouble())
                        val nowOver = dist < dismissRadius

                        // Magnetic 35% pull toward dismiss circle center when armed
                        if (nowOver) {
                            val targetMagX = dismissCenterX - size / 2f
                            val targetMagY = dismissCenterY - size / 2f
                            lp.x = (rawX + (targetMagX - rawX) * 0.35f).toInt()
                            lp.y = (rawY + (targetMagY - rawY) * 0.35f).toInt()
                        } else {
                            lp.x = rawX.toInt()
                            lp.y = rawY.toInt()
                        }
                        if (v.isAttachedToWindow) runCatching { wm.updateViewLayout(v, lp) }

                        if (nowOver != overDismiss) {
                            overDismiss = nowOver
                            if (overDismiss) AatoHaptics.thresholdActivate(v) else AatoHaptics.thresholdDeactivate(v)
                            updateDismissZoneVisual(overDismiss)
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    ui.removeCallbacks(longPressRunnable)
                    orbDragging = false
                    addRawMovement(vt, ev)
                    vt?.computeCurrentVelocity(1000)
                    val vx = vt?.xVelocity ?: 0f
                    vt?.recycle()
                    vt = null
                    if (longPressed) {
                        v.animate().scaleX(1f).scaleY(1f).setDuration(120L).setInterpolator(expoOut).start()
                        return@setOnTouchListener true
                    }

                    if (dragged && overDismiss) {
                        AatoHaptics.confirm(v)
                        orbDismissedTemporarily = true
                        detachDismissZone(immediate = false)
                        val dyingOrb = orbView
                        val dyingLp = orbLp
                        orbView = null
                        orbLp = null
                        orbPulseAnim?.cancel()
                        orbPulseAnim = null
                        if (dyingOrb != null && dyingLp != null && dyingOrb.isAttachedToWindow && isAnimationsEnabled()) {
                            val startDx = dyingLp.x.toFloat()
                            val startDy = dyingLp.y.toFloat()
                            val endDx = dismissCenterX - size / 2f
                            val endDy = dismissCenterY - size / 2f
                            ValueAnimator.ofFloat(0f, 1f).apply {
                                duration = 160L
                                interpolator = expoOut
                                addUpdateListener { a ->
                                    val f = a.animatedValue as Float
                                    dyingLp.x = (startDx + (endDx - startDx) * f).toInt()
                                    dyingLp.y = (startDy + (endDy - startDy) * f).toInt()
                                    dyingOrb.scaleX = 1f - 0.55f * f
                                    dyingOrb.scaleY = 1f - 0.55f * f
                                    dyingOrb.alpha = 1f - f
                                    if (dyingOrb.isAttachedToWindow) runCatching { wm.updateViewLayout(dyingOrb, dyingLp) }
                                }
                                addListener(object : AnimatorListenerAdapter() {
                                    override fun onAnimationEnd(animation: Animator) {
                                        if (dyingOrb.isAttachedToWindow) runCatching { wm.removeViewImmediate(dyingOrb) }
                                    }
                                })
                                start()
                            }
                        } else if (dyingOrb != null && dyingOrb.isAttachedToWindow) {
                            runCatching { wm.removeViewImmediate(dyingOrb) }
                        }
                    } else {
                        v.animate().scaleX(1f).scaleY(1f).setDuration(140L).setInterpolator(expoOut).start()
                        detachDismissZone(immediate = false)
                        if (dragged) {
                            val flickThreshold = 650f * dp
                            orbOnRight = when {
                                vx > flickThreshold -> true
                                vx < -flickThreshold -> false
                                else -> (lp.x + size / 2) >= curSw / 2
                            }
                            orbYFraction = lp.y.toFloat() / curSh.toFloat()
                            AatoApp.instance.prefs.orbOnRight = orbOnRight
                            AatoApp.instance.prefs.orbYFraction = orbYFraction
                            val targetX = orbRestX(curSw, size, tucked = false)
                            AatoHaptics.tick(v)
                            orbSnapAnim?.cancel()
                            orbSnapAnim = animateSpring(
                                from = lp.x.toFloat(),
                                to = targetX.toFloat(),
                                initialVelPxPerSec = vx,
                                onUpdate = { x ->
                                    lp.x = x.toInt()
                                    if (v.isAttachedToWindow) runCatching { wm.updateViewLayout(v, lp) }
                                },
                                onEnd = { scheduleOrbIdleTuck() },
                            )
                            refreshOrbVisual()
                        } else {
                            AatoHaptics.tick(v)
                            openFloatingChatDrawer(activeAskChatId ?: AatoApp.instance.chats.activeChatId.value)
                        }
                    }
                    true
                }
                else -> false
            }
        }

        runCatching {
            wm.addView(orb, lp)
            orbView = orb
            orbLp = lp
            refreshOrbVisual()
            if (isAnimationsEnabled()) {
                orb.scaleX = 0.72f
                orb.scaleY = 0.72f
                orb.animate().scaleX(1f).scaleY(1f).setDuration(180L).setInterpolator(expoOut).start()
            }
            scheduleOrbIdleTuck()
            Log.d("AatoOverlay", "Orb attached at (${lp.x}, ${lp.y})")
        }.onFailure {
            Log.e("AatoOverlay", "attachOrb failed", it)
        }
    }

    private fun showDismissZone() {
        if (dismissZoneView != null) return
        val t = resolveOverlayPalette()
        val circleSize = px(56)
        val circle = FrameLayout(service).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(t.pillGlass)
                setStroke(hairlinePx, t.dockRim)
            }
            addView(
                OverlayGlyphView(service, OverlayGlyphView.Glyph.CLOSE, t.ink),
                FrameLayout.LayoutParams(px(18), px(18), Gravity.CENTER),
            )
        }
        val wrap = FrameLayout(service).apply {
            alpha = 0f
            translationY = px(22).toFloat()
            scaleX = 0.84f
            scaleY = 0.84f
            addView(circle, FrameLayout.LayoutParams(circleSize, circleSize, Gravity.CENTER))
        }
        val lp = WindowManager.LayoutParams(
            px(76),
            px(76),
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = bottomRestOffsetPx() + px(4)
        }
        runCatching {
            wm.addView(wrap, lp)
            dismissZoneView = wrap
            dismissZoneCircle = circle
            if (isAnimationsEnabled()) {
                wrap.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(160L)
                    .setInterpolator(expoOut)
                    .start()
            } else {
                wrap.alpha = 1f
                wrap.translationY = 0f
                wrap.scaleX = 1f
                wrap.scaleY = 1f
            }
        }
    }

    private fun updateDismissZoneVisual(armed: Boolean) {
        val c = dismissZoneCircle ?: return
        val t = resolveOverlayPalette()
        (c.background as? GradientDrawable)?.apply {
            setColor(if (armed) t.dangerTint else t.pillGlass)
            setStroke(hairlinePx, if (armed) t.dangerStroke else t.dockRim)
        }
        (c.getChildAt(0) as? OverlayGlyphView)?.setGlyph(
            OverlayGlyphView.Glyph.CLOSE,
            if (armed) t.danger else t.ink,
        )
        c.animate()
            .scaleX(if (armed) 1.18f else 1f)
            .scaleY(if (armed) 1.18f else 1f)
            .setDuration(120L)
            .setInterpolator(expoOut)
            .start()
    }

    private fun detachDismissZone(immediate: Boolean = false) {
        val zone = dismissZoneView ?: return
        dismissZoneView = null
        dismissZoneCircle = null
        if (immediate || !isAnimationsEnabled() || !zone.isAttachedToWindow) {
            if (zone.isAttachedToWindow) runCatching { wm.removeViewImmediate(zone) }
            return
        }
        zone.animate().cancel()
        zone.animate()
            .alpha(0f)
            .translationY(px(18).toFloat())
            .scaleX(0.84f)
            .scaleY(0.84f)
            .setDuration(130L)
            .setInterpolator(expoOut)
            .withEndAction {
                if (zone.isAttachedToWindow) runCatching { wm.removeViewImmediate(zone) }
            }
            .start()
    }

    private fun refreshOrbVisual() {
        val orb = orbView ?: return
        val t = resolveOverlayPalette()
        orb.applyTheme(discColor = t.orbDisc, rimColor = t.orbRim)
        val hasPendingAsk = activeAskPayload != null || AatoApp.instance.chats.chats.value.any { it.pendingAsk }
        orb.needsYou = hasPendingAsk
        if (hasPendingAsk) {
            untuckOrb()
            orb.alpha = 1.0f
            if (orbPulseAnim == null) {
                orbPulseAnim = ValueAnimator.ofFloat(0.58f, 1.0f).apply {
                    duration = 1150L
                    repeatCount = ValueAnimator.INFINITE
                    repeatMode = ValueAnimator.REVERSE
                    addUpdateListener {
                        orb.pulse = it.animatedValue as Float
                        orb.invalidate()
                    }
                    start()
                }
            }
        } else {
            orbPulseAnim?.cancel()
            orbPulseAnim = null
            orb.pulse = 1f
            if (!orbTucked) orb.alpha = 0.94f
            orb.invalidate()
            if (!orbDragging && !orbTucked) scheduleOrbIdleTuck()
        }
    }

    private fun detachOrb(immediate: Boolean = false) {
        ui.removeCallbacks(orbIdleTuckRunnable)
        orbSnapAnim?.cancel()
        orbSnapAnim = null
        orbPulseAnim?.cancel()
        orbPulseAnim = null
        orbTucked = false
        orbDragging = false
        val orb = orbView ?: return
        orbView = null
        orbLp = null
        if (immediate || !isAnimationsEnabled() || !orb.isAttachedToWindow) {
            if (orb.isAttachedToWindow) runCatching { wm.removeViewImmediate(orb) }
            return
        }
        orb.animate().cancel()
        orb.animate()
            .scaleX(0.72f)
            .scaleY(0.72f)
            .alpha(0f)
            .setDuration(140L)
            .setInterpolator(expoOut)
            .withEndAction {
                if (orb.isAttachedToWindow) runCatching { wm.removeViewImmediate(orb) }
            }
            .start()
    }

    // -------------------------------------------------------------------------
    // Surface 2: Live Run Dynamic Pill (Compact Centered Capsule + Stop Circle)
    // -------------------------------------------------------------------------

    private fun computeDockCapsuleWidth(sw: Int): Int = minOf(sw - px(28), px(360))

    private fun formatStepCounter(): String = when {
        lastPlanTotal > 0 -> "${lastPlanCompleted.coerceAtMost(lastPlanTotal)}/$lastPlanTotal"
        lastStep > 0 -> "#$lastStep"
        else -> ""
    }

    private fun updateDockSub(text: String, monospace: Boolean = false) {
        val sub = statusSub ?: return
        if (text.isBlank()) {
            sub.visibility = View.GONE
        } else {
            sub.visibility = View.VISIBLE
            sub.typeface = if (monospace) Typeface.MONOSPACE else Typeface.DEFAULT
            crossfadeText(sub, text)
        }
    }

    private fun startDotPulse() {
        dotAnim?.cancel()
        val dot = liveDot ?: return
        if (!isAnimationsEnabled()) {
            dot.alpha = 1f
            return
        }
        dotAnim = ValueAnimator.ofFloat(0.32f, 1.0f).apply {
            duration = 850L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            addUpdateListener { dot.alpha = it.animatedValue as Float }
            start()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachDock() {
        if (dockView != null) {
            if (dockView?.isAttachedToWindow == true) return
            dockView = null
        }
        if (inOwnApp == true || !isActiveSession || isSuspended || onLockscreen) return

        val t = resolveOverlayPalette()
        val sw = screenWidthPx()
        val capsuleW = computeDockCapsuleWidth(sw)
        val capsuleH = px(52)

        val host = FrameLayout(service).apply {
            clipChildren = false
            clipToPadding = false
            setPadding(px(8), px(4), px(8), px(8))
        }

        val capsule = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            elevation = 12f * dp
            setPadding(px(16), 0, px(7), 0)
            background = GradientDrawable().apply {
                setColor(t.pillGlass)
                cornerRadius = 26f * dp
                setStroke(hairlinePx, t.dockRim)
            }
        }

        val dot = View(service).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(t.emerald)
            }
        }
        capsule.addView(dot, LinearLayout.LayoutParams(px(8), px(8)).apply { marginEnd = px(10) })

        val textCol = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(service).apply {
            text = lastPlanSummary.ifBlank { lastStatus }
            setTextColor(t.ink)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val sub = TextView(service).apply {
            val initSub = when {
                liveVoiceActive -> liveVoicePartial.ifBlank { liveVoiceStatus }
                lastCliCommand.isNotBlank() -> lastCliCommand
                else -> "Tap to steer · Mic for live voice"
            }
            text = initSub
            setTextColor(if (liveVoiceActive) t.emerald else t.subInk)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = if (!liveVoiceActive && lastCliCommand.isNotBlank()) Typeface.MONOSPACE else Typeface.DEFAULT
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        textCol.addView(title)
        textCol.addView(sub)
        capsule.addView(textCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val badge = TextView(service).apply {
            text = formatStepCounter()
            setTextColor(t.subInk)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setPadding(px(6), 0, px(6), 0)
        }
        capsule.addView(badge)

        val micGlyph = OverlayGlyphView(
            service,
            OverlayGlyphView.Glyph.MIC,
            if (liveVoiceActive) t.emerald else t.ink,
        )
        val micBtn = FrameLayout(service).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (liveVoiceActive) t.emeraldTint else t.surfaceRaised)
                if (liveVoiceActive) setStroke(maxOf(1, (1.1f * dp).toInt()), t.emerald)
            }
            contentDescription = if (liveVoiceActive) "Stop live voice" else "Start live voice steering"
            attachPressSpring(0.88f)
            setOnClickListener { v ->
                toggleLiveVoiceMode(v)
            }
        }
        micBtn.addView(micGlyph, FrameLayout.LayoutParams(px(15), px(15), Gravity.CENTER))
        capsule.addView(micBtn, LinearLayout.LayoutParams(px(36), px(36)).apply { marginEnd = px(6) })

        val stopBtn = FrameLayout(service).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(t.dangerTint)
            }
            contentDescription = "Stop Aato"
            attachPressSpring(0.88f)
            setOnClickListener { v ->
                AatoHaptics.reject(v)
                onStopRequested()
            }
        }
        stopBtn.addView(
            OverlayGlyphView(service, OverlayGlyphView.Glyph.STOP, t.danger),
            FrameLayout.LayoutParams(px(14), px(14), Gravity.CENTER),
        )
        capsule.addView(stopBtn, LinearLayout.LayoutParams(px(36), px(36)))

        host.addView(capsule, FrameLayout.LayoutParams(capsuleW, capsuleH, Gravity.CENTER))

        val sh = screenHeightPx()
        val hostEstH = capsuleH + px(12)
        val initialY = if (dockedAtTop) topRestOffsetPx() else (sh - bottomRestOffsetPx() - hostEstH)
        val lp = WindowManager.LayoutParams(
            capsuleW + px(16),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = initialY
        }

        var downRawY = 0f
        var startLpY = 0
        var moved = false
        var crossedMid = false
        var vt: VelocityTracker? = null

        capsule.setOnTouchListener { v, ev ->
            val curSh = screenHeightPx()
            val topRest = topRestOffsetPx()
            val dockH = host.height.takeIf { it > 0 } ?: hostEstH
            val botRest = (curSh - bottomRestOffsetPx() - dockH).coerceAtLeast(topRest)
            val midY = (topRest + botRest) / 2
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    snapAnim?.cancel()
                    downRawY = ev.rawY
                    startLpY = lp.y
                    moved = false
                    crossedMid = startLpY < midY
                    vt?.recycle()
                    vt = VelocityTracker.obtain()
                    addRawMovement(vt, ev)
                    v.animate().scaleX(0.97f).scaleY(0.97f).setDuration(90L).setInterpolator(expoOut).start()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    addRawMovement(vt, ev)
                    val dy = ev.rawY - downRawY
                    if (!moved && abs(dy) > px(10)) moved = true
                    if (moved) {
                        val nextY = (startLpY + dy.toInt()).coerceIn(topRest, botRest)
                        lp.y = nextY
                        if (host.isAttachedToWindow) runCatching { wm.updateViewLayout(host, lp) }
                        val nowTop = nextY < midY
                        if (nowTop != crossedMid) {
                            crossedMid = nowTop
                            AatoHaptics.thresholdActivate(v)
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    addRawMovement(vt, ev)
                    vt?.computeCurrentVelocity(1000)
                    val vy = vt?.yVelocity ?: 0f
                    vt?.recycle()
                    vt = null
                    v.animate().scaleX(1f).scaleY(1f).setDuration(140L).setInterpolator(expoOut).start()

                    if (moved) {
                        val flickThreshold = 520f * dp
                        dockedAtTop = when {
                            vy < -flickThreshold -> true
                            vy > flickThreshold -> false
                            else -> lp.y < midY
                        }
                        val targetY = if (dockedAtTop) topRest else botRest
                        snapAnim?.cancel()
                        snapAnim = animateSpring(
                            from = lp.y.toFloat(),
                            to = targetY.toFloat(),
                            initialVelPxPerSec = vy,
                            onUpdate = { y ->
                                lp.y = y.toInt()
                                if (host.isAttachedToWindow) runCatching { wm.updateViewLayout(host, lp) }
                            },
                        )
                    } else {
                        AatoHaptics.tick(v)
                        openFloatingChatDrawer(activeRunChatId.ifBlank { AatoApp.instance.chats.activeChatId.value })
                    }
                    true
                }
                else -> false
            }
        }

        runCatching {
            wm.addView(host, lp)
            dockView = host
            dockLp = lp
            statusTitle = title
            statusSub = sub
            stepBadge = badge
            liveDot = dot
            dockMicBtn = micBtn
            dockMicGlyph = micGlyph
            if (isAnimationsEnabled()) {
                host.alpha = 0f
                host.scaleX = 0.94f
                host.scaleY = 0.94f
                host.translationY = if (dockedAtTop) -px(20).toFloat() else px(20).toFloat()
                host.animate()
                    .alpha(1f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .translationY(0f)
                    .setDuration(200L)
                    .setInterpolator(expoOut)
                    .start()
            }
        }
    }

    private fun detachDock(immediate: Boolean = false) {
        dotAnim?.cancel()
        dotAnim = null
        snapAnim?.cancel()
        snapAnim = null
        val dock = dockView ?: return
        dockView = null
        dockLp = null
        statusTitle = null
        statusSub = null
        stepBadge = null
        liveDot = null
        dockMicBtn = null
        dockMicGlyph = null

        if (immediate || !isAnimationsEnabled() || !dock.isAttachedToWindow) {
            if (dock.isAttachedToWindow) runCatching { wm.removeViewImmediate(dock) }
            return
        }
        val slideTarget = if (dockedAtTop) -px(22).toFloat() else px(22).toFloat()
        dock.animate().cancel()
        dock.animate()
            .alpha(0f)
            .translationY(slideTarget)
            .scaleX(0.95f)
            .scaleY(0.95f)
            .setDuration(155L)
            .setInterpolator(expoOut)
            .withEndAction {
                if (dock.isAttachedToWindow) runCatching { wm.removeViewImmediate(dock) }
            }
            .start()
    }

    // -------------------------------------------------------------------------
    // Surface 3: Collapsible Takeover Island + Minimized "Continue ▸" Edge Pill
    // -------------------------------------------------------------------------

    private fun restoreAskSurfaceIfPending() {
        val askChat = activeAskChatId ?: return
        val askPay = activeAskPayload ?: return
        if (askView != null || askMinPill != null) return
        if (askMinimized && askPay.mode == AgentSession.AskMode.TAKEOVER) {
            attachMinimizedTakeoverPill(askChat)
        } else {
            attachAskOverlay(askChat, askPay)
        }
    }

    private fun removeAskViewsImmediate() {
        askDotAnim?.cancel()
        askDotAnim = null
        askSnapAnim?.cancel()
        askSnapAnim = null
        askView?.let { if (it.isAttachedToWindow) runCatching { wm.removeViewImmediate(it) } }
        askView = null
        askMinPill?.let { if (it.isAttachedToWindow) runCatching { wm.removeViewImmediate(it) } }
        askMinPill = null
    }

    private fun detachAskViews(immediate: Boolean) {
        askDotAnim?.cancel()
        askDotAnim = null
        askSnapAnim?.cancel()
        askSnapAnim = null
        val view = askView
        val wasTop = askViewIsTop
        val pill = askMinPill
        askView = null
        askViewIsTop = false
        askMinPill = null

        if (view != null) {
            if (immediate || !isAnimationsEnabled() || !view.isAttachedToWindow) {
                if (view.isAttachedToWindow) runCatching { wm.removeViewImmediate(view) }
            } else {
                val dy = if (wasTop) -px(32).toFloat() else px(32).toFloat()
                view.animate().cancel()
                view.animate()
                    .alpha(0f)
                    .translationY(dy)
                    .setDuration(155L)
                    .setInterpolator(expoOut)
                    .withEndAction {
                        if (view.isAttachedToWindow) runCatching { wm.removeViewImmediate(view) }
                    }
                    .start()
            }
        }
        if (pill != null) {
            if (immediate || !isAnimationsEnabled() || !pill.isAttachedToWindow) {
                if (pill.isAttachedToWindow) runCatching { wm.removeViewImmediate(pill) }
            } else {
                pill.animate().cancel()
                pill.animate()
                    .alpha(0f)
                    .scaleX(0.86f)
                    .scaleY(0.86f)
                    .setDuration(140L)
                    .setInterpolator(expoOut)
                    .withEndAction {
                        if (pill.isAttachedToWindow) runCatching { wm.removeViewImmediate(pill) }
                    }
                    .start()
            }
        }
    }

    private fun minimizeTakeoverToEdgePill(chatId: String) {
        if (activeAskPayload?.mode != AgentSession.AskMode.TAKEOVER) return
        askMinimized = true
        detachAskViews(immediate = false)
        attachMinimizedTakeoverPill(chatId)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachMinimizedTakeoverPill(chatId: String) {
        if (askMinPill != null || inOwnApp == true || isActiveSession || isSuspended || onLockscreen) return
        val t = resolveOverlayPalette()

        val pill = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            elevation = 12f * dp
            setPadding(px(13), px(9), px(11), px(9))
            background = GradientDrawable().apply {
                setColor(t.pillGlass)
                cornerRadius = 99f * dp
                setStroke(hairlinePx, t.amberStroke)
            }
            contentDescription = "Continue Aato"
            attachPressSpring(0.93f)
        }

        val dot = View(service).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(t.amber)
            }
        }
        pill.addView(dot, LinearLayout.LayoutParams(px(7), px(7)).apply { marginEnd = px(8) })

        pill.addView(
            TextView(service).apply {
                text = "Continue"
                setTextColor(t.ink)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = px(4)
            },
        )
        pill.addView(
            OverlayGlyphView(service, OverlayGlyphView.Glyph.CHEVRON_RIGHT, t.amber),
            LinearLayout.LayoutParams(px(13), px(13)),
        )

        pill.setOnClickListener { v ->
            AatoHaptics.confirm(v)
            dismissAskOverlay(immediate = false)
            AatoAgentService.sendPrompt(
                context = service,
                prompt = "Done — continue from the current screen.",
                chatId = chatId,
                approveNextAction = true,
                resumingFromBackground = true,
            )
        }
        pill.setOnLongClickListener { v ->
            val pay = activeAskPayload ?: return@setOnLongClickListener false
            AatoHaptics.tick(v)
            askMinimized = false
            detachAskViews(immediate = false)
            attachAskOverlay(chatId, pay)
            true
        }

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = px(12)
            y = topRestOffsetPx()
        }

        runCatching {
            wm.addView(pill, lp)
            askMinPill = pill
            startAskDotPulse(dot)
            if (isAnimationsEnabled()) {
                pill.alpha = 0f
                pill.scaleX = 0.85f
                pill.scaleY = 0.85f
                pill.animate()
                    .alpha(1f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(180L)
                    .setInterpolator(expoOut)
                    .start()
            }
        }
    }

    private fun startAskDotPulse(dot: View) {
        askDotAnim?.cancel()
        if (!isAnimationsEnabled()) {
            dot.alpha = 1f
            return
        }
        askDotAnim = ValueAnimator.ofFloat(0.38f, 1f).apply {
            duration = 900L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            addUpdateListener { dot.alpha = it.animatedValue as Float }
            start()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachAskOverlay(chatId: String, payload: AgentSession.AskPayload) {
        removeAskViewsImmediate()
        if (inOwnApp == true || isActiveSession || isSuspended || onLockscreen) return
        val t = resolveOverlayPalette()

        val isTakeover = payload.mode == AgentSession.AskMode.TAKEOVER
        val wrap = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            clipToPadding = false
            clipChildren = false
            setPadding(px(14), px(4), px(14), px(12))
        }

        val card = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            elevation = 14f * dp
            setPadding(px(18), px(15), px(16), px(15))
            background = GradientDrawable().apply {
                setColor(t.sheet)
                cornerRadius = 24f * dp
                setStroke(hairlinePx, t.amberStroke)
            }
        }

        val headRow = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val amberDot = View(service).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(t.amber)
            }
        }
        headRow.addView(amberDot, LinearLayout.LayoutParams(px(8), px(8)).apply { marginEnd = px(9) })

        val titleView = TextView(service).apply {
            text = payload.title.ifBlank { if (isTakeover) "Your turn in app" else "Needs your input" }
            setTextColor(t.ink)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            maxLines = 2
        }
        headRow.addView(titleView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        if (isTakeover) {
            val minimizeBtn = FrameLayout(service).apply {
                contentDescription = "Minimize to Continue pill"
                setPadding(px(5), px(5), px(5), px(5))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(t.surfaceRaised)
                }
                addView(
                    OverlayGlyphView(service, OverlayGlyphView.Glyph.MINIMIZE, t.subInk),
                    FrameLayout.LayoutParams(px(14), px(14), Gravity.CENTER),
                )
                attachPressSpring(0.90f)
                setOnClickListener { v ->
                    AatoHaptics.tick(v)
                    minimizeTakeoverToEdgePill(chatId)
                }
            }
            headRow.addView(minimizeBtn, LinearLayout.LayoutParams(px(30), px(30)).apply { marginEnd = px(6) })
        }

        val closeBtn = FrameLayout(service).apply {
            contentDescription = "Dismiss prompt"
            setPadding(px(5), px(5), px(5), px(5))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(t.surfaceRaised)
            }
            addView(
                OverlayGlyphView(service, OverlayGlyphView.Glyph.CLOSE, t.subInk),
                FrameLayout.LayoutParams(px(13), px(13), Gravity.CENTER),
            )
            attachPressSpring(0.90f)
            setOnClickListener { v ->
                AatoHaptics.tick(v)
                dismissAskOverlay(immediate = false)
            }
        }
        headRow.addView(closeBtn, LinearLayout.LayoutParams(px(30), px(30)))
        card.addView(headRow)

        if (payload.body.isNotBlank()) {
            val bodyView = TextView(service).apply {
                text = payload.body
                setTextColor(t.subInk)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setPadding(0, px(6), 0, px(12))
                maxLines = if (isTakeover) 2 else 4
                ellipsize = TextUtils.TruncateAt.END
            }
            card.addView(bodyView)
        } else {
            card.addView(View(service), LinearLayout.LayoutParams(1, px(10)))
        }

        val actions: List<Pair<String, Boolean>> = when (payload.mode) {
            AgentSession.AskMode.TAKEOVER -> listOf("Continue" to true, "Reply" to false)
            AgentSession.AskMode.INPUT -> listOf("Reply" to true)
            AgentSession.AskMode.CHOICE -> {
                val base = payload.choices.ifEmpty { listOf("Approve", "Cancel") }.take(3)
                base.mapIndexed { idx, c -> c to (idx == 0) } + ("Reply" to false)
            }
        }

        val rows = actions.chunked(2)
        rows.forEachIndexed { rIdx, rowItems ->
            val btnRow = LinearLayout(service).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            rowItems.forEachIndexed { idx, (label, primary) ->
                val chip = TextView(service).apply {
                    text = label
                    setTextColor(if (primary) t.onPrimary else t.ink)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                    typeface = Typeface.create("sans-serif-medium", if (primary) Typeface.BOLD else Typeface.NORMAL)
                    gravity = Gravity.CENTER
                    maxLines = 2
                    setPadding(px(14), px(10), px(14), px(10))
                    background = GradientDrawable().apply {
                        setColor(if (primary) t.primary else t.surfaceRaised)
                        cornerRadius = 99f * dp
                    }
                    attachPressSpring(0.95f)
                    setOnClickListener { v ->
                        if (label == "Reply") {
                            AatoHaptics.tick(v)
                            openFloatingChatDrawer(chatId, focusInput = true)
                        } else {
                            AatoHaptics.confirm(v)
                            dismissAskOverlay(immediate = false)
                            val msg = if (isTakeover && label == "Continue") {
                                "Done — continue from the current screen."
                            } else {
                                label
                            }
                            AatoAgentService.sendPrompt(
                                context = service,
                                prompt = msg,
                                chatId = chatId,
                                approveNextAction = primary,
                                resumingFromBackground = true,
                            )
                        }
                    }
                }
                val lpBtn = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx > 0) marginStart = px(8)
                }
                btnRow.addView(chip, lpBtn)
            }
            card.addView(
                btnRow,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    if (rIdx > 0) topMargin = px(8)
                },
            )
        }

        // 1:1 swipe gesture: Takeover swipes UP to minimize to edge pill; Choice/Input swipes DOWN to dismiss
        var downY = 0f
        var dragging = false
        var armed = false
        var vt: VelocityTracker? = null
        val thresh = px(52).toFloat()
        headRow.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    askSnapAnim?.cancel()
                    downY = ev.rawY
                    dragging = false
                    armed = false
                    vt?.recycle()
                    vt = VelocityTracker.obtain()
                    addRawMovement(vt, ev)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    addRawMovement(vt, ev)
                    val dy = ev.rawY - downY
                    val movingTowardDismiss = if (isTakeover) dy < -px(8) else dy > px(8)
                    if (!dragging && movingTowardDismiss) dragging = true
                    if (dragging) {
                        card.translationY = if (isTakeover) dy.coerceAtMost(0f) else dy.coerceAtLeast(0f)
                        val progress = (abs(card.translationY) / (thresh * 2.2f)).coerceIn(0f, 1f)
                        card.alpha = 1f - progress * 0.45f
                        val nowArmed = if (isTakeover) dy <= -thresh else dy >= thresh
                        if (nowArmed != armed) {
                            armed = nowArmed
                            if (armed) AatoHaptics.thresholdActivate(v) else AatoHaptics.thresholdDeactivate(v)
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    addRawMovement(vt, ev)
                    vt?.computeCurrentVelocity(1000)
                    val vy = vt?.yVelocity ?: 0f
                    vt?.recycle()
                    vt = null
                    if (dragging) {
                        val fastFlick = if (isTakeover) vy < -600f * dp else vy > 600f * dp
                        if (armed || fastFlick) {
                            if (isTakeover) {
                                minimizeTakeoverToEdgePill(chatId)
                            } else {
                                dismissAskOverlay(immediate = false)
                            }
                        } else {
                            card.animate().alpha(1f).setDuration(140L).start()
                            askSnapAnim?.cancel()
                            askSnapAnim = animateSpring(
                                from = card.translationY,
                                to = 0f,
                                initialVelPxPerSec = vy,
                                onUpdate = { ty -> card.translationY = ty },
                            )
                        }
                    }
                    true
                }
                else -> false
            }
        }

        wrap.addView(card)

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = (if (isTakeover) Gravity.TOP else Gravity.BOTTOM) or Gravity.CENTER_HORIZONTAL
            y = if (isTakeover) topRestOffsetPx() else bottomRestOffsetPx()
        }

        runCatching {
            wm.addView(wrap, lp)
            askView = wrap
            askViewIsTop = isTakeover
            startAskDotPulse(amberDot)
            if (isAnimationsEnabled()) {
                card.alpha = 0f
                card.translationY = if (isTakeover) -px(36).toFloat() else px(36).toFloat()
                card.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setDuration(200L)
                    .setInterpolator(expoOut)
                    .start()
            }
        }
    }

    // -------------------------------------------------------------------------
    // Surface 4: Adaptive 2-Stage Flush-Bottom Floating Drawer (IME + Voice!)
    // -------------------------------------------------------------------------

    private fun compactDrawerHeightPx(): Int = (screenHeightPx() * 0.40f).toInt().coerceAtLeast(px(300))
    private fun expandedDrawerHeightPx(): Int = (screenHeightPx() * 0.70f).toInt().coerceAtLeast(px(420))

    private fun desiredDrawerStageHeightPx(): Int {
        val base = if (drawerExpanded) expandedDrawerHeightPx() else compactDrawerHeightPx()
        val avail = (screenHeightPx() - drawerImeBottomPx - topRestOffsetPx() - px(16)).coerceAtLeast(px(220))
        return base.coerceAtMost(avail)
    }

    private fun applyDrawerLayoutForState(animate: Boolean) {
        val panel = drawerPanel ?: return
        val lp = drawerPanelLp ?: return
        val targetH = desiredDrawerStageHeightPx()
        val navPad = bottomRestOffsetPx() + px(12)
        val padBottom = if (drawerImeBottomPx > 0) {
            val frac = (drawerImeBottomPx / maxOf(1f, bottomRestOffsetPx().toFloat())).coerceIn(0f, 1f)
            (navPad * (1f - frac) + px(10) * frac).toInt()
        } else {
            navPad
        }
        panel.setPadding(px(16), px(6), px(16), padBottom)
        lp.bottomMargin = drawerImeBottomPx

        if (!animate || drawerImeAnimating || !isAnimationsEnabled() || lp.height <= 0) {
            drawerHeightAnim?.cancel()
            lp.height = targetH
            panel.layoutParams = lp
        } else if (lp.height != targetH) {
            drawerHeightAnim?.cancel()
            val startH = lp.height.toFloat()
            drawerHeightAnim = animateSpring(
                from = startH,
                to = targetH.toFloat(),
                onUpdate = { h ->
                    lp.height = h.toInt().coerceAtLeast(px(200))
                    panel.layoutParams = lp
                },
            )
        } else {
            panel.layoutParams = lp
        }
    }

    private fun buildDrawerSheetBackground(t: OverlayPalette): LayerDrawable {
        val r = 30f * dp
        val topRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
        val rim = GradientDrawable().apply {
            setColor(t.sheet)
            cornerRadii = topRadii
            setStroke(hairlinePx, t.sheetRim)
        }
        return LayerDrawable(arrayOf(rim)).apply {
            // Clip left, right, and bottom strokes cleanly so only the top Bone glass edge shows
            val inset = -(hairlinePx + px(2))
            setLayerInset(0, inset, 0, inset, inset)
        }
    }

    private fun ensureVoiceController(): AatoVoiceController {
        voiceController?.let { return it }
        val vc = AatoVoiceController(
            context = service,
            onPartial = { partial ->
                ui.post {
                    val inp = drawerInput ?: return@post
                    val combined = if (voicePreText.isBlank()) partial else "$voicePreText $partial"
                    inp.setText(combined)
                    inp.setSelection(combined.length)
                }
            },
            onFinal = { finalText ->
                ui.post {
                    val inp = drawerInput ?: return@post
                    val clean = finalText.trim()
                    if (clean.isNotEmpty()) {
                        val combined = if (voicePreText.isBlank()) clean else "$voicePreText $clean"
                        inp.setText(combined)
                        inp.setSelection(combined.length)
                        if (AatoApp.instance.prefs.asrAutoSendInComposer && voicePreText.isBlank()) {
                            voiceListening = false
                            updateDrawerSendButton()
                            val targetChat = drawerSelectedChatId.ifBlank { AatoApp.instance.chats.activeChatId.value }
                            val isRunningThis = AatoApp.instance.liveState.value.let { it.running && it.runningChatId == targetChat }
                            inp.setText("")
                            AatoAgentService.sendPrompt(
                                context = service,
                                prompt = combined,
                                chatId = targetChat,
                                resumingFromBackground = true,
                            )
                            if (!isRunningThis) collapseDrawer(immediate = false)
                            return@post
                        }
                    }
                    voiceListening = false
                    updateDrawerSendButton()
                    updateDrawerLiveStatusStrip()
                }
            },
            onRms = { rms ->
                ui.post {
                    val wrap = drawerSendWrap ?: return@post
                    if (!voiceListening) return@post
                    val norm = rms.coerceIn(0f, 1f)
                    val s = 1f + norm * 0.12f
                    wrap.scaleX = s
                    wrap.scaleY = s
                }
            },
            onStateChanged = { listening ->
                ui.post {
                    voiceListening = listening
                    if (!listening) {
                        drawerSendWrap?.let {
                            it.scaleX = 1f
                            it.scaleY = 1f
                        }
                    }
                    updateDrawerSendButton()
                    updateDrawerLiveStatusStrip()
                }
            },
            onError = { errMsg ->
                ui.post {
                    voiceListening = false
                    drawerSendWrap?.let {
                        it.scaleX = 1f
                        it.scaleY = 1f
                    }
                    updateDrawerSendButton()
                    showDrawerTransientHint(errMsg.ifBlank { "Voice unavailable" }, openAppOnTap = errMsg.contains("Settings", ignoreCase = true) || errMsg.contains("permission", ignoreCase = true))
                }
            },
            onStatus = { statusText ->
                ui.post {
                    if (voiceListening || statusText.contains("Transcribing", ignoreCase = true)) {
                        drawerStatusLabel?.apply {
                            visibility = View.VISIBLE
                            setTextColor(resolveOverlayPalette().emerald)
                            text = statusText
                        }
                    }
                }
            },
        )
        voiceController = vc
        return vc
    }

    // -------------------------------------------------------------------------
    // Hands-Free Live Voice Mode (Continuous VAD / Realtime Streaming Steering)
    // -------------------------------------------------------------------------

    fun stopLiveVoiceMode() {
        runOnMain {
            stopLiveVoiceModeInternal(immediate = false)
            if (!isSuspended && !onLockscreen && inOwnApp != true && !isActiveSession && drawerRoot == null) {
                ensureIdleOrbIfAllowed()
            }
        }
    }

    private fun stopLiveVoiceModeInternal(immediate: Boolean) {
        liveVoiceActive = false
        liveVoicePartial = ""
        liveVoiceStatus = "Live · listening"
        liveVoiceController?.stop()
        detachLiveVoicePill(immediate = immediate)
        refreshDockMicVisual()
    }

    private fun destroyLiveVoiceController() {
        liveVoiceActive = false
        liveVoiceController?.destroy()
        liveVoiceController = null
    }

    private fun ensureLiveVoiceController(): AatoVoiceController {
        liveVoiceController?.let { return it }
        val vc = AatoVoiceController(
            context = service,
            mode = AatoVoiceController.Mode.CONTINUOUS_LIVE,
            onPartial = { partial ->
                ui.post {
                    if (!liveVoiceActive) return@post
                    liveVoicePartial = partial
                    updateLiveVoiceUiTexts()
                }
            },
            onFinal = { utterance ->
                ui.post {
                    if (!liveVoiceActive) return@post
                    liveVoicePartial = ""
                    handleLiveVoiceUtterance(utterance)
                }
            },
            onRms = { rms ->
                ui.post {
                    if (!liveVoiceActive) return@post
                    val s = 1f + rms.coerceIn(0f, 1f) * 0.14f
                    dockMicBtn?.let {
                        it.scaleX = s
                        it.scaleY = s
                    }
                    livePillMicBtn?.let {
                        it.scaleX = s
                        it.scaleY = s
                    }
                }
            },
            onStateChanged = { active ->
                ui.post {
                    if (!active && liveVoiceActive) {
                        liveVoiceActive = false
                        detachLiveVoicePill(immediate = false)
                        refreshDockMicVisual()
                        if (!isActiveSession && drawerRoot == null) ensureIdleOrbIfAllowed()
                    } else {
                        refreshDockMicVisual()
                    }
                }
            },
            onError = { errMsg ->
                ui.post {
                    val clean = errMsg.ifBlank { "Voice ASR unavailable" }
                    liveVoiceActive = false
                    liveVoicePartial = ""
                    detachLiveVoicePill(immediate = false)
                    refreshDockMicVisual()
                    if (isActiveSession) {
                        updateDockSub(clean, monospace = false)
                    } else {
                        ensureIdleOrbIfAllowed()
                        showCompletionBanner(
                            AatoApp.instance.chats.activeChatId.value,
                            "Voice & ASR",
                            clean,
                        )
                    }
                }
            },
            onStatus = { status ->
                ui.post {
                    if (!liveVoiceActive) return@post
                    liveVoiceStatus = status
                    updateLiveVoiceUiTexts()
                }
            },
        )
        liveVoiceController = vc
        return vc
    }

    private fun toggleLiveVoiceMode(triggerView: View? = null) {
        if (liveVoiceActive) {
            triggerView?.let { AatoHaptics.tick(it) }
            stopLiveVoiceMode()
            return
        }
        val granted = ContextCompat.checkSelfPermission(
            service,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            triggerView?.let { AatoHaptics.reject(it) }
            if (drawerRoot != null) {
                showDrawerTransientHint("Enable mic in Aato", openAppOnTap = true)
            } else {
                showCompletionBanner(
                    AatoApp.instance.chats.activeChatId.value,
                    "Mic permission needed",
                    "Open Aato → Settings → Voice & ASR to grant microphone access.",
                )
            }
            return
        }

        // Stop single-shot drawer voice if active
        if (voiceListening) {
            voiceController?.stop()
            voiceListening = false
        }

        val started = ensureLiveVoiceController().start()
        if (!started) {
            triggerView?.let { AatoHaptics.reject(it) }
            return
        }

        triggerView?.let { AatoHaptics.confirm(it) }
        liveVoiceActive = true
        liveVoicePartial = ""
        liveVoiceStatus = "Live · ${AsrClient.engineDisplayName(AatoApp.instance.prefs.asrEngine)}"

        if (drawerRoot != null) {
            collapseDrawer(immediate = false)
        }
        detachOrb(immediate = false)
        dismissCompletionBanner(immediate = true)

        if (isActiveSession) {
            refreshDockMicVisual()
            updateLiveVoiceUiTexts()
        } else {
            attachLiveVoicePill()
        }
    }

    private fun handleLiveVoiceUtterance(rawText: String) {
        val text = UtteranceFilter.clean(rawText)
        if (text.isEmpty()) return

        if (UtteranceFilter.isQuickStopCommand(text)) {
            onStopRequested()
            liveVoiceStatus = "Stopped · still listening"
            updateLiveVoiceUiTexts()
            return
        }

        val targetChat = activeAskChatId
            ?: activeRunChatId.takeIf { it.isNotBlank() }
            ?: AatoApp.instance.chats.activeChatId.value

        if (activeAskPayload != null && activeAskChatId != null) {
            dismissAskOverlay(immediate = false)
            AatoAgentService.sendPrompt(
                context = service,
                prompt = text,
                chatId = targetChat,
                approveNextAction = true,
                resumingFromBackground = true,
            )
            liveVoiceStatus = "Replied: ${text.take(36)}"
            updateLiveVoiceUiTexts()
            return
        }

        val wasRunning = AatoApp.instance.liveState.value.let { it.running && it.runningChatId == targetChat }
        AatoAgentService.sendPrompt(
            context = service,
            prompt = text,
            chatId = targetChat,
            resumingFromBackground = true,
        )
        liveVoiceStatus = if (wasRunning) "Steered: ${text.take(36)}" else "Sent: ${text.take(36)}"
        updateLiveVoiceUiTexts()
    }

    private fun refreshDockMicVisual() {
        val btn = dockMicBtn ?: return
        val glyph = dockMicGlyph ?: return
        val t = resolveOverlayPalette()
        (btn.background as? GradientDrawable)?.apply {
            setColor(if (liveVoiceActive) t.emeraldTint else t.surfaceRaised)
            if (liveVoiceActive) {
                setStroke(maxOf(1, (1.1f * dp).toInt()), t.emerald)
            } else {
                setStroke(0, 0)
            }
        }
        glyph.setGlyph(OverlayGlyphView.Glyph.MIC, if (liveVoiceActive) t.emerald else t.ink)
        btn.contentDescription = if (liveVoiceActive) "Stop live voice" else "Start live voice steering"
        if (!liveVoiceActive) {
            btn.scaleX = 1f
            btn.scaleY = 1f
            val subText = lastCliCommand.ifBlank { "Tap to steer · Mic for live voice" }
            statusSub?.setTextColor(t.subInk)
            updateDockSub(subText, monospace = lastCliCommand.isNotBlank())
        } else {
            statusSub?.setTextColor(t.emerald)
            updateLiveVoiceUiTexts()
        }
    }

    private fun updateLiveVoiceUiTexts() {
        val t = resolveOverlayPalette()
        val display = if (liveVoicePartial.isNotBlank()) "“$liveVoicePartial”" else liveVoiceStatus
        if (isActiveSession) {
            statusSub?.setTextColor(t.emerald)
            updateDockSub(display, monospace = false)
        }
        livePillTitle?.text = if (liveVoicePartial.isNotBlank()) {
            "“$liveVoicePartial”"
        } else {
            "Live voice · speak to act"
        }
        livePillSub?.text = liveVoiceStatus
    }

    private fun startLivePillDotPulse() {
        livePillDotAnim?.cancel()
        val dot = livePillDot ?: return
        if (!isAnimationsEnabled()) {
            dot.alpha = 1f
            return
        }
        livePillDotAnim = ValueAnimator.ofFloat(0.32f, 1.0f).apply {
            duration = 820L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            addUpdateListener { dot.alpha = it.animatedValue as Float }
            start()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachLiveVoicePill() {
        if (livePillView != null) {
            if (livePillView?.isAttachedToWindow == true) {
                updateLiveVoiceUiTexts()
                return
            }
            livePillView = null
        }
        if (inOwnApp == true || isActiveSession || !liveVoiceActive || isSuspended || onLockscreen) return

        val t = resolveOverlayPalette()
        val sw = screenWidthPx()
        val capsuleW = computeDockCapsuleWidth(sw)
        val capsuleH = px(52)

        val host = FrameLayout(service).apply {
            clipChildren = false
            clipToPadding = false
            setPadding(px(8), px(4), px(8), px(8))
        }

        val capsule = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            elevation = 12f * dp
            setPadding(px(14), 0, px(7), 0)
            background = GradientDrawable().apply {
                setColor(t.pillGlass)
                cornerRadius = 26f * dp
                setStroke(maxOf(hairlinePx, (1.1f * dp).toInt()), t.emeraldStroke)
            }
        }

        val micBadge = FrameLayout(service).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(t.emeraldTint)
                setStroke(maxOf(1, (1.0f * dp).toInt()), t.emerald)
            }
            addView(
                OverlayGlyphView(service, OverlayGlyphView.Glyph.MIC, t.emerald),
                FrameLayout.LayoutParams(px(14), px(14), Gravity.CENTER),
            )
        }
        capsule.addView(micBadge, LinearLayout.LayoutParams(px(30), px(30)).apply { marginEnd = px(10) })

        val dot = View(service).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(t.emerald)
            }
        }
        capsule.addView(dot, LinearLayout.LayoutParams(px(6), px(6)).apply { marginEnd = px(8) })

        val textCol = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(service).apply {
            text = if (liveVoicePartial.isNotBlank()) "“$liveVoicePartial”" else "Live voice · speak to act"
            setTextColor(t.ink)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val sub = TextView(service).apply {
            text = liveVoiceStatus
            setTextColor(t.emerald)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        textCol.addView(title)
        textCol.addView(sub)
        capsule.addView(textCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val closeBtn = FrameLayout(service).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(t.surfaceRaised)
            }
            contentDescription = "Stop live voice"
            attachPressSpring(0.88f)
            setOnClickListener { v ->
                AatoHaptics.tick(v)
                stopLiveVoiceMode()
            }
        }
        closeBtn.addView(
            OverlayGlyphView(service, OverlayGlyphView.Glyph.CLOSE, t.ink),
            FrameLayout.LayoutParams(px(13), px(13), Gravity.CENTER),
        )
        capsule.addView(closeBtn, LinearLayout.LayoutParams(px(36), px(36)).apply { marginStart = px(6) })

        host.addView(capsule, FrameLayout.LayoutParams(capsuleW, capsuleH, Gravity.CENTER))

        val sh = screenHeightPx()
        val hostEstH = capsuleH + px(12)
        val initialY = if (dockedAtTop) topRestOffsetPx() else (sh - bottomRestOffsetPx() - hostEstH)
        val lp = WindowManager.LayoutParams(
            capsuleW + px(16),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = initialY
        }

        var downRawY = 0f
        var startLpY = 0
        var moved = false
        var vt: VelocityTracker? = null
        capsule.setOnTouchListener { v, ev ->
            val curSh = screenHeightPx()
            val topRest = topRestOffsetPx()
            val pillH = host.height.takeIf { it > 0 } ?: hostEstH
            val botRest = (curSh - bottomRestOffsetPx() - pillH).coerceAtLeast(topRest)
            val midY = (topRest + botRest) / 2
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    livePillSnapAnim?.cancel()
                    downRawY = ev.rawY
                    startLpY = lp.y
                    moved = false
                    vt?.recycle()
                    vt = VelocityTracker.obtain()
                    addRawMovement(vt, ev)
                    v.animate().scaleX(0.97f).scaleY(0.97f).setDuration(90L).setInterpolator(expoOut).start()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    addRawMovement(vt, ev)
                    val dy = ev.rawY - downRawY
                    if (!moved && abs(dy) > px(10)) moved = true
                    if (moved) {
                        lp.y = (startLpY + dy.toInt()).coerceIn(topRest, botRest)
                        if (host.isAttachedToWindow) runCatching { wm.updateViewLayout(host, lp) }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    addRawMovement(vt, ev)
                    vt?.computeCurrentVelocity(1000)
                    val vy = vt?.yVelocity ?: 0f
                    vt?.recycle()
                    vt = null
                    v.animate().scaleX(1f).scaleY(1f).setDuration(140L).setInterpolator(expoOut).start()
                    if (moved) {
                        val flickThreshold = 520f * dp
                        dockedAtTop = when {
                            vy < -flickThreshold -> true
                            vy > flickThreshold -> false
                            else -> lp.y < midY
                        }
                        val targetY = if (dockedAtTop) topRest else botRest
                        livePillSnapAnim?.cancel()
                        livePillSnapAnim = animateSpring(
                            from = lp.y.toFloat(),
                            to = targetY.toFloat(),
                            initialVelPxPerSec = vy,
                            onUpdate = { y ->
                                lp.y = y.toInt()
                                if (host.isAttachedToWindow) runCatching { wm.updateViewLayout(host, lp) }
                            },
                        )
                    } else {
                        AatoHaptics.tick(v)
                        openFloatingChatDrawer(AatoApp.instance.chats.activeChatId.value)
                    }
                    true
                }
                else -> false
            }
        }

        runCatching {
            wm.addView(host, lp)
            livePillView = host
            livePillLp = lp
            livePillTitle = title
            livePillSub = sub
            livePillDot = dot
            livePillMicBtn = micBadge
            startLivePillDotPulse()
            if (isAnimationsEnabled()) {
                host.alpha = 0f
                host.scaleX = 0.94f
                host.scaleY = 0.94f
                host.translationY = if (dockedAtTop) -px(18).toFloat() else px(18).toFloat()
                host.animate()
                    .alpha(1f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .translationY(0f)
                    .setDuration(200L)
                    .setInterpolator(expoOut)
                    .start()
            }
        }
    }

    private fun detachLiveVoicePill(immediate: Boolean = false) {
        livePillDotAnim?.cancel()
        livePillDotAnim = null
        livePillSnapAnim?.cancel()
        livePillSnapAnim = null
        val pill = livePillView ?: return
        livePillView = null
        livePillLp = null
        livePillTitle = null
        livePillSub = null
        livePillDot = null
        livePillMicBtn = null
        if (immediate || !isAnimationsEnabled() || !pill.isAttachedToWindow) {
            if (pill.isAttachedToWindow) runCatching { wm.removeViewImmediate(pill) }
            return
        }
        val slideTarget = if (dockedAtTop) -px(18).toFloat() else px(18).toFloat()
        pill.animate().cancel()
        pill.animate()
            .alpha(0f)
            .translationY(slideTarget)
            .scaleX(0.95f)
            .scaleY(0.95f)
            .setDuration(145L)
            .setInterpolator(expoOut)
            .withEndAction {
                if (pill.isAttachedToWindow) runCatching { wm.removeViewImmediate(pill) }
            }
            .start()
    }

    private fun destroyVoiceController() {
        voiceHintRunnable?.let { ui.removeCallbacks(it) }
        voiceHintRunnable = null
        voiceListening = false
        voiceController?.destroy()
        voiceController = null
    }

    private fun showDrawerTransientHint(message: String, openAppOnTap: Boolean) {
        val label = drawerStatusLabel ?: return
        val t = resolveOverlayPalette()
        voiceHintRunnable?.let { ui.removeCallbacks(it) }
        label.visibility = View.VISIBLE
        label.text = message
        label.setTextColor(t.amber)
        if (openAppOnTap) {
            label.setOnClickListener { v ->
                AatoHaptics.tick(v)
                collapseDrawer(immediate = false)
                service.startActivity(
                    Intent(service, MainActivity::class.java)
                        .putExtra(AatoAgentService.EXTRA_CHAT_ID, drawerSelectedChatId)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                )
            }
        } else {
            label.setOnClickListener(null)
        }
        val restore = Runnable {
            label.setOnClickListener(null)
            label.setTextColor(t.emerald)
            updateDrawerLiveStatusStrip()
        }
        voiceHintRunnable = restore
        ui.postDelayed(restore, 3_500L)
    }

    private fun toggleDrawerVoice(triggerView: View) {
        if (voiceListening) {
            AatoHaptics.tick(triggerView)
            voiceController?.stop()
            voiceListening = false
            updateDrawerSendButton()
            return
        }
        val granted = ContextCompat.checkSelfPermission(
            service,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            AatoHaptics.reject(triggerView)
            showDrawerTransientHint("Enable mic in Aato", openAppOnTap = true)
            return
        }
        voicePreText = drawerInput?.text?.toString()?.trim().orEmpty()
        val started = ensureVoiceController().start()
        if (started) {
            AatoHaptics.confirm(triggerView)
            voiceListening = true
            updateDrawerSendButton()
            updateDrawerLiveStatusStrip()
        } else {
            AatoHaptics.reject(triggerView)
            showDrawerTransientHint("Voice unavailable", openAppOnTap = false)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    fun openFloatingChatDrawer(chatId: String, focusInput: Boolean = false) {
        ui.post {
            if (onLockscreen || AatoControlManager.isDeviceLocked(service)) return@post
            if (drawerRoot != null) {
                drawerSelectedChatId = chatId
                refreshDrawerContent()
                if (focusInput) focusDrawerInput()
                return@post
            }
            detachOrb(immediate = false)
            detachDismissZone(immediate = true)
            dismissCompletionBanner(immediate = false)
            drawerContextAppLabel = AatoAccessibilityService.instance?.getCurrentState()?.appLabel.orEmpty()
            drawerSelectedChatId = chatId.ifBlank { AatoApp.instance.chats.activeChatId.value }
            AatoApp.instance.chats.selectChat(drawerSelectedChatId)
            AatoAgentService.cancelChatNotification(service, drawerSelectedChatId)

            val initialEntries = AatoApp.instance.chats.entriesFor(drawerSelectedChatId)
            drawerExpanded = initialEntries.isNotEmpty()
            drawerImeBottomPx = 0
            drawerImeAnimating = false
            lastRenderedTabsSig = ""
            lastRenderedMessageSig = ""
            lastRenderedCliSig = ""
            lastScrolledMessageId = ""

            val t = resolveOverlayPalette()
            val baseScrimAlpha = t.scrimAlpha
            val root = object : FrameLayout(service) {
                override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                    if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                        collapseDrawer(immediate = false)
                        return true
                    }
                    return super.dispatchKeyEvent(event)
                }
            }.apply {
                setBackgroundColor(Color.argb(baseScrimAlpha, 0, 0, 0))
                setOnClickListener { collapseDrawer(immediate = false) }
            }

            var handleDownX = 0f
            var handleDownY = 0f
            var panelDragging = false
            var handleArmedClose = false
            var handleArmedExpand = false
            var handleVt: VelocityTracker? = null
            val dismissThresh = px(96).toFloat()
            val expandThresh = px(56).toFloat()
            val touchSlopPx = android.view.ViewConfiguration.get(service).scaledTouchSlop.toFloat()

            val handleBar = View(service).apply {
                background = GradientDrawable().apply {
                    setColor(t.handle)
                    cornerRadius = 99f * dp
                }
            }

            fun setHandleGlow(glowing: Boolean) {
                (handleBar.background as? GradientDrawable)?.setColor(if (glowing) t.ink else t.handle)
                handleBar.animate()
                    .scaleX(if (glowing) 1.24f else 1f)
                    .setDuration(110L)
                    .setInterpolator(expoOut)
                    .start()
            }

            val topCornerRadius = 30f * dp
            lateinit var panel: LinearLayout

            fun handleDrawerMove(v: View, ev: MotionEvent) {
                addRawMovement(handleVt, ev)
                val dy = ev.rawY - handleDownY
                if (dy >= 0f) {
                    panel.translationY = dy
                    val denom = (panel.height.takeIf { it > 0 } ?: compactDrawerHeightPx()) * 0.85f
                    val fade = (1f - (dy / denom).coerceIn(0f, 1f))
                    root.setBackgroundColor(Color.argb((baseScrimAlpha * fade).toInt(), 0, 0, 0))
                    val nowArmed = dy >= dismissThresh
                    if (nowArmed != handleArmedClose) {
                        handleArmedClose = nowArmed
                        setHandleGlow(handleArmedClose)
                        if (handleArmedClose) AatoHaptics.thresholdActivate(v) else AatoHaptics.thresholdDeactivate(v)
                    }
                    if (handleArmedExpand) handleArmedExpand = false
                } else {
                    panel.translationY = dy * 0.14f
                    root.setBackgroundColor(Color.argb(baseScrimAlpha, 0, 0, 0))
                    if (!drawerExpanded) {
                        val nowExpand = dy <= -expandThresh
                        if (nowExpand != handleArmedExpand) {
                            handleArmedExpand = nowExpand
                            setHandleGlow(handleArmedExpand)
                            if (handleArmedExpand) AatoHaptics.thresholdActivate(v) else AatoHaptics.thresholdDeactivate(v)
                        }
                    }
                }
            }

            fun handleDrawerRelease(ev: MotionEvent) {
                addRawMovement(handleVt, ev)
                handleVt?.computeCurrentVelocity(1000)
                val vy = handleVt?.yVelocity ?: 0f
                handleVt?.recycle()
                handleVt = null
                setHandleGlow(false)
                panelDragging = false

                val flickDown = vy > 850f * dp && panel.translationY > px(16)
                val flickUp = !drawerExpanded && vy < -650f * dp
                when {
                    handleArmedClose || flickDown -> {
                        collapseDrawer(immediate = false)
                    }
                    handleArmedExpand || flickUp -> {
                        drawerExpanded = true
                        drawerDragSpring?.cancel()
                        drawerDragSpring = animateSpring(
                            from = panel.translationY,
                            to = 0f,
                            initialVelPxPerSec = vy * 0.25f,
                            onUpdate = { ty -> panel.translationY = ty },
                        )
                        applyDrawerLayoutForState(animate = true)
                    }
                    else -> {
                        root.setBackgroundColor(Color.argb(baseScrimAlpha, 0, 0, 0))
                        drawerDragSpring?.cancel()
                        drawerDragSpring = animateSpring(
                            from = panel.translationY,
                            to = 0f,
                            initialVelPxPerSec = vy,
                            onUpdate = { ty -> panel.translationY = ty },
                        )
                    }
                }
            }

            panel = object : LinearLayout(service) {
                override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
                    when (ev.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            drawerDragSpring?.cancel()
                            handleDownX = ev.rawX
                            handleDownY = ev.rawY
                            panelDragging = false
                            handleArmedClose = false
                            handleArmedExpand = false
                            handleVt?.recycle()
                            handleVt = VelocityTracker.obtain()
                            addRawMovement(handleVt, ev)
                        }
                        MotionEvent.ACTION_MOVE -> {
                            addRawMovement(handleVt, ev)
                            val dx = ev.rawX - handleDownX
                            val dy = ev.rawY - handleDownY
                            val scrollAtTop = (drawerScroll?.scrollY ?: 0) <= 0
                            val canPullDown = dy > touchSlopPx && scrollAtTop && kotlin.math.abs(dy) > kotlin.math.abs(dx) * 1.2f
                            val canPullUp = !drawerExpanded && dy < -touchSlopPx && kotlin.math.abs(dy) > kotlin.math.abs(dx) * 1.2f
                            if (canPullDown || canPullUp) {
                                panelDragging = true
                                handleDownY = ev.rawY
                                return true
                            }
                        }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                            handleVt?.recycle()
                            handleVt = null
                        }
                    }
                    return super.onInterceptTouchEvent(ev)
                }

                override fun onTouchEvent(ev: MotionEvent): Boolean {
                    when (ev.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            drawerDragSpring?.cancel()
                            handleDownX = ev.rawX
                            handleDownY = ev.rawY
                            panelDragging = true
                            handleArmedClose = false
                            handleArmedExpand = false
                            handleVt?.recycle()
                            handleVt = VelocityTracker.obtain()
                            addRawMovement(handleVt, ev)
                            return true
                        }
                        MotionEvent.ACTION_MOVE -> {
                            if (panelDragging) {
                                handleDrawerMove(this, ev)
                                return true
                            }
                        }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                            if (panelDragging) {
                                handleDrawerRelease(ev)
                                return true
                            }
                        }
                    }
                    return super.onTouchEvent(ev)
                }
            }.apply {
                orientation = LinearLayout.VERTICAL
                elevation = 16f * dp
                background = buildDrawerSheetBackground(t)
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) {
                        outline.setRoundRect(0, 0, view.width, view.height + px(30), topCornerRadius)
                    }
                }
                clipToOutline = true
                setPadding(px(16), px(6), px(16), bottomRestOffsetPx() + px(12))
                isClickable = true
                isFocusable = true
            }

            // Bone-style top drag handle (full drawer also supports swipe-down anywhere when at top)
            val handleBand = FrameLayout(service).apply {
                setPadding(0, px(6), 0, px(12))
                addView(handleBar, FrameLayout.LayoutParams(px(36), px(4), Gravity.CENTER))
            }
            panel.addView(handleBand, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

            // Top row: Chat switcher pills + pinned New Chat (+), Pause Control (Banking Safe), Open App
            val topRow = LinearLayout(service).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val tabScroll = HorizontalScrollView(service).apply {
                isHorizontalScrollBarEnabled = false
            }
            val tabs = LinearLayout(service).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            tabScroll.addView(tabs)
            topRow.addView(tabScroll, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = px(8) })

            val liveVoiceBtn = FrameLayout(service).apply {
                contentDescription = if (liveVoiceActive) "Stop hands-free live voice" else "Start hands-free live voice"
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(if (liveVoiceActive) t.emeraldTint else t.surfaceRaised)
                    if (liveVoiceActive) setStroke(maxOf(1, (1.1f * dp).toInt()), t.emerald)
                }
                addView(
                    OverlayGlyphView(service, OverlayGlyphView.Glyph.MIC, if (liveVoiceActive) t.emerald else t.ink),
                    FrameLayout.LayoutParams(px(15), px(15), Gravity.CENTER),
                )
                attachPressSpring(0.90f)
                setOnClickListener { v ->
                    toggleLiveVoiceMode(v)
                }
            }
            topRow.addView(liveVoiceBtn, LinearLayout.LayoutParams(px(34), px(34)).apply { marginEnd = px(6) })

            val newChatBtn = FrameLayout(service).apply {
                contentDescription = "New chat"
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(t.surfaceRaised)
                }
                addView(
                    OverlayGlyphView(service, OverlayGlyphView.Glyph.PLUS, t.ink),
                    FrameLayout.LayoutParams(px(15), px(15), Gravity.CENTER),
                )
                attachPressSpring(0.90f)
                setOnClickListener { v ->
                    AatoHaptics.tick(v)
                    val app = AatoApp.instance
                    val currentEntries = app.chats.entriesFor(drawerSelectedChatId)
                    if (currentEntries.isNotEmpty()) {
                        val created = app.chats.createChat(select = true)
                        drawerSelectedChatId = created.id
                        drawerExpanded = false
                        lastRenderedTabsSig = ""
                        lastRenderedMessageSig = ""
                        applyDrawerLayoutForState(animate = true)
                        refreshDrawerContent()
                    }
                    focusDrawerInput()
                }
            }
            topRow.addView(newChatBtn, LinearLayout.LayoutParams(px(34), px(34)).apply { marginEnd = px(6) })

            val pauseControlBtn = LinearLayout(service).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                contentDescription = "Pause Screen Control for banking apps"
                setPadding(px(10), 0, px(11), 0)
                background = GradientDrawable().apply {
                    setColor(t.surfaceRaised)
                    cornerRadius = 99f * dp
                }
                addView(
                    OverlayGlyphView(service, OverlayGlyphView.Glyph.SHIELD, t.subInk),
                    LinearLayout.LayoutParams(px(13), px(13)).apply { marginEnd = px(5) },
                )
                addView(
                    TextView(service).apply {
                        text = "Pause"
                        setTextColor(t.ink)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    },
                )
                attachPressSpring(0.92f)
                setOnClickListener { v ->
                    AatoHaptics.confirm(v)
                    collapseDrawer(immediate = true)
                    AatoControlManager.pauseForBanking(service, reasonAppLabel = null, postNotification = true)
                }
            }
            topRow.addView(pauseControlBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, px(34)).apply { marginEnd = px(6) })

            val expandAppBtn = FrameLayout(service).apply {
                contentDescription = "Open full Aato app"
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(t.surfaceRaised)
                }
                addView(
                    OverlayGlyphView(service, OverlayGlyphView.Glyph.EXPAND, t.ink),
                    FrameLayout.LayoutParams(px(14), px(14), Gravity.CENTER),
                )
                attachPressSpring(0.90f)
                setOnClickListener {
                    AatoHaptics.tick(it)
                    collapseDrawer(immediate = false)
                    service.startActivity(
                        Intent(service, MainActivity::class.java)
                            .putExtra(AatoAgentService.EXTRA_CHAT_ID, drawerSelectedChatId)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    )
                }
            }
            topRow.addView(expandAppBtn, LinearLayout.LayoutParams(px(34), px(34)))
            panel.addView(topRow)

            // Compact live status / voice hint strip inside drawer
            val statusTxt = TextView(service).apply {
                text = ""
                setTextColor(t.emerald)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setPadding(px(4), px(8), px(4), px(4))
                visibility = View.GONE
            }
            panel.addView(statusTxt)

            // Message stream + dedicated live CLI tail container (for zero-flicker incremental diffing)
            val msgScroll = ScrollView(service).apply {
                isVerticalScrollBarEnabled = false
                isFillViewport = true
            }
            val scrollContent = LinearLayout(service).apply {
                orientation = LinearLayout.VERTICAL
            }
            val msgList = LinearLayout(service).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, px(6), 0, px(4))
            }
            val cliTail = LinearLayout(service).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, 0, 0, px(6))
            }
            scrollContent.addView(msgList, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
            scrollContent.addView(cliTail, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            msgScroll.addView(scrollContent)
            panel.addView(msgScroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

            // Composer row (v1.3.0 Bone glass pill + detached 44dp action circle)
            val composerRow = LinearLayout(service).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, px(10), 0, 0)
            }
            val input = EditText(service).apply {
                hint = "Message Aato…"
                setHintTextColor(t.muted)
                setTextColor(t.ink)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                maxLines = 4
                minHeight = px(44)
                imeOptions = EditorInfo.IME_ACTION_SEND
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                setPadding(px(16), px(10), px(16), px(10))
                background = GradientDrawable().apply {
                    setColor(t.surface)
                    cornerRadius = 24f * dp
                    setStroke(hairlinePx, t.surfaceBorder)
                }
            }

            fun submitDrawerInput() {
                if (voiceListening) {
                    voiceController?.stop()
                    voiceListening = false
                }
                val txt = input.text?.toString()?.trim().orEmpty()
                if (txt.isEmpty()) return
                input.setText("")
                val targetChat = drawerSelectedChatId.ifBlank { AatoApp.instance.chats.activeChatId.value }
                val isRunningThis = AatoApp.instance.liveState.value.let { it.running && it.runningChatId == targetChat }
                AatoAgentService.sendPrompt(
                    context = service,
                    prompt = txt,
                    chatId = targetChat,
                    resumingFromBackground = true,
                )
                if (!isRunningThis) {
                    collapseDrawer(immediate = false)
                } else {
                    drawerStatusLabel?.apply {
                        visibility = View.VISIBLE
                        setTextColor(t.emerald)
                        text = "Steered · will apply on next step"
                    }
                }
            }

            input.setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_NULL) {
                    submitDrawerInput()
                    true
                } else {
                    false
                }
            }
            input.setOnKeyListener { _, keyCode, event ->
                if (keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_UP) {
                    submitDrawerInput()
                    true
                } else {
                    false
                }
            }
            composerRow.addView(input, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = px(8) })

            val sendGlyph = OverlayGlyphView(service, OverlayGlyphView.Glyph.MIC, t.ink)
            val sendWrap = FrameLayout(service).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(t.surfaceRaised)
                }
                addView(sendGlyph, FrameLayout.LayoutParams(px(18), px(18), Gravity.CENTER))
                attachPressSpring(0.90f)
                setOnClickListener { v ->
                    val txt = input.text?.toString()?.trim().orEmpty()
                    val isRunningThis = AatoApp.instance.liveState.value.let { it.running && it.runningChatId == drawerSelectedChatId }
                    when {
                        voiceListening -> toggleDrawerVoice(v)
                        txt.isNotEmpty() -> {
                            AatoHaptics.confirm(v)
                            submitDrawerInput()
                        }
                        isRunningThis -> {
                            AatoHaptics.reject(v)
                            onStopRequested()
                        }
                        else -> toggleDrawerVoice(v)
                    }
                }
            }
            composerRow.addView(sendWrap, LinearLayout.LayoutParams(px(44), px(44)))
            panel.addView(composerRow)

            input.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) { updateDrawerSendButton() }
            })

            val initHeight = desiredDrawerStageHeightPx()
            val panelLp = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, initHeight, Gravity.BOTTOM).apply {
                leftMargin = 0
                rightMargin = 0
                topMargin = topRestOffsetPx() + px(12)
                bottomMargin = 0
            }
            root.addView(panel, panelLp)

            // Frame-synced 1:1 IME animation callback (Android 15+ native)
            root.setWindowInsetsAnimationCallback(object : WindowInsetsAnimation.Callback(DISPATCH_MODE_STOP) {
                override fun onPrepare(animation: WindowInsetsAnimation) {
                    if ((animation.typeMask and WindowInsets.Type.ime()) != 0) {
                        drawerImeAnimating = true
                    }
                }

                override fun onProgress(
                    insets: WindowInsets,
                    runningAnimations: MutableList<WindowInsetsAnimation>,
                ): WindowInsets {
                    val imeBottom = insets.getInsets(WindowInsets.Type.ime()).bottom
                    drawerImeBottomPx = imeBottom
                    applyDrawerLayoutForState(animate = false)
                    return insets
                }

                override fun onEnd(animation: WindowInsetsAnimation) {
                    if ((animation.typeMask and WindowInsets.Type.ime()) != 0) {
                        drawerImeAnimating = false
                    }
                }
            })

            root.setOnApplyWindowInsetsListener { _, insets ->
                if (!drawerImeAnimating) {
                    val imeBottom = insets.getInsets(WindowInsets.Type.ime()).bottom
                    if (imeBottom != drawerImeBottomPx) {
                        drawerImeBottomPx = imeBottom
                        applyDrawerLayoutForState(animate = false)
                    }
                }
                insets
            }

            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                    WindowManager.LayoutParams.FLAG_BLUR_BEHIND,
                PixelFormat.TRANSLUCENT,
            ).apply {
                softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
                blurBehindRadius = px(18)
            }

            runCatching {
                wm.addView(root, lp)
                drawerRoot = root
                drawerPanel = panel
                drawerPanelLp = panelLp
                drawerChatTabs = tabs
                drawerMessages = msgList
                drawerCliContainer = cliTail
                drawerScroll = msgScroll
                drawerInput = input
                drawerSendWrap = sendWrap
                drawerSendGlyph = sendGlyph
                drawerStatusLabel = statusTxt
                refreshDrawerContent()

                if (isAnimationsEnabled()) {
                    root.alpha = 0f
                    panel.translationY = px(52).toFloat()
                    root.animate().alpha(1f).setDuration(160L).setInterpolator(expoOut).start()
                    panel.animate().translationY(0f).setDuration(220L).setInterpolator(expoOut).start()
                }

                if (focusInput) focusDrawerInput()
            }
        }
    }

    private fun updateDrawerSendButton() {
        val wrap = drawerSendWrap ?: return
        val glyph = drawerSendGlyph ?: return
        val t = resolveOverlayPalette()
        val hasText = !drawerInput?.text.isNullOrBlank()
        val runningThis = AatoApp.instance.liveState.value.let { it.running && it.runningChatId == drawerSelectedChatId }
        val bg = wrap.background as? GradientDrawable
        when {
            voiceListening -> {
                wrap.contentDescription = "Stop listening"
                bg?.setColor(t.emeraldTint)
                bg?.setStroke(maxOf(1, (1.2f * dp).toInt()), t.emerald)
                glyph.setGlyph(OverlayGlyphView.Glyph.MIC, t.emerald)
            }
            hasText -> {
                wrap.contentDescription = "Send message"
                bg?.setColor(t.primary)
                bg?.setStroke(0, 0)
                glyph.setGlyph(OverlayGlyphView.Glyph.ARROW_UP, t.onPrimary)
            }
            runningThis -> {
                wrap.contentDescription = "Stop Aato"
                bg?.setColor(t.dangerTint)
                bg?.setStroke(0, 0)
                glyph.setGlyph(OverlayGlyphView.Glyph.STOP, t.danger)
            }
            else -> {
                wrap.contentDescription = "Voice message"
                bg?.setColor(t.surfaceRaised)
                bg?.setStroke(0, 0)
                glyph.setGlyph(OverlayGlyphView.Glyph.MIC, t.ink)
            }
        }
    }

    private fun updateDrawerLiveStatusStrip() {
        val label = drawerStatusLabel ?: return
        val t = resolveOverlayPalette()
        if (voiceListening) {
            label.visibility = View.VISIBLE
            label.setTextColor(t.emerald)
            label.text = "Listening…"
            return
        }
        val live = AatoApp.instance.liveState.value
        val runningThis = live.running && live.runningChatId == drawerSelectedChatId
        if (runningThis) {
            label.visibility = View.VISIBLE
            label.setTextColor(t.emerald)
            val primary = lastPlanSummary.ifBlank { live.status.ifBlank { "Working…" } }
            val counter = formatStepCounter()
            label.text = if (counter.isNotBlank()) "$primary · $counter" else primary
        } else if (voiceHintRunnable == null) {
            label.visibility = View.GONE
        }
    }

    private fun focusDrawerInput() {
        val inp = drawerInput ?: return
        inp.post {
            inp.requestFocus()
            val imm = service.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.showSoftInput(inp, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun refreshDrawerContent() {
        val tabs = drawerChatTabs ?: return
        val list = drawerMessages ?: return
        val app = AatoApp.instance
        val allChats = app.chats.chats.value
        if (allChats.none { it.id == drawerSelectedChatId }) {
            drawerSelectedChatId = app.chats.activeChatId.value
        }
        val live = app.liveState.value
        val runningThis = live.running && live.runningChatId == drawerSelectedChatId
        val entries = app.chats.entriesFor(drawerSelectedChatId)

        // Smoothly expand from 40% compact stage to 70% expanded stage when messages arrive
        if (entries.isNotEmpty() && !drawerExpanded) {
            drawerExpanded = true
            applyDrawerLayoutForState(animate = true)
        }

        // 1. Incremental chat tabs diff (clean borderless pills; '+' New Chat is pinned in the header)
        val t = resolveOverlayPalette()
        val visibleChats = allChats.take(8)
        val tabsSig = buildString {
            append(t.isDark).append(':').append(t.primary).append('|')
            append(drawerSelectedChatId).append('|')
            append(live.running).append(':').append(live.runningChatId).append('|')
            for (c in visibleChats) {
                append(c.id).append(':').append(c.title).append(':').append(c.pendingAsk).append(';')
            }
        }
        if (tabsSig != lastRenderedTabsSig) {
            lastRenderedTabsSig = tabsSig
            tabs.removeAllViews()
            for (c in visibleChats) {
                val selected = c.id == drawerSelectedChatId
                val isChatRunning = live.running && live.runningChatId == c.id
                val pill = LinearLayout(service).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(px(13), px(7), px(13), px(7))
                    background = GradientDrawable().apply {
                        setColor(if (selected) t.primary else t.surface)
                        cornerRadius = 99f * dp
                    }
                    attachPressSpring(0.94f)
                    setOnClickListener { v ->
                        AatoHaptics.tick(v)
                        drawerSelectedChatId = c.id
                        app.chats.selectChat(c.id)
                        AatoAgentService.cancelChatNotification(service, c.id)
                        drawerExpanded = app.chats.entriesFor(c.id).isNotEmpty()
                        applyDrawerLayoutForState(animate = true)
                        refreshDrawerContent()
                    }
                }
                if (isChatRunning || c.pendingAsk) {
                    val statusDot = View(service).apply {
                        background = GradientDrawable().apply {
                            shape = GradientDrawable.OVAL
                            setColor(if (isChatRunning) t.emerald else t.amber)
                        }
                    }
                    pill.addView(statusDot, LinearLayout.LayoutParams(px(6), px(6)).apply { marginEnd = px(6) })
                }
                pill.addView(
                    TextView(service).apply {
                        text = c.title.take(16)
                        setTextColor(
                            when {
                                selected -> t.onPrimary
                                c.pendingAsk -> t.amber
                                else -> t.subInk
                            },
                        )
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                        typeface = Typeface.create("sans-serif-medium", if (selected) Typeface.BOLD else Typeface.NORMAL)
                    },
                )
                tabs.addView(
                    pill,
                    LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, px(34)).apply {
                        marginEnd = px(6)
                    },
                )
            }
        }

        // 2. Live status strip & composer state
        updateDrawerLiveStatusStrip()
        drawerInput?.hint = if (runningThis) "Steer Aato mid-run…" else "Message Aato…"
        updateDrawerSendButton()

        // 3. Incremental message stream diff (NEVER wipes on live status ticks!)
        val recentEntries = entries.takeLast(30)
        val msgSig = buildString {
            append(drawerSelectedChatId).append('|')
            append(drawerContextAppLabel).append('|')
            append(runningThis).append('|')
            for (e in recentEntries) {
                append(e.id).append(':').append(e.kind.ordinal).append(':')
                    .append(e.resolved).append(':').append(e.title.length).append(':')
                    .append(e.body.length).append(';')
            }
        }
        val lastEntryId = recentEntries.lastOrNull()?.id.orEmpty()
        if (msgSig != lastRenderedMessageSig) {
            lastRenderedMessageSig = msgSig
            renderDrawerMessages(list, recentEntries, runningThis)
            if (lastEntryId != lastScrolledMessageId) {
                lastScrolledMessageId = lastEntryId
                drawerScroll?.post { drawerScroll?.fullScroll(View.FOCUS_DOWN) }
            }
        }

        // 4. Live CLI tail (separate container)
        refreshDrawerCliTail()
    }

    private fun refreshDrawerCliTail() {
        val cliBox = drawerCliContainer ?: return
        val t = resolveOverlayPalette()
        val live = AatoApp.instance.liveState.value
        val runningThis = live.running && live.runningChatId == drawerSelectedChatId
        val tail = if (runningThis) synchronized(recentCliLines) { recentCliLines.takeLast(2) } else emptyList()
        val cliSig = buildString {
            append(t.isDark).append('|')
            append(runningThis).append('|')
            for ((cmd, preview, code) in tail) {
                append(code).append(':').append(cmd).append(':').append(preview.take(40)).append(';')
            }
        }
        if (cliSig == lastRenderedCliSig) return
        lastRenderedCliSig = cliSig

        cliBox.removeAllViews()
        if (tail.isEmpty()) {
            cliBox.visibility = View.GONE
            return
        }
        cliBox.visibility = View.VISIBLE
        for ((cmd, preview, code) in tail) {
            val ssb = SpannableStringBuilder()
            ssb.append("$ ")
            ssb.setSpan(
                ForegroundColorSpan(if (code == 0) t.emerald else t.danger),
                0,
                2,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
            ssb.append(cmd.replace('\n', ' ').take(72))
            val line = preview.lineSequence().firstOrNull { it.isNotBlank() }?.take(64).orEmpty()
            if (line.isNotEmpty()) ssb.append("\n  ").append(line)
            cliBox.addView(
                TextView(service).apply {
                    text = ssb
                    typeface = Typeface.MONOSPACE
                    setTextColor(t.subInk)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                    setPadding(px(6), px(2), px(6), px(4))
                },
            )
        }
    }

    private fun renderDrawerMessages(
        list: LinearLayout,
        entries: List<StreamStore.Entry>,
        runningThis: Boolean,
    ) {
        val app = AatoApp.instance
        val t = resolveOverlayPalette()
        list.removeAllViews()
        if (entries.isEmpty()) {
            list.gravity = Gravity.BOTTOM
            val fgLabel = drawerContextAppLabel
            val header = TextView(service).apply {
                text = if (fgLabel.isNotBlank() && fgLabel != "Aato") "$fgLabel in view" else "Ask Aato anything"
                setTextColor(t.subInk)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setPadding(px(4), px(8), px(4), px(10))
            }
            list.addView(header)

            val quickPrompts = listOf(
                "Summarize what's on this screen",
                "Check recent payment alerts & bookings",
            )
            for (qp in quickPrompts) {
                val chipRow = LinearLayout(service).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(px(15), px(13), px(14), px(13))
                    background = GradientDrawable().apply {
                        setColor(t.surface)
                        cornerRadius = 18f * dp
                    }
                    attachPressSpring(0.97f)
                    setOnClickListener { v ->
                        AatoHaptics.confirm(v)
                        val target = drawerSelectedChatId.ifBlank { app.chats.activeChatId.value }
                        AatoAgentService.sendPrompt(service, qp, chatId = target, resumingFromBackground = true)
                        collapseDrawer(immediate = false)
                    }
                }
                chipRow.addView(
                    TextView(service).apply {
                        text = qp
                        setTextColor(t.ink)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    },
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = px(8) },
                )
                chipRow.addView(
                    OverlayGlyphView(service, OverlayGlyphView.Glyph.CHEVRON_RIGHT, t.muted),
                    LinearLayout.LayoutParams(px(12), px(12)),
                )
                list.addView(
                    chipRow,
                    LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                        bottomMargin = px(8)
                    },
                )
            }
            return
        }

        list.gravity = Gravity.TOP
        val whisperBuf = mutableListOf<StreamStore.Entry>()
        fun flushWhispers() {
            if (whisperBuf.isEmpty()) return
            val snapshot = whisperBuf.toList()
            whisperBuf.clear()
            val whisperKey = "$drawerSelectedChatId:${snapshot.first().id}"
            val initiallyExpanded = expandedWhisperIds.contains(whisperKey)

            val group = LinearLayout(service).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(px(4), px(2), px(4), px(8))
            }
            val details = LinearLayout(service).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(px(12), px(8), px(12), px(8))
                background = GradientDrawable().apply {
                    setColor(t.codeSurface)
                    cornerRadius = 14f * dp
                }
                visibility = if (initiallyExpanded) View.VISIBLE else View.GONE
            }
            for (w in snapshot) {
                val code = w.meta.substringBefore('|', "0").toIntOrNull() ?: 0
                val ssb = SpannableStringBuilder()
                val prefix = if (w.body.startsWith("read ") || w.body.startsWith("write ")) "" else "$ "
                ssb.append(prefix)
                if (prefix.isNotEmpty()) {
                    ssb.setSpan(
                        ForegroundColorSpan(if (code == 0) t.emerald else t.danger),
                        0,
                        prefix.length,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                    )
                }
                ssb.append(w.body.replace('\n', ' ').take(96))
                details.addView(
                    TextView(service).apply {
                        text = ssb
                        typeface = Typeface.MONOSPACE
                        setTextColor(t.subInk)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                        setPadding(0, px(2), 0, px(3))
                    },
                )
            }

            val chevron = OverlayGlyphView(service, OverlayGlyphView.Glyph.CHEVRON_DOWN, t.subInk).apply {
                rotation = if (initiallyExpanded) 180f else 0f
            }
            val headerRow = LinearLayout(service).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(px(2), px(4), px(6), px(4))
                attachPressSpring(0.96f)
                setOnClickListener { v ->
                    AatoHaptics.tick(v)
                    val show = details.visibility != View.VISIBLE
                    if (show) expandedWhisperIds.add(whisperKey) else expandedWhisperIds.remove(whisperKey)
                    details.visibility = if (show) View.VISIBLE else View.GONE
                    chevron.animate().rotation(if (show) 180f else 0f).setDuration(160L).setInterpolator(expoOut).start()
                }
            }
            val dot = View(service).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(t.muted)
                }
            }
            headerRow.addView(dot, LinearLayout.LayoutParams(px(5), px(5)).apply { marginEnd = px(7) })
            headerRow.addView(
                TextView(service).apply {
                    text = "${snapshot.size} ${if (snapshot.size == 1) "step" else "steps"}"
                    setTextColor(t.subInk)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = px(6)
                },
            )
            headerRow.addView(chevron, LinearLayout.LayoutParams(px(12), px(12)))

            group.addView(headerRow)
            group.addView(details)
            list.addView(group)
        }

        for (e in entries) {
            if (e.kind == StreamStore.Kind.WHISPER) {
                whisperBuf.add(e)
                continue
            }
            flushWhispers()
            when (e.kind) {
                StreamStore.Kind.USER -> {
                    val row = LinearLayout(service).apply {
                        gravity = Gravity.END
                        setPadding(px(40), px(4), 0, px(8))
                    }
                    val bubble = TextView(service).apply {
                        text = if (e.meta == "steer") "Steer: ${e.body}" else e.body
                        setTextColor(t.ink)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                        setPadding(px(15), px(10), px(15), px(10))
                        background = GradientDrawable().apply {
                            setColor(if (t.isDark) t.surfaceRaised else t.surface)
                            cornerRadius = 20f * dp
                        }
                    }
                    row.addView(bubble)
                    list.addView(row)
                }
                StreamStore.Kind.ASK -> {
                    val card = LinearLayout(service).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(px(15), px(12), px(15), px(12))
                        background = GradientDrawable().apply {
                            setColor(if (e.resolved) t.surface else t.amberTint)
                            cornerRadius = 20f * dp
                        }
                    }
                    card.addView(
                        TextView(service).apply {
                            text = e.title.ifBlank { "Needs you" }
                            setTextColor(if (e.resolved) t.subInk else t.amber)
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                        },
                    )
                    if (e.body.isNotBlank()) {
                        card.addView(
                            TextView(service).apply {
                                text = e.body
                                setTextColor(t.ink)
                                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                                setPadding(0, px(4), 0, px(10))
                            },
                        )
                    }
                    if (!e.resolved && e.choices.isNotEmpty()) {
                        val chRow = LinearLayout(service).apply { orientation = LinearLayout.HORIZONTAL }
                        e.choices.take(3).forEachIndexed { idx, choice ->
                            val btn = TextView(service).apply {
                                text = choice
                                setTextColor(if (idx == 0) t.onPrimary else t.ink)
                                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                                typeface = Typeface.create("sans-serif-medium", if (idx == 0) Typeface.BOLD else Typeface.NORMAL)
                                setPadding(px(14), px(8), px(14), px(8))
                                background = GradientDrawable().apply {
                                    setColor(if (idx == 0) t.primary else t.surfaceRaised)
                                    cornerRadius = 99f * dp
                                }
                                attachPressSpring(0.95f)
                                setOnClickListener { v ->
                                    AatoHaptics.confirm(v)
                                    dismissAskOverlay(immediate = false)
                                    collapseDrawer(immediate = false)
                                    val promptMsg = if (choice.equals("Continue", ignoreCase = true)) {
                                        "Done — continue from the current screen."
                                    } else {
                                        choice
                                    }
                                    AatoAgentService.sendPrompt(
                                        context = service,
                                        prompt = promptMsg,
                                        chatId = drawerSelectedChatId,
                                        approveNextAction = idx == 0,
                                        resumingFromBackground = true,
                                    )
                                }
                            }
                            chRow.addView(
                                btn,
                                LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                                    if (idx > 0) marginStart = px(6)
                                },
                            )
                        }
                        card.addView(chRow)
                    }
                    list.addView(
                        card,
                        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                            bottomMargin = px(10)
                        },
                    )
                }
                StreamStore.Kind.DONE, StreamStore.Kind.NOTIFY -> {
                    val box = LinearLayout(service).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(px(4), px(2), px(4), px(10))
                    }
                    if (e.title.isNotBlank() && e.title != "Done") {
                        box.addView(
                            TextView(service).apply {
                                text = e.title
                                setTextColor(t.ink)
                                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                            },
                        )
                    }
                    if (e.body.isNotBlank()) {
                        box.addView(
                            TextView(service).apply {
                                text = formatOverlayMarkdown(e.body, t)
                                setTextColor(t.ink)
                                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                                setLineSpacing(px(3).toFloat(), 1f)
                                setPadding(0, px(3), 0, 0)
                            },
                        )
                        val copyIcon = OverlayGlyphView(service, OverlayGlyphView.Glyph.COPY, t.subInk)
                        val copyText = TextView(service).apply {
                            text = "Copy"
                            setTextColor(t.subInk)
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                        }
                        val copyChip = LinearLayout(service).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            setPadding(0, px(7), px(10), px(2))
                            attachPressSpring(0.94f)
                            addView(copyIcon, LinearLayout.LayoutParams(px(12), px(12)).apply { marginEnd = px(5) })
                            addView(copyText)
                            setOnClickListener { v ->
                                AatoHaptics.tick(v)
                                val cm = service.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                val fullText = if (e.title.isNotBlank() && e.title != "Done") "${e.title}\n${e.body}" else e.body
                                cm.setPrimaryClip(ClipData.newPlainText("Aato", fullText))
                                copyIcon.setGlyph(OverlayGlyphView.Glyph.CHECK, t.emerald)
                                copyText.text = "Copied"
                                copyText.setTextColor(t.emerald)
                                postDelayed({
                                    copyIcon.setGlyph(OverlayGlyphView.Glyph.COPY, t.subInk)
                                    copyText.text = "Copy"
                                    copyText.setTextColor(t.subInk)
                                }, 1400L)
                            }
                        }
                        box.addView(copyChip, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
                    }
                    list.addView(box)
                }
                StreamStore.Kind.ERROR -> {
                    val errCard = LinearLayout(service).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(px(14), px(11), px(14), px(11))
                        background = GradientDrawable().apply {
                            setColor(t.dangerTint)
                            cornerRadius = 16f * dp
                        }
                    }
                    errCard.addView(
                        TextView(service).apply {
                            text = "${e.title}: ${e.body}"
                            setTextColor(t.danger)
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                        },
                    )
                    val lastPrompt = entries.lastOrNull { it.kind == StreamStore.Kind.USER }?.body.orEmpty()
                    if (!runningThis && lastPrompt.isNotBlank()) {
                        val retryBtn = TextView(service).apply {
                            text = "Retry"
                            setTextColor(t.ink)
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                            setPadding(px(13), px(6), px(13), px(6))
                            background = GradientDrawable().apply {
                                setColor(t.surfaceRaised)
                                cornerRadius = 99f * dp
                            }
                            attachPressSpring(0.94f)
                            setOnClickListener { v ->
                                AatoHaptics.tick(v)
                                collapseDrawer(immediate = false)
                                AatoAgentService.sendPrompt(
                                    context = service,
                                    prompt = lastPrompt,
                                    chatId = drawerSelectedChatId,
                                    resumingFromBackground = true,
                                )
                            }
                        }
                        errCard.addView(
                            retryBtn,
                            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                                topMargin = px(8)
                            },
                        )
                    }
                    list.addView(
                        errCard,
                        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                            bottomMargin = px(10)
                        },
                    )
                }
                StreamStore.Kind.WHISPER -> {}
            }
        }
        flushWhispers()
    }

    @JvmOverloads
    fun collapseDrawer(immediate: Boolean = false) {
        val root = drawerRoot ?: return
        val panel = drawerPanel
        destroyVoiceController()
        drawerHeightAnim?.cancel()
        drawerHeightAnim = null
        drawerDragSpring?.cancel()
        drawerDragSpring = null

        runCatching {
            val imm = service.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(root.windowToken, 0)
        }

        drawerRoot = null
        drawerPanel = null
        drawerPanelLp = null
        drawerChatTabs = null
        drawerMessages = null
        drawerCliContainer = null
        drawerScroll = null
        drawerInput = null
        drawerSendWrap = null
        drawerSendGlyph = null
        drawerStatusLabel = null
        drawerImeBottomPx = 0
        drawerImeAnimating = false

        val restoreOrbIfNeeded = {
            if (!isSuspended && inOwnApp != true && !isActiveSession) {
                if (liveVoiceActive) attachLiveVoicePill() else ensureIdleOrbIfAllowed()
            }
        }

        if (immediate || !isAnimationsEnabled() || !root.isAttachedToWindow) {
            if (root.isAttachedToWindow) runCatching { wm.removeViewImmediate(root) }
            restoreOrbIfNeeded()
            return
        }

        val slideDist = (panel?.height?.takeIf { it > 0 } ?: compactDrawerHeightPx()).toFloat()
        panel?.animate()?.cancel()
        root.animate().cancel()
        panel?.animate()
            ?.translationY(slideDist)
            ?.setDuration(180L)
            ?.setInterpolator(expoOut)
            ?.start()
        root.animate()
            .alpha(0f)
            .setDuration(175L)
            .setInterpolator(expoOut)
            .withEndAction {
                if (root.isAttachedToWindow) runCatching { wm.removeViewImmediate(root) }
                restoreOrbIfNeeded()
            }
            .start()
    }

    // -------------------------------------------------------------------------
    // Surface 5: Brief Swipe-to-Fling Completion Pill (touch-paused auto-hide)
    // -------------------------------------------------------------------------

    @SuppressLint("ClickableViewAccessibility")
    private fun showCompletionBanner(chatId: String, title: String, body: String) {
        dismissCompletionBanner(immediate = true)
        if (inOwnApp == true || inProtectedApp || isSuspended || onLockscreen) return
        val t = resolveOverlayPalette()

        val card = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            elevation = 12f * dp
            setPadding(px(16), px(12), px(14), px(12))
            background = GradientDrawable().apply {
                setColor(t.pillGlass)
                cornerRadius = 26f * dp
                setStroke(hairlinePx, t.dockRim)
            }
        }
        val dot = View(service).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(t.emerald)
            }
        }
        card.addView(dot, LinearLayout.LayoutParams(px(8), px(8)).apply { marginEnd = px(11) })

        val col = LinearLayout(service).apply { orientation = LinearLayout.VERTICAL }
        col.addView(
            TextView(service).apply {
                text = title.ifBlank { "Done" }
                setTextColor(t.ink)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            },
        )
        col.addView(
            TextView(service).apply {
                text = body.replace('\n', ' ').ifBlank { "Tap to read" }
                setTextColor(t.subInk)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            },
        )
        card.addView(col, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = px(10) })

        val viewChip = TextView(service).apply {
            text = "View"
            setTextColor(t.onPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setPadding(px(13), px(6), px(13), px(6))
            background = GradientDrawable().apply {
                setColor(t.primary)
                cornerRadius = 99f * dp
            }
            attachPressSpring(0.94f)
            setOnClickListener { v ->
                AatoHaptics.tick(v)
                dismissCompletionBanner(immediate = false)
                openFloatingChatDrawer(chatId)
            }
        }
        card.addView(viewChip)

        val wrap = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            clipToPadding = false
            clipChildren = false
            setPadding(px(14), px(4), px(14), px(12))
            addView(card, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }

        var downX = 0f
        var dragging = false
        var armed = false
        var vt: VelocityTracker? = null
        val dismissThreshold = px(90).toFloat()

        card.setOnTouchListener { v, ev ->
            val curSw = screenWidthPx().toFloat()
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    // Pause 6s auto-dismiss while user touches or drags
                    ui.removeCallbacks(hideToastRunnable)
                    toastSpringAnim?.cancel()
                    downX = ev.rawX
                    dragging = false
                    armed = false
                    vt?.recycle()
                    vt = VelocityTracker.obtain()
                    addRawMovement(vt, ev)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    addRawMovement(vt, ev)
                    val dx = ev.rawX - downX
                    if (!dragging && abs(dx) > px(10)) dragging = true
                    if (dragging) {
                        v.translationX = dx
                        v.alpha = (1f - (abs(dx) / (curSw * 0.62f))).coerceIn(0.25f, 1f)
                        val nowArmed = abs(dx) >= dismissThreshold
                        if (nowArmed != armed) {
                            armed = nowArmed
                            if (armed) AatoHaptics.thresholdActivate(v) else AatoHaptics.thresholdDeactivate(v)
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    addRawMovement(vt, ev)
                    vt?.computeCurrentVelocity(1000)
                    val vx = vt?.xVelocity ?: 0f
                    vt?.recycle()
                    vt = null
                    if (dragging) {
                        val fastFling = abs(vx) >= 750f * dp
                        if (armed || fastFling) {
                            val dir = if (abs(vx) > 200f) (if (vx >= 0f) 1f else -1f) else (if (v.translationX >= 0f) 1f else -1f)
                            flingDismissCompletionBanner(wrap, v, dir * curSw)
                        } else {
                            v.animate().alpha(1f).setDuration(140L).start()
                            toastSpringAnim?.cancel()
                            toastSpringAnim = animateSpring(
                                from = v.translationX,
                                to = 0f,
                                initialVelPxPerSec = vx,
                                onUpdate = { tx -> v.translationX = tx },
                            )
                            ui.postDelayed(hideToastRunnable, 3_500L)
                        }
                    } else {
                        AatoHaptics.tick(v)
                        dismissCompletionBanner(immediate = false)
                        openFloatingChatDrawer(chatId)
                    }
                    true
                }
                else -> false
            }
        }

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = bottomRestOffsetPx()
        }

        runCatching {
            wm.addView(wrap, lp)
            toastView = wrap
            if (isAnimationsEnabled()) {
                card.alpha = 0f
                card.scaleX = 0.96f
                card.scaleY = 0.96f
                card.translationY = px(24).toFloat()
                card.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(190L).setInterpolator(expoOut).start()
                toastSpringAnim?.cancel()
                toastSpringAnim = animateSpring(
                    from = px(24).toFloat(),
                    to = 0f,
                    onUpdate = { ty -> card.translationY = ty },
                )
            }
            ui.removeCallbacks(hideToastRunnable)
            ui.postDelayed(hideToastRunnable, 6_000L)
        }
    }

    private fun flingDismissCompletionBanner(wrap: LinearLayout, card: View, targetX: Float) {
        ui.removeCallbacks(hideToastRunnable)
        toastSpringAnim?.cancel()
        toastSpringAnim = null
        if (toastView === wrap) toastView = null
        if (!isAnimationsEnabled() || !wrap.isAttachedToWindow) {
            if (wrap.isAttachedToWindow) runCatching { wm.removeViewImmediate(wrap) }
            return
        }
        card.animate().cancel()
        card.animate()
            .translationX(targetX)
            .alpha(0f)
            .setDuration(165L)
            .setInterpolator(expoOut)
            .withEndAction {
                if (wrap.isAttachedToWindow) runCatching { wm.removeViewImmediate(wrap) }
            }
            .start()
    }

    @JvmOverloads
    fun dismissCompletionBanner(immediate: Boolean = false) {
        ui.removeCallbacks(hideToastRunnable)
        toastSpringAnim?.cancel()
        toastSpringAnim = null
        val wrap = toastView ?: return
        toastView = null
        if (immediate || !isAnimationsEnabled() || !wrap.isAttachedToWindow) {
            if (wrap.isAttachedToWindow) runCatching { wm.removeViewImmediate(wrap) }
            return
        }
        val child = wrap.getChildAt(0) ?: wrap
        child.animate().cancel()
        child.animate()
            .translationY(px(18).toFloat())
            .scaleX(0.96f)
            .scaleY(0.96f)
            .alpha(0f)
            .setDuration(155L)
            .setInterpolator(expoOut)
            .withEndAction {
                if (wrap.isAttachedToWindow) runCatching { wm.removeViewImmediate(wrap) }
            }
            .start()
    }

    private fun px(v: Int): Int = (v * dp).toInt()

    /** Lightweight Markdown formatter (headings, bullets, **bold**, `code`) matching Compose RichBodyText inside native overlays. */
    private fun formatOverlayMarkdown(raw: String, t: OverlayPalette): CharSequence {
        val sb = SpannableStringBuilder()
        val lines = raw.trimEnd().lines()
        lines.forEachIndexed { lineIdx, line ->
            if (lineIdx > 0) sb.append('\n')
            val trimmed = line.trimStart()
            when {
                trimmed.startsWith("### ") || trimmed.startsWith("## ") || trimmed.startsWith("# ") -> {
                    val text = trimmed.dropWhile { it == '#' }.trimStart()
                    val start = sb.length
                    appendInlineOverlayMarkdown(sb, text, t)
                    sb.setSpan(StyleSpan(Typeface.BOLD), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    sb.setSpan(ForegroundColorSpan(t.ink), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                trimmed.startsWith("- ") || trimmed.startsWith("* ") -> {
                    val bStart = sb.length
                    sb.append("•  ")
                    sb.setSpan(ForegroundColorSpan(t.subInk), bStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    appendInlineOverlayMarkdown(sb, trimmed.drop(2), t)
                }
                else -> appendInlineOverlayMarkdown(sb, line, t)
            }
        }
        return sb
    }

    private fun appendInlineOverlayMarkdown(sb: SpannableStringBuilder, text: String, t: OverlayPalette) {
        var i = 0
        while (i < text.length) {
            if (i + 1 < text.length && text[i] == '*' && text[i + 1] == '*') {
                val end = text.indexOf("**", i + 2)
                if (end > i + 2) {
                    val start = sb.length
                    sb.append(text.substring(i + 2, end))
                    sb.setSpan(StyleSpan(Typeface.BOLD), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    sb.setSpan(ForegroundColorSpan(t.ink), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    i = end + 2
                    continue
                }
            }
            if (text[i] == '`') {
                val end = text.indexOf('`', i + 1)
                if (end > i + 1) {
                    val start = sb.length
                    sb.append(text.substring(i + 1, end))
                    sb.setSpan(TypefaceSpan("monospace"), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    sb.setSpan(ForegroundColorSpan(t.ink), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    i = end + 1
                    continue
                }
            }
            sb.append(text[i])
            i++
        }
    }

    // -------------------------------------------------------------------------
    // Architectural Native Canvas Views (Zero-Allocation onDraw)
    // -------------------------------------------------------------------------

    /**
     * Flat matte obsidian disc (`#111216`) bearing Aato's Negative-Punch 2-path geometric mark.
     * Zero allocations in `onDraw()`.
     */
    private class ObsidianOrbView(
        context: Context,
        private val dp: Float,
        hairlinePx: Int,
    ) : View(context) {
        var needsYou: Boolean = false
        var pulse: Float = 1f
        private var idleRimColor: Int = 0x24FFFFFF

        fun applyTheme(discColor: Int, rimColor: Int) {
            if (discPaint.color != discColor || idleRimColor != rimColor) {
                discPaint.color = discColor
                idleRimColor = rimColor
                invalidate()
            }
        }

        private var cx = 0f
        private var cy = 0f
        private var discR = 0f
        private val alertRingRect = RectF()

        private val discPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = 0xF5111216.toInt()
        }
        private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = hairlinePx.toFloat()
        }
        private val canopyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = 0xFFFACC15.toInt()
        }
        private val cowlPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = 0xFF10B981.toInt()
        }
        private val alertPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.6f * dp
        }
        private val canopyPath = Path().apply { fillType = Path.FillType.EVEN_ODD }
        private val cowlPath = Path().apply { fillType = Path.FillType.EVEN_ODD }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            cx = w / 2f
            cy = h / 2f
            discR = minOf(w, h) / 2f - 1.2f * dp
            val scale = discR / 52f
            fun mx(x: Float) = cx + (x - 54f) * scale
            fun my(y: Float) = cy + (y - 53.5f) * scale

            canopyPath.reset()
            canopyPath.fillType = Path.FillType.EVEN_ODD
            canopyPath.moveTo(mx(54f), my(20f))
            canopyPath.cubicTo(mx(31f), my(20f), mx(21f), my(31f), mx(21f), my(52f))
            canopyPath.lineTo(mx(87f), my(52f))
            canopyPath.cubicTo(mx(87f), my(31f), mx(77f), my(20f), mx(54f), my(20f))
            canopyPath.close()
            canopyPath.moveTo(mx(54f), my(31f))
            canopyPath.cubicTo(mx(65.5f), my(31f), mx(72f), my(36.5f), mx(73.5f), my(45f))
            canopyPath.lineTo(mx(34.5f), my(45f))
            canopyPath.cubicTo(mx(36f), my(36.5f), mx(42.5f), my(31f), mx(54f), my(31f))
            canopyPath.close()

            cowlPath.reset()
            cowlPath.fillType = Path.FillType.EVEN_ODD
            cowlPath.moveTo(mx(21f), my(57f))
            cowlPath.lineTo(mx(87f), my(57f))
            cowlPath.lineTo(mx(87f), my(67f))
            cowlPath.cubicTo(mx(87f), my(78.5f), mx(77.5f), my(87f), mx(66f), my(87f))
            cowlPath.lineTo(mx(42f), my(87f))
            cowlPath.cubicTo(mx(30.5f), my(87f), mx(21f), my(78.5f), mx(21f), my(67f))
            cowlPath.close()
            cowlPath.addOval(mx(45f), my(63f), mx(63f), my(81f), Path.Direction.CW)

            val alertR = discR - 2.4f * dp
            alertRingRect.set(cx - alertR, cy - alertR, cx + alertR, cy + alertR)
        }

        override fun onDraw(canvas: Canvas) {
            if (discR <= 0f) return

            // Flat matte obsidian disc
            canvas.drawCircle(cx, cy, discR, discPaint)

            // Subtle perimeter hairline
            rimPaint.color = if (needsYou) 0x88FACC15.toInt() else idleRimColor
            canvas.drawCircle(cx, cy, discR - rimPaint.strokeWidth * 0.5f, rimPaint)

            // Breathing amber ring when waiting for user
            if (needsYou) {
                alertPaint.color = Color.argb((215 * pulse).toInt().coerceIn(0, 255), 250, 204, 21)
                canvas.drawArc(alertRingRect, -90f, 360f, false, alertPaint)
            }

            // Option B Negative Punch 2-path mark
            canvas.drawPath(canopyPath, canopyPaint)
            canvas.drawPath(cowlPath, cowlPaint)
        }
    }

    /**
     * Unified crisp native vector glyph renderer on a normalized `24 × 24` viewBox with
     * proportional `1.85 / 24` rounded stroke geometry.
     */
    private class OverlayGlyphView(
        context: Context,
        private var glyph: Glyph,
        color: Int,
    ) : View(context) {
        enum class Glyph {
            CLOSE,
            EXPAND,
            ARROW_UP,
            STOP,
            CHEVRON_RIGHT,
            CHEVRON_DOWN,
            MIC,
            PLUS,
            CHECK,
            COPY,
            MINIMIZE,
            SHIELD,
        }

        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.FILL
        }
        private val path = Path()
        private val rect = RectF()

        fun setGlyph(newGlyph: Glyph, newColor: Int) {
            glyph = newGlyph
            strokePaint.color = newColor
            fillPaint.color = newColor
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val s = minOf(w, h) / 24f
            val ox = (w - 24f * s) * 0.5f
            val oy = (h - 24f * s) * 0.5f
            strokePaint.strokeWidth = 1.85f * s

            canvas.save()
            canvas.translate(ox, oy)
            path.reset()

            when (glyph) {
                Glyph.CLOSE -> {
                    canvas.drawLine(5.5f * s, 5.5f * s, 18.5f * s, 18.5f * s, strokePaint)
                    canvas.drawLine(18.5f * s, 5.5f * s, 5.5f * s, 18.5f * s, strokePaint)
                }
                Glyph.EXPAND -> {
                    path.moveTo(6f * s, 18f * s)
                    path.lineTo(18f * s, 6f * s)
                    path.moveTo(10f * s, 6f * s)
                    path.lineTo(18f * s, 6f * s)
                    path.lineTo(18f * s, 14f * s)
                    canvas.drawPath(path, strokePaint)
                }
                Glyph.ARROW_UP -> {
                    path.moveTo(12f * s, 19.5f * s)
                    path.lineTo(12f * s, 4.5f * s)
                    path.moveTo(6f * s, 10.5f * s)
                    path.lineTo(12f * s, 4.5f * s)
                    path.lineTo(18f * s, 10.5f * s)
                    canvas.drawPath(path, strokePaint)
                }
                Glyph.STOP -> {
                    rect.set(5f * s, 5f * s, 19f * s, 19f * s)
                    canvas.drawRoundRect(rect, 3.2f * s, 3.2f * s, fillPaint)
                }
                Glyph.CHEVRON_RIGHT -> {
                    path.moveTo(9f * s, 5.5f * s)
                    path.lineTo(15.5f * s, 12f * s)
                    path.lineTo(9f * s, 18.5f * s)
                    canvas.drawPath(path, strokePaint)
                }
                Glyph.CHEVRON_DOWN -> {
                    path.moveTo(5.5f * s, 9f * s)
                    path.lineTo(12f * s, 15.5f * s)
                    path.lineTo(18.5f * s, 9f * s)
                    canvas.drawPath(path, strokePaint)
                }
                Glyph.MINIMIZE -> {
                    path.moveTo(5.5f * s, 15f * s)
                    path.lineTo(12f * s, 8.5f * s)
                    path.lineTo(18.5f * s, 15f * s)
                    canvas.drawPath(path, strokePaint)
                }
                Glyph.MIC -> {
                    rect.set(9f * s, 3.5f * s, 15f * s, 13.5f * s)
                    canvas.drawRoundRect(rect, 3f * s, 3f * s, strokePaint)
                    rect.set(5.5f * s, 7.5f * s, 18.5f * s, 17f * s)
                    canvas.drawArc(rect, 0f, 180f, false, strokePaint)
                    canvas.drawLine(12f * s, 17f * s, 12f * s, 20.5f * s, strokePaint)
                    canvas.drawLine(8.5f * s, 20.5f * s, 15.5f * s, 20.5f * s, strokePaint)
                }
                Glyph.PLUS -> {
                    canvas.drawLine(12f * s, 5f * s, 12f * s, 19f * s, strokePaint)
                    canvas.drawLine(5f * s, 12f * s, 19f * s, 12f * s, strokePaint)
                }
                Glyph.CHECK -> {
                    path.moveTo(5f * s, 12.5f * s)
                    path.lineTo(10f * s, 17.5f * s)
                    path.lineTo(19f * s, 6.5f * s)
                    canvas.drawPath(path, strokePaint)
                }
                Glyph.COPY -> {
                    rect.set(9f * s, 9f * s, 19.5f * s, 19.5f * s)
                    canvas.drawRoundRect(rect, 2.2f * s, 2.2f * s, strokePaint)
                    path.moveTo(6.5f * s, 15f * s)
                    path.lineTo(5.5f * s, 15f * s)
                    path.quadTo(4.5f * s, 15f * s, 4.5f * s, 14f * s)
                    path.lineTo(4.5f * s, 5.5f * s)
                    path.quadTo(4.5f * s, 4.5f * s, 5.5f * s, 4.5f * s)
                    path.lineTo(14f * s, 4.5f * s)
                    path.quadTo(15f * s, 4.5f * s, 15f * s, 5.5f * s)
                    path.lineTo(15f * s, 6.5f * s)
                    canvas.drawPath(path, strokePaint)
                }
                Glyph.SHIELD -> {
                    path.moveTo(12f * s, 3f * s)
                    path.lineTo(19f * s, 6f * s)
                    path.lineTo(19f * s, 11.5f * s)
                    path.cubicTo(19f * s, 16.2f * s, 15.9f * s, 19.6f * s, 12f * s, 21f * s)
                    path.cubicTo(8.1f * s, 19.6f * s, 5f * s, 16.2f * s, 5f * s, 11.5f * s)
                    path.lineTo(5f * s, 6f * s)
                    path.close()
                    canvas.drawPath(path, strokePaint)
                }
            }
            canvas.restore()
        }
    }
}
