package page.sharath.aato.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import page.sharath.aato.ui.theme.AatoColors

/**
 * Sculpted Indian Auto-Rickshaw (Tuk-Tuk) brand mark for Aato.
 * Flat obsidian/alabaster disc with a 0.75dp top-lit hairline rim, warm Amber-Gold canopy,
 * chalk-ivory cowl/mirrors/single front wheel, and luminous central headlamp.
 *
 * - Idle (`ready = true`): calm Amber canopy + Emerald headlamp with slow 3.4s living breath.
 * - Running (`running = true`): smooth rotating sweep-gradient Emerald perimeter halo.
 * - Needs you (`needsYou = true`): warm breathing Amber perimeter ring + Amber headlamp.
 */
@Composable
fun AatoOrb(
    running: Boolean,
    needsYou: Boolean,
    ready: Boolean,
    size: Dp = 36.dp,
    modifier: Modifier = Modifier,
) {
    val targetCoreColor = when {
        needsYou -> AatoColors.Amber
        running -> AatoColors.Emerald
        ready -> AatoColors.Emerald
        else -> AatoColors.Muted
    }
    val targetGlowColor = when {
        needsYou -> AatoColors.Amber
        running -> AatoColors.Emerald
        ready -> AatoColors.Emerald
        else -> Color.Transparent
    }
    val coreColor by animateColorAsState(
        targetValue = targetCoreColor,
        animationSpec = tween(durationMillis = 260),
        label = "orb_core_color",
    )
    val glowColor by animateColorAsState(
        targetValue = targetGlowColor,
        animationSpec = tween(durationMillis = 260),
        label = "orb_glow_color",
    )
    val runningArcAlpha by animateFloatAsState(
        targetValue = if (running) 1f else 0f,
        animationSpec = tween(durationMillis = 260),
        label = "orb_running_arc_alpha",
    )

    val spin: Float
    val breath: Float
    when {
        running -> {
            val inf = rememberInfiniteTransition(label = "aato_orb_running")
            val s by inf.animateFloat(
                initialValue = 0f,
                targetValue = 360f,
                animationSpec = infiniteRepeatable(
                    animation = tween(durationMillis = 1750, easing = LinearEasing),
                    repeatMode = RepeatMode.Restart,
                ),
                label = "orb_spin",
            )
            val b by inf.animateFloat(
                initialValue = 0.68f,
                targetValue = 1.0f,
                animationSpec = infiniteRepeatable(
                    animation = tween(durationMillis = 1350, easing = FastOutSlowInEasing),
                    repeatMode = RepeatMode.Reverse,
                ),
                label = "orb_run_breath",
            )
            spin = s
            breath = b
        }

        needsYou -> {
            val inf = rememberInfiniteTransition(label = "aato_orb_needs_you")
            val b by inf.animateFloat(
                initialValue = 0.45f,
                targetValue = 1.0f,
                animationSpec = infiniteRepeatable(
                    animation = tween(durationMillis = 1500, easing = FastOutSlowInEasing),
                    repeatMode = RepeatMode.Reverse,
                ),
                label = "orb_amber_breath",
            )
            spin = 0f
            breath = b
        }

        ready -> {
            val inf = rememberInfiniteTransition(label = "aato_orb_idle")
            val b by inf.animateFloat(
                initialValue = 0.45f,
                targetValue = 1.0f,
                animationSpec = infiniteRepeatable(
                    animation = tween(durationMillis = 3400, easing = FastOutSlowInEasing),
                    repeatMode = RepeatMode.Reverse,
                ),
                label = "orb_idle_breath",
            )
            spin = 0f
            breath = b
        }

        else -> {
            spin = 0f
            breath = 0.5f
        }
    }

    val discFill = AatoColors.Surface
    val topRim = AatoColors.SheetRim
    val bottomRim = AatoColors.Hairline
    val canopyColor = when {
        needsYou || running || ready -> AatoColors.Amber
        else -> AatoColors.Muted.copy(alpha = 0.72f)
    }
    val bodyColor = when {
        needsYou -> AatoColors.Ink.copy(alpha = 0.94f)
        running -> AatoColors.Ink.copy(alpha = 0.96f)
        ready -> AatoColors.Ink
        else -> AatoColors.Muted
    }

    Canvas(modifier = modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val c = Offset(w / 2f, h / 2f)
        val r = minOf(w, h) / 2f
        val rimStroke = 0.75.dp.toPx()

        // Flat obsidian / alabaster architectural housing
        drawCircle(
            color = discFill,
            radius = r,
            center = c,
        )

        // Subtle top-lit 0.75dp hairline rim
        drawCircle(
            brush = Brush.verticalGradient(
                colors = listOf(topRim, bottomRim),
                startY = 0f,
                endY = h,
            ),
            radius = r - rimStroke / 2f,
            center = c,
            style = Stroke(width = rimStroke),
        )

        // Normalized 108×108 auto-rickshaw coordinate space optically centered inside the orb
        val scale = r / 37f
        fun mx(x: Float) = c.x + (x - 54f) * scale
        fun my(y: Float) = c.y + (y - 54.35f) * scale

        // Gentle living headlamp aura anchored behind the central headlamp
        val coreCenter = Offset(mx(54f), my(62.2f))
        val auraAlpha = when {
            running -> 0.30f * breath
            needsYou -> 0.32f * breath
            ready -> 0.16f * breath
            else -> 0f
        }
        if (auraAlpha > 0.005f) {
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(glowColor.copy(alpha = auraAlpha), Color.Transparent),
                    center = coreCenter,
                    radius = r * 0.68f,
                ),
                radius = r * 0.68f,
                center = coreCenter,
            )
        }

        // Breathing amber perimeter ring when waiting for user
        if (needsYou) {
            val alertStroke = (minOf(w, h) / 24f) * 1.45f
            val alertR = r - alertStroke * 0.9f
            drawCircle(
                color = AatoColors.Amber.copy(alpha = 0.45f + 0.50f * breath),
                radius = alertR,
                center = c,
                style = Stroke(width = alertStroke),
            )
        }

        // Rotating luminous sweep-gradient perimeter halo when actively running
        if (runningArcAlpha > 0.01f) {
            val haloStroke = (minOf(w, h) / 24f) * 1.55f
            val haloR = r - haloStroke * 0.85f
            val haloTopLeft = Offset(c.x - haloR, c.y - haloR)
            val haloSize = Size(haloR * 2f, haloR * 2f)
            val sweepBrush = Brush.sweepGradient(
                0.00f to Color.Transparent,
                0.35f to AatoColors.Emerald.copy(alpha = 0.28f * runningArcAlpha),
                0.78f to AatoColors.Emerald.copy(alpha = 0.96f * runningArcAlpha),
                1.00f to Color.Transparent,
                center = c,
            )
            withTransform({ rotate(degrees = spin, pivot = c) }) {
                drawArc(
                    brush = sweepBrush,
                    startAngle = 0f,
                    sweepAngle = 270f,
                    useCenter = false,
                    topLeft = haloTopLeft,
                    size = haloSize,
                    style = Stroke(width = haloStroke, cap = StrokeCap.Round),
                )
            }
        }

        // Angled side mirrors
        val mirrorStroke = 3.4f * scale
        drawLine(
            color = bodyColor,
            start = Offset(mx(26.8f), my(49.8f)),
            end = Offset(mx(30.8f), my(52.0f)),
            strokeWidth = mirrorStroke,
            cap = StrokeCap.Round,
        )
        drawLine(
            color = bodyColor,
            start = Offset(mx(81.2f), my(49.8f)),
            end = Offset(mx(77.2f), my(52.0f)),
            strokeWidth = mirrorStroke,
            cap = StrokeCap.Round,
        )

        // Warm Amber-Gold canopy roof + wide arched windshield (evenOdd cutout)
        val canopy = Path().apply {
            fillType = PathFillType.EvenOdd
            moveTo(mx(54.0f), my(29.5f))
            cubicTo(mx(41.2f), my(29.5f), mx(34.8f), my(34.4f), mx(33.4f), my(43.0f))
            lineTo(mx(32.0f), my(53.2f))
            lineTo(mx(76.0f), my(53.2f))
            lineTo(mx(74.6f), my(43.0f))
            cubicTo(mx(73.2f), my(34.4f), mx(66.8f), my(29.5f), mx(54.0f), my(29.5f))
            close()
            moveTo(mx(54.0f), my(35.8f))
            cubicTo(mx(62.2f), my(35.8f), mx(66.4f), my(38.4f), mx(67.4f), my(43.8f))
            lineTo(mx(68.2f), my(50.4f))
            lineTo(mx(39.8f), my(50.4f))
            lineTo(mx(40.6f), my(43.8f))
            cubicTo(mx(41.6f), my(38.4f), mx(45.8f), my(35.8f), mx(54.0f), my(35.8f))
            close()
        }
        drawPath(path = canopy, color = canopyColor)

        // Sculpted lower cowl
        val cowl = Path().apply {
            moveTo(mx(32.0f), my(55.2f))
            lineTo(mx(76.0f), my(55.2f))
            lineTo(mx(75.5f), my(60.2f))
            cubicTo(mx(74.9f), my(65.8f), mx(70.6f), my(69.6f), mx(65.0f), my(69.8f))
            lineTo(mx(43.0f), my(69.8f))
            cubicTo(mx(37.4f), my(69.6f), mx(33.1f), my(65.8f), mx(32.5f), my(60.2f))
            close()
        }
        drawPath(path = cowl, color = bodyColor)

        // Signature single central front wheel
        drawRoundRect(
            color = bodyColor,
            topLeft = Offset(mx(49.2f), my(72.4f)),
            size = Size(9.6f * scale, 6.8f * scale),
            cornerRadius = CornerRadius(3.4f * scale, 3.4f * scale),
        )

        // Single central headlamp bezel + living luminous core
        drawCircle(
            color = discFill,
            radius = 5.8f * scale,
            center = coreCenter,
        )
        val coreRadius = 3.9f * scale * (if (running) (0.90f + 0.14f * breath) else 1f)
        drawCircle(
            color = coreColor,
            radius = coreRadius,
            center = coreCenter,
        )
    }
}

