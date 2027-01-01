package page.sharath.aato.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kyant.capsule.ContinuousRoundedRectangle
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.HazeTint
import dev.chrisbanes.haze.hazeEffect
import page.sharath.aato.ui.theme.AatoColors
import page.sharath.aato.ui.theme.AatoShapes
import page.sharath.aato.ui.theme.AatoTypography
import kotlin.math.roundToInt

/**
 * Tactile expressive press modifier: snappy spring scale + subtle specular wash.
 */
fun Modifier.aatoPress(
    enabled: Boolean = true,
    pressedScale: Float = 0.96f,
    haptic: Boolean = false,
    onClick: () -> Unit,
): Modifier = composed {
    val view = LocalView.current
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed && enabled) pressedScale else 1f,
        animationSpec = AatoMotion.SnappySpring,
        label = "aato_press_scale",
    )
    val wash by animateFloatAsState(
        targetValue = if (pressed && enabled) 1f else 0f,
        animationSpec = tween(durationMillis = AatoMotion.FAST_MS, easing = AatoMotion.BoneEase),
        label = "aato_press_wash",
    )
    val highlight = AatoColors.PressHighlight

    this
        .graphicsLayer {
            scaleX = scale
            scaleY = scale
        }
        .drawWithContent {
            drawContent()
            if (wash > 0.005f) {
                drawRect(color = highlight.copy(alpha = highlight.alpha * wash))
            }
        }
        .clickable(
            interactionSource = interactionSource,
            indication = null,
            enabled = enabled,
            onClick = {
                if (haptic) AatoHaptics.softTick(view)
                onClick()
            },
        )
}

/**
 * Calibrated tonal surface with optional hairline border.
 * Keeps borderless monochrome hierarchy crisp across Obsidian Dark and Alabaster Light.
 */
fun Modifier.boneSurface(
    shape: Shape,
    background: Color = AatoColors.Surface,
    border: Color = Color.Transparent,
    borderWidth: Dp = 0.75.dp,
): Modifier = if (border == Color.Transparent || border.alpha == 0f) {
    this
        .clip(shape)
        .background(background)
} else {
    this
        .clip(shape)
        .background(background)
        .border(borderWidth, border, shape)
}

/**
 * Hardware-accelerated Android 12+ (API 31+) optical glass blur powered by Haze.
 * Renders real RenderEffect backdrop blur with a calibrated Obsidian/Alabaster tint and subtle specular edge.
 */
fun Modifier.aatoGlassSurface(
    hazeState: HazeState?,
    shape: Shape,
    tintColor: Color = AatoColors.PillGlass,
    border: Color = AatoColors.DockRim,
    blurRadius: Dp = 24.dp,
): Modifier {
    val clipped = this.clip(shape)
    val glassLayer = if (hazeState != null) {
        val style = HazeStyle(
            backgroundColor = tintColor,
            tints = listOf(
                HazeTint(tintColor.copy(alpha = if (tintColor.alpha > 0.85f) 0.74f else tintColor.alpha)),
            ),
            blurRadius = blurRadius,
            noiseFactor = 0.03f,
        )
        clipped.hazeEffect(state = hazeState, style = style)
    } else {
        clipped.background(tintColor)
    }
    return if (border != Color.Transparent && border.alpha > 0f) {
        glassLayer.border(0.75.dp, border, shape)
    } else {
        glassLayer
    }
}

/**
 * Signature top-edge-only specular rim along the rounded top corners and top edge of sheets.
 */
fun Modifier.boneSheetTopRim(
    cornerRadius: Dp = 30.dp,
    rimColor: Color = AatoColors.SheetRim,
    strokeWidth: Dp = 0.75.dp,
): Modifier = this.drawWithContent {
    drawContent()
    val strokePx = strokeWidth.toPx()
    val half = strokePx / 2f
    val maxR = minOf(size.width / 2f, size.height)
    val r = cornerRadius.toPx().coerceAtMost(maxR).coerceAtLeast(half)
    val d = r * 2f

    val path = Path().apply {
        arcTo(
            rect = Rect(left = half, top = half, right = half + d, bottom = half + d),
            startAngleDegrees = 180f,
            sweepAngleDegrees = 90f,
            forceMoveTo = true,
        )
        lineTo(size.width - half - r, half)
        arcTo(
            rect = Rect(
                left = size.width - half - d,
                top = half,
                right = size.width - half,
                bottom = half + d,
            ),
            startAngleDegrees = 270f,
            sweepAngleDegrees = 90f,
            forceMoveTo = false,
        )
    }
    drawPath(
        path = path,
        color = rimColor,
        style = Stroke(width = strokePx, cap = StrokeCap.Round),
    )
}

/**
 * Material 3 Expressive primary action button with G2 continuous squircle corners and haptic feedback.
 */
