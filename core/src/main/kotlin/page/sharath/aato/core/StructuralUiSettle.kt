package page.sharath.aato.core

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale

/**
 * Pure-JVM structural UI settle engine replacing fixed 320ms sleeps.
 *
 * Hashes visible UI structure (package, window layers, widget classes, viewIds, quantized bounds,
 * and normalized text excluding wall-clock digits) with SHA-256 and waits until consecutive
 * snapshots stabilize within an action-specific budget.
 */
object StructuralUiSettle {
    private val CLOCK_TIME_REGEX = Regex("\\b\\d{1,2}:\\d{2}(?::\\d{2})?(?:\\s?[AP]M)?\\b", RegexOption.IGNORE_CASE)
    private val RELATIVE_TIME_REGEX = Regex("\\b(?:\\d+\\s*(?:s|sec|secs|second|seconds|m|min|mins|minute|minutes|h|hr|hrs|hour|hours)\\s*ago|just now)\\b", RegexOption.IGNORE_CASE)
    private val MULTI_SPACE_REGEX = Regex("\\s+")

    data class SettleBudget(
        val minWaitMs: Long,
        val quietWindowMs: Long,
        val maxWaitMs: Long,
        val pollIntervalMs: Long = 85L,
        val staleUnchangedWaitMs: Long = 420L,
    )

    data class SettleResult(
        val settled: Boolean,
        val elapsedMs: Long,
        val samples: Int,
        val finalDigest: String,
        val changedFromBefore: Boolean,
    )

    data class DigestNode(
        val windowType: String,
        val windowLayer: Int,
        val className: String,
        val viewId: String,
        val text: String,
        val contentDesc: String,
        val stateDesc: String,
        val normLeft: Int,
        val normTop: Int,
        val normRight: Int,
        val normBottom: Int,
        val clickable: Boolean,
        val editable: Boolean,
        val scrollable: Boolean,
        val checkable: Boolean,
        val checked: Boolean,
        val enabled: Boolean,
    )

    fun budgetForAction(actionKind: String): SettleBudget = when (actionKind.lowercase(Locale.ROOT)) {
        "open", "openurl", "intent", "settings" -> SettleBudget(
            minWaitMs = 160L,
            quietWindowMs = 180L,
            maxWaitMs = 1_800L,
            pollIntervalMs = 75L,
            staleUnchangedWaitMs = 480L,
        )
        "tap", "click", "longpress", "tap_text", "key" -> SettleBudget(
            minWaitMs = 90L,
            quietWindowMs = 170L,
            maxWaitMs = 1_350L,
            pollIntervalMs = 70L,
            staleUnchangedWaitMs = 380L,
        )
        "scroll", "swipe", "scroll_to" -> SettleBudget(
            minWaitMs = 110L,
            quietWindowMs = 160L,
            maxWaitMs = 1_100L,
            pollIntervalMs = 70L,
            staleUnchangedWaitMs = 320L,
        )
        "type" -> SettleBudget(
            minWaitMs = 70L,
            quietWindowMs = 130L,
            maxWaitMs = 900L,
            pollIntervalMs = 65L,
            staleUnchangedWaitMs = 260L,
        )
        else -> SettleBudget(
            minWaitMs = 100L,
            quietWindowMs = 170L,
            maxWaitMs = 1_200L,
            pollIntervalMs = 70L,
            staleUnchangedWaitMs = 360L,
        )
    }

    fun normalizeVolatileText(raw: String): String {
        if (raw.isBlank()) return ""
        return raw
            .replace(CLOCK_TIME_REGEX, "<TIME>")
            .replace(RELATIVE_TIME_REGEX, "<RELTIME>")
            .replace(MULTI_SPACE_REGEX, " ")
            .trim()
            .lowercase(Locale.ROOT)
    }

    fun computeSnapshotDigest(snapshot: SurfaceDriver.Snapshot): String {
        val sw = snapshot.state.width.coerceAtLeast(1)
        val sh = snapshot.state.height.coerceAtLeast(1)
        val nodes = snapshot.elements.map { e ->
            DigestNode(
                windowType = e.windowType,
                windowLayer = e.windowLayer,
                className = e.className,
                viewId = e.viewId,
                text = e.text,
                contentDesc = e.contentDesc,
                stateDesc = e.stateDesc,
                normLeft = (e.bounds.left * 1000) / sw,
                normTop = (e.bounds.top * 1000) / sh,
                normRight = (e.bounds.right * 1000) / sw,
                normBottom = (e.bounds.bottom * 1000) / sh,
                clickable = e.clickable,
                editable = e.editable,
                scrollable = e.scrollable,
                checkable = e.checkable,
                checked = e.checked,
                enabled = e.enabled,
            )
        }
        return computeNodesDigest(snapshot.state.packageName, nodes)
    }