/**
 * Alias for Aato's architectural geometric mark with ready-by-default convenience parameters.
 */
@Composable
fun AatoMark(
    running: Boolean = false,
    needsYou: Boolean = false,
    ready: Boolean = true,
    size: Dp = 36.dp,
    modifier: Modifier = Modifier,
) {
    AatoOrb(
        running = running,
        needsYou = needsYou,
        ready = ready,
        size = size,
        modifier = modifier,
    )
}

// ---------------------------------------------------------------------------
// Unified 24x24 Optical Vector Grid (1.85 / 24 uniform stroke, Round caps/joins)
// ---------------------------------------------------------------------------

private class GlyphScope(
    val drawScope: DrawScope,
    val color: Color,
    val strokeWidth: Float,
) {
    val s: Float = drawScope.size.minDimension / 24f
    val ox: Float = (drawScope.size.width - drawScope.size.minDimension) / 2f
    val oy: Float = (drawScope.size.height - drawScope.size.minDimension) / 2f
    val stroke: Stroke = Stroke(width = strokeWidth, cap = StrokeCap.Round, join = StrokeJoin.Round)

    fun pt(x: Float, y: Float): Offset = Offset(ox + x * s, oy + y * s)

    fun line(x1: Float, y1: Float, x2: Float, y2: Float) {
        drawScope.drawLine(color, pt(x1, y1), pt(x2, y2), strokeWidth, StrokeCap.Round)
    }

    fun circle(cx: Float, cy: Float, r: Float, fill: Boolean = false) {
        if (fill) {
            drawScope.drawCircle(color, r * s, pt(cx, cy))
        } else {
            drawScope.drawCircle(color, r * s, pt(cx, cy), style = stroke)
        }
    }

    fun roundRect(x: Float, y: Float, w: Float, h: Float, r: Float, fill: Boolean = false) {
        if (fill) {
            drawScope.drawRoundRect(color, pt(x, y), Size(w * s, h * s), CornerRadius(r * s))
        } else {
            drawScope.drawRoundRect(color, pt(x, y), Size(w * s, h * s), CornerRadius(r * s), style = stroke)
        }
    }

    fun arc(x: Float, y: Float, w: Float, h: Float, startAngle: Float, sweepAngle: Float) {
        drawScope.drawArc(
            color = color,
            startAngle = startAngle,
            sweepAngle = sweepAngle,
            useCenter = false,
            topLeft = pt(x, y),
            size = Size(w * s, h * s),
            style = stroke,
        )
    }

    fun path(build: Path.() -> Unit) {
        drawScope.drawPath(Path().apply(build), color, style = stroke)
    }

    fun Path.m(x: Float, y: Float) = moveTo(ox + x * s, oy + y * s)
    fun Path.l(x: Float, y: Float) = lineTo(ox + x * s, oy + y * s)
    fun Path.q(x1: Float, y1: Float, x2: Float, y2: Float) =
        quadraticTo(ox + x1 * s, oy + y1 * s, ox + x2 * s, oy + y2 * s)
    fun Path.c(x1: Float, y1: Float, x2: Float, y2: Float, x3: Float, y3: Float) =
        cubicTo(ox + x1 * s, oy + y1 * s, ox + x2 * s, oy + y2 * s, ox + x3 * s, oy + y3 * s)
}

