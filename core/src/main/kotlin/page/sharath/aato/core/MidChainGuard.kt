package page.sharath.aato.core

import java.util.Locale

/**
 * Pure-JVM mid-chain popup and unexpected window-change guard for `&&` shell chains.
 *
 * When `AndroidShellSandbox` executes chained `phone ... && phone ...` commands in-process,
 * this guard checks whether a surprise system dialog, higher-layer popup, or unexpected app
 * switch interrupted the screen before letting subsequent chained actions run blindly.
 */
object MidChainGuard {
    data class WindowGuardState(
        val activePackage: String,
        val topWindowPackage: String,
        val highestNonImeLayer: Int,
        val hasSystemDialog: Boolean,
        val hasHigherLayerPopup: Boolean,
        val windowCount: Int,
    )

    sealed class AbortReason {
        abstract fun message(): String

        data class SystemDialogAppeared(val topPackage: String) : AbortReason() {
            override fun message(): String =
                "Surprise system dialog appeared (${topPackage.ifBlank { "system" }})"
        }

        data class HigherLayerPopupAppeared(
            val topPackage: String,
            val beforeLayer: Int,
            val afterLayer: Int,
        ) : AbortReason() {
            override fun message(): String =
                "Surprise popup window appeared over the app (${topPackage.ifBlank { "popup" }}, layer $beforeLayer -> $afterLayer)"
        }

        data class UnexpectedPackageSwitch(
            val beforePackage: String,
            val afterPackage: String,
        ) : AbortReason() {
            override fun message(): String =
                "Foreground app changed unexpectedly ($beforePackage -> $afterPackage)"
        }
    }

    private val NAVIGATION_SUBCOMMANDS = setOf(
        "open",
        "openurl",
        "intent",
        "settings",
        "wait",
        "state",
        "snap",
        "find",
        "screenshot",
        "apps",
        "clipboard",
    )

    private val NAVIGATION_KEYS = setOf("home", "back", "recents", "notifications")

    /**
     * Returns true when the command is a UI-mutating `phone` step that could trigger a popup or app switch.
     */
    fun shouldCheckAfterStep(tokens: List<String>): Boolean {
        if (tokens.size < 2 || tokens[0] != "phone") return false
        val sub = tokens[1].lowercase(Locale.ROOT)
        return sub !in setOf("state", "snap", "find", "screenshot", "apps", "clipboard")
    }

    /**
     * Returns true when guarding the transition between [completedTokens] and [nextTokens] is needed.
     */
    fun shouldCheckTransition(completedTokens: List<String>, nextTokens: List<String>): Boolean {
        if (!shouldCheckAfterStep(completedTokens)) return false
        if (nextTokens.firstOrNull() != "phone") return false
        val nextSub = nextTokens.getOrNull(1)?.lowercase(Locale.ROOT).orEmpty()
        return nextSub !in setOf("state", "snap", "screenshot", "apps", "wait")
    }

    /**
     * Evaluates window state before and after a step when more UI steps remain in the chain.
     */
    fun evaluateStepTransition(
        completedTokens: List<String>,
        nextTokens: List<String>,
        before: WindowGuardState,
        after: WindowGuardState,
    ): AbortReason? {
        if (!shouldCheckTransition(completedTokens, nextTokens)) return null

        val completedSub = completedTokens[1].lowercase(Locale.ROOT)
        val intentionalNav = completedSub in NAVIGATION_SUBCOMMANDS ||
            (completedSub == "key" && completedTokens.getOrNull(2)?.lowercase(Locale.ROOT) in NAVIGATION_KEYS)

        // 1. A newly appeared system dialog (e.g., permission prompt or crash alert) ALWAYS aborts.
        if (!before.hasSystemDialog && after.hasSystemDialog) {
            return AbortReason.SystemDialogAppeared(after.topWindowPackage)
        }

        // 2. A newly appeared higher-layer popup/modal over an app aborts before remaining steps tap/type into it.
        if (!intentionalNav) {
            val popupLayerInserted = !before.hasHigherLayerPopup && after.hasHigherLayerPopup
            val layerJumpedWithNewWindow = after.highestNonImeLayer > before.highestNonImeLayer &&
                after.windowCount > before.windowCount
            if (popupLayerInserted || layerJumpedWithNewWindow) {
                return AbortReason.HigherLayerPopupAppeared(
                    topPackage = after.topWindowPackage,
                    beforeLayer = before.highestNonImeLayer,
                    afterLayer = after.highestNonImeLayer,
                )
            }

            // 3. Unexpected foreground app switch (e.g., an ad/link opened Chrome or Play Store mid-chain).
            val beforePkg = before.activePackage.trim()
            val afterPkg = after.activePackage.trim()
            if (beforePkg.isNotEmpty() &&
                afterPkg.isNotEmpty() &&
                beforePkg != "unknown" &&
                afterPkg != "unknown" &&
                !beforePkg.equals(afterPkg, ignoreCase = true)
            ) {
                return AbortReason.UnexpectedPackageSwitch(beforePkg, afterPkg)
            }
        }

        return null
    }
}
