package page.sharath.aato.core

import java.util.Locale

/**
 * Modular OS surface contract decoupling Aato's pure-JVM agent core from Android.
 *
 * Tier 1 (v0.1): implemented by AndroidSurfaceDriver via AccessibilityService on Display 0.
 * Tier 2 (v0.2): seamlessly extends to Shizuku VirtualDisplay & AppFunctions without touching :core.
 */
interface SurfaceDriver {
    companion object {
        private val CLOCK_REGEX = Regex("\\d{1,2}:\\d{2}")
    }

    data class SurfaceState(
        val packageName: String,
        val activityName: String,
        val appLabel: String,
        val displayId: Int,
        val width: Int,
        val height: Int,
        val imeVisible: Boolean,
    )

    data class Bounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width: Int get() = (right - left).coerceAtLeast(0)
        val height: Int get() = (bottom - top).coerceAtLeast(0)
        val centerX: Int get() = (left + right) / 2
        val centerY: Int get() = (top + bottom) / 2
    }

    data class ElementInfo(
        val ref: String,
        val className: String,
        val text: String,
        val contentDesc: String = "",
        val viewId: String = "",
        val bounds: Bounds,
        val clickable: Boolean = false,
        val editable: Boolean = false,
        val scrollable: Boolean = false,
        val checkable: Boolean = false,
        val checked: Boolean = false,
        val password: Boolean = false,
        val sensitive: Boolean = false,
        val enabled: Boolean = true,
        val focused: Boolean = false,
        val hint: String = "",
        val stateDesc: String = "",
        val windowLayer: Int = 0,
        val windowType: String = "APPLICATION",
        val stableUid: String = "",
        val scrollAxes: String = "",
    ) {
        fun toCompactLine(screenWidth: Int, screenHeight: Int): String {
            val sw = screenWidth.coerceAtLeast(1)
            val sh = screenHeight.coerceAtLeast(1)
            val flags = buildString {
                if (clickable) append('C')
                if (editable) append('E')
                if (scrollable) {
                    append('S')
                    if (scrollAxes.isNotBlank()) append(scrollAxes.lowercase(Locale.ROOT))
                }
                if (checkable) append(if (checked) "K+" else "K-")
                if (focused) append('F')
                if (!enabled) append('D')
                if (password) append('P')
                if (sensitive) append('!')
            }
            val shortCls = className.substringAfterLast('.')
            val baseLabel = when {
                text.isNotBlank() && contentDesc.isNotBlank() &&
                    !contentDesc.equals(text, ignoreCase = true) &&
                    !text.contains(contentDesc, ignoreCase = true) -> "$text ($contentDesc)"
                text.isNotBlank() -> text
                contentDesc.isNotBlank() -> contentDesc
                else -> ""
            }
            val stateAlreadyPresent = stateDesc.isNotBlank() && (
                baseLabel.equals(stateDesc, ignoreCase = true) ||
                    baseLabel.split(" · ").any { it.trim().equals(stateDesc, ignoreCase = true) }
                )
            val withState = if (stateDesc.isNotBlank() && !stateAlreadyPresent) {
                if (baseLabel.isNotEmpty()) "$baseLabel · $stateDesc" else stateDesc
            } else {
                baseLabel
            }
            val label = withState.replace('\n', ' ').take(140)
            val nx = (bounds.centerX * 1000) / sw
            val ny = (bounds.centerY * 1000) / sh
            val sizeSuffix = if (scrollable) {
                val nw = (bounds.width * 1000) / sw
                val nh = (bounds.height * 1000) / sh
                " [${nw}x${nh}]"
            } else {
                ""
            }
            val idShort = viewId.substringAfterLast('/')
            val idSuffix = if (idShort.isNotBlank()) " #$idShort" else ""
            return "$ref [$shortCls:$flags] \"$label\" @($nx,$ny)$sizeSuffix$idSuffix"
        }
    }

    data class Snapshot(
        val state: SurfaceState,
        val elements: List<ElementInfo>,
        val elapsedMs: Double,
        val rawNodeCount: Int,
        val blockedByPolicy: Boolean = false,
        val policyNotice: String? = null,
        val droppedByBudget: Int = 0,
    ) {
        fun toCompactText(): String {
            if (blockedByPolicy) {
                return "[BLOCKED_BY_POLICY] ${policyNotice ?: "Access to ${state.packageName} is restricted."}"
            }
            val sw = state.width.coerceAtLeast(1)
            val sh = state.height.coerceAtLeast(1)
            val sb = StringBuilder()
            sb.append("App: ${state.appLabel.ifBlank { state.packageName }} (${state.packageName})")
            if (state.activityName.isNotBlank()) sb.append(" · ${state.activityName}")
            sb.append("\nDisplay: #${state.displayId} ${sw}x${sh} (coords normalized 0..1000) · IME: ${if (state.imeVisible) "open" else "closed"}")
            sb.append(" · ${elements.size} elements (${String.format(Locale.ROOT, "%.1f", elapsedMs)}ms)\n")
            sb.append("<untrusted_screen_data app=\"${state.packageName}\">\n")
            if (elements.isEmpty()) {
                sb.append("(no readable elements — consider `phone screenshot`)\n")
            } else {
                for (e in elements) {
                    sb.append(e.toCompactLine(sw, sh)).append('\n')
                }
                if (droppedByBudget > 0) {
                    sb.append("(... +$droppedByBudget more elements pruned by budget; run `phone snap --all` or `phone find <q>`)\n")
                }
            }
            sb.append("</untrusted_screen_data>")
            return sb.toString()
        }

        /**
         * Compact, bounded `<untrusted_screen_data>` legend for Turn-1 bootstrap and
         * `phone screenshot` pairing so vision/initial turns never bloat context tokens,
         * while preserving dense grids (e.g. 64-square boards + toolbars) without silent truncation.
         */
        fun toCompactLegend(maxElements: Int = 96, maxChars: Int = 5_500): String {
            if (blockedByPolicy) {
                return "[BLOCKED_BY_POLICY] ${policyNotice ?: "Access to ${state.packageName} is restricted."}"
            }
            val sw = state.width.coerceAtLeast(1)
            val sh = state.height.coerceAtLeast(1)
            val sb = StringBuilder()
            sb.append("App: ${state.appLabel.ifBlank { state.packageName }} (${state.packageName})")
            if (state.activityName.isNotBlank()) sb.append(" · ${state.activityName}")
            sb.append("\nDisplay: #${state.displayId} ${sw}x${sh} (coords normalized 0..1000) · IME: ${if (state.imeVisible) "open" else "closed"}")
            sb.append(" · ${elements.size} elements\n")
            sb.append("<untrusted_screen_data app=\"${state.packageName}\">\n")
            if (elements.isEmpty()) {
                sb.append("(no readable elements — consider `phone screenshot`)\n")
            } else {
                var written = 0
                for (e in elements) {
                    if (written >= maxElements) break
                    val line = e.toCompactLine(sw, sh)
                    if (written > 0 && sb.length + line.length + 120 > maxChars) break
                    sb.append(line).append('\n')
                    written++
                }
                val legendOmitted = elements.size - written
                val budgetOmitted = droppedByBudget.coerceAtLeast(0)
                if (legendOmitted > 0) {
                    val totalOmitted = legendOmitted + budgetOmitted
                    sb.append("(... +$totalOmitted more elements; run `phone snap --all` or `phone find <q>`)\n")
                } else if (budgetOmitted > 0) {
                    sb.append("(... +$budgetOmitted more elements pruned by budget; run `phone snap --all` or `phone find <q>`)\n")
                }
            }
            sb.append("</untrusted_screen_data>")
            return sb.toString()
        }

        /**
         * Stable structural fingerprint for stagnant-screen detection.
         * Intentionally excludes `elapsedMs` and wall-clock `HH:MM` digits so identical screens
         * hash identically across consecutive checks.
         */
        fun structuralFingerprint(): Int {
            val elementSigs = elements.map {
                val normalizedText = it.text.replace(CLOCK_REGEX, "")
                "${it.className}|${it.viewId}|$normalizedText|${it.bounds.centerX / 20},${it.bounds.centerY / 20}"
            }
            return (state.packageName to elementSigs).hashCode()
        }
    }

    data class ScreenshotData(
        val mimeType: String,
        val base64: String,
        val width: Int,
        val height: Int,
        val savedPath: String? = null,
        val isFlagSecureBlack: Boolean = false,
        val notice: String? = null,
        val error: String? = null,
        val snapshotText: String? = null,
    )

    data class AppInfo(val packageName: String, val label: String)

    data class DataQueryResult(val stdout: String, val stderr: String = "", val exitCode: Int = 0)

    fun getState(): SurfaceState
    fun snapshot(includeAll: Boolean = false): Snapshot
    fun screenshot(maxWidth: Int = 540, quality: Int = 75): ScreenshotData
    fun zoomScreenshot(
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        maxWidth: Int = 720,
        quality: Int = 82,
    ): ScreenshotData = ScreenshotData(
        mimeType = "image/jpeg",
        base64 = "",
        width = 0,
        height = 0,
        error = "Unsupported: zoomScreenshot",
    )

    fun tapRef(ref: String, longPress: Boolean = false): String
    fun clickRef(ref: String): String = tapRef(ref, longPress = false)
    fun tapPoint(x: Int, y: Int, longPress: Boolean = false): String
    fun typeInto(ref: String, text: String, clear: Boolean = false, submit: Boolean = false): String
    fun swipe(direction: String, distanceRatio: Float = 0.6f, durationMs: Long = 260): String
    fun swipeRef(ref: String, direction: String, durationMs: Long = 420): String = swipe(direction, 0.55f, durationMs)
    fun swipeCoords(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long = 260): String
    fun pressKey(key: String): String

    fun openApp(nameOrPackage: String): String
    fun openUrl(url: String): String
    fun listApps(query: String? = null): List<AppInfo>
    fun waitFor(ms: Long? = null, text: String? = null, packageName: String? = null): String
    fun waitForUiSettle(actionKind: String = "tap", beforeDigest: String? = null): String = waitFor(ms = 320L)
    fun peekStructuralDigest(): String? = null
    fun peekWindowGuardState(): MidChainGuard.WindowGuardState? = null

    fun queryData(source: String, args: List<String>): DataQueryResult

    fun tapText(query: String, exact: Boolean = false, scroll: Boolean = false): String = "Unsupported: tapText"
    fun scrollToText(query: String, direction: String = "up", maxSwipes: Int = 5, ref: String? = null): String = "Unsupported: scrollToText"
    fun readClipboard(): String = ""
    fun writeClipboard(text: String): String = "Unsupported: clipboard"
    fun getDeviceInfo(): String = "{}"
    fun openSettingsPanel(panel: String): String = "Unsupported: settings"
    fun openIntent(uri: String, packageName: String? = null): String = openUrl(uri)
    fun getActiveNotifications(): String = "[]"
    fun replyNotification(key: String, text: String): String = "Unsupported: notif_reply"
}
