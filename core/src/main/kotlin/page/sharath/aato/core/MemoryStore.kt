package page.sharath.aato.core

import java.io.IOException
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Pure-JVM Bruv-style filesystem memory: `/memory/{values.md, notes/, scratch/, ledger/}`.
 * Enforces strict path containment under [root] and provides compact startup indexing + ZIP export.
 */
class MemoryStore(rootDir: Path) {
    val root: Path = rootDir.toAbsolutePath().normalize()

    companion object {
        private const val DEFAULT_VALUES =
            "# Values & Preferences\n" +
                "Add any personal preferences, standing rules, or recurring details here.\n"
        private const val INLINE_VALUES_LIMIT_CHARS = 2000
        private const val MAX_AUTO_SKILL_CHARS = 2400
        private val GENERIC_PKG_SEGMENTS = setOf(
            "com", "org", "net", "io", "co", "in", "uk", "de", "page", "app", "apps", "android", "mobile", "client",
        )

        val STARTER_SKILLS: Map<String, String> = linkedMapOf(
            "expense-tracker.md" to """
                # Expense Tracker Playbook
                
                Use this workflow whenever logging, summarizing, or reconciling spending:
                1. **Data-first:** Query `data notifications --since 7d` and `data sms --limit 50` for debit/card/UPI alerts before opening banking apps.
                2. **Exact math:** Never do mental arithmetic on lists of amounts. Pipe JSON into `json sum <field>` or `awk`.
                3. **Ledger format:** Maintain `/memory/ledger/expenses.md` as a Markdown table:
                   `| Date | Merchant | Amount | Currency | Source | Category |`
                4. **Deduplicate:** Search `/memory/ledger/expenses.md` with `memory_search` before appending so repeat alerts are never double-counted.
                5. **Never transmit credentials:** If a banking app requires login/PIN/OTP, call `ask(mode="takeover")` immediately.
            """.trimIndent() + "\n",
            "travel-bookings.md" to """
                # Travel & Delivery Bookings Playbook
                
                Use this workflow to track flights, trains, hotels, and package deliveries:
                1. **Scan local feeds first:** Check `data notifications --since 14d`, `data sms --limit 50`, and `data calendar --days 30` for PNR codes, airline/hotel confirmations, and courier ETAs.
                2. **Single source of truth:** Maintain active trips and deliveries in `/memory/notes/travel.md` with confirmation code, carrier, date/time, terminal/gate, and current status.
                3. **Update surgically:** Use `edit` to update status lines (e.g. gate changes or delivery ETA updates) instead of rewriting the whole file.
                4. **Proactive alerts:** Only call `notify` for urgent changes (flight delay, gate change, or package out for delivery right now).
            """.trimIndent() + "\n",
            "morning-brief.md" to """
                # Morning Brief Playbook
                
                Use this workflow to prepare a concise, high-signal daily brief:
                1. **Gather inputs silently:**
                   - `data calendar --days 1` for today's meetings and events
                   - `data notifications --since 12h` and `data active_notifs` for overnight messages, deliveries, and alerts
                   - `data device` if battery or connectivity status is relevant
                   - Check `/memory/values.md` for standing preferences and focus priorities
                2. **Format crisply:** Deliver at most 5 scannable bullets grouped by Schedule, Action Items, and Deliveries/Alerts.
                3. **Zero clutter:** Skip promotional notifications, marketing SMS, and low-priority noise.
            """.trimIndent() + "\n",
        )
    }

    init {
        ensureLayout()
    }

    fun ensureLayout() {
        Files.createDirectories(root.resolve("notes"))
        Files.createDirectories(root.resolve("skills"))
        Files.createDirectories(root.resolve("scratch"))
        Files.createDirectories(root.resolve("ledger"))
        val values = root.resolve("values.md")
        if (!Files.exists(values)) {
            Files.write(values, DEFAULT_VALUES.toByteArray(StandardCharsets.UTF_8))
        }
    }

    fun resolveSafe(virtualPath: String): Path {
        val clean = virtualPath.trim().removePrefix("/memory/").removePrefix("/memory").removePrefix("/")
        val target = root.resolve(clean).normalize()
        if (!target.startsWith(root)) {
            throw SecurityException("Path escapes memory root: $virtualPath")
        }
        return target
    }

    fun readText(virtualPath: String): String {
        val p = resolveSafe(virtualPath)
        return if (Files.exists(p) && Files.isRegularFile(p)) {
            String(Files.readAllBytes(p), StandardCharsets.UTF_8)
        } else {
            ""
        }
    }

