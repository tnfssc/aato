package page.sharath.aato.ui

import android.Manifest
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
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
import page.sharath.aato.core.ProviderClient
import page.sharath.aato.service.AatoAccessibilityService
import page.sharath.aato.service.AatoNotificationListener
import page.sharath.aato.ui.theme.AatoColors
import page.sharath.aato.ui.theme.AatoTypography

private val ONBOARDING_PROVIDERS = listOf(
    ProviderClient.PROVIDER_OPENCODE_GO to "OpenCode Go",
    ProviderClient.PROVIDER_OPENCODE_ZEN to "Zen",
    ProviderClient.PROVIDER_OPENROUTER to "OpenRouter",
    ProviderClient.PROVIDER_OPENAI to "OpenAI",
    ProviderClient.PROVIDER_ANTHROPIC to "Anthropic",
    ProviderClient.PROVIDER_GEMINI to "Gemini",
    ProviderClient.PROVIDER_CUSTOM to "Custom",
)

private data class DemoCardSpec(
    val title: String,
    val subtitle: String,
    val prompt: String,
)

private val DEMO_CARDS = listOf(
    DemoCardSpec(
        title = "Check battery & storage in Settings",
        subtitle = "Watch Aato navigate Android Settings autonomously",
        prompt = "Open Settings and check my battery level and storage usage.",
    ),
    DemoCardSpec(
        title = "Summarize recent notifications & calendar",
        subtitle = "Read on-device feeds silently without leaving chat",
        prompt = "Summarize my recent notifications and check my calendar for upcoming events.",
    ),
    DemoCardSpec(
        title = "Introduce yourself & save preferences",
        subtitle = "Personalize /memory/values.md for future tasks",
        prompt = "Introduce yourself briefly and ask me two quick questions so you can save my preferences in /memory/values.md.",
    ),
)

/**
 * Calm, border-rimmed 4-step Obsidian/Alabaster setup wizard:
 * 1. Brain (Provider & live key verify)
 * 2. Hands (Screen control + Restricted Settings helper)
 * 3. Senses (Opt-in local connectors + alert permission)
 * 4. Ready (Curated first live-run demos)
 */
