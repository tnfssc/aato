package page.sharath.aato.core

import java.util.Locale

/**
 * Pure-JVM multi-window screen tree pruner & clickable-card text collapser.
 *
 * Replaces raw 400-node DFS dumping with:
 * - Z-ordered multi-window selection (skipping IME/overlay/status-bar noise, keeping dialogs & popups on top)
 * - Cycle & depth safety guards
 * - Clickable-card child label merging (collapsing repeated nested TextViews into one concise element)
 * - Priority-budgeted pruning (96 interactive + 24 context) with top/bottom bar protection so bottom buttons are never starved
 */
object ScreenTreePruner {
    const val MAX_DEPTH = 128
    const val DEFAULT_MAX_INTERACTIVE = 96
    const val DEFAULT_MAX_CONTEXT = 24
    const val INCLUDE_ALL_CAP = 400
    const val NORMALIZED_SCALE = 1000

    private const val MAX_CARD_LABEL_SEGMENTS = 5
    private const val MAX_CARD_LABEL_CHARS = 140

    private val IME_PACKAGE_MARKERS = listOf(
        "inputmethod",
        "gboard",
        "swiftkey",
        "honeyboard",
        "latinime",
        "keyboard",
        "fleksy",
        "openboard",
    )

    private val IMPORTANT_CONTEXT_REGEX = Regex(
        "([\$€£₹¥]\\s?\\d|\\b(total|subtotal|error|warning|failed|confirm|allow|deny|otp|code|balance|price|due|status|connected|disconnected|battery|off|on)\\b)",
        RegexOption.IGNORE_CASE,
    )

    enum class WindowKind {
        APPLICATION,
        SYSTEM,
        INPUT_METHOD,
        ACCESSIBILITY_OVERLAY,
        SPLIT_SCREEN_DIVIDER,
        OTHER,
    }

    data class RawScreenNode(
        val identityHash: Long,
        val className: String,
        val text: String = "",
        val contentDesc: String = "",
        val hint: String = "",
        val stateDesc: String = "",
        val viewId: String = "",
        val packageName: String = "",
        val bounds: SurfaceDriver.Bounds,
        val clickable: Boolean = false,
        val editable: Boolean = false,
        val scrollable: Boolean = false,
        val checkable: Boolean = false,
        val checked: Boolean = false,
        val enabled: Boolean = true,
        val focused: Boolean = false,
        val visibleToUser: Boolean = true,
        val password: Boolean = false,
        val sensitive: Boolean = false,
        val scrollAxes: String = "",
        val children: List<RawScreenNode> = emptyList(),
    )

    data class RawWindow(
        val windowId: Int,
        val packageName: String,
        val kind: WindowKind,
        val layer: Int,
        val isActive: Boolean = false,
        val isFocused: Boolean = false,
        val bounds: SurfaceDriver.Bounds = SurfaceDriver.Bounds(0, 0, 1080, 2400),
        val root: RawScreenNode?,
    )

    data class PrunedElement(
        val element: SurfaceDriver.ElementInfo,
        val sourceIdentityHash: Long,
        val sourcePackage: String,
        val priorityScore: Int,
    )

    data class PruneStats(
        val rawNodesVisited: Int,
        val keptInteractive: Int,
        val keptContext: Int,
        val collapsedCardChildren: Int,
        val droppedCycles: Int,
        val droppedMaxDepth: Int,
        val droppedByBudget: Int,
        val imeWindowSkipped: Boolean,
    )

    data class PruneResult(
        val elements: List<PrunedElement>,
        val stats: PruneStats,
        val hasHigherLayerPopup: Boolean,
        val highestNonImeLayer: Int,
        val topWindowPackage: String,
    )

    private data class Candidate(
        val identityHash: Long,
        val packageName: String,
        val className: String,
        val text: String,
        val contentDesc: String,
        val hint: String,
        val stateDesc: String,
        val viewId: String,
        val bounds: SurfaceDriver.Bounds,
        val clickable: Boolean,
        val editable: Boolean,
        val scrollable: Boolean,
        val checkable: Boolean,
        val checked: Boolean,
        val enabled: Boolean,
        val focused: Boolean,
        val password: Boolean,
        val sensitive: Boolean,
        val scrollAxes: String,
        val windowLayer: Int,
        val windowKind: WindowKind,
        val isInteractive: Boolean,
        val score: Int,
    )

