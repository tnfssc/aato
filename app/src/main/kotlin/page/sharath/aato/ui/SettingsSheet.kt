package page.sharath.aato.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import page.sharath.aato.AatoApp
import page.sharath.aato.BuildConfig
import page.sharath.aato.core.AsrClient
import page.sharath.aato.core.ProviderClient
import page.sharath.aato.core.UpdateChecker
import page.sharath.aato.service.AatoAccessibilityService
import page.sharath.aato.service.AatoAgentService
import page.sharath.aato.service.AatoAssistService
import page.sharath.aato.service.AatoControlManager
import page.sharath.aato.service.AatoMcpService
import page.sharath.aato.service.AatoNotificationListener
import page.sharath.aato.service.AatoUpdater
import page.sharath.aato.service.LocalAsrModelManager
import page.sharath.aato.ui.theme.AatoAccent
import page.sharath.aato.ui.theme.AatoColors
import page.sharath.aato.ui.theme.AatoTypography
import page.sharath.aato.ui.theme.TABULAR_NUMS

private val ALL_PROVIDERS = listOf(
    ProviderClient.PROVIDER_OPENCODE_GO to "OpenCode Go",
    ProviderClient.PROVIDER_OPENCODE_ZEN to "Zen",
    ProviderClient.PROVIDER_OPENROUTER to "OpenRouter",
    ProviderClient.PROVIDER_OPENAI to "OpenAI",
    ProviderClient.PROVIDER_ANTHROPIC to "Anthropic",
    ProviderClient.PROVIDER_GEMINI to "Gemini",
    ProviderClient.PROVIDER_CUSTOM to "Custom",
)

private val THEME_MODE_OPTIONS = listOf(
    "system" to "System",
    "dark" to "Dark",
    "light" to "Light",
)

private val UPDATE_CHANNEL_OPTIONS = listOf(
    UpdateChecker.CHANNEL_STABLE to "Stable",
    UpdateChecker.CHANNEL_NIGHTLY to "Nightly",
)

private val CUSTOM_PROTOCOL_OPTIONS = listOf(
    "chat-completions" to "OpenAI",
    "messages" to "Anth",
    "responses" to "Resp",
    "generate-content" to "Gem",
)

private val REASONING_EFFORT_OPTIONS = listOf(
    "off" to "Off",
    "low" to "Low",
    "medium" to "Med",
    "high" to "High",
)

/**
 * Bone-crafted Settings workspace with zero nested scroll conflicts.
 * Features live 2x2 connector grid, Theme + 8-swatch Accent customizer, all 7 LLM providers,
 * delegated ModelPickerSheet trigger, reasoning effort control, and grouped system rows.
 */
