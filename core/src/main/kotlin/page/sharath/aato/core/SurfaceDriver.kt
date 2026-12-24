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
    )

    data class Snapshot(
        val state: SurfaceState,
        val elements: List<ElementInfo>,
        val elapsedMs: Double,
        val rawNodeCount: Int,
        val blockedByPolicy: Boolean = false,
        val policyNotice: String? = null,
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
                    val flags = buildString {
                        if (e.clickable) append('C')
                        if (e.editable) append('E')
                        if (e.scrollable) append('S')
                        if (e.checkable) append(if (e.checked) "K+" else "K-")
                        if (e.password) append('P')
                        if (e.sensitive) append('!')
                    }
                    val shortCls = e.className.substringAfterLast('.')
                    val label = when {
                        e.text.isNotBlank() && e.contentDesc.isNotBlank() &&
                            !e.contentDesc.equals(e.text, ignoreCase = true) &&
                            !e.text.contains(e.contentDesc, ignoreCase = true) -> "${e.text} (${e.contentDesc})"
                        e.text.isNotBlank() -> e.text
                        e.contentDesc.isNotBlank() -> e.contentDesc
                        else -> ""
                    }.replace('\n', ' ').take(140)
                    val nx = (e.bounds.centerX * 1000) / sw
                    val ny = (e.bounds.centerY * 1000) / sh
                    sb.append("${e.ref} [$shortCls:$flags] \"$label\" @($nx,$ny)")
                    val idShort = e.viewId.substringAfterLast('/')
                    if (idShort.isNotBlank()) sb.append(" #$idShort")
                    sb.append('\n')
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
    )

    data class AppInfo(val packageName: String, val label: String)

    data class DataQueryResult(val stdout: String, val stderr: String = "", val exitCode: Int = 0)

    fun getState(): SurfaceState
    fun snapshot(includeAll: Boolean = false): Snapshot
    fun screenshot(maxWidth: Int = 540, quality: Int = 75): ScreenshotData

    fun tapRef(ref: String, longPress: Boolean = false): String
    fun clickRef(ref: String): String = tapRef(ref, longPress = false)
    fun tapPoint(x: Int, y: Int, longPress: Boolean = false): String
    fun typeInto(ref: String, text: String, clear: Boolean = false, submit: Boolean = false): String
    fun swipe(direction: String, distanceRatio: Float = 0.6f, durationMs: Long = 260): String
    fun swipeCoords(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long = 260): String
    fun pressKey(key: String): String

    fun openApp(nameOrPackage: String): String
    fun openUrl(url: String): String
    fun listApps(query: String? = null): List<AppInfo>
    fun waitFor(ms: Long? = null, text: String? = null, packageName: String? = null): String

    fun queryData(source: String, args: List<String>): DataQueryResult

    fun tapText(query: String, exact: Boolean = false, scroll: Boolean = false): String = "Unsupported: tapText"
    fun scrollToText(query: String, direction: String = "up", maxSwipes: Int = 5): String = "Unsupported: scrollToText"
    fun readClipboard(): String = ""
    fun writeClipboard(text: String): String = "Unsupported: clipboard"
    fun getDeviceInfo(): String = "{}"
    fun openSettingsPanel(panel: String): String = "Unsupported: settings"
    fun openIntent(uri: String, packageName: String? = null): String = openUrl(uri)
    fun getActiveNotifications(): String = "[]"
    fun replyNotification(key: String, text: String): String = "Unsupported: notif_reply"
}
