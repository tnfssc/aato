package page.sharath.aato.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Persistent OpenClaw-style continuous companion stream.
 * Holds user messages, quiet agent whispers, Dots-style notify pings, blocking ask cards, and done receipts.
 */
class StreamStore(private val storageFile: File) {
    enum class Kind { USER, WHISPER, NOTIFY, ASK, DONE, ERROR }

    data class Entry(
        val id: String = UUID.randomUUID().toString().take(8),
        val kind: Kind,
        val title: String = "",
        val body: String = "",
        val choices: List<String> = emptyList(),
        val resolved: Boolean = false,
        val timestampMs: Long = System.currentTimeMillis(),
        val meta: String = "",
    )

    private val _entries = MutableStateFlow<List<Entry>>(load())
    val entries: StateFlow<List<Entry>> = _entries.asStateFlow()

    @Synchronized
    fun append(entry: Entry): Entry {
        val updated = (_entries.value + entry).takeLast(120)
        _entries.value = updated
        persist(updated)
        return entry
    }

    @Synchronized
    fun resolveAsk(id: String) {
        val updated = _entries.value.map { if (it.id == id) it.copy(resolved = true) else it }
        _entries.value = updated
        persist(updated)
    }

    @Synchronized
    fun resolveAllAsks() {
        val updated = _entries.value.map { if (it.kind == Kind.ASK && !it.resolved) it.copy(resolved = true) else it }
        _entries.value = updated
        persist(updated)
    }

    @Synchronized
    fun clear() {
        _entries.value = emptyList()
        persist(emptyList())
    }

    private fun load(): List<Entry> {
        if (!storageFile.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(storageFile.readText())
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
                        Entry(
                            id = o.optString("id"),
                            kind = Kind.valueOf(o.optString("kind", "DONE")),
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

    private fun persist(list: List<Entry>) {
        runCatching {
            storageFile.parentFile?.mkdirs()
            val arr = JSONArray()
            for (e in list) {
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
            storageFile.writeText(arr.toString())
        }
    }
}
