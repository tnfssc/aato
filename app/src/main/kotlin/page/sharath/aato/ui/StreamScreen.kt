package page.sharath.aato.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.Settings
import android.util.Base64
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalFocusManager
import com.kyant.capsule.ContinuousRoundedRectangle
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState
import page.sharath.aato.ui.theme.AatoShapes
import kotlin.math.abs
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.mandatorySystemGestures
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.systemGestures
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import page.sharath.aato.AatoApp
import page.sharath.aato.core.AgentSession
import page.sharath.aato.core.AudioInputSelector
import page.sharath.aato.data.StreamStore
import page.sharath.aato.service.AatoControlManager
import page.sharath.aato.service.AatoLiveVoiceService
import page.sharath.aato.service.AudioInputRouter
import page.sharath.aato.service.ShizukuControlClient
import page.sharath.aato.service.ShizukuGrantHelper
import page.sharath.aato.ui.theme.AatoColors
import page.sharath.aato.ui.theme.AatoTypography
import page.sharath.aato.ui.theme.TABULAR_NUMS
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale

private sealed interface StreamBlock {
    val key: String
    data class Single(val entry: StreamStore.Entry) : StreamBlock {
        override val key: String = entry.id
    }
    data class WhisperGroup(val entries: List<StreamStore.Entry>) : StreamBlock {
        override val key: String = "wg_${entries.first().id}"
    }
}

private data class SlashCommandItem(
    val command: String,
    val title: String,
    val subtitle: String,
    val prompt: String,
)

private enum class ComposerActionMode {
    STOP,
    SEND,
    VOICE_CHAT,
}

private fun groupStream(entries: List<StreamStore.Entry>): List<StreamBlock> {
    val out = mutableListOf<StreamBlock>()
    val buf = mutableListOf<StreamStore.Entry>()
    fun flush() {
        if (buf.isNotEmpty()) {
            out.add(StreamBlock.WhisperGroup(buf.toList()))
            buf.clear()
        }
    }
    for (e in entries) {
        if (e.kind == StreamStore.Kind.WHISPER) {
            buf.add(e)
        } else {
            flush()
            out.add(StreamBlock.Single(e))
        }
    }
    flush()
    return out
}

/**
 * Bruv Editorial + Bone Craft persistent autonomous companion stream.
 * Features live streaming Markdown, live Plan Checklist, collapsible screenshot-aware timelines,
 * high-trust Amber guardrail approval cards, interactive telemetry receipts, slash command palette,
 * and a morphing Voice Mic / Send / Stop glass composer dock.
 */
