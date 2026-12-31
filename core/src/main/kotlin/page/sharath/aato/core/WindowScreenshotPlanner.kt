package page.sharath.aato.core

object WindowScreenshotPlanner {
    const val DEFAULT_MIN_COVERAGE_RATIO = 0.85

    enum class WindowType {
        APPLICATION,
        SYSTEM,
        INPUT_METHOD,
        ACCESSIBILITY_OVERLAY,
        SPLIT_SCREEN_DIVIDER,
        OTHER,
    }

    data class RectI(
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
    ) {
        val width: Int get() = (right - left).coerceAtLeast(0)
        val height: Int get() = (bottom - top).coerceAtLeast(0)
        val isEmpty: Boolean get() = width <= 0 || height <= 0

        fun intersect(other: RectI): RectI =
            RectI(
                left = maxOf(left, other.left),
                top = maxOf(top, other.top),
                right = minOf(right, other.right),
                bottom = minOf(bottom, other.bottom),
            )
    }

    data class RectFData(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float,
    )

    data class WindowSpec(
        val id: Int,
        val type: WindowType,
        val layer: Int,
        val displayId: Int,
        val bounds: RectI,
        val packageName: String,
    )

    sealed class ScreenshotPlan {
        data class UseWindowComposite(
            val windows: List<WindowSpec>,
            val coverageRatio: Double,
            val targetWidth: Int,
            val targetHeight: Int,
        ) : ScreenshotPlan()

        data class FallbackToDisplay(
            val reason: String,
            val coverageRatio: Double,
        ) : ScreenshotPlan()
    }

    fun computeUnionArea(rects: List<RectI>, clip: RectI): Long {
        if (rects.isEmpty() || clip.isEmpty) return 0L
        val clipped = ArrayList<RectI>(rects.size)
        for (rect in rects) {
            val c = rect.intersect(clip)
            if (!c.isEmpty) clipped.add(c)
        }
        if (clipped.isEmpty()) return 0L

        val xs = ArrayList<Int>(clipped.size * 2)
        for (r in clipped) {
            xs.add(r.left)
            xs.add(r.right)
        }
        xs.sort()
        val uniqueXs = ArrayList<Int>(xs.size)
        for (x in xs) {
            if (uniqueXs.isEmpty() || uniqueXs[uniqueXs.size - 1] != x) {
                uniqueXs.add(x)
            }
        }

        var totalArea = 0L
        val yIntervals = ArrayList<Long>(clipped.size)
        for (i in 0 until uniqueXs.size - 1) {
            val x0 = uniqueXs[i]
            val x1 = uniqueXs[i + 1]
            val dx = (x1 - x0).toLong()
            if (dx <= 0L) continue

            yIntervals.clear()
            for (r in clipped) {
                if (r.left <= x0 && r.right >= x1) {
                    val packed = (r.top.toLong() shl 32) or (r.bottom.toLong() and 0xFFFFFFFFL)
                    yIntervals.add(packed)
                }
            }
            if (yIntervals.isEmpty()) continue
            yIntervals.sort()

            var mergedY = 0L
            var curTop = (yIntervals[0] shr 32).toInt()
            var curBottom = yIntervals[0].toInt()
            for (j in 1 until yIntervals.size) {
                val top = (yIntervals[j] shr 32).toInt()
                val bottom = yIntervals[j].toInt()
                if (top <= curBottom) {
                    if (bottom > curBottom) curBottom = bottom
                } else {
                    mergedY += (curBottom - curTop).toLong()
                    curTop = top
                    curBottom = bottom
                }
            }
            mergedY += (curBottom - curTop).toLong()
            totalArea += dx * mergedY
        }
        return totalArea
    }