@Composable
private fun AatoGlyph(
    color: Color,
    size: Dp,
    modifier: Modifier = Modifier,
    strokeGridWidth: Float = 1.85f,
    draw: GlyphScope.() -> Unit,
) {
    Canvas(modifier = modifier.size(size)) {
        val sw = (this.size.minDimension / 24f) * strokeGridWidth
        GlyphScope(this, color, sw).draw()
    }
}

// ---------------------------------------------------------------------------
// Core & Existing Icons (100% backward-compatible signatures)
// ---------------------------------------------------------------------------

@Composable
fun MemoryIcon(color: Color = AatoColors.Ink, size: Dp = 18.dp, modifier: Modifier = Modifier) {
    AatoGlyph(color, size, modifier) {
        path {
            m(12f, 3.5f)
            l(20.5f, 8.2f)
            l(12f, 12.9f)
            l(3.5f, 8.2f)
            close()
        }
        path {
            m(4f, 12.6f)
            l(12f, 17f)
            l(20f, 12.6f)
        }
        path {
            m(4f, 16.6f)
            l(12f, 21f)
            l(20f, 16.6f)
        }
    }
}

/**
 * Clean broken-track sliders with empty stroked knobs — zero opaque fill, crisp on any surface.
 */
@Composable
fun SlidersIcon(color: Color = AatoColors.Ink, size: Dp = 18.dp, modifier: Modifier = Modifier) {
    AatoGlyph(color, size, modifier) {
        // Top track split around knob at x=15
        line(3.5f, 7.5f, 12.4f, 7.5f)
        circle(15f, 7.5f, 2.6f)
        line(17.6f, 7.5f, 20.5f, 7.5f)
        // Bottom track split around knob at x=9
        line(3.5f, 16.5f, 6.4f, 16.5f)
        circle(9f, 16.5f, 2.6f)
        line(11.6f, 16.5f, 20.5f, 16.5f)
    }
}

