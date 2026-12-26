package page.sharath.aato.core

import kotlin.math.hypot

/**
 * Pure-JVM live target snapping for slightly off-target coordinate taps and drifted `@eN` refs.
 *
 * Strictly excludes pure scrollable-only containers (e.g. RecyclerView/ScrollView) and full-screen
 * backdrops so off-target clicks snap onto real nearby buttons, switches, or text fields.
 */
object LiveTargetResolver {
    const val DEFAULT_MAX_SNAP_DISTANCE_NORM = 85.0
    private const val LAYER_BIAS_NORM = 20.0

    enum class SnapStrategy {
        EXACT_HIT,
        NEAREST_INTERACTIVE,
        STABLE_UID,
        VIEW_ID_AND_LABEL,
        EXACT_LABEL,
    }

    data class SnappedTarget(
        val element: SurfaceDriver.ElementInfo,
        val strategy: SnapStrategy,
        val pixelCenterX: Int,
        val pixelCenterY: Int,
        val distanceNorm: Double,
    )

    /**
     * Resolves a normalized `0..1000` coordinate tap against live elements.
     * Returns `null` when no actionable control lies within [maxSnapDistanceNorm], allowing
     * raw canvas/game coordinate taps to pass through unchanged.
     */
    fun snapCoordinate(
        normX: Int,
        normY: Int,
        elements: List<SurfaceDriver.ElementInfo>,
        screenWidth: Int,
        screenHeight: Int,
        maxSnapDistanceNorm: Double = DEFAULT_MAX_SNAP_DISTANCE_NORM,
    ): SnappedTarget? {
        if (normX !in 0..1000 || normY !in 0..1000 || elements.isEmpty()) return null
        val sw = screenWidth.coerceAtLeast(1)
        val sh = screenHeight.coerceAtLeast(1)

        val actionable = elements.filter { el ->
            val isTapActionable = el.clickable || el.editable || el.checkable
            if (!isTapActionable) return@filter false
            // Never snap to a full-screen container backdrop.
            val giantBackdrop = el.bounds.width > sw * 0.90 && el.bounds.height > sh * 0.80
            !giantBackdrop && el.bounds.width >= 4 && el.bounds.height >= 4
        }
        if (actionable.isEmpty()) return null

        val maxLayer = actionable.maxOf { it.windowLayer }

        data class Scored(
            val el: SurfaceDriver.ElementInfo,
            val edgeDist: Double,
            val centerDist: Double,
            val areaNorm: Double,
            val rankScore: Double,
        )

        fun scorePool(pool: List<SurfaceDriver.ElementInfo>): List<Scored> = pool.mapNotNull { el ->
            val l = (el.bounds.left * 1000.0) / sw
            val t = (el.bounds.top * 1000.0) / sh
            val r = (el.bounds.right * 1000.0) / sw
            val b = (el.bounds.bottom * 1000.0) / sh
            val edgeDist = pointToRectDistance(normX.toDouble(), normY.toDouble(), l, t, r, b)
            if (edgeDist > maxSnapDistanceNorm) return@mapNotNull null

            val cx = (l + r) / 2.0
            val cy = (t + b) / 2.0
            val centerDist = hypot(normX.toDouble() - cx, normY.toDouble() - cy)
            val areaNorm = ((r - l) * (b - t)).coerceAtLeast(1.0)
            val layerPenalty = (maxLayer - el.windowLayer).coerceAtLeast(0) * LAYER_BIAS_NORM
            Scored(
                el = el,
                edgeDist = edgeDist,
                centerDist = centerDist,
                areaNorm = areaNorm,
                rankScore = edgeDist + layerPenalty,
            )
        }

        // Check exact hits across ALL actionable controls (including disabled ones) first so a direct tap
        // on a disabled button never snaps sideways onto an adjacent enabled sibling button.
        val allExactHits = scorePool(actionable).filter { it.edgeDist == 0.0 }
        if (allExactHits.isNotEmpty()) {
            val winner = allExactHits.minWith(
                compareByDescending<Scored> { it.el.windowLayer }
                    .thenBy { it.areaNorm }
                    .thenBy { it.centerDist },
            )
            return SnappedTarget(
                element = winner.el,
                strategy = SnapStrategy.EXACT_HIT,
                pixelCenterX = winner.el.bounds.centerX.coerceIn(2, (sw - 2).coerceAtLeast(2)),
                pixelCenterY = winner.el.bounds.centerY.coerceIn(2, (sh - 2).coerceAtLeast(2)),
                distanceNorm = 0.0,
            )
        }

        // For genuinely off-target taps, prefer enabled controls within snap radius.
        val preferredPool = actionable.filter { it.enabled }.ifEmpty { actionable }
        val scored = scorePool(preferredPool)
        if (scored.isEmpty()) return null

        val winner = scored.minWith(
            compareBy<Scored> { it.rankScore }
                .thenBy { it.centerDist }
                .thenBy { it.areaNorm },
        )

        return SnappedTarget(
            element = winner.el,
            strategy = SnapStrategy.NEAREST_INTERACTIVE,
            pixelCenterX = winner.el.bounds.centerX.coerceIn(2, (sw - 2).coerceAtLeast(2)),
            pixelCenterY = winner.el.bounds.centerY.coerceIn(2, (sh - 2).coerceAtLeast(2)),
            distanceNorm = winner.edgeDist,
        )
    }