    fun writeText(virtualPath: String, content: String) {
        val p = resolveSafe(virtualPath)
        writeAtomic(p, content)
    }

    /**
     * Surgical search-and-replace inside `/memory/`.
     * Fails cleanly if the file does not exist, [oldText] is missing, or multiple matches exist without [replaceAll].
     */
    fun editText(
        virtualPath: String,
        oldText: String,
        newText: String,
        replaceAll: Boolean = false,
    ): String {
        if (oldText.isEmpty()) {
            return "ERROR: old_text must not be empty."
        }
        val p = resolveSafe(virtualPath)
        if (!Files.exists(p) || !Files.isRegularFile(p)) {
            return "ERROR: File not found: $virtualPath"
        }
        val existing = String(Files.readAllBytes(p), StandardCharsets.UTF_8)
        var occurrences = 0
        var searchFrom = 0
        while (true) {
            val idx = existing.indexOf(oldText, searchFrom)
            if (idx < 0) break
            occurrences++
            searchFrom = idx + oldText.length
        }
        if (occurrences == 0) {
            return "ERROR: old_text not found in $virtualPath. Read the file first to verify exact text."
        }
        if (occurrences > 1 && !replaceAll) {
            return "ERROR: old_text matched $occurrences locations in $virtualPath. Provide more surrounding context to make it unique, or set replace_all=true."
        }
        val updated = if (replaceAll) {
            existing.replace(oldText, newText)
        } else {
            existing.replaceFirst(oldText, newText)
        }
        writeAtomic(p, updated)
        val replacedCount = if (replaceAll) occurrences else 1
        return "Updated $virtualPath (replaced $replacedCount occurrence(s), ${updated.length} chars)."
    }

    /**
     * Case-insensitive line search across `/memory/`, returning `/memory/<rel>:<line>: <snippet>`.
     */
    fun search(query: String, pathPrefix: String = "", maxResults: Int = 20): String {
        val trimmedQuery = query.trim()
        if (trimmedQuery.isEmpty()) return "(empty search query)"
        val cleanPrefix = pathPrefix.trim()
            .removePrefix("/memory/")
            .removePrefix("/memory")
            .removePrefix("/")
        if (cleanPrefix.isNotEmpty()) {
            resolveSafe(cleanPrefix)
        }
        val limit = maxResults.coerceAtLeast(1)
        val includeScratch = cleanPrefix.startsWith("scratch")
        val hits = mutableListOf<String>()
        for (rel in listFiles(includeScratch = includeScratch)) {
            if (cleanPrefix.isNotEmpty() && !rel.startsWith(cleanPrefix)) continue
            val p = root.resolve(rel)
            val lines = try {
                Files.readAllLines(p, StandardCharsets.UTF_8)
            } catch (_: IOException) {
                continue
            }
            for ((idx, line) in lines.withIndex()) {
                if (line.contains(trimmedQuery, ignoreCase = true)) {
                    hits.add("/memory/$rel:${idx + 1}: ${line.trim().take(200)}")
                    if (hits.size >= limit) break
                }
            }
            if (hits.size >= limit) break
        }
        return if (hits.isEmpty()) {
            "(no matches for \"$trimmedQuery\")"
        } else {
            hits.joinToString("\n")
        }
    }

    /**
     * Finds a matching app playbook under `/memory/skills/<slug>.md` by matching filename slug
     * against normalized [appLabel] or [packageName] segments.
     */
    fun findMatchingSkill(packageName: String, appLabel: String): Pair<String, String>? {
        val pkg = packageName.trim()
        val label = appLabel.trim()
        if (pkg.isEmpty() && label.isEmpty()) return null

        val labelSlug = normalizeSlug(label)
        val labelCompact = normalizeCompact(label)
        val pkgSlug = normalizeSlug(pkg)
        val labelWords = labelSlug.split('-').filter { it.length >= 3 }.toSet()
        val pkgSegments = pkg.lowercase(Locale.ROOT)
            .split('.', '_', '-')
            .filter { it.length >= 3 && it !in GENERIC_PKG_SEGMENTS }
            .toSet()

        val skillFiles = listFiles(includeScratch = false)
            .filter { it.startsWith("skills/") && it.endsWith(".md") }

        var bestMatch: Pair<Int, String>? = null
        for (rel in skillFiles) {
            val fileSlug = rel.removePrefix("skills/").removeSuffix(".md")
            val norm = normalizeSlug(fileSlug)
            val compact = normalizeCompact(fileSlug)
            if (norm.isEmpty()) continue

            val score = when {
                labelSlug.isNotEmpty() && (norm == labelSlug || compact == labelCompact) -> 100
                pkgSlug.isNotEmpty() && norm == pkgSlug -> 95
                norm in pkgSegments || compact in pkgSegments -> 80
                norm in labelWords || compact in labelWords -> 70
                else -> 0
            }
            if (score > 0 && (bestMatch == null || score > bestMatch.first)) {
                bestMatch = score to rel
            }
        }
        val matchedRel = bestMatch?.second ?: return null
        val content = readText(matchedRel).trim()
        if (content.isEmpty()) return null
        return "/memory/$matchedRel" to content.take(MAX_AUTO_SKILL_CHARS)
    }

