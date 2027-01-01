package page.sharath.aato.core

/**
 * Pure-JVM decision policy governing how aato responds when a protected banking app is in the
 * foreground across idle and live sessions.
 *
 * - While **idle** (`!isLiveSession`):
 *   - If `autoPauseEnabled` (and not dismissed for this bank visit): auto-pause aato immediately
 *     and post the re-enable notification.
 *   - Else if `hideOverlayEnabled`: hide idle floating overlays to prevent obscured-touch blocks.
 * - While **live** (agent run active, Skydive live voice/bar open, Ask/Takeover active, floating
 *   drawer open, or MCP server running):
 *   - Never silently kill the user's live session; instead surface a 1-tap "Turn off" prompt
 *     (`OFFER_LIVE_PAUSE`) unless dismissed for this visit to the same banking app.
 * - When leaving the banking app: return `CLEAR` so per-visit dismissals and live prompts reset.
 */
object BankingGuardPolicy {
    enum class Action {
        /** Not in a protected banking app — clear protected state and any per-visit dismissal. */
        CLEAR,
        /** Protected banking app while idle + auto-pause enabled — automatically pause & notify. */
        AUTO_PAUSE,
        /** Protected banking app while live — show 1-tap "Turn off" option on live surface. */
        OFFER_LIVE_PAUSE,
        /** Protected banking app while idle without auto-pause — hide idle floating overlays. */
        HIDE_IDLE_OVERLAY,
        /** Protected banking app, but user dismissed the prompt for this visit (or no-op). */
        KEEP_LIVE_DISMISSED,
    }

    data class Decision(
        val action: Action,
        val shouldHideIdleOverlay: Boolean,
        val shouldShowLivePrompt: Boolean,
        val shouldClearDismissal: Boolean,
    )

    fun evaluate(
        packageName: String,
        isProtectedBankingApp: Boolean,
        isLiveSession: Boolean,
        autoPauseEnabled: Boolean,
        hideOverlayEnabled: Boolean,
        dismissedForPackage: String? = null,
    ): Decision {
        val pkg = packageName.trim()
        if (pkg.isEmpty() || !isProtectedBankingApp) {
            return Decision(
                action = Action.CLEAR,
                shouldHideIdleOverlay = false,
                shouldShowLivePrompt = false,
                shouldClearDismissal = true,
            )
        }

        val dismissedHere = !dismissedForPackage.isNullOrBlank() &&
            dismissedForPackage.equals(pkg, ignoreCase = true)

        if (isLiveSession) {
            return if (dismissedHere) {
                Decision(
                    action = Action.KEEP_LIVE_DISMISSED,
                    shouldHideIdleOverlay = hideOverlayEnabled,
                    shouldShowLivePrompt = false,
                    shouldClearDismissal = false,
                )
            } else {
                Decision(
                    action = Action.OFFER_LIVE_PAUSE,
                    shouldHideIdleOverlay = hideOverlayEnabled,
                    shouldShowLivePrompt = true,
                    shouldClearDismissal = false,
                )
            }
        }

        if (autoPauseEnabled && !dismissedHere) {
            return Decision(
                action = Action.AUTO_PAUSE,
                shouldHideIdleOverlay = true,
                shouldShowLivePrompt = false,
                shouldClearDismissal = false,
            )
        }

        return Decision(
            action = if (hideOverlayEnabled) Action.HIDE_IDLE_OVERLAY else Action.KEEP_LIVE_DISMISSED,
            shouldHideIdleOverlay = hideOverlayEnabled,
            shouldShowLivePrompt = false,
            shouldClearDismissal = false,
        )
    }
}