@Composable
fun OnboardingScreen(
    onComplete: () -> Unit,
    onRunDemoPrompt: (String) -> Unit,
    onRequestNotifPermission: () -> Unit,
) {
    val ctx = LocalContext.current
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current
    val app = AatoApp.instance

    val prefsVersion by app.prefs.version.collectAsState()
    val a11yReady by AatoAccessibilityService.connected.collectAsState()
    val notifListenerReady by AatoNotificationListener.connected.collectAsState()

    val selectedProvider = remember(prefsVersion) { app.prefs.provider }
    val hasKey = remember(prefsVersion) { app.prefs.getApiKey(selectedProvider).isNotBlank() }

    var step by remember { mutableIntStateOf(if (hasKey && !a11yReady) 1 else 0) }
    var verifying by remember { mutableStateOf(false) }

    // Refresh runtime permission badges whenever user returns from system dialogs / settings
    var permRefreshTick by remember { mutableIntStateOf(0) }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                permRefreshTick++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val postNotifGranted = remember(permRefreshTick) {
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    }
    val calAndContactsGranted = remember(permRefreshTick) {
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
    }
    val smsGranted = remember(permRefreshTick) {
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_SMS) == PackageManager.PERMISSION_GRANTED
    }

    val calContactsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { result ->
        val granted = result.values.any { it }
        app.prefs.calendarEnabled = result[Manifest.permission.READ_CALENDAR] == true
        app.prefs.contactsEnabled = result[Manifest.permission.READ_CONTACTS] == true
        if (granted) AatoHaptics.confirm(view)
        permRefreshTick++
    }

    val smsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        app.prefs.smsEnabled = granted
        if (granted) AatoHaptics.confirm(view)
        permRefreshTick++
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(AatoColors.Canvas)
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding()
            .padding(horizontal = 22.dp),
    ) {
        // Top chrome: back button + 4-dot progress indicator + Skip
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 12.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(modifier = Modifier.width(64.dp), contentAlignment = Alignment.CenterStart) {
                if (step > 0) {
                    AatoCircleIconButton(
                        onClick = { step = (step - 1).coerceAtLeast(0) },
                        size = 34.dp,
                        contentDescription = "Previous step",
                    ) {
                        ChevronIcon(direction = "left", color = AatoColors.Ink, size = 14.dp)
                    }
                }
            }
            Row(
                modifier = Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                for (i in 0 until 4) {
                    val active = i == step
                    val completed = i < step
                    val width by animateDpAsState(
                        targetValue = if (active) 22.dp else 6.dp,
                        animationSpec = spring(dampingRatio = 0.84f, stiffness = 420f),
                        label = "step_dot_w_$i",
                    )
                    val color by animateColorAsState(
                        targetValue = when {
                            active -> AatoColors.Primary
                            completed -> AatoColors.Emerald
                            else -> AatoColors.Handle
                        },
                        animationSpec = tween(durationMillis = AatoMotion.FAST_MS),
                        label = "step_dot_c_$i",
                    )
                    Box(
                        modifier = Modifier
                            .height(6.dp)
                            .width(width)
                            .clip(CircleShape)
                            .background(color),
                    )
                }
            }
            Box(modifier = Modifier.width(64.dp), contentAlignment = Alignment.CenterEnd) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(99.dp))
                        .aatoPress(pressedScale = 0.94f, haptic = true) { onComplete() }
                        .padding(horizontal = 10.dp, vertical = 6.dp)
                        .testTag("aato_onboarding_skip"),
                ) {
                    Text(
                        text = "Skip",
                        style = AatoTypography.labelLarge,
                        color = AatoColors.SubInk,
                    )
                }
            }
        }

        // Living architectural brand mark
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 6.dp, bottom = 14.dp),
            contentAlignment = Alignment.Center,
        ) {
            AatoOrb(
                running = verifying,
                needsYou = false,
                ready = hasKey || a11yReady,
                size = 52.dp,
            )
        }

        // Zero-overlap Bone horizontal page stack between steps 0..3
        AnimatedContent(
            targetState = step,
            transitionSpec = {
                val forward = targetState > initialState
                val dur = if (forward) AatoMotion.PAGE_PUSH_MS else AatoMotion.PAGE_POP_MS
                val spec = tween<androidx.compose.ui.unit.IntOffset>(durationMillis = dur, easing = AatoMotion.BoneEase)
                slideInHorizontally(spec) { if (forward) it else -it }
                    .togetherWith(slideOutHorizontally(spec) { if (forward) -it else it })
            },
            label = "onboarding_steps",
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) { currentStep ->
            when (currentStep) {
                0 -> BrainStep(
                    provider = selectedProvider,
                    verifying = verifying,
                    onSelectProvider = { prov ->
                        AatoHaptics.softTick(view)
                        app.prefs.provider = prov
                    },
                    onVerifyAndContinue = { keyInput, customBase, customModel, onStatus ->
                        val trimmed = keyInput.trim()
                        if (trimmed.isEmpty()) {
                            onStatus(false, "Enter or paste an API key first.")
                            AatoHaptics.reject(view)
                            return@BrainStep
                        }
                        app.prefs.setApiKey(selectedProvider, trimmed)
                        if (selectedProvider == ProviderClient.PROVIDER_CUSTOM) {
                            if (customBase.isNotBlank()) app.prefs.customBaseUrl = customBase.trim()
                            if (customModel.isNotBlank()) app.prefs.setModel(selectedProvider, customModel.trim())
                        }
                        scope.launch {
                            verifying = true
                            onStatus(null, "Verifying connection…")
                            val result = withContext(Dispatchers.IO) {
                                app.providerClient.verifyConnection(app.prefs.toRequestConfig("onboarding_verify"))
                            }
                            verifying = false
                            result.onSuccess { msg ->
                                val pretty = msg.replace(" (", " · ").removeSuffix(")")
                                onStatus(true, pretty)
                                AatoHaptics.confirm(view)
                                delay(650L)
                                step = 1
                            }.onFailure { err ->
                                onStatus(false, err.message?.take(140) ?: "Connection failed.")
                                AatoHaptics.reject(view)
                            }
                        }
                    },
                    onContinueWithoutVerify = { keyInput, customBase, customModel ->
                        if (keyInput.isNotBlank()) {
                            app.prefs.setApiKey(selectedProvider, keyInput.trim())
                        }
                        if (selectedProvider == ProviderClient.PROVIDER_CUSTOM) {
                            if (customBase.isNotBlank()) app.prefs.customBaseUrl = customBase.trim()
                            if (customModel.isNotBlank()) app.prefs.setModel(selectedProvider, customModel.trim())
                        }
                        AatoHaptics.tick(view)
                        step = 1
                    },
                )

                1 -> HandsStep(
                    a11yReady = a11yReady,
                    onOpenAccessibility = {
                        AatoHaptics.tick(view)
                        ctx.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    },
                    onOpenAppInfo = {
                        AatoHaptics.tick(view)
                        ctx.startActivity(
                            Intent(
                                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.parse("package:${ctx.packageName}"),
                            ),
                        )
                    },
                    onContinue = {
                        AatoHaptics.confirm(view)
                        step = 2
                    },
                )

                2 -> SensesStep(
                    notifListenerReady = notifListenerReady,
                    notificationsEnabled = app.prefs.notificationsEnabled,
                    calAndContactsGranted = calAndContactsGranted,
                    calendarEnabled = app.prefs.calendarEnabled && app.prefs.contactsEnabled,
                    smsGranted = smsGranted,
                    smsEnabled = app.prefs.smsEnabled,
                    postNotifGranted = postNotifGranted,
                    onToggleNotifications = {
                        if (!notifListenerReady) {
                            app.prefs.notificationsEnabled = true
                            ctx.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                        } else {
                            app.prefs.notificationsEnabled = !app.prefs.notificationsEnabled
                        }
                    },
                    onToggleCalContacts = {
                        if (!calAndContactsGranted) {
                            calContactsLauncher.launch(
                                arrayOf(
                                    Manifest.permission.READ_CALENDAR,
                                    Manifest.permission.READ_CONTACTS,
                                ),
                            )
                        } else {
                            val next = !(app.prefs.calendarEnabled && app.prefs.contactsEnabled)
                            app.prefs.calendarEnabled = next
                            app.prefs.contactsEnabled = next
                        }
                    },
                    onToggleSms = {
                        if (!smsGranted) {
                            smsLauncher.launch(Manifest.permission.READ_SMS)
                        } else {
                            app.prefs.smsEnabled = !app.prefs.smsEnabled
                        }
                    },
                    onRequestAlertsPermission = {
                        AatoHaptics.tick(view)
                        onRequestNotifPermission()
                    },
                    onContinue = {
                        AatoHaptics.confirm(view)
                        step = 3
                    },
                )

                else -> ReadyDemoStep(
                    onRunDemo = { prompt ->
                        AatoHaptics.confirm(view)
                        onRunDemoPrompt(prompt)
                    },
                    onOpenBlankChat = {
                        AatoHaptics.confirm(view)
                        onComplete()
                    },
                )
            }
        }
    }
}

