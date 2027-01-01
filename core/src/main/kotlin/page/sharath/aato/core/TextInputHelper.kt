package page.sharath.aato.core

object TextInputHelper {
    const val IME_MASK_ACTION = 0x000000ff
    const val IME_ACTION_UNSPECIFIED = 0x00000000
    const val IME_ACTION_NONE = 0x00000001
    const val IME_ACTION_GO = 0x00000002
    const val IME_ACTION_SEARCH = 0x00000003
    const val IME_ACTION_SEND = 0x00000004
    const val IME_ACTION_NEXT = 0x00000005
    const val IME_ACTION_DONE = 0x00000006
    const val IME_ACTION_PREVIOUS = 0x00000007
    const val IME_FLAG_NO_ENTER_ACTION = 0x40000000
    const val TYPE_TEXT_FLAG_MULTI_LINE = 0x00020000

    private val EXPLICIT_REF_REGEX = Regex("^@(focused|e\\d+)$", RegexOption.IGNORE_CASE)

    enum class SubmitStrategy {
        EDITOR_ACTION,
        KEY_ENTER,
    }

    data class SubmitPlan(
        val strategy: SubmitStrategy,
        val actionId: Int,
        val label: String,
    )

    fun isExplicitTargetRef(token: String): Boolean = EXPLICIT_REF_REGEX.matches(token.trim())

    /**
     * Returns true when aato should transiently suppress the soft keyboard (`SHOW_MODE_HIDDEN`)
     * during active automation, while always yielding to `SHOW_MODE_AUTO` whenever the user may
     * need their keyboard (idle, inside aato's own app, typing in the Skydive bar or Floating
     * Chat Drawer, inside a protected banking app, or on the lockscreen).
     */
    fun shouldHideSoftKeyboard(
        automationActive: Boolean,
        inOwnApp: Boolean,
        overlayInputHoldActive: Boolean,
        inProtectedApp: Boolean,
        deviceLocked: Boolean,
    ): Boolean = automationActive && !inOwnApp && !overlayInputHoldActive && !inProtectedApp && !deviceLocked

    fun resolveSubmitPlan(actionId: Int, imeOptions: Int, inputType: Int): SubmitPlan {
        if (actionId != 0) {
            return SubmitPlan(SubmitStrategy.EDITOR_ACTION, actionId, actionLabel(actionId))
        }
        val masked = imeOptions and IME_MASK_ACTION
        val isMultiLine = (inputType and TYPE_TEXT_FLAG_MULTI_LINE) != 0
        val noEnterAction = (imeOptions and IME_FLAG_NO_ENTER_ACTION) != 0
        if (masked in IME_ACTION_GO..IME_ACTION_PREVIOUS && !isMultiLine && !noEnterAction) {
            return SubmitPlan(SubmitStrategy.EDITOR_ACTION, masked, actionLabel(masked))
        }
        return SubmitPlan(SubmitStrategy.KEY_ENTER, 0, "ENTER")
    }

    fun actionLabel(actionId: Int): String = when (actionId) {
        IME_ACTION_GO -> "GO"
        IME_ACTION_SEARCH -> "SEARCH"
        IME_ACTION_SEND -> "SEND"
        IME_ACTION_NEXT -> "NEXT"
        IME_ACTION_DONE -> "DONE"
        IME_ACTION_PREVIOUS -> "PREVIOUS"
        else -> "ACTION_$actionId"
    }

    fun effectiveText(text: String?, hintText: String?, isShowingHintText: Boolean): String {
        if (isShowingHintText) return ""
        val raw = text.orEmpty()
        if (!hintText.isNullOrEmpty() && raw == hintText) return ""
        return raw
    }

    fun effectiveTextLength(text: String?, hintText: String?, isShowingHintText: Boolean): Int {
        return effectiveText(text, hintText, isShowingHintText).length
    }

    fun resolveTextForSetText(
        existingText: String?,
        hintText: String?,
        isShowingHintText: Boolean,
        newText: String,
        clear: Boolean,
        isPassword: Boolean,
    ): String {
        if (clear || isPassword) return newText
        val current = effectiveText(existingText, hintText, isShowingHintText)
        if (current.isEmpty()) return newText
        return current + newText
    }

    fun didSetTextApply(
        beforeText: String?,
        beforeShowingHint: Boolean,
        afterText: String?,
        afterShowingHint: Boolean,
        requestedText: String,
        clear: Boolean,
        isPassword: Boolean,
        hintText: String? = null,
    ): Boolean {
        if (isPassword) return true
        val before = effectiveText(beforeText, hintText, beforeShowingHint)
        val after = effectiveText(afterText, hintText, afterShowingHint)

        if (requestedText.isEmpty()) {
            return if (clear) after.isEmpty() else true
        }
        if (after == requestedText) return true
        if (after.trim() == requestedText.trim() && (after != before || requestedText == before)) return true
        // Accept formatted / trimmed / max-length-clamped fields when text genuinely mutated
        if (after != before && after.isNotEmpty()) return true
        return false
    }
}