    /**
     * Recovers a drifted `@eN` ref against live elements using stable structural identity
     * (`stableUid` -> `viewId + label` -> unique exact `label`).
     * Requires unique matches (or tight proximity to [expectedBounds]) so repeated list buttons
     * like Row 4 "Delete" can never hijack Row 1 "Delete".
     */
    fun resolveDriftedRef(
        expectedUid: String,
        expectedViewId: String,
        expectedLabel: String,
        liveElements: List<SurfaceDriver.ElementInfo>,
        screenWidth: Int,
        screenHeight: Int,
        expectedBounds: SurfaceDriver.Bounds? = null,
    ): SnappedTarget? {
        if (liveElements.isEmpty()) return null
        val sw = screenWidth.coerceAtLeast(1)
        val sh = screenHeight.coerceAtLeast(1)
        val cleanId = expectedViewId.substringAfterLast('/').trim()
        val cleanLabel = expectedLabel.trim()
        if (cleanId.isEmpty() && cleanLabel.isEmpty()) return null

        val ordered = liveElements.sortedWith(
            compareByDescending<SurfaceDriver.ElementInfo> { it.windowLayer }
                .thenByDescending { it.clickable || it.editable || it.checkable }
                .thenByDescending { it.enabled },
        )

        fun pickUnambiguous(candidates: List<SurfaceDriver.ElementInfo>, strategy: SnapStrategy): SnappedTarget? {
            if (candidates.isEmpty()) return null
            val chosen = when {
                candidates.size == 1 -> candidates.first()
                expectedBounds != null -> {
                    val expNx = (expectedBounds.centerX * 1000.0) / sw
                    val expNy = (expectedBounds.centerY * 1000.0) / sh
                    val byDist = candidates.map { el ->
                        val nx = (el.bounds.centerX * 1000.0) / sw
                        val ny = (el.bounds.centerY * 1000.0) / sh
                        el to hypot(nx - expNx, ny - expNy)
                    }.sortedBy { it.second }
                    val best = byDist.first()
                    val second = byDist.getOrNull(1)
                    // Accept ambiguous match only if strictly within tight 100-norm drift radius and clearly closer than runner-up.
                    if (best.second <= 100.0 && (second == null || second.second - best.second >= 40.0)) {
                        best.first
                    } else {
                        null
                    }
                }
                else -> null
            } ?: return null
            return SnappedTarget(
                element = chosen,
                strategy = strategy,
                pixelCenterX = chosen.bounds.centerX.coerceIn(2, (sw - 2).coerceAtLeast(2)),
                pixelCenterY = chosen.bounds.centerY.coerceIn(2, (sh - 2).coerceAtLeast(2)),
                distanceNorm = 0.0,
            )
        }

        if (expectedUid.isNotBlank()) {
            pickUnambiguous(ordered.filter { it.stableUid == expectedUid }, SnapStrategy.STABLE_UID)?.let { return it }
        }

        if (cleanId.isNotEmpty() && cleanLabel.isNotEmpty()) {
            val idAndLabel = ordered.filter { el ->
                el.viewId.substringAfterLast('/').equals(cleanId, ignoreCase = true) &&
                    matchesLabel(el, cleanLabel)
            }
            pickUnambiguous(idAndLabel, SnapStrategy.VIEW_ID_AND_LABEL)?.let { return it }
        }

        if (cleanLabel.isNotEmpty()) {
            pickUnambiguous(ordered.filter { matchesLabel(it, cleanLabel) }, SnapStrategy.EXACT_LABEL)?.let { return it }
        }

        return null
    }

    private fun matchesLabel(el: SurfaceDriver.ElementInfo, query: String): Boolean =
        el.text.equals(query, ignoreCase = true) ||
            el.contentDesc.equals(query, ignoreCase = true) ||
            el.text.split(" · ").any { it.trim().equals(query, ignoreCase = true) }

    private fun pointToRectDistance(px: Double, py: Double, l: Double, t: Double, r: Double, b: Double): Double {
        val dx = when {
            px < l -> l - px
            px > r -> px - r
            else -> 0.0
        }
        val dy = when {
            py < t -> t - py
            py > b -> py - b
            else -> 0.0
        }
        return hypot(dx, dy)
    }
}
