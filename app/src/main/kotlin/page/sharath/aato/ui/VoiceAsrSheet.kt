package page.sharath.aato.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import page.sharath.aato.AatoApp
import page.sharath.aato.core.AsrClient
import page.sharath.aato.core.AudioInputSelector
import page.sharath.aato.core.ProviderClient
import page.sharath.aato.service.AatoVoiceController
import page.sharath.aato.service.AudioInputRouter
import page.sharath.aato.service.LocalAsrModelManager
import page.sharath.aato.ui.theme.AatoColors
import page.sharath.aato.ui.theme.AatoTypography
import page.sharath.aato.ui.theme.TABULAR_NUMS
import java.util.Locale

private val ASR_ENGINES = listOf(
    AsrClient.ENGINE_OPENAI_REALTIME to "OpenAI Live",
    AsrClient.ENGINE_GROQ to "Groq Turbo",
    AsrClient.ENGINE_LOCAL_SHERPA to "On-Device AI",
    AsrClient.ENGINE_DEEPGRAM to "Deepgram",
    AsrClient.ENGINE_OPENAI_HTTP to "OpenAI API",
    AsrClient.ENGINE_CUSTOM to "Custom",
    AsrClient.ENGINE_SYSTEM to "System",
)

private val SILENCE_PRESETS = listOf(
    "350" to "Fast",
    "480" to "Balanced",
    "850" to "Relaxed",
)

private val LANGUAGE_OPTIONS = listOf(
    "auto" to "Auto",
    "en" to "EN",
    "hi" to "HI",
    "es" to "ES",
    "fr" to "FR",
    "de" to "DE",
    "ja" to "JA",
    "ar" to "AR",
)

private fun curatedModelsForAsr(engine: String): List<String> = when (engine) {
    AsrClient.ENGINE_OPENAI_REALTIME -> listOf("gpt-4o-mini-transcribe", "gpt-4o-transcribe")
    AsrClient.ENGINE_GROQ -> listOf("whisper-large-v3-turbo", "whisper-large-v3")
    AsrClient.ENGINE_OPENAI_HTTP -> listOf("gpt-4o-mini-transcribe", "gpt-4o-transcribe", "whisper-1")
    AsrClient.ENGINE_DEEPGRAM -> listOf("nova-3", "nova-2")
    else -> emptyList()
}

private fun engineSubtitle(engine: String): String = when (engine) {
    AsrClient.ENGINE_OPENAI_REALTIME -> "Live WebSocket streaming · sub-250ms partials & server VAD"
    AsrClient.ENGINE_GROQ -> "Whisper Large v3 Turbo over HTTP/2 · ~200ms per utterance"
    AsrClient.ENGINE_LOCAL_SHERPA -> "Downloadable neural ASR (Parakeet 0.6B / Moonshine) · 100% offline"
    AsrClient.ENGINE_DEEPGRAM -> "Nova-3 WebSocket streaming · ultra-low latency endpointing"
    AsrClient.ENGINE_OPENAI_HTTP -> "OpenAI /v1/audio/transcriptions · high accuracy"
    AsrClient.ENGINE_CUSTOM -> "Any OpenAI-compatible /v1/audio/transcriptions server"
    else -> "Android built-in SpeechRecognizer fallback"
}

/**
 * Bone-crafted Voice & ASR configuration sheet supporting ultra-fast Cloud Streaming ASR
 * (OpenAI Realtime, Groq Whisper Turbo, Deepgram Nova-3, Custom) AND downloadable big on-device
 * neural ASR models (NVIDIA Parakeet TDT 0.6B & Moonshine Base INT8 via sherpa-onnx),
 * plus live end-to-end mic test and Hands-Free Live Voice controls.
 */
