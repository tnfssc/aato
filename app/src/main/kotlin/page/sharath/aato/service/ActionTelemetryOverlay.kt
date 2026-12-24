package page.sharath.aato.service

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.PathInterpolator
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Lightweight, 100% `FLAG_WINDOW_IS_OBSCURED`-safe visual hands overlay.
 *
 * Uses a single non-touchable, non-focusable full-screen `TYPE_ACCESSIBILITY_OVERLAY` view that
 * attaches briefly only for the duration of a tap/long-press/swipe animation and auto-detaches
 * immediately on completion. Respects `Settings.Global.ANIMATOR_DURATION_SCALE` and supports
 * synchronous [cancelImmediate] for zero-occlusion action windows.
 */
class ActionTelemetryOverlay(
    private val context: Context,
    private val wm: WindowManager,
) {
    private val ui = Handler(Looper.getMainLooper())
    private val dp = context.resources.displayMetrics.density
    private val expoOut = PathInterpolator(0.22f, 1f, 0.36f, 1f)

    private var overlayView: TelemetryCanvasView? = null
    private var activeAnim: ValueAnimator? = null
    private var animGen: Int = 0

    fun showTap(x: Float, y: Float, longPress: Boolean = false) {
        if (!isAnimationsEnabled()) return
        runOnMain {
            val view = ensureAttached() ?: return@runOnMain
            activeAnim?.cancel()
            val gen = ++animGen
            view.configureTap(x, y, longPress)
            activeAnim = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = if (longPress) 480L else 420L
                interpolator = expoOut
                addUpdateListener { anim ->
                    view.progress = anim.animatedValue as Float
                    view.invalidate()
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        if (animGen == gen) {
                            activeAnim = null
                            detachImmediateOnMain()
                        }
                    }
                })
                start()
            }
        }
    }

    fun showSwipe(x1: Float, y1: Float, x2: Float, y2: Float) {
        if (!isAnimationsEnabled()) return
        if (hypot((x2 - x1).toDouble(), (y2 - y1).toDouble()) < 4.0 * dp) {
            showTap(x1, y1, longPress = false)
            return
        }
        runOnMain {
            val view = ensureAttached() ?: return@runOnMain
            activeAnim?.cancel()
            val gen = ++animGen
            view.configureSwipe(x1, y1, x2, y2)
            activeAnim = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 480L
                interpolator = expoOut
                addUpdateListener { anim ->
                    view.progress = anim.animatedValue as Float
                    view.invalidate()
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        if (animGen == gen) {
                            activeAnim = null
                            detachImmediateOnMain()
                        }
                    }
                })
                start()
            }
        }
    }

    /** Synchronously removes the telemetry view if attached. Safe to call from any thread. */
    fun cancelImmediate() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            cancelImmediateOnMain()
        } else {
            ui.postAtFrontOfQueue { cancelImmediateOnMain() }
        }
    }

    private fun cancelImmediateOnMain() {
        animGen++
        activeAnim?.cancel()
        activeAnim = null
        detachImmediateOnMain()
    }

    private fun ensureAttached(): TelemetryCanvasView? {
        overlayView?.let { existing ->
            if (existing.isAttachedToWindow) return existing
            overlayView = null
        }
        val view = TelemetryCanvasView(context, dp)
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        return runCatching {
            wm.addView(view, lp)
            overlayView = view
            view
        }.getOrNull()
    }

    private fun detachImmediateOnMain() {
        val v = overlayView ?: return
        overlayView = null
        if (v.isAttachedToWindow) {
            runCatching { wm.removeViewImmediate(v) }
        }
    }

    private fun isAnimationsEnabled(): Boolean {
        val scale = runCatching {
            Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        }.getOrDefault(1f)
        return scale > 0f
    }

    private inline fun runOnMain(crossinline block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            ui.post { block() }
        }
    }

    /** Zero-allocation hardware-accelerated Canvas renderer for tap, long-press, and swipe telemetry. */
    private class TelemetryCanvasView(
        context: Context,
        private val dp: Float,
    ) : View(context) {
        private enum class Mode { NONE, TAP, LONG_PRESS, SWIPE }

        private var mode: Mode = Mode.NONE
        private var x1: Float = 0f
        private var y1: Float = 0f
        private var x2: Float = 0f
        private var y2: Float = 0f
        private var dirX: Float = 1f
        private var dirY: Float = 0f
        private var perpX: Float = 0f
        private var perpY: Float = 1f
        private var angleRad: Double = 0.0

        var progress: Float = 0f

        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
        }
        private val innerRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val coreStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val trailPath = Path()
        private val arrowPath = Path()

        fun configureTap(x: Float, y: Float, longPress: Boolean) {
            mode = if (longPress) Mode.LONG_PRESS else Mode.TAP
            x1 = x
            y1 = y
            progress = 0f
            invalidate()
        }

        fun configureSwipe(sx: Float, sy: Float, ex: Float, ey: Float) {
            mode = Mode.SWIPE
            x1 = sx
            y1 = sy
            x2 = ex
            y2 = ey
            val dx = ex - sx
            val dy = ey - sy
            val len = hypot(dx.toDouble(), dy.toDouble()).toFloat().coerceAtLeast(1f)
            dirX = dx / len
            dirY = dy / len
            perpX = -dirY
            perpY = dirX
            angleRad = atan2(dy.toDouble(), dx.toDouble())
            progress = 0f
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val t = progress.coerceIn(0f, 1f)
            when (mode) {
                Mode.NONE -> return
                Mode.TAP -> drawTap(canvas, t)
                Mode.LONG_PRESS -> drawLongPress(canvas, t)
                Mode.SWIPE -> drawSwipe(canvas, t)
            }
        }

        private fun drawTap(canvas: Canvas, t: Float) {
            val radius = (10f + 28f * t) * dp
            val ringAlpha = ((1f - t) * 0.85f * 255f).toInt().coerceIn(0, 255)
            val fillAlpha = ((1f - t) * (1f - t) * 0.14f * 255f).toInt().coerceIn(0, 255)

            fillPaint.color = Color.argb(fillAlpha, 52, 211, 153)
            canvas.drawCircle(x1, y1, radius, fillPaint)

            ringPaint.color = Color.argb(ringAlpha, 52, 211, 153)
            ringPaint.strokeWidth = (2.2f - 1.0f * t).coerceAtLeast(0.8f) * dp
            canvas.drawCircle(x1, y1, radius, ringPaint)

            val dotT = (t * 1.45f).coerceIn(0f, 1f)
            val dotAlpha = ((1f - dotT) * 0.95f * 255f).toInt().coerceIn(0, 255)
            if (dotAlpha > 0) {
                val dotR = (4.6f - 1.6f * dotT) * dp
                dotPaint.color = Color.argb(dotAlpha, 52, 211, 153)
                canvas.drawCircle(x1, y1, dotR, dotPaint)
            }
        }

        private fun drawLongPress(canvas: Canvas, t: Float) {
            // Outer concentric Amber ring
            val outerR = (10f + 34f * t) * dp
            val outerAlpha = ((1f - t) * 0.85f * 255f).toInt().coerceIn(0, 255)
            val fillAlpha = ((1f - t) * (1f - t) * 0.16f * 255f).toInt().coerceIn(0, 255)

            fillPaint.color = Color.argb(fillAlpha, 251, 191, 36)
            canvas.drawCircle(x1, y1, outerR, fillPaint)

            ringPaint.color = Color.argb(outerAlpha, 251, 191, 36)
            ringPaint.strokeWidth = (2.2f - 0.9f * t).coerceAtLeast(0.9f) * dp
            canvas.drawCircle(x1, y1, outerR, ringPaint)

            // Delayed second concentric Amber pulse
            val t2 = ((t - 0.16f) / 0.84f).coerceIn(0f, 1f)
            if (t2 > 0f) {
                val innerR = (8f + 22f * t2) * dp
                val innerAlpha = ((1f - t2) * 0.78f * 255f).toInt().coerceIn(0, 255)
                innerRingPaint.color = Color.argb(innerAlpha, 251, 191, 36)
                innerRingPaint.strokeWidth = 1.6f * dp
                canvas.drawCircle(x1, y1, innerR, innerRingPaint)
            }

            // Inner crisp Amber core
            val dotT = (t * 1.25f).coerceIn(0f, 1f)
            val dotAlpha = ((1f - dotT) * 0.96f * 255f).toInt().coerceIn(0, 255)
            if (dotAlpha > 0) {
                val dotR = (5.2f - 1.4f * dotT) * dp
                dotPaint.color = Color.argb(dotAlpha, 251, 191, 36)
                canvas.drawCircle(x1, y1, dotR, dotPaint)
            }
        }

        private fun drawSwipe(canvas: Canvas, t: Float) {
            val headFrac = (t / 0.72f).coerceIn(0f, 1f)
            val tailFrac = ((t - 0.18f) / 0.82f).coerceIn(0f, 1f)
            val fadeOut = if (t < 0.68f) 1f else (1f - ((t - 0.68f) / 0.32f)).coerceIn(0f, 1f)

            // Subtle origin anchor ring
            val originFade = (1f - (t / 0.42f)).coerceIn(0f, 1f)
            if (originFade > 0f) {
                ringPaint.color = Color.argb((originFade * 0.50f * 255f).toInt(), 52, 211, 153)
                ringPaint.strokeWidth = 1.4f * dp
                canvas.drawCircle(x1, y1, (6f + 8f * (1f - originFade)) * dp, ringPaint)
            }

            val hx = x1 + (x2 - x1) * headFrac
            val hy = y1 + (y2 - y1) * headFrac
            val tx = x1 + (x2 - x1) * tailFrac
            val ty = y1 + (y2 - y1) * tailFrac

            val halfHeadWidth = 4.0f * dp * fadeOut
            val trailAlpha = (fadeOut * 0.42f * 255f).toInt().coerceIn(0, 255)
            if (trailAlpha > 0 && hypot((hx - tx).toDouble(), (hy - ty).toDouble()) > 1.5) {
                // Tapered comet polygon from tail (width 0) to head (width 2 * halfHeadWidth)
                trailPath.reset()
                trailPath.moveTo(tx, ty)
                trailPath.lineTo(hx + perpX * halfHeadWidth, hy + perpY * halfHeadWidth)
                trailPath.lineTo(hx - perpX * halfHeadWidth, hy - perpY * halfHeadWidth)
                trailPath.close()
                fillPaint.color = Color.argb(trailAlpha, 52, 211, 153)
                canvas.drawPath(trailPath, fillPaint)

                // Crisp central spine highlight
                coreStrokePaint.color = Color.argb((fadeOut * 0.82f * 255f).toInt(), 52, 211, 153)
                coreStrokePaint.strokeWidth = 1.8f * dp
                canvas.drawLine(tx, ty, hx, hy, coreStrokePaint)
            }

            // Head luminous dot + directional chevron arrowhead
            val headAlpha = (fadeOut * 0.94f * 255f).toInt().coerceIn(0, 255)
            if (headAlpha > 0) {
                dotPaint.color = Color.argb(headAlpha, 52, 211, 153)
                canvas.drawCircle(hx, hy, 3.6f * dp, dotPaint)

                val wingLen = 9.5f * dp
                val wingSpread = Math.toRadians(142.0)
                val lx = hx + (cos(angleRad + wingSpread) * wingLen).toFloat()
                val ly = hy + (sin(angleRad + wingSpread) * wingLen).toFloat()
                val rx = hx + (cos(angleRad - wingSpread) * wingLen).toFloat()
                val ry = hy + (sin(angleRad - wingSpread) * wingLen).toFloat()

                arrowPath.reset()
                arrowPath.moveTo(lx, ly)
                arrowPath.lineTo(hx, hy)
                arrowPath.lineTo(rx, ry)

                coreStrokePaint.color = Color.argb(headAlpha, 52, 211, 153)
                coreStrokePaint.strokeWidth = 2.1f * dp
                canvas.drawPath(arrowPath, coreStrokePaint)
            }
        }
    }
}
