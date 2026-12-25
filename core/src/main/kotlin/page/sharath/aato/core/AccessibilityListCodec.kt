package page.sharath.aato.core

/**
 * Pure-JVM codec for Android's colon-separated `Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES` list.
 *
 * Handles both full (`pkg/pkg.service.Cls`) and shorthand (`pkg/.service.Cls`) component forms
 * while preserving every other enabled accessibility service (such as TalkBack or Switch Access).
 */
object AccessibilityListCodec {

    fun canonicalComponent(packageName: String, className: String): String {
        val pkg = packageName.trim()
        val cls = normalizeClassName(pkg, className)
        return "$pkg/$cls"
    }

    fun shortComponent(packageName: String, className: String): String {
        val pkg = packageName.trim()
        val cls = normalizeClassName(pkg, className)
        return if (cls.startsWith("$pkg.")) {
            "$pkg/${cls.removePrefix(pkg)}"
        } else {
            "$pkg/$cls"
        }
    }

    fun normalizeClassName(packageName: String, className: String): String {
        val pkg = packageName.trim()
        val raw = className.trim()
        return when {
            raw.startsWith(".") -> "$pkg$raw"
            !raw.contains('.') && pkg.isNotEmpty() -> "$pkg.$raw"
            else -> raw
        }
    }

    fun parseEntries(raw: String?): List<String> =
        raw.orEmpty()
            .split(':')
            .map { it.trim() }
            .filter { it.isNotEmpty() }

    fun matchesComponent(entry: String, packageName: String, className: String): Boolean {
        val slash = entry.indexOf('/')
        if (slash <= 0 || slash == entry.lastIndex) return false
        val entryPkg = entry.substring(0, slash).trim()
        val entryClsRaw = entry.substring(slash + 1).trim()
        val targetPkg = packageName.trim()
        if (entryPkg != targetPkg) return false
        val entryCls = normalizeClassName(entryPkg, entryClsRaw)
        val targetCls = normalizeClassName(targetPkg, className)
        return entryCls == targetCls
    }

    fun containsService(raw: String?, packageName: String, className: String): Boolean =
        parseEntries(raw).any { matchesComponent(it, packageName, className) }

    fun addService(raw: String?, packageName: String, className: String): String {
        val canonical = canonicalComponent(packageName, className)
        val others = parseEntries(raw).filterNot { matchesComponent(it, packageName, className) }
        return (others + canonical).joinToString(":")
    }

    data class RemovalResult(
        val updatedValue: String,
        val removed: Boolean,
        val hasRemainingServices: Boolean,
    )

    fun removeService(raw: String?, packageName: String, className: String): RemovalResult {
        val entries = parseEntries(raw)
        val remaining = entries.filterNot { matchesComponent(it, packageName, className) }
        return RemovalResult(
            updatedValue = remaining.joinToString(":"),
            removed = remaining.size != entries.size,
            hasRemainingServices = remaining.isNotEmpty(),
        )
    }
}