@Composable
fun ArrowUpIcon(color: Color = AatoColors.OnPrimary, size: Dp = 18.dp, modifier: Modifier = Modifier) {
    AatoGlyph(color, size, modifier, strokeGridWidth = 2.0f) {
        line(12f, 19.5f, 12f, 5.2f)
        path {
            m(6.2f, 10.8f)
            l(12f, 5f)
            l(17.8f, 10.8f)
        }
    }
}

@Composable
fun ChevronIcon(
    direction: String = "right",
    color: Color = AatoColors.SubInk,
    size: Dp = 14.dp,
    rotationDegrees: Float? = null,
    modifier: Modifier = Modifier,
) {
    val angle = rotationDegrees ?: when (direction) {
        "down" -> 90f
        "left" -> 180f
        "up" -> 270f
        else -> 0f
    }
    AatoGlyph(
        color = color,
        size = size,
        modifier = modifier.graphicsLayer { rotationZ = angle },
    ) {
        path {
            m(9f, 5.5f)
            l(15.5f, 12f)
            l(9f, 18.5f)
        }
    }
}

@Composable
fun SearchIcon(color: Color = AatoColors.SubInk, size: Dp = 16.dp, modifier: Modifier = Modifier) {
    AatoGlyph(color, size, modifier) {
        circle(10.5f, 10.5f, 6.5f)
        line(15.3f, 15.3f, 20.2f, 20.2f)
    }
}

@Composable
fun CopyIcon(color: Color = AatoColors.SubInk, size: Dp = 15.dp, modifier: Modifier = Modifier) {
    AatoGlyph(color, size, modifier) {
        roundRect(8.5f, 8.5f, 11.5f, 11.5f, 2.4f)
        path {
            m(15.5f, 8.5f)
            l(15.5f, 6f)
            q(15.5f, 4f, 13.5f, 4f)
            l(6f, 4f)
            q(4f, 4f, 4f, 6f)
            l(4f, 13.5f)
            q(4f, 15.5f, 6f, 15.5f)
            l(8.5f, 15.5f)
        }
    }
}

