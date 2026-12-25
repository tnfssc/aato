package page.sharath.aato.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.regex.PatternSyntaxException

enum class TriggerType {
    NOTIFICATION,
    DAILY_SCHEDULE,
}

data class RoutineRule(
    val id: String,
    val name: String,
    val description: String,
    val enabled: Boolean,
    val triggerType: TriggerType,
    val packageFilter: String = "",
    val textPattern: String = "",
    val scheduleHour: Int = 8,
    val scheduleMinute: Int = 0,
    val promptTemplate: String,
    val cooldownMinutes: Int = 15,
    val quietMode: Boolean = true,
    val lastTriggeredAtMs: Long = 0L,
)

/**
 * Pure-JVM proactive routines store & matching engine.
 * Persists user-editable notification and daily schedule triggers atomically as JSON.
 */
class RoutineStore(private val file: File) {
    private val lock = Any()
    private val rules = mutableListOf<RoutineRule>()

    companion object {
        const val ID_NIGHTLY_DREAM = "nightly-dream"

        fun defaultStarterRoutines(): List<RoutineRule> = listOf(
            RoutineRule(
                id = ID_NIGHTLY_DREAM,
                name = "Nightly Dream & Memory Consolidation (2:00 AM)",
                description = "Reflects on today's chats, tool calls, and /memory every night to distill durable memories, refine app skills, and improve repeated workflows.",
                enabled = true,
                triggerType = TriggerType.DAILY_SCHEDULE,
                scheduleHour = 2,
                scheduleMinute = 0,
                promptTemplate = """
It is time for your nightly dream & memory consolidation pass. Reflect quietly on everything you did over the past 24 hours and make yourself sharper for tomorrow. Do NOT open any apps or disturb the user.

1. **Orient:** Inspect `/memory/` (`ls -la /memory`, `read /memory/values.md`, check `/memory/skills/` and `/memory/notes/`).
2. **Review today's full history & tool calls:** Run `history recent --since 24h` and `history tools --since 24h`. For any multi-step, tricky, or repeated chat thread, inspect the full transcript with `history show <chatId>` or `history search <topic>`.
3. **Consolidate durable memory:**
   - Distill lasting user preferences, facts, contacts, habits, and corrections into `/memory/values.md` and focused `/memory/notes/<topic>.md` files.
   - Deduplicate, merge, and prune stale or contradictory notes so `/memory/` stays crisp and accurate.
4. **Create & upgrade skills (`/memory/skills/<app>.md`):**
   - Wherever you see repeated workflows, retries, wrong taps, or multi-step processes that worked well, write or refine a concise playbook in `/memory/skills/<app>.md` (exact package name, fast UI shortcuts, gotchas to avoid) so future runs succeed faster in fewer steps.
5. **Log reflection:** Append a concise dated entry to `/memory/notes/dream-log.md` summarizing what memories and skills you created or updated, then finish quietly with `done`.
                """.trimIndent(),
                cooldownMinutes = 1200,
                quietMode = true,
            ),
            RoutineRule(
                id = "auto-expense-logger",
                name = "Auto Expense Logger",
                description = "Captures bank, card, and UPI debit alerts into /memory/ledger/expenses.md.",
                enabled = false,
                triggerType = TriggerType.NOTIFICATION,
                packageFilter = "",
                textPattern = "(debited|spent|charged|paid|payment of|purchase of|transaction).*(₹|rs\\.?|\\$|€|£|aed|usd|inr)\\s*[0-9]|[0-9]+(?:[.,][0-9]+)?\\s*(usd|inr|aed|eur|gbp)",
                promptTemplate = "A new payment alert arrived from {{app}}.\nTitle: {{title}}\nText: {{text}}\n\nExtract date, merchant, amount, and currency. Deduplicate with memory_search, then append one clean row to /memory/ledger/expenses.md without opening any apps.",
                cooldownMinutes = 2,
                quietMode = true,
            ),
            RoutineRule(
                id = "delivery-flight-tracker",
                name = "Delivery & Flight Tracker",
                description = "Tracks courier ETAs, shipments, and flight gate/delay alerts in /memory/notes/travel.md.",
                enabled = false,
                triggerType = TriggerType.NOTIFICATION,
                packageFilter = "",
                textPattern = "(out for delivery|arriving today|shipped|delivered|flight|boarding|gate|delayed|pnr)",
                promptTemplate = "A delivery or travel alert arrived from {{app}}.\nTitle: {{title}}\nText: {{text}}\n\nUpdate /memory/notes/travel.md with the latest status, tracking or flight code, and ETA. Only call notify if urgent.",
                cooldownMinutes = 10,
                quietMode = true,
            ),
            RoutineRule(
                id = "morning-brief",
                name = "Morning Brief (8:00 AM)",
                description = "Delivers a crisp 5-bullet summary of today's calendar events and important overnight alerts.",
                enabled = false,
                triggerType = TriggerType.DAILY_SCHEDULE,
                scheduleHour = 8,
                scheduleMinute = 0,
                promptTemplate = "Prepare my morning brief. Check `data calendar --days 1`, `data notifications --since 12h`, `data active_notifs`, and /memory/values.md, then present a crisp 5-bullet summary.",
                cooldownMinutes = 720,
                quietMode = false,
            ),
        )
    }