    fun plan(
        windows: List<WindowSpec>,
        displayWidth: Int,
        displayHeight: Int,
        targetDisplayId: Int,
        maxWidth: Int,
        minCoverageRatio: Double = DEFAULT_MIN_COVERAGE_RATIO,
    ): ScreenshotPlan {
        if (displayWidth <= 0 || displayHeight <= 0 || maxWidth <= 0) {
            return ScreenshotPlan.FallbackToDisplay("invalid_display_bounds", 0.0)
        }
        val displayRect = RectI(0, 0, displayWidth, displayHeight)
        val eligible = windows
            .filter { spec ->
                spec.displayId == targetDisplayId &&
                    spec.type != WindowType.ACCESSIBILITY_OVERLAY &&
                    spec.type != WindowType.SPLIT_SCREEN_DIVIDER &&
                    !spec.bounds.intersect(displayRect).isEmpty
            }
            .sortedWith(compareBy<WindowSpec>({ it.layer }, { it.id }))

        if (eligible.isEmpty()) {
            return ScreenshotPlan.FallbackToDisplay("no_eligible_windows", 0.0)
        }

        val displayArea = displayWidth.toLong() * displayHeight.toLong()
        val unionArea = computeUnionArea(eligible.map { it.bounds }, displayRect)
        val coverageRatio = unionArea.toDouble() / displayArea.toDouble()
        if (coverageRatio < minCoverageRatio) {
            return ScreenshotPlan.FallbackToDisplay("coverage_below_threshold", coverageRatio)
        }

        val targetWidth = if (displayWidth > maxWidth) maxWidth else displayWidth
        val targetHeight = if (displayWidth > maxWidth) {
            Math.round(displayHeight * (maxWidth.toFloat() / displayWidth.toFloat())).coerceAtLeast(1)
        } else {
            displayHeight
        }
        return ScreenshotPlan.UseWindowComposite(
            windows = eligible,
            coverageRatio = coverageRatio,
            targetWidth = targetWidth,
            targetHeight = targetHeight,
        )
    }

    fun computePlacement(
        window: WindowSpec,
        bufferWidth: Int,
        bufferHeight: Int,
        displayWidth: Int,
        displayHeight: Int,
    ): RectI {
        if (bufferWidth <= 0 || bufferHeight <= 0) return window.bounds
        val b = window.bounds
        if (bufferWidth == b.width && bufferHeight == b.height) {
            return b
        }
        if (bufferWidth == displayWidth && bufferHeight == displayHeight) {
            return RectI(0, 0, displayWidth, displayHeight)
        }
        if (window.type == WindowType.INPUT_METHOD && bufferHeight > b.height) {
            return if (bufferWidth == displayWidth && b.width < displayWidth) {
                RectI(0, displayHeight - bufferHeight, bufferWidth, displayHeight)
            } else {
                RectI(b.left, b.bottom - bufferHeight, b.left + bufferWidth, b.bottom)
            }
        }
        if (window.type == WindowType.APPLICATION && bufferWidth > b.width && bufferHeight > b.height) {
            val dx = (bufferWidth - b.width) / 2
            val dy = (bufferHeight - b.height) / 2
            return RectI(b.left - dx, b.top - dy, b.left - dx + bufferWidth, b.top - dy + bufferHeight)
        }
        return RectI(b.left, b.top, b.left + bufferWidth, b.top + bufferHeight)
    }

    fun isThinSystemBarChrome(
        window: WindowSpec,
        displayWidth: Int,
        displayHeight: Int,
    ): Boolean {
        val kind = when (window.type) {
            WindowType.SYSTEM -> ScreenTreePruner.WindowKind.SYSTEM
            WindowType.APPLICATION -> ScreenTreePruner.WindowKind.APPLICATION
            WindowType.INPUT_METHOD -> ScreenTreePruner.WindowKind.INPUT_METHOD
            WindowType.ACCESSIBILITY_OVERLAY -> ScreenTreePruner.WindowKind.ACCESSIBILITY_OVERLAY
            WindowType.SPLIT_SCREEN_DIVIDER -> ScreenTreePruner.WindowKind.SPLIT_SCREEN_DIVIDER
            WindowType.OTHER -> ScreenTreePruner.WindowKind.OTHER
        }
        val b = window.bounds
        return ScreenTreePruner.isThinSystemBarChrome(
            kind = kind,
            packageName = window.packageName,
            isFocused = false,
            bounds = SurfaceDriver.Bounds(b.left, b.top, b.right, b.bottom),
            screenWidth = displayWidth,
            screenHeight = displayHeight,
        )
    }

    fun mapToTargetRect(
        screenRect: RectI,
        displayWidth: Int,
        displayHeight: Int,
        targetWidth: Int,
        targetHeight: Int,
    ): RectFData {
        val sx = targetWidth.toFloat() / displayWidth.coerceAtLeast(1).toFloat()
        val sy = targetHeight.toFloat() / displayHeight.coerceAtLeast(1).toFloat()
        return RectFData(
            left = screenRect.left * sx,
            top = screenRect.top * sy,
            right = screenRect.right * sx,
            bottom = screenRect.bottom * sy,
        )
    }
}