@Composable
fun CheckIcon(color: Color = AatoColors.Emerald, size: Dp = 15.dp, modifier: Modifier = Modifier) {
    AatoGlyph(color, size, modifier, strokeGridWidth = 2.0f) {
        path {
            m(4.8f, 12.5f)
            l(9.8f, 17.5f)
            l(19.5f, 6.8f)
        }
    }
}

@Composable
fun PlusIcon(color: Color = AatoColors.Ink, size: Dp = 16.dp, modifier: Modifier = Modifier) {
    AatoGlyph(color, size, modifier) {
        line(12f, 5f, 12f, 19f)
        line(5f, 12f, 19f, 12f)
    }
}

@Composable
fun CloseIcon(color: Color = AatoColors.Muted, size: Dp = 14.dp, modifier: Modifier = Modifier) {
    AatoGlyph(color, size, modifier) {
        line(6f, 6f, 18f, 18f)
        line(18f, 6f, 6f, 18f)
    }
}

@Composable
fun ImageAttachIcon(color: Color = AatoColors.SubInk, size: Dp = 18.dp, modifier: Modifier = Modifier) {
    AatoGlyph(color, size, modifier) {
        roundRect(3.2f, 4.2f, 17.6f, 15.6f, 3.2f)
        circle(8.4f, 9.2f, 1.4f, fill = true)
        path {
            m(4.4f, 18.2f)
            l(10.2f, 12.6f)
            l(13.8f, 16f)
            l(16.6f, 13.4f)
            l(19.8f, 18.2f)
        }
    }
}

@Composable
fun TrashIcon(color: Color = AatoColors.SubInk, size: Dp = 15.dp, modifier: Modifier = Modifier) {
    AatoGlyph(color, size, modifier) {
        line(4f, 6.8f, 20f, 6.8f)
        path {
            m(9.2f, 6.8f)
            l(9.2f, 4.8f)
            q(9.2f, 3.8f, 10.2f, 3.8f)
            l(13.8f, 3.8f)
            q(14.8f, 3.8f, 14.8f, 4.8f)
            l(14.8f, 6.8f)
        }
        path {
            m(6.4f, 6.8f)
            l(7.4f, 18.8f)
            q(7.5f, 20.2f, 9f, 20.2f)
            l(15f, 20.2f)
            q(16.5f, 20.2f, 16.6f, 18.8f)
            l(17.6f, 6.8f)
        }
    }
}

// ---------------------------------------------------------------------------
// Extended v1.0.0 Architectural Icon Library
// ---------------------------------------------------------------------------

@Composable
fun StopIcon(color: Color = AatoColors.Ink, size: Dp = 16.dp, modifier: Modifier = Modifier) {
    AatoGlyph(color, size, modifier) {
        roundRect(6.2f, 6.2f, 11.6f, 11.6f, 2.4f, fill = true)
    }
}

@Composable
fun MicIcon(color: Color = AatoColors.SubInk, size: Dp = 18.dp, modifier: Modifier = Modifier) {
    AatoGlyph(color, size, modifier) {
        roundRect(8.8f, 3.5f, 6.4f, 10.5f, 3.2f)
        arc(5.5f, 6.5f, 13f, 11f, startAngle = 0f, sweepAngle = 180f)
        line(12f, 17.5f, 12f, 20.8f)
        line(8.8f, 20.8f, 15.2f, 20.8f)
    }
}

@Composable
fun MenuIcon(color: Color = AatoColors.Ink, size: Dp = 18.dp, modifier: Modifier = Modifier) {
    AatoGlyph(color, size, modifier) {
        line(4f, 6.8f, 20f, 6.8f)
        line(4f, 12f, 15.8f, 12f)
        line(4f, 17.2f, 20f, 17.2f)
    }
}

@Composable
fun BellIcon(color: Color = AatoColors.SubInk, size: Dp = 18.dp, modifier: Modifier = Modifier) {
    AatoGlyph(color, size, modifier) {
        path {
            m(6.2f, 16.5f)
            l(6.2f, 10.5f)
            c(6.2f, 6.4f, 8.7f, 4f, 12f, 4f)
            c(15.3f, 4f, 17.8f, 6.4f, 17.8f, 10.5f)
            l(17.8f, 16.5f)
        }
        line(4.2f, 16.5f, 19.8f, 16.5f)
        arc(9.5f, 16.5f, 5f, 4.2f, startAngle = 15f, sweepAngle = 150f)
    }
}

