package page.sharath.aato.ui

import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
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
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.kyant.capsule.ContinuousRoundedRectangle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import page.sharath.aato.AatoApp
import page.sharath.aato.core.ProviderClient
import page.sharath.aato.service.AatoShadeController
import page.sharath.aato.service.ShizukuControlClient
import page.sharath.aato.service.ShizukuGrantHelper
import page.sharath.aato.ui.theme.AatoColors
import page.sharath.aato.ui.theme.AatoShapes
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

private fun defaultModelHint(provider: String): String = when (provider) {
    ProviderClient.PROVIDER_OPENCODE_GO -> "Default: muse-ember-1.1 (vision + tools)"
    ProviderClient.PROVIDER_OPENCODE_ZEN -> "Default: muse-ember-1.1 (vision + tools)"
    ProviderClient.PROVIDER_OPENROUTER -> "Default: meta/muse-ember-1.1 (vision + tools)"
    ProviderClient.PROVIDER_OPENAI -> "Default: gpt-5-mini (vision + tools)"
    ProviderClient.PROVIDER_ANTHROPIC -> "Default: claude-sonnet-4 (vision + tools)"
    ProviderClient.PROVIDER_GEMINI -> "Default: gemini-2.5-flash (vision + tools)"
    else -> "Any OpenAI-compatible vision endpoint"
}

/**
 * Ultra-clear 2-step Shizuku-first Onboarding:
 * 1. Connect your model (provider + key + live test)
 * 2. Connect Shizuku (live-checked 3-step checklist — zero Accessibility, zero SMS, agent-guided option)
 */
