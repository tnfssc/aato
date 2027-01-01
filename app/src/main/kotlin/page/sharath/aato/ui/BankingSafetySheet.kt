package page.sharath.aato.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import page.sharath.aato.AatoApp
import page.sharath.aato.core.BankingAppMatcher
import page.sharath.aato.service.AatoAccessibilityService
import page.sharath.aato.service.AatoControlManager
import page.sharath.aato.service.AatoNotificationListener
import page.sharath.aato.service.BankingDiagnostics
import page.sharath.aato.service.ShizukuControlClient
import page.sharath.aato.service.ShizukuGrantHelper
import page.sharath.aato.ui.theme.AatoColors
import page.sharath.aato.ui.theme.AatoTypography
import java.util.Locale

private enum class ControlModeChoice {
    SHIZUKU_NO_A11Y,
    ON_DEMAND_A11Y,
    STANDARD_A11Y,
}

private data class InstalledAppEntry(
    val packageName: String,
    val label: String,
    val builtInMatch: Boolean,
)

/**
 * Clean, calm Control & Banking sheet:
 * 1. Live status hero card (1 clear status + 1 clear action)
 * 2. Single 3-option Control Mode selector (mutually exclusive — no duplicate buttons)
 * 3. Collapsible "Device check & advanced" drawer (preflight diagnostics, protected apps, toggles)
 */