@Composable
fun StreamScreen(
    onSendPrompt: (String, Boolean, String?) -> Unit,
    onStopRun: () -> Unit,
    onNewChat: () -> Unit,
    onOpenChats: () -> Unit,
    onOpenModelPicker: () -> Unit,
    onOpenMemory: (initialTab: String) -> Unit,
    onOpenSettings: () -> Unit,
) {
    val ctx = LocalContext.current
    val view = LocalView.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val app = AatoApp.instance

    val chats by app.chats.chats.collectAsState()
    val activeChatId by app.chats.activeChatId.collectAsState()
    val entries by app.chats.activeEntries.collectAsState()
    val live by app.liveState.collectAsState()
    val liveVoice by AatoLiveVoiceService.state.collectAsState()
    val lifecycleOwner = LocalLifecycleOwner.current

    val activeChat = remember(chats, activeChatId) { chats.firstOrNull { it.id == activeChatId } }
    val runningThisChat = live.running && live.runningChatId == activeChatId
    val otherNeedsYou = remember(chats, activeChatId) { chats.any { it.id != activeChatId && it.pendingAsk } }

    // Bone gesture-bar clearance (collapses cleanly when IME is open)
    val navBottom = WindowInsets.navigationBars.getBottom(density)
    val mandBottom = WindowInsets.mandatorySystemGestures.getBottom(density)
    val sysLeft = WindowInsets.systemGestures.getLeft(density, LayoutDirection.Ltr)
    val sysRight = WindowInsets.systemGestures.getRight(density, LayoutDirection.Ltr)
    val imeBottom = WindowInsets.ime.getBottom(density)
    val isGestureNav = mandBottom > navBottom || sysLeft > 0 || sysRight > 0
    val dockBottomExtraDp = if (imeBottom > navBottom) {
        10.dp
    } else if (isGestureNav) {
        with(density) { (mandBottom - navBottom).coerceAtLeast(0).toDp() } + 14.dp
    } else {
        14.dp
    }

    val prefsVersion by app.prefs.version.collectAsState()
    val hasKey = remember(prefsVersion) { app.prefs.getApiKey().isNotBlank() }
    val modelShort = remember(prefsVersion) { app.prefs.getModel().substringAfterLast('/') }
    var shizukuReady by remember(prefsVersion) { mutableStateOf(ShizukuControlClient.isReady()) }
    var shizukuStatus by remember(prefsVersion) { mutableStateOf(ShizukuGrantHelper.status(ctx)) }
    val controlReady = shizukuReady

    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                shizukuStatus = ShizukuGrantHelper.status(ctx)
                shizukuReady = ShizukuControlClient.isReady()
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    var input by remember { mutableStateOf(TextFieldValue("")) }
    var attachedImage by remember { mutableStateOf<PickedImage?>(null) }
    var lightboxArtifact by remember { mutableStateOf<Pair<File, String>?>(null) }

    // 1-tap Continuous Live Voice launcher (keeps you in aato with inline voice bar; continues in background if you switch apps)
    var voiceError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(voiceError) {
        if (voiceError != null) {
            delay(2400L)
            voiceError = null
        }
    }

    fun startSkydiveLiveVoice() {
        if (liveVoice.active) {
            AatoHaptics.tick(view)
            AatoLiveVoiceService.toggleMute(ctx)
            return
        }
        AatoHaptics.confirm(view)
        AatoLiveVoiceService.startLive(ctx)
    }

    val micPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        val micOk = results[Manifest.permission.RECORD_AUDIO] == true ||
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (micOk) {
            startSkydiveLiveVoice()
        } else {
            voiceError = "Microphone permission needed"
        }
    }

    fun onLaunchSkydiveTap() {
        val micGranted = ContextCompat.checkSelfPermission(
            ctx,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        val btGranted = ContextCompat.checkSelfPermission(
            ctx,
            Manifest.permission.BLUETOOTH_CONNECT,
        ) == PackageManager.PERMISSION_GRANTED
        when {
            !micGranted -> {
                app.prefs.askedBluetoothAudioPerm = true
                micPermLauncher.launch(
                    arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.BLUETOOTH_CONNECT),
                )
            }
            !btGranted && !app.prefs.askedBluetoothAudioPerm -> {
                app.prefs.askedBluetoothAudioPerm = true
                micPermLauncher.launch(arrayOf(Manifest.permission.BLUETOOTH_CONNECT))
            }
            else -> startSkydiveLiveVoice()
        }
    }

    fun handleShizukuAction() {
        shizukuStatus = ShizukuGrantHelper.status(ctx)
        if (shizukuStatus == ShizukuGrantHelper.Status.READY) {
            ShizukuGrantHelper.connectShizuku(ctx) { ok, msg ->
                shizukuReady = ShizukuControlClient.isReady()
                if (ok) AatoHaptics.confirm(view) else voiceError = msg
            }
        } else if (shizukuStatus == ShizukuGrantHelper.Status.INSTALLED_NOT_RUNNING) {
            ctx.packageManager.getLaunchIntentForPackage(ShizukuGrantHelper.SHIZUKU_PKG)
                ?.let { ctx.startActivity(it) }
                ?: onOpenSettings()
        } else {
            onOpenSettings()
        }
    }

    LaunchedEffect(activeChatId) {
        attachedImage = null
    }

    val photoPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) {
            scope.launch {
                val picked = withContext(Dispatchers.IO) { encodePickedImage(ctx, uri) }
                if (picked != null) {
                    attachedImage = picked
                    AatoHaptics.tick(view)
                }
            }
        }
    }

    // Live sense counts for empty state + slash palette skills
    var alertCount by remember { mutableIntStateOf(0) }
    var skillSlugs by remember { mutableStateOf<List<String>>(emptyList()) }
    var routineCount by remember { mutableIntStateOf(0) }

    LaunchedEffect(activeChatId, entries.size, prefsVersion) {
        withContext(Dispatchers.IO) {
            alertCount = runCatching { app.ledger.count() }.getOrDefault(0)
            skillSlugs = runCatching {
                app.memory.listFiles(includeScratch = false)
                    .filter { it.startsWith("skills/") && it.endsWith(".md") }
                    .map { it.removePrefix("skills/").removeSuffix(".md") }
            }.getOrDefault(emptyList())
            routineCount = runCatching { app.routines.list().size }.getOrDefault(0)
        }
    }

    val slashMatches = remember(input.text, skillSlugs) {
        if (!input.text.startsWith("/")) {
            emptyList()
        } else {
            val needle = input.text.removePrefix("/").trim().lowercase(Locale.ROOT)
            val builtins = listOf(
                SlashCommandItem(
                    command = "/battery",
                    title = "Battery & storage",
                    subtitle = "Check Settings battery and free storage",
                    prompt = "Open Settings and check my battery level and storage usage.",
                ),
                SlashCommandItem(
                    command = "/alerts",
                    title = "Recent alerts",
                    subtitle = "Summarize notification ledger & bookings",
                    prompt = "Summarize my recent payment alerts, deliveries, and important notifications.",
                ),
                SlashCommandItem(
                    command = "/calendar",
                    title = "Upcoming calendar",
                    subtitle = "Inspect meetings & trips",
                    prompt = "Check my calendar for upcoming events and trips over the next 7 days.",
                ),
                SlashCommandItem(
                    command = "/brief",
                    title = "Morning brief",
                    subtitle = "5-bullet schedule & alerts snapshot",
                    prompt = "Prepare a crisp 5-bullet morning brief from my calendar and recent notifications.",
                ),
            )
            val skills = skillSlugs.map { slug ->
                SlashCommandItem(
                    command = "/$slug",
                    title = slug.replace('-', ' ').replaceFirstChar { it.uppercase(Locale.ROOT) },
                    subtitle = "Run /memory/skills/$slug.md playbook",
                    prompt = "Follow the /memory/skills/$slug.md playbook and help me with it now.",
                )
            }
            (skills + builtins)
                .distinctBy { it.command }
                .filter {
                    needle.isEmpty() ||
                        it.command.contains(needle, ignoreCase = true) ||
                        it.title.contains(needle, ignoreCase = true)
                }
                .take(5)
        }
    }

    val listState = rememberLazyListState()
    val blocks = remember(entries) { groupStream(entries) }

    val lastDoneEntryId = remember(entries) {
        entries.lastOrNull { it.kind == StreamStore.Kind.DONE }?.id
    }
    val lastUserPrompt = remember(entries) {
        entries.lastOrNull { it.kind == StreamStore.Kind.USER }?.body.orEmpty()
    }

    // Only show Jump-to-Latest FAB when scrolled up >= 1 full item beyond bottom
    val showScrollToBottom by remember(blocks.size, runningThisChat) {
        derivedStateOf {
            if (blocks.isEmpty() || !listState.canScrollForward) return@derivedStateOf false
            val layout = listState.layoutInfo
            val lastVisible = layout.visibleItemsInfo.lastOrNull() ?: return@derivedStateOf false
            val totalItems = layout.totalItemsCount
            val hiddenBelow = (totalItems - 1) - lastVisible.index
            hiddenBelow >= 1 || (lastVisible.offset + lastVisible.size - layout.viewportEndOffset) > 220
        }
    }

    LaunchedEffect(blocks.size, live.status, live.step, live.streamingText.length, live.plan?.updatedAtMs) {
        val total = listState.layoutInfo.totalItemsCount
        if (total > 0) {
            val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            val nearBottom = !listState.canScrollForward || lastVisible >= (total - 3).coerceAtLeast(0)
            val justSentUserMsg = (blocks.lastOrNull() as? StreamBlock.Single)?.entry?.kind == StreamStore.Kind.USER
            if (nearBottom || justSentUserMsg) {
                listState.animateScrollToItem((total - 1).coerceAtLeast(0))
            }
        }
    }

    val needsYou = !runningThisChat && entries.any { it.kind == StreamStore.Kind.ASK && !it.resolved }
    val headerTitle = activeChat?.title?.takeIf { it != "New chat" } ?: "aato"
    val showLiveStatusSubtitle = runningThisChat || needsYou || !hasKey || !controlReady
    val statusLine = when {
        runningThisChat -> {
            val stepTag = if (live.step > 0) " · #${live.step}" else ""
            "${live.status.ifBlank { "Thinking…" }}$stepTag"
        }
        needsYou -> "Waiting for you"
        !hasKey -> "Add an API key"
        !controlReady -> if (shizukuStatus == ShizukuGrantHelper.Status.READY) "Connect Shizuku" else "Start Shizuku"
        else -> modelShort
    }

    fun dispatchComposerInput() {
        val txt = input.text.trim().ifEmpty { if (attachedImage != null) "Analyze this image." else "" }
        if (txt.isEmpty()) return
        AatoHaptics.confirm(view)
        val img = attachedImage?.base64
        input = TextFieldValue("")
        attachedImage = null
        onSendPrompt(txt, false, img)
    }

    val focusManager = LocalFocusManager.current
    val streamHazeState = rememberHazeState()

    // Dismiss soft keyboard cleanly ONLY when the user manually drags the conversation list
    // (never on programmatic auto-scroll triggered by live agent updates).
    LaunchedEffect(listState.interactionSource) {
        listState.interactionSource.interactions.collect { interaction ->
            if (interaction is DragInteraction.Start) {
                focusManager.clearFocus()
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(AatoColors.Canvas)
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding(),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Clean, Predictable Top Header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                // Left: Chats / Triage button with amber badge when another chat needs you
                Box {
                    AatoCircleIconButton(
                        onClick = onOpenChats,
                        size = 36.dp,
                        background = AatoColors.Surface,
                        contentDescription = "Chats",
                        modifier = Modifier.testTag("aato_btn_chats"),
                    ) {
                        MenuIcon(color = AatoColors.Ink, size = 17.dp)
                    }
                    if (otherNeedsYou) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(top = 1.dp, end = 1.dp)
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(AatoColors.Amber),
                        )
                    }
                }

                // Center: Living Mark (when stream non-empty) + Animated Title + 1-Tap Model Picker Pill
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(16.dp))
                        .aatoPress(pressedScale = 0.96f, haptic = true) { onOpenModelPicker() }
                        .padding(horizontal = 6.dp, vertical = 4.dp)
                        .testTag("aato_btn_model_picker"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(9.dp),
                ) {
                    AnimatedVisibility(visible = blocks.isNotEmpty() || runningThisChat) {
                        AatoOrb(
                            running = runningThisChat,
                            needsYou = needsYou || otherNeedsYou,
                            ready = controlReady && hasKey,
                            size = 28.dp,
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        AnimatedContent(
                            targetState = headerTitle,
                            transitionSpec = {
                                fadeIn(tween(180)) togetherWith fadeOut(tween(140))
                            },
                            label = "header_title_anim",
                        ) { title ->
                            Text(
                                text = title,
                                style = AatoTypography.titleMedium,
                                color = AatoColors.Ink,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = statusLine,
                                color = when {
                                    runningThisChat -> AatoColors.Emerald
                                    needsYou -> AatoColors.Amber
                                    !hasKey || !controlReady -> AatoColors.Amber
                                    else -> AatoColors.SubInk
                                },
                                fontSize = 12.sp,
                                fontWeight = if (showLiveStatusSubtitle) FontWeight.Medium else FontWeight.Normal,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            if (!showLiveStatusSubtitle) {
                                ChevronIcon(direction = "down", color = AatoColors.Muted, size = 10.dp)
                            }
                        }
                    }
                }

                // Right: Brain / New Chat / Settings (crisp 36dp circles with 6dp gaps)
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    AatoCircleIconButton(
                        onClick = { onOpenMemory("brain") },
                        size = 36.dp,
                        background = AatoColors.Surface,
                        contentDescription = "Brain & Memory",
                        modifier = Modifier.testTag("aato_btn_brain"),
                    ) {
                        BrainIcon(color = AatoColors.Ink, size = 16.dp)
                    }
                    AatoCircleIconButton(
                        onClick = onNewChat,
                        size = 36.dp,
                        background = AatoColors.Surface,
                        contentDescription = "New chat",
                        modifier = Modifier.testTag("aato_btn_new_chat"),
                    ) {
                        PlusIcon(color = AatoColors.Ink, size = 16.dp)
                    }
                    AatoCircleIconButton(
                        onClick = onOpenSettings,
                        size = 36.dp,
                        background = AatoColors.Surface,
                        contentDescription = "Settings",
                        modifier = Modifier.testTag("aato_btn_settings"),
                    ) {
                        SlidersIcon(color = AatoColors.Ink, size = 16.dp)
                    }
                }
            }

            // Subtle 1-tap pill ONLY when Shizuku isn't ready yet and chat already has messages
            AnimatedVisibility(
                visible = !controlReady && blocks.isNotEmpty(),
                enter = expandVertically() + fadeIn(tween(AatoMotion.FAST_MS)),
                exit = shrinkVertically() + fadeOut(tween(AatoMotion.FAST_MS)),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 2.dp)
                        .boneSurface(
                            shape = RoundedCornerShape(14.dp),
                            background = AatoColors.Surface,
                            border = AatoColors.SurfaceBorder,
                        )
                        .aatoPress(pressedScale = 0.98f, haptic = true) { handleShizukuAction() }
                        .padding(horizontal = 12.dp, vertical = 9.dp)
                        .testTag("aato_shizuku_pill"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(9.dp),
                ) {
                    ShieldIcon(color = AatoColors.Amber, size = 15.dp)
                    Text(
                        text = if (shizukuStatus == ShizukuGrantHelper.Status.READY) {
                            "Shizuku is running · Tap to connect"
                        } else {
                            "Start Shizuku to control apps"
                        },
                        style = AatoTypography.bodySmall.copy(fontWeight = FontWeight.Medium),
                        color = AatoColors.Ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = if (shizukuStatus == ShizukuGrantHelper.Status.READY) "Connect" else "Open",
                        style = AatoTypography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = AatoColors.Primary,
                    )
                }
            }

            // Stream Body
            if (blocks.isEmpty() && !runningThisChat) {
                EmptyCompanionState(
                    shizukuReady = controlReady,
                    shizukuRunning = shizukuStatus == ShizukuGrantHelper.Status.READY,
                    hasKey = hasKey,
                    alertCount = alertCount,
                    skillCount = skillSlugs.size,
                    routineCount = routineCount,
                    onQuickPrompt = { prompt -> onSendPrompt(prompt, false, null) },
                    onOpenSettings = onOpenSettings,
                    onOpenBrain = { onOpenMemory("brain") },
                    onShizukuAction = { handleShizukuAction() },
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .hazeSource(state = streamHazeState),
                )
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .hazeSource(state = streamHazeState),
                    contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 128.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    items(blocks, key = { it.key }) { block ->
                        when (block) {
                            is StreamBlock.WhisperGroup -> {
                                val isLatestLive = runningThisChat && block == blocks.lastOrNull()
                                WhisperTimelineCard(
                                    entries = block.entries,
                                    isActive = isLatestLive,
                                    liveStatus = if (isLatestLive) live.status else null,
                                    latestArtifactPath = if (isLatestLive) live.latestArtifactPath else null,
                                    onOpenArtifact = { file, caption ->
                                        AatoHaptics.tick(view)
                                        lightboxArtifact = file to caption
                                    },
                                )
                            }

                            is StreamBlock.Single -> {
                                val isLatestDone = block.entry.kind == StreamStore.Kind.DONE &&
                                    block.entry.id == lastDoneEntryId &&
                                    !runningThisChat &&
                                    lastUserPrompt.isNotBlank()
                                StreamItem(
                                    entry = block.entry,
                                    onChoiceSelected = { choice ->
                                        AatoHaptics.confirm(view)
                                        val isApprove = choice.contains("approve", ignoreCase = true) ||
                                            choice.contains("confirm", ignoreCase = true) ||
                                            choice.contains("continue", ignoreCase = true) ||
                                            choice.contains("yes", ignoreCase = true)
                                        onSendPrompt(choice, isApprove, null)
                                    },
                                    onRegenerate = if (isLatestDone) {
                                        {
                                            AatoHaptics.tick(view)
                                            onSendPrompt(lastUserPrompt, false, null)
                                        }
                                    } else {
                                        null
                                    },
                                    onRetry = if (block.entry.kind == StreamStore.Kind.ERROR && lastUserPrompt.isNotBlank() && !runningThisChat) {
                                        {
                                            AatoHaptics.tick(view)
                                            onSendPrompt(lastUserPrompt, false, null)
                                        }
                                    } else {
                                        null
                                    },
                                )
                            }
                        }
                    }

                    // Live Plan Checklist Card
                    val activePlan = live.plan
                    if (runningThisChat && activePlan != null && activePlan.items.isNotEmpty()) {
                        item(key = "live_plan_card") {
                            LivePlanChecklistCard(plan = activePlan)
                        }
                    }

                    // Live Streaming Assistant Block (with Bruv 2dp blinking caret)
                    if (runningThisChat && live.streamingText.isNotBlank()) {
                        item(key = "live_streaming_block") {
                            SelectionContainer {
                                AatoMarkdown(
                                    text = live.streamingText,
                                    fontSize = 16.sp,
                                    lineHeight = 25.sp,
                                    streaming = true,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }
                    }

                    // Live Thinking Indicator (with shimmer text & optional collapsible reasoning preview)
                    if (runningThisChat && live.streamingText.isEmpty()) {
                        item(key = "thinking_pill") {
                            ThinkingInlineRow(
                                status = live.status.ifBlank { "Thinking…" },
                                thinkingText = live.thinkingText,
                            )
                        }
                    }
                }
            }
        }

        // Fixed Scroll-to-Bottom FAB (dynamically clears composer + attached image chip)
        val fabBottomOffset by animateDpAsState(
            targetValue = dockBottomExtraDp + 76.dp +
                (if (attachedImage != null) 42.dp else 0.dp) +
                (if (slashMatches.isNotEmpty()) 54.dp else 0.dp),
            animationSpec = spring(dampingRatio = 0.84f, stiffness = 420f),
            label = "scroll_fab_offset",
        )
        AnimatedVisibility(
            visible = showScrollToBottom,
            enter = scaleIn(animationSpec = AatoMotion.SnappySpring, initialScale = 0.8f) + fadeIn(tween(140)),
            exit = scaleOut(animationSpec = AatoMotion.SnappySpring, targetScale = 0.8f) + fadeOut(tween(120)),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = fabBottomOffset),
        ) {
            AatoCircleIconButton(
                onClick = {
                    val lastIdx = (listState.layoutInfo.totalItemsCount - 1).coerceAtLeast(0)
                    scope.launch { listState.animateScrollToItem(lastIdx) }
                },
                size = 38.dp,
                background = AatoColors.PillGlass,
                border = AatoColors.DockRim,
                contentDescription = "Scroll to latest",
            ) {
                ChevronIcon(direction = "down", color = AatoColors.Ink, size = 14.dp)
            }
        }

        // Bottom 32dp vertical fade scrim behind floating glass dock
        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .height(dockBottomExtraDp + 86.dp)
                .background(
                    Brush.verticalGradient(
                        0.00f to Color.Transparent,
                        0.38f to AatoColors.Canvas.copy(alpha = 0.86f),
                        1.00f to AatoColors.Canvas,
                    ),
                ),
        )

        // Bone Floating Glass Composer Dock + Detached 54dp Morphing Action Circle
        var swipeUpAccum by remember { mutableFloatStateOf(0f) }
        var swipeUpTriggered by remember { mutableStateOf(false) }
        val swipeUpThresholdPx = with(density) { 56.dp.toPx() }

        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .pointerInput(imeBottom) {
                    if (imeBottom <= navBottom) {
                        detectVerticalDragGestures(
                            onDragStart = {
                                swipeUpAccum = 0f
                                swipeUpTriggered = false
                            },
                            onVerticalDrag = { _, dragAmount ->
                                if (dragAmount < 0f && !swipeUpTriggered) {
                                    swipeUpAccum += -dragAmount
                                    if (swipeUpAccum >= swipeUpThresholdPx) {
                                        swipeUpTriggered = true
                                        AatoHaptics.thresholdActivate(view)
                                        onOpenSettings()
                                    }
                                }
                            },
                        )
                    }
                }
                .padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = dockBottomExtraDp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // Active Live Voice Call Card (expandable with live audio device picker, waveform, captions, Mute / End)
            AnimatedVisibility(
                visible = liveVoice.active,
                enter = expandVertically(expandFrom = Alignment.Bottom) + fadeIn(tween(AatoMotion.FAST_MS)),
                exit = shrinkVertically(shrinkTowards = Alignment.Bottom) + fadeOut(tween(AatoMotion.FAST_MS)),
            ) {
                var liveCallExpanded by remember { mutableStateOf(true) }
                var liveMics by remember(ctx, liveVoice.active, prefsVersion) {
                    mutableStateOf(AudioInputRouter.listAvailableMicrophones(ctx))
                }
                val btAudioGranted = remember(ctx, prefsVersion, liveMics) {
                    AudioInputRouter.hasBluetoothConnectPermission(ctx)
                }
                val currentMicPref = remember(prefsVersion) { app.prefs.asrMicDevice }

                DisposableEffect(ctx, liveVoice.active) {
                    if (!liveVoice.active) {
                        onDispose {}
                    } else {
                        liveMics = AudioInputRouter.listAvailableMicrophones(ctx)
                        val obs = AudioInputRouter.registerDeviceObserver(ctx) {
                            liveMics = AudioInputRouter.listAvailableMicrophones(ctx)
                        }
                        onDispose { runCatching { obs.close() } }
                    }
                }

                val autoResolved = remember(liveMics) {
                    AudioInputSelector.select(liveMics, AudioInputSelector.PREF_AUTO)
                }
                val activeDeviceLabel = liveVoice.activeMicLabel.ifBlank { autoResolved.displayLabel }
                val rms = if (liveVoice.muted) 0f else liveVoice.rms.coerceIn(0f, 1f)

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .boneSurface(
                            shape = RoundedCornerShape(22.dp),
                            background = if (liveVoice.muted) AatoColors.SurfaceRaised else AatoColors.Surface,
                            border = if (liveVoice.muted) AatoColors.SurfaceBorder else AatoColors.EmeraldStroke,
                        )
                        .padding(horizontal = 14.dp, vertical = 12.dp)
                        .testTag("aato_live_voice_strip"),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    // Header row: waveform + live status/caption + expand toggle + Mute + End
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        val barScales = listOf(0.45f, 0.82f, 1.0f, 0.75f, 0.42f)
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(2.5.dp),
                            modifier = Modifier
                                .height(22.dp)
                                .aatoPress(pressedScale = 0.94f, haptic = true) {
                                    liveCallExpanded = !liveCallExpanded
                                },
                        ) {
                            barScales.forEach { mult ->
                                val h by animateDpAsState(
                                    targetValue = (4f + (rms * 17f * mult)).dp,
                                    animationSpec = tween(durationMillis = 75),
                                    label = "skydive_bar_$mult",
                                )
                                Box(
                                    modifier = Modifier
                                        .width(3.dp)
                                        .height(h)
                                        .clip(CircleShape)
                                        .background(if (liveVoice.muted) AatoColors.Muted else AatoColors.Emerald),
                                )
                            }
                        }

                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .aatoPress(pressedScale = 0.98f, haptic = false) {
                                    liveCallExpanded = !liveCallExpanded
                                },
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = when {
                                    liveVoice.partial.isNotBlank() -> "\"${liveVoice.partial}\""
                                    liveVoice.muted -> "Voice call · Muted"
                                    else -> liveVoice.status.ifBlank { "Voice call · Listening" }
                                },
                                style = AatoTypography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = AatoColors.Ink,
                                maxLines = if (liveCallExpanded) 2 else 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = liveVoice.error?.takeIf { it.isNotBlank() }
                                    ?: "$activeDeviceLabel${if (liveVoice.isBluetoothMic) " · Voice call" else ""}",
                                style = AatoTypography.bodySmall.copy(fontSize = 11.sp),
                                color = if (liveVoice.error != null) AatoColors.Amber else AatoColors.SubInk,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }

                        Box(
                            modifier = Modifier
                                .size(28.dp)
                                .clip(CircleShape)
                                .background(AatoColors.Canvas)
                                .aatoPress(pressedScale = 0.90f, haptic = true) {
                                    liveCallExpanded = !liveCallExpanded
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            ChevronIcon(
                                direction = if (liveCallExpanded) "down" else "up",
                                color = AatoColors.SubInk,
                                size = 12.dp,
                            )
                        }

                        Box(
                            modifier = Modifier
                                .boneSurface(
                                    shape = CircleShape,
                                    background = if (liveVoice.muted) AatoColors.Primary else AatoColors.Canvas,
                                    border = if (liveVoice.muted) Color.Transparent else AatoColors.SurfaceBorder,
                                )
                                .aatoPress(pressedScale = 0.94f, haptic = true) {
                                    AatoLiveVoiceService.toggleMute(ctx)
                                }
                                .padding(horizontal = 11.dp, vertical = 6.dp)
                                .testTag("aato_live_voice_mute"),
                        ) {
                            Text(
                                text = if (liveVoice.muted) "Unmute" else "Mute",
                                style = AatoTypography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = if (liveVoice.muted) AatoColors.OnPrimary else AatoColors.Ink,
                            )
                        }

                        Box(
                            modifier = Modifier
                                .size(28.dp)
                                .clip(CircleShape)
                                .background(AatoColors.DangerTint)
                                .aatoPress(pressedScale = 0.90f, haptic = true) {
                                    AatoLiveVoiceService.stopLive(ctx)
                                }
                                .testTag("aato_live_voice_end"),
                            contentAlignment = Alignment.Center,
                        ) {
                            CloseIcon(color = AatoColors.Danger, size = 11.dp)
                        }
                    }

                    // Expanded live call drawer: audio level bar + inline mic device switcher
                    AnimatedVisibility(
                        visible = liveCallExpanded,
                        enter = expandVertically() + fadeIn(tween(AatoMotion.FAST_MS)),
                        exit = shrinkVertically() + fadeOut(tween(AatoMotion.FAST_MS)),
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            val levelFrac by animateFloatAsState(
                                targetValue = if (liveVoice.muted) 0f else rms.coerceIn(0.03f, 1f),
                                animationSpec = tween(75),
                                label = "live_call_level",
                            )
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(3.dp)
                                    .clip(CircleShape)
                                    .background(AatoColors.Canvas),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth(levelFrac)
                                        .height(3.dp)
                                        .clip(CircleShape)
                                        .background(if (liveVoice.muted) AatoColors.Muted else AatoColors.Emerald),
                                )
                            }

                            val micOptions = remember(liveMics, autoResolved) {
                                val opts = mutableListOf(
                                    AudioInputSelector.PREF_AUTO to "Auto (${autoResolved.displayLabel})",
                                )
                                for (dev in liveMics) {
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
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                for ((key, label) in micOptions) {
                                    val selected = currentMicPref.equals(key, ignoreCase = true)
                                    Box(
                                        modifier = Modifier
                                            .boneSurface(
                                                shape = CircleShape,
                                                background = if (selected) AatoColors.Primary else AatoColors.Canvas,
                                                border = if (selected) Color.Transparent else AatoColors.SurfaceBorder,
                                            )
                                            .aatoPress(pressedScale = 0.94f, haptic = true) {
                                                AatoLiveVoiceService.switchMicDevice(ctx, key)
                                            }
                                            .padding(horizontal = 11.dp, vertical = 6.dp),
                                    ) {
                                        Text(
                                            text = label,
                                            style = AatoTypography.labelSmall.copy(
                                                fontSize = 11.5.sp,
                                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                            ),
                                            color = if (selected) AatoColors.OnPrimary else AatoColors.SubInk,
                                            maxLines = 1,
                                        )
                                    }
                                }
                                if (!btAudioGranted) {
                                    Box(
                                        modifier = Modifier
                                            .boneSurface(
                                                shape = CircleShape,
                                                background = AatoColors.Canvas,
                                                border = AatoColors.Amber.copy(alpha = 0.45f),
                                            )
                                            .aatoPress(pressedScale = 0.94f, haptic = true) {
                                                app.prefs.askedBluetoothAudioPerm = true
                                                micPermLauncher.launch(arrayOf(Manifest.permission.BLUETOOTH_CONNECT))
                                            }
                                            .padding(horizontal = 11.dp, vertical = 6.dp),
                                    ) {
                                        Text(
                                            text = "Allow Bluetooth",
                                            style = AatoTypography.labelSmall.copy(fontSize = 11.5.sp),
                                            color = AatoColors.Amber,
                                        )
                                    }
                                }
                            }

                            if (liveVoice.lastUtterance.isNotBlank()) {
                                Text(
                                    text = "Heard: \"${liveVoice.lastUtterance}\"",
                                    style = AatoTypography.bodySmall.copy(fontSize = 11.sp),
                                    color = AatoColors.Muted,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }

            // Subtle voice status / error toast pill
            AnimatedVisibility(
                visible = voiceError != null,
                enter = expandVertically() + fadeIn(),
                exit = shrinkVertically() + fadeOut(),
            ) {
                Box(
                    modifier = Modifier
                        .boneSurface(
                            shape = RoundedCornerShape(99.dp),
                            background = AatoColors.AmberTint,
                            border = AatoColors.AmberStroke,
                        )
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Text(
                        text = voiceError.orEmpty(),
                        style = AatoTypography.bodySmall,
                        color = AatoColors.Amber,
                    )
                }
            }

            // Inline Skill & Quick Command Palette when typing "/"
            AnimatedVisibility(
                visible = slashMatches.isNotEmpty(),
                enter = expandVertically(expandFrom = Alignment.Bottom) + fadeIn(tween(AatoMotion.MENU_IN_MS)),
                exit = shrinkVertically(shrinkTowards = Alignment.Bottom) + fadeOut(tween(AatoMotion.MENU_OUT_MS)),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .boneSurface(
                            shape = RoundedCornerShape(18.dp),
                            background = AatoColors.PillGlass,
                            border = AatoColors.DockRim,
                        )
                        .padding(vertical = 4.dp),
                ) {
                    slashMatches.forEachIndexed { idx, item ->
                        if (idx > 0) AatoHairlineDivider(startInset = 14.dp, endInset = 14.dp)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .aatoPress(pressedScale = 0.98f, haptic = true) {
                                    input = TextFieldValue(
                                        text = item.prompt,
                                        selection = TextRange(item.prompt.length),
                                    )
                                }
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Text(
                                text = item.command,
                                style = TextStyle(
                                    color = AatoColors.Emerald,
                                    fontSize = 12.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    fontFamily = FontFamily.Monospace,
                                ),
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = item.title,
                                    style = AatoTypography.labelMedium,
                                    color = AatoColors.Ink,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = item.subtitle,
                                    style = AatoTypography.bodySmall,
                                    color = AatoColors.Muted,
                                    fontSize = 11.5.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }

            // Attached photo preview chip with smooth AnimatedVisibility
            AnimatedVisibility(
                visible = attachedImage != null,
                enter = expandVertically(expandFrom = Alignment.Bottom) + fadeIn(tween(160)),
                exit = shrinkVertically(shrinkTowards = Alignment.Bottom) + fadeOut(tween(120)),
            ) {
                attachedImage?.let { picked ->
                    Row(
                        modifier = Modifier
                            .boneSurface(
                                shape = RoundedCornerShape(99.dp),
                                background = AatoColors.SurfaceRaised,
                                border = AatoColors.SurfaceBorder,
                            )
                            .padding(start = 6.dp, end = 8.dp, top = 5.dp, bottom = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Image(
                            bitmap = picked.preview,
                            contentDescription = "Attached image preview",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .size(24.dp)
                                .clip(CircleShape),
                        )
                        Text(
                            text = "Image attached",
                            style = AatoTypography.labelMedium,
                            color = AatoColors.Ink,
                        )
                        Box(
                            modifier = Modifier
                                .size(22.dp)
                                .clip(CircleShape)
                                .aatoPress(pressedScale = 0.88f, haptic = true) { attachedImage = null },
                            contentAlignment = Alignment.Center,
                        ) {
                            CloseIcon(color = AatoColors.SubInk, size = 10.dp)
                        }
                    }
                }
            }

            // 54dp Haze Frosted Glass Input Pill + 54dp Detached Morphing Action Circle
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 54.dp, max = 132.dp)
                        .aatoGlassSurface(
                            hazeState = streamHazeState,
                            shape = ContinuousRoundedRectangle(27.dp),
                            tintColor = AatoColors.PillGlass,
                            border = AatoColors.DockRim,
                            blurRadius = 24.dp,
                        )
                        .padding(start = 13.dp, end = 18.dp, top = 12.dp, bottom = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    AnimatedVisibility(visible = !runningThisChat) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier = Modifier
                                    .size(30.dp)
                                    .clip(CircleShape)
                                    .aatoPress(pressedScale = 0.88f, haptic = true) {
                                        photoPicker.launch(
                                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                                        )
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                ImageAttachIcon(
                                    color = if (attachedImage != null) AatoColors.Emerald else AatoColors.SubInk,
                                    size = 18.dp,
                                )
                            }
                            Spacer(Modifier.width(8.dp))
                        }
                    }

                    Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                        if (input.text.isEmpty()) {
                            Text(
                                text = when {
                                    runningThisChat -> "Steer aato mid-run…"
                                    attachedImage != null -> "Ask about this image…"
                                    else -> "Message aato or type /…"
                                },
                                style = AatoTypography.bodyMedium,
                                color = AatoColors.SubInk,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        BasicTextField(
                            value = input,
                            onValueChange = { input = it },
                            maxLines = 4,
                            textStyle = AatoTypography.bodyMedium.copy(color = AatoColors.Ink),
                            cursorBrush = SolidColor(AatoColors.Primary),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                            keyboardActions = KeyboardActions(onSend = { dispatchComposerInput() }),
                            modifier = Modifier
                                .fillMaxWidth()
                                .aatoComposerEnterKeys(
                                    getValue = { input },
                                    setValue = { input = it },
                                    onSend = { dispatchComposerInput() },
                                )
                                .testTag("aato_composer_input"),
                        )
                    }
                }

                // Morphing 54dp Action Circle (Voice Chat -> Send -> Stop)
                val hasInput = input.text.isNotBlank() || attachedImage != null
                val actionMode = when {
                    runningThisChat && !hasInput -> ComposerActionMode.STOP
                    hasInput -> ComposerActionMode.SEND
                    else -> ComposerActionMode.VOICE_CHAT
                }
                val actionBg by animateColorAsState(
                    targetValue = when (actionMode) {
                        ComposerActionMode.STOP -> AatoColors.DangerTint
                        ComposerActionMode.SEND -> AatoColors.Primary
                        ComposerActionMode.VOICE_CHAT -> if (liveVoice.active && !liveVoice.muted) AatoColors.Emerald else AatoColors.EmeraldTint
                    },
                    animationSpec = tween(durationMillis = AatoMotion.FAST_MS),
                    label = "composer_action_bg",
                )
                val actionBorder by animateColorAsState(
                    targetValue = when (actionMode) {
                        ComposerActionMode.STOP -> AatoColors.DangerStroke
                        ComposerActionMode.SEND -> Color.Transparent
                        ComposerActionMode.VOICE_CHAT -> AatoColors.EmeraldStroke
                    },
                    animationSpec = tween(durationMillis = AatoMotion.FAST_MS),
                    label = "composer_action_border",
                )

                Box(
                    modifier = Modifier
                        .size(54.dp)
                        .aatoGlassSurface(
                            hazeState = null,
                            shape = CircleShape,
                            tintColor = actionBg,
                            border = actionBorder,
                            blurRadius = 24.dp,
                        )
                        .aatoPress(pressedScale = 0.90f) {
                            when (actionMode) {
                                ComposerActionMode.STOP -> {
                                    AatoHaptics.reject(view)
                                    onStopRun()
                                }
                                ComposerActionMode.SEND -> dispatchComposerInput()
                                ComposerActionMode.VOICE_CHAT -> onLaunchSkydiveTap()
                            }
                        }
                        .testTag("aato_btn_action"),
                    contentAlignment = Alignment.Center,
                ) {
                    AnimatedContent(
                        targetState = actionMode,
                        transitionSpec = {
                            (scaleIn(animationSpec = AatoMotion.SnappySpring, initialScale = 0.72f) + fadeIn(tween(110)))
                                .togetherWith(
                                    scaleOut(animationSpec = AatoMotion.SnappySpring, targetScale = 0.72f) + fadeOut(tween(90)),
                                )
                        },
                        label = "composer_action_icon",
                    ) { mode ->
                        when (mode) {
                            ComposerActionMode.STOP -> StopIcon(color = AatoColors.Danger, size = 16.dp)
                            ComposerActionMode.SEND -> ArrowUpIcon(color = AatoColors.OnPrimary, size = 18.dp)
                            ComposerActionMode.VOICE_CHAT -> WaveformIcon(
                                color = if (liveVoice.active && !liveVoice.muted) AatoColors.OnPrimary else AatoColors.Emerald,
                                size = 20.dp,
                            )
                        }
                    }
                }
            }
        }

        // Full-Screen Obsidian Image Lightbox for Screenshot Artifacts
        lightboxArtifact?.let { (file, caption) ->
            ArtifactLightboxDialog(
                file = file,
                caption = caption,
                onDismiss = { lightboxArtifact = null },
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EmptyCompanionState(
    shizukuReady: Boolean,
    shizukuRunning: Boolean,
    hasKey: Boolean,
    alertCount: Int,
    skillCount: Int,
    routineCount: Int,
    onQuickPrompt: (String) -> Unit,
    onOpenSettings: () -> Unit,
    onOpenBrain: () -> Unit,
    onShizukuAction: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .verticalScroll(rememberScrollState())
            .padding(start = 20.dp, end = 20.dp, top = 20.dp, bottom = 116.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Spacer(Modifier.height(24.dp))

        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            AatoOrb(
                running = false,
                needsYou = !hasKey || !shizukuReady,
                ready = hasKey && shizukuReady,
                size = 58.dp,
            )
            Text(
                text = "What should get done?",
                style = AatoTypography.headlineSmall,
                color = AatoColors.Ink,
                textAlign = TextAlign.Center,
            )
            if (!shizukuReady && hasKey) {
                AatoTonalButton(
                    onClick = onShizukuAction,
                    height = 38.dp,
                    shape = AatoShapes.Pill,
                    containerColor = AatoColors.AmberTint,
                    contentColor = AatoColors.Amber,
                ) {
                    Text(
                        text = if (shizukuRunning) "Connect Shizuku" else "Start Shizuku",
                        style = AatoTypography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            } else if (hasKey) {
                val summaryParts = buildList {
                    if (alertCount > 0) add("$alertCount ${if (alertCount == 1) "alert" else "alerts"}")
                    if (skillCount > 0) add("$skillCount ${if (skillCount == 1) "skill" else "skills"}")
                    if (routineCount > 0) add("$routineCount ${if (routineCount == 1) "routine" else "routines"}")
                }
                if (summaryParts.isNotEmpty()) {
                    Text(
                        text = summaryParts.joinToString("  ·  "),
                        style = AatoTypography.bodySmall,
                        color = AatoColors.SubInk,
                        modifier = Modifier
                            .clip(AatoShapes.Small)
                            .clickable(onClick = onOpenBrain)
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
            }
        }

        Spacer(Modifier.height(28.dp))

        if (!hasKey) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .boneSurface(
                        shape = AatoShapes.Large,
                        background = AatoColors.Surface,
                        border = AatoColors.AmberStroke,
                    )
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Text(
                    text = "Add your LLM API key to start running autonomous tasks.",
                    style = AatoTypography.bodyMedium,
                    color = AatoColors.Ink,
                )
                AatoPrimaryButton(
                    onClick = onOpenSettings,
                    modifier = Modifier.fillMaxWidth(),
                    height = 48.dp,
                ) {
                    Text(
                        text = "Finish setup",
                        style = AatoTypography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        } else {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    StarterActionCard(
                        title = if (shizukuReady) "Battery & storage" else "Guide my setup",
                        subtitle = if (shizukuReady) "Check in Settings" else "Walk me through Shizuku",
                        icon = { BoltIcon(color = AatoColors.Emerald, size = 16.dp) },
                        onClick = {
                            if (shizukuReady) {
                                onQuickPrompt("Open Settings and check my battery level and storage usage.")
                            } else {
                                onQuickPrompt("Walk me step by step through starting Shizuku on Android and setting up aato's notification shade dock and permissions.")
                            }
                        },
                        modifier = Modifier.weight(1f),
                    )
                    StarterActionCard(
                        title = "Recent alerts",
                        subtitle = "Summarize ledger",
                        icon = { BellIcon(color = AatoColors.Amber, size = 16.dp) },
                        onClick = { onQuickPrompt("Summarize my recent payment alerts, deliveries, and important notifications.") },
                        modifier = Modifier.weight(1f),
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    StarterActionCard(
                        title = "Upcoming plans",
                        subtitle = "Scan calendar",
                        icon = { CalendarIcon(color = AatoColors.Blue, size = 16.dp) },
                        onClick = { onQuickPrompt("Check my calendar for upcoming trips and meetings.") },
                        modifier = Modifier.weight(1f),
                    )
                    StarterActionCard(
                        title = "Morning brief",
                        subtitle = "Daily snapshot",
                        icon = { SparkIcon(color = AatoColors.Ink, size = 16.dp) },
                        onClick = { onQuickPrompt("Prepare a crisp morning brief from my calendar and recent notifications.") },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun StarterActionCard(
    title: String,
    subtitle: String,
    icon: @Composable () -> Unit,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .boneSurface(
                shape = ContinuousRoundedRectangle(20.dp),
                background = AatoColors.Surface,
            )
            .aatoPress(pressedScale = 0.96f, haptic = true, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 15.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier = Modifier
                .size(32.dp)
                .boneSurface(
                    shape = ContinuousRoundedRectangle(10.dp),
                    background = AatoColors.SurfaceRaised,
                ),
            contentAlignment = Alignment.Center,
        ) {
            icon()
        }
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                style = AatoTypography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = AatoColors.Ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = subtitle,
                style = AatoTypography.bodySmall,
                color = AatoColors.SubInk,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * Live Plan Checklist Card showing step progress, emerald completed checks, pulsing active step,
 * and muted upcoming steps.
 */
@Composable
private fun LivePlanChecklistCard(plan: AgentSession.PlanState) {
    val total = plan.items.size
    val activeIdx = plan.items.indexOfFirst { it.status == AgentSession.PlanStatus.IN_PROGRESS }
        .takeIf { it >= 0 }
        ?: plan.completedCount.coerceAtMost((total - 1).coerceAtLeast(0))
    val stepNum = (activeIdx + 1).coerceAtMost(total)
    val headline = plan.activeItem?.title?.let { "Step $stepNum of $total · $it" }
        ?: "$total of $total complete"

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .boneSurface(
                shape = RoundedCornerShape(20.dp),
                background = AatoColors.Surface,
                border = AatoColors.SurfaceBorder,
            )
            .padding(15.dp),
        verticalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "PLAN",
                style = AatoTypography.labelSmall,
                color = AatoColors.Emerald,
            )
            Text(
                text = headline,
                style = TextStyle(
                    color = AatoColors.Ink,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    fontFeatureSettings = TABULAR_NUMS,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }

        Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
            plan.items.forEach { item ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(9.dp),
                ) {
                    Box(
                        modifier = Modifier.size(16.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        when (item.status) {
                            AgentSession.PlanStatus.COMPLETED ->
                                CheckIcon(color = AatoColors.Emerald, size = 12.dp)
                            AgentSession.PlanStatus.IN_PROGRESS ->
                                AatoPulsingDot(color = AatoColors.Emerald, pulsing = true, size = 6.dp)
                            AgentSession.PlanStatus.FAILED ->
                                Box(Modifier.size(6.dp).clip(CircleShape).background(AatoColors.Danger))
                            AgentSession.PlanStatus.PENDING ->
                                Box(
                                    modifier = Modifier
                                        .size(6.dp)
                                        .clip(CircleShape)
                                        .background(AatoColors.Handle),
                                )
                        }
                    }
                    Text(
                        text = item.title,
                        style = AatoTypography.bodySmall,
                        fontWeight = if (item.status == AgentSession.PlanStatus.IN_PROGRESS) {
                            FontWeight.Medium
                        } else {
                            FontWeight.Normal
                        },
                        color = when (item.status) {
                            AgentSession.PlanStatus.IN_PROGRESS -> AatoColors.Ink
                            AgentSession.PlanStatus.COMPLETED -> AatoColors.SubInk
                            AgentSession.PlanStatus.FAILED -> AatoColors.Danger
                            AgentSession.PlanStatus.PENDING -> AatoColors.Muted
                        },
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/**
 * Upgraded collapsible work timeline with zero idle infinite-animation leaks, smooth animated
 * expansion, rotating chevron, tabular numerals, and inline clickable screenshot thumbnails.
 */
@Composable
private fun WhisperTimelineCard(
    entries: List<StreamStore.Entry>,
    isActive: Boolean,
    liveStatus: String?,
    latestArtifactPath: String?,
    onOpenArtifact: (File, String) -> Unit,
) {
    val app = AatoApp.instance
    var expanded by remember(entries.first().id) { mutableStateOf(false) }

    val totalMs = remember(entries) {
        entries.sumOf { parseWhisperMeta(it.meta).durationMs }
    }
    val hasErrors = remember(entries) {
        entries.any { parseWhisperMeta(it.meta).exitCode != 0 }
    }
    val durationLabel = if (totalMs >= 1000L) {
        String.format(Locale.ROOT, "%.1fs", totalMs / 1000.0)
    } else if (totalMs > 0L) {
        "${totalMs}ms"
    } else {
        ""
    }
    val headline = when {
        isActive -> liveStatus?.ifBlank { entries.last().title } ?: entries.last().title
        else -> {
            val count = "${entries.size} ${if (entries.size == 1) "step" else "steps"}"
            if (durationLabel.isNotEmpty()) "$count · $durationLabel" else count
        }
    }

    val containerBg by animateColorAsState(
        targetValue = if (expanded) AatoColors.Surface else Color.Transparent,
        animationSpec = tween(durationMillis = 180, easing = AatoMotion.BoneEase),
        label = "whisper_bg",
    )
    val containerBorder by animateColorAsState(
        targetValue = if (expanded) AatoColors.SurfaceBorder else Color.Transparent,
        animationSpec = tween(durationMillis = 180, easing = AatoMotion.BoneEase),
        label = "whisper_border",
    )
    val headerPadH by animateDpAsState(
        targetValue = if (expanded) 14.dp else 2.dp,
        animationSpec = spring(dampingRatio = 0.84f, stiffness = 420f),
        label = "whisper_pad_h",
    )
    val headerPadV by animateDpAsState(
        targetValue = if (expanded) 11.dp else 4.dp,
        animationSpec = spring(dampingRatio = 0.84f, stiffness = 420f),
        label = "whisper_pad_v",
    )
    val chevronAngle by animateFloatAsState(
        targetValue = if (expanded) 270f else 90f,
        animationSpec = AatoMotion.DetentSpring,
        label = "whisper_chevron_angle",
    )

    val dotColor = when {
        isActive -> AatoColors.Emerald
        hasErrors -> AatoColors.Amber
        else -> AatoColors.Muted
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .boneSurface(
                shape = RoundedCornerShape(18.dp),
                background = containerBg,
                border = containerBorder,
            ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .aatoPress(pressedScale = 0.98f, haptic = true) { expanded = !expanded }
                .padding(horizontal = headerPadH, vertical = headerPadV),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AatoPulsingDot(
                color = dotColor,
                pulsing = isActive,
                size = 7.dp,
            )
            Spacer(Modifier.width(7.dp))
            if (isActive) {
                AatoShimmerText(
                    text = headline,
                    baseColor = AatoColors.SubInk,
                    highlightColor = AatoColors.Ink,
                    fontSize = 12.5.sp,
                    modifier = Modifier.weight(1f),
                )
            } else {
                Text(
                    text = headline,
                    style = TextStyle(
                        color = AatoColors.SubInk,
                        fontSize = 12.5.sp,
                        fontWeight = if (expanded) FontWeight.Medium else FontWeight.Normal,
                        fontFeatureSettings = TABULAR_NUMS,
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
            Spacer(Modifier.width(8.dp))
            ChevronIcon(
                color = AatoColors.Muted,
                size = 13.dp,
                rotationDegrees = chevronAngle,
            )
        }

        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically(
                animationSpec = spring<IntSize>(dampingRatio = 0.9f, stiffness = 280f),
            ) + fadeIn(tween(160)),
            exit = shrinkVertically(
                animationSpec = spring<IntSize>(dampingRatio = 0.9f, stiffness = 320f),
            ) + fadeOut(tween(120)),
        ) {
            Column(
                modifier = Modifier.padding(start = 14.dp, end = 14.dp, bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (e in entries) {
                    val m = parseWhisperMeta(e.meta)
                    val artifactFile = remember(e.id, e.meta, e.body) {
                        resolveWhisperArtifactFile(app, e.meta, e.body)
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .boneSurface(
                                shape = RoundedCornerShape(12.dp),
                                background = AatoColors.Canvas,
                                border = AatoColors.Hairline,
                            )
                            .padding(horizontal = 12.dp, vertical = 9.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(
                                    modifier = Modifier
                                        .size(5.5.dp)
                                        .clip(CircleShape)
                                        .background(if (m.exitCode == 0) AatoColors.Emerald else AatoColors.Danger),
                                )
                                Spacer(Modifier.width(7.dp))
                                Text(
                                    text = e.title.ifBlank { "Command" },
                                    color = AatoColors.Ink,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                    modifier = Modifier.weight(1f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (m.durationMs > 0L) {
                                    Text(
                                        text = if (m.durationMs >= 1000L) {
                                            String.format(Locale.ROOT, "%.1fs", m.durationMs / 1000.0)
                                        } else {
                                            "${m.durationMs}ms"
                                        },
                                        style = TextStyle(
                                            color = AatoColors.Muted,
                                            fontSize = 10.5.sp,
                                            fontFamily = FontFamily.Monospace,
                                            fontFeatureSettings = TABULAR_NUMS,
                                        ),
                                    )
                                }
                            }
                            if (e.body.isNotBlank()) {
                                val isFileOp = e.body.startsWith("read ") || e.body.startsWith("write ") || e.body.startsWith("/memory/")
                                Text(
                                    text = if (isFileOp) e.body else "$ ${e.body}",
                                    color = AatoColors.SubInk,
                                    fontSize = 11.sp,
                                    lineHeight = 16.sp,
                                    fontFamily = FontFamily.Monospace,
                                    maxLines = 4,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            if (m.preview.isNotBlank() && artifactFile == null) {
                                Text(
                                    text = m.preview.take(180),
                                    color = AatoColors.Muted,
                                    fontSize = 10.5.sp,
                                    lineHeight = 15.sp,
                                    fontFamily = FontFamily.Monospace,
                                    maxLines = 3,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }

                        if (artifactFile != null) {
                            ScreenshotArtifactThumb(
                                file = artifactFile,
                                onClick = { onOpenArtifact(artifactFile, e.title.ifBlank { artifactFile.name }) },
                            )
                        }
                    }
                }

                // Live latest screenshot fallback if not yet recorded as an entry
                val liveFile = remember(latestArtifactPath, entries.size) {
                    val path = latestArtifactPath?.takeIf { it.isNotBlank() } ?: return@remember null
                    val alreadyInEntries = entries.any { it.body.contains(path) || it.meta.contains(path) }
                    if (alreadyInEntries) null else resolveSafeArtifactFile(app, path)
                }
                if (liveFile != null) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .boneSurface(
                                shape = RoundedCornerShape(12.dp),
                                background = AatoColors.Canvas,
                                border = AatoColors.Hairline,
                            )
                            .padding(horizontal = 12.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = "Latest screen capture",
                            style = AatoTypography.bodySmall,
                            color = AatoColors.SubInk,
                        )
                        ScreenshotArtifactThumb(
                            file = liveFile,
                            onClick = { onOpenArtifact(liveFile, "Latest screen capture") },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ScreenshotArtifactThumb(
    file: File,
    onClick: () -> Unit,
) {
    var thumb by remember(file.absolutePath) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(file.absolutePath) {
        thumb = withContext(Dispatchers.IO) { decodeThumbnail(file, maxDim = 180) }
    }
    Box(
        modifier = Modifier
            .size(width = 42.dp, height = 64.dp)
            .boneSurface(
                shape = RoundedCornerShape(8.dp),
                background = AatoColors.Surface,
                border = AatoColors.SurfaceBorder,
            )
            .aatoPress(pressedScale = 0.94f, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        val bmp = thumb
        if (bmp != null) {
            Image(
                bitmap = bmp,
                contentDescription = "Captured screen thumbnail",
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            ExpandIcon(color = AatoColors.Muted, size = 14.dp)
        }
    }
}

@Composable
private fun ArtifactLightboxDialog(
    file: File,
    caption: String,
    onDismiss: () -> Unit,
) {
    var fullBitmap by remember(file.absolutePath) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(file.absolutePath) {
        fullBitmap = withContext(Dispatchers.IO) { decodeThumbnail(file, maxDim = 1440) }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xEE09090C))
                .clickable(
                    indication = null,
                    interactionSource = remember { MutableInteractionSource() },
                    onClick = onDismiss,
                )
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(20.dp),
        ) {
            Row(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = caption,
                    style = AatoTypography.labelLarge,
                    color = Color(0xFFF4F4F7),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(end = 12.dp),
                )
                AatoCircleIconButton(
                    onClick = onDismiss,
                    size = 36.dp,
                    background = Color(0xFF1E1E26),
                    border = Color(0x28FFFFFF),
                    contentDescription = "Close preview",
                ) {
                    CloseIcon(color = Color(0xFFF4F4F7), size = 14.dp)
                }
            }

            val bmp = fullBitmap
            if (bmp != null) {
                Image(
                    bitmap = bmp,
                    contentDescription = caption,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .fillMaxWidth()
                        .padding(vertical = 52.dp)
                        .clip(RoundedCornerShape(16.dp)),
                )
            } else {
                Text(
                    text = "Loading preview…",
                    style = AatoTypography.bodySmall,
                    color = Color(0xFF9898A6),
                    modifier = Modifier.align(Alignment.Center),
                )
            }
        }
    }
}

private data class WhisperMeta(val exitCode: Int, val durationMs: Long, val preview: String)

private fun parseWhisperMeta(meta: String): WhisperMeta {
    if (meta.isBlank()) return WhisperMeta(0, 0L, "")
    if (meta.startsWith("artifact|")) return WhisperMeta(0, 0L, meta)
    val p1 = meta.indexOf('|')
    if (p1 < 0) return WhisperMeta(0, 0L, meta)
    val p2 = meta.indexOf('|', p1 + 1)
    if (p2 < 0) return WhisperMeta(meta.substring(0, p1).toIntOrNull() ?: 0, 0L, meta.substring(p1 + 1))
    return WhisperMeta(
        exitCode = meta.substring(0, p1).toIntOrNull() ?: 0,
        durationMs = meta.substring(p1 + 1, p2).toLongOrNull() ?: 0L,
        preview = meta.substring(p2 + 1),
    )
}

private val SCREENSHOT_PATH_REGEX = Regex("(?:/memory/)?scratch/shot-[^\\s|\"']+\\.(?:jpg|jpeg|png)", RegexOption.IGNORE_CASE)

private fun resolveWhisperArtifactFile(app: AatoApp, meta: String, body: String): File? {
    if (meta.startsWith("artifact|")) {
        val parts = meta.split('|')
        val path = parts.getOrNull(2).orEmpty()
        if (path.isNotBlank()) return resolveSafeArtifactFile(app, path)
    }
    val match = SCREENSHOT_PATH_REGEX.find(meta) ?: SCREENSHOT_PATH_REGEX.find(body)
    return match?.value?.let { resolveSafeArtifactFile(app, it) }
}

private fun resolveSafeArtifactFile(app: AatoApp, virtualPath: String): File? = runCatching {
    val f = app.memory.resolveSafe(virtualPath).toFile()
    if (f.exists() && f.isFile) f else null
}.getOrNull()

private fun decodeThumbnail(file: File, maxDim: Int): ImageBitmap? = runCatching {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.absolutePath, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    val largest = maxOf(bounds.outWidth, bounds.outHeight)
    var sample = 1
    while ((largest / (sample * 2)) >= maxDim) sample *= 2
    val opts = BitmapFactory.Options().apply { inSampleSize = sample }
    BitmapFactory.decodeFile(file.absolutePath, opts)?.asImageBitmap()
}.getOrNull()

@Composable
private fun ThinkingInlineRow(
    status: String,
    thinkingText: String,
) {
    var showThought by remember { mutableStateOf(false) }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier.padding(horizontal = 2.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            AatoPulsingDot(
                color = AatoColors.Emerald,
                pulsing = true,
                size = 7.dp,
            )
            AatoShimmerText(
                text = status,
                baseColor = AatoColors.SubInk,
                highlightColor = AatoColors.Ink,
                fontSize = 13.sp,
                modifier = Modifier.weight(1f),
            )
            if (thinkingText.isNotBlank()) {
                Box(
                    modifier = Modifier
                        .boneSurface(
                            shape = RoundedCornerShape(99.dp),
                            background = AatoColors.Surface,
                            border = AatoColors.SurfaceBorder,
                        )
                        .aatoPress(pressedScale = 0.94f, haptic = true) { showThought = !showThought }
                        .padding(horizontal = 9.dp, vertical = 3.dp),
                ) {
                    Text(
                        text = if (showThought) "Hide thought" else "Reasoning",
                        style = AatoTypography.labelSmall,
                        color = AatoColors.SubInk,
                    )
                }
            }
        }

        AnimatedVisibility(
            visible = showThought && thinkingText.isNotBlank(),
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut(),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .boneSurface(
                        shape = RoundedCornerShape(14.dp),
                        background = AatoColors.Surface,
                        border = AatoColors.SurfaceBorder,
                    )
                    .padding(12.dp),
            ) {
                Text(
                    text = thinkingText.takeLast(600),
                    style = AatoTypography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    color = AatoColors.SubInk,
                    maxLines = 8,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StreamItem(
    entry: StreamStore.Entry,
    onChoiceSelected: (String) -> Unit,
    onRegenerate: (() -> Unit)? = null,
    onRetry: (() -> Unit)? = null,
) {
    val ctx = LocalContext.current
    val view = LocalView.current

    when (entry.kind) {
        StreamStore.Kind.USER -> {
            val userCaption = when (entry.meta) {
                "steer" -> "Steered mid-run"
                "image" -> "Image attached"
                else -> null
            }
            Column(modifier = Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
                if (userCaption != null) {
                    Text(
                        text = userCaption,
                        style = AatoTypography.labelSmall,
                        color = AatoColors.Muted,
                        modifier = Modifier.padding(end = 6.dp, bottom = 4.dp),
                    )
                }
                Box(
                    modifier = Modifier
                        .widthIn(max = 290.dp)
                        .boneSurface(
                            shape = RoundedCornerShape(22.dp, 22.dp, 6.dp, 22.dp),
                            background = AatoColors.SurfaceRaised,
                            border = AatoColors.SurfaceBorder,
                        )
                        .padding(horizontal = 16.dp, vertical = 11.dp),
                ) {
                    Text(
                        text = entry.body,
                        style = AatoTypography.bodyMedium,
                        color = AatoColors.Ink,
                    )
                }
            }
        }

        StreamStore.Kind.WHISPER -> {
            // Rendered via WhisperTimelineCard
        }

        StreamStore.Kind.NOTIFY -> {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .boneSurface(
                        shape = RoundedCornerShape(20.dp),
                        background = AatoColors.Surface,
                        border = AatoColors.SurfaceBorder,
                    )
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(Modifier.size(6.5.dp).clip(CircleShape).background(AatoColors.Emerald))
                    Text(
                        text = entry.title,
                        style = AatoTypography.titleMedium,
                        color = AatoColors.Ink,
                    )
                }
                if (entry.body.isNotBlank()) {
                    AatoMarkdown(
                        text = entry.body,
                        color = AatoColors.SubInk,
                        fontSize = 14.sp,
                        lineHeight = 21.sp,
                    )
                }
            }
        }

        // Bruv High-Trust ASK Approval Card with 3dp vertical Amber left guardrail bar
        StreamStore.Kind.ASK -> {
            val isTakeover = entry.meta.startsWith("TAKEOVER", ignoreCase = true)
            val badgeLabel = if (isTakeover) "YOUR TURN IN APP" else "APPROVAL REQUIRED"
            val borderColor = if (entry.resolved) AatoColors.SurfaceBorder else AatoColors.AmberStroke
            val guardrailColor = if (entry.resolved) AatoColors.Muted else AatoColors.Amber

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(IntrinsicSize.Min)
                    .boneSurface(
                        shape = RoundedCornerShape(22.dp),
                        background = AatoColors.Surface,
                        border = borderColor,
                    ),
            ) {
                // 3dp vertical Amber left guardrail bar
                Box(
                    modifier = Modifier
                        .width(3.dp)
                        .fillMaxHeight()
                        .background(guardrailColor),
                )
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .padding(horizontal = 16.dp, vertical = 15.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = if (entry.resolved) "RESOLVED" else badgeLabel,
                        style = AatoTypography.labelSmall,
                        color = if (entry.resolved) AatoColors.Muted else AatoColors.Amber,
                    )
                    Text(
                        text = entry.title.removePrefix("Needs you · ").trim(),
                        style = AatoTypography.titleMedium,
                        color = AatoColors.Ink,
                    )
                    if (entry.body.isNotBlank()) {
                        AatoMarkdown(
                            text = entry.body,
                            color = AatoColors.SubInk,
                            fontSize = 14.sp,
                            lineHeight = 21.sp,
                        )
                    }

                    AnimatedVisibility(
                        visible = !entry.resolved && entry.choices.isNotEmpty(),
                        enter = expandVertically() + fadeIn(),
                        exit = shrinkVertically() + fadeOut(),
                    ) {
                        Column {
                            Spacer(Modifier.height(6.dp))
                            val choices = entry.choices.take(4)
                            when (choices.size) {
                                1 -> {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(50.dp)
                                            .boneSurface(
                                                shape = RoundedCornerShape(14.dp),
                                                background = AatoColors.Primary,
                                                border = Color.Transparent,
                                            )
                                            .aatoPress(pressedScale = 0.95f) { onChoiceSelected(choices[0]) },
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(
                                            text = choices[0],
                                            style = AatoTypography.labelLarge,
                                            fontWeight = FontWeight.SemiBold,
                                            color = AatoColors.OnPrimary,
                                        )
                                    }
                                }

                                2 -> {
                                    // Put Cancel/negative left muted, Approve/Continue right primary
                                    val firstIsNegative = isNegativeChoice(choices[0]) && !isNegativeChoice(choices[1])
                                    val leftLabel = if (firstIsNegative) choices[0] else choices[1]
                                    val rightLabel = if (firstIsNegative) choices[1] else choices[0]
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .weight(1f)
                                                .height(50.dp)
                                                .boneSurface(
                                                    shape = RoundedCornerShape(14.dp),
                                                    background = AatoColors.SurfaceRaised,
                                                    border = AatoColors.SurfaceBorder,
                                                )
                                                .aatoPress(pressedScale = 0.95f) { onChoiceSelected(leftLabel) },
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Text(
                                                text = leftLabel,
                                                style = AatoTypography.labelLarge,
                                                color = AatoColors.Ink,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                        Box(
                                            modifier = Modifier
                                                .weight(1f)
                                                .height(50.dp)
                                                .boneSurface(
                                                    shape = RoundedCornerShape(14.dp),
                                                    background = AatoColors.Primary,
                                                    border = Color.Transparent,
                                                )
                                                .aatoPress(pressedScale = 0.95f) { onChoiceSelected(rightLabel) },
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Text(
                                                text = rightLabel,
                                                style = AatoTypography.labelLarge,
                                                fontWeight = FontWeight.SemiBold,
                                                color = AatoColors.OnPrimary,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                }

                                else -> {
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        choices.forEachIndexed { idx, choice ->
                                            val primary = idx == 0
                                            Box(
                                                modifier = Modifier
                                                    .height(44.dp)
                                                    .boneSurface(
                                                        shape = RoundedCornerShape(12.dp),
                                                        background = if (primary) AatoColors.Primary else AatoColors.SurfaceRaised,
                                                        border = if (primary) Color.Transparent else AatoColors.SurfaceBorder,
                                                    )
                                                    .aatoPress(pressedScale = 0.95f) { onChoiceSelected(choice) }
                                                    .padding(horizontal = 16.dp),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                Text(
                                                    text = choice,
                                                    style = AatoTypography.labelLarge,
                                                    fontWeight = if (primary) FontWeight.SemiBold else FontWeight.Medium,
                                                    color = if (primary) AatoColors.OnPrimary else AatoColors.Ink,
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
        }

        // Rich Interactive DONE Receipt (16sp / 25sp airy Markdown + Copy / Share / Regenerate + telemetry)
        StreamStore.Kind.DONE -> {
            var copied by remember(entry.id) { mutableStateOf(false) }
            LaunchedEffect(copied) {
                if (copied) {
                    delay(1700L)
                    copied = false
                }
            }
            val fullText = remember(entry.id, entry.title, entry.body) {
                if (entry.title.isNotBlank() && entry.title != "Done") {
                    "${entry.title}\n\n${entry.body}"
                } else {
                    entry.body
                }
            }
            val telemetry = remember(entry.meta) { formatDoneTelemetry(entry.meta) }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 2.dp, vertical = 2.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (entry.title.isNotBlank() && entry.title != "Done") {
                    Text(
                        text = entry.title,
                        style = AatoTypography.titleMedium,
                        color = AatoColors.Ink,
                    )
                }
                if (entry.body.isNotBlank()) {
                    SelectionContainer {
                        AatoMarkdown(
                            text = entry.body,
                            color = AatoColors.Ink,
                            fontSize = 16.sp,
                            lineHeight = 25.sp,
                        )
                    }
                }

                // Interactive Action Footer + Right-Aligned Tabular Telemetry
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        // Copy action with smooth AnimatedContent
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(99.dp))
                                .aatoPress(pressedScale = 0.93f) {
                                    AatoHaptics.confirm(view)
                                    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                    cm.setPrimaryClip(ClipData.newPlainText("aato", fullText))
                                    copied = true
                                }
                                .padding(horizontal = 8.dp, vertical = 5.dp),
                        ) {
                            AnimatedContent(
                                targetState = copied,
                                transitionSpec = {
                                    fadeIn(tween(130)) togetherWith fadeOut(tween(100))
                                },
                                label = "done_copy_anim",
                            ) { isCopied ->
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                                ) {
                                    if (isCopied) {
                                        CheckIcon(color = AatoColors.Emerald, size = 13.dp)
                                        Text(
                                            text = "Copied",
                                            color = AatoColors.Emerald,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Medium,
                                        )
                                    } else {
                                        CopyIcon(color = AatoColors.Muted, size = 13.dp)
                                        Text(
                                            text = "Copy",
                                            color = AatoColors.Muted,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Medium,
                                        )
                                    }
                                }
                            }
                        }

                        // Share action
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(99.dp))
                                .aatoPress(pressedScale = 0.93f, haptic = true) {
                                    val sendIntent = Intent(Intent.ACTION_SEND).apply {
                                        type = "text/plain"
                                        putExtra(Intent.EXTRA_TEXT, fullText)
                                    }
                                    ctx.startActivity(Intent.createChooser(sendIntent, "Share response"))
                                }
                                .padding(horizontal = 8.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            ShareIcon(color = AatoColors.Muted, size = 13.dp)
                            Text(
                                text = "Share",
                                color = AatoColors.Muted,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                            )
                        }

                        // Regenerate action on latest DONE when idle
                        if (onRegenerate != null) {
                            Row(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(99.dp))
                                    .aatoPress(pressedScale = 0.93f, onClick = onRegenerate)
                                    .padding(horizontal = 8.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                RetryIcon(color = AatoColors.Muted, size = 13.dp)
                                Text(
                                    text = "Retry",
                                    color = AatoColors.Muted,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                )
                            }
                        }
                    }

                    if (telemetry.isNotEmpty()) {
                        Text(
                            text = telemetry,
                            style = TextStyle(
                                color = AatoColors.Muted,
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                fontFeatureSettings = TABULAR_NUMS,
                            ),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(start = 8.dp),
                        )
                    }
                }
            }
        }

        StreamStore.Kind.ERROR -> {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .boneSurface(
                        shape = RoundedCornerShape(20.dp),
                        background = AatoColors.DangerTint,
                        border = AatoColors.DangerStroke,
                    )
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = entry.title,
                    style = AatoTypography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = AatoColors.Danger,
                )
                Text(
                    text = entry.body,
                    style = AatoTypography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    color = AatoColors.Ink,
                )
                if (onRetry != null) {
                    Row(
                        modifier = Modifier
                            .boneSurface(
                                shape = RoundedCornerShape(99.dp),
                                background = AatoColors.SurfaceRaised,
                                border = AatoColors.SurfaceBorder,
                            )
                            .aatoPress(pressedScale = 0.94f, onClick = onRetry)
                            .padding(horizontal = 14.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        RetryIcon(color = AatoColors.Ink, size = 13.dp)
                        Text(
                            text = "Retry",
                            style = AatoTypography.labelMedium,
                            color = AatoColors.Ink,
                        )
                    }
                }
            }
        }
    }
}

private fun isNegativeChoice(choice: String): Boolean {
    val c = choice.trim().lowercase(Locale.ROOT)
    return c == "cancel" || c == "no" || c == "deny" || c == "reject" || c == "stop" || c.startsWith("cancel")
}

/**
 * Parses `AatoAgentService` DONE meta (`"$steps|$durationMs|$tokens|$cost|$model"`) into crisp
 * tabular telemetry (`"4 steps · 3.2s · 2.1k tok"`).
 */
private fun formatDoneTelemetry(meta: String): String {
    if (meta.isBlank()) return ""
    val parts = meta.split('|')
    if (parts.size < 3) return ""
    val steps = parts[0].toIntOrNull() ?: 0
    val durationMs = parts[1].toLongOrNull() ?: 0L
    val tokens = parts[2].toIntOrNull() ?: 0

    val out = mutableListOf<String>()
    if (steps > 0) {
        out += "$steps ${if (steps == 1) "step" else "steps"}"
    }
    if (durationMs > 0L) {
        out += if (durationMs >= 1000L) {
            String.format(Locale.ROOT, "%.1fs", durationMs / 1000.0)
        } else {
            "${durationMs}ms"
        }
    }
    if (tokens > 0) {
        out += if (tokens >= 1000) {
            String.format(Locale.ROOT, "%.1fk tok", tokens / 1000.0)
        } else {
            "$tokens tok"
        }
    }
    return out.joinToString(" · ")
}

private data class PickedImage(val base64: String, val preview: ImageBitmap)

private fun encodePickedImage(ctx: Context, uri: Uri): PickedImage? = runCatching {
    val maxW = 768
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
    var sample = 1
    if (bounds.outWidth > maxW) {
        while ((bounds.outWidth / (sample * 2)) >= maxW) sample *= 2
    }
    val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
    val raw = ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, decodeOpts) } ?: return null
    val scaled = if (raw.width > maxW) {
        val nh = Math.round(raw.height * (maxW.toFloat() / raw.width.toFloat())).coerceAtLeast(1)
        Bitmap.createScaledBitmap(raw, maxW, nh, true).also { raw.recycle() }
    } else {
        raw
    }
    val baos = ByteArrayOutputStream()
    scaled.compress(Bitmap.CompressFormat.JPEG, 80, baos)
    val thumbSize = 96
    val thumb = Bitmap.createScaledBitmap(scaled, thumbSize, thumbSize, true)
    scaled.recycle()
    PickedImage(
        base64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP),
        preview = thumb.asImageBitmap(),
    )
}.getOrNull()