    fun prune(
        windows: List<RawWindow>,
        screenWidth: Int,
        screenHeight: Int,
        includeAll: Boolean = false,
        maxInteractive: Int = DEFAULT_MAX_INTERACTIVE,
        maxContext: Int = DEFAULT_MAX_CONTEXT,
    ): PruneResult {
        val sw = screenWidth.coerceAtLeast(1)
        val sh = screenHeight.coerceAtLeast(1)

        var imeSkipped = false
        val survivingWindows = mutableListOf<RawWindow>()
        for (win in windows) {
            if (win.kind == WindowKind.ACCESSIBILITY_OVERLAY || win.kind == WindowKind.SPLIT_SCREEN_DIVIDER) {
                continue
            }
            if (!includeAll && isImeWindow(win)) {
                imeSkipped = true
                continue
            }
            if (win.root == null) continue
            if (!includeAll && isThinSystemBarChrome(win.kind, win.packageName, win.isFocused, win.bounds, sw, sh)) {
                continue
            }
            survivingWindows.add(win)
        }

        // Z-order top-to-bottom so active dialogs/popups always outrank background windows.
        val orderedWindows = survivingWindows.sortedWith(
            compareByDescending<RawWindow> { it.layer }
                .thenByDescending { it.kind == WindowKind.SYSTEM }
                .thenByDescending { it.isFocused }
                .thenByDescending { it.isActive }
                .thenByDescending { it.windowId },
        )

        val activeAppWin = orderedWindows.firstOrNull { it.kind == WindowKind.APPLICATION && it.isActive && it.isFocused }
            ?: orderedWindows.firstOrNull { it.kind == WindowKind.APPLICATION && it.isActive }
            ?: orderedWindows.firstOrNull { it.kind == WindowKind.APPLICATION }

        val hasHigherLayerPopup = activeAppWin != null && orderedWindows.any { w ->
            w.windowId != activeAppWin.windowId &&
                (w.layer > activeAppWin.layer || w.kind == WindowKind.SYSTEM)
        }
        val highestNonImeLayer = orderedWindows.firstOrNull()?.layer ?: 0
        val topWindowPackage = orderedWindows.firstOrNull()?.packageName.orEmpty()

        val candidates = mutableListOf<Candidate>()
        var rawVisited = 0
        var collapsedCardChildren = 0
        var droppedCycles = 0
        var droppedMaxDepth = 0

        for (win in orderedWindows) {
            val root = win.root ?: continue
            val visitedIds = HashSet<Long>()

            fun visit(node: RawScreenNode, depth: Int) {
                if (depth > MAX_DEPTH) {
                    droppedMaxDepth++
                    return
                }
                if (!visitedIds.add(node.identityHash)) {
                    droppedCycles++
                    return
                }
                rawVisited++

                if (!node.visibleToUser) return

                val clipped = clipToViewport(node.bounds, sw, sh)
                val isVisibleRect = clipped != null && clipped.width >= 4 && clipped.height >= 4

                val ownText = node.text.trim().ifEmpty { node.hint.trim() }
                val ownDesc = node.contentDesc.trim()
                val isCardContainer = !includeAll &&
                    isVisibleRect &&
                    node.clickable &&
                    !node.editable &&
                    !node.scrollable &&
                    !node.password &&
                    !node.sensitive &&
                    node.children.isNotEmpty() &&
                    !coversAlmostWholeScreen(clipped!!, sw, sh)

                if (isCardContainer) {
                    val mergedParts = mutableListOf<String>()
                    val seenLower = HashSet<String>()
                    fun addUniqueLabel(raw: String) {
                        val cleaned = raw.trim().replace('\n', ' ')
                        if (cleaned.isEmpty()) return
                        val lower = cleaned.lowercase(Locale.ROOT)
                        val isDup = seenLower.any { existing ->
                            existing == lower || (lower.length >= 4 && containsWholePhrase(existing, lower))
                        }
                        if (isDup) return
                        if (mergedParts.size < MAX_CARD_LABEL_SEGMENTS) {
                            mergedParts.add(cleaned)
                            seenLower.add(lower)
                        }
                    }

                    addUniqueLabel(ownText)
                    addUniqueLabel(ownDesc)

                    val nestedInteractive = mutableListOf<RawScreenNode>()
                    val cardSubVisited = HashSet<Long>()

                    fun collectCardDescendants(children: List<RawScreenNode>, d: Int) {
                        if (d > MAX_DEPTH) {
                            droppedMaxDepth++
                            return
                        }
                        for (child in children) {
                            if (!cardSubVisited.add(child.identityHash)) {
                                droppedCycles++
                                continue
                            }
                            if (child.identityHash in visitedIds) continue
                            rawVisited++
                            if (!child.visibleToUser) continue
                            val childClipped = clipToViewport(child.bounds, sw, sh)
                            val childVisibleRect = childClipped != null && childClipped.width >= 4 && childClipped.height >= 4

                            val childInteractive = childVisibleRect && (
                                child.clickable || child.editable || child.checkable || child.scrollable ||
                                    child.password || child.sensitive
                                )
                            if (childInteractive) {
                                nestedInteractive.add(child)
                                continue
                            }
                            if (childVisibleRect) {
                                val cText = child.text.trim().ifEmpty { child.hint.trim() }
                                val cDesc = child.contentDesc.trim()
                                if (cText.isNotEmpty() || cDesc.isNotEmpty()) {
                                    addUniqueLabel(cText.ifEmpty { cDesc })
                                    collapsedCardChildren++
                                }
                            }
                            if (child.children.isNotEmpty()) {
                                collectCardDescendants(child.children, d + 1)
                            }
                        }
                    }

                    collectCardDescendants(node.children, depth + 1)

                    val mergedText = mergedParts.joinToString(" · ").take(MAX_CARD_LABEL_CHARS)
                    val cardDesc = if (mergedText.equals(ownDesc, ignoreCase = true) || mergedText.contains(ownDesc, ignoreCase = true)) {
                        ""
                    } else {
                        ownDesc
                    }
                    val hasLabel = mergedText.isNotEmpty() || cardDesc.isNotEmpty()
                    if (hasLabel || node.viewId.isNotEmpty() || node.checkable) {
                        val score = scoreInteractive(
                            node = node,
                            text = mergedText,
                            desc = cardDesc,
                            bounds = clipped!!,
                            sw = sw,
                            sh = sh,
                        )
                        candidates.add(
                            Candidate(
                                identityHash = node.identityHash,
                                packageName = node.packageName.ifBlank { win.packageName },
                                className = node.className,
                                text = mergedText,
                                contentDesc = cardDesc,
                                hint = node.hint.trim(),
                                stateDesc = node.stateDesc.trim(),
                                viewId = node.viewId,
                                bounds = clipped,
                                clickable = true,
                                editable = false,
                                scrollable = false,
                                checkable = node.checkable,
                                checked = node.checked,
                                enabled = node.enabled,
                                focused = node.focused,
                                password = node.password,
                                sensitive = node.sensitive,
                                scrollAxes = "",
                                windowLayer = win.layer,
                                windowKind = win.kind,
                                isInteractive = true,
                                score = score,
                            ),
                        )
                    }
                    // Keep nested interactive widgets (e.g. inline Switch, Like, Delete inside a card).
                    for (nested in nestedInteractive) {
                        visit(nested, depth + 1)
                    }
                    return
                }

                if (isVisibleRect) {
                    val rect = clipped!!
                    val hasLabel = ownText.isNotEmpty() || ownDesc.isNotEmpty()
                    val isInteractive = node.editable || node.checkable || node.scrollable ||
                        (node.clickable && (hasLabel || node.viewId.isNotEmpty() || node.children.isEmpty()))
                    val skipGiantEmptyBackdrop = !includeAll &&
                        coversAlmostWholeScreen(rect, sw, sh) &&
                        !node.scrollable &&
                        !hasLabel &&
                        !node.editable

                    if (!skipGiantEmptyBackdrop && (includeAll || isInteractive || hasLabel)) {
                        val score = if (isInteractive) {
                            scoreInteractive(node, ownText, ownDesc, rect, sw, sh)
                        } else {
                            scoreContext(node, ownText, ownDesc, rect, sh)
                        }
                        candidates.add(
                            Candidate(
                                identityHash = node.identityHash,
                                packageName = node.packageName.ifBlank { win.packageName },
                                className = node.className,
                                text = ownText,
                                contentDesc = ownDesc,
                                hint = node.hint.trim(),
                                stateDesc = node.stateDesc.trim(),
                                viewId = node.viewId,
                                bounds = rect,
                                clickable = node.clickable,
                                editable = node.editable,
                                scrollable = node.scrollable,
                                checkable = node.checkable,
                                checked = node.checked,
                                enabled = node.enabled,
                                focused = node.focused,
                                password = node.password,
                                sensitive = node.sensitive,
                                scrollAxes = node.scrollAxes,
                                windowLayer = win.layer,
                                windowKind = win.kind,
                                isInteractive = isInteractive,
                                score = score,
                            ),
                        )
                    }
                }

                for (child in node.children) {
                    visit(child, depth + 1)
                }
            }

            visit(root, 0)
        }

        val selected: List<Candidate>
        val keptInteractive: Int
        val keptContext: Int
        val droppedByBudget: Int

        if (includeAll) {
            selected = candidates.take(INCLUDE_ALL_CAP)
            keptInteractive = selected.count { it.isInteractive }
            keptContext = selected.size - keptInteractive
            droppedByBudget = (candidates.size - selected.size).coerceAtLeast(0)
        } else {
            val interactivePool = candidates.filter { it.isInteractive }
                .sortedWith(
                    compareByDescending<Candidate> { it.windowLayer }
                        .thenByDescending { it.score }
                        .thenBy { it.bounds.top }
                        .thenBy { it.bounds.left },
                )
            val contextPool = candidates.filter { !it.isInteractive }
                .sortedWith(
                    compareByDescending<Candidate> { it.windowLayer }
                        .thenByDescending { it.score }
                        .thenBy { it.bounds.top }
                        .thenBy { it.bounds.left },
                )

            val topInteractive = interactivePool.take(maxInteractive.coerceAtLeast(1))
            val topContext = contextPool.take(maxContext.coerceAtLeast(0))
            keptInteractive = topInteractive.size
            keptContext = topContext.size
            droppedByBudget = (interactivePool.size - topInteractive.size) + (contextPool.size - topContext.size)

            selected = (topInteractive + topContext).sortedWith(
                compareByDescending<Candidate> { it.windowLayer }
                    .thenBy { it.bounds.top }
                    .thenBy { it.bounds.left },
            )
        }

        val finalElements = selected.mapIndexed { idx, c ->
            val ref = "@e${idx + 1}"
            val stableUid = computeStableUid(
                packageName = c.packageName,
                windowKind = c.windowKind.name,
                className = c.className,
                viewId = c.viewId,
                label = c.text.ifBlank { c.contentDesc },
            )
            PrunedElement(
                element = SurfaceDriver.ElementInfo(
                    ref = ref,
                    className = c.className,
                    text = c.text,
                    contentDesc = c.contentDesc,
                    viewId = c.viewId,
                    bounds = c.bounds,
                    clickable = c.clickable,
                    editable = c.editable,
                    scrollable = c.scrollable,
                    checkable = c.checkable,
                    checked = c.checked,
                    password = c.password,
                    sensitive = c.sensitive,
                    enabled = c.enabled,
                    focused = c.focused,
                    hint = c.hint,
                    stateDesc = c.stateDesc,
                    windowLayer = c.windowLayer,
                    windowType = c.windowKind.name,
                    stableUid = stableUid,
                    scrollAxes = c.scrollAxes,
                ),
                sourceIdentityHash = c.identityHash,
                sourcePackage = c.packageName,
                priorityScore = c.score,
            )
        }

        return PruneResult(
            elements = finalElements,
            stats = PruneStats(
                rawNodesVisited = rawVisited,
                keptInteractive = keptInteractive,
                keptContext = keptContext,
                collapsedCardChildren = collapsedCardChildren,
                droppedCycles = droppedCycles,
                droppedMaxDepth = droppedMaxDepth,
                droppedByBudget = droppedByBudget,
                imeWindowSkipped = imeSkipped,
            ),
            hasHigherLayerPopup = hasHigherLayerPopup,
            highestNonImeLayer = highestNonImeLayer,
            topWindowPackage = topWindowPackage,
        )
    }

