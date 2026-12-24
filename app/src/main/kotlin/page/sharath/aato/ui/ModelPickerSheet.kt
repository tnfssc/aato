package page.sharath.aato.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import page.sharath.aato.AatoApp
import page.sharath.aato.core.ProviderClient
import page.sharath.aato.ui.theme.AatoColors
import page.sharath.aato.ui.theme.AatoTypography
import page.sharath.aato.ui.theme.TABULAR_NUMS
import java.util.Locale

private data class ModelPreset(
    val label: String,
    val modelId: String,
)

private fun presetsForProvider(provider: String): List<ModelPreset> = when (provider) {
    ProviderClient.PROVIDER_OPENCODE_GO -> listOf(
        ModelPreset("Fast", "deepseek-v4.1-flash-fast"),
        ModelPreset("Balanced", "deepseek-v4.1-flash"),
        ModelPreset("Smart", "kimi-k3.1-pro-fast"),
    )
    ProviderClient.PROVIDER_OPENCODE_ZEN -> listOf(
        ModelPreset("Fast", "deepseek-v4.1-flash-fast"),
        ModelPreset("Balanced", "deepseek-v4.1-flash"),
        ModelPreset("Smart", "claude-sonnet-4-20250514"),
    )
    ProviderClient.PROVIDER_OPENROUTER -> listOf(
        ModelPreset("Fast", "google/gemini-2.5-flash"),
        ModelPreset("Balanced", "deepseek/deepseek-v4.1-flash"),
        ModelPreset("Smart", "anthropic/claude-sonnet-4"),
    )
    ProviderClient.PROVIDER_OPENAI -> listOf(
        ModelPreset("Fast", "gpt-5-nano"),
        ModelPreset("Balanced", "gpt-5-mini"),
        ModelPreset("Smart", "gpt-5"),
    )
    ProviderClient.PROVIDER_ANTHROPIC -> listOf(
        ModelPreset("Fast", "claude-3-5-haiku-latest"),
        ModelPreset("Balanced", "claude-sonnet-4-20250514"),
        ModelPreset("Smart", "claude-opus-4-20250514"),
    )
    ProviderClient.PROVIDER_GEMINI -> listOf(
        ModelPreset("Fast", "gemini-2.5-flash-lite"),
        ModelPreset("Balanced", "gemini-2.5-flash"),
        ModelPreset("Smart", "gemini-2.5-pro"),
    )
    else -> emptyList()
}

internal fun providerDisplayName(provider: String): String = when (provider) {
    ProviderClient.PROVIDER_OPENCODE_GO -> "OpenCode Go"
    ProviderClient.PROVIDER_OPENCODE_ZEN -> "OpenCode Zen"
    ProviderClient.PROVIDER_OPENROUTER -> "OpenRouter"
    ProviderClient.PROVIDER_OPENAI -> "OpenAI"
    ProviderClient.PROVIDER_ANTHROPIC -> "Anthropic"
    ProviderClient.PROVIDER_GEMINI -> "Gemini"
    ProviderClient.PROVIDER_CUSTOM -> "Custom Endpoint"
    else -> provider
}

/**
 * Dedicated fast 1-tap model switcher sheet with provider presets, searchable LazyColumn catalog,
 * tabular pricing, protocol badges, and bottom Reasoning Effort segmented control.
 */