@Composable
fun VoiceAsrSheet(
    canGoBack: Boolean = true,
    onBack: () -> Unit = {},
    @Suppress("UNUSED_PARAMETER") onDismiss: () -> Unit = {},
) {
    val ctx = LocalContext.current
    val view = LocalView.current
    val focusManager = LocalFocusManager.current
    val app = AatoApp.instance
    val scope = rememberCoroutineScope()
    val scrollState = rememberScrollState()

    val prefsVersion by app.prefs.version.collectAsState()
    val downloadState by app.localAsrModels.downloadState.collectAsState()
    val localCatalogVersion by app.localAsrModels.catalogVersion.collectAsState()

    val engine = remember(prefsVersion) { app.prefs.asrEngine }
    val selectedModel = remember(engine, prefsVersion) { app.prefs.getAsrModel(engine) }
    val selectedLocalId = remember(prefsVersion) { app.prefs.asrLocalModelId }
    val silenceMs = remember(prefsVersion) { app.prefs.asrSilenceMs }
    val language = remember(prefsVersion) { app.prefs.asrLanguage }
    val micDevicePref = remember(prefsVersion) { app.prefs.asrMicDevice }
    val powerSkydiveVoice = remember(prefsVersion) { app.prefs.powerButtonSkydiveVoice }
    val hasSharedOpenAiKey = remember(prefsVersion) { app.prefs.getApiKey(ProviderClient.PROVIDER_OPENAI).isNotBlank() }
    val hasDedicatedKey = remember(engine, prefsVersion) { app.prefs.hasDedicatedAsrKey(engine) }

    var apiKeyInput by remember(engine) {
        mutableStateOf(if (app.prefs.hasDedicatedAsrKey(engine)) app.prefs.getAsrApiKey(engine) else "")
    }
    var customUrlInput by remember(prefsVersion) { mutableStateOf(app.prefs.asrCustomBaseUrl) }
    var modelInput by remember(engine) { mutableStateOf(app.prefs.getAsrModel(engine)) }
    var revealKey by remember { mutableStateOf(false) }

    var testingConn by remember { mutableStateOf(false) }
    var testConnResult by remember { mutableStateOf<Pair<Boolean, String>?>(null) }

    var micGranted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED,
        )
    }
    var btAudioGranted by remember {
        mutableStateOf(AudioInputRouter.hasBluetoothConnectPermission(ctx))
    }
    var availableMics by remember(ctx, btAudioGranted) {
        mutableStateOf(AudioInputRouter.listAvailableMicrophones(ctx))
    }

    DisposableEffect(ctx) {
        val obs = AudioInputRouter.registerDeviceObserver(ctx) {
            availableMics = AudioInputRouter.listAvailableMicrophones(ctx)
        }
        onDispose { runCatching { obs.close() } }
    }

    val micPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        micGranted = results[Manifest.permission.RECORD_AUDIO] == true ||
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        btAudioGranted = results[Manifest.permission.BLUETOOTH_CONNECT] == true ||
            AudioInputRouter.hasBluetoothConnectPermission(ctx)
        availableMics = AudioInputRouter.listAvailableMicrophones(ctx)
    }

    // Live in-sheet mic test bench
    var testListening by remember { mutableStateOf(false) }
    var testRms by remember { mutableFloatStateOf(0f) }
    var testStatus by remember { mutableStateOf("") }
    var testTranscript by remember { mutableStateOf("") }
    var testLatencyMs by remember { mutableStateOf<Long?>(null) }
    var testSpeechStartedAt by remember { mutableStateOf(0L) }

    val testVoiceController = remember(ctx) {
        AatoVoiceController(
            context = ctx,
            mode = AatoVoiceController.Mode.SINGLE_UTTERANCE,
            onPartial = { partial ->
                testTranscript = partial
            },
            onFinal = { finalText ->
                testTranscript = finalText
                if (testSpeechStartedAt > 0L) {
                    testLatencyMs = (System.currentTimeMillis() - testSpeechStartedAt).coerceAtLeast(1L)
                }
                testStatus = "Ready"
                AatoHaptics.confirm(view)
            },
            onRms = { rms -> testRms = rms },
            onStateChanged = { active ->
                testListening = active
                if (!active) testRms = 0f
            },
            onError = { err ->
                testStatus = err
                AatoHaptics.reject(view)
            },
            onStatus = { status ->
                testStatus = status
                if (status.contains("Transcribing", ignoreCase = true) || status.contains("Hearing", ignoreCase = true)) {
                    testSpeechStartedAt = System.currentTimeMillis()
                }
            },
        )
    }

    DisposableEffect(testVoiceController) {
        onDispose { testVoiceController.destroy() }
    }

    val isReady = remember(engine, prefsVersion, localCatalogVersion) {
        when (engine) {
            AsrClient.ENGINE_LOCAL_SHERPA -> app.localAsrModels.isInstalled(selectedLocalId)
            AsrClient.ENGINE_SYSTEM -> true
            AsrClient.ENGINE_CUSTOM -> app.prefs.asrCustomBaseUrl.isNotBlank()
            else -> app.prefs.getAsrApiKey(engine).isNotBlank()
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
                AatoCircleIconButton(
                    onClick = onBack,
                    size = 34.dp,
                    contentDescription = "Back",
                ) {
                    ChevronIcon(direction = "left", color = AatoColors.Ink, size = 14.dp)
                }
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Voice & ASR",
                    style = AatoTypography.titleLarge,
                    color = AatoColors.Ink,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    AatoPulsingDot(
                        color = if (isReady) AatoColors.Emerald else AatoColors.Amber,
                        pulsing = testListening || downloadState is LocalAsrModelManager.DownloadState.Downloading,
                        size = 6.dp,
                    )
                    Text(
                        text = buildString {
                            append(AsrClient.engineDisplayName(engine))
                            when {
                                engine == AsrClient.ENGINE_LOCAL_SHERPA -> {
                                    val spec = LocalAsrModelManager.specFor(selectedLocalId)
                                    append(" · ")
                                    append(if (isReady) spec.name else "Download required")
                                }
                                engine == AsrClient.ENGINE_SYSTEM -> append(" · Device default")
                                isReady -> append(" · ").append(selectedModel.ifBlank { "Ready" })
                                else -> append(" · Setup needed")
                            }
                        },
                        style = AatoTypography.bodySmall.copy(fontFeatureSettings = TABULAR_NUMS),
                        color = if (isReady) AatoColors.Emerald else AatoColors.Amber,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        // Section 1 — ASR ENGINE
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            VoiceSectionLabel("SPEECH-TO-TEXT ENGINE")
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
                // Horizontal engine pills
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    for ((id, label) in ASR_ENGINES) {
                        androidx.compose.runtime.key(id) {
                            val isSelected = engine == id
                            val pillBg = if (isSelected) AatoColors.Primary else AatoColors.Canvas
                            val pillBorder = if (isSelected) Color.Transparent else AatoColors.SurfaceBorder
                            val pillText = if (isSelected) AatoColors.OnPrimary else AatoColors.SubInk
                            Box(
                                modifier = Modifier
                                    .boneSurface(
                                        shape = CircleShape,
                                        background = pillBg,
                                        border = pillBorder,
                                    )
                                    .aatoPress(pressedScale = 0.95f, haptic = true) {
                                        if (!isSelected) {
                                            testConnResult = null
                                            app.prefs.asrEngine = id
                                        }
                                    }
                                    .padding(horizontal = 13.dp, vertical = 8.dp)
                                    .testTag("aato_asr_engine_$id"),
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
                }

                Text(
                    text = engineSubtitle(engine),
                    style = AatoTypography.bodySmall,
                    color = AatoColors.SubInk,
                )

                // Cloud Engine Configuration
                AnimatedVisibility(
                    visible = AsrClient.isCloudEngine(engine),
                    enter = fadeIn(tween(AatoMotion.FAST_MS)) + expandVertically(tween(AatoMotion.PAGE_PUSH_MS)),
                    exit = fadeOut(tween(AatoMotion.FAST_MS)) + shrinkVertically(tween(AatoMotion.PAGE_POP_MS)),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        // Custom Base URL
                        if (engine == AsrClient.ENGINE_CUSTOM) {
                            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                Text(
                                    text = "Transcription endpoint URL",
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
                                    if (customUrlInput.isEmpty()) {
                                        Text(
                                            text = "https://api.example.com/v1/audio/transcriptions",
                                            style = AatoTypography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                            color = AatoColors.Muted,
                                        )
                                    }
                                    BasicTextField(
                                        value = customUrlInput,
                                        onValueChange = {
                                            customUrlInput = it
                                            testConnResult = null
                                            app.prefs.asrCustomBaseUrl = it
                                        },
                                        singleLine = true,
                                        textStyle = AatoTypography.bodySmall.copy(
                                            color = AatoColors.Ink,
                                            fontFamily = FontFamily.Monospace,
                                        ),
                                        cursorBrush = SolidColor(AatoColors.Primary),
                                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                                        keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() }),
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }
                            }
                        }

                        // Model quick-chips + input
                        val curated = remember(engine) { curatedModelsForAsr(engine) }
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = "ASR Model",
                                style = AatoTypography.labelMedium.copy(fontSize = 11.5.sp),
                                color = AatoColors.SubInk,
                            )
                            if (curated.isNotEmpty()) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    for (m in curated) {
                                        val active = modelInput.trim() == m
                                        Box(
                                            modifier = Modifier
                                                .boneSurface(
                                                    shape = RoundedCornerShape(10.dp),
                                                    background = if (active) AatoColors.SurfaceRaised else AatoColors.Canvas,
                                                    border = if (active) AatoColors.Primary.copy(alpha = 0.5f) else AatoColors.SurfaceBorder,
                                                )
                                                .aatoPress(pressedScale = 0.95f, haptic = true) {
                                                    modelInput = m
                                                    app.prefs.setAsrModel(engine, m)
                                                }
                                                .padding(horizontal = 10.dp, vertical = 6.dp),
                                        ) {
                                            Text(
                                                text = m,
                                                style = AatoTypography.bodySmall.copy(
                                                    fontFamily = FontFamily.Monospace,
                                                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                                ),
                                                color = if (active) AatoColors.Ink else AatoColors.SubInk,
                                            )
                                        }
                                    }
                                }
                            } else {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .boneSurface(
                                            shape = RoundedCornerShape(12.dp),
                                            background = AatoColors.Canvas,
                                            border = AatoColors.SurfaceBorder,
                                        )
                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                ) {
                                    if (modelInput.isEmpty()) {
                                        Text(
                                            text = "whisper-large-v3-turbo",
                                            style = AatoTypography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                            color = AatoColors.Muted,
                                        )
                                    }
                                    BasicTextField(
                                        value = modelInput,
                                        onValueChange = {
                                            modelInput = it
                                            app.prefs.setAsrModel(engine, it)
                                        },
                                        singleLine = true,
                                        textStyle = AatoTypography.bodySmall.copy(
                                            color = AatoColors.Ink,
                                            fontFamily = FontFamily.Monospace,
                                        ),
                                        cursorBrush = SolidColor(AatoColors.Primary),
                                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                                        keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() }),
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }
                            }
                        }

                        // API Key + Test button
                        val isOpenAiEngine = engine == AsrClient.ENGINE_OPENAI_REALTIME || engine == AsrClient.ENGINE_OPENAI_HTTP
                        val reusingOpenAiKey = isOpenAiEngine && !hasDedicatedKey && hasSharedOpenAiKey
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = if (reusingOpenAiKey) "API Key (using your saved OpenAI key)" else "API Key",
                                style = AatoTypography.labelMedium.copy(fontSize = 11.5.sp),
                                color = if (reusingOpenAiKey) AatoColors.Emerald else AatoColors.SubInk,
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
                                        if (apiKeyInput.isEmpty()) {
                                            Text(
                                                text = when {
                                                    reusingOpenAiKey -> "Saved OpenAI key active (optional override)"
                                                    engine == AsrClient.ENGINE_GROQ -> "gsk_…"
                                                    engine == AsrClient.ENGINE_DEEPGRAM -> "Deepgram API key…"
                                                    engine == AsrClient.ENGINE_CUSTOM -> "Optional bearer token…"
                                                    else -> "sk-…"
                                                },
                                                style = AatoTypography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                                color = AatoColors.Muted,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                        BasicTextField(
                                            value = apiKeyInput,
                                            onValueChange = {
                                                apiKeyInput = it
                                                testConnResult = null
                                                app.prefs.setAsrApiKey(engine, it)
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
                                                .testTag("aato_asr_api_key"),
                                        )
                                    }
                                    Box(
                                        modifier = Modifier
                                            .size(30.dp)
                                            .clip(CircleShape)
                                            .aatoPress(pressedScale = 0.88f, haptic = true) {
                                                revealKey = !revealKey
                                            },
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        AnimatedContent(
                                            targetState = revealKey,
                                            transitionSpec = {
                                                fadeIn(tween(AatoMotion.FAST_MS)).togetherWith(fadeOut(tween(AatoMotion.MENU_OUT_MS)))
                                            },
                                            label = "asr_key_vis",
                                        ) { vis ->
                                            if (vis) {
                                                EyeOffIcon(color = AatoColors.SubInk, size = 16.dp)
                                            } else {
                                                EyeIcon(color = AatoColors.SubInk, size = 16.dp)
                                            }
                                        }
                                    }
                                }

                                val effectiveKeyPresent = app.prefs.getAsrApiKey(engine).isNotBlank() || engine == AsrClient.ENGINE_CUSTOM
                                Box(
                                    modifier = Modifier
                                        .height(42.dp)
                                        .boneSurface(
                                            shape = RoundedCornerShape(12.dp),
                                            background = AatoColors.SurfaceRaised,
                                            border = AatoColors.SurfaceBorder,
                                        )
                                        .aatoPress(enabled = !testingConn && effectiveKeyPresent, pressedScale = 0.94f, haptic = true) {
                                            focusManager.clearFocus()
                                            scope.launch {
                                                testingConn = true
                                                testConnResult = null
                                                val cfg = app.prefs.toAsrConfig(engine)
                                                val res = withContext(Dispatchers.IO) {
                                                    app.asrClient.verifyConnection(cfg)
                                                }
                                                testConnResult = res.fold(
                                                    onSuccess = {
                                                        AatoHaptics.confirm(view)
                                                        true to it
                                                    },
                                                    onFailure = {
                                                        AatoHaptics.reject(view)
                                                        false to (it.message ?: "Connection failed")
                                                    },
                                                )
                                                testingConn = false
                                            }
                                        }
                                        .padding(horizontal = 14.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = if (testingConn) "…" else "Test",
                                        style = AatoTypography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                        color = if (effectiveKeyPresent) AatoColors.Ink else AatoColors.Muted,
                                    )
                                }
                            }

                            testConnResult?.let { (ok, msg) ->
                                Text(
                                    text = msg,
                                    style = AatoTypography.bodySmall.copy(
                                        fontSize = 11.5.sp,
                                        fontFeatureSettings = TABULAR_NUMS,
                                    ),
                                    color = if (ok) AatoColors.Emerald else AatoColors.Danger,
                                )
                            }
                        }
                    }
                }

                // On-Device Big Neural ASR Model Catalog (Parakeet TDT 0.6B / Moonshine Base)
                AnimatedVisibility(
                    visible = engine == AsrClient.ENGINE_LOCAL_SHERPA,
                    enter = fadeIn(tween(AatoMotion.FAST_MS)) + expandVertically(tween(AatoMotion.PAGE_PUSH_MS)),
                    exit = fadeOut(tween(AatoMotion.FAST_MS)) + shrinkVertically(tween(AatoMotion.PAGE_POP_MS)),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        for (spec in LocalAsrModelManager.CATALOG) {
                            val installed = remember(localCatalogVersion, spec.id) {
                                app.localAsrModels.isInstalled(spec.id)
                            }
                            val isSelected = selectedLocalId == spec.id
                            val dl = downloadState as? LocalAsrModelManager.DownloadState.Downloading
                            val isDownloadingThis = dl?.modelId == spec.id
                            val dlErr = (downloadState as? LocalAsrModelManager.DownloadState.Error)
                                ?.takeIf { it.modelId == spec.id }

                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .boneSurface(
                                        shape = RoundedCornerShape(14.dp),
                                        background = if (isSelected && installed) AatoColors.SurfaceRaised else AatoColors.Canvas,
                                        border = if (isSelected && installed) AatoColors.EmeraldStroke else AatoColors.SurfaceBorder,
                                    )
                                    .aatoPress(enabled = installed, pressedScale = 0.98f, haptic = true) {
                                        app.prefs.asrLocalModelId = spec.id
                                        app.localAsrEngine.warmUpAsync(spec.id)
                                    }
                                    .padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            Text(
                                                text = spec.name,
                                                style = AatoTypography.labelLarge.copy(fontSize = 13.5.sp),
                                                color = AatoColors.Ink,
                                            )
                                            Text(
                                                text = spec.sizeLabel,
                                                style = AatoTypography.bodySmall.copy(
                                                    fontSize = 11.sp,
                                                    fontFeatureSettings = TABULAR_NUMS,
                                                ),
                                                color = AatoColors.Muted,
                                            )
                                        }
                                        Text(
                                            text = spec.subtitle,
                                            style = AatoTypography.bodySmall.copy(fontSize = 11.5.sp),
                                            color = AatoColors.SubInk,
                                        )
                                    }

                                    when {
                                        isDownloadingThis -> {
                                            Box(
                                                modifier = Modifier
                                                    .boneSurface(
                                                        shape = CircleShape,
                                                        background = AatoColors.DangerTint,
                                                        border = AatoColors.DangerStroke,
                                                    )
                                                    .aatoPress(pressedScale = 0.92f, haptic = true) {
                                                        app.localAsrModels.cancelDownload()
                                                    }
                                                    .padding(horizontal = 11.dp, vertical = 6.dp),
                                            ) {
                                                Text(
                                                    text = "Cancel",
                                                    style = AatoTypography.labelMedium.copy(fontSize = 11.5.sp),
                                                    color = AatoColors.Danger,
                                                )
                                            }
                                        }

                                        installed -> {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            ) {
                                                if (isSelected) {
                                                    Box(
                                                        modifier = Modifier
                                                            .boneSurface(
                                                                shape = CircleShape,
                                                                background = AatoColors.EmeraldTint,
                                                                border = AatoColors.EmeraldStroke,
                                                            )
                                                            .padding(horizontal = 9.dp, vertical = 4.dp),
                                                    ) {
                                                        Text(
                                                            text = "Active",
                                                            style = AatoTypography.labelMedium.copy(fontSize = 11.sp),
                                                            color = AatoColors.Emerald,
                                                        )
                                                    }
                                                }
                                                Box(
                                                    modifier = Modifier
                                                        .size(30.dp)
                                                        .clip(CircleShape)
                                                        .background(AatoColors.Surface)
                                                        .aatoPress(pressedScale = 0.9f, haptic = true) {
                                                            app.localAsrModels.deleteModel(spec.id) {
                                                                if (app.localAsrEngine.isModelLoaded(spec.id)) {
                                                                    app.localAsrEngine.unload()
                                                                }
                                                            }
                                                        },
                                                    contentAlignment = Alignment.Center,
                                                ) {
                                                    TrashIcon(color = AatoColors.SubInk, size = 14.dp)
                                                }
                                            }
                                        }

                                        else -> {
                                            val busyOther = dl != null
                                            Box(
                                                modifier = Modifier
                                                    .boneSurface(
                                                        shape = CircleShape,
                                                        background = if (busyOther) AatoColors.Surface else AatoColors.Primary,
                                                        border = Color.Transparent,
                                                    )
                                                    .aatoPress(enabled = !busyOther, pressedScale = 0.94f, haptic = true) {
                                                        app.prefs.asrLocalModelId = spec.id
                                                        app.localAsrModels.startDownload(spec.id)
                                                    }
                                                    .padding(horizontal = 12.dp, vertical = 6.dp),
                                            ) {
                                                Text(
                                                    text = "Download",
                                                    style = AatoTypography.labelMedium.copy(
                                                        fontSize = 11.5.sp,
                                                        fontWeight = FontWeight.SemiBold,
                                                    ),
                                                    color = if (busyOther) AatoColors.Muted else AatoColors.OnPrimary,
                                                )
                                            }
                                        }
                                    }
                                }

                                if (isDownloadingThis) {
                                    val progress by animateFloatAsState(
                                        targetValue = dl.fraction,
                                        animationSpec = tween(160),
                                        label = "dl_prog_${spec.id}",
                                    )
                                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .height(4.dp)
                                                .clip(CircleShape)
                                                .background(AatoColors.SurfaceRaised),
                                        ) {
                                            Box(
                                                modifier = Modifier
                                                    .fillMaxWidth(progress.coerceIn(0.02f, 1f))
                                                    .height(4.dp)
                                                    .clip(CircleShape)
                                                    .background(AatoColors.Emerald),
                                            )
                                        }
                                        val doneMb = dl.downloadedBytes / (1024.0 * 1024.0)
                                        val totMb = dl.totalBytes / (1024.0 * 1024.0)
                                        Text(
                                            text = String.format(
                                                Locale.ROOT,
                                                "Downloading %s (%d/%d) · %.0f / %.0f MB",
                                                dl.fileName,
                                                dl.fileIndex,
                                                dl.totalFiles,
                                                doneMb,
                                                totMb,
                                            ),
                                            style = AatoTypography.bodySmall.copy(
                                                fontSize = 11.sp,
                                                fontFeatureSettings = TABULAR_NUMS,
                                            ),
                                            color = AatoColors.Emerald,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }

                                if (dlErr != null) {
                                    Text(
                                        text = dlErr.message,
                                        style = AatoTypography.bodySmall.copy(fontSize = 11.sp),
                                        color = AatoColors.Danger,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // Section 2 — HANDS-FREE & STEERING
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            VoiceSectionLabel("HANDS-FREE & STEERING")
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
                // Microphone input routing (Auto prefers Bluetooth LE Audio / SCO > USB > Wired > Built-in)
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    val autoResolved = remember(availableMics) {
                        AudioInputSelector.select(availableMics, AudioInputSelector.PREF_AUTO)
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = "Microphone input",
                            style = AatoTypography.labelMedium.copy(fontSize = 11.5.sp),
                            color = AatoColors.SubInk,
                        )
                        if (!btAudioGranted) {
                            Box(
                                modifier = Modifier
                                    .boneSurface(
                                        shape = CircleShape,
                                        background = AatoColors.Canvas,
                                        border = AatoColors.SurfaceBorder,
                                    )
                                    .aatoPress(pressedScale = 0.94f, haptic = true) {
                                        app.prefs.askedBluetoothAudioPerm = true
                                        micPermLauncher.launch(arrayOf(Manifest.permission.BLUETOOTH_CONNECT))
                                    }
                                    .padding(horizontal = 10.dp, vertical = 4.dp),
                            ) {
                                Text(
                                    text = "Allow Bluetooth mics",
                                    style = AatoTypography.labelMedium.copy(fontSize = 11.sp),
                                    color = AatoColors.Ink,
                                )
                            }
                        }
                    }
                    val micOptions = remember(availableMics, autoResolved) {
                        val opts = mutableListOf(
                            AudioInputSelector.PREF_AUTO to "Auto (${autoResolved.displayLabel})",
                        )
                        for (dev in availableMics) {
                            if (dev.kind != AudioInputSelector.DeviceKind.BUILTIN_MIC) {
                                opts.add(dev.stableKey to dev.displayLabel)
                            }
                        }
                        opts.add(AudioInputSelector.PREF_BUILTIN to "Built-in mic")
                        opts
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        for ((key, label) in micOptions) {
                            val active = micDevicePref.equals(key, ignoreCase = true)
                            Box(
                                modifier = Modifier
                                    .boneSurface(
                                        shape = CircleShape,
                                        background = if (active) AatoColors.Primary else AatoColors.Canvas,
                                        border = if (active) Color.Transparent else AatoColors.SurfaceBorder,
                                    )
                                    .aatoPress(pressedScale = 0.94f, haptic = true) {
                                        app.prefs.asrMicDevice = key
                                    }
                                    .padding(horizontal = 11.dp, vertical = 6.dp),
                            ) {
                                Text(
                                    text = label,
                                    style = AatoTypography.labelMedium.copy(
                                        fontSize = 11.5.sp,
                                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                                    ),
                                    color = if (active) AatoColors.OnPrimary else AatoColors.SubInk,
                                )
                            }
                        }
                    }
                }

                // Pause detection speed
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "End-of-speech pause",
                        style = AatoTypography.labelMedium.copy(fontSize = 11.5.sp),
                        color = AatoColors.SubInk,
                    )
                    val selectedSilenceKey = when {
                        silenceMs <= 400 -> "350"
                        silenceMs >= 700 -> "850"
                        else -> "480"
                    }
                    AatoSegmentedControl(
                        options = SILENCE_PRESETS,
                        selectedId = selectedSilenceKey,
                        onSelect = { key -> app.prefs.asrSilenceMs = key.toIntOrNull() ?: 480 },
                    )
                }

                // Language hint
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "Spoken language",
                        style = AatoTypography.labelMedium.copy(fontSize = 11.5.sp),
                        color = AatoColors.SubInk,
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        for ((code, label) in LANGUAGE_OPTIONS) {
                            val active = language.equals(code, ignoreCase = true)
                            Box(
                                modifier = Modifier
                                    .boneSurface(
                                        shape = CircleShape,
                                        background = if (active) AatoColors.Primary else AatoColors.Canvas,
                                        border = if (active) Color.Transparent else AatoColors.SurfaceBorder,
                                    )
                                    .aatoPress(pressedScale = 0.94f, haptic = true) {
                                        app.prefs.asrLanguage = code
                                    }
                                    .padding(horizontal = 11.dp, vertical = 6.dp),
                            ) {
                                Text(
                                    text = label,
                                    style = AatoTypography.labelMedium.copy(
                                        fontSize = 11.5.sp,
                                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                                    ),
                                    color = if (active) AatoColors.OnPrimary else AatoColors.SubInk,
                                )
                            }
                        }
                    }
                }

                AatoHairlineDivider(startInset = 0.dp, endInset = 0.dp)

                // Power-button Skydive voice toggle
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .aatoPress(pressedScale = 0.98f, haptic = true) {
                            app.prefs.powerButtonSkydiveVoice = !powerSkydiveVoice
                        },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "Power button opens Live Voice",
                            style = AatoTypography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                            color = AatoColors.Ink,
                        )
                        Text(
                            text = "Hold Power to summon the floating live voice bar instead of chat",
                            style = AatoTypography.bodySmall.copy(fontSize = 11.5.sp),
                            color = AatoColors.SubInk,
                        )
                    }
                    AatoToggle(
                        checked = powerSkydiveVoice,
                        onToggle = { app.prefs.powerButtonSkydiveVoice = !powerSkydiveVoice },
                    )
                }

                AatoHairlineDivider(startInset = 0.dp, endInset = 0.dp)

                Text(
                    text = "Tap the Floating Orb or hold Power to summon the Live Voice bar. Tap the animated bars to mute, tap the keyboard icon to type inline, or long-press the Orb for full chat. Say \"Stop aato\" anytime to halt.",
                    style = AatoTypography.bodySmall.copy(fontSize = 11.5.sp),
                    color = AatoColors.SubInk,
                )
            }
        }

        // Section 3 — LIVE BENCHMARK / MIC TEST
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            VoiceSectionLabel("LIVE VOICE TEST")
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .boneSurface(
                        shape = RoundedCornerShape(20.dp),
                        background = AatoColors.Surface,
                        border = if (testListening) AatoColors.EmeraldStroke else AatoColors.SurfaceBorder,
                    )
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = when {
                                !micGranted -> "Microphone permission required"
                                testListening -> testStatus.ifBlank { "Listening…" }
                                testLatencyMs != null -> "Transcribed in ${testLatencyMs}ms"
                                else -> "Tap to test active ASR engine"
                            },
                            style = AatoTypography.bodyMedium.copy(
                                fontWeight = FontWeight.Medium,
                                fontFeatureSettings = TABULAR_NUMS,
                            ),
                            color = if (testListening) AatoColors.Emerald else AatoColors.Ink,
                        )
                        if (testTranscript.isNotBlank()) {
                            Text(
                                text = "“$testTranscript”",
                                style = AatoTypography.bodySmall,
                                color = AatoColors.SubInk,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis,
                            )
                        } else if (testStatus.isNotBlank() && !testListening && testStatus != "Ready") {
                            Text(
                                text = testStatus,
                                style = AatoTypography.bodySmall,
                                color = AatoColors.Danger,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }

                    Box(
                        modifier = Modifier
                            .size(42.dp)
                            .boneSurface(
                                shape = CircleShape,
                                background = if (testListening) AatoColors.EmeraldTint else AatoColors.SurfaceRaised,
                                border = if (testListening) AatoColors.EmeraldStroke else AatoColors.SurfaceBorder,
                            )
                            .aatoPress(pressedScale = 0.90f, haptic = true) {
                                if (!micGranted) {
                                    app.prefs.askedBluetoothAudioPerm = true
                                    micPermLauncher.launch(
                                        arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.BLUETOOTH_CONNECT),
                                    )
                                } else if (testListening) {
                                    testVoiceController.stop()
                                } else {
                                    testTranscript = ""
                                    testLatencyMs = null
                                    testStatus = "Starting…"
                                    testSpeechStartedAt = System.currentTimeMillis()
                                    testVoiceController.start()
                                }
                            }
                            .testTag("aato_asr_mic_test"),
                        contentAlignment = Alignment.Center,
                    ) {
                        MicIcon(
                            color = if (testListening) AatoColors.Emerald else AatoColors.Ink,
                            size = 18.dp,
                        )
                    }
                }

                if (testListening) {
                    val rmsBar by animateFloatAsState(
                        targetValue = testRms.coerceIn(0.04f, 1f),
                        animationSpec = tween(80),
                        label = "test_rms",
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(4.dp)
                            .clip(CircleShape)
                            .background(AatoColors.Canvas),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(rmsBar)
                                .height(4.dp)
                                .clip(CircleShape)
                                .background(AatoColors.Emerald),
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(14.dp))
    }
}

@Composable
private fun VoiceSectionLabel(text: String) {
    Text(
        text = text,
        style = AatoTypography.labelMedium.copy(
            fontSize = 11.sp,
            letterSpacing = 0.8.sp,
            fontWeight = FontWeight.SemiBold,
        ),
        color = AatoColors.Muted,
        modifier = Modifier.padding(horizontal = 4.dp),
    )
}