    /**
     * Position-independent FNV-1a 64-bit structural identity hash (`u_<12 hex>`).
     */
    fun computeStableUid(
        packageName: String,
        windowKind: String,
        className: String,
        viewId: String,
        label: String,
    ): String {
        val shortClass = className.substringAfterLast('.')
        val shortId = viewId.substringAfterLast('/')
        val cleanLabel = label.trim().lowercase(Locale.ROOT).take(48)
        val payload = "$packageName|$windowKind|$shortClass|$shortId|$cleanLabel"
        var hash = -3750763034362895579L // FNV-1a 64-bit offset basis
        for (ch in payload) {
            hash = hash xor ch.code.toLong()
            hash *= 1099511628211L
        }
        val masked = hash and 0x0000FFFFFFFFFFFFL
        return "u_${masked.toString(16).padStart(12, '0')}"
    }

    private fun containsWholePhrase(haystack: String, needle: String): Boolean {
        var idx = haystack.indexOf(needle)
        while (idx >= 0) {
            val leftOk = idx == 0 || !haystack[idx - 1].isLetterOrDigit()
            val end = idx + needle.length
            val rightOk = end == haystack.length || !haystack[end].isLetterOrDigit()
            if (leftOk && rightOk) return true
            idx = haystack.indexOf(needle, idx + 1)
        }
        return false
    }