@Composable
fun CalendarIcon(color: Color = AatoColors.SubInk, size: Dp = 18.dp, modifier: Modifier = Modifier) {
    AatoGlyph(color, size, modifier) {
        roundRect(3.8f, 5.2f, 16.4f, 15.2f, 2.8f)
        line(3.8f, 9.8f, 20.2f, 9.8f)
        line(8.2f, 3.2f, 8.2f, 6.6f)
        line(15.8f, 3.2f, 15.8f, 6.6f)
    }
}

@Composable
fun MessageIcon(color: Color = AatoColors.SubInk, size: Dp = 18.dp, modifier: Modifier = Modifier) {
    AatoGlyph(color, size, modifier) {
        path {
            m(5f, 17.4f)
            l(3.8f, 20.4f)
            l(7.6f, 18.8f)
            l(17.5f, 18.8f)
            q(20.2f, 18.8f, 20.2f, 16f)
            l(20.2f, 7.2f)
            q(20.2f, 4.4f, 17.5f, 4.4f)
            l(6.5f, 4.4f)
            q(3.8f, 4.4f, 3.8f, 7.2f)
            l(3.8f, 15.2f)
            q(3.8f, 16.8f, 5f, 17.4f)
            close()
        }
    }
}

@Composable
fun TouchControlIcon(color: Color = AatoColors.SubInk, size: Dp = 18.dp, modifier: Modifier = Modifier) {
    AatoGlyph(color, size, modifier) {
        circle(12f, 12f, 2.1f, fill = true)
        arc(7.2f, 7.2f, 9.6f, 9.6f, startAngle = -140f, sweepAngle = 280f)
        arc(3.5f, 3.5f, 17f, 17f, startAngle = -55f, sweepAngle = 110f)
        arc(3.5f, 3.5f, 17f, 17f, startAngle = 125f, sweepAngle = 110f)
    }
}

@Composable
fun EyeIcon(color: Color = AatoColors.SubInk, size: Dp = 18.dp, modifier: Modifier = Modifier) {
    AatoGlyph(color, size, modifier) {
        path {
            m(2.8f, 12f)
            c(5.4f, 6.8f, 8.8f, 5.2f, 12f, 5.2f)
            c(15.2f, 5.2f, 18.6f, 6.8f, 21.2f, 12f)
            c(18.6f, 17.2f, 15.2f, 18.8f, 12f, 18.8f)
            c(8.8f, 18.8f, 5.4f, 17.2f, 2.8f, 12f)
            close()
        }
        circle(12f, 12f, 2.7f)
    }
}

@Composable
fun EyeOffIcon(color: Color = AatoColors.SubInk, size: Dp = 18.dp, modifier: Modifier = Modifier) {
    AatoGlyph(color, size, modifier) {
        path {
            m(3.4f, 12f)
            c(5.8f, 7.4f, 9f, 5.6f, 12f, 5.6f)
            c(15f, 5.6f, 18.2f, 7.4f, 20.6f, 12f)
            c(18.2f, 16.6f, 15f, 18.4f, 12f, 18.4f)
            c(9f, 18.4f, 5.8f, 16.6f, 3.4f, 12f)
        }
        line(4.5f, 4.5f, 19.5f, 19.5f)
    }
}

@Composable
fun RefreshIcon(color: Color = AatoColors.SubInk, size: Dp = 18.dp, modifier: Modifier = Modifier) {
    AatoGlyph(color, size, modifier) {
        arc(4.2f, 4.2f, 15.6f, 15.6f, startAngle = 25f, sweepAngle = 290f)
        path {
            m(19.6f, 4.8f)
            l(19.4f, 9.4f)
            l(14.8f, 9.2f)
        }
    }
}

@Composable
fun RetryIcon(color: Color = AatoColors.SubInk, size: Dp = 16.dp, modifier: Modifier = Modifier) {
    AatoGlyph(color, size, modifier) {
        arc(4.4f, 4.4f, 15.2f, 15.2f, startAngle = -140f, sweepAngle = 295f)
        path {
            m(5.6f, 5.2f)
            l(5.4f, 9.6f)
            l(9.8f, 9.4f)
        }
    }
}