@Composable
private fun BrainStep(
    provider: String,
    verifying: Boolean,
    onSelectProvider: (String) -> Unit,
    onVerifyAndContinue: (String, String, String, (Boolean?, String) -> Unit) -> Unit,
    onContinueWithoutVerify: (String, String, String) -> Unit,
) {
    val ctx = LocalContext.current
    val view = LocalView.current
    val app = AatoApp.instance

    var apiKey by remember(provider) { mutableStateOf(app.prefs.getApiKey(provider)) }
    var customBaseUrl by remember(provider) { mutableStateOf(app.prefs.customBaseUrl) }
    var customModel by remember(provider) { mutableStateOf(app.prefs.getModel(provider)) }
    var showKey by remember { mutableStateOf(false) }
    var verifyOk by remember(provider) { mutableStateOf<Boolean?>(null) }
    var verifyMsg by remember(provider) { mutableStateOf("") }

    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = "Connect your brain",
                style = AatoTypography.headlineSmall,
                color = AatoColors.Ink,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = "Bring your own LLM key. Encrypted in Android Keystore and sent only to your chosen provider.",
                style = AatoTypography.bodySmall,
                color = AatoColors.SubInk,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(18.dp))

            // Provider pills
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ONBOARDING_PROVIDERS.forEach { (id, label) ->
                    val selected = id == provider
                    val bg by animateColorAsState(
                        targetValue = if (selected) AatoColors.Primary else AatoColors.Surface,
                        animationSpec = tween(durationMillis = AatoMotion.FAST_MS),
                        label = "prov_bg_$id",
                    )
                    val fg by animateColorAsState(
                        targetValue = if (selected) AatoColors.OnPrimary else AatoColors.Ink,
                        animationSpec = tween(durationMillis = AatoMotion.FAST_MS),
                        label = "prov_fg_$id",
                    )
                    Box(
                        modifier = Modifier
                            .boneSurface(
                                shape = RoundedCornerShape(99.dp),
                                background = bg,
                                border = if (selected) Color.Transparent else AatoColors.SurfaceBorder,
                            )
                            .aatoPress(pressedScale = 0.95f) { onSelectProvider(id) }
                            .padding(horizontal = 14.dp, vertical = 9.dp),
                    ) {
                        Text(
                            text = label,
                            style = AatoTypography.labelMedium,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            color = fg,
                        )
                    }
                }
            }

            Spacer(Modifier.height(14.dp))

            // API Key Bone Card
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .boneSurface(
                        shape = RoundedCornerShape(20.dp),
                        background = AatoColors.Surface,
                        border = AatoColors.SurfaceBorder,
                    )
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "${providerDisplayName(provider).uppercase()} API KEY",
                        style = AatoTypography.labelSmall,
                        color = AatoColors.Muted,
                    )
                    Box(
                        modifier = Modifier
                            .boneSurface(
                                shape = RoundedCornerShape(99.dp),
                                background = AatoColors.SurfaceRaised,
                                border = AatoColors.SurfaceBorder,
                            )
                            .aatoPress(pressedScale = 0.93f, haptic = true) {
                                val cm = ctx.getSystemService(ClipboardManager::class.java)
                                val pasted = cm?.primaryClip?.getItemAt(0)?.coerceToText(ctx)?.toString()?.trim().orEmpty()
                                if (pasted.isNotEmpty()) {
                                    apiKey = pasted
                                    verifyOk = null
                                    verifyMsg = ""
                                }
                            }
                            .padding(horizontal = 11.dp, vertical = 5.dp),
                    ) {
                        Text(
                            text = "Paste",
                            style = AatoTypography.labelMedium,
                            color = AatoColors.Ink,
                        )
                    }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .boneSurface(
                            shape = RoundedCornerShape(14.dp),
                            background = AatoColors.Canvas,
                            border = AatoColors.SurfaceBorder,
                        )
                        .padding(horizontal = 13.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    KeyIcon(color = AatoColors.Muted, size = 16.dp)
                    Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                        if (apiKey.isEmpty()) {
                            Text(
                                text = "Paste API key…",
                                style = AatoTypography.bodyMedium,
                                color = AatoColors.Muted,
                            )
                        }
                        BasicTextField(
                            value = apiKey,
                            onValueChange = {
                                apiKey = it
                                verifyOk = null
                                verifyMsg = ""
                            },
                            singleLine = true,
                            visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            textStyle = AatoTypography.bodyMedium.copy(
                                color = AatoColors.Ink,
                                fontFamily = FontFamily.Monospace,
                            ),
                            cursorBrush = SolidColor(AatoColors.Primary),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("aato_onboarding_key_input"),
                        )
                    }
                    Box(
                        modifier = Modifier
                            .size(30.dp)
                            .clip(CircleShape)
                            .aatoPress(pressedScale = 0.90f, haptic = true) { showKey = !showKey },
                        contentAlignment = Alignment.Center,
                    ) {
                        if (showKey) {
                            EyeOffIcon(color = AatoColors.SubInk, size = 16.dp)
                        } else {
                            EyeIcon(color = AatoColors.SubInk, size = 16.dp)
                        }
                    }
                }

                if (provider == ProviderClient.PROVIDER_CUSTOM) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        OnboardingCompactField(
                            value = customBaseUrl,
                            onValueChange = { customBaseUrl = it },
                            placeholder = "Base URL (e.g. https://api.example.com/v1)",
                        )
                        OnboardingCompactField(
                            value = customModel,
                            onValueChange = { customModel = it },
                            placeholder = "Model ID (e.g. gpt-4o)",
                        )
                    }
                }

                AnimatedVisibility(
                    visible = verifyMsg.isNotEmpty(),
                    enter = expandVertically() + fadeIn(),
                    exit = shrinkVertically() + fadeOut(),
                ) {
                    val statusColor = when (verifyOk) {
                        true -> AatoColors.Emerald
                        false -> AatoColors.Danger
                        null -> AatoColors.SubInk
                    }
                    val statusBg = when (verifyOk) {
                        true -> AatoColors.EmeraldTint
                        false -> AatoColors.DangerTint
                        null -> AatoColors.SurfaceRaised
                    }
                    val statusBorder = when (verifyOk) {
                        true -> AatoColors.EmeraldStroke
                        false -> AatoColors.DangerStroke
                        null -> AatoColors.SurfaceBorder
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .boneSurface(
                                shape = RoundedCornerShape(12.dp),
                                background = statusBg,
                                border = statusBorder,
                            )
                            .padding(horizontal = 12.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        when (verifyOk) {
                            true -> CheckIcon(color = AatoColors.Emerald, size = 14.dp)
                            null -> AatoPulsingDot(color = AatoColors.Emerald, pulsing = true, size = 6.dp)
                            false -> Box(Modifier.size(6.dp).clip(CircleShape).background(AatoColors.Danger))
                        }
                        Text(
                            text = verifyMsg,
                            style = AatoTypography.bodySmall,
                            fontWeight = FontWeight.Medium,
                            color = statusColor,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }

        // Bottom CTA
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 12.dp, bottom = 14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            val canVerify = apiKey.isNotBlank() && !verifying
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp)
                    .boneSurface(
                        shape = RoundedCornerShape(16.dp),
                        background = if (canVerify) AatoColors.Primary else AatoColors.SurfaceRaised,
                        border = if (canVerify) Color.Transparent else AatoColors.SurfaceBorder,
                    )
                    .aatoPress(enabled = canVerify, pressedScale = 0.97f) {
                        onVerifyAndContinue(apiKey, customBaseUrl, customModel) { ok, msg ->
                            verifyOk = ok
                            verifyMsg = msg
                        }
                    }
                    .testTag("aato_onboarding_verify_btn"),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (verifying) "Testing connection…" else "Test & Continue",
                    style = AatoTypography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = if (canVerify) AatoColors.OnPrimary else AatoColors.Muted,
                )
            }
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(99.dp))
                    .aatoPress(pressedScale = 0.95f) {
                        onContinueWithoutVerify(apiKey, customBaseUrl, customModel)
                    }
                    .padding(horizontal = 12.dp, vertical = 6.dp),
            ) {
                Text(
                    text = if (apiKey.isNotBlank()) "Continue without testing" else "I'll add a key later",
                    style = AatoTypography.labelMedium,
                    color = AatoColors.SubInk,
                )
            }
        }
    }
}