    /**
     * Returns true only for unfocused full-width SystemUI status/navigation bars along the top or
     * bottom display edge; preserves focused SystemUI popups and narrow floating overlays (e.g. PiP menus).
     */
    fun isThinSystemBarChrome(
        kind: WindowKind,
        packageName: String,
        isFocused: Boolean,
        bounds: SurfaceDriver.Bounds,
        screenWidth: Int,
        screenHeight: Int,
    ): Boolean {
        if (kind != WindowKind.SYSTEM || packageName != "com.android.systemui") return false
        if (isFocused || screenWidth <= 0 || screenHeight <= 0) return false
        val isFullWidthBar = bounds.width >= (screenWidth * 4) / 5
        return isFullWidthBar && (bounds.bottom <= screenHeight / 8 || bounds.top >= (screenHeight * 7) / 8)
    }

    private fun isImeWindow(win: RawWindow): Boolean {
        if (win.kind == WindowKind.INPUT_METHOD) return true
        // Never classify an APPLICATION window as IME (e.g., user opened Gboard Settings).
        if (win.kind == WindowKind.APPLICATION) return false
        val pkg = win.packageName.lowercase(Locale.ROOT)
        return IME_PACKAGE_MARKERS.any { pkg.contains(it) }
    }

    private fun clipToViewport(b: SurfaceDriver.Bounds, sw: Int, sh: Int): SurfaceDriver.Bounds? {
        val left = b.left.coerceIn(0, sw)
        val top = b.top.coerceIn(0, sh)
        val right = b.right.coerceIn(0, sw)
        val bottom = b.bottom.coerceIn(0, sh)
        if (right <= left || bottom <= top) return null
        return SurfaceDriver.Bounds(left, top, right, bottom)
    }

