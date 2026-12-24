package page.sharath.aato.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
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
import page.sharath.aato.ui.theme.AatoColors
import kotlin.math.roundToInt

/**
 * Bone tactile press modifier: snappy spring scale + subtle specular wash, zero grey rectangle ripple.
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
 * Calibrated Bone surface: clipped shape + background + crisp 0.75dp specular rim.
 */
fun Modifier.boneSurface(
    shape: Shape,
    background: Color = AatoColors.Surface,
    border: Color = AatoColors.SurfaceBorder,
    borderWidth: Dp = 0.75.dp,
): Modifier = this
    .clip(shape)
    .background(background)
    .border(borderWidth, border, shape)

/**
 * Signature Bone top-edge-only specular rim along the rounded top corners and top edge of sheets.
 */
fun Modifier.boneSheetTopRim(
    cornerRadius: Dp = 28.dp,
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
 * Crisp circular action / header button with 0.75dp rim and tactile 0.90x press physics.
 */
@Composable
fun AatoCircleIconButton(
    onClick: () -> Unit,
    size: Dp = 36.dp,
    background: Color = AatoColors.SurfaceRaised,
    contentDescription: String? = null,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    border: Color = AatoColors.SurfaceBorder,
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
 * 38dp Bone segmented control with continuous DetentSpring sliding thumb and crisp 0.75dp strokes.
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
    val trackShape = RoundedCornerShape(12.dp)
    val thumbShape = RoundedCornerShape(9.5.dp)
    val trackBg = if (AatoColors.IsDark) AatoColors.Canvas else AatoColors.SurfaceRaised
    val thumbBg = if (AatoColors.IsDark) AatoColors.SurfaceRaised else AatoColors.Surface

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .height(38.dp)
            .boneSurface(shape = trackShape, background = trackBg, border = AatoColors.SurfaceBorder)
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
                .boneSurface(shape = thumbShape, background = thumbBg, border = AatoColors.SurfaceBorder),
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
                        color = textColor,
                        fontSize = 13.sp,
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
 * 44x26dp precision spring toggle with DetentSpring thumb travel and smooth color transitions.
 */
@Composable
fun AatoToggle(
    checked: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val view = LocalView.current
    val progress by animateFloatAsState(
        targetValue = if (checked) 1f else 0f,
        animationSpec = AatoMotion.DetentSpring,
        label = "toggle_thumb",
    )
    val trackColor by animateColorAsState(
        targetValue = if (checked) AatoColors.Primary else AatoColors.SurfaceRaised,
        animationSpec = tween(durationMillis = 160),
        label = "toggle_track",
    )
    val borderColor by animateColorAsState(
        targetValue = if (checked) Color.Transparent else AatoColors.SurfaceBorder,
        animationSpec = tween(durationMillis = 160),
        label = "toggle_border",
    )
    val thumbColor by animateColorAsState(
        targetValue = when {
            checked -> AatoColors.OnPrimary
            AatoColors.IsDark -> AatoColors.SubInk
            else -> Color.White
        },
        animationSpec = tween(durationMillis = 160),
        label = "toggle_thumb_color",
    )
    val density = LocalDensity.current
    val travelPx = with(density) { 18.dp.toPx() }

    Box(
        modifier = modifier
            .size(width = 44.dp, height = 26.dp)
            .semantics { role = Role.Switch }
            .clip(CircleShape)
            .background(trackColor)
            .border(0.75.dp, borderColor, CircleShape)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                enabled = enabled,
            ) {
                AatoHaptics.softTick(view)
                onToggle()
            }
            .padding(3.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Box(
            modifier = Modifier
                .offset { IntOffset((travelPx * progress).roundToInt(), 0) }
                .size(20.dp)
                .clip(CircleShape)
                .background(thumbColor),
        )
    }
}

/**
 * Subtle 0.75dp inset row divider matching Bone's hairline hierarchy.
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
 * Status dot with concentric radar pulse.
 * Zero idle animation overhead: `rememberInfiniteTransition` is ONLY allocated while `pulsing == true`.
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
