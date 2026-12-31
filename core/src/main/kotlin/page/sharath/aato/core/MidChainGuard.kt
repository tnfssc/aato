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

    /** Next-step subcommands that act blindly on stale refs, coordinates, or focus. */
    private val BLIND_TARGET_SUBCOMMANDS = setOf("tap", "click", "longpress", "type")

    /**
     * Returns true when a system window represents a blocking dialog (permission prompt, crash alert,
     * focused SystemUI sheet) rather than an unfocused floating SystemUI overlay (e.g. PiP controls).
     */
    fun isBlockingSystemDialog(
        kind: ScreenTreePruner.WindowKind,
        packageName: String,
        isFocused: Boolean,
    ): Boolean {
        if (kind != ScreenTreePruner.WindowKind.SYSTEM) return false
        if (packageName == "com.android.systemui" && !isFocused) return false
        return true
    }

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

        // 2. Unexpected foreground app switch (e.g., an ad/link opened Chrome or Play Store mid-chain)
        // aborts before blind ref/coordinate/focus actions, while allowing normal app-internal popups
        // (Autofill dropdowns, autocomplete menus, intentional modals) and self-checking `tap_text` steps.
        val nextSub = nextTokens.getOrNull(1)?.lowercase(Locale.ROOT).orEmpty()
        if (!intentionalNav && nextSub in BLIND_TARGET_SUBCOMMANDS) {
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