@Composable
fun BankingSafetySheet(
    canGoBack: Boolean = true,
    onBack: () -> Unit = {},
    @Suppress("UNUSED_PARAMETER") onDismiss: () -> Unit = {},
) {
    val ctx = LocalContext.current
    val view = LocalView.current
    val focusManager = LocalFocusManager.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val app = AatoApp.instance
    val scrollState = rememberScrollState()

    val prefsVersion by app.prefs.version.collectAsState()
    val a11yConnected by AatoAccessibilityService.connected.collectAsState()
    val notifConnected by AatoNotificationListener.connected.collectAsState()
    val liveState by app.liveState.collectAsState()

    var hasSecureSettings by remember { mutableStateOf(AatoControlManager.hasSecureSettingsPermission(ctx)) }
    var notificationsAllowed by remember {
        mutableStateOf(
            NotificationManagerCompat.from(ctx).areNotificationsEnabled() &&
                (Build.VERSION.SDK_INT < 33 ||
                    ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) ==
                    PackageManager.PERMISSION_GRANTED),
        )
    }
    val notifPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        notificationsAllowed = granted && NotificationManagerCompat.from(ctx).areNotificationsEnabled()
    }
    val ensureNotifications: () -> Unit = {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    var shizukuStatus by remember { mutableStateOf(ShizukuGrantHelper.status(ctx)) }
    var shizukuBusy by remember { mutableStateOf(false) }
    var feedback by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    var diagRefreshTick by remember { mutableIntStateOf(0) }
    var copiedCmd by remember { mutableStateOf(false) }
    var showAdvanced by remember { mutableStateOf(false) }
    var appQuery by remember { mutableStateOf("") }
    var showAllApps by remember { mutableStateOf(false) }
    var installedApps by remember { mutableStateOf<List<InstalledAppEntry>>(emptyList()) }

    val shizukuEnabled = remember(prefsVersion) { app.prefs.shizukuControlEnabled }
    val onDemandEnabled = remember(prefsVersion) { app.prefs.onDemandControlEnabled }
    val hideOverlay = remember(prefsVersion) { app.prefs.hideOverlayInBankingApps }
    val autoPause = remember(prefsVersion) { app.prefs.autoPauseForBankingApps }
    val deepShield = remember(prefsVersion) { app.prefs.deepBankingShieldEnabled }
    val pauseNotifs = remember(prefsVersion) { app.prefs.pauseNotificationsInBankingSafe }
    val pausedByUser = remember(prefsVersion) { app.prefs.bankingPausedByUser }
    val extraPackages = remember(prefsVersion) { app.prefs.bankingExtraPackages }
    val excludedPackages = remember(prefsVersion) { app.prefs.bankingExcludedPackages }

    val adbCommand = remember(ctx.packageName) { AatoControlManager.adbGrantCommand(ctx) }
    val diagReport = remember(a11yConnected, notifConnected, prefsVersion, diagRefreshTick) {
        BankingDiagnostics.scan(ctx)
    }

    // Track which radio option is currently expanded/selected in the picker
    var selectedMode by remember(shizukuEnabled, onDemandEnabled, hasSecureSettings) {
        mutableStateOf(
            when {
                shizukuEnabled -> ControlModeChoice.SHIZUKU_NO_A11Y
                onDemandEnabled && hasSecureSettings -> ControlModeChoice.ON_DEMAND_A11Y
                else -> ControlModeChoice.STANDARD_A11Y
            },
        )
    }

    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasSecureSettings = AatoControlManager.hasSecureSettingsPermission(ctx)
                notificationsAllowed = NotificationManagerCompat.from(ctx).areNotificationsEnabled() &&
                    (Build.VERSION.SDK_INT < 33 ||
                        ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) ==
                        PackageManager.PERMISSION_GRANTED)
                shizukuStatus = ShizukuGrantHelper.status(ctx)
                diagRefreshTick++
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    LaunchedEffect(copiedCmd) {
        if (copiedCmd) {
            delay(1800L)
            copiedCmd = false
        }
    }

    LaunchedEffect(showAdvanced) {
        if (!showAdvanced || installedApps.isNotEmpty()) return@LaunchedEffect
        installedApps = withContext(Dispatchers.IO) {
            runCatching {
                val pm = ctx.packageManager
                val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                pm.queryIntentActivities(launcherIntent, 0)
                    .mapNotNull { ri ->
                        val pkg = ri.activityInfo?.packageName?.trim().orEmpty()
                        if (pkg.isEmpty() || pkg == ctx.packageName) return@mapNotNull null
                        val lbl = ri.loadLabel(pm).toString().trim().ifBlank { pkg }
                        InstalledAppEntry(
                            packageName = pkg,
                            label = lbl,
                            builtInMatch = BankingAppMatcher.isBuiltInMatch(pkg, lbl),
                        )
                    }
                    .distinctBy { it.packageName }
                    .sortedWith(
                        compareByDescending<InstalledAppEntry> { it.builtInMatch }
                            .thenBy { it.label.lowercase(Locale.ROOT) },
                    )
            }.getOrDefault(emptyList())
        }
    }

    val shizukuRunning = shizukuStatus == ShizukuGrantHelper.Status.READY
    val shizukuReady = shizukuEnabled && shizukuRunning && ShizukuGrantHelper.hasShizukuPermission()
    val onDemandActive = !shizukuEnabled && onDemandEnabled && hasSecureSettings
    val a11yCompVisible = remember(a11yConnected, prefsVersion, diagRefreshTick) {
        AatoControlManager.isAccessibilityComponentEnabled(ctx)
    }
    val bankingSafeNow = !a11yConnected && (!deepShield || !a11yCompVisible)

    val openShizukuOrHint: () -> Unit = {
        val launch = ctx.packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
        if (launch != null) {
            ctx.startActivity(launch)
        } else {
            feedback = false to "Install Shizuku from Play Store or GitHub first, then start it."
        }
    }

    val activateShizukuNoA11y: () -> Unit = {
        shizukuStatus = ShizukuGrantHelper.status(ctx)
        if (shizukuStatus == ShizukuGrantHelper.Status.READY) {
            shizukuBusy = true
            feedback = null
            ShizukuGrantHelper.enableZeroAccessibilityMode(ctx) { ok, msg ->
                shizukuBusy = false
                feedback = ok to msg
                hasSecureSettings = AatoControlManager.hasSecureSettingsPermission(ctx)
                if (ok) {
                    selectedMode = ControlModeChoice.SHIZUKU_NO_A11Y
                    AatoHaptics.confirm(view)
                } else {
                    AatoHaptics.reject(view)
                }
                diagRefreshTick++
            }
        } else {
            openShizukuOrHint()
        }
    }

    val statusDotColor by animateColorAsState(
        targetValue = when {
            shizukuReady && bankingSafeNow -> AatoColors.Emerald
            onDemandActive && !a11yConnected -> AatoColors.Emerald
            bankingSafeNow && pausedByUser -> AatoColors.Emerald
            liveState.running -> AatoColors.Primary
            else -> AatoColors.Amber
        },
        animationSpec = tween(AatoMotion.FAST_MS),
        label = "banking_status_dot",
    )

    val statusTitle = when {
        shizukuReady && bankingSafeNow -> "Safe for banking & UPI"
        shizukuEnabled && !shizukuReady -> "Start Shizuku to use Aato"
        onDemandActive && !a11yConnected -> "Auto-off when idle · Safe"
        onDemandActive && a11yConnected -> "Active for current task"
        bankingSafeNow && pausedByUser -> "Paused for banking"
        a11yConnected -> "Accessibility is always on"
        else -> "Screen Control is off"
    }

    val statusSubtitle = when {
        shizukuReady && bankingSafeNow ->
            if (diagReport.gpayIndiaInstalled) {
                "Running via Shizuku with Accessibility permanently off. Reboot once if GPay previously asked to restart."
            } else {
                "Running via Shizuku with Accessibility permanently off & hidden."
            }
        shizukuEnabled && !shizukuReady ->
            "Accessibility stays off & hidden. Open Shizuku and tap Start after a reboot."
        onDemandActive && !a11yConnected ->
            "Accessibility turns on only during tasks and hides automatically when done."
        onDemandActive && a11yConnected ->
            "Accessibility will turn off and hide automatically as soon as this task finishes."
        bankingSafeNow && pausedByUser ->
            "Accessibility is off & hidden. Tap Resume when you're done banking."
        a11yConnected ->
            if (diagReport.gpayIndiaInstalled) {
                "Google Pay India blocks UPI payments while Accessibility is on. Switch to No Accessibility below."
            } else {
                "Strict banking apps may block launch while Accessibility is on."
            }
        else ->
            "Pick a control mode below to let Aato navigate apps for you."
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(scrollState)
            .padding(horizontal = 20.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        // Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (canGoBack) {
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .boneSurface(
                            shape = CircleShape,
                            background = AatoColors.Surface,
                            border = AatoColors.SurfaceBorder,
                        )
                        .aatoPress(pressedScale = 0.90f, haptic = true, onClick = onBack)
                        .testTag("aato_banking_back"),
                    contentAlignment = Alignment.Center,
                ) {
                    ChevronIcon(direction = "left", color = AatoColors.Ink, size = 15.dp)
                }
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Control & Banking",
                    style = AatoTypography.titleLarge,
                    color = AatoColors.Ink,
                )
                Text(
                    text = "Choose how Aato controls your phone",
                    style = AatoTypography.bodySmall,
                    color = AatoColors.SubInk,
                )
            }
        }

        // 1. Live Status Hero Card (1 clear status + at most 1 contextual action)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .boneSurface(
                    shape = RoundedCornerShape(20.dp),
                    background = AatoColors.Surface,
                    border = if (shizukuReady || (onDemandActive && !a11yConnected) || (bankingSafeNow && pausedByUser)) {
                        AatoColors.EmeraldStroke
                    } else {
                        AatoColors.SurfaceBorder
                    },
                )
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                AatoPulsingDot(
                    color = statusDotColor,
                    pulsing = liveState.running,
                    size = 8.dp,
                )
                Text(
                    text = statusTitle,
                    style = AatoTypography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = AatoColors.Ink,
                    modifier = Modifier.weight(1f),
                )
            }
            Text(
                text = statusSubtitle,
                style = AatoTypography.bodySmall.copy(lineHeight = 18.sp),
                color = AatoColors.SubInk,
            )

            // Single contextual hero action (only shown when action is actually needed)
            val heroAction: Pair<String, () -> Unit>? = when {
                shizukuEnabled && !shizukuReady ->
                    (if (shizukuRunning) "Reconnect Shizuku" else "Open Shizuku") to activateShizukuNoA11y
                a11yConnected ->
                    "Pause for banking" to {
                        AatoHaptics.confirm(view)
                        ensureNotifications()
                        AatoControlManager.pauseForBanking(ctx)
                        diagRefreshTick++
                    }
                pausedByUser && !shizukuEnabled ->
                    (if (hasSecureSettings) "Resume Aato" else "Re-enable Accessibility") to {
                        AatoHaptics.tick(view)
                        AatoControlManager.resumeControl(ctx)
                        diagRefreshTick++
                    }
                else -> null
            }

            if (heroAction != null) {
                val isPrimary = !pausedByUser || (shizukuEnabled && !shizukuReady)
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(44.dp)
                        .testTag("aato_banking_pause_toggle")
                        .boneSurface(
                            shape = RoundedCornerShape(14.dp),
                            background = if (isPrimary) AatoColors.Primary else AatoColors.SurfaceRaised,
                            border = if (isPrimary) AatoColors.Primary else AatoColors.SurfaceBorder,
                        )
                        .aatoPress(enabled = !shizukuBusy, pressedScale = 0.97f, haptic = true) {
                            heroAction.second()
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = if (shizukuBusy) "Connecting…" else heroAction.first,
                        style = AatoTypography.labelLarge.copy(
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.SemiBold,
                        ),
                        color = if (isPrimary) AatoColors.OnPrimary else AatoColors.Ink,
                    )
                }
            }
        }

        // 2. Single 3-option Control Mode Selector
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            BankingSectionLabel("CONTROL MODE")
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("aato_zero_a11y_shizuku_card")
                    .boneSurface(
                        shape = RoundedCornerShape(20.dp),
                        background = AatoColors.Surface,
                        border = AatoColors.SurfaceBorder,
                    ),
            ) {
                // Option 1: No Accessibility (Shizuku)
                ModeOptionRow(
                    title = "No Accessibility (Shizuku)",
                    subtitle = "Never turns on Accessibility. Best for Google Pay India & strict banks.",
                    badge = if (shizukuReady) "Active" else if (diagReport.gpayIndiaInstalled || shizukuRunning) "Best for UPI" else null,
                    badgePositive = shizukuReady,
                    selected = selectedMode == ControlModeChoice.SHIZUKU_NO_A11Y,
                    onClick = {
                        AatoHaptics.tick(view)
                        selectedMode = ControlModeChoice.SHIZUKU_NO_A11Y
                        feedback = null
                        if (!shizukuEnabled && shizukuRunning && ShizukuGrantHelper.hasShizukuPermission()) {
                            activateShizukuNoA11y()
                        }
                    },
                )
                AnimatedVisibility(
                    visible = selectedMode == ControlModeChoice.SHIZUKU_NO_A11Y && !shizukuReady,
                    enter = fadeIn(tween(AatoMotion.FAST_MS)) + expandVertically(),
                    exit = fadeOut(tween(AatoMotion.FAST_MS)) + shrinkVertically(),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 44.dp, end = 14.dp, bottom = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = if (shizukuRunning) {
                                "Shizuku is running. Tap Connect to switch — Accessibility will stay off."
                            } else {
                                "1. Open Shizuku and tap Start\n2. Return here and tap Connect"
                            },
                            style = AatoTypography.bodySmall.copy(fontSize = 12.sp, lineHeight = 17.sp),
                            color = AatoColors.SubInk,
                        )
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(42.dp)
                                .testTag("aato_btn_enable_zero_a11y")
                                .boneSurface(
                                    shape = RoundedCornerShape(12.dp),
                                    background = if (shizukuRunning) AatoColors.Primary else AatoColors.SurfaceRaised,
                                    border = if (shizukuRunning) AatoColors.Primary else AatoColors.SurfaceBorder,
                                )
                                .aatoPress(enabled = !shizukuBusy, pressedScale = 0.97f, haptic = true) {
                                    activateShizukuNoA11y()
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = when {
                                    shizukuBusy -> "Connecting Shizuku…"
                                    shizukuRunning -> "Connect Shizuku"
                                    shizukuStatus == ShizukuGrantHelper.Status.INSTALLED_NOT_RUNNING -> "Open Shizuku"
                                    else -> "Install Shizuku first"
                                },
                                style = AatoTypography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = if (shizukuRunning) AatoColors.OnPrimary else AatoColors.Ink,
                            )
                        }
                    }
                }

                AatoHairlineDivider(startInset = 44.dp)

                // Option 2: Auto-off when idle (On-Demand via WRITE_SECURE_SETTINGS)
                ModeOptionRow(
                    title = "Auto-off when idle",
                    subtitle = "Turns Accessibility on only during a task. Works after reboots without Shizuku.",
                    badge = if (onDemandActive) "Active" else null,
                    badgePositive = onDemandActive,
                    selected = selectedMode == ControlModeChoice.ON_DEMAND_A11Y,
                    onClick = {
                        AatoHaptics.tick(view)
                        selectedMode = ControlModeChoice.ON_DEMAND_A11Y
                        feedback = null
                        if (hasSecureSettings) {
                            app.prefs.shizukuControlEnabled = false
                            ShizukuControlClient.unbindAndStop()
                            app.prefs.onDemandControlEnabled = true
                            AatoControlManager.releaseAfterRunIfIdle(ctx)
                            diagRefreshTick++
                        }
                    },
                    modifier = Modifier.testTag("aato_toggle_on_demand_control"),
                )
                AnimatedVisibility(
                    visible = selectedMode == ControlModeChoice.ON_DEMAND_A11Y && !hasSecureSettings,
                    enter = fadeIn(tween(AatoMotion.FAST_MS)) + expandVertically(),
                    exit = fadeOut(tween(AatoMotion.FAST_MS)) + shrinkVertically(),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 44.dp, end = 14.dp, bottom = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = "One-time permission grant (persists across reboots — turn debugging off afterward):",
                            style = AatoTypography.bodySmall.copy(fontSize = 12.sp, lineHeight = 17.sp),
                            color = AatoColors.SubInk,
                        )
                        if (shizukuRunning) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(40.dp)
                                    .testTag("aato_btn_shizuku_grant")
                                    .boneSurface(
                                        shape = RoundedCornerShape(12.dp),
                                        background = AatoColors.Primary,
                                        border = AatoColors.Primary,
                                    )
                                    .aatoPress(enabled = !shizukuBusy, pressedScale = 0.97f, haptic = true) {
                                        shizukuBusy = true
                                        feedback = null
                                        ShizukuGrantHelper.requestAndGrantWriteSecureSettings(ctx) { ok, msg ->
                                            shizukuBusy = false
                                            feedback = ok to msg
                                            hasSecureSettings = AatoControlManager.hasSecureSettingsPermission(ctx)
                                            if (ok && hasSecureSettings) {
                                                AatoHaptics.confirm(view)
                                                app.prefs.shizukuControlEnabled = false
                                                ShizukuControlClient.unbindAndStop()
                                                app.prefs.onDemandControlEnabled = true
                                                AatoControlManager.releaseAfterRunIfIdle(ctx)
                                            } else {
                                                AatoHaptics.reject(view)
                                            }
                                            diagRefreshTick++
                                        }
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = if (shizukuBusy) "Granting…" else "Grant in 1 tap via Shizuku",
                                    style = AatoTypography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                    color = AatoColors.OnPrimary,
                                )
                            }
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .boneSurface(
                                    shape = RoundedCornerShape(12.dp),
                                    background = AatoColors.Canvas,
                                    border = AatoColors.SurfaceBorder,
                                )
                                .aatoPress(pressedScale = 0.98f, haptic = true) {
                                    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                    cm.setPrimaryClip(ClipData.newPlainText("aato_adb_cmd", adbCommand))
                                    AatoHaptics.confirm(view)
                                    copiedCmd = true
                                }
                                .padding(horizontal = 12.dp, vertical = 10.dp)
                                .testTag("aato_copy_adb_grant"),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Text(
                                text = adbCommand,
                                style = AatoTypography.bodySmall.copy(
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.sp,
                                    lineHeight = 15.sp,
                                ),
                                color = AatoColors.Ink,
                                modifier = Modifier.weight(1f),
                            )
                            if (copiedCmd) {
                                CheckIcon(color = AatoColors.Emerald, size = 15.dp)
                            } else {
                                CopyIcon(color = AatoColors.SubInk, size = 15.dp)
                            }
                        }
                    }
                }

                AatoHairlineDivider(startInset = 44.dp)

                // Option 3: Standard Accessibility
                ModeOptionRow(
                    title = "Standard Accessibility",
                    subtitle = "Always on with floating orb. Pause before opening strict banking apps.",
                    badge = if (!shizukuEnabled && !onDemandActive && a11yConnected) "Active" else null,
                    badgePositive = false,
                    selected = selectedMode == ControlModeChoice.STANDARD_A11Y,
                    onClick = {
                        AatoHaptics.tick(view)
                        selectedMode = ControlModeChoice.STANDARD_A11Y
                        feedback = null
                        if (shizukuEnabled || onDemandEnabled) {
                            app.prefs.shizukuControlEnabled = false
                            ShizukuControlClient.unbindAndStop()
                            app.prefs.onDemandControlEnabled = false
                            if (hasSecureSettings) {
                                AatoControlManager.enableServiceViaSecureSettings(ctx)
                            }
                            diagRefreshTick++
                        }
                    },
                )
                AnimatedVisibility(
                    visible = selectedMode == ControlModeChoice.STANDARD_A11Y,
                    enter = fadeIn(tween(AatoMotion.FAST_MS)) + expandVertically(),
                    exit = fadeOut(tween(AatoMotion.FAST_MS)) + shrinkVertically(),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 44.dp, end = 14.dp, bottom = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        if (!a11yConnected) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(40.dp)
                                    .boneSurface(
                                        shape = RoundedCornerShape(12.dp),
                                        background = AatoColors.SurfaceRaised,
                                        border = AatoColors.SurfaceBorder,
                                    )
                                    .aatoPress(pressedScale = 0.97f, haptic = true) {
                                        AatoControlManager.openAccessibilitySettingsForAato(ctx)
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = "Open Accessibility Settings",
                                    style = AatoTypography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                    color = AatoColors.Ink,
                                )
                            }
                        }
                        CompactInlineToggle(
                            title = "Hide floating orb in banking apps",
                            checked = hideOverlay,
                            onToggle = {
                                val next = !hideOverlay
                                app.prefs.hideOverlayInBankingApps = next
                                if (!next) AatoAccessibilityService.instance?.overlay?.setInProtectedApp(false)
                            },
                            modifier = Modifier.testTag("aato_toggle_hide_orb_banking"),
                        )
                        CompactInlineToggle(
                            title = "Auto-pause when opening a bank",
                            checked = autoPause,
                            onToggle = {
                                val next = !autoPause
                                app.prefs.autoPauseForBankingApps = next
                                if (next) ensureNotifications()
                                AatoAccessibilityService.instance?.let { svc ->
                                    if (!svc.automationProfileActive) svc.setAutomationProfileActive(false)
                                }
                            },
                            modifier = Modifier.testTag("aato_toggle_auto_pause_banking"),
                        )
                        if (!notificationsAllowed && (autoPause || pausedByUser)) {
                            Text(
                                text = "Notifications are off — tap to allow the 1-tap Re-enable shortcut.",
                                style = AatoTypography.bodySmall.copy(fontSize = 11.5.sp),
                                color = AatoColors.Amber,
                                modifier = Modifier.aatoPress(pressedScale = 0.98f, haptic = true) {
                                    if (Build.VERSION.SDK_INT >= 33 &&
                                        ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) !=
                                        PackageManager.PERMISSION_GRANTED
                                    ) {
                                        notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                    } else {
                                        runCatching {
                                            ctx.startActivity(
                                                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                                    .putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)
                                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                            )
                                        }
                                    }
                                },
                            )
                        }
                    }
                }
            }

            // Inline feedback banner (if any action just ran)
            feedback?.let { (ok, msg) ->
                Text(
                    text = msg,
                    style = AatoTypography.bodySmall.copy(fontSize = 12.sp, lineHeight = 16.5.sp),
                    color = if (ok) AatoColors.Emerald else AatoColors.Amber,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }
        }

        // 3. Collapsed "Device check & advanced" drawer (preflight + protected apps + deep toggles)
        val issueCount = diagReport.blockerCount + diagReport.warningCount
        val diagSummary = when {
            diagReport.blockerCount > 0 -> "${diagReport.blockerCount} blocker"
            diagReport.warningCount > 0 -> "${diagReport.warningCount} notice"
            else -> "All clear"
        }
        val diagSummaryColor = when {
            diagReport.blockerCount > 0 -> AatoColors.Danger
            diagReport.warningCount > 0 -> AatoColors.Amber
            else -> AatoColors.Emerald
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .boneSurface(
                    shape = RoundedCornerShape(20.dp),
                    background = AatoColors.Surface,
                    border = AatoColors.SurfaceBorder,
                ),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("aato_banking_advanced_toggle")
                    .aatoPress(pressedScale = 0.99f, haptic = true) { showAdvanced = !showAdvanced }
                    .padding(horizontal = 15.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                AatoPulsingDot(color = diagSummaryColor, pulsing = false, size = 7.dp)
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Device check & advanced",
                        style = AatoTypography.labelLarge,
                        color = AatoColors.Ink,
                    )
                    Text(
                        text = if (showAdvanced) "Preflight checks, protected apps & stealth options" else "$diagSummary · Tap for details",
                        style = AatoTypography.bodySmall.copy(fontSize = 11.5.sp),
                        color = if (!showAdvanced && issueCount > 0) diagSummaryColor else AatoColors.SubInk,
                    )
                }
                ChevronIcon(
                    direction = if (showAdvanced) "up" else "down",
                    color = AatoColors.Muted,
                    size = 14.dp,
                )
            }

            AnimatedVisibility(
                visible = showAdvanced,
                enter = fadeIn(tween(AatoMotion.FAST_MS)) + expandVertically(),
                exit = fadeOut(tween(AatoMotion.FAST_MS)) + shrinkVertically(),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 15.dp, end = 15.dp, bottom = 15.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    AatoHairlineDivider(startInset = 0.dp, endInset = 0.dp)

                    // Preflight items
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        BankingSectionLabel("DEVICE PREFLIGHT")
                        Text(
                            text = "Rescan",
                            style = AatoTypography.labelMedium.copy(fontSize = 11.5.sp),
                            color = AatoColors.Primary,
                            modifier = Modifier
                                .aatoPress(pressedScale = 0.94f, haptic = true) {
                                    hasSecureSettings = AatoControlManager.hasSecureSettingsPermission(ctx)
                                    shizukuStatus = ShizukuGrantHelper.status(ctx)
                                    diagRefreshTick++
                                }
                                .padding(horizontal = 4.dp, vertical = 2.dp),
                        )
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        diagReport.items.forEach { item ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                val dot = when (item.severity) {
                                    BankingDiagnostics.Severity.PASS -> AatoColors.Emerald
                                    BankingDiagnostics.Severity.WARN -> AatoColors.Amber
                                    BankingDiagnostics.Severity.FAIL -> AatoColors.Danger
                                }
                                AatoPulsingDot(color = dot, pulsing = false, size = 6.dp)
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = item.title,
                                        style = AatoTypography.labelMedium.copy(fontSize = 12.5.sp),
                                        color = AatoColors.Ink,
                                    )
                                    Text(
                                        text = item.detail,
                                        style = AatoTypography.bodySmall.copy(fontSize = 11.sp, lineHeight = 14.5.sp),
                                        color = AatoColors.SubInk,
                                    )
                                }
                            }
                        }
                    }

                    AatoHairlineDivider(startInset = 0.dp, endInset = 0.dp)

                    // Stealth sub-toggles
                    CompactInlineToggle(
                        title = "Deep component hiding (hide from sideload scanners)",
                        checked = deepShield,
                        onToggle = {
                            val next = !deepShield
                            app.prefs.deepBankingShieldEnabled = next
                            if (!next && !shizukuEnabled) {
                                AatoControlManager.ensureAccessibilityComponentEnabled(ctx)
                                AatoControlManager.ensureNotificationComponentEnabled(ctx)
                            }
                            diagRefreshTick++
                        },
                        modifier = Modifier.testTag("aato_toggle_deep_shield"),
                    )
                    CompactInlineToggle(
                        title = "Also pause Notification Listener in Banking Safe",
                        checked = pauseNotifs,
                        onToggle = { app.prefs.pauseNotificationsInBankingSafe = !pauseNotifs },
                        modifier = Modifier.testTag("aato_toggle_pause_notifs"),
                    )

                    AatoHairlineDivider(startInset = 0.dp, endInset = 0.dp)

                    // Protected Apps picker
                    val protectedCount = remember(installedApps, extraPackages, excludedPackages) {
                        installedApps.count { entry ->
                            BankingAppMatcher.isProtected(
                                packageName = entry.packageName,
                                appLabel = entry.label,
                                extraProtected = extraPackages,
                                excluded = excludedPackages,
                            )
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        BankingSectionLabel("PROTECTED APPS ($protectedCount)")
                        Text(
                            text = if (showAllApps) "Detected only" else "Browse all",
                            style = AatoTypography.labelMedium.copy(fontSize = 11.5.sp),
                            color = AatoColors.Primary,
                            modifier = Modifier
                                .aatoPress(pressedScale = 0.94f, haptic = true) { showAllApps = !showAllApps }
                                .padding(horizontal = 4.dp, vertical = 2.dp),
                        )
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .boneSurface(
                                shape = RoundedCornerShape(12.dp),
                                background = AatoColors.Canvas,
                                border = AatoColors.SurfaceBorder,
                            )
                            .padding(horizontal = 11.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        SearchIcon(color = AatoColors.Muted, size = 15.dp)
                        Box(modifier = Modifier.weight(1f)) {
                            if (appQuery.isEmpty()) {
                                Text(
                                    text = "Search installed apps…",
                                    style = AatoTypography.bodySmall,
                                    color = AatoColors.Muted,
                                )
                            }
                            BasicTextField(
                                value = appQuery,
                                onValueChange = { appQuery = it },
                                singleLine = true,
                                textStyle = AatoTypography.bodySmall.copy(color = AatoColors.Ink),
                                cursorBrush = SolidColor(AatoColors.Primary),
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                                keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() }),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        if (appQuery.isNotEmpty()) {
                            Box(
                                modifier = Modifier
                                    .aatoPress(pressedScale = 0.88f) { appQuery = "" }
                                    .padding(2.dp),
                            ) {
                                CloseIcon(color = AatoColors.Muted, size = 13.dp)
                            }
                        }
                    }

                    val filtered = remember(installedApps, appQuery, showAllApps, extraPackages, excludedPackages) {
                        val q = appQuery.trim().lowercase(Locale.ROOT)
                        installedApps.filter { entry ->
                            val isProtected = BankingAppMatcher.isProtected(
                                packageName = entry.packageName,
                                appLabel = entry.label,
                                extraProtected = extraPackages,
                                excluded = excludedPackages,
                            )
                            if (q.isNotEmpty()) {
                                entry.label.lowercase(Locale.ROOT).contains(q) ||
                                    entry.packageName.lowercase(Locale.ROOT).contains(q)
                            } else if (showAllApps) {
                                true
                            } else {
                                isProtected || entry.builtInMatch
                            }
                        }.take(30)
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        filtered.forEachIndexed { idx, entry ->
                            val isProtected = BankingAppMatcher.isProtected(
                                packageName = entry.packageName,
                                appLabel = entry.label,
                                extraProtected = extraPackages,
                                excluded = excludedPackages,
                            )
                            val toggleEntry: () -> Unit = {
                                val pkg = entry.packageName.lowercase(Locale.ROOT)
                                if (isProtected) {
                                    app.prefs.bankingExtraPackages = extraPackages - pkg
                                    if (entry.builtInMatch) {
                                        app.prefs.bankingExcludedPackages = excludedPackages + pkg
                                    }
                                } else {
                                    app.prefs.bankingExcludedPackages = excludedPackages - pkg
                                    if (!entry.builtInMatch) {
                                        app.prefs.bankingExtraPackages = extraPackages + pkg
                                    }
                                }
                            }
                            if (idx > 0) AatoHairlineDivider(startInset = 2.dp, endInset = 2.dp)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .aatoPress(pressedScale = 0.99f, onClick = toggleEntry)
                                    .padding(vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = entry.label,
                                        style = AatoTypography.labelMedium.copy(fontSize = 13.sp),
                                        color = AatoColors.Ink,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = entry.packageName,
                                        style = AatoTypography.bodySmall.copy(
                                            fontSize = 10.5.sp,
                                            fontFamily = FontFamily.Monospace,
                                        ),
                                        color = AatoColors.Muted,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Spacer(Modifier.width(10.dp))
                                AatoToggle(checked = isProtected, onToggle = toggleEntry)
                            }
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(10.dp))
    }
}

@Composable
private fun ModeOptionRow(
    title: String,
    subtitle: String,
    badge: String?,
    badgePositive: Boolean,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .aatoPress(pressedScale = 0.99f, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 14.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Minimal monochrome radio ring
        Box(
            modifier = Modifier
                .padding(top = 2.dp)
                .size(18.dp)
                .clip(CircleShape)
                .border(
                    width = if (selected) 2.dp else 1.5.dp,
                    color = if (selected) AatoColors.Primary else AatoColors.Muted,
                    shape = CircleShape,
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (selected) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(AatoColors.Primary),
                )
            }
        }

        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = title,
                    style = AatoTypography.labelLarge.copy(
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                    ),
                    color = AatoColors.Ink,
                )
                if (badge != null) {
                    Text(
                        text = badge,
                        style = AatoTypography.labelSmall.copy(fontSize = 10.5.sp),
                        color = if (badgePositive) AatoColors.Emerald else AatoColors.SubInk,
                    )
                }
            }
            Text(
                text = subtitle,
                style = AatoTypography.bodySmall.copy(fontSize = 12.sp, lineHeight = 16.5.sp),
                color = AatoColors.SubInk,
            )
        }
    }
}

@Composable
private fun CompactInlineToggle(
    title: String,
    checked: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .aatoPress(pressedScale = 0.99f, onClick = onToggle)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            style = AatoTypography.bodySmall.copy(fontSize = 12.5.sp, color = AatoColors.Ink),
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(12.dp))
        AatoToggle(checked = checked, onToggle = onToggle)
    }
}

@Composable
private fun BankingSectionLabel(text: String) {
    Text(
        text = text,
        style = AatoTypography.labelSmall,
        color = AatoColors.Muted,
        modifier = Modifier.padding(start = 4.dp),
    )
}