    fun computeNodesDigest(packageName: String, nodes: List<DigestNode>): String {
        val sorted = nodes.sortedWith(
            compareByDescending<DigestNode> { it.windowLayer }
                .thenBy { it.normTop / 8 }
                .thenBy { it.normLeft / 8 }
                .thenBy { it.viewId }
                .thenBy { it.className },
        )
        val md = MessageDigest.getInstance("SHA-256")
        md.update(packageName.lowercase(Locale.ROOT).toByteArray(StandardCharsets.UTF_8))
        md.update('\n'.code.toByte())
        for (n in sorted) {
            val shortCls = n.className.substringAfterLast('.')
            val shortId = n.viewId.substringAfterLast('/')
            val t = normalizeVolatileText(n.text)
            val d = normalizeVolatileText(n.contentDesc)
            val s = normalizeVolatileText(n.stateDesc)
            val flags = (if (n.clickable) 1 else 0) or
                (if (n.editable) 2 else 0) or
                (if (n.scrollable) 4 else 0) or
                (if (n.checkable) 8 else 0) or
                (if (n.checked) 16 else 0) or
                (if (n.enabled) 32 else 0)
            val line = "${n.windowType}|${n.windowLayer}|$shortCls|$shortId|$t|$d|$s|${n.normLeft / 8},${n.normTop / 8},${n.normRight / 8},${n.normBottom / 8}|$flags\n"
            md.update(line.toByteArray(StandardCharsets.UTF_8))
        }
        val digest = md.digest()
        val hex = StringBuilder(digest.size * 2)
        for (b in digest) {
            val v = b.toInt() and 0xFF
            hex.append("0123456789abcdef"[v ushr 4])
            hex.append("0123456789abcdef"[v and 0x0F])
        }
        return hex.toString()
    }

    /**
     * Waits until the UI structure stabilizes (at least 2 identical structural digests AND
     * no structural or window-event change during [SettleBudget.quietWindowMs]), bounded by
     * [SettleBudget.maxWaitMs].
     */
    fun waitUntilSettled(
        budget: SettleBudget,
        beforeDigest: String? = null,
        isCancelled: () -> Boolean = { false },
        nowMs: () -> Long = { System.currentTimeMillis() },
        sleepMs: (Long) -> Unit = { Thread.sleep(it) },
        lastEventChangeMs: () -> Long = { 0L },
        observeDigest: () -> String,
    ): SettleResult {
        val startMs = nowMs()
        val poll = budget.pollIntervalMs.coerceIn(25L, 250L)
        val deadlineMs = startMs + budget.maxWaitMs.coerceAtLeast(budget.minWaitMs)

        // Chunked initial minimum wait so cancellation stays responsive.
        val minUntil = startMs + budget.minWaitMs.coerceAtLeast(0L)
        while (!isCancelled() && nowMs() < minUntil) {
            val rem = (minUntil - nowMs()).coerceAtMost(poll)
            if (rem > 0L) sleepMs(rem)
        }
        if (isCancelled()) {
            return SettleResult(
                settled = false,
                elapsedMs = (nowMs() - startMs).coerceAtLeast(0L),
                samples = 0,
                finalDigest = beforeDigest.orEmpty(),
                changedFromBefore = false,
            )
        }

        var prevDigest = observeDigest()
        var samples = 1
        var consecutiveMatches = 1
        val firstSampleMs = nowMs()
        val eventMs = lastEventChangeMs()
        val unchangedInitially = !beforeDigest.isNullOrEmpty() && prevDigest == beforeDigest
        var lastChangeMs = when {
            eventMs in startMs..firstSampleMs -> eventMs
            unchangedInitially -> startMs
            else -> firstSampleMs
        }

        while (!isCancelled() && nowMs() < deadlineMs) {
            val rem = (deadlineMs - nowMs()).coerceAtMost(poll)
            if (rem > 0L) sleepMs(rem)
            if (isCancelled()) break

            val current = observeDigest()
            samples++
            val now = nowMs()
            if (current != prevDigest) {
                prevDigest = current
                consecutiveMatches = 1
                lastChangeMs = now
            } else {
                consecutiveMatches++
                val effectiveChangeMs = maxOf(lastChangeMs, lastEventChangeMs())
                val quietElapsed = now - effectiveChangeMs
                val unchangedFromBefore = !beforeDigest.isNullOrEmpty() && prevDigest == beforeDigest
                val requiredQuiet = if (unchangedFromBefore) {
                    maxOf(budget.quietWindowMs, budget.staleUnchangedWaitMs)
                } else {
                    budget.quietWindowMs
                }
                if (consecutiveMatches >= 2 && quietElapsed >= requiredQuiet) {
                    return SettleResult(
                        settled = true,
                        elapsedMs = (now - startMs).coerceAtLeast(0L),
                        samples = samples,
                        finalDigest = prevDigest,
                        changedFromBefore = !beforeDigest.isNullOrEmpty() && prevDigest != beforeDigest,
                    )
                }
            }
        }

        return SettleResult(
            settled = false,
            elapsedMs = (nowMs() - startMs).coerceAtLeast(0L),
            samples = samples,
            finalDigest = prevDigest,
            changedFromBefore = !beforeDigest.isNullOrEmpty() && prevDigest != beforeDigest,
        )
    }
}
