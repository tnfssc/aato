package page.sharath.aato.core

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

/**
 * Pure-JVM loader for aato's editable agent configuration tree (e.g. `files/harness/`).
 *
 * Intentionally lives OUTSIDE the agent-writable `/memory/` sandbox so prompt injection inside
 * `<untrusted_screen_data>`, SMS, or notifications can never overwrite `systemprompt.md` or
 * erase safety guardrails.
 *
 * Maps directly onto aato's editable always-on harness components (`systemprompt.md`,
 * `guardrails.md`, `tool_descriptions/tool_guidance.md`, `LongTermMEMORY.md`) while remaining
 * 100% backward-compatible: when [harnessDir] is null, absent, or empty, [composeSystemPrompt]
 * returns [defaultSystemPrompt] byte-for-byte so provider KV prompt caching stays warm.
 */
data class HarnessProfile(
    val systemPrompt: String,
    val guardrails: String = "",
    val toolGuidance: String = "",
    val longTermMemory: String = "",
    val isCustomized: Boolean = false,
) {
    /**
     * Composes the static system prompt placed at `messages[0]`.
     * Bounded to [MAX_COMPOSED_PROMPT_CHARS] to prevent runaway token inflation.
     */
    fun composeSystemPrompt(): String {
        val base = systemPrompt.trim()
        val extraGuardrails = guardrails.trim()
        val extraToolGuidance = toolGuidance.trim()
        if (extraGuardrails.isEmpty() && extraToolGuidance.isEmpty()) {
            return base.take(MAX_COMPOSED_PROMPT_CHARS)
        }
        val composed = buildString {
            append(base)
            if (extraGuardrails.isNotEmpty()) {
                append("\n\n## Guardrails\n")
                append(extraGuardrails)
            }
            if (extraToolGuidance.isNotEmpty()) {
                append("\n\n## Tool Guidance\n")
                append(extraToolGuidance)
            }
        }
        return composed.take(MAX_COMPOSED_PROMPT_CHARS)
    }

    /** Short deterministic SHA-256 fingerprint (16 hex chars) of the active harness config. */
    fun fingerprint(): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val payload = composeSystemPrompt() + "\n---\n" + longTermMemory.trim()
        val bytes = digest.digest(payload.toByteArray(StandardCharsets.UTF_8))
        return bytes.take(8).joinToString("") { "%02x".format(it) }
    }

    companion object {
        const val HARNESS_DIR_NAME = "harness"
        const val MAX_COMPOSED_PROMPT_CHARS = 16_000
        const val MAX_LONG_TERM_MEMORY_CHARS = 4_000

        /**
         * Verifies a custom `systemprompt.md` preserves aato's core security and attention
         * invariants (`<untrusted_screen_data>` prompt-injection boundary plus `ask` and `done`).
         */
        fun isSafeSystemPromptOverride(candidate: String): Boolean =
            candidate.isNotBlank() &&
                candidate.contains("<untrusted_screen_data>") &&
                candidate.contains("ask") &&
                candidate.contains("done")

        /**
         * Loads overrides from [harnessDir] (outside agent-writable `/memory/`) when present,
         * falling back cleanly to [defaultSystemPrompt] if absent, unreadable, or unsafe.
         */
        fun load(harnessDir: Path?, defaultSystemPrompt: String): HarnessProfile {
            if (harnessDir == null || !Files.isDirectory(harnessDir)) {
                return HarnessProfile(systemPrompt = defaultSystemPrompt, isCustomized = false)
            }
            val root = harnessDir.toAbsolutePath().normalize()
            val rawOverride = readSafeText(root, "systemprompt.md").trim()
            val safeOverride = rawOverride.takeIf { isSafeSystemPromptOverride(it) }.orEmpty()
            val guardrails = readSafeText(root, "guardrails.md").trim()
            val toolGuidance = readSafeText(root, "tool_descriptions/tool_guidance.md").trim()
                .ifEmpty { readSafeText(root, "tool_guidance.md").trim() }
            val longTermMemory = readSafeText(root, "LongTermMEMORY.md").trim()
                .take(MAX_LONG_TERM_MEMORY_CHARS)

            val customized = safeOverride.isNotEmpty() ||
                guardrails.isNotEmpty() ||
                toolGuidance.isNotEmpty() ||
                longTermMemory.isNotEmpty()

            return HarnessProfile(
                systemPrompt = safeOverride.ifEmpty { defaultSystemPrompt },
                guardrails = guardrails,
                toolGuidance = toolGuidance,
                longTermMemory = longTermMemory,
                isCustomized = customized,
            )
        }

        private fun readSafeText(root: Path, rel: String): String = runCatching {
            val target = root.resolve(rel).normalize()
            if (!target.startsWith(root)) return ""
            if (Files.exists(target) && Files.isRegularFile(target)) {
                String(Files.readAllBytes(target), StandardCharsets.UTF_8)
            } else {
                ""
            }
        }.getOrDefault("")
    }
}