@Composable
fun AatoPrimaryButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    height: Dp = 52.dp,
    shape: Shape = AatoShapes.Medium,
    content: @Composable RowScope.() -> Unit,
) {
    val view = LocalView.current
    Button(
        onClick = {
            AatoHaptics.tick(view)
            onClick()
        },
        enabled = enabled,
        shape = shape,
        colors = ButtonDefaults.buttonColors(
            containerColor = AatoColors.Primary,
            contentColor = AatoColors.OnPrimary,
            disabledContainerColor = AatoColors.SurfaceRaised,
            disabledContentColor = AatoColors.Muted,
        ),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 0.dp),
        modifier = modifier.height(height),
        content = content,
    )
}

/**
 * Material 3 Expressive tonal secondary button with G2 squircle geometry.
 */
@Composable
fun AatoTonalButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    height: Dp = 46.dp,
    shape: Shape = AatoShapes.Small,
    containerColor: Color = AatoColors.SurfaceRaised,
    contentColor: Color = AatoColors.Ink,
    content: @Composable RowScope.() -> Unit,
) {
    val view = LocalView.current
    FilledTonalButton(
        onClick = {
            AatoHaptics.softTick(view)
            onClick()
        },
        enabled = enabled,
        shape = shape,
        colors = ButtonDefaults.filledTonalButtonColors(
            containerColor = containerColor,
            contentColor = contentColor,
            disabledContainerColor = AatoColors.Surface,
            disabledContentColor = AatoColors.Muted,
        ),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 0.dp),
        modifier = modifier.height(height),
        content = content,
    )
}

/**
 * Material 3 Expressive subtle outlined button with G2 squircle geometry.
 */
@Composable
fun AatoOutlinedButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    height: Dp = 46.dp,
    shape: Shape = AatoShapes.Small,
    content: @Composable RowScope.() -> Unit,
) {
    val view = LocalView.current
    OutlinedButton(
        onClick = {
            AatoHaptics.softTick(view)
            onClick()
        },
        enabled = enabled,
        shape = shape,
        border = BorderStroke(0.75.dp, AatoColors.SurfaceBorder),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = Color.Transparent,
            contentColor = AatoColors.Ink,
        ),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 0.dp),
        modifier = modifier.height(height),
        content = content,
    )
}

/**
 * Crisp circular action / header button with subtle tonal contrast and tactile spring press physics.
 */
@Composable
fun AatoCircleIconButton(
    onClick: () -> Unit,
    size: Dp = 36.dp,
    background: Color = AatoColors.Surface,
    contentDescription: String? = null,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    border: Color = Color.Transparent,
    content: @Composable () -> Unit,
) {
    val semanticsModifier = if (contentDescription != null) {
        Modifier.semantics {
            this.contentDescription = contentDescription
            this.role = Role.Button
        }
    } else {
        Modifier.semantics { this.role = Role.Button }
    }
    Box(
        modifier = modifier
            .size(size)
            .then(semanticsModifier)
            .boneSurface(shape = CircleShape, background = background, border = border)
            .aatoPress(enabled = enabled, pressedScale = 0.90f, haptic = true, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        content()
    }
}

/**
 * 40dp Expressive G2 squircle segmented control with DetentSpring sliding thumb.
 */
@Composable
fun AatoSegmentedControl(
    options: List<Pair<String, String>>,
    selectedId: String,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (options.isEmpty()) return
    val view = LocalView.current
    val selectedIndex = options.indexOfFirst { it.first == selectedId }.coerceAtLeast(0)
    val animatedIndex by animateFloatAsState(
        targetValue = selectedIndex.toFloat(),
        animationSpec = AatoMotion.DetentSpring,
        label = "segmented_thumb_index",
    )
    val trackShape = ContinuousRoundedRectangle(14.dp)
    val thumbShape = ContinuousRoundedRectangle(11.dp)
    val trackBg = if (AatoColors.IsDark) AatoColors.Canvas else AatoColors.SurfaceRaised
    val thumbBg = if (AatoColors.IsDark) AatoColors.SurfaceRaised else AatoColors.Surface

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .height(40.dp)
            .boneSurface(shape = trackShape, background = trackBg)
            .padding(3.dp),
    ) {
        val count = options.size
        val segmentWidth = maxWidth / count
        val density = LocalDensity.current
        val thumbOffsetPx = with(density) { (segmentWidth * animatedIndex).toPx().roundToInt() }

        Box(
            modifier = Modifier
                .offset { IntOffset(thumbOffsetPx, 0) }
                .width(segmentWidth)
                .fillMaxHeight()
                .boneSurface(shape = thumbShape, background = thumbBg),
        )

        Row(modifier = Modifier.fillMaxSize()) {
            options.forEach { (id, label) ->
                val isSelected = id == selectedId
                val textColor by animateColorAsState(
                    targetValue = if (isSelected) AatoColors.Ink else AatoColors.SubInk,
                    animationSpec = tween(durationMillis = AatoMotion.FAST_MS),
                    label = "segmented_label_color",
                )
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clip(thumbShape)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                        ) {
                            if (!isSelected) {
                                AatoHaptics.softTick(view)
                                onSelect(id)
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = label,
                        style = AatoTypography.labelMedium,
                        color = textColor,
                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/**
 * Native Material 3 Expressive Switch calibrated to aato's Obsidian / Alabaster accent palette
 * with haptic confirmation on toggle.
 */
@Composable
fun AatoToggle(
    checked: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val view = LocalView.current
    Switch(
        checked = checked,
        onCheckedChange = {
            AatoHaptics.softTick(view)
            onToggle()
        },
        enabled = enabled,
        modifier = modifier,
        colors = SwitchDefaults.colors(
            checkedThumbColor = AatoColors.OnPrimary,
            checkedTrackColor = AatoColors.Primary,
            checkedBorderColor = Color.Transparent,
            uncheckedThumbColor = if (AatoColors.IsDark) AatoColors.SubInk else Color.White,
            uncheckedTrackColor = AatoColors.SurfaceRaised,
            uncheckedBorderColor = AatoColors.SurfaceBorder,
        ),
    )
}

/**
 * Subtle 0.75dp inset row divider matching aato's hairline hierarchy.
 */
@Composable
fun AatoHairlineDivider(
    startInset: Dp = 16.dp,
    endInset: Dp = 16.dp,
    modifier: Modifier = Modifier,
    color: Color = AatoColors.Hairline,
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = startInset, end = endInset)
            .height(0.75.dp)
            .background(color),
    )
}

/**
 * Minimal active indicator dot (only pulses while actively running).
 */
@Composable
fun AatoPulsingDot(
    color: Color,
    pulsing: Boolean,
    size: Dp = 7.dp,
    modifier: Modifier = Modifier,
) {
    val haloProgress: Float
    if (pulsing) {
        val transition = rememberInfiniteTransition(label = "aato_pulsing_dot")
        val p by transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 1500, easing = AatoMotion.BoneEase),
                repeatMode = RepeatMode.Restart,
            ),
            label = "dot_halo",
        )
        haloProgress = p
    } else {
        haloProgress = 0f
    }

    val canvasSize = size * 2.4f
    Canvas(modifier = modifier.size(canvasSize)) {
        val center = Offset(this.size.width / 2f, this.size.height / 2f)
        val coreRadius = size.toPx() / 2f
        if (pulsing) {
            val haloRadius = coreRadius * (1f + 1.35f * haloProgress)
            val haloAlpha = (1f - haloProgress) * 0.42f
            drawCircle(
                color = color.copy(alpha = haloAlpha),
                radius = haloRadius,
                center = center,
            )
        }
        drawCircle(
            color = color,
            radius = coreRadius,
            center = center,
        )
    }
}

