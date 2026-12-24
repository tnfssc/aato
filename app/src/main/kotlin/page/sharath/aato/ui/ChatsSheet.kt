package page.sharath.aato.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import page.sharath.aato.AatoApp
import page.sharath.aato.data.ChatStore
import page.sharath.aato.service.AatoAgentService
import page.sharath.aato.ui.theme.AatoColors
import page.sharath.aato.ui.theme.AatoShapes
import page.sharath.aato.ui.theme.AatoTypography
import page.sharath.aato.ui.theme.TABULAR_NUMS

private val NEGATIVE_CHOICE_WORDS = setOf(
    "cancel",
    "deny",
    "decline",
    "no",
    "stop",
    "skip",
    "reject",
    "dismiss",
)

/**
 * Bruv triage-first activity hub inside the continuous Bone sheet.
 * Surfaces pending approvals with inline quick-actions, live running sessions, workspace shortcuts,
 * instant search, and smooth 2-tap thread deletion.
 */
@Composable
fun ChatsSheet(
    onDismiss: () -> Unit,
    onOpenMemory: () -> Unit = {},
    onOpenSettings: () -> Unit = {},
    onAskChoice: (chatId: String, choice: String, approve: Boolean) -> Unit = { _, _, _ -> },
) {
    val ctx = LocalContext.current
    val view = LocalView.current
    val app = AatoApp.instance
    val chats by app.chats.chats.collectAsState()
    val activeId by app.chats.activeChatId.collectAsState()
    val live by app.liveState.collectAsState()

    var query by remember { mutableStateOf("") }
    var armedDeleteId by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(armedDeleteId) {
        if (armedDeleteId != null) {
            delay(3000L)
            armedDeleteId = null
        }
    }

    val needsYouTotal = remember(chats) { chats.count { it.pendingAsk } }
    val workingTotal = remember(chats, live.running, live.runningChatId) {
        if (!live.running || live.runningChatId == null) 0
        else chats.count { it.id == live.runningChatId }
    }

    val filtered = remember(chats, query) {
        val q = query.trim()
        if (q.isEmpty()) {
            chats
        } else {
            chats.filter {
                it.title.contains(q, ignoreCase = true) ||
                    it.preview.contains(q, ignoreCase = true) ||
                    it.pendingAskTitle.contains(q, ignoreCase = true) ||
                    it.pendingAskBody.contains(q, ignoreCase = true)
            }
        }
    }

    val needsYouList = remember(filtered) { filtered.filter { it.pendingAsk } }
    val workingList = remember(filtered, live.running, live.runningChatId) {
        filtered.filter { !it.pendingAsk && live.running && live.runningChatId == it.id }
    }
    val recentList = remember(filtered, live.running, live.runningChatId) {
        filtered.filter { !it.pendingAsk && !(live.running && live.runningChatId == it.id) }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 10.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        // Bone Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Chats",
                    style = AatoTypography.titleLarge,
                    color = AatoColors.Ink,
                )
                Text(
                    text = "${chats.size} ${if (chats.size == 1) "thread" else "threads"}",
                    style = AatoTypography.bodySmall.copy(fontFeatureSettings = TABULAR_NUMS),
                    color = AatoColors.SubInk,
                )
            }
            AatoCircleIconButton(
                onClick = {
                    app.chats.createChat(select = true)
                    onDismiss()
                },
                background = AatoColors.Primary,
                border = Color.Transparent,
                contentDescription = "New chat",
                modifier = Modifier.testTag("aato_chats_new"),
            ) {
                PlusIcon(color = AatoColors.OnPrimary, size = 16.dp)
            }
        }

        // Workspace Quick Row (2 sleek 44dp Bone pills)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            WorkspacePill(
                label = "Brain & Routines",
                onClick = onOpenMemory,
                modifier = Modifier
                    .weight(1f)
                    .testTag("aato_chats_brain"),
                icon = { BrainIcon(color = AatoColors.Ink, size = 16.dp) },
            )
            WorkspacePill(
                label = "Settings",
                onClick = onOpenSettings,
                modifier = Modifier
                    .weight(1f)
                    .testTag("aato_chats_settings"),
                icon = { SlidersIcon(color = AatoColors.Ink, size = 16.dp) },
            )
        }

        // 3-Column Triage Summary Strip (borderless tonal G2 squircle)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(IntrinsicSize.Min)
                .boneSurface(
                    shape = AatoShapes.Medium,
                    background = AatoColors.Surface,
                )
                .padding(vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TriageMetric(
                count = needsYouTotal,
                label = "Needs you",
                countColor = if (needsYouTotal > 0) AatoColors.Amber else AatoColors.SubInk,
                modifier = Modifier.weight(1f),
            )
            Box(
                modifier = Modifier
                    .width(0.75.dp)
                    .fillMaxHeight()
                    .padding(vertical = 4.dp)
                    .background(AatoColors.Hairline),
            )
            TriageMetric(
                count = workingTotal,
                label = "Working",
                countColor = if (workingTotal > 0) AatoColors.Emerald else AatoColors.SubInk,
                modifier = Modifier.weight(1f),
            )
            Box(
                modifier = Modifier
                    .width(0.75.dp)
                    .fillMaxHeight()
                    .padding(vertical = 4.dp)
                    .background(AatoColors.Hairline),
            )
            TriageMetric(
                count = chats.size,
                label = "Total",
                countColor = AatoColors.Ink,
                modifier = Modifier.weight(1f),
            )
        }

        // Instant Search Bar (animated visibility when >= 4 chats)
        AnimatedVisibility(
            visible = chats.size >= 4,
            enter = fadeIn(tween(AatoMotion.FAST_MS, easing = AatoMotion.BoneEase)) +
                expandVertically(tween(AatoMotion.PAGE_PUSH_MS, easing = AatoMotion.BoneEase)),
            exit = fadeOut(tween(AatoMotion.FAST_MS)) +
                shrinkVertically(tween(AatoMotion.PAGE_POP_MS, easing = AatoMotion.BoneEase)),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .boneSurface(
                        shape = RoundedCornerShape(13.dp),
                        background = AatoColors.Canvas,
                        border = AatoColors.SurfaceBorder,
                    )
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SearchIcon(color = AatoColors.Muted, size = 15.dp)
                Spacer(Modifier.width(8.dp))
                Box(modifier = Modifier.weight(1f)) {
                    if (query.isEmpty()) {
                        Text(
                            text = "Search chats…",
                            style = AatoTypography.bodySmall,
                            color = AatoColors.Muted,
                        )
                    }
                    BasicTextField(
                        value = query,
                        onValueChange = { query = it },
                        singleLine = true,
                        textStyle = AatoTypography.bodySmall.copy(color = AatoColors.Ink),
                        cursorBrush = SolidColor(AatoColors.Primary),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("aato_chats_search"),
                    )
                }
                AnimatedVisibility(
                    visible = query.isNotEmpty(),
                    enter = fadeIn(tween(AatoMotion.FAST_MS)) + scaleIn(tween(AatoMotion.FAST_MS), initialScale = 0.8f),
                    exit = fadeOut(tween(AatoMotion.FAST_MS)) + scaleOut(tween(AatoMotion.FAST_MS), targetScale = 0.8f),
                ) {
                    Box(
                        modifier = Modifier
                            .size(22.dp)
                            .boneSurface(
                                shape = CircleShape,
                                background = AatoColors.SurfaceRaised,
                                border = AatoColors.SurfaceBorder,
                            )
                            .aatoPress(pressedScale = 0.90f) { query = "" },
                        contentAlignment = Alignment.Center,
                    ) {
                        CloseIcon(color = AatoColors.SubInk, size = 10.dp)
                    }
                }
            }
        }

        // Grouped Triage List
        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentPadding = PaddingValues(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (filtered.isEmpty()) {
                item(key = "empty_search") {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .boneSurface(
                                shape = RoundedCornerShape(16.dp),
                                background = AatoColors.Surface,
                                border = AatoColors.SurfaceBorder,
                            )
                            .padding(horizontal = 16.dp, vertical = 22.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "No matching chats",
                            style = AatoTypography.bodySmall,
                            color = AatoColors.Muted,
                        )
                    }
                }
            }

            // Group 1: NEEDS YOU
            if (needsYouList.isNotEmpty()) {
                item(key = "header_needs_you") {
                    TriageGroupHeader(
                        label = "NEEDS YOU",
                        count = needsYouList.size,
                        accentColor = AatoColors.Amber,
                        pulsing = true,
                    )
                }
                items(needsYouList, key = { it.id }) { chat ->
                    val selected = chat.id == activeId
                    NeedsYouChatCard(
                        chat = chat,
                        selected = selected,
                        onOpen = {
                            AatoHaptics.tick(view)
                            app.chats.selectChat(chat.id)
                            AatoAgentService.cancelChatNotification(ctx, chat.id)
                            onDismiss()
                        },
                        onAskChoice = { choice, approve ->
                            if (approve) AatoHaptics.confirm(view) else AatoHaptics.reject(view)
                            onAskChoice(chat.id, choice, approve)
                        },
                        modifier = Modifier.animateItem(),
                    )
                }
            }

            // Group 2: WORKING
            if (workingList.isNotEmpty()) {
                item(key = "header_working") {
                    TriageGroupHeader(
                        label = "WORKING",
                        count = workingList.size,
                        accentColor = AatoColors.Emerald,
                        pulsing = true,
                        modifier = Modifier.padding(top = if (needsYouList.isNotEmpty()) 4.dp else 0.dp),
                    )
                }
                items(workingList, key = { it.id }) { chat ->
                    val selected = chat.id == activeId
                    WorkingChatCard(
                        chat = chat,
                        selected = selected,
                        statusText = live.status.ifBlank { "Working…" },
                        onOpen = {
                            AatoHaptics.tick(view)
                            app.chats.selectChat(chat.id)
                            AatoAgentService.cancelChatNotification(ctx, chat.id)
                            onDismiss()
                        },
                        modifier = Modifier.animateItem(),
                    )
                }
            }

            // Group 3: RECENT
            if (recentList.isNotEmpty()) {
                item(key = "header_recent") {
                    TriageGroupHeader(
                        label = "RECENT",
                        count = recentList.size,
                        accentColor = AatoColors.Muted,
                        pulsing = false,
                        modifier = Modifier.padding(
                            top = if (needsYouList.isNotEmpty() || workingList.isNotEmpty()) 4.dp else 0.dp,
                        ),
                    )
                }
                items(recentList, key = { it.id }) { chat ->
                    val selected = chat.id == activeId
                    val armed = armedDeleteId == chat.id
                    RecentChatRow(
                        chat = chat,
                        selected = selected,
                        canDelete = chats.size > 1,
                        deleteArmed = armed,
                        onOpen = {
                            AatoHaptics.tick(view)
                            app.chats.selectChat(chat.id)
                            AatoAgentService.cancelChatNotification(ctx, chat.id)
                            onDismiss()
                        },
                        onArmDelete = {
                            AatoHaptics.tick(view)
                            armedDeleteId = chat.id
                        },
                        onConfirmDelete = {
                            AatoHaptics.reject(view)
                            armedDeleteId = null
                            AatoAgentService.cancelChatNotification(ctx, chat.id)
                            AatoAgentService.evictChatSession(chat.id)
                            app.chats.deleteChat(chat.id)
                        },
                        modifier = Modifier.animateItem(),
                    )
                }
            }
        }
    }
}