@Composable
private fun OnboardingCompactField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(44.dp)
            .boneSurface(
                shape = RoundedCornerShape(12.dp),
                background = AatoColors.Canvas,
                border = AatoColors.SurfaceBorder,
            )
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        if (value.isEmpty()) {
            Text(
                text = placeholder,
                style = AatoTypography.bodySmall,
                color = AatoColors.Muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = true,
            textStyle = AatoTypography.bodySmall.copy(
                color = AatoColors.Ink,
                fontFamily = FontFamily.Monospace,
            ),
            cursorBrush = SolidColor(AatoColors.Primary),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun HandsStep(
    a11yReady: Boolean,
    onOpenAccessibility: () -> Unit,
    onOpenAppInfo: () -> Unit,
    onContinue: () -> Unit,
) {
    val view = LocalView.current
    LaunchedEffect(a11yReady) {
        if (a11yReady) AatoHaptics.confirm(view)
    }

    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = "Give Aato hands",
                style = AatoTypography.headlineSmall,
                color = AatoColors.Ink,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = "Accessibility lets Aato inspect screens and tap for you. Press Volume Down at any instant to stop immediately.",
                style = AatoTypography.bodySmall,
                color = AatoColors.SubInk,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(20.dp))

            if (a11yReady) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .boneSurface(
                            shape = RoundedCornerShape(20.dp),
                            background = AatoColors.EmeraldTint,
                            border = AatoColors.EmeraldStroke,
                        )
                        .padding(18.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .boneSurface(
                                shape = CircleShape,
                                background = AatoColors.Canvas,
                                border = AatoColors.EmeraldStroke,
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        CheckIcon(color = AatoColors.Emerald, size = 16.dp)
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Screen control is active",
                            style = AatoTypography.titleMedium,
                            color = AatoColors.Ink,
                        )
                        Text(
                            text = "Aato Control is connected and ready.",
                            style = AatoTypography.bodySmall,
                            color = AatoColors.SubInk,
                        )
                    }
                }
            } else {
                // Big primary Enable Screen Control button
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(54.dp)
                        .boneSurface(
                            shape = RoundedCornerShape(16.dp),
                            background = AatoColors.Primary,
                            border = Color.Transparent,
                        )
                        .aatoPress(pressedScale = 0.97f, onClick = onOpenAccessibility)
                        .padding(horizontal = 18.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                ) {
                    TouchControlIcon(color = AatoColors.OnPrimary, size = 18.dp)
                    Spacer(Modifier.width(9.dp))
                    Text(
                        text = "Enable Screen Control",
                        style = AatoTypography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = AatoColors.OnPrimary,
                    )
                }

                Spacer(Modifier.height(14.dp))

                // Inline 3-step Restricted Settings Helper card
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .boneSurface(
                            shape = RoundedCornerShape(20.dp),
                            background = AatoColors.Surface,
                            border = AatoColors.SurfaceBorder,
                        )
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "SIDELOADED? RESTRICTED SETTINGS HELPER",
                        style = AatoTypography.labelSmall,
                        color = AatoColors.Muted,
                    )
                    HelperStepRow("1", "Tap Open App Info below")
                    HelperStepRow("2", "Tap ⋮ (top-right) → Allow restricted settings")
                    HelperStepRow("3", "Return to Accessibility and enable Aato Control")

                    Spacer(Modifier.height(2.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(42.dp)
                            .boneSurface(
                                shape = RoundedCornerShape(12.dp),
                                background = AatoColors.SurfaceRaised,
                                border = AatoColors.SurfaceBorder,
                            )
                            .aatoPress(pressedScale = 0.97f, onClick = onOpenAppInfo)
                            .padding(horizontal = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = "Open App Info",
                            style = AatoTypography.labelLarge,
                            color = AatoColors.Ink,
                        )
                        ChevronIcon(direction = "right", color = AatoColors.SubInk, size = 13.dp)
                    }
                }
            }
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 12.dp, bottom = 14.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (a11yReady) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp)
                        .boneSurface(
                            shape = RoundedCornerShape(16.dp),
                            background = AatoColors.Primary,
                            border = Color.Transparent,
                        )
                        .aatoPress(pressedScale = 0.97f, onClick = onContinue),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "Continue",
                        style = AatoTypography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = AatoColors.OnPrimary,
                    )
                }
            } else {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(99.dp))
                        .aatoPress(pressedScale = 0.95f, onClick = onContinue)
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                ) {
                    Text(
                        text = "Set up later",
                        style = AatoTypography.labelLarge,
                        color = AatoColors.SubInk,
                    )
                }
            }
        }
    }
}