/**
 * Smooth specular shimmer sweep across active status labels (e.g., "Thinking…", "Reading screen…").
 */
@Composable
fun AatoShimmerText(
    text: String,
    baseColor: Color,
    highlightColor: Color,
    fontSize: TextUnit = 13.sp,
    modifier: Modifier = Modifier,
    fontWeight: FontWeight = FontWeight.Medium,
) {
    var widthPx by remember { mutableIntStateOf(0) }
    val transition = rememberInfiniteTransition(label = "aato_shimmer_text")
    val phase by transition.animateFloat(
        initialValue = -0.6f,
        targetValue = 1.6f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1700, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "shimmer_phase",
    )

    val span = if (widthPx > 0) widthPx.toFloat() else 360f
    val band = (span * 0.34f).coerceAtLeast(64f)
    val centerX = span * phase
    val brush = Brush.linearGradient(
        colors = listOf(baseColor, highlightColor, baseColor),
        start = Offset(centerX - band, 0f),
        end = Offset(centerX + band, 0f),
    )

    Text(
        text = text,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        style = TextStyle(
            brush = brush,
            fontSize = fontSize,
            fontWeight = fontWeight,
            lineHeight = (fontSize.value * 1.35f).sp,
        ),
        modifier = modifier.onSizeChanged { widthPx = it.width },
    )
}

/**
 * Hardware-keyboard chat composer key handler (tablets, foldables, Bluetooth/magnetic keyboards):
 * - **Return / Enter** (or Ctrl/Cmd + Return): sends the message immediately without inserting `\n`.
 * - **Shift + Return** (or Alt + Return): inserts `\n` at the current cursor/selection position.
 * Consumes both `KeyDown` and `KeyUp` so Compose `BasicTextField` never appends a stray newline.
 */
fun Modifier.aatoComposerEnterKeys(
    getValue: () -> TextFieldValue,
    setValue: (TextFieldValue) -> Unit,
    onSend: () -> Unit,
): Modifier = this.onPreviewKeyEvent { event ->
    val isEnter = event.key == Key.Enter || event.key == Key.NumPadEnter
    if (!isEnter) return@onPreviewKeyEvent false

    val insertNewline = (event.isShiftPressed || event.isAltPressed) &&
        !event.isCtrlPressed && !event.isMetaPressed

    if (event.type == KeyEventType.KeyDown) {
        if (insertNewline) {
            val cur = getValue()
            val start = cur.selection.min.coerceIn(0, cur.text.length)
            val end = cur.selection.max.coerceIn(start, cur.text.length)
            val updated = buildString(cur.text.length + 1) {
                append(cur.text, 0, start)
                append('\n')
                append(cur.text, end, cur.text.length)
            }
            setValue(TextFieldValue(text = updated, selection = TextRange(start + 1)))
        } else {
            onSend()
        }
    }
    true
}