@Composable
private fun WorkspacePill(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: @Composable () -> Unit,
) {
    Row(
        modifier = modifier
            .height(44.dp)
            .boneSurface(
                shape = RoundedCornerShape(14.dp),
                background = AatoColors.Surface,
                border = AatoColors.SurfaceBorder,
            )
            .aatoPress(pressedScale = 0.96f, haptic = true, onClick = onClick)
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        icon()
        Spacer(Modifier.width(8.dp))
        Text(
            text = label,
            style = AatoTypography.labelLarge.copy(fontSize = 13.5.sp),
            color = AatoColors.Ink,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun TriageMetric(
    count: Int,
    label: String,
    countColor: Color,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.padding(horizontal = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            text = count.toString(),
            style = AatoTypography.titleMedium.copy(fontFeatureSettings = TABULAR_NUMS),
            color = countColor,
            maxLines = 1,
        )
        Text(
            text = label,
            style = AatoTypography.labelMedium.copy(fontSize = 11.5.sp),
            color = AatoColors.Muted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun TriageGroupHeader(
    label: String,
    count: Int,
    accentColor: Color,
    pulsing: Boolean,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (pulsing) {
            AatoPulsingDot(color = accentColor, pulsing = true, size = 6.dp)
        }
        Text(
            text = label,
            style = AatoTypography.labelSmall,
            color = accentColor,
        )
        Text(
            text = count.toString(),
            style = AatoTypography.labelSmall.copy(fontFeatureSettings = TABULAR_NUMS),
            color = AatoColors.Muted,
        )
    }
}

@Composable
private fun NeedsYouChatCard(
    chat: ChatStore.ChatMeta,
    selected: Boolean,
    onOpen: () -> Unit,
    onAskChoice: (choice: String, approve: Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val (secondaryChoice, primaryChoice) = remember(chat.pendingAskChoices, chat.pendingAskMode) {
        resolveInlineAskChoices(chat)
    }
    val askHeadline = chat.pendingAskTitle.ifBlank {
        chat.pendingAskBody.ifBlank { "Waiting for your reply" }
    }
    val askSub = if (chat.pendingAskTitle.isNotBlank() && chat.pendingAskBody.isNotBlank()) {
        chat.pendingAskBody
    } else {
        ""
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .boneSurface(
                shape = RoundedCornerShape(18.dp),
                background = if (selected) AatoColors.SurfaceRaised else AatoColors.Surface,
                border = AatoColors.AmberStroke,
            )
            .aatoPress(pressedScale = 0.98f, onClick = onOpen)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            AatoPulsingDot(color = AatoColors.Amber, pulsing = true, size = 7.dp)
            Text(
                text = chat.title.ifBlank { "New chat" },
                style = AatoTypography.titleMedium.copy(fontSize = 14.5.sp),
                color = AatoColors.Ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = formatShortAge(chat.updatedAtMs),
                style = AatoTypography.bodySmall.copy(
                    fontSize = 11.5.sp,
                    fontFeatureSettings = TABULAR_NUMS,
                ),
                color = AatoColors.Muted,
            )
        }

        Column(
            modifier = Modifier.padding(start = 24.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = askHeadline,
                style = AatoTypography.labelMedium,
                color = AatoColors.Amber,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (askSub.isNotBlank()) {
                Text(
                    text = askSub,
                    style = AatoTypography.bodySmall.copy(fontSize = 12.sp),
                    color = AatoColors.SubInk,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 24.dp, top = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .boneSurface(
                        shape = CircleShape,
                        background = AatoColors.SurfaceRaised,
                        border = AatoColors.SurfaceBorder,
                    )
                    .aatoPress(pressedScale = 0.94f, haptic = true) {
                        onAskChoice(secondaryChoice, false)
                    }
                    .padding(horizontal = 13.dp, vertical = 7.dp)
                    .testTag("aato_chats_ask_cancel_${chat.id}"),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = secondaryChoice,
                    style = AatoTypography.labelMedium,
                    color = AatoColors.SubInk,
                    maxLines = 1,
                )
            }
            Box(
                modifier = Modifier
                    .boneSurface(
                        shape = CircleShape,
                        background = AatoColors.Primary,
                        border = Color.Transparent,
                    )
                    .aatoPress(pressedScale = 0.94f, haptic = true) {
                        onAskChoice(primaryChoice, true)
                    }
                    .padding(horizontal = 14.dp, vertical = 7.dp)
                    .testTag("aato_chats_ask_approve_${chat.id}"),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = primaryChoice,
                    style = AatoTypography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = AatoColors.OnPrimary,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun WorkingChatCard(
    chat: ChatStore.ChatMeta,
    selected: Boolean,
    statusText: String,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .boneSurface(
                shape = RoundedCornerShape(18.dp),
                background = if (selected) AatoColors.SurfaceRaised else AatoColors.Surface,
                border = AatoColors.EmeraldStroke,
            )
            .aatoPress(pressedScale = 0.98f, onClick = onOpen)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        AatoPulsingDot(color = AatoColors.Emerald, pulsing = true, size = 7.dp)
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = chat.title.ifBlank { "New chat" },
                    style = AatoTypography.titleMedium.copy(fontSize = 14.5.sp),
                    color = AatoColors.Ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = formatShortAge(chat.updatedAtMs),
                    style = AatoTypography.bodySmall.copy(
                        fontSize = 11.5.sp,
                        fontFeatureSettings = TABULAR_NUMS,
                    ),
                    color = AatoColors.Muted,
                )
            }
            AatoShimmerText(
                text = statusText,
                baseColor = AatoColors.Emerald.copy(alpha = 0.78f),
                highlightColor = AatoColors.Emerald,
                fontSize = 12.5.sp,
            )
        }
    }
}

@Composable
private fun RecentChatRow(
    chat: ChatStore.ChatMeta,
    selected: Boolean,
    canDelete: Boolean,
    deleteArmed: Boolean,
    onOpen: () -> Unit,
    onArmDelete: () -> Unit,
    onConfirmDelete: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .boneSurface(
                shape = RoundedCornerShape(18.dp),
                background = if (selected) AatoColors.SurfaceRaised else AatoColors.Surface,
                border = if (selected) AatoColors.Primary.copy(alpha = 0.24f) else AatoColors.SurfaceBorder,
            )
            .aatoPress(pressedScale = 0.98f, onClick = onOpen)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        AatoPulsingDot(
            color = if (selected) AatoColors.Primary else AatoColors.Muted,
            pulsing = false,
            size = 6.dp,
        )
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = chat.title.ifBlank { "New chat" },
                    style = AatoTypography.bodyMedium.copy(
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                    ),
                    color = AatoColors.Ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = formatShortAge(chat.updatedAtMs),
                    style = AatoTypography.bodySmall.copy(
                        fontSize = 11.5.sp,
                        fontFeatureSettings = TABULAR_NUMS,
                    ),
                    color = AatoColors.Muted,
                )
            }
            Text(
                text = chat.preview.ifBlank { "Empty chat" },
                style = AatoTypography.bodySmall.copy(fontSize = 12.5.sp),
                color = AatoColors.SubInk,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        if (canDelete) {
            AnimatedContent(
                targetState = deleteArmed,
                transitionSpec = {
                    (fadeIn(tween(AatoMotion.FAST_MS, easing = AatoMotion.BoneEase)) +
                        scaleIn(tween(AatoMotion.FAST_MS, easing = AatoMotion.BoneEase), initialScale = 0.88f))
                        .togetherWith(
                            fadeOut(tween(AatoMotion.MENU_OUT_MS)) +
                                scaleOut(tween(AatoMotion.MENU_OUT_MS), targetScale = 0.88f),
                        )
                },
                label = "chat_delete_morph",
            ) { armed ->
                if (armed) {
                    Box(
                        modifier = Modifier
                            .boneSurface(
                                shape = CircleShape,
                                background = AatoColors.DangerTint,
                                border = AatoColors.DangerStroke,
                            )
                            .aatoPress(pressedScale = 0.92f, onClick = onConfirmDelete)
                            .padding(horizontal = 10.dp, vertical = 5.dp)
                            .testTag("aato_chats_delete_confirm_${chat.id}"),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "Delete",
                            style = AatoTypography.labelMedium.copy(
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.SemiBold,
                            ),
                            color = AatoColors.Danger,
                        )
                    }
                } else {
                    Box(
                        modifier = Modifier
                            .size(30.dp)
                            .boneSurface(
                                shape = CircleShape,
                                background = Color.Transparent,
                                border = Color.Transparent,
                            )
                            .aatoPress(pressedScale = 0.90f, onClick = onArmDelete)
                            .testTag("aato_chats_delete_${chat.id}"),
                        contentAlignment = Alignment.Center,
                    ) {
                        CloseIcon(color = AatoColors.Muted, size = 12.dp)
                    }
                }
            }
        }
    }
}

private fun resolveInlineAskChoices(chat: ChatStore.ChatMeta): Pair<String, String> {
    val clean = chat.pendingAskChoices.map { it.trim() }.filter { it.isNotEmpty() }
    val defaultPrimary = if (chat.pendingAskMode.equals("TAKEOVER", ignoreCase = true)) {
        "Continue"
    } else {
        "Approve"
    }
    return when {
        clean.size >= 2 -> {
            val firstNeg = clean[0].lowercase() in NEGATIVE_CHOICE_WORDS
            val secondNeg = clean[1].lowercase() in NEGATIVE_CHOICE_WORDS
            when {
                firstNeg && !secondNeg -> clean[0] to clean[1]
                secondNeg && !firstNeg -> clean[1] to clean[0]
                else -> clean[1] to clean[0]
            }
        }
        clean.size == 1 -> "Cancel" to clean[0]
        else -> "Cancel" to defaultPrimary
    }
}

private fun formatShortAge(tsMs: Long): String {
    val diffSec = ((System.currentTimeMillis() - tsMs) / 1000L).coerceAtLeast(0L)
    return when {
        diffSec < 60 -> "now"
        diffSec < 3600 -> "${diffSec / 60}m"
        diffSec < 86_400 -> "${diffSec / 3600}h"
        else -> "${diffSec / 86_400}d"
    }
}