@Composable
fun SettingsSheet(
    onDismiss: () -> Unit,
    onOpenMemory: () -> Unit,
    onOpenModelPicker: () -> Unit = {},
    onOpenMcp: () -> Unit = {},
    onOpenBanking: () -> Unit = {},
    onOpenVoiceAsr: () -> Unit = {},
    onReplayOnboarding: () -> Unit = {},
) {
    val ctx = LocalContext.current
    val view = LocalView.current
    val focusManager = LocalFocusManager.current
    val app = AatoApp.instance
    val scope = rememberCoroutineScope()
    val sheetScroll = rememberScrollState()
    val lifecycleOwner = LocalLifecycleOwner.current

    val prefsVersion by app.prefs.version.collectAsState()
    val a11yConnected by AatoAccessibilityService.connected.collectAsState()
    val notifConnected by AatoNotificationListener.connected.collectAsState()
    val mcpState by AatoMcpService.state.collectAsState()

    var batteryUnrestricted by remember {
        mutableStateOf(
            (ctx.getSystemService(Context.POWER_SERVICE) as PowerManager)
                .isIgnoringBatteryOptimizations(ctx.packageName),
        )
    }
    var calGranted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_CALENDAR) ==
                PackageManager.PERMISSION_GRANTED,
        )
    }
    var smsGranted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_SMS) ==
                PackageManager.PERMISSION_GRANTED,
        )
    }

    val provider = remember(prefsVersion) { app.prefs.provider }
    val selectedModel = remember(provider, prefsVersion) { app.prefs.getModel(provider) }
    val themeMode = remember(prefsVersion) { app.prefs.themeMode }
    val accentPreset = remember(prefsVersion) { app.prefs.accentPreset }
    val reasoningEffort = remember(prefsVersion) { app.prefs.reasoningEffort }
    val customProtocol = remember(prefsVersion) { app.prefs.customProtocol }
    val floatingBubble = remember(prefsVersion) { app.prefs.floatingBubbleEnabled }
    val touchRipples = remember(prefsVersion) { app.prefs.touchRipplesEnabled }
    val calEnabled = remember(prefsVersion) { app.prefs.calendarEnabled }
    val smsEnabled = remember(prefsVersion) { app.prefs.smsEnabled }
    val notifsPrefEnabled = remember(prefsVersion) { app.prefs.notificationsEnabled }
    val updateChannel = remember(prefsVersion) { app.prefs.updateChannel }
    val onDemandControl = remember(prefsVersion) { app.prefs.onDemandControlEnabled }
    val shizukuControl = remember(prefsVersion) { app.prefs.shizukuControlEnabled }
    val hideOrbBanking = remember(prefsVersion) { app.prefs.hideOverlayInBankingApps }
    val autoPauseBanking = remember(prefsVersion) { app.prefs.autoPauseForBankingApps }
    val bankingPausedByUser = remember(prefsVersion) { app.prefs.bankingPausedByUser }
    var shizukuReady by remember(prefsVersion) {
        mutableStateOf(page.sharath.aato.service.ShizukuControlClient.isReady())
    }
    val asrEngine = remember(prefsVersion) { app.prefs.asrEngine }
    val asrLocalModelId = remember(prefsVersion) { app.prefs.asrLocalModelId }
    val localAsrCatalogVer by app.localAsrModels.catalogVersion.collectAsState()
    val asrReady = remember(asrEngine, asrLocalModelId, prefsVersion, localAsrCatalogVer) {
        when (asrEngine) {
            AsrClient.ENGINE_LOCAL_SHERPA -> app.localAsrModels.isInstalled(asrLocalModelId)
            AsrClient.ENGINE_SYSTEM -> true
            AsrClient.ENGINE_CUSTOM -> app.prefs.asrCustomBaseUrl.isNotBlank()
            else -> app.prefs.getAsrApiKey(asrEngine).isNotBlank()
        }
    }
    var hasSecureSettings by remember { mutableStateOf(AatoControlManager.hasSecureSettingsPermission(ctx)) }
    var notifAccessGranted by remember {
        mutableStateOf(AatoControlManager.syncNotificationListenerBinding(ctx))
    }
    var isDefaultAssistant by remember { mutableStateOf(AatoAssistService.isDefaultAssistant(ctx)) }

    val assistantRoleLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {
        isDefaultAssistant = AatoAssistService.isDefaultAssistant(ctx)
    }

    var updateState by remember { mutableStateOf<AatoUpdater.UiState>(AatoUpdater.UiState.Idle) }

    var apiKey by remember(provider) { mutableStateOf(app.prefs.getApiKey(provider)) }
    var customBaseUrl by remember { mutableStateOf(app.prefs.customBaseUrl) }
    var revealKey by remember { mutableStateOf(false) }
    var models by remember { mutableStateOf<List<ProviderClient.ModelInfo>>(emptyList()) }
    var loadingModels by remember { mutableStateOf(false) }

    var testingKey by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    var confirmClearChat by remember { mutableStateOf(false) }

    LaunchedEffect(confirmClearChat) {
        if (confirmClearChat) {
            delay(3000L)
            confirmClearChat = false
        }
    }

    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                batteryUnrestricted = (ctx.getSystemService(Context.POWER_SERVICE) as PowerManager)
                    .isIgnoringBatteryOptimizations(ctx.packageName)
                calGranted = ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_CALENDAR) ==
                    PackageManager.PERMISSION_GRANTED
                smsGranted = ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_SMS) ==
                    PackageManager.PERMISSION_GRANTED
                hasSecureSettings = AatoControlManager.hasSecureSettingsPermission(ctx)
                shizukuReady = page.sharath.aato.service.ShizukuControlClient.isReady()
                notifAccessGranted = AatoControlManager.syncNotificationListenerBinding(ctx)
                isDefaultAssistant = AatoAssistService.isDefaultAssistant(ctx)
                val pending = updateState
                if (pending is AatoUpdater.UiState.PermissionNeeded && AatoUpdater.canInstallPackages(ctx)) {
                    updateState = AatoUpdater.UiState.ReadyToInstall(pending.release, pending.apkFile)
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { res ->
        if (res.containsKey(Manifest.permission.READ_CALENDAR)) {
            val ok = res[Manifest.permission.READ_CALENDAR] == true
            calGranted = ok
            app.prefs.calendarEnabled = ok
            app.prefs.contactsEnabled = res[Manifest.permission.READ_CONTACTS] ?: ok
        }
        if (res.containsKey(Manifest.permission.READ_SMS)) {
            val ok = res[Manifest.permission.READ_SMS] == true
            smsGranted = ok
            app.prefs.smsEnabled = ok
        }
    }

    LaunchedEffect(provider) {
        testResult = null
        loadingModels = true
        models = withContext(Dispatchers.IO) {
            runCatching { app.providerClient.fetchModels(provider) }.getOrDefault(emptyList())
        }
        loadingModels = false
    }

    val loggedAlertCount = remember(notifConnected, prefsVersion) { app.ledger.count() }
    val memoryFileCount = remember(prefsVersion) { app.memory.listFiles().size }
    val activeRoutineCount = remember(prefsVersion) { app.routines.list().count { it.enabled } }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(sheetScroll)
            .padding(horizontal = 20.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        // Bone Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Settings",
                    style = AatoTypography.titleLarge,
                    color = AatoColors.Ink,
                )
                Text(
                    text = "Aato ${BuildConfig.VERSION_NAME}",
                    style = AatoTypography.bodySmall.copy(fontFeatureSettings = TABULAR_NUMS),
                    color = AatoColors.SubInk,
                )
            }
        }

        // Section 1 — CONNECTORS (2x2 Bone QuickToggle Grid)
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SettingsSectionLabel("CONNECTORS")
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val onDemandReady = onDemandControl && hasSecureSettings
                val controlStatus = when {
                    shizukuReady -> "Shizuku"
                    shizukuControl -> "Start Shizuku"
                    a11yConnected -> "Active"
                    onDemandReady -> "Auto-off"
                    bankingPausedByUser -> "Paused"
                    else -> "Off"
                }
                ConnectorTile(
                    title = "Screen Control",
                    status = controlStatus,
                    active = shizukuReady || a11yConnected || onDemandReady,
                    onClick = {
                        if (app.prefs.shizukuControlEnabled) {
                            onOpenBanking()
                        } else {
                            AatoControlManager.openAccessibilitySettingsForAato(ctx)
                        }
                    },
                    modifier = Modifier
                        .weight(1f)
                        .testTag("aato_connector_control"),
                    icon = { tint -> TouchControlIcon(color = tint, size = 18.dp) },
                )
                val notifGrantedOrBound = notifConnected || notifAccessGranted
                val notifsActive = notifGrantedOrBound && notifsPrefEnabled
                ConnectorTile(
                    title = "Notifications",
                    status = when {
                        notifsActive && loggedAlertCount > 0 -> "$loggedAlertCount logged"
                        notifsActive -> "Active"
                        notifGrantedOrBound -> "Muted"
                        else -> "Off"
                    },
                    active = notifsActive,
                    onClick = {
                        if (notifGrantedOrBound) {
                            val next = !notifsPrefEnabled
                            app.prefs.notificationsEnabled = next
                            if (next) {
                                notifAccessGranted = AatoControlManager.syncNotificationListenerBinding(ctx)
                            }
                        } else {
                            app.prefs.notificationsEnabled = true
                            AatoControlManager.openNotificationListenerSettingsForAato(ctx)
                        }
                    },
                    modifier = Modifier
                        .weight(1f)
                        .testTag("aato_connector_notifs"),
                    icon = { tint -> BellIcon(color = tint, size = 18.dp) },
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val calActive = calGranted && calEnabled
                ConnectorTile(
                    title = "Calendar & Contacts",
                    status = if (calActive) "Active" else "Off",
                    active = calActive,
                    onClick = {
                        if (calGranted) {
                            val next = !calEnabled
                            app.prefs.calendarEnabled = next
                            app.prefs.contactsEnabled = next
                        } else {
                            permLauncher.launch(
                                arrayOf(
                                    Manifest.permission.READ_CALENDAR,
                                    Manifest.permission.READ_CONTACTS,
                                ),
                            )
                        }
                    },
                    modifier = Modifier
                        .weight(1f)
                        .testTag("aato_connector_calendar"),
                    icon = { tint -> CalendarIcon(color = tint, size = 18.dp) },
                )
                val smsActive = smsGranted && smsEnabled
                ConnectorTile(
                    title = "SMS",
                    status = if (smsActive) "Active" else "Off",
                    active = smsActive,
                    onClick = {
                        if (smsGranted) {
                            app.prefs.smsEnabled = !smsEnabled
                        } else {
                            permLauncher.launch(arrayOf(Manifest.permission.READ_SMS))
                        }
                    },
                    modifier = Modifier
                        .weight(1f)
                        .testTag("aato_connector_sms"),
                    icon = { tint -> MessageIcon(color = tint, size = 18.dp) },
                )
            }

        }

        // Section 2 — APPEARANCE (Theme Mode + 4x2 Accent Swatch Grid)
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SettingsSectionLabel("APPEARANCE")
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .boneSurface(
                        shape = RoundedCornerShape(20.dp),
                        background = AatoColors.Surface,
                        border = AatoColors.SurfaceBorder,
                    )
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                // Theme mode
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        if (AatoColors.IsDark) {
                            MoonIcon(color = AatoColors.SubInk, size = 15.dp)
                        } else {
                            SunIcon(color = AatoColors.SubInk, size = 15.dp)
                        }
                        Text(
                            text = "Theme",
                            style = AatoTypography.labelMedium,
                            color = AatoColors.SubInk,
                        )
                    }
                    AatoSegmentedControl(
                        options = THEME_MODE_OPTIONS,
                        selectedId = themeMode,
                        onSelect = { app.prefs.themeMode = it },
                        modifier = Modifier.testTag("aato_theme_mode"),
                    )
                }

                AatoHairlineDivider(startInset = 0.dp, endInset = 0.dp)

                // Accent Palette (4x2 tactile swatch grid)
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        PaletteIcon(color = AatoColors.SubInk, size = 15.dp)
                        Text(
                            text = "Accent",
                            style = AatoTypography.labelMedium,
                            color = AatoColors.SubInk,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = AatoAccent.fromId(accentPreset).label,
                            style = AatoTypography.labelMedium,
                            color = AatoColors.Ink,
                        )
                    }

                    val rows = remember { AatoAccent.entries.chunked(4) }
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (rowPresets in rows) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                for (preset in rowPresets) {
                                    val isSelected = preset.id.equals(accentPreset, ignoreCase = true)
                                    val swatchFill = if (AatoColors.IsDark) preset.darkPrimary else preset.lightPrimary
                                    val checkTint = if (AatoColors.IsDark) preset.darkOnPrimary else preset.lightOnPrimary
                                    val tileBorder by animateColorAsState(
                                        targetValue = if (isSelected) swatchFill.copy(alpha = 0.65f) else AatoColors.SurfaceBorder,
                                        animationSpec = tween(AatoMotion.FAST_MS),
                                        label = "swatch_border_${preset.id}",
                                    )
                                    val tileBg by animateColorAsState(
                                        targetValue = if (isSelected) AatoColors.SurfaceRaised else AatoColors.Canvas,
                                        animationSpec = tween(AatoMotion.FAST_MS),
                                        label = "swatch_bg_${preset.id}",
                                    )
                                    Column(
                                        modifier = Modifier
                                            .weight(1f)
                                            .boneSurface(
                                                shape = RoundedCornerShape(13.dp),
                                                background = tileBg,
                                                border = tileBorder,
                                            )
                                            .aatoPress(pressedScale = 0.92f, haptic = true) {
                                                app.prefs.accentPreset = preset.id
                                            }
                                            .padding(vertical = 9.dp, horizontal = 4.dp)
                                            .testTag("aato_accent_${preset.id}"),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(5.dp),
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(24.dp)
                                                .clip(CircleShape)
                                                .background(swatchFill)
                                                .border(0.75.dp, AatoColors.SurfaceBorder, CircleShape),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            androidx.compose.animation.AnimatedVisibility(
                                                visible = isSelected,
                                                enter = fadeIn(tween(AatoMotion.FAST_MS)) + scaleIn(tween(AatoMotion.FAST_MS), initialScale = 0.6f),
                                                exit = fadeOut(tween(AatoMotion.MENU_OUT_MS)) + scaleOut(tween(AatoMotion.MENU_OUT_MS), targetScale = 0.6f),
                                            ) {
                                                CheckIcon(color = checkTint, size = 12.dp)
                                            }
                                        }
                                        Text(
                                            text = preset.label,
                                            style = AatoTypography.bodySmall.copy(
                                                fontSize = 10.5.sp,
                                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                            ),
                                            color = if (isSelected) AatoColors.Ink else AatoColors.SubInk,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // Section 3 — PROVIDER & MODEL
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SettingsSectionLabel("PROVIDER & MODEL")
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
                // Horizontal scrollable pill selector for ALL 7 providers
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    for ((id, label) in ALL_PROVIDERS) {
                        val isSelected = provider == id
                        val pillBg by animateColorAsState(
                            targetValue = if (isSelected) AatoColors.Primary else AatoColors.Canvas,
                            animationSpec = tween(AatoMotion.FAST_MS),
                            label = "provider_bg_$id",
                        )
                        val pillBorder by animateColorAsState(
                            targetValue = if (isSelected) Color.Transparent else AatoColors.SurfaceBorder,
                            animationSpec = tween(AatoMotion.FAST_MS),
                            label = "provider_border_$id",
                        )
                        val pillText by animateColorAsState(
                            targetValue = if (isSelected) AatoColors.OnPrimary else AatoColors.SubInk,
                            animationSpec = tween(AatoMotion.FAST_MS),
                            label = "provider_text_$id",
                        )
                        Box(
                            modifier = Modifier
                                .boneSurface(
                                    shape = CircleShape,
                                    background = pillBg,
                                    border = pillBorder,
                                )
                                .aatoPress(pressedScale = 0.95f, haptic = true) {
                                    if (!isSelected) {
                                        app.prefs.provider = id
                                    }
                                }
                                .padding(horizontal = 13.dp, vertical = 8.dp)
                                .testTag("aato_provider_$id"),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = label,
                                style = AatoTypography.labelMedium.copy(
                                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                ),
                                color = pillText,
                                maxLines = 1,
                            )
                        }
                    }
                }

                // Custom endpoint Base URL + Protocol
                AnimatedVisibility(
                    visible = provider == ProviderClient.PROVIDER_CUSTOM,
                    enter = fadeIn(tween(AatoMotion.FAST_MS)) +
                        expandVertically(tween(AatoMotion.PAGE_PUSH_MS, easing = AatoMotion.BoneEase)),
                    exit = fadeOut(tween(AatoMotion.FAST_MS)) +
                        shrinkVertically(tween(AatoMotion.PAGE_POP_MS, easing = AatoMotion.BoneEase)),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            Text(
                                text = "Base URL",
                                style = AatoTypography.labelMedium.copy(fontSize = 11.5.sp),
                                color = AatoColors.SubInk,
                            )
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .boneSurface(
                                        shape = RoundedCornerShape(12.dp),
                                        background = AatoColors.Canvas,
                                        border = AatoColors.SurfaceBorder,
                                    )
                                    .padding(horizontal = 12.dp, vertical = 11.dp),
                            ) {
                                if (customBaseUrl.isEmpty()) {
                                    Text(
                                        text = "https://api.example.com/v1",
                                        style = AatoTypography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                        color = AatoColors.Muted,
                                    )
                                }
                                BasicTextField(
                                    value = customBaseUrl,
                                    onValueChange = {
                                        customBaseUrl = it
                                        testResult = null
                                        app.prefs.customBaseUrl = it
                                    },
                                    singleLine = true,
                                    textStyle = AatoTypography.bodySmall.copy(
                                        color = AatoColors.Ink,
                                        fontFamily = FontFamily.Monospace,
                                    ),
                                    cursorBrush = SolidColor(AatoColors.Primary),
                                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                                    keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() }),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("aato_custom_base_url"),
                                )
                            }
                        }

                        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            Text(
                                text = "Protocol",
                                style = AatoTypography.labelMedium.copy(fontSize = 11.5.sp),
                                color = AatoColors.SubInk,
                            )
                            AatoSegmentedControl(
                                options = CUSTOM_PROTOCOL_OPTIONS,
                                selectedId = customProtocol,
                                onSelect = { app.prefs.customProtocol = it },
                                modifier = Modifier.testTag("aato_custom_protocol"),
                            )
                        }
                    }
                }

                // API Key row + Eye toggle + live Test button
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "API Key",
                        style = AatoTypography.labelMedium.copy(fontSize = 11.5.sp),
                        color = AatoColors.SubInk,
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            modifier = Modifier
                                .weight(1f)
                                .boneSurface(
                                    shape = RoundedCornerShape(12.dp),
                                    background = AatoColors.Canvas,
                                    border = AatoColors.SurfaceBorder,
                                )
                                .padding(start = 12.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(vertical = 7.dp),
                            ) {
                                if (apiKey.isEmpty()) {
                                    Text(
                                        text = "Paste API key…",
                                        style = AatoTypography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                        color = AatoColors.Muted,
                                    )
                                }
                                BasicTextField(
                                    value = apiKey,
                                    onValueChange = {
                                        apiKey = it
                                        testResult = null
                                        app.prefs.setApiKey(provider, it)
                                    },
                                    singleLine = true,
                                    visualTransformation = if (revealKey) {
                                        VisualTransformation.None
                                    } else {
                                        PasswordVisualTransformation()
                                    },
                                    textStyle = AatoTypography.bodySmall.copy(
                                        color = AatoColors.Ink,
                                        fontFamily = FontFamily.Monospace,
                                    ),
                                    cursorBrush = SolidColor(AatoColors.Primary),
                                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                                    keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() }),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("aato_api_key_input"),
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .size(30.dp)
                                    .clip(CircleShape)
                                    .aatoPress(pressedScale = 0.88f, haptic = true) {
                                        revealKey = !revealKey
                                    }
                                    .testTag("aato_btn_reveal_key"),
                                contentAlignment = Alignment.Center,
                            ) {
                                AnimatedContent(
                                    targetState = revealKey,
                                    transitionSpec = {
                                        fadeIn(tween(AatoMotion.FAST_MS)).togetherWith(fadeOut(tween(AatoMotion.MENU_OUT_MS)))
                                    },
                                    label = "key_visibility_icon",
                                ) { visible ->
                                    if (visible) {
                                        EyeOffIcon(color = AatoColors.SubInk, size = 16.dp)
                                    } else {
                                        EyeIcon(color = AatoColors.SubInk, size = 16.dp)
                                    }
                                }
                            }
                        }

                        val canTest = !testingKey && apiKey.isNotBlank()
                        Box(
                            modifier = Modifier
                                .height(42.dp)
                                .boneSurface(
                                    shape = RoundedCornerShape(12.dp),
                                    background = AatoColors.SurfaceRaised,
                                    border = AatoColors.SurfaceBorder,
                                )
                                .aatoPress(enabled = canTest, pressedScale = 0.94f, haptic = true) {
                                    focusManager.clearFocus()
                                    scope.launch {
                                        testingKey = true
                                        testResult = null
                                        val cfg = app.prefs.toRequestConfig("ses_verify")
                                        val res = withContext(Dispatchers.IO) {
                                            app.providerClient.verifyConnection(cfg)
                                        }
                                        testResult = res.fold(
                                            onSuccess = {
                                                AatoHaptics.confirm(view)
                                                true to it
                                            },
                                            onFailure = {
                                                AatoHaptics.reject(view)
                                                false to (it.message ?: "Connection failed")
                                            },
                                        )
                                        testingKey = false
                                    }
                                }
                                .padding(horizontal = 14.dp)
                                .testTag("aato_btn_test_key"),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (testingKey) {
                                SpinningRefreshGlyph(color = AatoColors.Ink)
                            } else {
                                Text(
                                    text = "Test",
                                    style = AatoTypography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                    color = if (apiKey.isNotBlank()) AatoColors.Ink else AatoColors.Muted,
                                )
                            }
                        }
                    }

                    AnimatedVisibility(
                        visible = testResult != null,
                        enter = fadeIn(tween(AatoMotion.FAST_MS)) +
                            expandVertically(tween(AatoMotion.FAST_MS)),
                        exit = fadeOut(tween(AatoMotion.FAST_MS)) +
                            shrinkVertically(tween(AatoMotion.FAST_MS)),
                    ) {
                        testResult?.let { (ok, msg) ->
                            Text(
                                text = msg,
                                style = AatoTypography.bodySmall.copy(
                                    fontSize = 11.5.sp,
                                    fontFeatureSettings = TABULAR_NUMS,
                                ),
                                color = if (ok) AatoColors.Emerald else AatoColors.Danger,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }

                AatoHairlineDivider(startInset = 0.dp, endInset = 0.dp)

                // Active Model Row -> opens dedicated ModelPickerSheet
                val currentInfo = remember(models, selectedModel) {
                    models.firstOrNull { it.id == selectedModel }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .boneSurface(
                            shape = RoundedCornerShape(13.dp),
                            background = AatoColors.Canvas,
                            border = AatoColors.SurfaceBorder,
                        )
                        .aatoPress(pressedScale = 0.97f, haptic = true, onClick = onOpenModelPicker)
                        .padding(horizontal = 13.dp, vertical = 11.dp)
                        .testTag("aato_btn_model_picker"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = selectedModel.ifBlank { "Choose model…" },
                            style = AatoTypography.labelLarge.copy(
                                fontSize = 13.5.sp,
                                fontFamily = FontFamily.Monospace,
                            ),
                            color = AatoColors.Ink,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = when {
                                loadingModels -> "Refreshing model catalog…"
                                currentInfo != null -> buildString {
                                    append(currentInfo.protocolTag())
                                    if (currentInfo.vision) append(" · Vision")
                                    if (currentInfo.tools) append(" · Tools")
                                }
                                provider == ProviderClient.PROVIDER_CUSTOM -> "Custom endpoint model ID"
                                else -> "Vision & tools · Tap to browse"
                            },
                            style = AatoTypography.bodySmall.copy(fontSize = 11.5.sp),
                            color = AatoColors.SubInk,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    ChevronIcon(direction = "right", color = AatoColors.SubInk, size = 14.dp)
                }

                AatoHairlineDivider(startInset = 0.dp, endInset = 0.dp)

                // Reasoning Effort
                Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                    Text(
                        text = "Reasoning effort",
                        style = AatoTypography.labelMedium.copy(fontSize = 11.5.sp),
                        color = AatoColors.SubInk,
                    )
                    AatoSegmentedControl(
                        options = REASONING_EFFORT_OPTIONS,
                        selectedId = reasoningEffort,
                        onSelect = { app.prefs.reasoningEffort = it },
                        modifier = Modifier.testTag("aato_reasoning_effort"),
                    )
                }
            }
        }

        // Section 4 — SYSTEM (Grouped Bone Card with leading icons + 50dp inset dividers)
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SettingsSectionLabel("SYSTEM")
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .boneSurface(
                        shape = RoundedCornerShape(20.dp),
                        background = AatoColors.Surface,
                        border = AatoColors.SurfaceBorder,
                    ),
            ) {
                SystemActionRow(
                    title = "Voice & Live ASR",
                    subtitle = when {
                        asrEngine == AsrClient.ENGINE_LOCAL_SHERPA && asrReady ->
                            "${LocalAsrModelManager.specFor(asrLocalModelId).name} · On-device neural ASR"
                        asrEngine == AsrClient.ENGINE_LOCAL_SHERPA ->
                            "Download Parakeet 0.6B or pick OpenAI Live / Groq Turbo"
                        asrReady ->
                            "${AsrClient.engineDisplayName(asrEngine)} · ${app.prefs.getAsrModel(asrEngine).ifBlank { "Hands-free ready" }}"
                        else ->
                            "Configure OpenAI Live, Groq Turbo, Deepgram, or Parakeet 0.6B"
                    },
                    badge = if (asrReady) AsrClient.engineDisplayName(asrEngine) else "Setup",
                    onClick = onOpenVoiceAsr,
                    modifier = Modifier.testTag("aato_settings_voice_asr"),
                    icon = {
                        MicIcon(
                            color = if (asrReady) AatoColors.Emerald else AatoColors.Amber,
                            size = 16.dp,
                        )
                    },
                )
                AatoHairlineDivider(startInset = 50.dp)
                SystemActionRow(
                    title = "Control & Banking",
                    subtitle = when {
                        app.prefs.shizukuControlEnabled && shizukuReady -> "No Accessibility (Shizuku) · Safe for GPay & banks"
                        app.prefs.shizukuControlEnabled -> "No Accessibility · Start Shizuku to run tasks"
                        onDemandControl && hasSecureSettings -> "Auto-off when idle · Safe between tasks"
                        !a11yConnected && bankingPausedByUser -> "Paused for banking"
                        autoPauseBanking -> "Standard · Auto-pauses on banking apps"
                        else -> "Switch control mode or pause for banking"
                    },
                    badge = when {
                        shizukuReady || (onDemandControl && hasSecureSettings) || !a11yConnected -> "Safe"
                        autoPauseBanking -> "Auto"
                        else -> null
                    },
                    onClick = onOpenBanking,
                    modifier = Modifier.testTag("aato_settings_banking"),
                    icon = {
                        ShieldIcon(
                            color = if (shizukuReady || (onDemandControl && hasSecureSettings) || !a11yConnected) AatoColors.Emerald else AatoColors.SubInk,
                            size = 16.dp,
                        )
                    },
                )
                AatoHairlineDivider(startInset = 50.dp)
                SystemActionRow(
                    title = "Remote Control (MCP)",
                    subtitle = if (mcpState.running) {
                        mcpState.endpoints.firstOrNull()?.url ?: "Listening on :${mcpState.port}"
                    } else {
                        "Expose Aato tools over LAN, Tailscale, or HTTPS"
                    },
                    badge = if (mcpState.running) "On" else null,
                    onClick = onOpenMcp,
                    modifier = Modifier.testTag("aato_settings_mcp"),
                    icon = {
                        ShareIcon(
                            color = if (mcpState.running) AatoColors.Emerald else AatoColors.SubInk,
                            size = 16.dp,
                        )
                    },
                )
                AatoHairlineDivider(startInset = 50.dp)
                SystemToggleRow(
                    title = "Floating chat orb",
                    subtitle = if (floatingBubble) {
                        "Tap edge orb over any app to open chats"
                    } else {
                        "Only show bar while Aato is working"
                    },
                    checked = floatingBubble,
                    onToggle = {
                        val next = !floatingBubble
                        app.prefs.floatingBubbleEnabled = next
                        AatoAccessibilityService.instance?.overlay?.setBubblePreferenceEnabled(next)
                    },
                    modifier = Modifier.testTag("aato_toggle_floating_orb"),
                    icon = { SparkIcon(color = AatoColors.SubInk, size = 17.dp) },
                )
                AatoHairlineDivider(startInset = 50.dp)
                SystemToggleRow(
                    title = "Visual touch ripples",
                    subtitle = if (touchRipples) {
                        "Show soft tap & swipe markers on screen"
                    } else {
                        "Execute screen gestures without visual markers"
                    },
                    checked = touchRipples,
                    onToggle = { app.prefs.touchRipplesEnabled = !touchRipples },
                    modifier = Modifier.testTag("aato_toggle_touch_ripples"),
                    icon = { TouchControlIcon(color = AatoColors.SubInk, size = 17.dp) },
                )
                AatoHairlineDivider(startInset = 50.dp)
                SystemActionRow(
                    title = "Background reliability",
                    subtitle = if (batteryUnrestricted) {
                        "Battery unrestricted · service stays alive"
                    } else {
                        "Set to Unrestricted so OS doesn't kill Control"
                    },
                    badge = if (batteryUnrestricted) "On" else null,
                    onClick = {
                        ctx.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                    },
                    icon = { BoltIcon(color = AatoColors.SubInk, size = 17.dp) },
                )
                AatoHairlineDivider(startInset = 50.dp)
                SystemActionRow(
                    title = "Allow restricted settings",
                    subtitle = "Open App Info → ⋮ if Screen Control is grayed out",
                    onClick = {
                        ctx.startActivity(
                            Intent(
                                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.fromParts("package", ctx.packageName, null),
                            ),
                        )
                    },
                    modifier = Modifier.testTag("aato_restricted_settings"),
                    icon = { KeyIcon(color = AatoColors.SubInk, size = 16.dp) },
                )
                AatoHairlineDivider(startInset = 50.dp)
                SystemActionRow(
                    title = "Default Digital Assistant",
                    subtitle = if (isDefaultAssistant) {
                        "Active · Hold Power button to summon Aato"
                    } else {
                        "Set as default so holding Power summons Aato"
                    },
                    badge = if (isDefaultAssistant) "On" else null,
                    onClick = {
                        runCatching {
                            assistantRoleLauncher.launch(AatoAssistService.buildRequestAssistantIntent(ctx))
                        }.onFailure {
                            runCatching { ctx.startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS)) }
                        }
                    },
                    modifier = Modifier.testTag("aato_settings_assistant"),
                    icon = {
                        MicIcon(
                            color = if (isDefaultAssistant) AatoColors.Emerald else AatoColors.SubInk,
                            size = 17.dp,
                        )
                    },
                )
                AatoHairlineDivider(startInset = 50.dp)
                SystemActionRow(
                    title = "Setup walkthrough",
                    subtitle = "Replay onboarding & permission setup",
                    onClick = onReplayOnboarding,
                    modifier = Modifier.testTag("aato_settings_replay_onboarding"),
                    icon = { SparkIcon(color = AatoColors.SubInk, size = 16.dp) },
                )
                AatoHairlineDivider(startInset = 50.dp)
                SystemActionRow(
                    title = "Brain, routines & alerts",
                    subtitle = "$memoryFileCount notes · $activeRoutineCount active · $loggedAlertCount alerts",
                    onClick = onOpenMemory,
                    modifier = Modifier.testTag("aato_settings_brain"),
                    icon = { BrainIcon(color = AatoColors.SubInk, size = 17.dp) },
                )
                AatoHairlineDivider(startInset = 50.dp)
                SystemActionRow(
                    title = if (confirmClearChat) "Tap again to clear chat" else "Clear current chat",
                    subtitle = if (confirmClearChat) {
                        "Resets only the active thread (keeps /memory)"
                    } else {
                        "Reset this thread (keeps other chats & /memory)"
                    },
                    badge = if (confirmClearChat) "Confirm" else null,
                    danger = confirmClearChat,
                    onClick = {
                        if (!confirmClearChat) {
                            AatoHaptics.tick(view)
                            confirmClearChat = true
                        } else {
                            AatoHaptics.reject(view)
                            confirmClearChat = false
                            AatoAgentService.resetChat(ctx)
                            onDismiss()
                        }
                    },
                    modifier = Modifier.testTag("aato_settings_clear_chat"),
                    icon = {
                        val iconTint by animateColorAsState(
                            targetValue = if (confirmClearChat) AatoColors.Danger else AatoColors.SubInk,
                            animationSpec = tween(AatoMotion.FAST_MS),
                            label = "clear_chat_icon_tint",
                        )
                        TrashIcon(color = iconTint, size = 16.dp)
                    },
                )
            }
        }

        // Section 7 — UPDATES (Release Channel Switcher + In-App Self-Updater)
        val runUpdateCheck: (String) -> Unit = { channelToCheck ->
            scope.launch {
                updateState = AatoUpdater.UiState.Checking
                val res = runCatching { AatoUpdater.check(channelToCheck) }
                updateState = res.fold(
                    onSuccess = { check ->
                        val latest = check.latest
                        when {
                            latest == null -> AatoUpdater.UiState.Error("No builds published on $channelToCheck yet")
                            check.updateAvailable -> AatoUpdater.UiState.Available(latest)
                            else -> AatoUpdater.UiState.UpToDate(latest.tagName)
                        }
                    },
                    onFailure = { err ->
                        AatoUpdater.UiState.Error(err.message ?: "Update check failed")
                    },
                )
            }
        }

        val runDownloadAndInstall: (UpdateChecker.ReleaseInfo) -> Unit = { release ->
            scope.launch {
                updateState = AatoUpdater.UiState.Downloading(release, 0L, release.apkSizeBytes)
                val res = runCatching {
                    AatoUpdater.downloadAndVerify(
                        ctx = ctx,
                        release = release,
                        onProgress = { dl, total ->
                            updateState = AatoUpdater.UiState.Downloading(release, dl, total)
                        },
                        onVerifying = {
                            updateState = AatoUpdater.UiState.Verifying(release)
                        },
                    )
                }
                res.fold(
                    onSuccess = { apkFile ->
                        AatoHaptics.confirm(view)
                        val launched = AatoUpdater.installApk(ctx, apkFile)
                        updateState = if (launched) {
                            AatoUpdater.UiState.ReadyToInstall(release, apkFile)
                        } else {
                            AatoUpdater.UiState.PermissionNeeded(release, apkFile)
                        }
                    },
                    onFailure = { err ->
                        AatoHaptics.reject(view)
                        updateState = AatoUpdater.UiState.Error(err.message ?: "Download failed")
                    },
                )
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SettingsSectionLabel("UPDATES")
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
                // Version + Channel status row
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "Release channel",
                            style = AatoTypography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                            color = AatoColors.Ink,
                        )
                        Text(
                            text = if (updateChannel == UpdateChecker.CHANNEL_NIGHTLY) {
                                "Installed v${BuildConfig.VERSION_NAME} · Nightly builds from main"
                            } else {
                                "Installed v${BuildConfig.VERSION_NAME} · Signed stable releases"
                            },
                            style = AatoTypography.bodySmall.copy(fontFeatureSettings = TABULAR_NUMS),
                            color = AatoColors.SubInk,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    val dotColor = when (updateState) {
                        is AatoUpdater.UiState.UpToDate -> AatoColors.Emerald
                        is AatoUpdater.UiState.Available,
                        is AatoUpdater.UiState.ReadyToInstall,
                        -> AatoColors.Primary
                        is AatoUpdater.UiState.Error -> AatoColors.Danger
                        else -> AatoColors.Muted
                    }
                    AatoPulsingDot(
                        color = dotColor,
                        pulsing = updateState is AatoUpdater.UiState.Checking ||
                            updateState is AatoUpdater.UiState.Downloading ||
                            updateState is AatoUpdater.UiState.Verifying,
                        size = 7.dp,
                    )
                }

                // Stable | Nightly segmented control
                AatoSegmentedControl(
                    options = UPDATE_CHANNEL_OPTIONS,
                    selectedId = updateChannel,
                    onSelect = { chosen ->
                        app.prefs.updateChannel = chosen
                        runUpdateCheck(chosen)
                    },
                    modifier = Modifier.testTag("aato_update_channel"),
                )

                // Live progress / status line
                val currentUpdate = updateState
                when (currentUpdate) {
                    is AatoUpdater.UiState.Downloading -> {
                        val frac = if (currentUpdate.totalBytes > 0L) {
                            (currentUpdate.downloadedBytes.toFloat() / currentUpdate.totalBytes.toFloat())
                                .coerceIn(0f, 1f)
                        } else {
                            0f
                        }
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(5.dp)
                                    .clip(CircleShape)
                                    .background(AatoColors.SurfaceRaised),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth(fraction = frac.coerceAtLeast(0.04f))
                                        .height(5.dp)
                                        .clip(CircleShape)
                                        .background(AatoColors.Primary),
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = "Downloading ${currentUpdate.release.tagName}",
                                    style = AatoTypography.bodySmall,
                                    color = AatoColors.SubInk,
                                )
                                val dlLabel = if (currentUpdate.totalBytes > 0L) {
                                    "${AatoUpdater.formatSizeMb(currentUpdate.downloadedBytes)} / ${AatoUpdater.formatSizeMb(currentUpdate.totalBytes)}"
                                } else {
                                    AatoUpdater.formatSizeMb(currentUpdate.downloadedBytes)
                                }
                                Text(
                                    text = dlLabel,
                                    style = AatoTypography.bodySmall.copy(fontFeatureSettings = TABULAR_NUMS),
                                    color = AatoColors.SubInk,
                                )
                            }
                        }
                    }

                    is AatoUpdater.UiState.UpToDate -> {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            CheckIcon(color = AatoColors.Emerald, size = 14.dp)
                            Text(
                                text = "Up to date · ${currentUpdate.latestTag}",
                                style = AatoTypography.bodySmall.copy(
                                    fontWeight = FontWeight.Medium,
                                    fontFeatureSettings = TABULAR_NUMS,
                                ),
                                color = AatoColors.Emerald,
                            )
                        }
                    }

                    is AatoUpdater.UiState.Available -> {
                        val sizePart = AatoUpdater.formatSizeMb(currentUpdate.release.apkSizeBytes)
                            .takeIf { it.isNotEmpty() }?.let { " · $it" }.orEmpty()
                        val kindLabel = if (currentUpdate.release.prerelease) "Nightly" else "Stable"
                        Text(
                            text = "New $kindLabel build ready: ${currentUpdate.release.tagName}$sizePart",
                            style = AatoTypography.bodySmall.copy(
                                fontWeight = FontWeight.Medium,
                                fontFeatureSettings = TABULAR_NUMS,
                            ),
                            color = AatoColors.Ink,
                        )
                    }

                    is AatoUpdater.UiState.PermissionNeeded -> {
                        Text(
                            text = "Enable \"Allow from this source\" for Aato, then return to install ${currentUpdate.release.tagName}.",
                            style = AatoTypography.bodySmall,
                            color = AatoColors.SubInk,
                        )
                    }

                    is AatoUpdater.UiState.Error -> {
                        Text(
                            text = currentUpdate.message,
                            style = AatoTypography.bodySmall,
                            color = AatoColors.Danger,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    else -> Unit
                }

                // Action button
                val busy = currentUpdate is AatoUpdater.UiState.Checking ||
                    currentUpdate is AatoUpdater.UiState.Downloading ||
                    currentUpdate is AatoUpdater.UiState.Verifying
                val isPrimary = currentUpdate is AatoUpdater.UiState.Available ||
                    currentUpdate is AatoUpdater.UiState.ReadyToInstall ||
                    currentUpdate is AatoUpdater.UiState.PermissionNeeded
                val buttonLabel = when (currentUpdate) {
                    is AatoUpdater.UiState.Idle -> "Check for updates"
                    is AatoUpdater.UiState.Checking -> "Checking GitHub Releases…"
                    is AatoUpdater.UiState.UpToDate -> "Check again"
                    is AatoUpdater.UiState.Available -> {
                        val sz = AatoUpdater.formatSizeMb(currentUpdate.release.apkSizeBytes)
                        if (sz.isNotEmpty()) "Update to ${currentUpdate.release.tagName} ($sz)"
                        else "Update to ${currentUpdate.release.tagName}"
                    }
                    is AatoUpdater.UiState.Downloading -> {
                        val pct = if (currentUpdate.totalBytes > 0L) {
                            ((currentUpdate.downloadedBytes * 100L) / currentUpdate.totalBytes)
                                .coerceIn(0L, 100L)
                        } else {
                            0L
                        }
                        "Downloading… $pct%"
                    }
                    is AatoUpdater.UiState.Verifying -> "Verifying SHA-256…"
                    is AatoUpdater.UiState.PermissionNeeded -> "Allow app installs"
                    is AatoUpdater.UiState.ReadyToInstall -> "Install ${currentUpdate.release.tagName}"
                    is AatoUpdater.UiState.Error -> "Retry update check"
                }

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(42.dp)
                        .testTag("aato_btn_update_action")
                        .boneSurface(
                            shape = RoundedCornerShape(13.dp),
                            background = if (isPrimary) AatoColors.Primary else AatoColors.SurfaceRaised,
                            border = if (isPrimary) AatoColors.Primary else AatoColors.SurfaceBorder,
                        )
                        .aatoPress(
                            enabled = !busy,
                            pressedScale = 0.97f,
                            haptic = true,
                            onClick = {
                                when (val st = updateState) {
                                    is AatoUpdater.UiState.Available -> runDownloadAndInstall(st.release)
                                    is AatoUpdater.UiState.PermissionNeeded -> {
                                        val ok = AatoUpdater.installApk(ctx, st.apkFile)
                                        if (ok) updateState = AatoUpdater.UiState.ReadyToInstall(st.release, st.apkFile)
                                    }
                                    is AatoUpdater.UiState.ReadyToInstall -> {
                                        if (st.apkFile.isFile) {
                                            val ok = AatoUpdater.installApk(ctx, st.apkFile)
                                            if (!ok) updateState = AatoUpdater.UiState.PermissionNeeded(st.release, st.apkFile)
                                        } else {
                                            runDownloadAndInstall(st.release)
                                        }
                                    }
                                    else -> runUpdateCheck(updateChannel)
                                }
                            },
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = buttonLabel,
                        style = AatoTypography.labelLarge.copy(
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            fontFeatureSettings = TABULAR_NUMS,
                        ),
                        color = if (isPrimary) AatoColors.OnPrimary else AatoColors.Ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        Spacer(Modifier.height(10.dp))
    }
}

