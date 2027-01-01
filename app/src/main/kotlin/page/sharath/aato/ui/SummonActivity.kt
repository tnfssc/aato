package page.sharath.aato.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Base64
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import page.sharath.aato.AatoApp
import page.sharath.aato.service.AatoAgentService
import page.sharath.aato.service.AatoControlManager
import page.sharath.aato.service.AatoVoiceController
import page.sharath.aato.service.ShizukuControlClient
import page.sharath.aato.ui.theme.AatoColors
import page.sharath.aato.ui.theme.AatoTheme
import page.sharath.aato.ui.theme.AatoTypography
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

/**
 * Translucent zero-overlay command sheet summoned over any app via:
 * - Notification Shade Dock (`Voice` button)
 * - Power-button hold (Digital Assistant role)
 * - Quick Settings tile
 * - Android Share Sheet (shared text or image)
 *
 * Uses zero Accessibility Service and zero `SYSTEM_ALERT_WINDOW` overlays.
 */
class SummonActivity : ComponentActivity() {
    companion object {
        const val EXTRA_START_VOICE = "start_voice"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (AatoControlManager.isDeviceLocked(this)) {
            finish()
            return
        }
        if (Build.VERSION.SDK_INT >= 34) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
        )

        val autoStartVoice = intent?.getBooleanExtra(EXTRA_START_VOICE, false) == true
        val sharedText = if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
        } else {
            ""
        }
        val sharedImageUri: Uri? = if (intent?.action == Intent.ACTION_SEND && intent.type?.startsWith("image/") == true) {
            if (Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(Intent.EXTRA_STREAM)
            }
        } else {
            null
        }

        setContent {
            val app = AatoApp.instance
            val prefsVersion by app.prefs.version.collectAsState()
            val themeMode = remember(prefsVersion) { app.prefs.themeMode }
            val accentPreset = remember(prefsVersion) { app.prefs.accentPreset }
            val shizukuReady = remember(prefsVersion) { ShizukuControlClient.isReady() }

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

                val ctx = LocalContext.current
                val view = LocalView.current
                val density = LocalDensity.current
                val scope = rememberCoroutineScope()
                val focusRequester = remember { FocusRequester() }

                var visible by remember { mutableStateOf(false) }
                var dismissing by remember { mutableStateOf(false) }
                var prompt by remember { mutableStateOf(sharedText) }
                var encodedImageB64 by remember { mutableStateOf<String?>(null) }
                var imagePreview by remember { mutableStateOf<ImageBitmap?>(null) }
                var encodingImage by remember { mutableStateOf(sharedImageUri != null) }

                var listening by remember { mutableStateOf(false) }
                var voiceStatus by remember { mutableStateOf("") }
                var voiceRms by remember { mutableFloatStateOf(0f) }
                var voiceError by remember { mutableStateOf<String?>(null) }

                LaunchedEffect(voiceError) {
                    if (voiceError != null) {
                        delay(2600L)
                        voiceError = null
                    }
                }

                fun dismissAnimated(afterExit: () -> Unit = {}) {
                    if (dismissing) return
                    dismissing = true
                    visible = false
                    scope.launch {
                        delay(190L)
                        afterExit()
                        finish()
                        if (Build.VERSION.SDK_INT >= 34) {
                            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
                        } else {
                            @Suppress("DEPRECATION")
                            overridePendingTransition(0, 0)
                        }
                    }
                }

                fun dispatchText(raw: String) {
                    val text = raw.trim()
                    if (text.isEmpty() || dismissing) return
                    AatoHaptics.confirm(view)
                    AatoAgentService.sendPrompt(
                        context = this@SummonActivity,
                        prompt = text,
                        imageBase64 = encodedImageB64,
                        resumingFromBackground = true,
                    )
                    dismissAnimated()
                }

                val voiceController = remember {
                    AatoVoiceController(
                        context = ctx,
                        onPartial = { partial ->
                            if (partial.isNotBlank()) prompt = partial
                        },
                        onFinal = { finalText ->
                            val clean = finalText.trim()
                            if (clean.isNotEmpty()) {
                                prompt = clean
                                if (app.prefs.asrAutoSendInComposer || autoStartVoice) {
                                    dispatchText(clean)
                                }
                            }
                        },
                        onRms = { rms -> voiceRms = rms },
                        onStateChanged = { active ->
                            listening = active
                            if (!active) voiceStatus = ""
                        },
                        onError = { err -> voiceError = err },
                        onStatus = { st -> voiceStatus = st },
                        mode = AatoVoiceController.Mode.SINGLE_UTTERANCE,
                    )
                }

                DisposableEffect(voiceController) {
                    onDispose { voiceController.destroy() }
                }

                val micPermLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.RequestPermission(),
                ) { granted ->
                    if (granted) {
                        AatoHaptics.confirm(view)
                        voiceController.start()
                    } else {
                        voiceError = "Microphone permission needed"
                    }
                }

                fun toggleVoice() {
                    if (listening) {
                        AatoHaptics.tick(view)
                        voiceController.stop(flushUtterance = true)
                        return
                    }
                    val granted = ContextCompat.checkSelfPermission(
                        ctx,
                        Manifest.permission.RECORD_AUDIO,
                    ) == PackageManager.PERMISSION_GRANTED
                    if (granted) {
                        AatoHaptics.confirm(view)
                        voiceController.start()
                    } else {
                        micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    }
                }

                BackHandler {
                    voiceController.stop(flushUtterance = false)
                    dismissAnimated()
                }

                LaunchedEffect(Unit) {
                    visible = true
                }

                LaunchedEffect(sharedImageUri, autoStartVoice) {
                    if (sharedImageUri != null) {
                        encodingImage = true
                        val decoded = withContext(Dispatchers.IO) { decodeSharedImage(sharedImageUri) }
                        encodedImageB64 = decoded?.first
                        imagePreview = decoded?.second
                        encodingImage = false
                    } else if (autoStartVoice) {
                        delay(110L)
                        toggleVoice()
                    } else {
                        delay(120L)
                        runCatching { focusRequester.requestFocus() }
                    }
                }

                val canSubmit = !encodingImage && (prompt.isNotBlank() || encodedImageB64 != null)

                fun submit() {
                    if (!canSubmit || dismissing) return
                    voiceController.stop(flushUtterance = false)
                    val text = prompt.trim().ifEmpty {
                        if (encodedImageB64 != null) "Analyze this shared image and handle it appropriately." else return
                    }
                    dispatchText(text)
                }

                // Bone velocity-aware vertical drag physics
                val dragOffsetY = remember { Animatable(0f) }
                val dismissThresholdPx = with(density) { 110.dp.toPx() }
                val flickVelocityThresholdPx = with(density) { 900.dp.toPx() }
                val rubberBandLimitPx = with(density) { 24.dp.toPx() }
                var armedDismiss by remember { mutableStateOf(false) }

                val handleWidth by animateDpAsState(
                    targetValue = if (armedDismiss) 48.dp else 36.dp,
                    animationSpec = spring(dampingRatio = 0.78f, stiffness = 520f),
                    label = "summon_handle_width",
                )
                val handleColor by animateColorAsState(
                    targetValue = if (armedDismiss) AatoColors.Ink.copy(alpha = 0.78f) else AatoColors.Handle,
                    animationSpec = tween(durationMillis = AatoMotion.FAST_MS),
                    label = "summon_handle_color",
                )

                val dragModifier = Modifier.pointerInput(dismissThresholdPx, flickVelocityThresholdPx) {
                    val velocityTracker = VelocityTracker()
                    detectVerticalDragGestures(
                        onDragStart = {
                            armedDismiss = false
                            velocityTracker.resetTracking()
                        },
                        onVerticalDrag = { change, dragAmount ->
                            change.consume()
                            velocityTracker.addPosition(change.uptimeMillis, change.position)
                            val cur = dragOffsetY.value
                            val next = if (cur + dragAmount < 0f) {
                                (cur + dragAmount * 0.14f).coerceAtLeast(-rubberBandLimitPx)
                            } else {
                                cur + dragAmount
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
                                voiceController.stop(flushUtterance = false)
                                dismissAnimated()
                            } else {
                                scope.launch { dragOffsetY.animateTo(0f, AatoMotion.BoneSpringFloat) }
                            }
                        },
                        onDragCancel = {
                            armedDismiss = false
                            scope.launch { dragOffsetY.animateTo(0f, AatoMotion.BoneSpringFloat) }
                        },
                    )
                }

                val dragFade = (1f - (dragOffsetY.value / (dismissThresholdPx * 2.5f)).coerceIn(0f, 1f))

                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .imePadding(),
                    contentAlignment = Alignment.BottomCenter,
                ) {
                    AnimatedVisibility(
                        visible = visible,
                        enter = fadeIn(tween(durationMillis = 190, easing = AatoMotion.BoneEase)),
                        exit = fadeOut(tween(durationMillis = 170, easing = AatoMotion.BoneEase)),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(AatoColors.Scrim.copy(alpha = AatoColors.Scrim.alpha * dragFade))
                                .clickable(
                                    indication = null,
                                    interactionSource = remember { MutableInteractionSource() },
                                ) {
                                    voiceController.stop(flushUtterance = false)
                                    dismissAnimated()
                                },
                        )
                    }

                    AnimatedVisibility(
                        visible = visible,
                        enter = slideInVertically(
                            animationSpec = AatoMotion.BoneSpringOffset,
                            initialOffsetY = { it },
                        ),
                        exit = slideOutVertically(
                            animationSpec = AatoMotion.BoneSpringOffset,
                            targetOffsetY = { it },
                        ),
                    ) {
                        val sheetShape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .offset { IntOffset(0, dragOffsetY.value.roundToInt()) }
                                .clip(sheetShape)
                                .background(AatoColors.Sheet)
                                .boneSheetTopRim(cornerRadius = 28.dp)
                                .then(dragModifier)
                                .clickable(
                                    indication = null,
                                    interactionSource = remember { MutableInteractionSource() },
                                ) {}
                                .navigationBarsPadding()
                                .padding(horizontal = 20.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(top = 2.dp, bottom = 2.dp),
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

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    val thumb = imagePreview
                                    if (thumb != null) {
                                        Image(
                                            bitmap = thumb,
                                            contentDescription = "Shared image preview",
                                            contentScale = ContentScale.Crop,
                                            modifier = Modifier
                                                .size(34.dp)
                                                .boneSurface(
                                                    shape = RoundedCornerShape(10.dp),
                                                    background = AatoColors.Surface,
                                                    border = AatoColors.SurfaceBorder,
                                                ),
                                        )
                                    } else {
                                        AatoOrb(
                                            running = listening,
                                            needsYou = !shizukuReady,
                                            ready = shizukuReady,
                                            size = 26.dp,
                                        )
                                    }
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = when {
                                                listening -> voiceStatus.ifBlank { "Listening…" }
                                                encodingImage -> "Preparing shared image…"
                                                sharedImageUri != null -> "Image attached"
                                                else -> "Aato"
                                            },
                                            style = AatoTypography.labelLarge,
                                            fontWeight = FontWeight.SemiBold,
                                            color = if (listening) AatoColors.Emerald else AatoColors.Ink,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        if (voiceError != null) {
                                            Text(
                                                text = voiceError.orEmpty(),
                                                style = AatoTypography.bodySmall,
                                                color = AatoColors.Amber,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                }
                            }

                            // Prompt box with live Voice button
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .boneSurface(
                                        shape = RoundedCornerShape(18.dp),
                                        background = AatoColors.Surface,
                                        border = if (listening) AatoColors.EmeraldStroke else AatoColors.SurfaceBorder,
                                    )
                                    .padding(start = 16.dp, end = 10.dp, top = 10.dp, bottom = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                                    if (prompt.isEmpty()) {
                                        Text(
                                            text = if (listening) "Speak naturally…" else "What should I handle?",
                                            style = AatoTypography.bodyMedium,
                                            color = AatoColors.SubInk,
                                        )
                                    }
                                    BasicTextField(
                                        value = prompt,
                                        onValueChange = { prompt = it },
                                        maxLines = 4,
                                        textStyle = AatoTypography.bodyMedium.copy(color = AatoColors.Ink),
                                        cursorBrush = SolidColor(AatoColors.Primary),
                                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                                        keyboardActions = KeyboardActions(onSend = { submit() }),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .focusRequester(focusRequester),
                                    )
                                }
                                Box(
                                    modifier = Modifier
                                        .size(36.dp)
                                        .boneSurface(
                                            shape = CircleShape,
                                            background = if (listening) AatoColors.Emerald else AatoColors.EmeraldTint,
                                            border = AatoColors.EmeraldStroke,
                                        )
                                        .aatoPress(pressedScale = 0.90f) { toggleVoice() },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    if (listening) {
                                        val pulse = (14f + (voiceRms.coerceIn(0f, 1f) * 6f)).dp
                                        WaveformIcon(
                                            color = AatoColors.OnPrimary,
                                            size = pulse,
                                        )
                                    } else {
                                        WaveformIcon(
                                            color = AatoColors.Emerald,
                                            size = 16.dp,
                                        )
                                    }
                                }
                            }

                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(48.dp)
                                        .boneSurface(
                                            shape = RoundedCornerShape(99.dp),
                                            background = AatoColors.Surface,
                                            border = AatoColors.SurfaceBorder,
                                        )
                                        .aatoPress(pressedScale = 0.95f, haptic = true) {
                                            voiceController.stop(flushUtterance = false)
                                            dismissAnimated {
                                                startActivity(Intent(this@SummonActivity, MainActivity::class.java))
                                            }
                                        },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = "Open Aato",
                                        style = AatoTypography.labelLarge,
                                        color = AatoColors.Ink,
                                    )
                                }
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(48.dp)
                                        .boneSurface(
                                            shape = RoundedCornerShape(99.dp),
                                            background = if (canSubmit) AatoColors.Primary else AatoColors.SurfaceRaised,
                                            border = if (canSubmit) Color.Transparent else AatoColors.SurfaceBorder,
                                        )
                                        .aatoPress(enabled = canSubmit, pressedScale = 0.95f) { submit() },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = if (encodingImage) "…" else "Run",
                                        style = AatoTypography.labelLarge,
                                        fontWeight = FontWeight.SemiBold,
                                        color = if (canSubmit) AatoColors.OnPrimary else AatoColors.Muted,
                                    )
                                }
                            }
                            Spacer(Modifier.height(2.dp))
                        }
                    }
                }
            }
        }
    }

    private fun decodeSharedImage(uri: Uri): Pair<String, ImageBitmap>? = runCatching {
        val maxW = 720
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        if (bounds.outWidth > maxW) {
            while ((bounds.outWidth / (sample * 2)) >= maxW) sample *= 2
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val raw = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) } ?: return null
        val scaled = if (raw.width > maxW) {
            val nh = Math.round(raw.height * (maxW.toFloat() / raw.width.toFloat())).coerceAtLeast(1)
            Bitmap.createScaledBitmap(raw, maxW, nh, true).also { raw.recycle() }
        } else {
            raw
        }
        val baos = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 78, baos)
        val thumb = Bitmap.createScaledBitmap(scaled, 96, 96, true)
        scaled.recycle()
        Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP) to thumb.asImageBitmap()
    }.getOrNull()
}
