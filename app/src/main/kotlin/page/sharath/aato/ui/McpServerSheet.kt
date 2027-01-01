package page.sharath.aato.ui

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import page.sharath.aato.AatoApp
import page.sharath.aato.core.McpCallEvent
import page.sharath.aato.core.McpServer
import page.sharath.aato.core.McpTunnelClient
import page.sharath.aato.service.AatoMcpService
import page.sharath.aato.service.ShizukuControlClient
import page.sharath.aato.ui.theme.AatoColors
import page.sharath.aato.ui.theme.AatoTypography
import page.sharath.aato.ui.theme.TABULAR_NUMS
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Bone-crafted Remote Control (MCP) sheet for exposing aato's on-device tools to external agents
 * (Claude Code, Codex, Cursor, OpenCode, T3 Code) over Public HTTPS Tunnel, Tailscale, Wi-Fi LAN, or ADB.
 */
@Composable
fun McpServerSheet(
    canGoBack: Boolean = true,
    onBack: () -> Unit = {},
    @Suppress("UNUSED_PARAMETER") onDismiss: () -> Unit = {},
) {
    val ctx = LocalContext.current
    val view = LocalView.current
    val focusManager = LocalFocusManager.current
    val app = AatoApp.instance
    val scrollState = rememberScrollState()

    val prefsVersion by app.prefs.version.collectAsState()
    val mcpState by AatoMcpService.state.collectAsState()
    val shizukuReady = remember(prefsVersion, mcpState.running) { ShizukuControlClient.isReady() }

    val storedPort = remember(prefsVersion) { app.prefs.mcpPort }
    val token = remember(prefsVersion) { app.prefs.mcpToken }
    val maskedToken = remember(prefsVersion) { app.prefs.maskedMcpToken() }
    val tunnelEnabled = remember(prefsVersion) { app.prefs.mcpTunnelEnabled }
    val storedTunnelHost = remember(prefsVersion) { app.prefs.mcpTunnelHost }
    val allowScreen = remember(prefsVersion) { app.prefs.mcpAllowScreen }
    val allowData = remember(prefsVersion) { app.prefs.mcpAllowData }
    val allowShell = remember(prefsVersion) { app.prefs.mcpAllowShell }

    var portText by remember(storedPort) { mutableStateOf(storedPort.toString()) }
    var tunnelHostText by remember(storedTunnelHost) { mutableStateOf(storedTunnelHost) }
    var showCustomTunnelHost by remember { mutableStateOf(false) }
    var revealToken by remember { mutableStateOf(false) }
    var copiedFeedbackKey by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        AatoMcpService.refreshEndpoints(ctx)
    }

    LaunchedEffect(copiedFeedbackKey) {
        if (copiedFeedbackKey != null) {
            delay(1800L)
            copiedFeedbackKey = null
        }
    }

    fun commitPort() {
        val parsed = portText.trim().toIntOrNull()
        val clamped = (parsed ?: storedPort).coerceIn(1024, 65535)
        portText = clamped.toString()
        if (clamped != app.prefs.mcpPort) {
            app.prefs.mcpPort = clamped
            AatoMcpService.refreshConfig(ctx)
        }
    }

    fun commitTunnelHost() {
        val clean = tunnelHostText.trim().ifBlank { McpTunnelClient.DEFAULT_HOST }
        tunnelHostText = clean
        if (clean != app.prefs.mcpTunnelHost) {
            app.prefs.mcpTunnelHost = clean
            if (mcpState.running && app.prefs.mcpTunnelEnabled) {
                AatoMcpService.refreshConfig(ctx)
            }
        }
    }

    val endpoints = remember(mcpState.endpoints, storedPort, mcpState.tunnelState) {
        mcpState.endpoints.ifEmpty {
            AatoMcpService.NetworkAddressResolver.resolve(storedPort, mcpState.tunnelState)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(scrollState)
            .padding(horizontal = 20.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        // Header Row (Back chevron + Title/Live status + Refresh endpoints; no redundant close X)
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
                    text = "Remote Control",
                    style = AatoTypography.titleLarge,
                    color = AatoColors.Ink,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    AatoPulsingDot(
                        color = if (mcpState.running) AatoColors.Emerald else AatoColors.Muted,
                        pulsing = mcpState.running && mcpState.activeTool != null,
                        size = 6.dp,
                    )
                    Text(
                        text = if (mcpState.running) {
                            "Listening · :${mcpState.port}"
                        } else {
                            "Off"
                        },
                        style = AatoTypography.bodySmall.copy(fontFeatureSettings = TABULAR_NUMS),
                        color = if (mcpState.running) AatoColors.Emerald else AatoColors.SubInk,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            AatoCircleIconButton(
                onClick = {
                    AatoMcpService.refreshEndpoints(ctx)
                },
                size = 34.dp,
                contentDescription = "Refresh endpoints",
            ) {
                RefreshIcon(color = AatoColors.Ink, size = 15.dp)
            }
        }

        // Section 1 — Master Server Card
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .boneSurface(
                    shape = RoundedCornerShape(20.dp),
                    background = AatoColors.Surface,
                    border = if (mcpState.running) AatoColors.EmeraldStroke else AatoColors.SurfaceBorder,
                ),
        ) {
            // MCP Server master toggle
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .aatoPress(pressedScale = 0.99f) {
                        focusManager.clearFocus()
                        commitPort()
                        if (mcpState.running) {
                            AatoMcpService.stopServer(ctx)
                        } else {
                            AatoMcpService.startServer(ctx)
                        }
                    }
                    .padding(horizontal = 15.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = "MCP Server",
                        style = AatoTypography.titleMedium.copy(fontSize = 15.sp),
                        color = AatoColors.Ink,
                    )
                    Text(
                        text = if (mcpState.running) {
                            "Single `cli` tool · Streamable HTTP · Volume Down kills"
                        } else {
                            "Expose aato CLI as one MCP tool to Claude Code, Codex & Cursor"
                        },
                        style = AatoTypography.bodySmall.copy(fontSize = 12.sp),
                        color = AatoColors.SubInk,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.width(12.dp))
                AatoToggle(
                    checked = mcpState.running,
                    onToggle = {
                        focusManager.clearFocus()
                        commitPort()
                        if (mcpState.running) {
                            AatoMcpService.stopServer(ctx)
                        } else {
                            AatoMcpService.startServer(ctx)
                        }
                    },
                    modifier = Modifier.testTag("aato_mcp_toggle"),
                )
            }

            AnimatedVisibility(
                visible = !mcpState.error.isNullOrBlank(),
                enter = fadeIn(tween(AatoMotion.FAST_MS)) + expandVertically(tween(AatoMotion.FAST_MS)),
                exit = fadeOut(tween(AatoMotion.FAST_MS)) + shrinkVertically(tween(AatoMotion.FAST_MS)),
            ) {
                mcpState.error?.let { err ->
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 14.dp, end = 14.dp, bottom = 12.dp)
                            .boneSurface(
                                shape = RoundedCornerShape(12.dp),
                                background = AatoColors.DangerTint,
                                border = AatoColors.DangerStroke,
                            )
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                    ) {
                        Text(
                            text = err,
                            style = AatoTypography.bodySmall.copy(fontSize = 12.sp),
                            color = AatoColors.Danger,
                        )
                    }
                }
            }

            AatoHairlineDivider(startInset = 14.dp, endInset = 14.dp)

            // Port configuration row
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 15.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(1.dp),
                ) {
                    Text(
                        text = "Port",
                        style = AatoTypography.labelLarge,
                        color = AatoColors.Ink,
                    )
                    Text(
                        text = "TCP port (1024–65535)",
                        style = AatoTypography.bodySmall.copy(fontSize = 12.sp),
                        color = AatoColors.SubInk,
                    )
                }
                Spacer(Modifier.width(12.dp))
                Box(
                    modifier = Modifier
                        .width(84.dp)
                        .boneSurface(
                            shape = RoundedCornerShape(11.dp),
                            background = AatoColors.Canvas,
                            border = AatoColors.SurfaceBorder,
                        )
                        .padding(horizontal = 11.dp, vertical = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    BasicTextField(
                        value = portText,
                        onValueChange = { raw ->
                            val digits = raw.filter { it.isDigit() }.take(5)
                            portText = digits
                            val parsed = digits.toIntOrNull()
                            if (parsed != null && parsed in 1024..65535 && parsed != app.prefs.mcpPort) {
                                app.prefs.mcpPort = parsed
                                AatoMcpService.refreshConfig(ctx)
                            }
                        },
                        singleLine = true,
                        textStyle = AatoTypography.labelLarge.copy(
                            color = AatoColors.Ink,
                            fontFamily = FontFamily.Monospace,
                            fontFeatureSettings = TABULAR_NUMS,
                        ),
                        cursorBrush = SolidColor(AatoColors.Primary),
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Number,
                            imeAction = ImeAction.Done,
                        ),
                        keyboardActions = KeyboardActions(
                            onDone = {
                                commitPort()
                                focusManager.clearFocus()
                            },
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            AatoHairlineDivider(startInset = 14.dp, endInset = 14.dp)

            // Public HTTPS Tunnel toggle + live status
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .aatoPress(pressedScale = 0.99f) {
                        AatoMcpService.toggleTunnel(ctx, !tunnelEnabled)
                    }
                    .padding(horizontal = 15.dp, vertical = 13.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = "Public HTTPS Tunnel",
                        style = AatoTypography.labelLarge,
                        color = AatoColors.Ink,
                    )
                    when (val ts = mcpState.tunnelState) {
                        is McpTunnelClient.TunnelState.Connecting -> {
                            AatoShimmerText(
                                text = "Connecting tunnel…",
                                baseColor = AatoColors.Amber,
                                highlightColor = AatoColors.Ink,
                                fontSize = 12.sp,
                            )
                        }
                        is McpTunnelClient.TunnelState.Connected -> {
                            Text(
                                text = ts.publicUrl,
                                style = AatoTypography.bodySmall.copy(
                                    fontSize = 11.5.sp,
                                    fontFamily = FontFamily.Monospace,
                                ),
                                color = AatoColors.Emerald,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        is McpTunnelClient.TunnelState.Error -> {
                            Text(
                                text = ts.message,
                                style = AatoTypography.bodySmall.copy(fontSize = 11.5.sp),
                                color = AatoColors.Danger,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        McpTunnelClient.TunnelState.Idle -> {
                            Text(
                                text = if (tunnelEnabled && !mcpState.running) {
                                    "Connects automatically when server starts"
                                } else {
                                    "Reachable anywhere via ${storedTunnelHost.removePrefix("https://").removePrefix("http://")}"
                                },
                                style = AatoTypography.bodySmall.copy(fontSize = 12.sp),
                                color = AatoColors.SubInk,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                Spacer(Modifier.width(12.dp))
                AatoToggle(
                    checked = tunnelEnabled,
                    onToggle = { AatoMcpService.toggleTunnel(ctx, !tunnelEnabled) },
                    modifier = Modifier.testTag("aato_mcp_tunnel_toggle"),
                )
            }

            // Optional expandable Custom Tunnel Host
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .aatoPress(pressedScale = 0.99f, haptic = true) {
                        showCustomTunnelHost = !showCustomTunnelHost
                    }
                    .padding(horizontal = 15.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "Custom tunnel host",
                    style = AatoTypography.bodySmall.copy(fontSize = 12.sp),
                    color = AatoColors.Muted,
                )
                ChevronIcon(
                    direction = if (showCustomTunnelHost) "up" else "down",
                    color = AatoColors.Muted,
                    size = 13.dp,
                )
            }

            AnimatedVisibility(
                visible = showCustomTunnelHost,
                enter = fadeIn(tween(AatoMotion.FAST_MS)) +
                    expandVertically(tween(AatoMotion.PAGE_PUSH_MS, easing = AatoMotion.BoneEase)),
                exit = fadeOut(tween(AatoMotion.FAST_MS)) +
                    shrinkVertically(tween(AatoMotion.PAGE_POP_MS, easing = AatoMotion.BoneEase)),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 14.dp, end = 14.dp, bottom = 14.dp)
                        .boneSurface(
                            shape = RoundedCornerShape(12.dp),
                            background = AatoColors.Canvas,
                            border = AatoColors.SurfaceBorder,
                        )
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                ) {
                    if (tunnelHostText.isEmpty()) {
                        Text(
                            text = McpTunnelClient.DEFAULT_HOST,
                            style = AatoTypography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            color = AatoColors.Muted,
                        )
                    }
                    BasicTextField(
                        value = tunnelHostText,
                        onValueChange = { tunnelHostText = it },
                        singleLine = true,
                        textStyle = AatoTypography.bodySmall.copy(
                            color = AatoColors.Ink,
                            fontFamily = FontFamily.Monospace,
                        ),
                        cursorBrush = SolidColor(AatoColors.Primary),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(
                            onDone = {
                                commitTunnelHost()
                                focusManager.clearFocus()
                            },
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }

        // Section 2 — ENDPOINTS & QUICK CONFIG
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            McpSectionLabel("ENDPOINTS & QUICK CONFIG")
            endpoints.forEachIndexed { idx, ep ->
                McpEndpointCard(
                    endpoint = ep,
                    serverRunning = mcpState.running,
                    copiedUrl = copiedFeedbackKey == "url_${ep.url}",
                    copiedJson = copiedFeedbackKey == "json_${ep.url}",
                    copyConfigTag = if (idx == 0) "aato_mcp_copy_config" else "aato_mcp_copy_config_${ep.kind}",
                    onCopyUrl = {
                        val urlWithToken = "${ep.url}?token=$token"
                        copySensitiveToClipboard(ctx, "aato MCP URL", urlWithToken)
                        AatoHaptics.confirm(view)
                        copiedFeedbackKey = "url_${ep.url}"
                    },
                    onCopyJson = {
                        val json = McpServer.buildClientConfigJson(
                            url = ep.url,
                            token = token,
                            includeBypassHeader = ep.isPublic,
                        )
                        copySensitiveToClipboard(ctx, "aato MCP Config", json)
                        AatoHaptics.confirm(view)
                        copiedFeedbackKey = "json_${ep.url}"
                    },
                )
            }
        }

        // Section 3 — AUTH TOKEN
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            McpSectionLabel("AUTH TOKEN")
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .boneSurface(
                        shape = RoundedCornerShape(18.dp),
                        background = AatoColors.Surface,
                        border = AatoColors.SurfaceBorder,
                    )
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier.size(26.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    KeyIcon(color = AatoColors.SubInk, size = 16.dp)
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = if (copiedFeedbackKey == "token_rotated") {
                            "Token rotated"
                        } else if (copiedFeedbackKey == "token_copied") {
                            "Token copied"
                        } else {
                            "Bearer token"
                        },
                        style = AatoTypography.bodySmall.copy(fontSize = 11.5.sp),
                        color = if (copiedFeedbackKey == "token_rotated" || copiedFeedbackKey == "token_copied") {
                            AatoColors.Emerald
                        } else {
                            AatoColors.SubInk
                        },
                    )
                    Text(
                        text = if (revealToken) token else maskedToken,
                        style = AatoTypography.labelLarge.copy(
                            fontSize = 13.sp,
                            fontFamily = FontFamily.Monospace,
                        ),
                        color = AatoColors.Ink,
                        maxLines = if (revealToken) 2 else 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                AatoCircleIconButton(
                    onClick = { revealToken = !revealToken },
                    size = 32.dp,
                    contentDescription = if (revealToken) "Hide token" else "Reveal token",
                    modifier = Modifier.testTag("aato_mcp_reveal_token"),
                ) {
                    AnimatedContent(
                        targetState = revealToken,
                        transitionSpec = {
                            fadeIn(tween(AatoMotion.FAST_MS))
                                .togetherWith(fadeOut(tween(AatoMotion.MENU_OUT_MS)))
                        },
                        label = "mcp_token_eye",
                    ) { visible ->
                        if (visible) {
                            EyeOffIcon(color = AatoColors.SubInk, size = 15.dp)
                        } else {
                            EyeIcon(color = AatoColors.SubInk, size = 15.dp)
                        }
                    }
                }
                AatoCircleIconButton(
                    onClick = {
                        copySensitiveToClipboard(ctx, "aato MCP Token", token)
                        AatoHaptics.confirm(view)
                        copiedFeedbackKey = "token_copied"
                    },
                    size = 32.dp,
                    contentDescription = "Copy token",
                ) {
                    if (copiedFeedbackKey == "token_copied") {
                        CheckIcon(color = AatoColors.Emerald, size = 14.dp)
                    } else {
                        CopyIcon(color = AatoColors.SubInk, size = 14.dp)
                    }
                }
                AatoCircleIconButton(
                    onClick = {
                        app.prefs.rotateMcpToken()
                        AatoMcpService.refreshConfig(ctx)
                        AatoHaptics.confirm(view)
                        copiedFeedbackKey = "token_rotated"
                    },
                    size = 32.dp,
                    contentDescription = "Rotate token",
                    modifier = Modifier.testTag("aato_mcp_rotate_token"),
                ) {
                    RefreshIcon(color = AatoColors.SubInk, size = 14.dp)
                }
            }
        }

        // Section 4 — CAPABILITIES
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            McpSectionLabel("CAPABILITIES")
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .boneSurface(
                        shape = RoundedCornerShape(20.dp),
                        background = AatoColors.Surface,
                        border = AatoColors.SurfaceBorder,
                    ),
            ) {
                McpCapabilityRow(
                    title = "Screen Control",
                    subtitle = if (shizukuReady) {
                        "Snapshots, screenshots, taps, typing & app launch via Shizuku"
                    } else {
                        "Start & connect Shizuku in Settings to allow gestures"
                    },
                    checked = allowScreen,
                    onToggle = {
                        app.prefs.mcpAllowScreen = !allowScreen
                        AatoMcpService.refreshConfig(ctx)
                    },
                    icon = { TouchControlIcon(color = AatoColors.SubInk, size = 17.dp) },
                )
                AatoHairlineDivider(startInset = 50.dp)
                McpCapabilityRow(
                    title = "Data Connectors",
                    subtitle = "Notifications, calendar, contacts, clipboard & device",
                    checked = allowData,
                    onToggle = {
                        app.prefs.mcpAllowData = !allowData
                        AatoMcpService.refreshConfig(ctx)
                    },
                    icon = { BellIcon(color = AatoColors.SubInk, size = 17.dp) },
                )
                AatoHairlineDivider(startInset = 50.dp)
                McpCapabilityRow(
                    title = "Shell & Memory",
                    subtitle = "Read/write /memory and run sandboxed shell pipelines",
                    checked = allowShell,
                    onToggle = {
                        app.prefs.mcpAllowShell = !allowShell
                        AatoMcpService.refreshConfig(ctx)
                    },
                    icon = { MemoryIcon(color = AatoColors.SubInk, size = 17.dp) },
                )
            }
        }

        // Section 5 — LIVE ACTIVITY
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                McpSectionLabel("LIVE ACTIVITY")
                if (mcpState.totalCalls > 0) {
                    Text(
                        text = "${mcpState.totalCalls} ${if (mcpState.totalCalls == 1) "call" else "calls"}",
                        style = AatoTypography.bodySmall.copy(
                            fontSize = 11.5.sp,
                            fontFeatureSettings = TABULAR_NUMS,
                        ),
                        color = AatoColors.Muted,
                        modifier = Modifier.padding(end = 4.dp),
                    )
                }
            }

            AnimatedVisibility(
                visible = mcpState.activeTool != null,
                enter = fadeIn(tween(AatoMotion.FAST_MS)) + expandVertically(tween(AatoMotion.FAST_MS)),
                exit = fadeOut(tween(AatoMotion.FAST_MS)) + shrinkVertically(tween(AatoMotion.FAST_MS)),
            ) {
                mcpState.activeTool?.let { activeTool ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .boneSurface(
                                shape = RoundedCornerShape(14.dp),
                                background = AatoColors.EmeraldTint,
                                border = AatoColors.EmeraldStroke,
                            )
                            .padding(horizontal = 13.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(9.dp),
                    ) {
                        AatoPulsingDot(color = AatoColors.Emerald, pulsing = true, size = 7.dp)
                        AatoShimmerText(
                            text = "Running $activeTool…",
                            baseColor = AatoColors.Emerald,
                            highlightColor = AatoColors.Ink,
                            fontSize = 13.sp,
                        )
                    }
                }
            }

            if (mcpState.recentCalls.isEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .boneSurface(
                            shape = RoundedCornerShape(18.dp),
                            background = AatoColors.Surface,
                            border = AatoColors.SurfaceBorder,
                        )
                        .padding(horizontal = 16.dp, vertical = 18.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = "No remote calls yet",
                        style = AatoTypography.labelLarge,
                        color = AatoColors.SubInk,
                    )
                    Text(
                        text = "Paste an MCP JSON config above into Claude Code, Codex, Cursor, or OpenCode.",
                        style = AatoTypography.bodySmall.copy(fontSize = 12.sp),
                        color = AatoColors.Muted,
                    )
                }
            } else {
                val calls = mcpState.recentCalls.take(20)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .boneSurface(
                            shape = RoundedCornerShape(18.dp),
                            background = AatoColors.Surface,
                            border = AatoColors.SurfaceBorder,
                        ),
                ) {
                    calls.forEachIndexed { idx, ev ->
                        McpCallEventRow(event = ev)
                        if (idx < calls.lastIndex) {
                            AatoHairlineDivider(startInset = 32.dp)
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(12.dp))
    }
}

@Composable
private fun McpSectionLabel(text: String) {
    Text(
        text = text,
        style = AatoTypography.labelSmall,
        color = AatoColors.Muted,
        modifier = Modifier.padding(start = 4.dp),
    )
}

@Composable
private fun McpEndpointCard(
    endpoint: AatoMcpService.McpEndpoint,
    serverRunning: Boolean,
    copiedUrl: Boolean,
    copiedJson: Boolean,
    copyConfigTag: String,
    onCopyUrl: () -> Unit,
    onCopyJson: () -> Unit,
) {
    val badgeText = when (endpoint.kind) {
        "tunnel" -> "HTTPS"
        "tailscale" -> "VPN"
        "lan" -> "LAN"
        else -> "ADB"
    }
    val highlight = endpoint.isPublic && serverRunning
    val border by animateColorAsState(
        targetValue = if (highlight) AatoColors.EmeraldStroke else AatoColors.SurfaceBorder,
        animationSpec = tween(AatoMotion.FAST_MS),
        label = "mcp_ep_border_${endpoint.kind}",
    )

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .boneSurface(
                shape = RoundedCornerShape(18.dp),
                background = AatoColors.Surface,
                border = border,
            )
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = endpoint.label,
                style = AatoTypography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                color = AatoColors.Ink,
            )
            Box(
                modifier = Modifier
                    .boneSurface(
                        shape = CircleShape,
                        background = if (endpoint.isPublic) AatoColors.EmeraldTint else AatoColors.Canvas,
                        border = if (endpoint.isPublic) AatoColors.EmeraldStroke else AatoColors.SurfaceBorder,
                    )
                    .padding(horizontal = 8.dp, vertical = 2.5.dp),
            ) {
                Text(
                    text = badgeText,
                    style = AatoTypography.labelSmall.copy(fontSize = 10.sp, letterSpacing = 0.5.sp),
                    color = if (endpoint.isPublic) AatoColors.Emerald else AatoColors.SubInk,
                )
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = endpoint.url,
                style = AatoTypography.bodySmall.copy(
                    fontSize = 12.5.sp,
                    fontFamily = FontFamily.Monospace,
                    fontFeatureSettings = TABULAR_NUMS,
                ),
                color = if (serverRunning) AatoColors.Ink else AatoColors.SubInk,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = endpoint.detail,
                style = AatoTypography.bodySmall.copy(
                    fontSize = 11.5.sp,
                    fontFamily = if (endpoint.kind == "adb") FontFamily.Monospace else FontFamily.Default,
                ),
                color = AatoColors.Muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            McpCopyPill(
                label = if (copiedUrl) "Copied URL" else "Copy URL",
                copied = copiedUrl,
                primary = false,
                onClick = onCopyUrl,
                modifier = Modifier.weight(1f),
            )
            McpCopyPill(
                label = if (copiedJson) "Copied JSON" else "Copy MCP JSON",
                copied = copiedJson,
                primary = true,
                onClick = onCopyJson,
                modifier = Modifier
                    .weight(1f)
                    .testTag(copyConfigTag),
            )
        }
    }
}

@Composable
private fun McpCopyPill(
    label: String,
    copied: Boolean,
    primary: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val bg by animateColorAsState(
        targetValue = when {
            copied -> AatoColors.EmeraldTint
            primary -> AatoColors.SurfaceRaised
            else -> AatoColors.Canvas
        },
        animationSpec = tween(AatoMotion.FAST_MS),
        label = "mcp_copy_bg",
    )
    val border by animateColorAsState(
        targetValue = if (copied) AatoColors.EmeraldStroke else AatoColors.SurfaceBorder,
        animationSpec = tween(AatoMotion.FAST_MS),
        label = "mcp_copy_border",
    )
    val fg by animateColorAsState(
        targetValue = when {
            copied -> AatoColors.Emerald
            primary -> AatoColors.Ink
            else -> AatoColors.SubInk
        },
        animationSpec = tween(AatoMotion.FAST_MS),
        label = "mcp_copy_fg",
    )

    Row(
        modifier = modifier
            .height(36.dp)
            .boneSurface(
                shape = RoundedCornerShape(11.dp),
                background = bg,
                border = border,
            )
            .aatoPress(pressedScale = 0.95f, haptic = true, onClick = onClick)
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
    ) {
        if (copied) {
            CheckIcon(color = AatoColors.Emerald, size = 13.dp)
        } else {
            CopyIcon(color = fg, size = 13.dp)
        }
        Text(
            text = label,
            style = AatoTypography.labelMedium.copy(
                fontSize = 12.sp,
                fontWeight = if (primary || copied) FontWeight.SemiBold else FontWeight.Medium,
            ),
            color = fg,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun McpCapabilityRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onToggle: () -> Unit,
    icon: @Composable () -> Unit,
) {
    Row(
        modifier = Modifier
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
private fun McpCallEventRow(event: McpCallEvent) {
    val timeLabel = remember(event.timestampMs) {
        SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(event.timestampMs))
    }
    val durLabel = remember(event.durationMs) {
        if (event.durationMs >= 1000L) {
            String.format(Locale.ROOT, "%.1fs", event.durationMs / 1000.0)
        } else {
            "${event.durationMs}ms"
        }
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 11.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            modifier = Modifier
                .padding(top = 5.dp)
                .size(7.dp)
                .clip(CircleShape)
                .background(if (event.ok) AatoColors.Emerald else AatoColors.Danger),
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = event.tool,
                    style = AatoTypography.labelMedium.copy(
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    color = AatoColors.Ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "$durLabel · $timeLabel",
                    style = AatoTypography.bodySmall.copy(
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        fontFeatureSettings = TABULAR_NUMS,
                    ),
                    color = AatoColors.Muted,
                    maxLines = 1,
                )
            }
            val detail = event.error.ifBlank { event.summary }
            if (detail.isNotBlank()) {
                Text(
                    text = detail,
                    style = AatoTypography.bodySmall.copy(fontSize = 12.sp),
                    color = if (event.ok) AatoColors.SubInk else AatoColors.Danger,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

private fun copySensitiveToClipboard(context: Context, label: String, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    val clip = ClipData.newPlainText(label, text).apply {
        if (Build.VERSION.SDK_INT >= 33) {
            description.extras = PersistableBundle().apply {
                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
            }
        }
    }
    cm.setPrimaryClip(clip)
}