@Composable
private fun SettingsSectionLabel(text: String) {
    Text(
        text = text,
        style = AatoTypography.labelSmall,
        color = AatoColors.Muted,
        modifier = Modifier.padding(start = 4.dp),
    )
}

@Composable
private fun ConnectorTile(
    title: String,
    status: String,
    active: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: @Composable (Color) -> Unit,
) {
    val fill by animateColorAsState(
        targetValue = if (active) AatoColors.EmeraldTint else AatoColors.Surface,
        animationSpec = tween(AatoMotion.FAST_MS),
        label = "connector_fill_$title",
    )
    val borderColor by animateColorAsState(
        targetValue = if (active) AatoColors.EmeraldStroke else AatoColors.SurfaceBorder,
        animationSpec = tween(AatoMotion.FAST_MS),
        label = "connector_border_$title",
    )
    val accentTint by animateColorAsState(
        targetValue = if (active) AatoColors.Emerald else AatoColors.SubInk,
        animationSpec = tween(AatoMotion.FAST_MS),
        label = "connector_tint_$title",
    )

    Column(
        modifier = modifier
            .height(74.dp)
            .boneSurface(
                shape = RoundedCornerShape(16.dp),
                background = fill,
                border = borderColor,
                borderWidth = 0.75.dp,
            )
            .aatoPress(pressedScale = 0.95f, haptic = true, onClick = onClick)
            .padding(horizontal = 13.dp, vertical = 11.dp),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            icon(accentTint)
            AatoPulsingDot(
                color = if (active) AatoColors.Emerald else AatoColors.Muted,
                pulsing = false,
                size = 6.dp,
            )
        }
        Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(
                text = title,
                style = AatoTypography.labelLarge.copy(
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                ),
                color = AatoColors.Ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = status,
                style = AatoTypography.bodySmall.copy(
                    fontSize = 11.5.sp,
                    fontFeatureSettings = TABULAR_NUMS,
                ),
                color = accentTint,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun SpinningRefreshGlyph(color: Color) {
    val transition = rememberInfiniteTransition(label = "test_key_spin")
    val angle by transition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 850, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "test_key_angle",
    )
    RefreshIcon(
        color = color,
        size = 16.dp,
        modifier = Modifier.graphicsLayer { rotationZ = angle },
    )
}

@Composable
private fun SystemToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    icon: @Composable () -> Unit,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .aatoPress(pressedScale = 0.99f, onClick = onToggle)
            .padding(horizontal = 14.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier.size(26.dp),
            contentAlignment = Alignment.Center,
        ) {
            icon()
        }
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(
                text = title,
                style = AatoTypography.labelLarge,
                color = AatoColors.Ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = subtitle,
                style = AatoTypography.bodySmall.copy(fontSize = 12.sp),
                color = AatoColors.SubInk,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(12.dp))
        AatoToggle(checked = checked, onToggle = onToggle)
    }
}