@Composable
private fun HelperStepRow(num: String, text: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            modifier = Modifier
                .size(22.dp)
                .boneSurface(
                    shape = CircleShape,
                    background = AatoColors.Canvas,
                    border = AatoColors.SurfaceBorder,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = num,
                style = AatoTypography.labelSmall,
                color = AatoColors.SubInk,
            )
        }
        Text(
            text = text,
            style = AatoTypography.bodySmall,
            color = AatoColors.Ink,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun SensesStep(
    notifListenerReady: Boolean,
    notificationsEnabled: Boolean,
    calAndContactsGranted: Boolean,
    calendarEnabled: Boolean,
    smsGranted: Boolean,
    smsEnabled: Boolean,
    postNotifGranted: Boolean,
    onToggleNotifications: () -> Unit,
    onToggleCalContacts: () -> Unit,
    onToggleSms: () -> Unit,
    onRequestAlertsPermission: () -> Unit,
    onContinue: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = "Optional senses",
                style = AatoTypography.headlineSmall,
                color = AatoColors.Ink,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = "On-device only · zero telemetry",
                style = AatoTypography.labelMedium,
                color = AatoColors.Emerald,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(18.dp))

            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SenseToggleCard(
                    title = "Notifications Ledger",
                    subtitle = if (notifListenerReady) "Recording locally for instant search" else "Log payment, delivery & booking alerts",
                    checked = notifListenerReady && notificationsEnabled,
                    onToggle = onToggleNotifications,
                    icon = { BellIcon(color = AatoColors.Ink, size = 18.dp) },
                )
                SenseToggleCard(
                    title = "Calendar & Contacts",
                    subtitle = if (calAndContactsGranted) "Ready for scheduling & lookups" else "Check upcoming trips, meetings & contacts",
                    checked = calAndContactsGranted && calendarEnabled,
                    onToggle = onToggleCalContacts,
                    icon = { CalendarIcon(color = AatoColors.Ink, size = 18.dp) },
                )
                SenseToggleCard(
                    title = "SMS Messages",
                    subtitle = if (smsGranted) "Local read access granted" else "Summarize bank alerts & delivery texts",
                    checked = smsGranted && smsEnabled,
                    onToggle = onToggleSms,
                    icon = { MessageIcon(color = AatoColors.Ink, size = 18.dp) },
                )

                // Allow Aato Alerts (POST_NOTIFICATIONS)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .boneSurface(
                            shape = RoundedCornerShape(18.dp),
                            background = if (postNotifGranted) AatoColors.EmeraldTint else AatoColors.Surface,
                            border = if (postNotifGranted) AatoColors.EmeraldStroke else AatoColors.SurfaceBorder,
                        )
                        .aatoPress(enabled = !postNotifGranted, pressedScale = 0.98f, onClick = onRequestAlertsPermission)
                        .padding(horizontal = 15.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .boneSurface(
                                shape = CircleShape,
                                background = AatoColors.Canvas,
                                border = AatoColors.SurfaceBorder,
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (postNotifGranted) {
                            CheckIcon(color = AatoColors.Emerald, size = 15.dp)
                        } else {
                            BoltIcon(color = AatoColors.Ink, size = 16.dp)
                        }
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Allow Aato Alerts",
                            style = AatoTypography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = AatoColors.Ink,
                        )
                        Text(
                            text = if (postNotifGranted) "Live progress & approval pings enabled" else "Ping you when tasks finish or need approval",
                            style = AatoTypography.bodySmall,
                            color = AatoColors.SubInk,
                        )
                    }
                    if (!postNotifGranted) {
                        ChevronIcon(direction = "right", color = AatoColors.SubInk, size = 13.dp)
                    }
                }
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 12.dp, bottom = 14.dp)
                .height(52.dp)
                .boneSurface(
                    shape = RoundedCornerShape(16.dp),
                    background = AatoColors.Primary,
                    border = Color.Transparent,
                )
                .aatoPress(pressedScale = 0.97f, onClick = onContinue),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "Continue",
                style = AatoTypography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = AatoColors.OnPrimary,
            )
        }
    }
}

