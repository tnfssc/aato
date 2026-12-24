package page.sharath.aato.data

import org.json.JSONArray
import org.json.JSONObject
import page.sharath.aato.core.PolicyGuard
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Local append-only notification ledger (`/memory/ledger/notifications.jsonl`).
 *
 * Lazily hydrates an in-memory `ArrayDeque<Record>(MAX_RECORDS)` on first access so `query()` runs
 * in `<0.2ms` with zero full-file reads, while appends and atomic trims execute on a dedicated
 * single-thread IO executor.
 */
class NotificationLedger(
    private val file: File,
    private val policy: PolicyGuard,
) {
    data class Record(
        val ts: Long,
        val pkg: String,
        val app: String,
        val title: String,
        val text: String,
    )

    companion object {
        private const val MAX_RECORDS = 1500
    }

    private val records = ArrayDeque<Record>(MAX_RECORDS)
    private val recentKeys = ArrayDeque<String>(64)
    private val ioExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "aato-ledger-io").apply { isDaemon = true }
    }

    @Volatile
    private var hydrated: Boolean = false

    private var diskLineEstimate: Int = 0

    @Synchronized
    private fun ensureHydrated() {
        if (hydrated) return
        hydrated = true
        if (!file.exists()) {
            diskLineEstimate = 0
            return
        }
        val lines = runCatching { file.readLines() }.getOrDefault(emptyList())
        diskLineEstimate = lines.size
        val start = (lines.size - MAX_RECORDS).coerceAtLeast(0)
        for (i in start until lines.size) {
            val o = runCatching { JSONObject(lines[i]) }.getOrNull() ?: continue
            val rec = Record(
                ts = o.optLong("ts", 0L),
                pkg = o.optString("pkg"),
                app = o.optString("app"),
                title = o.optString("title"),
                text = o.optString("text"),
            )
            records.addLast(rec)
            val sig = "${rec.pkg}|${rec.title}|${rec.text}"
            recentKeys.addLast(sig)
            while (recentKeys.size > 60) recentKeys.removeFirst()
        }
    }

    @Synchronized
    fun record(pkg: String, appLabel: String, title: String, text: String, ts: Long = System.currentTimeMillis()) {
        if (policy.isBlocked(pkg)) return
        ensureHydrated()

        val cleanTitle = policy.redactSensitiveText(title.trim())
        val cleanText = policy.redactSensitiveText(text.trim()).take(600)
        if (cleanTitle.isEmpty() && cleanText.isEmpty()) return

        // Dedup rapid re-posts & active-notification seeding (same app + title + text within recent window)
        val sig = "$pkg|$cleanTitle|$cleanText"
        if (recentKeys.contains(sig)) return
        recentKeys.addLast(sig)
        while (recentKeys.size > 60) recentKeys.removeFirst()

        val rec = Record(
            ts = ts,
            pkg = pkg,
            app = appLabel.ifBlank { pkg },
            title = cleanTitle,
            text = cleanText,
        )
        records.addLast(rec)
        while (records.size > MAX_RECORDS) {
            records.removeFirst()
        }
        diskLineEstimate++

        if (diskLineEstimate > MAX_RECORDS + 200) {
            val snapshot = records.toList()
            diskLineEstimate = snapshot.size
            ioExecutor.execute { rewriteTrimmed(snapshot) }
        } else {
            val line = serializeRecord(rec)
            ioExecutor.execute {
                runCatching {
                    file.parentFile?.mkdirs()
                    file.appendText(line + "\n")
                }
            }
        }
    }

    @Synchronized
    fun query(sinceMs: Long? = null, appQuery: String? = null, textQuery: String? = null, limit: Int = 60): List<Record> {
        ensureHydrated()
        if (records.isEmpty()) return emptyList()
        val out = mutableListOf<Record>()
        for (i in records.size - 1 downTo 0) {
            val r = records[i]
            if (sinceMs != null && r.ts < sinceMs) continue
            if (!appQuery.isNullOrBlank() &&
                !r.app.contains(appQuery, ignoreCase = true) &&
                !r.pkg.contains(appQuery, ignoreCase = true)
            ) continue
            if (!textQuery.isNullOrBlank() &&
                !r.title.contains(textQuery, ignoreCase = true) &&
                !r.text.contains(textQuery, ignoreCase = true)
            ) continue
            out.add(r)
            if (out.size >= limit) break
        }
        return out
    }

    @Synchronized
    fun count(): Int {
        ensureHydrated()
        return records.size
    }

    fun flushSync() {
        runCatching { ioExecutor.submit {}.get(3, TimeUnit.SECONDS) }
    }

    fun formatJson(records: List<Record>): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
        val arr = JSONArray()
        for (r in records) {
            arr.put(
                JSONObject()
                    .put("time", fmt.format(Date(r.ts)))
                    .put("app", r.app)
                    .put("pkg", r.pkg)
                    .put("title", r.title)
                    .put("text", r.text)
            )
        }
        return arr.toString(2)
    }

    private fun serializeRecord(r: Record): String = JSONObject()
        .put("ts", r.ts)
        .put("pkg", r.pkg)
        .put("app", r.app)
        .put("title", r.title)
        .put("text", r.text)
        .toString()

    private fun rewriteTrimmed(snapshot: List<Record>) {
        runCatching {
            file.parentFile?.mkdirs()
            val payload = snapshot.joinToString("\n") { serializeRecord(it) } +
                if (snapshot.isNotEmpty()) "\n" else ""
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(payload)
            if (!tmp.renameTo(file)) {
                file.writeText(payload)
                tmp.delete()
            }
        }
    }
}