@Composable
fun OnboardingScreen(
    isReplay: Boolean = false,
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
    var shizukuStatus by remember { mutableStateOf(ShizukuGrantHelper.status(ctx)) }
    var shizukuReady by remember { mutableStateOf(ShizukuControlClient.isReady()) }
    var shizukuBusy by remember { mutableStateOf(false) }
    var shizukuFeedback by remember { mutableStateOf<Pair<Boolean, String>?>(null) }

    val selectedProvider = remember(prefsVersion) { app.prefs.provider }
    val hasKey = remember(prefsVersion) { app.prefs.getApiKey(selectedProvider).isNotBlank() }

    var step by remember(isReplay) {
        mutableIntStateOf(if (isReplay) 0 else if (hasKey && !shizukuReady) 1 else 0)
    }
    var verifying by remember { mutableStateOf(false) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                shizukuStatus = ShizukuGrantHelper.status(ctx)
                shizukuReady = ShizukuControlClient.isReady()
                if (shizukuReady) {
                    AatoShadeController.sync(ctx)
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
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
        // Minimal top navigation bar (back + 2-step indicator + Skip)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 12.dp, bottom = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(modifier = Modifier.width(68.dp), contentAlignment = Alignment.CenterStart) {
                if (step > 0) {
                    AatoCircleIconButton(
                        onClick = { step = 0 },
                        size = 36.dp,
                        background = AatoColors.Surface,
                        contentDescription = "Back",
                    ) {
                        ChevronIcon(direction = "left", color = AatoColors.Ink, size = 14.dp)
                    }
                }
            }
            Row(
                modifier = Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                for (i in 0 until 2) {
                    val active = i == step
                    val done = i < step
                    val w by animateDpAsState(
                        targetValue = if (active) 32.dp else 10.dp,
                        animationSpec = spring(dampingRatio = 0.78f, stiffness = 460f),
                        label = "onb_prog_w_$i",
                    )
                    val c by animateColorAsState(
                        targetValue = when {
                            active -> AatoColors.Primary
                            done -> AatoColors.Emerald
                            else -> AatoColors.Handle
                        },
                        animationSpec = tween(AatoMotion.FAST_MS),
                        label = "onb_prog_c_$i",
                    )
                    Box(
                        modifier = Modifier
                            .height(5.dp)
                            .width(w)
                            .clip(CircleShape)
                            .background(c),
                    )
                }
            }
            Box(modifier = Modifier.width(68.dp), contentAlignment = Alignment.CenterEnd) {
                TextButton(
                    onClick = {
                        AatoHaptics.softTick(view)
                        onComplete()
                    },
                    modifier = Modifier.testTag("aato_onboarding_skip"),
                ) {
                    Text(
                        text = if (isReplay) "Close" else "Skip",
                        style = AatoTypography.labelLarge,
                        color = AatoColors.SubInk,
                    )
                }
            }
        }

        AnimatedContent(
            targetState = step,
            transitionSpec = {
                val forward = targetState > initialState
                val dur = if (forward) AatoMotion.PAGE_PUSH_MS else AatoMotion.PAGE_POP_MS
                val spec = tween<androidx.compose.ui.unit.IntOffset>(durationMillis = dur, easing = AatoMotion.BoneEase)
                (slideInHorizontally(spec) { if (forward) it else -it } + fadeIn(tween(dur)))
                    .togetherWith(slideOutHorizontally(spec) { if (forward) -it else it } + fadeOut(tween(140)))
            },
            label = "onboarding_two_step",
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) { currentStep ->
            if (currentStep == 0) {
                ConnectModelStep(
                    provider = selectedProvider,
                    verifying = verifying,
                    onSelectProvider = { prov ->
                        AatoHaptics.softTick(view)
                        app.prefs.provider = prov
                    },
                    onVerifyAndContinue = { keyInput, customBase, customModel, onStatus ->
                        val trimmed = keyInput.trim()
                        if (trimmed.isEmpty()) {
                            onStatus(false, "Paste an API key first.")
                            AatoHaptics.reject(view)
                            return@ConnectModelStep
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
                                onStatus(true, msg.replace(" (", " · ").removeSuffix(")"))
                                AatoHaptics.confirm(view)
                                delay(420L)
                                step = 1
                            }.onFailure { err ->
                                onStatus(false, err.message?.take(140) ?: "Connection failed.")
                                AatoHaptics.reject(view)
                            }
                        }
                    },
                    onContinueWithoutVerify = { keyInput, customBase, customModel ->
                        if (keyInput.isNotBlank()) app.prefs.setApiKey(selectedProvider, keyInput.trim())
                        if (selectedProvider == ProviderClient.PROVIDER_CUSTOM) {
                            if (customBase.isNotBlank()) app.prefs.customBaseUrl = customBase.trim()
                            if (customModel.isNotBlank()) app.prefs.setModel(selectedProvider, customModel.trim())
                        }
                        step = 1
                    },
                )
            } else {
                ConnectShizukuStep(
                    isReplay = isReplay,
                    shizukuStatus = shizukuStatus,
                    shizukuReady = shizukuReady,
                    shizukuBusy = shizukuBusy,
                    shizukuFeedback = shizukuFeedback,
                    onInstallShizuku = {
                        runCatching {
                            ctx.startActivity(
                                Intent(
                                    Intent.ACTION_VIEW,
                                    Uri.parse("https://shizuku.rikka.app/download/"),
                                ),
                            )
                        }
                    },
                    onOpenShizuku = {
                        ctx.packageManager.getLaunchIntentForPackage(ShizukuGrantHelper.SHIZUKU_PKG)
                            ?.let { ctx.startActivity(it) }
                    },
                    onConnectShizuku = {
                        shizukuBusy = true
                        shizukuFeedback = null
                        onRequestNotifPermission()
                        ShizukuGrantHelper.connectShizuku(ctx) { ok, msg ->
                            shizukuBusy = false
                            shizukuFeedback = ok to msg
                            shizukuStatus = ShizukuGrantHelper.status(ctx)
                            shizukuReady = ShizukuControlClient.isReady()
                            if (ok) {
                                AatoShadeController.sync(ctx)
                                AatoHaptics.confirm(view)
                            } else {
                                AatoHaptics.reject(view)
                            }
                        }
                    },
                    onLaunchChat = {
                        onRequestNotifPermission()
                        AatoShadeController.sync(ctx)
                        AatoHaptics.confirm(view)
                        onComplete()
                    },
                    onRunStarter = { prompt ->
                        onRequestNotifPermission()
                        AatoShadeController.sync(ctx)
                        AatoHaptics.confirm(view)
                        onRunDemoPrompt(prompt)
                    },
                )
            }
        }
    }
}

