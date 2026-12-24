package page.sharath.aato.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Multi-chat persistent store (`files/chats/index.json` + per-chat `stream.json` & `messages.json`).
 * Shared identically between MainActivity and the Messenger-style Floating Bubble overlay.
 *
 * All in-memory state updates happen synchronously under `@Synchronized` for zero-lag UI,
 * while disk serialization and atomic `.tmp` + rename writes run strictly ordered on a dedicated
 * single-thread IO executor so the Main thread never drops frames.
 */
class ChatStore(
    private val filesDir: File,
) {
    data class ChatMeta(
        val id: String,
        val title: String = "New chat",
        val createdAtMs: Long = System.currentTimeMillis(),
        val updatedAtMs: Long = System.currentTimeMillis(),
        val preview: String = "",
        val lastTargetPackage: String = "",
        val pendingAsk: Boolean = false,
        val pendingAskMode: String = "",
        val pendingAskTitle: String = "",
        val pendingAskBody: String = "",
        val pendingAskChoices: List<String> = emptyList(),
    )

    private val chatsRoot = File(filesDir, "chats")
    private val indexFile = File(chatsRoot, "index.json")
    private val ioExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "aato-chatstore-io").apply { isDaemon = true }
    }

    private val _chats = MutableStateFlow<List<ChatMeta>>(emptyList())
    val chats: StateFlow<List<ChatMeta>> = _chats.asStateFlow()

    private val _activeChatId = MutableStateFlow("")
    val activeChatId: StateFlow<String> = _activeChatId.asStateFlow()

    private val _activeEntries = MutableStateFlow<List<StreamStore.Entry>>(emptyList())
    val activeEntries: StateFlow<List<StreamStore.Entry>> = _activeEntries.asStateFlow()

    private val entryCache = LinkedHashMap<String, List<StreamStore.Entry>>()

    init {
        chatsRoot.mkdirs()
        migrateLegacyIfNeeded()
        val loaded = loadIndex()
        if (loaded.isEmpty()) {
            val first = ChatMeta(id = newId())
            _chats.value = listOf(first)
            _activeChatId.value = first.id
            entryCache[first.id] = emptyList()
            _activeEntries.value = emptyList()
            persistIndex()
        } else {
            val sorted = loaded.sortedByDescending { it.updatedAtMs }
            _chats.value = sorted
            val active = sorted.first().id
            _activeChatId.value = active
            _activeEntries.value = entriesFor(active)
        }
    }

    private fun newId(): String = "chat_" + UUID.randomUUID().toString().replace("-", "").take(10)

    private fun chatDir(chatId: String): File = File(chatsRoot, chatId)

    private fun streamFile(chatId: String): File = File(chatDir(chatId), "stream.json")

    fun historyFile(chatId: String): File = File(chatDir(chatId).apply { mkdirs() }, "messages.json")

    fun activeChat(): ChatMeta {
        val id = _activeChatId.value
        return _chats.value.firstOrNull { it.id == id } ?: _chats.value.first()
    }

    fun getChat(chatId: String): ChatMeta? = _chats.value.firstOrNull { it.id == chatId }

    fun flushSync() {
        runCatching { ioExecutor.submit {}.get(3, TimeUnit.SECONDS) }
    }

    @Synchronized
    fun entriesFor(chatId: String): List<StreamStore.Entry> {
        entryCache[chatId]?.let { return it }
        val loaded = loadEntries(streamFile(chatId))
        entryCache[chatId] = loaded
        return loaded
    }

    @Synchronized
    fun selectChat(chatId: String) {
        if (_chats.value.none { it.id == chatId }) return
        _activeChatId.value = chatId
        _activeEntries.value = entriesFor(chatId)
    }

    @Synchronized
    fun createChat(select: Boolean = true): ChatMeta {
        // Reuse current active chat if it's already completely empty
        val current = _chats.value.firstOrNull { it.id == _activeChatId.value }
        if (select && current != null && entriesFor(current.id).isEmpty()) {
            return current
        }
        val meta = ChatMeta(id = newId())
        val updated = (listOf(meta) + _chats.value).sortedByDescending { it.updatedAtMs }
        _chats.value = updated
        entryCache[meta.id] = emptyList()
        if (select) {
            _activeChatId.value = meta.id
            _activeEntries.value = emptyList()
        }
        persistIndex()
        return meta
    }

    @Synchronized
    fun renameChat(chatId: String, newTitle: String) {
        val clean = newTitle.replace('\n', ' ').trim().take(48)
        if (clean.isEmpty()) return
        if (_chats.value.none { it.id == chatId }) return
        updateMeta(chatId) { it.copy(title = clean) }
    }

    @Synchronized
    fun deleteChat(chatId: String) {
        entryCache.remove(chatId)
        val dirToDelete = File(chatsRoot, chatId)
        ioExecutor.execute { runCatching { dirToDelete.deleteRecursively() } }
        val remaining = _chats.value.filterNot { it.id == chatId }
        if (remaining.isEmpty()) {
            val fresh = ChatMeta(id = newId())
            _chats.value = listOf(fresh)
            _activeChatId.value = fresh.id
            entryCache[fresh.id] = emptyList()
            _activeEntries.value = emptyList()
        } else {
            _chats.value = remaining
            if (_activeChatId.value == chatId) {
                val next = remaining.first().id
                _activeChatId.value = next
                _activeEntries.value = entriesFor(next)
            }
        }
        persistIndex()
    }

    @Synchronized
    fun clearChat(chatId: String) {
        entryCache[chatId] = emptyList()
        persistEntries(streamFile(chatId), emptyList())
        val histFile = File(chatDir(chatId), "messages.json")
        ioExecutor.execute { runCatching { histFile.delete() } }
        updateMeta(chatId) {
            it.copy(
                title = "New chat",
                preview = "",
                lastTargetPackage = "",
                pendingAsk = false,
                pendingAskMode = "",
                pendingAskTitle = "",
                pendingAskBody = "",
                pendingAskChoices = emptyList(),
                updatedAtMs = System.currentTimeMillis(),
            )
        }
        if (_activeChatId.value == chatId) _activeEntries.value = emptyList()
    }

    @Synchronized
    fun append(chatId: String, entry: StreamStore.Entry): StreamStore.Entry {
        ensureChatExists(chatId)
        val updated = (entriesFor(chatId) + entry).takeLast(160)
        entryCache[chatId] = updated
        persistEntries(streamFile(chatId), updated)

        val now = System.currentTimeMillis()
        updateMeta(chatId) { meta ->
            val nextTitle = if (meta.title == "New chat" && entry.kind == StreamStore.Kind.USER && entry.body.isNotBlank()) {
                entry.body.replace('\n', ' ').trim().take(36)
            } else {
                meta.title
            }
            val nextPreview = when (entry.kind) {
                StreamStore.Kind.DONE -> {
                    val genericTitle = entry.title.isBlank() || entry.title.equals("Done", ignoreCase = true)
                    val raw = if (genericTitle && entry.body.isNotBlank()) entry.body else entry.title.ifBlank { entry.body }
                    raw.replace(Regex("(?m)^#{1,6}\\s+"), "")
                        .replace(Regex("[*`~]+"), "")
                        .replace('\n', ' ')
                        .replace(Regex("\\s+"), " ")
                        .trim()
                        .take(72)
                }
                StreamStore.Kind.USER, StreamStore.Kind.ASK, StreamStore.Kind.ERROR ->
                    (entry.title.ifBlank { entry.body }).replace('\n', ' ').trim().take(64)
                else -> meta.preview
            }
            val isAsk = entry.kind == StreamStore.Kind.ASK && !entry.resolved
            meta.copy(
                title = nextTitle,
                preview = nextPreview,
                updatedAtMs = now,
                pendingAsk = if (isAsk) true else meta.pendingAsk,
                pendingAskMode = if (isAsk) entry.meta.substringBefore('|', "CHOICE") else meta.pendingAskMode,
                pendingAskTitle = if (isAsk) entry.title else meta.pendingAskTitle,
                pendingAskBody = if (isAsk) entry.body else meta.pendingAskBody,
                pendingAskChoices = if (isAsk) entry.choices else meta.pendingAskChoices,
            )
        }
        if (_activeChatId.value == chatId) _activeEntries.value = updated
        return entry
    }

    @Synchronized
    fun resolveAsk(chatId: String, entryId: String) {
        val updated = entriesFor(chatId).map { if (it.id == entryId) it.copy(resolved = true) else it }
        entryCache[chatId] = updated
        persistEntries(streamFile(chatId), updated)
        val stillPending = updated.any { it.kind == StreamStore.Kind.ASK && !it.resolved }
        updateMeta(chatId) {
            it.copy(
                pendingAsk = stillPending,
                pendingAskMode = if (stillPending) it.pendingAskMode else "",
                pendingAskTitle = if (stillPending) it.pendingAskTitle else "",
                pendingAskBody = if (stillPending) it.pendingAskBody else "",
                pendingAskChoices = if (stillPending) it.pendingAskChoices else emptyList(),
            )
        }
        if (_activeChatId.value == chatId) _activeEntries.value = updated
    }

    @Synchronized
    fun resolveAllAsks(chatId: String) {
        val updated = entriesFor(chatId).map { if (it.kind == StreamStore.Kind.ASK && !it.resolved) it.copy(resolved = true) else it }
        entryCache[chatId] = updated
        persistEntries(streamFile(chatId), updated)
        updateMeta(chatId) {
            it.copy(
                pendingAsk = false,
                pendingAskMode = "",
                pendingAskTitle = "",
                pendingAskBody = "",
                pendingAskChoices = emptyList(),
            )
        }
        if (_activeChatId.value == chatId) _activeEntries.value = updated
    }

    @Synchronized
    fun setTargetPackage(chatId: String, pkg: String) {
        if (pkg.isBlank()) return
        updateMeta(chatId) { it.copy(lastTargetPackage = pkg) }
    }

    private fun ensureChatExists(chatId: String) {
        if (_chats.value.none { it.id == chatId }) {
            _chats.value = (listOf(ChatMeta(id = chatId)) + _chats.value).sortedByDescending { it.updatedAtMs }
            persistIndex()
        }
    }

    private fun updateMeta(chatId: String, transform: (ChatMeta) -> ChatMeta) {
        val next = _chats.value.map { if (it.id == chatId) transform(it) else it }
            .sortedByDescending { it.updatedAtMs }
        _chats.value = next
        persistIndex()
    }

    private fun migrateLegacyIfNeeded() {
        if (indexFile.exists()) return
        val legacyStream = File(filesDir, "stream.json")
        val legacyHistory = File(filesDir, "session_messages.json")
        if (!legacyStream.exists() && !legacyHistory.exists()) return
        runCatching {
            val id = newId()
            val dir = chatDir(id).apply { mkdirs() }
            if (legacyStream.exists()) legacyStream.copyTo(File(dir, "stream.json"), overwrite = true)
            if (legacyHistory.exists()) legacyHistory.copyTo(File(dir, "messages.json"), overwrite = true)
            val entries = loadEntries(File(dir, "stream.json"))
            val firstUser = entries.firstOrNull { it.kind == StreamStore.Kind.USER }?.body?.trim().orEmpty()
            val lastAsk = entries.lastOrNull { it.kind == StreamStore.Kind.ASK && !it.resolved }
            val meta = ChatMeta(
                id = id,
                title = firstUser.ifBlank { "Chat" }.take(36),
                preview = entries.lastOrNull()?.let { it.title.ifBlank { it.body } }?.take(64).orEmpty(),
                pendingAsk = lastAsk != null,
                pendingAskTitle = lastAsk?.title.orEmpty(),
                pendingAskBody = lastAsk?.body.orEmpty(),
                pendingAskChoices = lastAsk?.choices.orEmpty(),
            )
            _chats.value = listOf(meta)
            persistIndex()
            legacyStream.delete()
            legacyHistory.delete()
        }
    }

    private fun loadIndex(): List<ChatMeta> {
        if (!indexFile.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(indexFile.readText())
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val chArr = o.optJSONArray("pendingAskChoices")
                    val ch = buildList {
                        if (chArr != null) {
                            for (j in 0 until chArr.length()) add(chArr.optString(j))
                        }
                    }
                    add(
                        ChatMeta(
                            id = o.optString("id"),
                            title = o.optString("title", "New chat"),
                            createdAtMs = o.optLong("createdAtMs", System.currentTimeMillis()),
                            updatedAtMs = o.optLong("updatedAtMs", System.currentTimeMillis()),
                            preview = o.optString("preview", ""),
                            lastTargetPackage = o.optString("lastTargetPackage", ""),
                            pendingAsk = o.optBoolean("pendingAsk", false),
                            pendingAskMode = o.optString("pendingAskMode", ""),
                            pendingAskTitle = o.optString("pendingAskTitle", ""),
                            pendingAskBody = o.optString("pendingAskBody", ""),
                            pendingAskChoices = ch,
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun persistIndex() {
        val snapshot = _chats.value.toList()
        ioExecutor.execute {
            runCatching {
                chatsRoot.mkdirs()
                val arr = JSONArray()
                for (c in snapshot) {
                    arr.put(
                        JSONObject()
                            .put("id", c.id)
                            .put("title", c.title)
                            .put("createdAtMs", c.createdAtMs)
                            .put("updatedAtMs", c.updatedAtMs)
                            .put("preview", c.preview)
                            .put("lastTargetPackage", c.lastTargetPackage)
                            .put("pendingAsk", c.pendingAsk)
                            .put("pendingAskMode", c.pendingAskMode)
                            .put("pendingAskTitle", c.pendingAskTitle)
                            .put("pendingAskBody", c.pendingAskBody)
                            .put("pendingAskChoices", JSONArray(c.pendingAskChoices))
                    )
                }
                val payload = arr.toString()
                val tmp = File(chatsRoot, "index.json.tmp")
                tmp.writeText(payload)
                if (!tmp.renameTo(indexFile)) {
                    indexFile.writeText(payload)
                    tmp.delete()
                }
            }
        }
    }

    private fun loadEntries(file: File): List<StreamStore.Entry> {
        if (!file.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(file.readText())
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val choicesArr = o.optJSONArray("choices")
                    val choices = buildList {
                        if (choicesArr != null) {
                            for (j in 0 until choicesArr.length()) add(choicesArr.optString(j))
                        }
                    }
                    add(
                        StreamStore.Entry(
                            id = o.optString("id"),
                            kind = StreamStore.Kind.valueOf(o.optString("kind", "DONE")),
                            title = o.optString("title"),
                            body = o.optString("body"),
                            choices = choices,
                            resolved = o.optBoolean("resolved", false),
                            timestampMs = o.optLong("ts", System.currentTimeMillis()),
                            meta = o.optString("meta"),
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun persistEntries(file: File, list: List<StreamStore.Entry>) {
        val snapshot = list.toList()
        ioExecutor.execute {
            runCatching {
                file.parentFile?.mkdirs()
                val arr = JSONArray()
                for (e in snapshot) {
                    arr.put(
                        JSONObject()
                            .put("id", e.id)
                            .put("kind", e.kind.name)
                            .put("title", e.title)
                            .put("body", e.body)
                            .put("choices", JSONArray(e.choices))
                            .put("resolved", e.resolved)
                            .put("ts", e.timestampMs)
                            .put("meta", e.meta)
                    )
                }
                val payload = arr.toString()
                val tmp = File(file.parentFile, "${file.name}.tmp")
                tmp.writeText(payload)
                if (!tmp.renameTo(file)) {
                    file.writeText(payload)
                    tmp.delete()
                }
            }
        }
    }
}
