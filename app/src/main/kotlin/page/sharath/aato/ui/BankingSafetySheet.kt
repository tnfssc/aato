package page.sharath.aato.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
import page.sharath.aato.ui.theme.AatoColors
import page.sharath.aato.ui.theme.AatoTypography
import page.sharath.aato.ui.theme.TABULAR_NUMS
import java.util.Locale

private data class InstalledAppEntry(
    val packageName: String,
    val label: String,
    val builtInMatch: Boolean,
)

/**
 * Bone-crafted Banking Compatibility sheet giving users full control over how Aato behaves
 * alongside strict banking, UPI, and payment apps.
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
    val liveState by app.liveState.collectAsState()

    var hasSecureSettings by remember { mutableStateOf(AatoControlManager.hasSecureSettingsPermission(ctx)) }
    var copiedCmd by remember { mutableStateOf(false) }
    var appQuery by remember { mutableStateOf("") }
    var showAllApps by remember { mutableStateOf(false) }
    var installedApps by remember { mutableStateOf<List<InstalledAppEntry>>(emptyList()) }

    val onDemandEnabled = remember(prefsVersion) { app.prefs.onDemandControlEnabled }
    val hideOverlay = remember(prefsVersion) { app.prefs.hideOverlayInBankingApps }
    val autoPause = remember(prefsVersion) { app.prefs.autoPauseForBankingApps }
    val pausedByUser = remember(prefsVersion) { app.prefs.bankingPausedByUser }
    val extraPackages = remember(prefsVersion) { app.prefs.bankingExtraPackages }
    val excludedPackages = remember(prefsVersion) { app.prefs.bankingExcludedPackages }

    val adbCommand = remember(ctx.packageName) { AatoControlManager.adbGrantCommand(ctx) }

    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasSecureSettings = AatoControlManager.hasSecureSettingsPermission(ctx)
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

    LaunchedEffect(Unit) {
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

    val onDemandActive = onDemandEnabled && hasSecureSettings
    val bankingSafeNow = !a11yConnected

    val statusDotColor by animateColorAsState(
        targetValue = when {
            bankingSafeNow -> AatoColors.Emerald
            liveState.running -> AatoColors.Primary
            else -> AatoColors.Amber
        },
        animationSpec = tween(AatoMotion.FAST_MS),
        label = "banking_status_dot",
    )

    val statusHeadline = when {
        onDemandActive && !a11yConnected -> "On-demand · Banking safe"
        onDemandActive && a11yConnected -> "On-demand · Active for task"
        !a11yConnected && pausedByUser -> "Paused · Banking safe"
        !a11yConnected -> "Screen Control off"
        else -> "Screen Control always on"
    }

    val statusDetail = when {
        onDemandActive && !a11yConnected ->
            "Accessibility is off while idle. Banking apps open cleanly and Aato turns it on only when needed."
        onDemandActive && a11yConnected ->
            "Will turn Accessibility back off automatically as soon as the current task finishes."
        !a11yConnected && pausedByUser ->
            "Accessibility is off so strict banking apps can open. Resume whenever you want Aato to control apps."
        !a11yConnected ->
            "Strict banking apps won't see an active Accessibility Service."
        else ->
            "Some banking apps block launch while any third-party Accessibility Service is enabled. Pause before banking or enable On-demand mode."
    }

    val protectedAppsCount = remember(installedApps, extraPackages, excludedPackages) {
        installedApps.count { entry ->
            BankingAppMatcher.isProtected(
                packageName = entry.packageName,
                appLabel = entry.label,
                extraProtected = extraPackages,
                excluded = excludedPackages,
            )
        }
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
                    text = "Banking compatibility",
                    style = AatoTypography.titleLarge,
                    color = AatoColors.Ink,
                )
                Text(
                    text = "Keep banking & UPI apps opening cleanly",
                    style = AatoTypography.bodySmall,
                    color = AatoColors.SubInk,
                )
            }
        }

        // Card 1 — Live Status + One-Tap Pause / Resume
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .boneSurface(
                    shape = RoundedCornerShape(20.dp),
                    background = AatoColors.Surface,
                    border = if (bankingSafeNow) AatoColors.EmeraldStroke else AatoColors.SurfaceBorder,
                )
                .padding(15.dp),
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
                    text = statusHeadline,
                    style = AatoTypography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                    color = AatoColors.Ink,
                    modifier = Modifier.weight(1f),
                )
            }
            Text(
                text = statusDetail,
                style = AatoTypography.bodySmall.copy(lineHeight = 17.sp),
                color = AatoColors.SubInk,
            )

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(44.dp)
                    .testTag("aato_banking_pause_toggle")
                    .boneSurface(
                        shape = RoundedCornerShape(14.dp),
                        background = if (a11yConnected) AatoColors.Primary else AatoColors.SurfaceRaised,
                        border = if (a11yConnected) AatoColors.Primary else AatoColors.SurfaceBorder,
                    )
                    .aatoPress(pressedScale = 0.97f, haptic = true) {
                        if (a11yConnected) {
                            AatoHaptics.confirm(view)
                            AatoControlManager.pauseForBanking(ctx)
                        } else {
                            AatoHaptics.tick(view)
                            AatoControlManager.resumeControl(ctx)
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = when {
                        a11yConnected -> "Pause Screen Control for banking"
                        hasSecureSettings -> "Resume Screen Control"
                        else -> "Re-enable in Accessibility Settings"
                    },
                    style = AatoTypography.labelLarge.copy(
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    color = if (a11yConnected) AatoColors.OnPrimary else AatoColors.Ink,
                )
            }
        }

        // Section 2 — ON-DEMAND CONTROL (Best Fix via WRITE_SECURE_SETTINGS)
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            BankingSectionLabel("ON-DEMAND SCREEN CONTROL")
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .boneSurface(
                        shape = RoundedCornerShape(20.dp),
                        background = AatoColors.Surface,
                        border = AatoColors.SurfaceBorder,
                    )
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .aatoPress(
                            enabled = hasSecureSettings,
                            pressedScale = 0.99f,
                            haptic = true,
                        ) {
                            val next = !onDemandEnabled
                            app.prefs.onDemandControlEnabled = next
                            if (next) {
                                AatoControlManager.releaseAfterRunIfIdle(ctx)
                            } else {
                                AatoControlManager.enableServiceViaSecureSettings(ctx)
                            }
                        }
                        .testTag("aato_toggle_on_demand_control"),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = "Enable only during tasks",
                            style = AatoTypography.labelLarge,
                            color = if (hasSecureSettings) AatoColors.Ink else AatoColors.SubInk,
                        )
                        Text(
                            text = if (onDemandActive) {
                                "Accessibility stays off while idle · all banking apps work"
                            } else {
                                "Keeps Accessibility completely off until Aato runs a screen command"
                            },
                            style = AatoTypography.bodySmall.copy(fontSize = 12.sp, lineHeight = 16.sp),
                            color = AatoColors.SubInk,
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    AatoToggle(
                        checked = onDemandActive,
                        onToggle = {
                            if (!hasSecureSettings) {
                                AatoHaptics.reject(view)
                                return@AatoToggle
                            }
                            val next = !onDemandEnabled
                            app.prefs.onDemandControlEnabled = next
                            if (next) {
                                AatoControlManager.releaseAfterRunIfIdle(ctx)
                            } else {
                                AatoControlManager.enableServiceViaSecureSettings(ctx)
                            }
                        },
                    )
                }

                if (hasSecureSettings) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        CheckIcon(color = AatoColors.Emerald, size = 14.dp)
                        Text(
                            text = "Auto-toggle permission granted · survives reboots",
                            style = AatoTypography.bodySmall.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                            color = AatoColors.Emerald,
                        )
                    }
                } else {
                    AatoHairlineDivider(startInset = 0.dp, endInset = 0.dp)
                    Text(
                        text = "One-time setup (ADB or Shizuku): grant WRITE_SECURE_SETTINGS so Aato can turn Screen Control off automatically while idle. Persists across reboots — USB Debugging can be turned back off afterward.",
                        style = AatoTypography.bodySmall.copy(fontSize = 11.5.sp, lineHeight = 16.sp),
                        color = AatoColors.SubInk,
                    )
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
        }

        // Section 3 — AUTOMATIC PROTECTIONS (Zero-ADB)
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            BankingSectionLabel("AUTOMATIC PROTECTIONS")
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .boneSurface(
                        shape = RoundedCornerShape(20.dp),
                        background = AatoColors.Surface,
                        border = AatoColors.SurfaceBorder,
                    ),
            ) {
                BankingToggleRow(
                    title = "Hide floating orb in banking apps",
                    subtitle = "Removes overlays over protected apps to prevent obscured-touch blocks",
                    checked = hideOverlay,
                    onToggle = {
                        val next = !hideOverlay
                        app.prefs.hideOverlayInBankingApps = next
                        if (!next) {
                            AatoAccessibilityService.instance?.overlay?.setInProtectedApp(false)
                        }
                    },
                    modifier = Modifier.testTag("aato_toggle_hide_orb_banking"),
                )
                AatoHairlineDivider(startInset = 14.dp)
                BankingToggleRow(
                    title = "Auto-pause Control on banking apps",
                    subtitle = "Automatically turns off Screen Control when you open a protected app",
                    checked = autoPause,
                    onToggle = {
                        app.prefs.autoPauseForBankingApps = !autoPause
                    },
                    modifier = Modifier.testTag("aato_toggle_auto_pause_banking"),
                )
            }
        }

        // Section 4 — PROTECTED APPS
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                BankingSectionLabel("PROTECTED APPS ($protectedAppsCount)")
                Text(
                    text = if (showAllApps) "Detected only" else "Browse all",
                    style = AatoTypography.labelMedium.copy(fontSize = 11.5.sp),
                    color = AatoColors.Primary,
                    modifier = Modifier
                        .aatoPress(pressedScale = 0.94f, haptic = true) { showAllApps = !showAllApps }
                        .padding(horizontal = 4.dp, vertical = 2.dp),
                )
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .boneSurface(
                        shape = RoundedCornerShape(20.dp),
                        background = AatoColors.Surface,
                        border = AatoColors.SurfaceBorder,
                    )
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // Search installed apps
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
                                text = "Search installed apps to protect…",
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
                    AnimatedVisibility(
                        visible = appQuery.isNotEmpty(),
                        enter = fadeIn(tween(AatoMotion.FAST_MS)),
                        exit = fadeOut(tween(AatoMotion.FAST_MS)),
                    ) {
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
                    }.take(40)
                }

                if (filtered.isEmpty()) {
                    Text(
                        text = if (appQuery.isBlank()) {
                            "No banking apps detected automatically. Tap \"Browse all\" or search above to add any app."
                        } else {
                            "No installed apps match \"$appQuery\"."
                        },
                        style = AatoTypography.bodySmall,
                        color = AatoColors.SubInk,
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 6.dp),
                    )
                } else {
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
                            if (idx > 0) {
                                AatoHairlineDivider(startInset = 4.dp, endInset = 4.dp)
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .aatoPress(pressedScale = 0.99f, onClick = toggleEntry)
                                    .padding(horizontal = 4.dp, vertical = 9.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(1.dp),
                                ) {
                                    Text(
                                        text = entry.label,
                                        style = AatoTypography.labelLarge.copy(fontSize = 13.5.sp),
                                        color = AatoColors.Ink,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = entry.packageName,
                                        style = AatoTypography.bodySmall.copy(
                                            fontSize = 11.sp,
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

        // Compact tip card for Quick Settings tile & idle flag hygiene
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .boneSurface(
                    shape = RoundedCornerShape(18.dp),
                    background = AatoColors.Surface,
                    border = AatoColors.SurfaceBorder,
                )
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = "Quick tip · Banking Safe tile",
                style = AatoTypography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                color = AatoColors.Ink,
            )
            Text(
                text = "Add the \"Banking Safe\" tile to Android Quick Settings to pause or resume Screen Control in one tap from anywhere. While idle, Aato also drops key-filtering and deep-inspection flags automatically.",
                style = AatoTypography.bodySmall.copy(fontSize = 11.5.sp, lineHeight = 16.sp, fontFeatureSettings = TABULAR_NUMS),
                color = AatoColors.SubInk,
            )
        }

        Spacer(Modifier.height(10.dp))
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

@Composable
private fun BankingToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .aatoPress(pressedScale = 0.99f, onClick = onToggle)
            .padding(horizontal = 14.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = title,
                style = AatoTypography.labelLarge,
                color = AatoColors.Ink,
            )
            Text(
                text = subtitle,
                style = AatoTypography.bodySmall.copy(fontSize = 12.sp, lineHeight = 16.sp),
                color = AatoColors.SubInk,
            )
        }
        Spacer(Modifier.width(12.dp))
        AatoToggle(checked = checked, onToggle = onToggle)
    }
}
