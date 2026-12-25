package page.sharath.aato.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Pure-JVM CLI for inspecting and searching Aato's complete conversation & tool-call history
 * across ALL threads (`files/chats/index.json`, `<chatId>/messages.json`, `<chatId>/stream.json`).
 *
 * Designed for both interactive recall, MCP remote inspection (`cli("history ...")`), and the
 * Nightly Dream & Memory Consolidation routine so Aato can reflect on past chats, tool calls,
 * failures, and repeated workflows to build durable memories and reusable app skills.
 */
object ChatHistoryCli {
    private val TS_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT)
        .withZone(ZoneId.systemDefault())

    data class ThreadSummary(
        val id: String,
        val title: String,
        val createdAtMs: Long,
        val updatedAtMs: Long,
        val preview: String,
        val lastTargetPackage: String,
        val messageCount: Int,
        val toolCallCount: Int,
        val messagesFile: File,
        val streamFile: File,
    )

    data class ToolCallRecord(
        val chatId: String,
        val chatTitle: String,
        val updatedAtMs: Long,
        val msgIndex: Int,
        val callId: String,
        val toolName: String,
        val arguments: String,
        val resultPreview: String,
    )

    fun dispatch(
        chatsRoot: File,
        args: List<String>,
        currentChatId: String? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): SandboxExecutor.ExecResult {
        if (args.isEmpty()) {
            return SandboxExecutor.ExecResult(
                stdout = "",
                stderr = usageText(),
                exitCode = 1,
            )
        }
        val sub = args[0].lowercase(Locale.ROOT)
        val rest = args.drop(1)
        val flags = mutableMapOf<String, String>()
        val pos = mutableListOf<String>()
        var i = 0
        while (i < rest.size) {
            val a = rest[i]
            when (a) {
                "--tools", "--tools-only", "--raw", "--all" -> flags[a.removePrefix("--")] = "true"
                "--since", "--limit", "--offset", "--chat", "--tool" -> {
                    if (i + 1 < rest.size) {
                        flags[a.removePrefix("--")] = rest[++i]
                    }
                }
                else -> pos.add(a)
            }
            i++
        }

        val sinceMs = flags["since"]?.let { parseDurationMs(it) }?.let { nowMs - it }
        val limit = flags["limit"]?.toIntOrNull()?.coerceIn(1, 500)
        val offset = flags["offset"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0

        return try {
            when (sub) {
                "list", "ls", "threads" -> handleList(chatsRoot, currentChatId, sinceMs, limit ?: 30)
                "show", "read", "cat" -> {
                    val target = pos.firstOrNull()
                        ?: return SandboxExecutor.ExecResult("", "Usage: history show <chatId|latest|current> [--tools] [--raw] [--limit 80] [--offset 0]\n", 1)
                    handleShow(
                        chatsRoot = chatsRoot,
                        target = target,
                        currentChatId = currentChatId,
                        toolsOnly = flags["tools"] == "true" || flags["tools-only"] == "true",
                        raw = flags["raw"] == "true",
                        limit = limit ?: 80,
                        offset = offset,
                    )
                }
                "search", "grep", "find" -> {
                    val query = pos.joinToString(" ").trim()
                    if (query.isEmpty()) {
                        SandboxExecutor.ExecResult("", "Usage: history search <query...> [--chat <chatId>] [--since 7d] [--tools-only] [--limit 30]\n", 1)
                    } else {
                        handleSearch(
                            chatsRoot = chatsRoot,
                            query = query,
                            chatFilter = resolveChatAlias(chatsRoot, flags["chat"], currentChatId),
                            sinceMs = sinceMs,
                            toolsOnly = flags["tools"] == "true" || flags["tools-only"] == "true",
                            limit = limit ?: 30,
                        )
                    }
                }
                "tools", "calls" -> handleTools(
                    chatsRoot = chatsRoot,
                    chatFilter = resolveChatAlias(chatsRoot, flags["chat"] ?: pos.firstOrNull(), currentChatId),
                    toolNameFilter = flags["tool"],
                    sinceMs = sinceMs,
                    limit = limit ?: 50,
                )
                "recent", "digest" -> handleRecent(
                    chatsRoot = chatsRoot,
                    sinceMs = sinceMs ?: (nowMs - 24 * 3_600_000L),
                    limit = limit ?: 30,
                )
                "help", "-h", "--help" -> SandboxExecutor.ExecResult(usageText())
                else -> SandboxExecutor.ExecResult("", "Unknown history subcommand: $sub\n${usageText()}", 1)
            }
        } catch (t: Throwable) {
            SandboxExecutor.ExecResult("", "history error: ${t.message ?: t.javaClass.simpleName}\n", 1)
        }
    }

    private fun usageText(): String = buildString {
        appendLine("Usage: history <list|show|search|tools|recent> [options]")
        appendLine("  history list [--since 24h|7d] [--limit 30]")
        appendLine("  history show <chatId|latest|current> [--tools] [--raw] [--limit 80] [--offset 0]")
        appendLine("  history search <query...> [--chat <id>] [--since 7d] [--tools-only] [--limit 30]")
        appendLine("  history tools [--chat <id>] [--tool <name>] [--since 24h] [--limit 50]")
        appendLine("  history recent [--since 24h] [--limit 30]")
    }

    private fun handleList(
        chatsRoot: File,
        currentChatId: String?,
        sinceMs: Long?,
        limit: Int,
    ): SandboxExecutor.ExecResult {
        val threads = loadAllThreads(chatsRoot)
            .filter { sinceMs == null || it.updatedAtMs >= sinceMs }
            .take(limit)
        if (threads.isEmpty()) {
            return SandboxExecutor.ExecResult("(no chat threads found)\n")
        }
        val sb = StringBuilder()
        sb.appendLine("# Chat Threads (${threads.size})")
        for (t in threads) {
            val marker = if (!currentChatId.isNullOrBlank() && t.id == currentChatId) " [CURRENT]" else ""
            val pkgPart = if (t.lastTargetPackage.isNotBlank()) " · app=${t.lastTargetPackage}" else ""
            sb.appendLine(
                "- ${t.id}$marker | ${formatTs(t.updatedAtMs)} | \"${t.title}\" | msgs=${t.messageCount} tools=${t.toolCallCount}$pkgPart",
            )
            if (t.preview.isNotBlank()) {
                sb.appendLine("  preview: ${compactOneLine(t.preview, 140)}")
            }
        }
        return SandboxExecutor.ExecResult(sb.toString())
    }

    private fun handleShow(
        chatsRoot: File,
        target: String,
        currentChatId: String?,
        toolsOnly: Boolean,
        raw: Boolean,
        limit: Int,
        offset: Int,
    ): SandboxExecutor.ExecResult {
        val threads = loadAllThreads(chatsRoot)
        val resolvedId = resolveChatAlias(chatsRoot, target, currentChatId)
        val thread = threads.firstOrNull { it.id == resolvedId }
            ?: threads.firstOrNull { it.id.startsWith(target, ignoreCase = true) || it.title.contains(target, ignoreCase = true) }
            ?: return SandboxExecutor.ExecResult("", "Chat thread not found: $target\n", 1)

        if (raw) {
            if (!thread.messagesFile.isFile) {
                return SandboxExecutor.ExecResult("[]\n")
            }
            return SandboxExecutor.ExecResult(thread.messagesFile.readText(StandardCharsets.UTF_8).trimEnd() + "\n")
        }

        val msgs = readMessagesArray(thread.messagesFile)
        val sb = StringBuilder()
        sb.appendLine("# Thread: ${thread.id} — \"${thread.title}\" (updated ${formatTs(thread.updatedAtMs)})")
        if (msgs.length() == 0) {
            val streamEntries = readStreamArray(thread.streamFile)
            if (streamEntries.length() == 0) {
                sb.appendLine("(empty thread)")
                return SandboxExecutor.ExecResult(sb.toString())
            }
            sb.appendLine("(stream entries only; ${streamEntries.length()} items)")
            val end = (offset + limit).coerceAtMost(streamEntries.length())
            for (idx in offset until end) {
                val e = streamEntries.optJSONObject(idx) ?: continue
                val kind = e.optString("kind", "ENTRY")
                val ts = e.optLong("ts", 0L)
                val title = e.optString("title", "")
                val body = e.optString("body", "")
                sb.appendLine("[$idx] ${formatTs(ts)} [$kind] ${compactOneLine("$title $body", 320)}")
            }
            return SandboxExecutor.ExecResult(sb.toString())
        }

        // Collect renderable rows (skipping huge static system prompt at index 0)
        val rows = mutableListOf<String>()
        for (idx in 0 until msgs.length()) {
            val m = msgs.optJSONObject(idx) ?: continue
            val role = m.optString("role", "")
            if (role == "system") continue
            val tcArr = m.optJSONArray("tool_calls")
            val hasToolCalls = tcArr != null && tcArr.length() > 0

            if (toolsOnly && role != "tool" && !hasToolCalls) continue

            when (role) {
                "user" -> {
                    val text = extractMessageText(m)
                    rows.add("[#$idx USER] ${compactMultiLine(text, 600)}")
                }
                "assistant" -> {
                    val text = extractMessageText(m)
                    val lines = mutableListOf<String>()
                    if (!toolsOnly && text.isNotBlank()) {
                        lines.add("[#$idx ASSISTANT] ${compactMultiLine(text, 600)}")
                    }
                    if (tcArr != null && tcArr.length() > 0) {
                        for (j in 0 until tcArr.length()) {
                            val tc = tcArr.optJSONObject(j) ?: continue
                            val fn = tc.optJSONObject("function")
                            val name = fn?.optString("name").orEmpty().ifBlank { tc.optString("name", "tool") }
                            val argsStr = fn?.optString("arguments").orEmpty().ifBlank { tc.optString("arguments", "") }
                            val cid = tc.optString("id", "")
                            val idTag = if (cid.isNotBlank()) " id=${cid.take(12)}" else ""
                            lines.add("[#$idx TOOL_CALL$idTag] $name(${compactOneLine(argsStr, 360)})")
                        }
                    }
                    if (lines.isNotEmpty()) rows.add(lines.joinToString("\n"))
                }
                "tool" -> {
                    val cid = m.optString("tool_call_id", "")
                    val idTag = if (cid.isNotBlank()) " id=${cid.take(12)}" else ""
                    val content = extractMessageText(m)
                    rows.add("[#$idx TOOL_RESULT$idTag] ${compactMultiLine(content, 480)}")
                }
                else -> {
                    val content = extractMessageText(m)
                    if (content.isNotBlank()) rows.add("[#$idx $role] ${compactMultiLine(content, 400)}")
                }
            }
        }

        val total = rows.size
        val slice = rows.drop(offset).take(limit)
        sb.appendLine("Showing ${slice.size} of $total entries (offset=$offset):")
        for (r in slice) {
            sb.appendLine(r)
        }
        if (offset + slice.size < total) {
            sb.appendLine("... (${total - (offset + slice.size)} more entries; re-run with --offset ${offset + slice.size})")
        }
        return SandboxExecutor.ExecResult(sb.toString())
    }

    private fun handleSearch(
        chatsRoot: File,
        query: String,
        chatFilter: String?,
        sinceMs: Long?,
        toolsOnly: Boolean,
        limit: Int,
    ): SandboxExecutor.ExecResult {
        val regex = runCatching { Regex(query, RegexOption.IGNORE_CASE) }.getOrNull()
        fun matches(text: String): Boolean {
            if (text.isEmpty()) return false
            return if (regex != null) regex.containsMatchIn(text) else text.contains(query, ignoreCase = true)
        }

        val threads = loadAllThreads(chatsRoot)
            .filter { chatFilter == null || it.id == chatFilter }
            .filter { sinceMs == null || it.updatedAtMs >= sinceMs }

        val hits = mutableListOf<String>()
        for (thread in threads) {
            if (hits.size >= limit) break
            val msgs = readMessagesArray(thread.messagesFile)
            var foundInMessages = false
            for (idx in 0 until msgs.length()) {
                if (hits.size >= limit) break
                val m = msgs.optJSONObject(idx) ?: continue
                val role = m.optString("role", "")
                if (role == "system") continue

                val tcArr = m.optJSONArray("tool_calls")
                if (tcArr != null && tcArr.length() > 0) {
                    for (j in 0 until tcArr.length()) {
                        if (hits.size >= limit) break
                        val tc = tcArr.optJSONObject(j) ?: continue
                        val fn = tc.optJSONObject("function")
                        val name = fn?.optString("name").orEmpty().ifBlank { tc.optString("name", "tool") }
                        val argsStr = fn?.optString("arguments").orEmpty().ifBlank { tc.optString("arguments", "") }
                        val combined = "$name($argsStr)"
                        if (matches(combined)) {
                            foundInMessages = true
                            hits.add(
                                "[${thread.id} | \"${thread.title}\" | #$idx TOOL_CALL] ${snippetAround(combined, query, 220)}",
                            )
                        }
                    }
                }

                if (toolsOnly && role != "tool") continue
                val text = extractMessageText(m)
                if (matches(text)) {
                    foundInMessages = true
                    val tag = if (role == "tool") "TOOL_RESULT" else role.uppercase(Locale.ROOT)
                    hits.add(
                        "[${thread.id} | \"${thread.title}\" | #$idx $tag] ${snippetAround(text, query, 220)}",
                    )
                }
            }

            // Fallback/supplemental match against stream.json (e.g. if messages.json wasn't persisted yet)
            if (!foundInMessages && !toolsOnly && hits.size < limit) {
                val streamArr = readStreamArray(thread.streamFile)
                for (idx in 0 until streamArr.length()) {
                    if (hits.size >= limit) break
                    val e = streamArr.optJSONObject(idx) ?: continue
                    val kind = e.optString("kind", "")
                    val combined = "${e.optString("title", "")} ${e.optString("body", "")}".trim()
                    if (matches(combined)) {
                        hits.add(
                            "[${thread.id} | \"${thread.title}\" | stream#$idx $kind] ${snippetAround(combined, query, 220)}",
                        )
                    }
                }
            }
        }

        if (hits.isEmpty()) {
            return SandboxExecutor.ExecResult("(no matches for \"$query\" across ${threads.size} threads)\n")
        }
        val sb = StringBuilder()
        sb.appendLine("# Search \"$query\" (${hits.size} hits across ${threads.size} threads)")
        for (h in hits) sb.appendLine("- $h")
        return SandboxExecutor.ExecResult(sb.toString())
    }

    private fun handleTools(
        chatsRoot: File,
        chatFilter: String?,
        toolNameFilter: String?,
        sinceMs: Long?,
        limit: Int,
    ): SandboxExecutor.ExecResult {
        val threads = loadAllThreads(chatsRoot)
            .filter { chatFilter == null || it.id == chatFilter }
            .filter { sinceMs == null || it.updatedAtMs >= sinceMs }

        val records = mutableListOf<ToolCallRecord>()
        for (thread in threads) {
            records.addAll(extractToolCalls(thread))
        }
        val filtered = records
            .filter { toolNameFilter.isNullOrBlank() || it.toolName.equals(toolNameFilter, ignoreCase = true) }
            .take(limit)

        if (filtered.isEmpty()) {
            return SandboxExecutor.ExecResult("(no tool calls found)\n")
        }
        val sb = StringBuilder()
        sb.appendLine("# Tool Call History (${filtered.size} calls)")
        for (r in filtered) {
            sb.appendLine("- [${r.chatId} | \"${r.chatTitle}\" | #${r.msgIndex}] ${r.toolName}(${compactOneLine(r.arguments, 220)})")
            if (r.resultPreview.isNotBlank()) {
                sb.appendLine("  -> ${compactOneLine(r.resultPreview, 220)}")
            }
        }
        return SandboxExecutor.ExecResult(sb.toString())
    }

    private fun handleRecent(
        chatsRoot: File,
        sinceMs: Long,
        limit: Int,
    ): SandboxExecutor.ExecResult {
        val threads = loadAllThreads(chatsRoot)
            .filter { it.updatedAtMs >= sinceMs }
            .take(limit)
        if (threads.isEmpty()) {
            return SandboxExecutor.ExecResult("(no chat activity in requested window)\n")
        }
        val sb = StringBuilder()
        sb.appendLine("# Recent Activity Digest (${threads.size} active threads since ${formatTs(sinceMs)})")
        for (t in threads) {
            sb.appendLine()
            sb.appendLine("## ${t.id} — \"${t.title}\" (${formatTs(t.updatedAtMs)}, msgs=${t.messageCount}, tools=${t.toolCallCount})")
            val msgs = readMessagesArray(t.messagesFile)
            val userPrompts = mutableListOf<String>()
            val toolSummary = LinkedHashMap<String, Int>()
            val notableToolCalls = mutableListOf<String>()
            var lastAssistant = ""

            for (idx in 0 until msgs.length()) {
                val m = msgs.optJSONObject(idx) ?: continue
                when (m.optString("role", "")) {
                    "user" -> {
                        val txt = compactOneLine(extractMessageText(m), 180)
                        if (txt.isNotBlank()) userPrompts.add(txt)
                    }
                    "assistant" -> {
                        val txt = compactOneLine(extractMessageText(m), 180)
                        if (txt.isNotBlank()) lastAssistant = txt
                        val tcArr = m.optJSONArray("tool_calls")
                        if (tcArr != null) {
                            for (j in 0 until tcArr.length()) {
                                val tc = tcArr.optJSONObject(j) ?: continue
                                val fn = tc.optJSONObject("function")
                                val name = fn?.optString("name").orEmpty().ifBlank { tc.optString("name", "tool") }
                                val argsStr = fn?.optString("arguments").orEmpty().ifBlank { tc.optString("arguments", "") }
                                toolSummary[name] = (toolSummary[name] ?: 0) + 1
                                if (notableToolCalls.size < 12) {
                                    notableToolCalls.add("$name(${compactOneLine(argsStr, 140)})")
                                }
                            }
                        }
                    }
                }
            }

            if (userPrompts.isNotEmpty()) {
                sb.appendLine("User requests:")
                for (u in userPrompts.takeLast(8)) sb.appendLine("  - $u")
            }
            if (toolSummary.isNotEmpty()) {
                val counts = toolSummary.entries.joinToString(", ") { "${it.key}×${it.value}" }
                sb.appendLine("Tool counts: $counts")
                for (tc in notableToolCalls) sb.appendLine("  * $tc")
            }
            if (lastAssistant.isNotBlank()) {
                sb.appendLine("Outcome: $lastAssistant")
            } else if (t.preview.isNotBlank()) {
                sb.appendLine("Outcome: ${compactOneLine(t.preview, 180)}")
            }
        }
        return SandboxExecutor.ExecResult(sb.toString())
    }

    private fun extractToolCalls(thread: ThreadSummary): List<ToolCallRecord> {
        val msgs = readMessagesArray(thread.messagesFile)
        if (msgs.length() == 0) return emptyList()

        // Map tool_call_id -> tool result text for quick pairing
        val resultsById = HashMap<String, String>()
        for (i in 0 until msgs.length()) {
            val m = msgs.optJSONObject(i) ?: continue
            if (m.optString("role") == "tool") {
                val cid = m.optString("tool_call_id", "")
                if (cid.isNotBlank()) {
                    resultsById[cid] = extractMessageText(m)
                }
            }
        }

        val out = mutableListOf<ToolCallRecord>()
        for (i in 0 until msgs.length()) {
            val m = msgs.optJSONObject(i) ?: continue
            if (m.optString("role") != "assistant") continue
            val tcArr = m.optJSONArray("tool_calls") ?: continue
            for (j in 0 until tcArr.length()) {
                val tc = tcArr.optJSONObject(j) ?: continue
                val cid = tc.optString("id", "")
                val fn = tc.optJSONObject("function")
                val name = fn?.optString("name").orEmpty().ifBlank { tc.optString("name", "tool") }
                val argsStr = fn?.optString("arguments").orEmpty().ifBlank { tc.optString("arguments", "") }
                val result = resultsById[cid].orEmpty()
                out.add(
                    ToolCallRecord(
                        chatId = thread.id,
                        chatTitle = thread.title,
                        updatedAtMs = thread.updatedAtMs,
                        msgIndex = i,
                        callId = cid,
                        toolName = name,
                        arguments = argsStr,
                        resultPreview = result,
                    ),
                )
            }
        }
        return out
    }

    private fun resolveChatAlias(chatsRoot: File, raw: String?, currentChatId: String?): String? {
        val t = raw?.trim().orEmpty()
        if (t.isEmpty()) return null
        if (t.equals("current", ignoreCase = true) || t.equals("this", ignoreCase = true)) {
            return currentChatId?.takeIf { it.isNotBlank() } ?: loadAllThreads(chatsRoot).firstOrNull()?.id
        }
        if (t.equals("latest", ignoreCase = true) || t.equals("last", ignoreCase = true)) {
            return loadAllThreads(chatsRoot).firstOrNull()?.id
        }
        return t
    }

    fun loadAllThreads(chatsRoot: File): List<ThreadSummary> {
        if (!chatsRoot.isDirectory) return emptyList()
        val byId = LinkedHashMap<String, JSONObject>()

        val indexFile = File(chatsRoot, "index.json")
        if (indexFile.isFile) {
            runCatching {
                val arr = JSONArray(indexFile.readText(StandardCharsets.UTF_8))
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val id = o.optString("id", "").trim()
                    if (id.isNotEmpty()) byId[id] = o
                }
            }
        }

        // Also discover any chat directories not listed in index.json (e.g. routine_* threads)
        chatsRoot.listFiles()?.filter { it.isDirectory }?.forEach { dir ->
            val id = dir.name
            if (!byId.containsKey(id) && (File(dir, "messages.json").isFile || File(dir, "stream.json").isFile)) {
                byId[id] = JSONObject()
                    .put("id", id)
                    .put("title", id)
                    .put("updatedAtMs", maxOf(File(dir, "messages.json").lastModified(), File(dir, "stream.json").lastModified()))
            }
        }

        val summaries = mutableListOf<ThreadSummary>()
        for ((id, meta) in byId) {
            val dir = File(chatsRoot, id)
            val msgFile = File(dir, "messages.json")
            val streamFile = File(dir, "stream.json")
            val msgs = readMessagesArray(msgFile)
            var msgCount = 0
            var toolCount = 0
            for (i in 0 until msgs.length()) {
                val m = msgs.optJSONObject(i) ?: continue
                val role = m.optString("role", "")
                if (role == "system") continue
                msgCount++
                val tcArr = m.optJSONArray("tool_calls")
                if (tcArr != null) toolCount += tcArr.length()
            }
            val updated = meta.optLong("updatedAtMs", 0L).takeIf { it > 0L }
                ?: maxOf(msgFile.lastModified(), streamFile.lastModified())
            val created = meta.optLong("createdAtMs", updated)
            summaries.add(
                ThreadSummary(
                    id = id,
                    title = meta.optString("title", id).ifBlank { id },
                    createdAtMs = created,
                    updatedAtMs = updated,
                    preview = meta.optString("preview", ""),
                    lastTargetPackage = meta.optString("lastTargetPackage", ""),
                    messageCount = msgCount,
                    toolCallCount = toolCount,
                    messagesFile = msgFile,
                    streamFile = streamFile,
                ),
            )
        }
        return summaries.sortedByDescending { it.updatedAtMs }
    }

    private fun readMessagesArray(file: File): JSONArray {
        if (!file.isFile) return JSONArray()
        return runCatching {
            val raw = file.readText(StandardCharsets.UTF_8).trim()
            if (raw.isEmpty()) return@runCatching JSONArray()
            if (raw.startsWith("[")) {
                JSONArray(raw)
            } else {
                val arr = JSONArray()
                for (line in raw.lineSequence()) {
                    val t = line.trim()
                    if (t.startsWith("{")) arr.put(JSONObject(t))
                }
                arr
            }
        }.getOrDefault(JSONArray())
    }

    private fun readStreamArray(file: File): JSONArray {
        if (!file.isFile) return JSONArray()
        return runCatching {
            val raw = file.readText(StandardCharsets.UTF_8).trim()
            if (raw.startsWith("[")) JSONArray(raw) else JSONArray()
        }.getOrDefault(JSONArray())
    }

    private fun extractMessageText(msg: JSONObject): String {
        val raw = msg.opt("content") ?: return ""
        return when (raw) {
            is String -> raw
            is JSONArray -> buildString {
                for (i in 0 until raw.length()) {
                    val part = raw.optJSONObject(i) ?: continue
                    if (part.optString("type") == "text") {
                        if (isNotEmpty()) append('\n')
                        append(part.optString("text", ""))
                    } else if (part.optString("type") == "image_url") {
                        if (isNotEmpty()) append(' ')
                        append("[image]")
                    }
                }
            }
            else -> raw.toString()
        }
    }

    private fun parseDurationMs(spec: String): Long? {
        val s = spec.trim().lowercase(Locale.ROOT)
        if (s.isEmpty()) return null
        val m = Regex("^(\\d+)([mhdw])$").matchEntire(s) ?: return null
        val n = m.groupValues[1].toLongOrNull() ?: return null
        return when (m.groupValues[2]) {
            "m" -> n * 60_000L
            "h" -> n * 3_600_000L
            "d" -> n * 86_400_000L
            "w" -> n * 7L * 86_400_000L
            else -> null
        }
    }

    private fun formatTs(ms: Long): String =
        if (ms > 0L) TS_FMT.format(Instant.ofEpochMilli(ms)) else "unknown"

    private fun compactOneLine(text: String, maxChars: Int): String {
        val clean = text.replace(Regex("\\s+"), " ").trim()
        return if (clean.length <= maxChars) clean else clean.take(maxChars - 1) + "…"
    }

    private fun compactMultiLine(text: String, maxChars: Int): String {
        val clean = text.trim()
        return if (clean.length <= maxChars) clean else clean.take(maxChars - 1) + "…"
    }

    private fun snippetAround(text: String, query: String, maxChars: Int): String {
        val oneLine = text.replace(Regex("\\s+"), " ").trim()
        if (oneLine.length <= maxChars) return oneLine
        val idx = oneLine.indexOf(query, ignoreCase = true)
        if (idx < 0) return oneLine.take(maxChars - 1) + "…"
        val half = maxChars / 2
        val start = (idx - half).coerceAtLeast(0)
        val end = (start + maxChars).coerceAtMost(oneLine.length)
        val prefix = if (start > 0) "…" else ""
        val suffix = if (end < oneLine.length) "…" else ""
        return prefix + oneLine.substring(start, end) + suffix
    }
}
