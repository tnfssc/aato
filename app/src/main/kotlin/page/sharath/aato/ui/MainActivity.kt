package page.sharath.aato.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color as AndroidColor
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.PredictiveBackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.util.lerp
import androidx.core.content.ContextCompat
import com.kyant.capsule.ContinuousRoundedRectangle
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import page.sharath.aato.AatoApp
import page.sharath.aato.service.AatoAccessibilityService
import page.sharath.aato.service.AatoAgentService
import page.sharath.aato.service.AatoControlManager
import page.sharath.aato.service.AatoMcpService
import page.sharath.aato.ui.theme.AatoColors
import page.sharath.aato.ui.theme.AatoShapes
import page.sharath.aato.ui.theme.AatoTheme
import kotlin.math.abs
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {
    companion object {
        const val ACTION_SHORTCUT_NEW_CHAT = "page.sharath.aato.action.SHORTCUT_NEW_CHAT"
        const val ACTION_SHORTCUT_ROUTINES = "page.sharath.aato.action.SHORTCUT_ROUTINES"
        const val EXTRA_OPEN_SHEET = "open_sheet"

        @Volatile
        var isForeground: Boolean = false
            private set
    }

    private var pendingShortcutSheet = mutableStateOf<String?>(null)

    private var requestedNotifLazy = false
    private val notifPermLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT < 33) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun requestNotificationPermissionLazily() {
        if (requestedNotifLazy) return
        requestedNotifLazy = true
        requestNotificationPermission()
    }

    private fun handleChatIntent(intent: Intent?) {
        val chatId = intent?.getStringExtra(AatoAgentService.EXTRA_CHAT_ID)?.takeIf { it.isNotBlank() }
        if (chatId != null) {
            AatoApp.instance.chats.selectChat(chatId)
            AatoAgentService.cancelChatNotification(this, chatId)
        }
        when (intent?.action) {
            ACTION_SHORTCUT_NEW_CHAT -> {
                AatoApp.instance.chats.createChat(select = true)
                pendingShortcutSheet.value = null
            }
            ACTION_SHORTCUT_ROUTINES -> {
                pendingShortcutSheet.value = "routines"
            }
            else -> {
                val targetSheet = intent?.getStringExtra(EXTRA_OPEN_SHEET)?.takeIf { it.isNotBlank() }
                if (targetSheet != null) {
                    pendingShortcutSheet.value = targetSheet
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleChatIntent(intent)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            val agentRunning = AatoApp.instance.liveState.value.running
            val mcpRunning = AatoMcpService.state.value.running
            if (agentRunning || mcpRunning) {
                if (agentRunning) AatoAgentService.stopActiveRun(this)
                if (mcpRunning) AatoMcpService.stopFromKillSwitch(this)
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onResume() {
        super.onResume()
        isForeground = true
        val appCtx = applicationContext
        val prefs = AatoApp.instance.prefs
        val shouldRestore = !prefs.bankingPausedByUser && !prefs.onDemandControlEnabled && !prefs.shizukuControlEnabled
        Thread {
            if (!AatoControlManager.syncOnDemandIdleState(appCtx) && shouldRestore) {
                AatoControlManager.ensureAccessibilityComponentEnabled(appCtx, waitForAms = false)
                AatoControlManager.ensureNotificationComponentEnabled(appCtx, waitForPm = false)
            }
            AatoControlManager.syncNotificationListenerBinding(appCtx)
        }.start()
        AatoAccessibilityService.instance?.overlay?.setInOwnApp(true)
        AatoAgentService.cancelChatNotification(this, AatoApp.instance.chats.activeChatId.value)
    }

    override fun onPause() {
        isForeground = false
        AatoAccessibilityService.instance?.overlay?.setInOwnApp(false)
        super.onPause()
    }

    @OptIn(ExperimentalComposeUiApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
        )
        handleChatIntent(intent)

        setContent {
            val app = AatoApp.instance
            val prefsVersion by app.prefs.version.collectAsState()
            val a11yReady by AatoAccessibilityService.connected.collectAsState()

            val themeMode = remember(prefsVersion) { app.prefs.themeMode }
            val accentPreset = remember(prefsVersion) { app.prefs.accentPreset }
            val hasKey = remember(prefsVersion) { app.prefs.getApiKey().isNotBlank() }
            val onboardingCompleted = remember(prefsVersion, a11yReady) { app.prefs.onboardingCompleted }
            var replayOnboarding by remember { mutableStateOf(false) }
            val showOnboarding = replayOnboarding || (!onboardingCompleted && (!hasKey || !a11yReady))

            BackHandler(enabled = replayOnboarding) {
                replayOnboarding = false
            }

            AatoTheme(themeMode = themeMode, accentPreset = accentPreset) {
                val isDark = AatoColors.IsDark
                LaunchedEffect(isDark) {
                    val barStyle = if (isDark) {
                        SystemBarStyle.dark(AndroidColor.TRANSPARENT)
                    } else {
                        SystemBarStyle.light(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT)
                    }
                    enableEdgeToEdge(statusBarStyle = barStyle, navigationBarStyle = barStyle)
                }

                val view = LocalView.current
                val density = LocalDensity.current
                val focusManager = LocalFocusManager.current
                val scope = rememberCoroutineScope()
                val rootHazeState = rememberHazeState()

                fun dispatchPrompt(
                    prompt: String,
                    approveNext: Boolean = false,
                    imageBase64: String? = null,
                    targetChatId: String? = null,
                ) {
                    requestNotificationPermissionLazily()
                    val chatId = targetChatId ?: app.chats.activeChatId.value
                    AatoAgentService.sendPrompt(
                        context = this@MainActivity,
                        prompt = prompt,
                        chatId = chatId,
                        imageBase64 = imageBase64,
                        approveNextAction = approveNext,
                    )
                }

                // Spatially truthful horizontal side drawers:
                // - Swipe right -> Left-edge Chats Drawer (0f = closed, 1f = open)
                // - Swipe left  -> Right-edge Brain / Routines / Alerts Panel (0f = closed, 1f = open)
                val leftDrawerProgress = remember { Animatable(0f) }
                val rightDrawerProgress = remember { Animatable(0f) }
                var brainInitialTab by remember { mutableStateOf("brain") }

                // Vertical bottom sheet stack ONLY for modal sheets ("models", "settings", "mcp")
                var sheetStack by remember { mutableStateOf<List<String>>(emptyList()) }

                fun openLeftDrawer() {
                    focusManager.clearFocus()
                    sheetStack = emptyList()
                    scope.launch {
                        if (rightDrawerProgress.value > 0f) {
                            launch { rightDrawerProgress.animateTo(0f, AatoMotion.DrawerSpringFloat) }
                        }
                        leftDrawerProgress.animateTo(1f, AatoMotion.DrawerSpringFloat)
                    }
                }

                fun closeLeftDrawer() {
                    scope.launch { leftDrawerProgress.animateTo(0f, AatoMotion.DrawerSpringFloat) }
                }

                fun openRightDrawer(tab: String = "brain") {
                    focusManager.clearFocus()
                    sheetStack = emptyList()
                    brainInitialTab = tab
                    scope.launch {
                        if (leftDrawerProgress.value > 0f) {
                            launch { leftDrawerProgress.animateTo(0f, AatoMotion.DrawerSpringFloat) }
                        }
                        rightDrawerProgress.animateTo(1f, AatoMotion.DrawerSpringFloat)
                    }
                }

                fun closeRightDrawer() {
                    scope.launch { rightDrawerProgress.animateTo(0f, AatoMotion.DrawerSpringFloat) }
                }

                fun closeAllDrawers() {
                    if (leftDrawerProgress.value > 0f) closeLeftDrawer()
                    if (rightDrawerProgress.value > 0f) closeRightDrawer()
                }

                val shortcutTarget = pendingShortcutSheet.value
                LaunchedEffect(shortcutTarget) {
                    if (shortcutTarget != null) {
                        when (shortcutTarget) {
                            "chats" -> openLeftDrawer()
                            "memory", "brain", "routines", "alerts" -> openRightDrawer(
                                if (shortcutTarget == "memory") "brain" else shortcutTarget,
                            )
                            "mcp" -> {
                                closeAllDrawers()
                                sheetStack = listOf("settings", "mcp")
                            }
                            "banking" -> {
                                closeAllDrawers()
                                sheetStack = listOf("settings", "banking")
                            }
                            else -> {
                                closeAllDrawers()
                                sheetStack = listOf(shortcutTarget)
                            }
                        }
                        pendingShortcutSheet.value = null
                    }
                }

                val activeSheet = sheetStack.lastOrNull()
                var displayedSheet by remember { mutableStateOf("settings") }
                var previousStackSize by remember { mutableIntStateOf(0) }
                var navigatingForward by remember { mutableStateOf(true) }
                if (activeSheet != null && activeSheet != displayedSheet) {
                    navigatingForward = sheetStack.size >= previousStackSize
                    displayedSheet = activeSheet
                }
                if (sheetStack.size != previousStackSize) {
                    previousStackSize = sheetStack.size
                }

                val dragOffsetY = remember { Animatable(0f) }
                val dismissThresholdPx = with(density) { 120.dp.toPx() }
                val flickVelocityThresholdPx = with(density) { 900.dp.toPx() }
                val rubberBandLimitPx = with(density) { 28.dp.toPx() }

                LaunchedEffect(activeSheet != null) {
                    if (activeSheet != null) {
                        dragOffsetY.snapTo(0f)
                    }
                }

                val leftOpen = leftDrawerProgress.value > 0.01f
                val rightOpen = rightDrawerProgress.value > 0.01f
                val anyOverlayOpen = sheetStack.isNotEmpty() || leftOpen || rightOpen

                // Predictive back smoothly dismisses bottom sheet stack or horizontal drawers
                PredictiveBackHandler(enabled = anyOverlayOpen) { backEvents ->
                    val closingSheet = sheetStack.isNotEmpty()
                    val closingLeft = !closingSheet && leftDrawerProgress.value > 0.01f
                    val closingRight = !closingSheet && !closingLeft && rightDrawerProgress.value > 0.01f
                    try {
                        backEvents.collect { event ->
                            when {
                                closingSheet && sheetStack.size == 1 ->
                                    dragOffsetY.snapTo(event.progress * dismissThresholdPx * 1.15f)
                                closingLeft ->
                                    leftDrawerProgress.snapTo((1f - event.progress * 0.85f).coerceIn(0f, 1f))
                                closingRight ->
                                    rightDrawerProgress.snapTo((1f - event.progress * 0.85f).coerceIn(0f, 1f))
                            }
                        }
                        when {
                            closingSheet -> sheetStack = if (sheetStack.size > 1) sheetStack.dropLast(1) else emptyList()
                            closingLeft -> closeLeftDrawer()
                            closingRight -> closeRightDrawer()
                        }
                    } catch (_: CancellationException) {
                        scope.launch {
                            when {
                                closingSheet -> dragOffsetY.animateTo(0f, AatoMotion.BoneSpringFloat)
                                closingLeft -> leftDrawerProgress.animateTo(1f, AatoMotion.DrawerSpringFloat)
                                closingRight -> rightDrawerProgress.animateTo(1f, AatoMotion.DrawerSpringFloat)
                            }
                        }
                    }
                }

                val openProgress by animateFloatAsState(
                    targetValue = if (activeSheet != null) 1f else 0f,
                    animationSpec = AatoMotion.BoneSpringFloat,
                    label = "sheet_open_progress",
                )
                val dragAttenuation = (dragOffsetY.value / (dismissThresholdPx * 2.6f)).coerceIn(0f, 1f)
                val sheetProgress = (openProgress * (1f - dragAttenuation)).coerceIn(0f, 1f)
                val drawerScrimProgress = maxOf(leftDrawerProgress.value, rightDrawerProgress.value).coerceIn(0f, 1f)

                BoxWithConstraints(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(if (AatoColors.IsDark) Color.Black else Color(0xFFDADAE2))
                        .semantics { testTagsAsResourceId = true },
                ) {
                    val fullWidthPx = with(density) { maxWidth.toPx().coerceAtLeast(1f) }
                    val leftDrawerWidthDp = (maxWidth * 0.86f).coerceAtMost(380.dp)
                    val rightDrawerWidthDp = (maxWidth * 0.92f).coerceAtMost(420.dp)
                    val leftDrawerWidthPx = with(density) { leftDrawerWidthDp.toPx().coerceAtLeast(1f) }
                    val rightDrawerWidthPx = with(density) { rightDrawerWidthDp.toPx().coerceAtLeast(1f) }
                    val parallaxShiftPx = with(density) { 42.dp.toPx() }

                    // 1:1 thumb-tracking horizontal swipe detector for left (Chats) & right (Brain) drawers
                    val horizontalDrawerGesture = Modifier.pointerInput(
                        showOnboarding,
                        activeSheet != null,
                        leftDrawerWidthPx,
                        rightDrawerWidthPx,
                    ) {
                        if (showOnboarding || activeSheet != null) return@pointerInput
                        val slop = viewConfiguration.touchSlop
                        val flickVx = 560.dp.toPx()
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                            val vt = VelocityTracker()
                            vt.addPosition(down.uptimeMillis, down.position)
                            var totalDx = 0f
                            var totalDy = 0f
                            // 0 = undecided, -1 = tracking left drawer, +1 = tracking right drawer, 2 = rejected (vertical)
                            var mode = 0
                            val startLeft = leftDrawerProgress.value
                            val startRight = rightDrawerProgress.value

                            while (true) {
                                val event = awaitPointerEvent(pass = PointerEventPass.Initial)
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                if (!change.pressed) {
                                    val vx = vt.calculateVelocity().x
                                    if (mode == -1) {
                                        val wasOpen = startLeft >= 0.5f
                                        val target = if (wasOpen) {
                                            if (leftDrawerProgress.value < 0.78f || vx < -flickVx) 0f else 1f
                                        } else {
                                            if (leftDrawerProgress.value > 0.22f || vx > flickVx) 1f else 0f
                                        }
                                        if ((target > 0.5f) != wasOpen) AatoHaptics.softTick(view)
                                        scope.launch { leftDrawerProgress.animateTo(target, AatoMotion.DrawerSpringFloat) }
                                    } else if (mode == 1) {
                                        val wasOpen = startRight >= 0.5f
                                        val target = if (wasOpen) {
                                            if (rightDrawerProgress.value < 0.78f || vx > flickVx) 0f else 1f
                                        } else {
                                            if (rightDrawerProgress.value > 0.22f || vx < -flickVx) 1f else 0f
                                        }
                                        if ((target > 0.5f) != wasOpen) AatoHaptics.softTick(view)
                                        scope.launch { rightDrawerProgress.animateTo(target, AatoMotion.DrawerSpringFloat) }
                                    }
                                    break
                                }
                                val delta = change.position - change.previousPosition
                                totalDx += delta.x
                                totalDy += delta.y
                                vt.addPosition(change.uptimeMillis, change.position)

                                if (mode == 0) {
                                    if (abs(totalDy) > slop && abs(totalDy) > abs(totalDx) * 1.15f) {
                                        mode = 2
                                        break
                                    }
                                    if (abs(totalDx) > slop && abs(totalDx) > abs(totalDy) * 1.35f) {
                                        mode = when {
                                            startLeft > 0.01f -> -1
                                            startRight > 0.01f -> 1
                                            totalDx > 0f -> -1 // Swipe right -> pull Chats in from LEFT edge
                                            else -> 1          // Swipe left  -> pull Brain in from RIGHT edge
                                        }
                                        focusManager.clearFocus()
                                    }
                                }

                                if (mode == -1) {
                                    change.consume()
                                    val next = (startLeft + totalDx / leftDrawerWidthPx).coerceIn(0f, 1f)
                                    scope.launch { leftDrawerProgress.snapTo(next) }
                                } else if (mode == 1) {
                                    change.consume()
                                    val next = (startRight - totalDx / rightDrawerWidthPx).coerceIn(0f, 1f)
                                    scope.launch { rightDrawerProgress.snapTo(next) }
                                }
                            }
                        }
                    }

                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .then(horizontalDrawerGesture),
                    ) {
                        // Main content surface with Haze source capture + physical horizontal parallax & sheet depth recession
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .hazeSource(state = rootHazeState)
                                .graphicsLayer {
                                    val scale = lerp(1f, 0.968f, sheetProgress)
                                    scaleX = scale
                                    scaleY = scale
                                    translationX = (leftDrawerProgress.value - rightDrawerProgress.value) * parallaxShiftPx
                                    val corner = lerp(0.dp, 24.dp, sheetProgress)
                                    if (sheetProgress > 0.005f) {
                                        shape = ContinuousRoundedRectangle(corner)
                                        clip = true
                                    }
                                }
                                .background(AatoColors.Canvas),
                        ) {
                            AnimatedContent(
                                targetState = showOnboarding,
                                transitionSpec = {
                                    (fadeIn(tween(durationMillis = 280, easing = AatoMotion.BoneEase)) +
                                        scaleIn(
                                            initialScale = 0.985f,
                                            animationSpec = tween(durationMillis = 280, easing = AatoMotion.BoneEase),
                                        ))
                                        .togetherWith(
                                            fadeOut(tween(durationMillis = 200, easing = AatoMotion.BoneEase)),
                                        )
                                },
                                label = "root_onboarding_gate",
                                modifier = Modifier.fillMaxSize(),
                            ) { onboarding ->
                                if (onboarding) {
                                    OnboardingScreen(
                                        isReplay = replayOnboarding,
                                        onComplete = {
                                            replayOnboarding = false
                                            app.prefs.onboardingCompleted = true
                                        },
                                        onRunDemoPrompt = { demoPrompt ->
                                            replayOnboarding = false
                                            app.prefs.onboardingCompleted = true
                                            dispatchPrompt(demoPrompt)
                                        },
                                        onRequestNotifPermission = {
                                            requestNotificationPermission()
                                        },
                                    )
                                } else {
                                    StreamScreen(
                                        onSendPrompt = { prompt, approveNext, imageBase64 ->
                                            dispatchPrompt(prompt, approveNext, imageBase64)
                                        },
                                        onStopRun = {
                                            AatoAgentService.stopActiveRun(this@MainActivity)
                                        },
                                        onNewChat = {
                                            app.chats.createChat(select = true)
                                        },
                                        onOpenChats = {
                                            AatoHaptics.tick(view)
                                            openLeftDrawer()
                                        },
                                        onOpenModelPicker = {
                                            AatoHaptics.tick(view)
                                            closeAllDrawers()
                                            sheetStack = listOf("models")
                                        },
                                        onOpenMemory = { initialTab ->
                                            AatoHaptics.tick(view)
                                            openRightDrawer(initialTab)
                                        },
                                        onOpenSettings = {
                                            AatoHaptics.tick(view)
                                            closeAllDrawers()
                                            sheetStack = listOf("settings")
                                        },
                                    )
                                }
                            }
                        }

                        // Unified dim scrim behind active horizontal drawer
                        if (drawerScrimProgress > 0.005f) {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .background(AatoColors.Scrim.copy(alpha = AatoColors.Scrim.alpha * drawerScrimProgress))
                                    .clickable(
                                        indication = null,
                                        interactionSource = remember { MutableInteractionSource() },
                                    ) {
                                        closeAllDrawers()
                                    },
                            )
                        }

                        // LEFT SIDE DRAWER: Chats & Triage (slides in physically from LEFT when swiping right)
                        if (leftDrawerProgress.value > 0.004f) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.CenterStart)
                                    .width(leftDrawerWidthDp)
                                    .fillMaxHeight()
                                    .offset {
                                        val x = -((1f - leftDrawerProgress.value) * leftDrawerWidthPx).roundToInt()
                                        IntOffset(x, 0)
                                    }
                                    .aatoGlassSurface(
                                        hazeState = rootHazeState,
                                        shape = AatoShapes.LeftDrawer,
                                        tintColor = AatoColors.Sheet.copy(alpha = if (AatoColors.IsDark) 0.90f else 0.94f),
                                        border = AatoColors.SheetRim,
                                        blurRadius = 28.dp,
                                    )
                                    .statusBarsPadding()
                                    .navigationBarsPadding()
                                    .imePadding()
                                    .clickable(
                                        indication = null,
                                        interactionSource = remember { MutableInteractionSource() },
                                    ) {},
                            ) {
                                ChatsSheet(
                                    onDismiss = { closeLeftDrawer() },
                                    onOpenMemory = {
                                        AatoHaptics.tick(view)
                                        openRightDrawer("brain")
                                    },
                                    onOpenSettings = {
                                        AatoHaptics.tick(view)
                                        closeLeftDrawer()
                                        sheetStack = listOf("settings")
                                    },
                                    onAskChoice = { chatId, choice, approve ->
                                        AatoHaptics.confirm(view)
                                        closeLeftDrawer()
                                        app.chats.selectChat(chatId)
                                        dispatchPrompt(choice, approveNext = approve, targetChatId = chatId)
                                    },
                                )
                            }
                        }

                        // RIGHT SIDE DRAWER: Brain / Memory / Routines / Alerts (slides in physically from RIGHT when swiping left)
                        if (rightDrawerProgress.value > 0.004f) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.CenterEnd)
                                    .width(rightDrawerWidthDp)
                                    .fillMaxHeight()
                                    .offset {
                                        val x = ((1f - rightDrawerProgress.value) * rightDrawerWidthPx).roundToInt()
                                        IntOffset(x, 0)
                                    }
                                    .aatoGlassSurface(
                                        hazeState = rootHazeState,
                                        shape = AatoShapes.RightDrawer,
                                        tintColor = AatoColors.Sheet.copy(alpha = if (AatoColors.IsDark) 0.90f else 0.94f),
                                        border = AatoColors.SheetRim,
                                        blurRadius = 28.dp,
                                    )
                                    .statusBarsPadding()
                                    .navigationBarsPadding()
                                    .imePadding()
                                    .clickable(
                                        indication = null,
                                        interactionSource = remember { MutableInteractionSource() },
                                    ) {},
                            ) {
                                MemorySheet(
                                    initialTab = brainInitialTab,
                                    canGoBack = false,
                                    onBack = { closeRightDrawer() },
                                    onDismiss = { closeRightDrawer() },
                                    onAskAato = { prompt ->
                                        closeRightDrawer()
                                        dispatchPrompt(prompt)
                                    },
                                )
                            }
                        }

                        // Scrim behind vertical modal sheets (Models / Settings / MCP)
                        AnimatedVisibility(
                            visible = activeSheet != null,
                            enter = fadeIn(tween(durationMillis = 200, easing = AatoMotion.BoneEase)),
                            exit = fadeOut(tween(durationMillis = 180, easing = AatoMotion.BoneEase)),
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .background(AatoColors.Scrim.copy(alpha = AatoColors.Scrim.alpha * sheetProgress))
                                    .clickable(
                                        indication = null,
                                        interactionSource = remember { MutableInteractionSource() },
                                    ) {
                                        sheetStack = emptyList()
                                    },
                            )
                        }

                        // Adaptive height for vertical bottom sheets (0.64f for models, 0.86f for settings/mcp)
                        val targetHeightFraction = if (displayedSheet == "models") 0.64f else 0.86f
                        val animatedHeightFraction by animateFloatAsState(
                            targetValue = targetHeightFraction,
                            animationSpec = AatoMotion.BoneSpringFloat,
                            label = "sheet_height_fraction",
                        )

                        // Expressive G2 Squircle Bottom Sheet Host (Model Picker, Settings, Remote MCP)
                        AnimatedVisibility(
                            visible = activeSheet != null,
                            enter = slideInVertically(
                                animationSpec = AatoMotion.BoneSpringOffset,
                                initialOffsetY = { it },
                            ),
                            exit = slideOutVertically(
                                animationSpec = AatoMotion.BoneSpringOffset,
                                targetOffsetY = { it },
                            ),
                            modifier = Modifier.align(Alignment.BottomCenter),
                        ) {
                            var armedDismiss by remember { mutableStateOf(false) }
                            val handleWidth by animateDpAsState(
                                targetValue = if (armedDismiss) 48.dp else 36.dp,
                                animationSpec = spring(dampingRatio = 0.78f, stiffness = 520f),
                                label = "sheet_handle_width",
                            )
                            val handleColor by animateColorAsState(
                                targetValue = if (armedDismiss) AatoColors.Ink.copy(alpha = 0.78f) else AatoColors.Handle,
                                animationSpec = tween(durationMillis = AatoMotion.FAST_MS),
                                label = "sheet_handle_color",
                            )

                            val sheetDragModifier = Modifier.pointerInput(dismissThresholdPx, flickVelocityThresholdPx) {
                                val velocityTracker = VelocityTracker()
                                detectVerticalDragGestures(
                                    onDragStart = {
                                        armedDismiss = false
                                        velocityTracker.resetTracking()
                                    },
                                    onVerticalDrag = { change, dragAmount ->
                                        change.consume()
                                        velocityTracker.addPosition(change.uptimeMillis, change.position)
                                        val current = dragOffsetY.value
                                        val next = if (current + dragAmount < 0f) {
                                            (current + dragAmount * 0.14f).coerceAtLeast(-rubberBandLimitPx)
                                        } else {
                                            current + dragAmount
                                        }
                                        scope.launch { dragOffsetY.snapTo(next) }
                                        val nowArmed = next >= dismissThresholdPx
                                        if (nowArmed != armedDismiss) {
                                            armedDismiss = nowArmed
                                            if (armedDismiss) AatoHaptics.thresholdActivate(view)
                                            else AatoHaptics.thresholdDeactivate(view)
                                        }
                                    },
                                    onDragEnd = {
                                        val vy = velocityTracker.calculateVelocity().y
                                        armedDismiss = false
                                        if (dragOffsetY.value >= dismissThresholdPx || vy > flickVelocityThresholdPx) {
                                            sheetStack = emptyList()
                                        } else {
                                            scope.launch {
                                                dragOffsetY.animateTo(0f, AatoMotion.BoneSpringFloat)
                                            }
                                        }
                                    },
                                    onDragCancel = {
                                        armedDismiss = false
                                        scope.launch {
                                            dragOffsetY.animateTo(0f, AatoMotion.BoneSpringFloat)
                                        }
                                    },
                                )
                            }

                            val sheetNestedScroll = remember(dismissThresholdPx, flickVelocityThresholdPx) {
                                object : NestedScrollConnection {
                                    override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                                        if (source == NestedScrollSource.UserInput && available.y < 0f && dragOffsetY.value > 0f) {
                                            val current = dragOffsetY.value
                                            val next = (current + available.y).coerceAtLeast(0f)
                                            val consumedY = next - current
                                            scope.launch { dragOffsetY.snapTo(next) }
                                            val nowArmed = next >= dismissThresholdPx
                                            if (nowArmed != armedDismiss) {
                                                armedDismiss = nowArmed
                                                if (armedDismiss) AatoHaptics.thresholdActivate(view)
                                                else AatoHaptics.thresholdDeactivate(view)
                                            }
                                            return Offset(0f, consumedY)
                                        }
                                        return Offset.Zero
                                    }

                                    override fun onPostScroll(
                                        consumed: Offset,
                                        available: Offset,
                                        source: NestedScrollSource,
                                    ): Offset {
                                        if (source == NestedScrollSource.UserInput && available.y > 0f) {
                                            val next = dragOffsetY.value + available.y
                                            scope.launch { dragOffsetY.snapTo(next) }
                                            val nowArmed = next >= dismissThresholdPx
                                            if (nowArmed != armedDismiss) {
                                                armedDismiss = nowArmed
                                                if (armedDismiss) AatoHaptics.thresholdActivate(view)
                                                else AatoHaptics.thresholdDeactivate(view)
                                            }
                                            return Offset(0f, available.y)
                                        }
                                        return Offset.Zero
                                    }

                                    override suspend fun onPreFling(available: Velocity): Velocity {
                                        if (dragOffsetY.value > 0f) {
                                            val shouldDismiss = dragOffsetY.value >= dismissThresholdPx || available.y > flickVelocityThresholdPx
                                            armedDismiss = false
                                            if (shouldDismiss) {
                                                sheetStack = emptyList()
                                            } else {
                                                dragOffsetY.animateTo(0f, AatoMotion.BoneSpringFloat)
                                            }
                                            return available
                                        }
                                        return Velocity.Zero
                                    }
                                }
                            }

                            // Swipe-right on pushed subpages (e.g. MCP -> Settings) pops back cleanly
                            val sheetBackSwipe = Modifier.pointerInput(sheetStack.size) {
                                if (sheetStack.size <= 1) return@pointerInput
                                val swipePx = 56.dp.toPx()
                                val flickVx = 650.dp.toPx()
                                val slop = viewConfiguration.touchSlop
                                awaitEachGesture {
                                    val down = awaitFirstDown(requireUnconsumed = false)
                                    val vt = VelocityTracker()
                                    vt.addPosition(down.uptimeMillis, down.position)
                                    var dx = 0f
                                    var dy = 0f
                                    while (true) {
                                        val event = awaitPointerEvent()
                                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                        if (!change.pressed) {
                                            val vx = vt.calculateVelocity().x
                                            if (abs(dx) > abs(dy) * 1.25f && (dx > swipePx || (dx > slop && vx > flickVx))) {
                                                AatoHaptics.tick(view)
                                                sheetStack = sheetStack.dropLast(1)
                                            }
                                            break
                                        }
                                        if (change.isConsumed) break
                                        val delta = change.position - change.previousPosition
                                        dx += delta.x
                                        dy += delta.y
                                        vt.addPosition(change.uptimeMillis, change.position)
                                    }
                                }
                            }

                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .fillMaxHeight(animatedHeightFraction)
                                    .offset { IntOffset(0, dragOffsetY.value.roundToInt()) }
                                    .aatoGlassSurface(
                                        hazeState = rootHazeState,
                                        shape = AatoShapes.BottomSheet,
                                        tintColor = AatoColors.Sheet.copy(alpha = if (AatoColors.IsDark) 0.93f else 0.96f),
                                        border = Color.Transparent,
                                        blurRadius = 26.dp,
                                    )
                                    .boneSheetTopRim(cornerRadius = 30.dp)
                                    .navigationBarsPadding()
                                    .imePadding()
                                    .nestedScroll(sheetNestedScroll)
                                    .then(sheetDragModifier)
                                    .then(sheetBackSwipe)
                                    .clickable(
                                        indication = null,
                                        interactionSource = remember { MutableInteractionSource() },
                                    ) {},
                            ) {
                                // Tactile top drag handle
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(top = 12.dp, bottom = 8.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .width(handleWidth)
                                            .height(4.dp)
                                            .clip(CircleShape)
                                            .background(handleColor),
                                    )
                                }

                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .fillMaxWidth(),
                                ) {
                                    AnimatedContent(
                                        targetState = displayedSheet,
                                        transitionSpec = {
                                            val dur = if (navigatingForward) AatoMotion.PAGE_PUSH_MS else AatoMotion.PAGE_POP_MS
                                            val spec = tween<IntOffset>(durationMillis = dur, easing = AatoMotion.BoneEase)
                                            slideInHorizontally(spec) { if (navigatingForward) it else -it }
                                                .togetherWith(slideOutHorizontally(spec) { if (navigatingForward) -it else it })
                                        },
                                        label = "continuous_sheet_content",
                                        modifier = Modifier.fillMaxSize(),
                                    ) { page ->
                                        when (page) {
                                            "models" -> ModelPickerSheet(
                                                onDismiss = {
                                                    sheetStack = if (sheetStack.size > 1) sheetStack.dropLast(1) else emptyList()
                                                },
                                                canGoBack = sheetStack.size > 1,
                                                onBack = {
                                                    AatoHaptics.tick(view)
                                                    sheetStack = sheetStack.dropLast(1)
                                                },
                                            )

                                            "mcp" -> McpServerSheet(
                                                canGoBack = sheetStack.size > 1,
                                                onBack = {
                                                    AatoHaptics.tick(view)
                                                    sheetStack = sheetStack.dropLast(1)
                                                },
                                                onDismiss = { sheetStack = emptyList() },
                                            )

                                            "banking" -> BankingSafetySheet(
                                                canGoBack = sheetStack.size > 1,
                                                onBack = {
                                                    AatoHaptics.tick(view)
                                                    sheetStack = sheetStack.dropLast(1)
                                                },
                                                onDismiss = { sheetStack = emptyList() },
                                            )

                                            "voice" -> VoiceAsrSheet(
                                                canGoBack = sheetStack.size > 1,
                                                onBack = {
                                                    AatoHaptics.tick(view)
                                                    sheetStack = sheetStack.dropLast(1)
                                                },
                                                onDismiss = { sheetStack = emptyList() },
                                            )

                                            else -> SettingsSheet(
                                                onDismiss = { sheetStack = emptyList() },
                                                onOpenMemory = {
                                                    AatoHaptics.tick(view)
                                                    sheetStack = emptyList()
                                                    openRightDrawer("brain")
                                                },
                                                onOpenModelPicker = {
                                                    AatoHaptics.tick(view)
                                                    sheetStack = sheetStack + "models"
                                                },
                                                onOpenMcp = {
                                                    AatoHaptics.tick(view)
                                                    sheetStack = sheetStack + "mcp"
                                                },
                                                onOpenBanking = {
                                                    AatoHaptics.tick(view)
                                                    sheetStack = sheetStack + "banking"
                                                },
                                                onOpenVoiceAsr = {
                                                    AatoHaptics.tick(view)
                                                    sheetStack = sheetStack + "voice"
                                                },
                                                onReplayOnboarding = {
                                                    AatoHaptics.tick(view)
                                                    sheetStack = emptyList()
                                                    replayOnboarding = true
                                                },
                                            )
                                        }
                                    }

                                    // Top transparent grab zone over sheet header title area
                                    Box(
                                        modifier = Modifier
                                            .align(Alignment.TopCenter)
                                            .fillMaxWidth()
                                            .padding(start = 68.dp, end = 108.dp)
                                            .height(44.dp)
                                            .then(sheetDragModifier),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