@Composable
private fun ConnectModelStep(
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
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                AatoOrb(
                    running = verifying,
                    needsYou = false,
                    ready = apiKey.isNotBlank(),
                    size = 54.dp,
                )
                Text(
                    text = "Meet aato.",
                    style = AatoTypography.displaySmall,
                    fontSize = 34.sp,
                    lineHeight = 38.sp,
                    color = AatoColors.Ink,
                )
                Text(
                    text = "Your phone, on autopilot. Bring your own API key — encrypted locally on-device, zero telemetry.",
                    style = AatoTypography.bodyMedium,
                    color = AatoColors.SubInk,
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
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
                            animationSpec = tween(AatoMotion.FAST_MS),
                            label = "onb_prov_bg_$id",
                        )
                        val fg by animateColorAsState(
                            targetValue = if (selected) AatoColors.OnPrimary else AatoColors.Ink,
                            animationSpec = tween(AatoMotion.FAST_MS),
                            label = "onb_prov_fg_$id",
                        )
                        Box(
                            modifier = Modifier
                                .boneSurface(shape = AatoShapes.Small, background = bg)
                                .aatoPress(pressedScale = 0.95f) { onSelectProvider(id) }
                                .padding(horizontal = 15.dp, vertical = 10.dp),
                        ) {
                            Text(
                                text = label,
                                style = AatoTypography.labelLarge,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                color = fg,
                            )
                        }
                    }
                }
                Text(
                    text = defaultModelHint(provider),
                    style = AatoTypography.bodySmall,
                    color = AatoColors.Muted,
                )
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .boneSurface(shape = AatoShapes.Large, background = AatoColors.Surface)
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "${providerDisplayName(provider)} API key",
                        style = AatoTypography.titleMedium,
                        color = AatoColors.Ink,
                    )
                    AatoTonalButton(
                        onClick = {
                            val cm = ctx.getSystemService(ClipboardManager::class.java)
                            val pasted = cm?.primaryClip?.getItemAt(0)?.coerceToText(ctx)?.toString()?.trim().orEmpty()
                            if (pasted.isNotEmpty()) {
                                apiKey = pasted
                                verifyOk = null
                                verifyMsg = ""
                            }
                        },
                        height = 34.dp,
                        shape = AatoShapes.ExtraSmall,
                    ) {
                        Text(
                            text = "Paste",
                            style = AatoTypography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(50.dp)
                        .boneSurface(shape = AatoShapes.Small, background = AatoColors.Canvas)
                        .padding(horizontal = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    KeyIcon(color = AatoColors.Muted, size = 16.dp)
                    Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                        if (apiKey.isEmpty()) {
                            Text(
                                text = "sk-…",
                                style = AatoTypography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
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
                            .size(32.dp)
                            .clip(CircleShape)
                            .aatoPress(pressedScale = 0.90f, haptic = true) { showKey = !showKey },
                        contentAlignment = Alignment.Center,
                    ) {
                        if (showKey) EyeOffIcon(color = AatoColors.SubInk, size = 16.dp)
                        else EyeIcon(color = AatoColors.SubInk, size = 16.dp)
                    }
                }

                if (provider == ProviderClient.PROVIDER_CUSTOM) {
                    OnboardingInputField(
                        value = customBaseUrl,
                        onValueChange = { customBaseUrl = it },
                        placeholder = "Base URL (https://api.example.com/v1)",
                    )
                    OnboardingInputField(
                        value = customModel,
                        onValueChange = { customModel = it },
                        placeholder = "Model ID (e.g. gpt-4o)",
                    )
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
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .boneSurface(shape = AatoShapes.ExtraSmall, background = statusBg)
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (verifyOk == true) CheckIcon(color = AatoColors.Emerald, size = 14.dp)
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

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 12.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            val canVerify = apiKey.isNotBlank() && !verifying
            AatoPrimaryButton(
                onClick = {
                    onVerifyAndContinue(apiKey, customBaseUrl, customModel) { ok, msg ->
                        verifyOk = ok
                        verifyMsg = msg
                    }
                },
                enabled = canVerify,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("aato_onboarding_verify_btn"),
            ) {
                if (verifying) {
                    CircularProgressIndicator(
                        color = AatoColors.OnPrimary,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(10.dp))
                }
                Text(
                    text = if (verifying) "Testing connection…" else "Test & Continue",
                    style = AatoTypography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            TextButton(
                onClick = {
                    AatoHaptics.softTick(view)
                    onContinueWithoutVerify(apiKey, customBaseUrl, customModel)
                },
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
private fun ConnectShizukuStep(
    isReplay: Boolean,
    shizukuStatus: ShizukuGrantHelper.Status,
    shizukuReady: Boolean,
    shizukuBusy: Boolean,
    shizukuFeedback: Pair<Boolean, String>?,
    onInstallShizuku: () -> Unit,
    onOpenShizuku: () -> Unit,
    onConnectShizuku: () -> Unit,
    onLaunchChat: () -> Unit,
    onRunStarter: (String) -> Unit,
) {
    val installed = shizukuStatus != ShizukuGrantHelper.Status.NOT_INSTALLED
    val running = shizukuStatus == ShizukuGrantHelper.Status.READY

    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = if (shizukuReady) "You're all set." else "Connect Shizuku.",
                    style = AatoTypography.displaySmall,
                    fontSize = 32.sp,
                    lineHeight = 36.sp,
                    color = AatoColors.Ink,
                )
                Text(
                    text = if (shizukuReady) {
                        "Zero Accessibility needed — safe with GPay and banking apps. Your live dock is ready in the notification shade."
                    } else {
                        "aato controls apps cleanly via Shizuku with zero Accessibility Service, so GPay and banking apps stay happy."
                    },
                    style = AatoTypography.bodyMedium,
                    color = AatoColors.SubInk,
                )
            }

            // Live 3-step checklist card
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .boneSurface(
                        shape = AatoShapes.Large,
                        background = if (shizukuReady) AatoColors.EmeraldTint else AatoColors.Surface,
                    )
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                ShizukuCheckRow(
                    number = "1",
                    title = "Install Shizuku",
                    subtitle = if (installed) "Installed" else "Free open-source helper from RikkaApps",
                    done = installed,
                )
                AatoHairlineDivider(startInset = 36.dp, endInset = 0.dp)
                ShizukuCheckRow(
                    number = "2",
                    title = "Start Shizuku",
                    subtitle = if (running) {
                        "Service is running"
                    } else {
                        "Open Shizuku → Start via Wireless Debugging"
                    },
                    done = running,
                )
                AatoHairlineDivider(startInset = 36.dp, endInset = 0.dp)
                ShizukuCheckRow(
                    number = "3",
                    title = "Allow aato",
                    subtitle = if (shizukuReady) {
                        "Connected · Shade dock active"
                    } else {
                        "Tap Connect below and choose Allow all the time"
                    },
                    done = shizukuReady,
                )

                if (!shizukuReady) {
                    Spacer(Modifier.height(2.dp))
                    when {
                        !installed -> {
                            AatoPrimaryButton(
                                onClick = onInstallShizuku,
                                modifier = Modifier.fillMaxWidth(),
                                height = 48.dp,
                            ) {
                                Text("Get Shizuku", style = AatoTypography.labelLarge, fontWeight = FontWeight.SemiBold)
                            }
                        }
                        !running -> {
                            AatoPrimaryButton(
                                onClick = onOpenShizuku,
                                modifier = Modifier.fillMaxWidth(),
                                height = 48.dp,
                            ) {
                                Text("Open Shizuku", style = AatoTypography.labelLarge, fontWeight = FontWeight.SemiBold)
                            }
                        }
                        else -> {
                            AatoPrimaryButton(
                                onClick = onConnectShizuku,
                                enabled = !shizukuBusy,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("aato_onboarding_connect_shizuku"),
                                height = 48.dp,
                            ) {
                                Text(
                                    text = if (shizukuBusy) "Connecting…" else "Connect Shizuku",
                                    style = AatoTypography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }
                    }
                }

                shizukuFeedback?.let { (ok, msg) ->
                    Text(
                        text = msg,
                        style = AatoTypography.bodySmall,
                        color = if (ok) AatoColors.Emerald else AatoColors.Amber,
                    )
                }
            }

            if (shizukuReady) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Try your first run",
                        style = AatoTypography.labelMedium,
                        color = AatoColors.Muted,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .boneSurface(shape = ContinuousRoundedRectangle(18.dp), background = AatoColors.Surface)
                                .aatoPress(pressedScale = 0.96f, haptic = true) {
                                    onRunStarter("Open Settings and check my battery level and free storage.")
                                }
                                .padding(14.dp),
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Text("Battery & storage", style = AatoTypography.labelLarge, fontWeight = FontWeight.SemiBold, color = AatoColors.Ink)
                                Text("Navigate Settings live", style = AatoTypography.bodySmall, color = AatoColors.SubInk)
                            }
                        }
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .boneSurface(shape = ContinuousRoundedRectangle(18.dp), background = AatoColors.Surface)
                                .aatoPress(pressedScale = 0.96f, haptic = true) {
                                    onRunStarter("Walk me through what you can do and check which permissions or connectors would be helpful to turn on.")
                                }
                                .padding(14.dp),
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Text("Guided tour", style = AatoTypography.labelLarge, fontWeight = FontWeight.SemiBold, color = AatoColors.Ink)
                                Text("Let aato set things up", style = AatoTypography.bodySmall, color = AatoColors.SubInk)
                            }
                        }
                    }
                }
            }
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 12.dp, bottom = 14.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            AatoPrimaryButton(
                onClick = onLaunchChat,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("aato_onboarding_launch_btn"),
            ) {
                Text(
                    text = when {
                        isReplay && shizukuReady -> "Done"
                        shizukuReady -> "Start chatting"
                        else -> "Open chat — aato can guide me"
                    },
                    style = AatoTypography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}

@Composable
private fun ShizukuCheckRow(
    number: String,
    title: String,
    subtitle: String,
    done: Boolean,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            modifier = Modifier
                .size(26.dp)
                .clip(CircleShape)
                .background(if (done) AatoColors.Emerald else AatoColors.SurfaceRaised),
            contentAlignment = Alignment.Center,
        ) {
            if (done) {
                CheckIcon(color = Color.White, size = 13.dp)
            } else {
                Text(
                    text = number,
                    style = AatoTypography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = AatoColors.SubInk,
                )
            }
        }
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                style = AatoTypography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                color = AatoColors.Ink,
            )
            Text(
                text = subtitle,
                style = AatoTypography.bodySmall,
                color = if (done) AatoColors.Emerald else AatoColors.SubInk,
            )
        }
    }
}

@Composable
private fun OnboardingInputField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(46.dp)
            .boneSurface(shape = AatoShapes.Small, background = AatoColors.Canvas)
            .padding(horizontal = 14.dp),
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