@Composable
fun ShareIcon(color: Color = AatoColors.SubInk, size: Dp = 16.dp, modifier: Modifier = Modifier) {
    AatoGlyph(color, size, modifier) {
        line(12f, 14.5f, 12f, 4.2f)
        path {
            m(8.2f, 7.8f)
            l(12f, 4f)
            l(15.8f, 7.8f)
        }
        path {
            m(8f, 10.5f)
            l(6.2f, 10.5f)
            q(4.5f, 10.5f, 4.5f, 12.2f)
            l(4.5f, 18.2f)
            q(4.5f, 19.8f, 6.2f, 19.8f)
            l(17.8f, 19.8f)
            q(19.5f, 19.8f, 19.5f, 18.2f)
            l(19.5f, 12.2f)
            q(19.5f, 10.5f, 17.8f, 10.5f)
            l(16f, 10.5f)
        }
    }
}

@Composable
fun ClockIcon(color: Color = AatoColors.SubInk, size: Dp = 16.dp, modifier: Modifier = Modifier) {
    AatoGlyph(color, size, modifier) {
        circle(12f, 12f, 8.2f)
        path {
            m(12f, 7.4f)
            l(12f, 12.2f)
            l(15.4f, 14.2f)
        }
    }
}

@Composable
fun BoltIcon(color: Color = AatoColors.SubInk, size: Dp = 16.dp, modifier: Modifier = Modifier) {
    AatoGlyph(color, size, modifier) {
        path {
            m(13.2f, 3.2f)
            l(5.8f, 13.2f)
            l(11.6f, 13.2f)
            l(10.8f, 20.8f)
            l(18.2f, 10.8f)
            l(12.4f, 10.8f)
            close()
        }
    }
}

@Composable
fun KeyIcon(color: Color = AatoColors.SubInk, size: Dp = 18.dp, modifier: Modifier = Modifier) {
    AatoGlyph(color, size, modifier) {
        circle(7.8f, 12f, 3.8f)
        line(11.6f, 12f, 20.4f, 12f)
        line(16.8f, 12f, 16.8f, 15.2f)
        line(19.8f, 12f, 19.8f, 14.8f)
    }
}

@Composable
fun ExpandIcon(color: Color = AatoColors.SubInk, size: Dp = 16.dp, modifier: Modifier = Modifier) {
    AatoGlyph(color, size, modifier) {
        path {
            m(14.5f, 4.5f)
            l(19.5f, 4.5f)
            l(19.5f, 9.5f)
        }
        line(19.2f, 4.8f, 13.8f, 10.2f)
        path {
            m(9.5f, 19.5f)
            l(4.5f, 19.5f)
            l(4.5f, 14.5f)
        }
        line(4.8f, 19.2f, 10.2f, 13.8f)
    }
}

@Composable
fun MoreIcon(color: Color = AatoColors.SubInk, size: Dp = 18.dp, modifier: Modifier = Modifier) {
    AatoGlyph(color, size, modifier) {
        circle(5.5f, 12f, 1.45f, fill = true)
        circle(12f, 12f, 1.45f, fill = true)
        circle(18.5f, 12f, 1.45f, fill = true)
    }
}

@Composable
fun SendIcon(color: Color = AatoColors.OnPrimary, size: Dp = 18.dp, modifier: Modifier = Modifier) {
    AatoGlyph(color, size, modifier) {
        path {
            m(20.2f, 4.2f)
            l(3.8f, 10.4f)
            l(10.6f, 13.4f)
            l(13.6f, 20.2f)
            close()
        }
        line(10.6f, 13.4f, 20f, 4.4f)
    }
}

@Composable
fun SparkIcon(color: Color = AatoColors.SubInk, size: Dp = 16.dp, modifier: Modifier = Modifier) {
    AatoGlyph(color, size, modifier) {
        path {
            m(12f, 3.2f)
            q(12.6f, 11.4f, 20.8f, 12f)
            q(12.6f, 12.6f, 12f, 20.8f)
            q(11.4f, 12.6f, 3.2f, 12f)
            q(11.4f, 11.4f, 12f, 3.2f)
            close()
        }
    }
}

@Composable
fun SunIcon(color: Color = AatoColors.SubInk, size: Dp = 18.dp, modifier: Modifier = Modifier) {
    AatoGlyph(color, size, modifier) {
        circle(12f, 12f, 4.1f)
        line(12f, 3.2f, 12f, 5.2f)
        line(12f, 18.8f, 12f, 20.8f)
        line(3.2f, 12f, 5.2f, 12f)
        line(18.8f, 12f, 20.8f, 12f)
        line(5.8f, 5.8f, 7.2f, 7.2f)
        line(16.8f, 16.8f, 18.2f, 18.2f)
        line(18.2f, 5.8f, 16.8f, 7.2f)
        line(7.2f, 16.8f, 5.8f, 18.2f)
    }
}