@Composable
fun ModelPickerSheet(
    onDismiss: () -> Unit,
    canGoBack: Boolean = false,
    onBack: () -> Unit = {},
) {
    val app = AatoApp.instance
    val view = LocalView.current
    val scope = rememberCoroutineScope()

    val prefsVersion by app.prefs.version.collectAsState()
    val provider = remember(prefsVersion) { app.prefs.provider }
    val activeModel = remember(prefsVersion) { app.prefs.getModel(provider) }
    val reasoningEffort = remember(prefsVersion) { app.prefs.reasoningEffort }
    val presets = remember(provider) { presetsForProvider(provider) }

    var query by remember(provider) { mutableStateOf("") }
    var models by remember(provider) {
        mutableStateOf(
            presets.map { p ->
                ProviderClient.ModelInfo(
                    id = p.modelId,
                    name = p.modelId,
                    protocol = "chat-completions",
                    baseUrl = "",
                    inputPricePerMillion = 0.0,
                    vision = true,
                    tools = true,
                )
            },
        )
    }
    var loading by remember(provider) { mutableStateOf(false) }
    var loadError by remember(provider) { mutableStateOf<String?>(null) }

    fun loadCatalog(force: Boolean) {
        if (provider == ProviderClient.PROVIDER_CUSTOM) {
            models = emptyList()
            loading = false
            loadError = null
            return
        }
        scope.launch {
            loading = true
            loadError = null
            val res = withContext(Dispatchers.IO) {
                runCatching { app.providerClient.fetchModels(provider, forceRefresh = force) }
            }
            res.onSuccess { list ->
                if (list.isNotEmpty()) {
                    models = list
                } else if (models.isEmpty()) {
                    loadError = "No vision + tool models returned."
                }
            }.onFailure { err ->
                if (models.isEmpty()) {
                    loadError = err.message?.take(120) ?: "Failed to load models."
                }
            }
            loading = false
        }
    }

    LaunchedEffect(provider) {
        loadCatalog(force = false)
    }

    val filteredModels = remember(models, query) {
        val q = query.trim()
        if (q.isEmpty()) {
            models
        } else {
            models.filter {
                it.id.contains(q, ignoreCase = true) ||
                    it.name.contains(q, ignoreCase = true) ||
                    it.protocolTag().contains(q, ignoreCase = true)
            }
        }
    }

    fun selectModel(id: String) {
        val clean = id.trim()
        if (clean.isEmpty()) return
        AatoHaptics.tick(view)
        app.prefs.setModel(provider, clean)
        onDismiss()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 20.dp),
    ) {
        // Header Row
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 6.dp, bottom = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (canGoBack) {
                AatoCircleIconButton(
                    onClick = onBack,
                    size = 34.dp,
                    contentDescription = "Back",
                ) {
                    ChevronIcon(direction = "left", color = AatoColors.Ink, size = 14.dp)
                }
                Spacer(Modifier.width(12.dp))
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Model",
                    style = AatoTypography.titleLarge,
                    color = AatoColors.Ink,
                )
                Text(
                    text = providerDisplayName(provider),
                    style = AatoTypography.bodySmall,
                    color = AatoColors.SubInk,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (provider != ProviderClient.PROVIDER_CUSTOM) {
                val spinAngle = if (loading) {
                    val inf = rememberInfiniteTransition(label = "model_refresh_spin")
                    val angle by inf.animateFloat(
                        initialValue = 0f,
                        targetValue = 360f,
                        animationSpec = infiniteRepeatable(
                            animation = tween(durationMillis = 900, easing = LinearEasing),
                            repeatMode = RepeatMode.Restart,
                        ),
                        label = "spin_deg",
                    )
                    angle
                } else {
                    0f
                }
                AatoCircleIconButton(
                    onClick = { if (!loading) loadCatalog(force = true) },
                    size = 34.dp,
                    contentDescription = "Refresh models",
                ) {
                    RefreshIcon(
                        color = if (loading) AatoColors.Emerald else AatoColors.Ink,
                        size = 15.dp,
                        modifier = Modifier.graphicsLayer { rotationZ = spinAngle },
                    )
                }
            }
        }

        // 3 Quick Preset Pills (Fast · Balanced · Smart)
        if (presets.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                presets.forEach { preset ->
                    val isSelected = activeModel.equals(preset.modelId, ignoreCase = true)
                    val bg by animateColorAsState(
                        targetValue = if (isSelected) AatoColors.Primary else AatoColors.Surface,
                        animationSpec = tween(durationMillis = AatoMotion.FAST_MS),
                        label = "preset_bg",
                    )
                    val fg by animateColorAsState(
                        targetValue = if (isSelected) AatoColors.OnPrimary else AatoColors.Ink,
                        animationSpec = tween(durationMillis = AatoMotion.FAST_MS),
                        label = "preset_fg",
                    )
                    val border by animateColorAsState(
                        targetValue = if (isSelected) Color.Transparent else AatoColors.SurfaceBorder,
                        animationSpec = tween(durationMillis = AatoMotion.FAST_MS),
                        label = "preset_border",
                    )
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(38.dp)
                            .boneSurface(
                                shape = RoundedCornerShape(12.dp),
                                background = bg,
                                border = border,
                            )
                            .aatoPress(pressedScale = 0.95f, haptic = true) {
                                selectModel(preset.modelId)
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = preset.label,
                            style = AatoTypography.labelLarge,
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                            color = fg,
                            maxLines = 1,
                        )
                    }
                }
            }
        }

        // Search / Custom Model Input
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(44.dp)
                .boneSurface(
                    shape = RoundedCornerShape(14.dp),
                    background = AatoColors.Surface,
                    border = AatoColors.SurfaceBorder,
                )
                .padding(horizontal = 13.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(9.dp),
        ) {
            SearchIcon(color = AatoColors.Muted, size = 15.dp)
            Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                if (query.isEmpty()) {
                    Text(
                        text = if (provider == ProviderClient.PROVIDER_CUSTOM) {
                            "Enter custom model ID…"
                        } else {
                            "Search models…"
                        },
                        style = AatoTypography.bodyMedium,
                        color = AatoColors.Muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                BasicTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    textStyle = AatoTypography.bodyMedium.copy(color = AatoColors.Ink),
                    cursorBrush = SolidColor(AatoColors.Primary),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(
                        onDone = {
                            if (query.isNotBlank()) selectModel(query)
                        },
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("aato_model_search"),
                )
            }
            if (query.isNotEmpty()) {
                Box(
                    modifier = Modifier
                        .size(24.dp)
                        .clip(RoundedCornerShape(99.dp))
                        .aatoPress(pressedScale = 0.88f, haptic = true) { query = "" },
                    contentAlignment = Alignment.Center,
                ) {
                    CloseIcon(color = AatoColors.SubInk, size = 11.dp)
                }
            }
        }

        Spacer(Modifier.height(10.dp))

        // Dedicated LazyColumn Catalog (zero nested verticalScroll!)
        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentPadding = PaddingValues(top = 2.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            val trimmedQuery = query.trim()
            val showDirectApply = trimmedQuery.isNotEmpty() &&
                filteredModels.none { it.id.equals(trimmedQuery, ignoreCase = true) }

            if (showDirectApply) {
                item(key = "use_custom_id") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .boneSurface(
                                shape = RoundedCornerShape(14.dp),
                                background = AatoColors.SurfaceRaised,
                                border = AatoColors.SurfaceBorder,
                            )
                            .aatoPress(pressedScale = 0.98f) { selectModel(trimmedQuery) }
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Use \"$trimmedQuery\"",
                                style = AatoTypography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                color = AatoColors.Ink,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = "Set custom model ID directly",
                                style = AatoTypography.bodySmall,
                                color = AatoColors.SubInk,
                            )
                        }
                        ChevronIcon(direction = "right", color = AatoColors.SubInk, size = 13.dp)
                    }
                }
            }

            if (loading && models.isEmpty()) {
                item(key = "loading_state") {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 28.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        AatoShimmerText(
                            text = "Fetching vision & tool models…",
                            baseColor = AatoColors.SubInk,
                            highlightColor = AatoColors.Ink,
                            fontSize = 13.5.sp,
                        )
                    }
                }
            } else if (loadError != null && models.isEmpty()) {
                item(key = "error_state") {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .boneSurface(
                                shape = RoundedCornerShape(16.dp),
                                background = AatoColors.Surface,
                                border = AatoColors.SurfaceBorder,
                            )
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = loadError ?: "Could not fetch catalog.",
                            style = AatoTypography.bodySmall,
                            color = AatoColors.SubInk,
                        )
                        Box(
                            modifier = Modifier
                                .boneSurface(
                                    shape = RoundedCornerShape(99.dp),
                                    background = AatoColors.SurfaceRaised,
                                    border = AatoColors.SurfaceBorder,
                                )
                                .aatoPress(pressedScale = 0.95f, haptic = true) { loadCatalog(force = true) }
                                .padding(horizontal = 14.dp, vertical = 7.dp),
                        ) {
                            Text(
                                text = "Retry",
                                style = AatoTypography.labelMedium,
                                color = AatoColors.Ink,
                            )
                        }
                    }
                }
            } else if (provider == ProviderClient.PROVIDER_CUSTOM) {
                item(key = "custom_hint") {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .boneSurface(
                                shape = RoundedCornerShape(16.dp),
                                background = AatoColors.Surface,
                                border = AatoColors.SurfaceBorder,
                            )
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = "Active model",
                            style = AatoTypography.labelSmall,
                            color = AatoColors.Muted,
                        )
                        Text(
                            text = activeModel.ifBlank { "Not configured" },
                            style = AatoTypography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                            color = AatoColors.Ink,
                        )
                        Text(
                            text = "Type any model ID above and tap Use to switch.",
                            style = AatoTypography.bodySmall,
                            color = AatoColors.SubInk,
                        )
                    }
                }
            } else if (filteredModels.isEmpty()) {
                item(key = "empty_search") {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 24.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "No matching vision + tool models",
                            style = AatoTypography.bodySmall,
                            color = AatoColors.Muted,
                        )
                    }
                }
            } else {
                itemsIndexed(filteredModels, key = { _, m -> m.id }) { _, model ->
                    val selected = model.id.equals(activeModel, ignoreCase = true)
                    ModelCatalogRow(
                        model = model,
                        selected = selected,
                        onClick = { selectModel(model.id) },
                    )
                }
            }
        }

        // Compact Reasoning Effort Segmented Control
        AatoHairlineDivider(startInset = 0.dp, endInset = 0.dp)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 12.dp, bottom = 14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "REASONING EFFORT",
                    style = AatoTypography.labelSmall,
                    color = AatoColors.Muted,
                )
                Text(
                    text = reasoningEffort.replaceFirstChar { it.uppercase(Locale.ROOT) },
                    style = AatoTypography.labelMedium,
                    color = AatoColors.SubInk,
                )
            }
            AatoSegmentedControl(
                options = listOf(
                    "off" to "Off",
                    "low" to "Low",
                    "medium" to "Med",
                    "high" to "High",
                ),
                selectedId = reasoningEffort.lowercase(Locale.ROOT),
                onSelect = { app.prefs.reasoningEffort = it },
            )
        }
    }
}