    init {
        loadOrSeed()
    }

    fun list(): List<RoutineRule> = synchronized(lock) { rules.toList() }

    fun get(id: String): RoutineRule? = synchronized(lock) { rules.firstOrNull { it.id == id } }

    fun upsert(rule: RoutineRule): RoutineRule = synchronized(lock) {
        val idx = rules.indexOfFirst { it.id == rule.id }
        if (idx >= 0) {
            rules[idx] = rule
        } else {
            rules.add(rule)
        }
        persistLocked()
        rule
    }

    fun setEnabled(id: String, enabled: Boolean): Boolean = synchronized(lock) {
        val idx = rules.indexOfFirst { it.id == id }
        if (idx < 0) return false
        rules[idx] = rules[idx].copy(enabled = enabled)
        persistLocked()
        true
    }

    fun delete(id: String): Boolean = synchronized(lock) {
        val removed = rules.removeAll { it.id == id }
        if (removed) persistLocked()
        removed
    }

    fun markTriggered(id: String, nowMs: Long = System.currentTimeMillis()): Boolean = synchronized(lock) {
        val idx = rules.indexOfFirst { it.id == id }
        if (idx < 0) return false
        rules[idx] = rules[idx].copy(lastTriggeredAtMs = nowMs)
        persistLocked()
        true
    }

    /**
     * Evaluates enabled [TriggerType.NOTIFICATION] rules against an incoming notification,
     * enforcing [RoutineRule.cooldownMinutes] and optional [RoutineRule.packageFilter],
     * and renders `{{app}}`, `{{title}}`, and `{{text}}` placeholders in [RoutineRule.promptTemplate].
     */
    fun matchNotification(
        pkg: String,
        appLabel: String,
        title: String,
        text: String,
        nowMs: Long = System.currentTimeMillis(),
    ): List<Pair<RoutineRule, String>> = synchronized(lock) {
        val haystack = "$title\n$text"
        val displayApp = appLabel.ifBlank { pkg }
        val matched = mutableListOf<Pair<RoutineRule, String>>()

        for (rule in rules) {
            if (!rule.enabled || rule.triggerType != TriggerType.NOTIFICATION) continue
            if (isInCooldown(rule, nowMs)) continue
            if (!matchesPackageFilter(rule.packageFilter, pkg, appLabel)) continue
            if (!matchesTextPattern(rule.textPattern, haystack)) continue

            val rendered = renderTemplate(rule.promptTemplate, displayApp, pkg, title, text)
            matched.add(rule to rendered)
        }
        matched
    }

    /**
     * Evaluates enabled [TriggerType.DAILY_SCHEDULE] rules matching [hour]:[minute] outside cooldown.
     */
    fun dueScheduledRoutines(
        hour: Int,
        minute: Int,
        nowMs: Long = System.currentTimeMillis(),
    ): List<Pair<RoutineRule, String>> = synchronized(lock) {
        rules.filter { rule ->
            rule.enabled &&
                rule.triggerType == TriggerType.DAILY_SCHEDULE &&
                rule.scheduleHour == hour &&
                rule.scheduleMinute == minute &&
                !isInCooldown(rule, nowMs)
        }.map { rule ->
            rule to rule.promptTemplate
        }
    }

    private fun isInCooldown(rule: RoutineRule, nowMs: Long): Boolean {
        if (rule.lastTriggeredAtMs <= 0L || rule.cooldownMinutes <= 0) return false
        val cooldownMs = rule.cooldownMinutes * 60_000L
        return (nowMs - rule.lastTriggeredAtMs) in 0 until cooldownMs
    }

    private fun matchesPackageFilter(filter: String, pkg: String, appLabel: String): Boolean {
        if (filter.isBlank()) return true
        val tokens = filter.split(',', ';', '|').map { it.trim() }.filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return true
        return tokens.any { token ->
            pkg.contains(token, ignoreCase = true) || appLabel.contains(token, ignoreCase = true)
        }
    }