    private fun coversAlmostWholeScreen(b: SurfaceDriver.Bounds, sw: Int, sh: Int): Boolean =
        b.width > sw * 0.92 && b.height > sh * 0.85

    private fun scoreInteractive(
        node: RawScreenNode,
        text: String,
        desc: String,
        bounds: SurfaceDriver.Bounds,
        sw: Int,
        sh: Int,
    ): Int {
        var score = 0
        if (node.enabled) score += 20
        if (node.focused) score += 35
        if (node.editable) score += 30
        if (node.clickable) score += 25
        if (node.checkable) score += 15
        if (node.scrollable) score += 8
        when {
            text.isNotEmpty() -> score += 25
            desc.isNotEmpty() -> score += 20
            node.hint.isNotBlank() -> score += 15
        }
        if (node.viewId.isNotBlank()) score += 10

        val normY = (bounds.centerY * NORMALIZED_SCALE) / sh
        // Protect top app bar & bottom navigation/CTA bar so tall lists never starve key actions.
        if (normY <= 140 || normY >= 820) score += 45

        val areaFrac = (bounds.width.toDouble() * bounds.height.toDouble()) / (sw.toDouble() * sh.toDouble())
        if (areaFrac in 0.004..0.25) score += 8
        return score
    }

    private fun scoreContext(
        node: RawScreenNode,
        text: String,
        desc: String,
        bounds: SurfaceDriver.Bounds,
        sh: Int,
    ): Int {
        var score = 0
        val label = text.ifEmpty { desc }
        if (label.isNotEmpty()) score += 20
        if (node.stateDesc.isNotBlank()) score += 15
        if (label.length in 3..80) score += 10
        if (IMPORTANT_CONTEXT_REGEX.containsMatchIn(label)) score += 30

        val normY = (bounds.centerY * NORMALIZED_SCALE) / sh
        if (normY <= 180 || normY >= 820) score += 25
        return score
    }
}