@Composable
private fun ModelCatalogRow(
    model: ProviderClient.ModelInfo,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val bg = if (selected) AatoColors.SurfaceRaised else AatoColors.Surface
    val border = if (selected) AatoColors.EmeraldStroke else AatoColors.SurfaceBorder
    val priceLabel = if (model.inputPricePerMillion <= 0.0) {
        "Included"
    } else {
        String.format(Locale.ROOT, "$%.2f/M", model.inputPricePerMillion)
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .boneSurface(
                shape = RoundedCornerShape(14.dp),
                background = bg,
                border = border,
            )
            .aatoPress(pressedScale = 0.98f, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(
                text = model.id,
                style = AatoTypography.labelLarge,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                color = AatoColors.Ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                Box(
                    modifier = Modifier
                        .boneSurface(
                            shape = RoundedCornerShape(6.dp),
                            background = AatoColors.Canvas,
                            border = AatoColors.Hairline,
                        )
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = model.protocolTag(),
                        color = AatoColors.SubInk,
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
                Text(
                    text = priceLabel,
                    style = TextStyle(
                        color = AatoColors.Muted,
                        fontSize = 11.5.sp,
                        fontFamily = FontFamily.Monospace,
                        fontFeatureSettings = TABULAR_NUMS,
                    ),
                    maxLines = 1,
                )
            }
        }
        if (selected) {
            Box(
                modifier = Modifier
                    .size(24.dp)
                    .boneSurface(
                        shape = RoundedCornerShape(99.dp),
                        background = AatoColors.EmeraldTint,
                        border = AatoColors.EmeraldStroke,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                CheckIcon(color = AatoColors.Emerald, size = 12.dp)
            }
        }
    }
}