@Composable
private fun SenseToggleCard(
    title: String,
    subtitle: String,
    checked: Boolean,
    onToggle: () -> Unit,
    icon: @Composable () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .boneSurface(
                shape = RoundedCornerShape(18.dp),
                background = AatoColors.Surface,
                border = if (checked) AatoColors.EmeraldStroke else AatoColors.SurfaceBorder,
            )
            .aatoPress(pressedScale = 0.98f, onClick = onToggle)
            .padding(horizontal = 15.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            modifier = Modifier
                .size(34.dp)
                .boneSurface(
                    shape = CircleShape,
                    background = AatoColors.Canvas,
                    border = AatoColors.SurfaceBorder,
                ),
            contentAlignment = Alignment.Center,
        ) {
            icon()
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = AatoTypography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = AatoColors.Ink,
            )
            Text(
                text = subtitle,
                style = AatoTypography.bodySmall,
                color = AatoColors.SubInk,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        AatoToggle(checked = checked, onToggle = onToggle)
    }
}

@Composable
private fun ReadyDemoStep(
    onRunDemo: (String) -> Unit,
    onOpenBlankChat: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = "Ready to roll",
                style = AatoTypography.headlineSmall,
                color = AatoColors.Ink,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = "Try a live task to see Aato in action, or jump straight into a blank chat.",
                style = AatoTypography.bodySmall,
                color = AatoColors.SubInk,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(18.dp))

            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                DEMO_CARDS.forEachIndexed { idx, card ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .boneSurface(
                                shape = RoundedCornerShape(18.dp),
                                background = AatoColors.Surface,
                                border = AatoColors.SurfaceBorder,
                            )
                            .aatoPress(pressedScale = 0.97f, haptic = true) { onRunDemo(card.prompt) }
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(34.dp)
                                .boneSurface(
                                    shape = CircleShape,
                                    background = AatoColors.Canvas,
                                    border = AatoColors.SurfaceBorder,
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            when (idx) {
                                0 -> BoltIcon(color = AatoColors.Ink, size = 16.dp)
                                1 -> BellIcon(color = AatoColors.Ink, size = 16.dp)
                                else -> SparkIcon(color = AatoColors.Ink, size = 16.dp)
                            }
                        }
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = card.title,
                                style = AatoTypography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                color = AatoColors.Ink,
                            )
                            Text(
                                text = card.subtitle,
                                style = AatoTypography.bodySmall,
                                color = AatoColors.SubInk,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        ChevronIcon(direction = "right", color = AatoColors.Muted, size = 13.dp)
                    }
                }
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 12.dp, bottom = 14.dp)
                .height(52.dp)
                .boneSurface(
                    shape = RoundedCornerShape(16.dp),
                    background = AatoColors.Primary,
                    border = Color.Transparent,
                )
                .aatoPress(pressedScale = 0.97f, onClick = onOpenBlankChat)
                .testTag("aato_onboarding_finish"),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "Open Blank Chat",
                style = AatoTypography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = AatoColors.OnPrimary,
            )
        }
    }
}