@Composable
private fun SystemActionRow(
    title: String,
    subtitle: String,
    badge: String? = null,
    danger: Boolean = false,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: @Composable () -> Unit,
) {
    val titleColor by animateColorAsState(
        targetValue = if (danger) AatoColors.Danger else AatoColors.Ink,
        animationSpec = tween(AatoMotion.FAST_MS),
        label = "sys_row_title_$title",
    )

    Row(
        modifier = modifier
            .fillMaxWidth()
            .aatoPress(pressedScale = 0.99f, haptic = true, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier.size(26.dp),
            contentAlignment = Alignment.Center,
        ) {
            icon()
        }
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(
                text = title,
                style = AatoTypography.labelLarge,
                color = titleColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = subtitle,
                style = AatoTypography.bodySmall.copy(
                    fontSize = 12.sp,
                    fontFeatureSettings = TABULAR_NUMS,
                ),
                color = AatoColors.SubInk,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (badge != null) {
            Spacer(Modifier.width(8.dp))
            Box(
                modifier = Modifier
                    .boneSurface(
                        shape = CircleShape,
                        background = if (danger) AatoColors.DangerTint else AatoColors.EmeraldTint,
                        border = if (danger) AatoColors.DangerStroke else AatoColors.EmeraldStroke,
                    )
                    .padding(horizontal = 9.dp, vertical = 3.dp),
            ) {
                Text(
                    text = badge,
                    style = AatoTypography.labelSmall.copy(letterSpacing = 0.2.sp),
                    color = if (danger) AatoColors.Danger else AatoColors.Emerald,
                )
            }
        }
        Spacer(Modifier.width(8.dp))
        ChevronIcon(color = AatoColors.Muted, size = 13.dp)
    }
}