    private fun matchesTextPattern(pattern: String, haystack: String): Boolean {
        if (pattern.isBlank()) return true
        return try {
            Regex(pattern, RegexOption.IGNORE_CASE).containsMatchIn(haystack)
        } catch (_: PatternSyntaxException) {
            haystack.contains(pattern, ignoreCase = true)
        }
    }

    private fun renderTemplate(
        template: String,
        app: String,
        pkg: String,
        title: String,
        text: String,
    ): String = template
        .replace("{{app}}", app)
        .replace("{{package}}", pkg)
        .replace("{{title}}", title)
        .replace("{{text}}", text)

    private fun seededMarkerFile(): File = File(file.parentFile, ".aato_seeded_routines")

    private fun readSeededBuiltins(): MutableSet<String> {
        val marker = seededMarkerFile()
        if (!marker.isFile) return mutableSetOf()
        return runCatching {
            marker.readLines(StandardCharsets.UTF_8)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toMutableSet()
        }.getOrElse { mutableSetOf() }
    }

    private fun writeSeededBuiltins(ids: Set<String>) {
        runCatching {
            file.parentFile?.mkdirs()
            seededMarkerFile().writeText(ids.sorted().joinToString("\n") + "\n", StandardCharsets.UTF_8)
        }
    }

    private fun loadOrSeed() {
        synchronized(lock) {
            val seeded = readSeededBuiltins()
            if (!file.exists()) {
                val starters = defaultStarterRoutines()
                rules.clear()
                rules.addAll(starters)
                seeded.addAll(starters.map { it.id })
                persistLocked()
                writeSeededBuiltins(seeded)
                return
            }
            val parsed = runCatching {
                val raw = file.readText(StandardCharsets.UTF_8).trim()
                if (raw.isEmpty()) return@runCatching emptyList()
                val arr = JSONArray(raw)
                buildList {
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        add(fromJson(obj))
                    }
                }
            }.getOrElse { emptyList() }
            rules.clear()
            rules.addAll(parsed)

            // One-time upgrade migration: seed newly introduced default-enabled routines (e.g. Nightly Dream)
            // without ever re-adding a routine the user later deleted or disabled.
            var mutated = false
            val existingIds = rules.map { it.id }.toSet()
            for (starter in defaultStarterRoutines()) {
                if (starter.enabled && starter.id !in existingIds && starter.id !in seeded) {
                    rules.add(0, starter)
                    seeded.add(starter.id)
                    mutated = true
                }
            }
            if (mutated) {
                persistLocked()
                writeSeededBuiltins(seeded)
            }
        }
    }

    private fun persistLocked() {
        val arr = JSONArray()
        for (rule in rules) {
            arr.put(toJson(rule))
        }
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(arr.toString(2), StandardCharsets.UTF_8)
        val tmpPath = tmp.toPath()
        val targetPath = file.toPath()
        try {
            Files.move(tmpPath, targetPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(tmpPath, targetPath, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun toJson(rule: RoutineRule): JSONObject = JSONObject()
        .put("id", rule.id)
        .put("name", rule.name)
        .put("description", rule.description)
        .put("enabled", rule.enabled)
        .put("triggerType", rule.triggerType.name)
        .put("packageFilter", rule.packageFilter)
        .put("textPattern", rule.textPattern)
        .put("scheduleHour", rule.scheduleHour)
        .put("scheduleMinute", rule.scheduleMinute)
        .put("promptTemplate", rule.promptTemplate)
        .put("cooldownMinutes", rule.cooldownMinutes)
        .put("quietMode", rule.quietMode)
        .put("lastTriggeredAtMs", rule.lastTriggeredAtMs)

    private fun fromJson(obj: JSONObject): RoutineRule {
        val typeName = obj.optString("triggerType", TriggerType.NOTIFICATION.name)
        val triggerType = runCatching { TriggerType.valueOf(typeName) }.getOrDefault(TriggerType.NOTIFICATION)
        return RoutineRule(
            id = obj.optString("id", ""),
            name = obj.optString("name", ""),
            description = obj.optString("description", ""),
            enabled = obj.optBoolean("enabled", false),
            triggerType = triggerType,
            packageFilter = obj.optString("packageFilter", ""),
            textPattern = obj.optString("textPattern", ""),
            scheduleHour = obj.optInt("scheduleHour", 8),
            scheduleMinute = obj.optInt("scheduleMinute", 0),
            promptTemplate = obj.optString("promptTemplate", ""),
            cooldownMinutes = obj.optInt("cooldownMinutes", 15),
            quietMode = obj.optBoolean("quietMode", true),
            lastTriggeredAtMs = obj.optLong("lastTriggeredAtMs", 0L),
        )
    }
}