    /**
     * Installs one of the built-in [STARTER_SKILLS] playbooks into `/memory/skills/<slug>.md`.
     */
    fun installStarterSkill(slug: String): Boolean {
        val clean = slug.trim().removePrefix("/memory/skills/").removePrefix("skills/")
        val key = if (clean.endsWith(".md")) clean else "$clean.md"
        val content = STARTER_SKILLS[key] ?: return false
        writeText("skills/$key", content)
        return true
    }

    private fun writeAtomic(target: Path, content: String) {
        Files.createDirectories(target.parent)
        val tmp = target.parent.resolve("${target.fileName}.tmp")
        Files.write(tmp, content.toByteArray(StandardCharsets.UTF_8))
        try {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun normalizeSlug(raw: String): String =
        raw.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]+"), "-").trim('-')

    private fun normalizeCompact(raw: String): String =
        raw.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]"), "")

    fun delete(virtualPath: String): Boolean {
        val p = resolveSafe(virtualPath)
        return Files.exists(p) && Files.isRegularFile(p) && Files.deleteIfExists(p)
    }

    fun listFiles(includeScratch: Boolean = false): List<String> {
        ensureLayout()
        val out = mutableListOf<String>()
        Files.walk(root).use { stream ->
            stream.filter { Files.isRegularFile(it) }
                .sorted()
                .forEach { p ->
                    val rel = root.relativize(p).toString().replace('\\', '/')
                    if (includeScratch || !rel.startsWith("scratch/")) {
                        out.add(rel)
                    }
                }
        }
        return out
    }

    /**
     * Builds startup memory context for the system prompt:
     * - Inlines `values.md` directly when small (avoids Turn-1 `cat /memory/values.md` boilerplate).
     * - Lists durable markdown notes with their first `# Heading`.
     */
    fun buildStartupContext(): String {
        ensureLayout()
        val sb = StringBuilder()
        val valuesText = readText("values.md").trim()
        if (valuesText.isNotEmpty() && valuesText.length <= INLINE_VALUES_LIMIT_CHARS) {
            sb.append("### /memory/values.md\n").append(valuesText).append("\n\n")
        }
        val allMd = listFiles(includeScratch = false).filter { it.endsWith(".md") && it != "values.md" }
        val skills = allMd.filter { it.startsWith("skills/") }
        val notes = allMd.filter { !it.startsWith("skills/") }
        if (skills.isNotEmpty()) {
            sb.append("Saved app skills:\n")
            for (rel in skills) {
                val title = firstHeading(root.resolve(rel))
                sb.append("- /memory/").append(rel)
                if (!title.isNullOrBlank()) sb.append(": ").append(title)
                sb.append('\n')
            }
            sb.append('\n')
        }
        if (notes.isEmpty()) {
            sb.append("Durable notes: (none yet — save reusable facts to /memory/notes/<topic>.md)")
        } else {
            sb.append("Durable notes:\n")
            for (rel in notes) {
                val title = firstHeading(root.resolve(rel))
                sb.append("- /memory/").append(rel)
                if (!title.isNullOrBlank()) sb.append(": ").append(title)
                sb.append('\n')
            }
        }
        return sb.toString().trim()
    }

    private fun firstHeading(p: Path): String? = try {
        Files.readAllLines(p, StandardCharsets.UTF_8)
            .firstOrNull { it.startsWith("# ") }
            ?.removePrefix("# ")
            ?.trim()
    } catch (_: IOException) {
        null
    }

    fun exportZip(out: OutputStream): Int {
        ensureLayout()
        var count = 0
        ZipOutputStream(out).use { zos ->
            for (rel in listFiles(includeScratch = true)) {
                val p = root.resolve(rel)
                zos.putNextEntry(ZipEntry("memory/$rel"))
                Files.copy(p, zos)
                zos.closeEntry()
                count++
            }
        }
        return count
    }
}