@Composable
fun MoonIcon(color: Color = AatoColors.SubInk, size: Dp = 18.dp, modifier: Modifier = Modifier) {
    AatoGlyph(color, size, modifier) {
        path {
            m(19.6f, 14.2f)
            c(18.2f, 17.4f, 15f, 19.6f, 11.4f, 19.6f)
            c(6.5f, 19.6f, 3.8f, 15.8f, 4.4f, 11f)
            c(4.9f, 7.2f, 7.8f, 4.6f, 11.2f, 4.2f)
            c(9.2f, 7.2f, 9.8f, 11.4f, 12.8f, 13.6f)
            c(14.8f, 15f, 17.4f, 15.1f, 19.6f, 14.2f)
            close()
        }
    }
}

@Composable
fun PaletteIcon(color: Color = AatoColors.SubInk, size: Dp = 18.dp, modifier: Modifier = Modifier) {
    AatoGlyph(color, size, modifier) {
        path {
            m(12f, 3.6f)
            c(7.3f, 3.6f, 3.6f, 7.3f, 3.6f, 12f)
            c(3.6f, 16.7f, 7.3f, 20.4f, 12f, 20.4f)
            c(13.8f, 20.4f, 14.8f, 19.2f, 14.8f, 17.9f)
            c(14.8f, 16.9f, 14.2f, 16.3f, 14.2f, 15.6f)
            c(14.2f, 14.8f, 14.9f, 14.2f, 15.8f, 14.2f)
            l(17.4f, 14.2f)
            c(19.2f, 14.2f, 20.4f, 12.9f, 20.4f, 11.2f)
            c(20.4f, 6.8f, 16.8f, 3.6f, 12f, 3.6f)
            close()
        }
        circle(8.2f, 10.6f, 1.15f, fill = true)
        circle(11.4f, 7.8f, 1.15f, fill = true)
        circle(15.4f, 8.8f, 1.15f, fill = true)
        circle(8.8f, 15.0f, 1.15f, fill = true)
    }
}

@Composable
fun BrainIcon(color: Color = AatoColors.SubInk, size: Dp = 18.dp, modifier: Modifier = Modifier) {
    AatoGlyph(color, size, modifier) {
        // Spacious architectural two-hemisphere brain with clean breathing room at 18dp
        line(12f, 5.2f, 12f, 18.8f)
        // Left hemisphere
        path {
            m(12f, 6.2f)
            c(11.4f, 4.0f, 8.6f, 3.6f, 7.2f, 5.4f)
            c(5.0f, 5.6f, 3.6f, 7.6f, 4.2f, 9.8f)
            c(3.0f, 11.2f, 3.3f, 13.8f, 5.0f, 14.8f)
            c(4.8f, 17.2f, 6.8f, 19.2f, 9.2f, 19.0f)
            c(10.5f, 19.0f, 11.6f, 18.2f, 12f, 17.0f)
        }
        // Right hemisphere
        path {
            m(12f, 6.2f)
            c(12.6f, 4.0f, 15.4f, 3.6f, 16.8f, 5.4f)
            c(19.0f, 5.6f, 20.4f, 7.6f, 19.8f, 9.8f)
            c(21.0f, 11.2f, 20.7f, 13.8f, 19.0f, 14.8f)
            c(19.2f, 17.2f, 17.2f, 19.2f, 14.8f, 19.0f)
            c(13.5f, 19.0f, 12.4f, 18.2f, 12f, 17.0f)
        }
        // Subtle inner cortex folds
        path {
            m(7.6f, 9.6f)
            q(9.2f, 10.2f, 9.4f, 12.0f)
        }
        path {
            m(16.4f, 9.6f)
            q(14.8f, 10.2f, 14.6f, 12.0f)
        }
    }
}

/**
 * Backward-compatible rich Markdown body text delegating to the full block-level `AatoMarkdown` engine.
 */
@Composable
fun RichBodyText(
    text: String,
    color: Color = AatoColors.Ink,
    fontSizeSp: Float = 15.5f,
    lineHeightSp: Float = 24f,
    modifier: Modifier = Modifier,
    streaming: Boolean = false,
) {
    AatoMarkdown(
        text = text,
        color = color,
        fontSize = fontSizeSp.sp,
        lineHeight = lineHeightSp.sp,
        streaming = streaming,
        modifier = modifier,
    )
}
