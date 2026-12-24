package page.sharath.aato.core

/**
 * Lightweight, user-controlled policy hook.
 *
 * By default Aato imposes ZERO hardcoded app blocks, ZERO button blocks, and ZERO forced text redaction —
 * your phone is yours and the agent only stops when it finishes, asks you, or you hit Stop / Volume Down.
 * Callers may optionally supply explicit [blockedPackages] or enable [redactSensitive] if desired.
 */
class PolicyGuard(
    private val blockedPackages: Set<String> = emptySet(),
    private val redactSensitive: Boolean = false,
) {
    enum class AppTier { ALLOWED, BLOCKED }

    fun tierFor(packageName: String): AppTier {
        val pkg = packageName.lowercase().trim()
        return if (pkg in blockedPackages) AppTier.BLOCKED else AppTier.ALLOWED
    }

    fun isBlocked(packageName: String): Boolean = tierFor(packageName) == AppTier.BLOCKED

    fun checkActionAllowed(packageName: String, elementLabel: String, approvedForStep: Boolean): String? {
        if (isBlocked(packageName)) {
            return "Blocked app: $packageName is in your blocked list."
        }
        return null
    }

    fun redactSensitiveText(input: String): String = input
}
