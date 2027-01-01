package page.sharath.aato.core

import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Multi-protocol streaming LLM client for OpenCode (Go / Zen), OpenRouter, OpenAI, Anthropic,
 * Google Gemini, and OpenAI-compatible custom endpoints.
 *
 * Supports real SSE streaming + transparent JSON fallback across all 4 protocols:
 * - `chat-completions` (OpenAI-compatible: DeepSeek, GLM, Kimi, MiMo, OpenRouter, OpenAI Chat)
 * - `messages` (Anthropic-compatible: Claude, Qwen, MiniMax)
 * - `responses` (OpenAI Responses API: GPT-5/6, o3/o4, Grok)
 * - `generate-content` (Google Gemini API: Gemini 2.5 / 3 / 4)
 */
class ProviderClient(
    private val retryBaseDelayMs: Long = SseStreamClient.DEFAULT_BASE_DELAY_MS,
    private val httpClient: OkHttpClient = defaultHttpClient,
) : LlmBackend {
    companion object {
        const val PROVIDER_OPENCODE_GO = "opencode-go"
        const val PROVIDER_OPENCODE_ZEN = "opencode-zen"
        const val PROVIDER_OPENROUTER = "openrouter"
        const val PROVIDER_OPENAI = "openai"
        const val PROVIDER_ANTHROPIC = "anthropic"
        const val PROVIDER_GEMINI = "gemini"
        const val PROVIDER_CUSTOM = "custom"

        const val DEFAULT_OPENCODE_MODEL = "muse-ember-1.1"
        const val DEFAULT_OPENROUTER_MODEL = "meta/muse-ember-1.1"

        private const val USER_AGENT = "aato/1.0"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private const val OPENCODE_GO_MODELS_URL = "https://opencode.ai/zen/go/v1/models"
        private const val OPENCODE_ZEN_MODELS_URL = "https://opencode.ai/zen/v1/models"
        private const val OPENROUTER_MODELS_URL = "https://openrouter.ai/api/v1/models"

        private const val OPENCODE_GO_OPENAI_BASE = "https://opencode.ai/inference/go/openai/v1"
        private const val OPENCODE_ZEN_OPENAI_BASE = "https://opencode.ai/inference/openai/v1"
        private const val OPENROUTER_BASE = "https://openrouter.ai/api/v1"
        private const val OPENAI_BASE = "https://api.openai.com/v1"
        private const val ANTHROPIC_BASE = "https://api.anthropic.com/v1"
        private const val GEMINI_BASE = "https://generativelanguage.googleapis.com/v1beta"

        private val modelCache = ConcurrentHashMap<String, List<ModelInfo>>()
        private val defaultHttpClient: OkHttpClient by lazy { defaultHttpClient() }

        internal fun clearModelCache(provider: String? = null) {
            if (provider == null) modelCache.clear() else modelCache.remove(provider)
        }

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectionPool(ConnectionPool(5, 5, TimeUnit.MINUTES))
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }

    data class ModelInfo(
        val id: String,
        val name: String,
        val protocol: String,
        val baseUrl: String,
        val inputPricePerMillion: Double,
        val vision: Boolean,
        val tools: Boolean,
    ) {
        fun displayLabel(): String {
            val price = if (inputPricePerMillion <= 0.0) "Included" else String.format(Locale.ROOT, "$%.2f/M", inputPricePerMillion)
            return "$id · $price"
        }

        fun protocolTag(): String = when (protocol) {
            "messages" -> "Anthropic"
            "responses" -> "Responses"
            "generate-content" -> "Gemini"
            else -> "OpenAI"
        }
    }

    data class ToolCall(
        val id: String,
        val name: String,
        val argumentsJson: String,
    )

    data class Usage(
        val promptTokens: Int = 0,
        val completionTokens: Int = 0,
        val totalTokens: Int = 0,
        val estCostUsd: Double = 0.0,
        val cachedTokens: Int = 0,
        val ttftMs: Long = 0L,
        val latencyMs: Long = 0L,
    )

    data class ChatResponse(
        val content: String?,
        val toolCalls: List<ToolCall>,
        val rawAssistantMessage: JSONObject,
        val usage: Usage = Usage(),
    )

    data class RequestConfig(
        val provider: String,
        val apiKey: String,
        val model: String,
        val sessionId: String,
        val baseUrlOverride: String? = null,
        val protocolOverride: String? = null,
        val reasoningEffort: String = "medium",
        val promptCaching: Boolean = true,
        val stream: Boolean = true,
    )

    private val modelsClient: OkHttpClient by lazy {
        httpClient.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }
    private val activeCall = AtomicReference<Call?>(null)
    private val activeCancelled = AtomicBoolean(false)

    override fun cancelActive() {
        activeCancelled.set(true)
        activeCall.getAndSet(null)?.cancel()
    }

    fun fetchModels(provider: String, forceRefresh: Boolean = false): List<ModelInfo> {
        if (!forceRefresh) {
            modelCache[provider]?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        val list = when (provider) {
            PROVIDER_OPENROUTER -> fetchOpenRouterModels()
            PROVIDER_OPENCODE_ZEN -> fetchOpenCodeModels(OPENCODE_ZEN_MODELS_URL, OPENCODE_ZEN_OPENAI_BASE)
            PROVIDER_OPENAI -> curatedOpenAiModels()
            PROVIDER_ANTHROPIC -> curatedAnthropicModels()
            PROVIDER_GEMINI -> curatedGeminiModels()
            PROVIDER_CUSTOM -> emptyList()
            else -> fetchOpenCodeModels(OPENCODE_GO_MODELS_URL, OPENCODE_GO_OPENAI_BASE)
        }
        if (list.isNotEmpty()) modelCache[provider] = list
        return list
    }

    /** Lightweight key & model verification call for Settings (always non-streaming for speed). */
    fun verifyConnection(config: RequestConfig): Result<String> = runCatching {
        if (config.apiKey.isBlank()) throw IllegalArgumentException("Enter an API key first.")
        val pingMsgs = JSONArray().put(JSONObject().put("role", "user").put("content", "Reply with only: ok"))
        val t0 = System.currentTimeMillis()
        chat(config.copy(stream = false), pingMsgs, JSONArray())
        val ms = System.currentTimeMillis() - t0
        "Connected (${ms}ms)"
    }

    private fun curatedOpenAiModels(): List<ModelInfo> = listOf(
        ModelInfo("gpt-5-nano", "GPT-5 Nano", "responses", OPENAI_BASE, 0.05, vision = true, tools = true),
        ModelInfo("gpt-5-mini", "GPT-5 Mini", "responses", OPENAI_BASE, 0.25, vision = true, tools = true),
        ModelInfo("gpt-5", "GPT-5", "responses", OPENAI_BASE, 1.25, vision = true, tools = true),
        ModelInfo("o4-mini", "o4-mini", "responses", OPENAI_BASE, 1.10, vision = true, tools = true),
        ModelInfo("gpt-4o-mini", "GPT-4o Mini", "chat-completions", OPENAI_BASE, 0.15, vision = true, tools = true),
        ModelInfo("gpt-4o", "GPT-4o", "chat-completions", OPENAI_BASE, 2.50, vision = true, tools = true),
    )

    private fun curatedAnthropicModels(): List<ModelInfo> = listOf(
        ModelInfo("claude-3-5-haiku-latest", "Claude 3.5 Haiku", "messages", ANTHROPIC_BASE, 0.80, vision = true, tools = true),
        ModelInfo("claude-sonnet-4-20250514", "Claude Sonnet 4", "messages", ANTHROPIC_BASE, 3.00, vision = true, tools = true),
        ModelInfo("claude-3-7-sonnet-latest", "Claude 3.7 Sonnet", "messages", ANTHROPIC_BASE, 3.00, vision = true, tools = true),
        ModelInfo("claude-opus-4-20250514", "Claude Opus 4", "messages", ANTHROPIC_BASE, 15.00, vision = true, tools = true),
    )

    private fun curatedGeminiModels(): List<ModelInfo> = listOf(
        ModelInfo("gemini-2.5-flash-lite", "Gemini 2.5 Flash-Lite", "generate-content", GEMINI_BASE, 0.075, vision = true, tools = true),
        ModelInfo("gemini-2.5-flash", "Gemini 2.5 Flash", "generate-content", GEMINI_BASE, 0.15, vision = true, tools = true),
        ModelInfo("gemini-2.5-pro", "Gemini 2.5 Pro", "generate-content", GEMINI_BASE, 1.25, vision = true, tools = true),
    )

    private fun fetchOpenCodeModels(modelsUrl: String, defaultBase: String): List<ModelInfo> {
        val raw = httpGet(modelsUrl)
        val data = JSONObject(raw).optJSONArray("data") ?: return emptyList()
        val out = mutableListOf<ModelInfo>()
        for (i in 0 until data.length()) {
            val m = data.optJSONObject(i) ?: continue
            val id = m.optString("id", "")
            if (id.isBlank()) continue
            val inputs = m.optJSONObject("modalities")?.optJSONArray("input")
            var vision = false
            if (inputs != null) {
                for (j in 0 until inputs.length()) {
                    if (inputs.optString(j, "").contains("image")) {
                        vision = true
                        break
                    }
                }
            }
            val tools = m.optJSONObject("capabilities")?.optJSONObject("tools")?.optBoolean("supported", false) == true
            if (!vision || !tools) continue

            val api = m.optJSONObject("api")
            val (protocol, baseUrl) = when {
                api?.has("chat-completions") == true ->
                    "chat-completions" to api.getJSONObject("chat-completions").optString("base_url", defaultBase)
                api?.has("messages") == true ->
                    "messages" to api.getJSONObject("messages").optString("base_url", defaultBase.replace("/openai/", "/anthropic/"))
                api?.has("responses") == true ->
                    "responses" to api.getJSONObject("responses").optString("base_url", defaultBase)
                api?.has("generate-content") == true ->
                    "generate-content" to api.getJSONObject("generate-content").optString("base_url", defaultBase.replace("/openai/v1", "/google/v1beta"))
                else -> "chat-completions" to defaultBase
            }
            val price = m.optJSONObject("pricing")?.takeIf { it.has("input") }?.optDouble("input", 0.0)
                ?: m.optJSONObject("cost")?.optJSONObject("text")?.optJSONObject("input")?.optDouble("price", 0.0)
                ?: 0.0
            out.add(ModelInfo(id, m.optString("name", id), protocol, baseUrl, price, vision, tools))
        }
        return out.sortedWith(compareBy<ModelInfo> { it.inputPricePerMillion }.thenBy { it.id })
    }

    private fun fetchOpenRouterModels(): List<ModelInfo> {
        val raw = httpGet(OPENROUTER_MODELS_URL)
        val data = JSONObject(raw).optJSONArray("data") ?: return emptyList()
        val out = mutableListOf<ModelInfo>()
        for (i in 0 until data.length()) {
            val m = data.optJSONObject(i) ?: continue
            val id = m.optString("id", "")
            if (id.isBlank()) continue
            val arch = m.optJSONObject("architecture")
            val inputs = arch?.optJSONArray("input_modalities")
            var vision = false
            if (inputs != null) {
                for (j in 0 until inputs.length()) {
                    if (inputs.optString(j, "").contains("image")) {
                        vision = true
                        break
                    }
                }
            }
            val params = m.optJSONArray("supported_parameters")
            var tools = false
            if (params != null) {
                for (j in 0 until params.length()) {
                    if (params.optString(j, "") == "tools") {
                        tools = true
                        break
                    }
                }
            }
            if (!vision || !tools) continue
            val promptPerToken = m.optJSONObject("pricing")?.optString("prompt", "0")?.toDoubleOrNull() ?: 0.0
            out.add(
                ModelInfo(
                    id = id,
                    name = m.optString("name", id),
                    protocol = "chat-completions",
                    baseUrl = OPENROUTER_BASE,
                    inputPricePerMillion = promptPerToken * 1_000_000.0,
                    vision = true,
                    tools = true,
                )
            )
        }
        return out.sortedBy { it.inputPricePerMillion }
    }

    override fun chat(
        config: RequestConfig,
        messages: JSONArray,
        tools: JSONArray,
    ): ChatResponse = chatStream(config, messages, tools) {}

    override fun chatStream(
        config: RequestConfig,
        messages: JSONArray,
        tools: JSONArray,
        onDelta: (StreamDelta) -> Unit,
    ): ChatResponse {
        activeCancelled.set(false)

        val needsLiveModelMetadata = requiresColdModelMetadata(config.provider)

        // Ensure per-model protocol/baseUrl metadata is loaded on cold start for OpenCode aggregators.
        // OpenRouter always routes via chat-completions + OPENROUTER_BASE, so skip its ~1 MB catalog fetch here.
        if (config.baseUrlOverride.isNullOrBlank() && needsLiveModelMetadata && modelCache[config.provider].isNullOrEmpty()) {
            runCatching { fetchModels(config.provider) }
        }
        val modelInfo = modelCache[config.provider]?.firstOrNull { it.id == config.model }
        val protocol = when {
            !config.protocolOverride.isNullOrBlank() -> config.protocolOverride.trim().lowercase(Locale.ROOT)
            config.provider == PROVIDER_ANTHROPIC -> "messages"
            config.provider == PROVIDER_GEMINI -> "generate-content"
            config.provider == PROVIDER_OPENROUTER -> "chat-completions"
            !config.baseUrlOverride.isNullOrBlank() -> "chat-completions"
            else -> modelInfo?.protocol ?: inferProtocolFromModelId(config.model)
        }
        val defaultBase = when (config.provider) {
            PROVIDER_OPENROUTER -> OPENROUTER_BASE
            PROVIDER_OPENCODE_ZEN -> OPENCODE_ZEN_OPENAI_BASE
            PROVIDER_OPENAI -> OPENAI_BASE
            PROVIDER_ANTHROPIC -> ANTHROPIC_BASE
            PROVIDER_GEMINI -> GEMINI_BASE
            PROVIDER_CUSTOM -> ""
            else -> OPENCODE_GO_OPENAI_BASE
        }
        val baseUrl = (config.baseUrlOverride?.takeIf { it.isNotBlank() } ?: modelInfo?.baseUrl ?: defaultBase).trimEnd('/')
        if (baseUrl.isBlank()) {
            throw IllegalArgumentException("Base URL is required for custom provider.")
        }

        val emittedDelta = AtomicBoolean(false)
        val trackedDelta: (StreamDelta) -> Unit = { delta ->
            if (delta !is StreamDelta.UsageUpdate) {
                emittedDelta.set(true)
            }
            onDelta(delta)
        }
        val canRetry = { !emittedDelta.get() }

        return when (protocol) {
            "messages" -> chatAnthropic(config, baseUrl, messages, tools, trackedDelta, canRetry)
            "responses" -> chatOpenAiResponses(config, baseUrl, messages, tools, trackedDelta, canRetry)
            "generate-content" -> chatGemini(config, baseUrl, messages, tools, trackedDelta, canRetry)
            else -> chatOpenAiCompat(config, baseUrl, messages, tools, trackedDelta, canRetry)
        }
    }

    internal fun requiresColdModelMetadata(provider: String): Boolean =
        provider == PROVIDER_OPENCODE_GO || provider == PROVIDER_OPENCODE_ZEN

    private fun inferProtocolFromModelId(model: String): String {
        val id = model.lowercase(Locale.ROOT)
        return when {
            id.startsWith("claude-") || id.startsWith("qwen3.") || id.startsWith("qwen4") -> "messages"
            id.startsWith("muse-") || id.startsWith("subq-") || id.startsWith("gpt-5") || id.startsWith("gpt-6") || id.startsWith("grok-") || id == "o3" || id.startsWith("o3-") || id.startsWith("o4-") -> "responses"
            id.startsWith("gemini-") -> "generate-content"
            else -> "chat-completions"
        }
    }

    private fun baseHeaders(config: RequestConfig, acceptSse: Boolean): MutableMap<String, String> {
        val headers = mutableMapOf(
            "User-Agent" to USER_AGENT,
            "Accept" to if (acceptSse) "text/event-stream, application/json" else "application/json",
        )
        if (acceptSse) {
            headers["Accept-Encoding"] = "identity"
        }
        when (config.provider) {
            PROVIDER_OPENROUTER -> {
                headers["HTTP-Referer"] = "https://aato.sharath.page"
                headers["X-Title"] = "aato"
                if (config.sessionId.isNotBlank()) {
                    headers["x-session-id"] = config.sessionId.take(256)
                }
            }
            PROVIDER_OPENCODE_GO, PROVIDER_OPENCODE_ZEN -> {
                headers["x-opencode-session"] = config.sessionId
                headers["x-opencode-request"] = "req_" + UUID.randomUUID().toString().replace("-", "").take(12)
            }
        }
        return headers
    }

    private fun finalizeUsage(
        model: String,
        promptTokens: Int,
        completionTokens: Int,
        totalTokens: Int,
        providerCostUsd: Double,
        cachedTokens: Int,
        ttftMs: Long,
        latencyMs: Long,
    ): Usage {
        val resolvedTotal = if (totalTokens > 0) totalTokens else promptTokens + completionTokens
        val resolvedCost = if (providerCostUsd > 0.0) {
            providerCostUsd
        } else {
            ModelPricing.estimateCostUsd(model, promptTokens, completionTokens, cachedTokens)
        }
        return Usage(
            promptTokens = promptTokens,
            completionTokens = completionTokens,
            totalTokens = resolvedTotal,
            estCostUsd = resolvedCost,
            cachedTokens = cachedTokens,
            ttftMs = ttftMs,
            latencyMs = latencyMs,
        )
    }

    private fun chatOpenAiCompat(
        config: RequestConfig,
        baseUrl: String,
        messages: JSONArray,
        tools: JSONArray,
        onDelta: (StreamDelta) -> Unit,
        canRetry: () -> Boolean,
    ): ChatResponse {
        val outgoingMessages = if (config.provider == PROVIDER_OPENAI) {
            stripOpenAiUnsupportedReasoningFields(messages)
        } else {
            messages
        }
        val body = JSONObject().apply {
            put("model", config.model)
            put("messages", outgoingMessages)
            if (tools.length() > 0) {
                put("tools", tools)
                put("tool_choice", "auto")
            }
            put("max_tokens", 8192)
            if (config.stream) {
                put("stream", true)
                put("stream_options", JSONObject().put("include_usage", true))
            }
            if (config.provider == PROVIDER_OPENROUTER && config.sessionId.isNotBlank()) {
                put("session_id", config.sessionId.take(256))
            }
            if (config.promptCaching) {
                when (config.provider) {
                    PROVIDER_OPENROUTER -> if (isOpenRouterAnthropicModel(config.model)) {
                        put("cache_control", JSONObject().put("type", "ephemeral"))
                    }
                    PROVIDER_OPENAI -> if (config.sessionId.isNotBlank()) {
                        put("prompt_cache_key", config.sessionId.take(64))
                    }
                }
            }
        }
        val headers = baseHeaders(config, acceptSse = config.stream).apply {
            put("Authorization", "Bearer ${config.apiKey}")
        }

        val startMs = System.currentTimeMillis()
        return httpPostStreaming(
            urlStr = "$baseUrl/chat/completions",
            headers = headers,
            jsonBody = body.toString(),
            canRetry = canRetry,
            onSse = { reader -> parseOpenAiCompatSse(reader, config.model, startMs, onDelta) },
            onJson = { raw -> parseOpenAiCompatJson(raw, config.model, startMs) },
        )
    }

    private fun parseOpenAiCompatSse(
        reader: BufferedReader,
        model: String,
        startMs: Long,
        onDelta: (StreamDelta) -> Unit,
    ): ChatResponse {
        class MutableCall(
            var id: String = "",
            var name: String = "",
            val args: StringBuilder = StringBuilder(),
            var startedEmitted: Boolean = false,
        )

        val textBuf = StringBuilder()
        val reasoningBuf = StringBuilder()
        var reasoningKey: String? = null
        val callMap = LinkedHashMap<Int, MutableCall>()
        var promptTokens = 0
        var completionTokens = 0
        var totalTokens = 0
        var cachedTokens = 0
        var providerCostUsd = 0.0
        var ttftMs = 0L

        fun markTtft() {
            if (ttftMs == 0L) ttftMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
        }

        readSseEvents(reader, isCancelled = { activeCancelled.get() }) { _, data ->
            val chunk = runCatching { JSONObject(data) }.getOrNull() ?: return@readSseEvents

            val uObj = chunk.optJSONObject("usage")
            if (uObj != null) {
                promptTokens = uObj.optInt("prompt_tokens", promptTokens)
                completionTokens = uObj.optInt("completion_tokens", completionTokens)
                totalTokens = uObj.optInt("total_tokens", totalTokens)
                cachedTokens = uObj.optJSONObject("prompt_tokens_details")?.optInt("cached_tokens", cachedTokens) ?: cachedTokens
                val openCodeCost = uObj.optJSONObject("opencode")?.optDouble("list_cost", 0.0) ?: 0.0
                val directCost = uObj.optDouble("cost", 0.0)
                if (openCodeCost > 0.0) providerCostUsd = openCodeCost
                else if (directCost > 0.0) providerCostUsd = directCost

                val partialUsage = finalizeUsage(
                    model = model,
                    promptTokens = promptTokens,
                    completionTokens = completionTokens,
                    totalTokens = totalTokens,
                    providerCostUsd = providerCostUsd,
                    cachedTokens = cachedTokens,
                    ttftMs = ttftMs,
                    latencyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L),
                )
                onDelta(StreamDelta.UsageUpdate(partialUsage))
            }

            val choices = chunk.optJSONArray("choices") ?: return@readSseEvents
            if (choices.length() == 0) return@readSseEvents
            val delta = choices.getJSONObject(0).optJSONObject("delta") ?: return@readSseEvents

            val rc = delta.optStringNonNull("reasoning_content")
            val rFallback = if (rc.isNullOrEmpty()) delta.optStringNonNull("reasoning") else null
            val reasoning = rc?.takeIf { it.isNotEmpty() } ?: rFallback
            if (!reasoning.isNullOrEmpty()) {
                if (reasoningKey == null) {
                    reasoningKey = if (!rc.isNullOrEmpty()) "reasoning_content" else "reasoning"
                }
                reasoningBuf.append(reasoning)
                markTtft()
                onDelta(StreamDelta.Thinking(reasoning))
            }

            val content = delta.optStringNonNull("content")
            if (!content.isNullOrEmpty()) {
                markTtft()
                textBuf.append(content)
                onDelta(StreamDelta.Text(content))
            }

            val tcArr = delta.optJSONArray("tool_calls")
            if (tcArr != null) {
                for (i in 0 until tcArr.length()) {
                    val tc = tcArr.getJSONObject(i)
                    val index = tc.optInt("index", i)
                    val entry = callMap.getOrPut(index) { MutableCall() }
                    val idPart = tc.optStringNonNull("id")
                    if (!idPart.isNullOrBlank()) entry.id = idPart
                    val fn = tc.optJSONObject("function")
                    val namePart = fn?.optStringNonNull("name")
                    if (!namePart.isNullOrEmpty()) entry.name += namePart
                    if (!entry.startedEmitted && entry.name.isNotBlank()) {
                        if (entry.id.isBlank()) entry.id = "call_$index"
                        entry.startedEmitted = true
                        markTtft()
                        onDelta(StreamDelta.ToolCallStart(index, entry.id, entry.name))
                    }
                    val argsPart = fn?.optStringNonNull("arguments")
                    if (!argsPart.isNullOrEmpty()) {
                        entry.args.append(argsPart)
                        val callId = entry.id.ifBlank { "call_$index" }
                        onDelta(StreamDelta.ToolCallArgsDelta(index, callId, argsPart))
                    }
                }
            }
        }

        val calls = mutableListOf<ToolCall>()
        val synthToolCalls = JSONArray()
        for ((index, tc) in callMap.entries.sortedBy { it.key }) {
            val id = tc.id.ifBlank { "call_$index" }
            val args = tc.args.toString().ifBlank { "{}" }
            calls.add(ToolCall(id, tc.name, args))
            synthToolCalls.put(
                JSONObject()
                    .put("id", id)
                    .put("type", "function")
                    .put("function", JSONObject().put("name", tc.name).put("arguments", args))
            )
        }
        val content = textBuf.toString().ifEmpty { null }
        val rawMsg = JSONObject().put("role", "assistant").put("content", content ?: JSONObject.NULL)
        if (reasoningBuf.isNotEmpty()) {
            rawMsg.put(reasoningKey ?: "reasoning_content", reasoningBuf.toString())
        }
        if (synthToolCalls.length() > 0) rawMsg.put("tool_calls", synthToolCalls)

        val latencyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
        val usage = finalizeUsage(
            model = model,
            promptTokens = promptTokens,
            completionTokens = completionTokens,
            totalTokens = totalTokens,
            providerCostUsd = providerCostUsd,
            cachedTokens = cachedTokens,
            ttftMs = if (ttftMs > 0L) ttftMs else latencyMs,
            latencyMs = latencyMs,
        )
        return ChatResponse(content, calls, rawMsg, usage)
    }

    private fun parseOpenAiCompatJson(respRaw: String, model: String, startMs: Long): ChatResponse {
        val root = JSONObject(respRaw)
        val choice = root.getJSONArray("choices").getJSONObject(0)
        val msg = choice.getJSONObject("message")
        val content = msg.optStringNonNull("content")
        val tcArr = msg.optJSONArray("tool_calls")
        val calls = mutableListOf<ToolCall>()
        if (tcArr != null) {
            for (i in 0 until tcArr.length()) {
                val tc = tcArr.getJSONObject(i)
                val fn = tc.getJSONObject("function")
                calls.add(
                    ToolCall(
                        id = tc.optString("id", "call_$i"),
                        name = fn.getString("name"),
                        argumentsJson = fn.optString("arguments", "{}"),
                    )
                )
            }
        }
        val uObj = root.optJSONObject("usage")
        val promptTokens = uObj?.optInt("prompt_tokens", 0) ?: 0
        val completionTokens = uObj?.optInt("completion_tokens", 0) ?: 0
        val totalTokens = uObj?.optInt("total_tokens", 0) ?: 0
        val cachedTokens = uObj?.optJSONObject("prompt_tokens_details")?.optInt("cached_tokens", 0) ?: 0
        val providerCost = uObj?.optJSONObject("opencode")?.optDouble("list_cost", 0.0)?.takeIf { it > 0.0 }
            ?: uObj?.optDouble("cost", 0.0)?.takeIf { it > 0.0 }
            ?: 0.0
        val latencyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
        val usage = finalizeUsage(
            model = model,
            promptTokens = promptTokens,
            completionTokens = completionTokens,
            totalTokens = totalTokens,
            providerCostUsd = providerCost,
            cachedTokens = cachedTokens,
            ttftMs = latencyMs,
            latencyMs = latencyMs,
        )
        return ChatResponse(content, calls, msg, usage)
    }

    private fun chatOpenAiResponses(
        config: RequestConfig,
        baseUrl: String,
        openAiMessages: JSONArray,
        openAiTools: JSONArray,
        onDelta: (StreamDelta) -> Unit,
        canRetry: () -> Boolean,
    ): ChatResponse {
        var instructions = ""
        val input = JSONArray()
        for (i in 0 until openAiMessages.length()) {
            val m = openAiMessages.getJSONObject(i)
            when (m.optString("role")) {
                "system" -> instructions = m.optString("content", "")
                "user" -> {
                    val content = m.get("content")
                    if (content is JSONArray) {
                        val parts = JSONArray()
                        for (j in 0 until content.length()) {
                            val p = content.getJSONObject(j)
                            when (p.optString("type")) {
                                "text" -> parts.put(JSONObject().put("type", "input_text").put("text", p.optString("text")))
                                "image_url" -> {
                                    val url = p.optJSONObject("image_url")?.optString("url", "") ?: ""
                                    if (url.isNotBlank()) {
                                        parts.put(JSONObject().put("type", "input_image").put("image_url", url))
                                    }
                                }
                            }
                        }
                        input.put(JSONObject().put("role", "user").put("content", parts))
                    } else {
                        input.put(JSONObject().put("role", "user").put("content", content.toString()))
                    }
                }
                "assistant" -> {
                    val text = if (m.isNull("content")) "" else m.optString("content", "")
                    if (text.isNotBlank()) {
                        input.put(JSONObject().put("role", "assistant").put("content", text))
                    }
                    val tcs = m.optJSONArray("tool_calls")
                    if (tcs != null) {
                        for (j in 0 until tcs.length()) {
                            val tc = tcs.getJSONObject(j)
                            val fn = tc.getJSONObject("function")
                            input.put(
                                JSONObject()
                                    .put("type", "function_call")
                                    .put("call_id", tc.optString("id"))
                                    .put("name", fn.getString("name"))
                                    .put("arguments", fn.optString("arguments", "{}"))
                            )
                        }
                    }
                }
                "tool" -> {
                    input.put(
                        JSONObject()
                            .put("type", "function_call_output")
                            .put("call_id", m.optString("tool_call_id"))
                            .put("output", m.optString("content", ""))
                    )
                }
            }
        }

        val respTools = JSONArray()
        for (i in 0 until openAiTools.length()) {
            val fn = openAiTools.getJSONObject(i).getJSONObject("function")
            respTools.put(
                JSONObject()
                    .put("type", "function")
                    .put("name", fn.getString("name"))
                    .put("description", fn.optString("description", ""))
                    .put("parameters", fn.getJSONObject("parameters"))
            )
        }

        val body = JSONObject().apply {
            put("model", config.model)
            if (instructions.isNotBlank()) put("instructions", instructions)
            put("input", input)
            if (respTools.length() > 0) put("tools", respTools)
            put("max_output_tokens", 8192)
            val effort = config.reasoningEffort.trim().lowercase(Locale.ROOT)
            if (effort.isNotBlank() && effort != "off") {
                put("reasoning", JSONObject().put("effort", effort))
            }
            if (config.stream) {
                put("stream", true)
            }
            if (config.promptCaching && config.sessionId.isNotBlank() &&
                (config.provider == PROVIDER_OPENAI ||
                    config.provider == PROVIDER_OPENCODE_ZEN ||
                    config.provider == PROVIDER_OPENCODE_GO)
            ) {
                put("prompt_cache_key", config.sessionId.take(64))
            }
        }
        val headers = baseHeaders(config, acceptSse = config.stream).apply {
            put("Authorization", "Bearer ${config.apiKey}")
        }

        val startMs = System.currentTimeMillis()
        return httpPostStreaming(
            urlStr = "$baseUrl/responses",
            headers = headers,
            jsonBody = body.toString(),
            canRetry = canRetry,
            onSse = { reader -> parseOpenAiResponsesSse(reader, config.model, startMs, onDelta) },
            onJson = { raw -> parseOpenAiResponsesJson(raw, config.model, startMs) },
        )
    }

    private fun parseOpenAiResponsesSse(
        reader: BufferedReader,
        model: String,
        startMs: Long,
        onDelta: (StreamDelta) -> Unit,
    ): ChatResponse {
        class RespCall(
            val index: Int,
            val itemId: String,
            val callId: String,
            val name: String,
            val args: StringBuilder = StringBuilder(),
        )

        val textBuf = StringBuilder()
        val callsByItemId = LinkedHashMap<String, RespCall>()
        val callsByIndex = LinkedHashMap<Int, RespCall>()
        var inTok = 0
        var outTok = 0
        var cachedTok = 0
        var ttftMs = 0L

        fun markTtft() {
            if (ttftMs == 0L) ttftMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
        }

        readSseEvents(reader, isCancelled = { activeCancelled.get() }) { event, data ->
            val obj = runCatching { JSONObject(data) }.getOrNull() ?: return@readSseEvents
            val type = obj.optString("type", event)
            when (type) {
                "response.reasoning_summary_text.delta", "response.reasoning_text.delta" -> {
                    val d = obj.optStringNonNull("delta")
                    if (!d.isNullOrEmpty()) {
                        markTtft()
                        onDelta(StreamDelta.Thinking(d))
                    }
                }
                "response.output_text.delta" -> {
                    val d = obj.optStringNonNull("delta")
                    if (!d.isNullOrEmpty()) {
                        markTtft()
                        textBuf.append(d)
                        onDelta(StreamDelta.Text(d))
                    }
                }
                "response.output_item.added" -> {
                    val item = obj.optJSONObject("item") ?: return@readSseEvents
                    if (item.optString("type") == "function_call") {
                        val outIdx = obj.optInt("output_index", callsByIndex.size)
                        val itemId = item.optString("id", "item_$outIdx")
                        val callId = item.optString("call_id", itemId)
                        val name = item.optString("name", "")
                        val initialArgs = item.optStringNonNull("arguments").orEmpty()
                        val tc = RespCall(outIdx, itemId, callId, name, StringBuilder(initialArgs))
                        callsByItemId[itemId] = tc
                        callsByIndex[outIdx] = tc
                        markTtft()
                        onDelta(StreamDelta.ToolCallStart(outIdx, callId, name))
                        if (initialArgs.isNotEmpty()) {
                            onDelta(StreamDelta.ToolCallArgsDelta(outIdx, callId, initialArgs))
                        }
                    }
                }
                "response.function_call_arguments.delta" -> {
                    val d = obj.optStringNonNull("delta")
                    if (!d.isNullOrEmpty()) {
                        val itemId = obj.optString("item_id", "")
                        val outIdx = obj.optInt("output_index", -1)
                        val tc = callsByItemId[itemId] ?: callsByIndex[outIdx]
                        if (tc != null) {
                            tc.args.append(d)
                            onDelta(StreamDelta.ToolCallArgsDelta(tc.index, tc.callId, d))
                        }
                    }
                }
                "response.function_call_arguments.done" -> {
                    val finalArgs = obj.optStringNonNull("arguments")
                    if (!finalArgs.isNullOrEmpty()) {
                        val itemId = obj.optString("item_id", "")
                        val outIdx = obj.optInt("output_index", -1)
                        val tc = callsByItemId[itemId] ?: callsByIndex[outIdx]
                        if (tc != null && tc.args.isEmpty()) {
                            tc.args.append(finalArgs)
                        }
                    }
                }
                "response.output_item.done" -> {
                    val item = obj.optJSONObject("item") ?: return@readSseEvents
                    if (item.optString("type") == "function_call") {
                        val outIdx = obj.optInt("output_index", callsByIndex.size)
                        val itemId = item.optString("id", "item_$outIdx")
                        val existing = callsByItemId[itemId] ?: callsByIndex[outIdx]
                        val finalArgs = item.optStringNonNull("arguments").orEmpty()
                        if (existing == null) {
                            val callId = item.optString("call_id", itemId)
                            val name = item.optString("name", "")
                            val tc = RespCall(outIdx, itemId, callId, name, StringBuilder(finalArgs))
                            callsByItemId[itemId] = tc
                            callsByIndex[outIdx] = tc
                        } else if (existing.args.isEmpty() && finalArgs.isNotEmpty()) {
                            existing.args.append(finalArgs)
                        }
                    }
                }
                "response.completed" -> {
                    val respObj = obj.optJSONObject("response")
                    val uObj = respObj?.optJSONObject("usage")
                    if (uObj != null) {
                        inTok = uObj.optInt("input_tokens", inTok)
                        outTok = uObj.optInt("output_tokens", outTok)
                        cachedTok = uObj.optJSONObject("input_tokens_details")?.optInt("cached_tokens", cachedTok) ?: cachedTok
                        val usage = finalizeUsage(
                            model = model,
                            promptTokens = inTok,
                            completionTokens = outTok,
                            totalTokens = inTok + outTok,
                            providerCostUsd = 0.0,
                            cachedTokens = cachedTok,
                            ttftMs = ttftMs,
                            latencyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L),
                        )
                        onDelta(StreamDelta.UsageUpdate(usage))
                    }
                }
                "error", "response.failed" -> {
                    val msg = obj.optJSONObject("error")?.optString("message")
                        ?: obj.optJSONObject("response")?.optJSONObject("error")?.optString("message")
                        ?: data.take(260)
                    throw IOException("Responses stream error: $msg")
                }
            }
        }

        val calls = mutableListOf<ToolCall>()
        val synthToolCalls = JSONArray()
        for (tc in callsByIndex.values.sortedBy { it.index }) {
            val args = tc.args.toString().ifBlank { "{}" }
            calls.add(ToolCall(tc.callId, tc.name, args))
            synthToolCalls.put(
                JSONObject()
                    .put("id", tc.callId)
                    .put("type", "function")
                    .put("function", JSONObject().put("name", tc.name).put("arguments", args))
            )
        }
        val joined = textBuf.toString().ifBlank { null }
        val synthMsg = JSONObject().put("role", "assistant").put("content", joined ?: JSONObject.NULL)
        if (synthToolCalls.length() > 0) synthMsg.put("tool_calls", synthToolCalls)

        val latencyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
        val usage = finalizeUsage(
            model = model,
            promptTokens = inTok,
            completionTokens = outTok,
            totalTokens = inTok + outTok,
            providerCostUsd = 0.0,
            cachedTokens = cachedTok,
            ttftMs = if (ttftMs > 0L) ttftMs else latencyMs,
            latencyMs = latencyMs,
        )
        return ChatResponse(joined, calls, synthMsg, usage)
    }

    private fun parseOpenAiResponsesJson(respRaw: String, model: String, startMs: Long): ChatResponse {
        val root = JSONObject(respRaw)
        val output = root.optJSONArray("output") ?: JSONArray()
        val textParts = mutableListOf<String>()
        val calls = mutableListOf<ToolCall>()
        val synthToolCalls = JSONArray()
        for (i in 0 until output.length()) {
            val item = output.getJSONObject(i)
            when (item.optString("type")) {
                "message" -> {
                    val contentArr = item.optJSONArray("content") ?: continue
                    for (j in 0 until contentArr.length()) {
                        val blk = contentArr.getJSONObject(j)
                        if (blk.optString("type") == "output_text" || blk.optString("type") == "text") {
                            textParts.add(blk.optString("text", ""))
                        }
                    }
                }
                "function_call" -> {
                    val callId = item.optString("call_id", item.optString("id", "call_$i"))
                    val name = item.getString("name")
                    val args = item.optString("arguments", "{}")
                    calls.add(ToolCall(callId, name, args))
                    synthToolCalls.put(
                        JSONObject()
                            .put("id", callId)
                            .put("type", "function")
                            .put("function", JSONObject().put("name", name).put("arguments", args))
                    )
                }
            }
        }
        val joined = textParts.joinToString("\n").ifBlank { root.optString("output_text", "").ifBlank { null } }
        val synthMsg = JSONObject().put("role", "assistant").put("content", joined ?: JSONObject.NULL)
        if (synthToolCalls.length() > 0) synthMsg.put("tool_calls", synthToolCalls)
        val uObj = root.optJSONObject("usage")
        val inTok = uObj?.optInt("input_tokens", 0) ?: 0
        val outTok = uObj?.optInt("output_tokens", 0) ?: 0
        val cachedTok = uObj?.optJSONObject("input_tokens_details")?.optInt("cached_tokens", 0) ?: 0
        val latencyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
        val usage = finalizeUsage(
            model = model,
            promptTokens = inTok,
            completionTokens = outTok,
            totalTokens = inTok + outTok,
            providerCostUsd = 0.0,
            cachedTokens = cachedTok,
            ttftMs = latencyMs,
            latencyMs = latencyMs,
        )
        return ChatResponse(joined, calls, synthMsg, usage)
    }

    private fun chatAnthropic(
        config: RequestConfig,
        baseUrl: String,
        openAiMessages: JSONArray,
        openAiTools: JSONArray,
        onDelta: (StreamDelta) -> Unit,
        canRetry: () -> Boolean,
    ): ChatResponse {
        var systemText = ""
        val anthropicMsgs = JSONArray()
        for (i in 0 until openAiMessages.length()) {
            val m = openAiMessages.getJSONObject(i)
            when (m.optString("role")) {
                "system" -> systemText = m.optString("content", "")
                "user" -> {
                    val content = m.get("content")
                    if (content is JSONArray) {
                        val blocks = JSONArray()
                        for (j in 0 until content.length()) {
                            val part = content.getJSONObject(j)
                            when (part.optString("type")) {
                                "text" -> blocks.put(JSONObject().put("type", "text").put("text", part.optString("text")))
                                "image_url" -> {
                                    val url = part.optJSONObject("image_url")?.optString("url", "") ?: ""
                                    val comma = url.indexOf(',')
                                    if (comma > 0) {
                                        val mime = url.substringAfter("data:").substringBefore(";", "image/jpeg")
                                        val b64 = url.substring(comma + 1)
                                        blocks.put(
                                            JSONObject().put("type", "image").put(
                                                "source",
                                                JSONObject().put("type", "base64").put("media_type", mime).put("data", b64)
                                            )
                                        )
                                    }
                                }
                            }
                        }
                        appendOrMergeAnthropic(anthropicMsgs, "user", blocks)
                    } else {
                        appendOrMergeAnthropic(
                            anthropicMsgs,
                            "user",
                            JSONArray().put(JSONObject().put("type", "text").put("text", content.toString())),
                        )
                    }
                }
                "assistant" -> {
                    val blocks = JSONArray()
                    val text = if (m.isNull("content")) "" else m.optString("content", "")
                    if (text.isNotBlank()) blocks.put(JSONObject().put("type", "text").put("text", text))
                    val tcs = m.optJSONArray("tool_calls")
                    if (tcs != null) {
                        for (j in 0 until tcs.length()) {
                            val tc = tcs.getJSONObject(j)
                            val fn = tc.getJSONObject("function")
                            val input = runCatching { JSONObject(fn.optString("arguments", "{}")) }.getOrDefault(JSONObject())
                            blocks.put(
                                JSONObject()
                                    .put("type", "tool_use")
                                    .put("id", tc.optString("id"))
                                    .put("name", fn.getString("name"))
                                    .put("input", input)
                            )
                        }
                    }
                    if (blocks.length() > 0) {
                        appendOrMergeAnthropic(anthropicMsgs, "assistant", blocks)
                    }
                }
                "tool" -> {
                    val block = JSONObject()
                        .put("type", "tool_result")
                        .put("tool_use_id", m.optString("tool_call_id"))
                        .put("content", m.optString("content", ""))
                    appendOrMergeAnthropic(anthropicMsgs, "user", JSONArray().put(block))
                }
            }
        }

        val anthropicTools = JSONArray()
        for (i in 0 until openAiTools.length()) {
            val fn = openAiTools.getJSONObject(i).getJSONObject("function")
            anthropicTools.put(
                JSONObject()
                    .put("name", fn.getString("name"))
                    .put("description", fn.optString("description", ""))
                    .put("input_schema", fn.getJSONObject("parameters"))
            )
        }

        val body = JSONObject().apply {
            put("model", config.model)
            put("max_tokens", 8192)
            if (systemText.isNotBlank()) {
                if (config.promptCaching) {
                    put(
                        "system",
                        JSONArray().put(
                            JSONObject()
                                .put("type", "text")
                                .put("text", systemText)
                                .put("cache_control", JSONObject().put("type", "ephemeral"))
                        )
                    )
                } else {
                    put("system", systemText)
                }
            }
            if (config.promptCaching) {
                markAnthropicConversationCacheBreakpoint(anthropicMsgs)
            }
            put("messages", anthropicMsgs)
            if (anthropicTools.length() > 0) put("tools", anthropicTools)
            if (config.stream) put("stream", true)
        }
        val headers = baseHeaders(config, acceptSse = config.stream).apply {
            put("x-api-key", config.apiKey)
            put("anthropic-version", "2023-06-01")
        }

        val startMs = System.currentTimeMillis()
        return httpPostStreaming(
            urlStr = "$baseUrl/messages",
            headers = headers,
            jsonBody = body.toString(),
            canRetry = canRetry,
            onSse = { reader -> parseAnthropicSse(reader, config.model, startMs, onDelta) },
            onJson = { raw -> parseAnthropicJson(raw, config.model, startMs) },
        )
    }

    private fun parseAnthropicSse(
        reader: BufferedReader,
        model: String,
        startMs: Long,
        onDelta: (StreamDelta) -> Unit,
    ): ChatResponse {
        class AnthropicBlock(
            val index: Int,
            val type: String,
            val id: String = "",
            val name: String = "",
            val inputJson: StringBuilder = StringBuilder(),
        )

        val textBuf = StringBuilder()
        val blocks = LinkedHashMap<Int, AnthropicBlock>()
        var inputTokens = 0
        var outputTokens = 0
        var cachedTokens = 0
        var ttftMs = 0L

        fun markTtft() {
            if (ttftMs == 0L) ttftMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
        }

        readSseEvents(reader, isCancelled = { activeCancelled.get() }) { event, data ->
            val obj = runCatching { JSONObject(data) }.getOrNull() ?: return@readSseEvents
            val type = obj.optString("type", event)
            when (type) {
                "message_start" -> {
                    val u = obj.optJSONObject("message")?.optJSONObject("usage")
                    if (u != null) {
                        val rawIn = u.optInt("input_tokens", 0)
                        val cacheRead = u.optInt("cache_read_input_tokens", 0)
                        val cacheCreate = u.optInt("cache_creation_input_tokens", 0)
                        inputTokens = rawIn + cacheRead + cacheCreate
                        cachedTokens = cacheRead
                        outputTokens = u.optInt("output_tokens", outputTokens)
                    }
                }
                "content_block_start" -> {
                    val idx = obj.optInt("index", blocks.size)
                    val blk = obj.optJSONObject("content_block") ?: return@readSseEvents
                    val blkType = blk.optString("type", "")
                    when (blkType) {
                        "tool_use" -> {
                            val id = blk.optString("id", "call_$idx")
                            val name = blk.optString("name", "")
                            blocks[idx] = AnthropicBlock(idx, "tool_use", id, name)
                            markTtft()
                            onDelta(StreamDelta.ToolCallStart(idx, id, name))
                        }
                        "text" -> {
                            blocks[idx] = AnthropicBlock(idx, "text")
                            val initial = blk.optStringNonNull("text")
                            if (!initial.isNullOrEmpty()) {
                                markTtft()
                                textBuf.append(initial)
                                onDelta(StreamDelta.Text(initial))
                            }
                        }
                        "thinking" -> {
                            blocks[idx] = AnthropicBlock(idx, "thinking")
                            val initial = blk.optStringNonNull("thinking")
                            if (!initial.isNullOrEmpty()) {
                                markTtft()
                                onDelta(StreamDelta.Thinking(initial))
                            }
                        }
                        else -> blocks[idx] = AnthropicBlock(idx, blkType)
                    }
                }
                "content_block_delta" -> {
                    val idx = obj.optInt("index", 0)
                    val delta = obj.optJSONObject("delta") ?: return@readSseEvents
                    when (delta.optString("type", "")) {
                        "thinking_delta" -> {
                            val t = delta.optStringNonNull("thinking")
                            if (!t.isNullOrEmpty()) {
                                markTtft()
                                onDelta(StreamDelta.Thinking(t))
                            }
                        }
                        "text_delta" -> {
                            val t = delta.optStringNonNull("text")
                            if (!t.isNullOrEmpty()) {
                                markTtft()
                                textBuf.append(t)
                                onDelta(StreamDelta.Text(t))
                            }
                        }
                        "input_json_delta" -> {
                            val partial = delta.optStringNonNull("partial_json")
                            if (!partial.isNullOrEmpty()) {
                                val blk = blocks[idx]
                                blk?.inputJson?.append(partial)
                                onDelta(StreamDelta.ToolCallArgsDelta(idx, blk?.id ?: "call_$idx", partial))
                            }
                        }
                    }
                }
                "message_delta" -> {
                    val u = obj.optJSONObject("usage")
                    if (u != null) {
                        outputTokens = u.optInt("output_tokens", outputTokens)
                        if (u.has("input_tokens")) {
                            val cacheRead = u.optInt("cache_read_input_tokens", cachedTokens)
                            val cacheCreate = u.optInt("cache_creation_input_tokens", 0)
                            inputTokens = u.optInt("input_tokens", 0) + cacheRead + cacheCreate
                            cachedTokens = cacheRead
                        } else if (u.has("cache_read_input_tokens")) {
                            cachedTokens = u.optInt("cache_read_input_tokens", cachedTokens)
                        }
                        val usage = finalizeUsage(
                            model = model,
                            promptTokens = inputTokens,
                            completionTokens = outputTokens,
                            totalTokens = inputTokens + outputTokens,
                            providerCostUsd = 0.0,
                            cachedTokens = cachedTokens,
                            ttftMs = ttftMs,
                            latencyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L),
                        )
                        onDelta(StreamDelta.UsageUpdate(usage))
                    }
                }
                "error" -> {
                    val msg = obj.optJSONObject("error")?.optString("message", data) ?: data
                    throw IOException("Anthropic stream error: $msg")
                }
            }
        }

        val calls = mutableListOf<ToolCall>()
        val synthToolCalls = JSONArray()
        for (blk in blocks.values.sortedBy { it.index }) {
            if (blk.type == "tool_use") {
                val args = blk.inputJson.toString().ifBlank { "{}" }
                calls.add(ToolCall(blk.id, blk.name, args))
                synthToolCalls.put(
                    JSONObject()
                        .put("id", blk.id)
                        .put("type", "function")
                        .put("function", JSONObject().put("name", blk.name).put("arguments", args))
                )
            }
        }
        val joined = textBuf.toString().ifBlank { null }
        val synthMsg = JSONObject().put("role", "assistant").put("content", joined ?: JSONObject.NULL)
        if (synthToolCalls.length() > 0) synthMsg.put("tool_calls", synthToolCalls)

        val latencyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
        val usage = finalizeUsage(
            model = model,
            promptTokens = inputTokens,
            completionTokens = outputTokens,
            totalTokens = inputTokens + outputTokens,
            providerCostUsd = 0.0,
            cachedTokens = cachedTokens,
            ttftMs = if (ttftMs > 0L) ttftMs else latencyMs,
            latencyMs = latencyMs,
        )
        return ChatResponse(joined, calls, synthMsg, usage)
    }

    private fun parseAnthropicJson(respRaw: String, model: String, startMs: Long): ChatResponse {
        val root = JSONObject(respRaw)
        val contentArr = root.optJSONArray("content") ?: JSONArray()
        val textParts = mutableListOf<String>()
        val calls = mutableListOf<ToolCall>()
        val synthToolCalls = JSONArray()
        for (i in 0 until contentArr.length()) {
            val blk = contentArr.getJSONObject(i)
            when (blk.optString("type")) {
                "text" -> textParts.add(blk.optString("text", ""))
                "tool_use" -> {
                    val id = blk.optString("id", "call_$i")
                    val name = blk.getString("name")
                    val args = blk.optJSONObject("input")?.toString() ?: "{}"
                    calls.add(ToolCall(id, name, args))
                    synthToolCalls.put(
                        JSONObject()
                            .put("id", id)
                            .put("type", "function")
                            .put("function", JSONObject().put("name", name).put("arguments", args))
                    )
                }
            }
        }
        val joined = textParts.joinToString("\n").ifBlank { null }
        val synthMsg = JSONObject().put("role", "assistant").put("content", joined ?: JSONObject.NULL)
        if (synthToolCalls.length() > 0) synthMsg.put("tool_calls", synthToolCalls)
        val uObj = root.optJSONObject("usage")
        val rawIn = uObj?.optInt("input_tokens", 0) ?: 0
        val cacheRead = uObj?.optInt("cache_read_input_tokens", 0) ?: 0
        val cacheCreate = uObj?.optInt("cache_creation_input_tokens", 0) ?: 0
        val inTok = rawIn + cacheRead + cacheCreate
        val outTok = uObj?.optInt("output_tokens", 0) ?: 0
        val latencyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
        val usage = finalizeUsage(
            model = model,
            promptTokens = inTok,
            completionTokens = outTok,
            totalTokens = inTok + outTok,
            providerCostUsd = 0.0,
            cachedTokens = cacheRead,
            ttftMs = latencyMs,
            latencyMs = latencyMs,
        )
        return ChatResponse(joined, calls, synthMsg, usage)
    }

    /** Anthropic requires strictly alternating user/assistant turns; merge consecutive same-role blocks. */
    private fun appendOrMergeAnthropic(msgs: JSONArray, role: String, blocks: JSONArray) {
        if (msgs.length() > 0) {
            val last = msgs.getJSONObject(msgs.length() - 1)
            if (last.optString("role") == role) {
                val arr = last.optJSONArray("content")
                if (arr != null) {
                    for (i in 0 until blocks.length()) arr.put(blocks.get(i))
                    return
                }
            }
        }
        msgs.put(JSONObject().put("role", role).put("content", blocks))
    }

    internal fun buildGeminiContents(openAiMessages: JSONArray): Pair<String, JSONArray> {
        var systemText = ""
        val contents = JSONArray()
        val callIdToName = mutableMapOf<String, String>()
        for (i in 0 until openAiMessages.length()) {
            val m = openAiMessages.getJSONObject(i)
            when (m.optString("role")) {
                "system" -> systemText = m.optString("content", "")
                "user" -> {
                    val parts = JSONArray()
                    val content = m.get("content")
                    if (content is JSONArray) {
                        for (j in 0 until content.length()) {
                            val p = content.getJSONObject(j)
                            when (p.optString("type")) {
                                "text" -> parts.put(JSONObject().put("text", p.optString("text")))
                                "image_url" -> {
                                    val url = p.optJSONObject("image_url")?.optString("url", "") ?: ""
                                    val comma = url.indexOf(',')
                                    if (comma > 0) {
                                        val mime = url.substringAfter("data:").substringBefore(";", "image/jpeg")
                                        val b64 = url.substring(comma + 1)
                                        parts.put(
                                            JSONObject().put(
                                                "inlineData",
                                                JSONObject().put("mimeType", mime).put("data", b64)
                                            )
                                        )
                                    }
                                }
                            }
                        }
                    } else {
                        parts.put(JSONObject().put("text", content.toString()))
                    }
                    if (parts.length() > 0) appendOrMergeGemini(contents, "user", parts)
                }
                "assistant" -> {
                    val parts = JSONArray()
                    val text = if (m.isNull("content")) "" else m.optString("content", "")
                    if (text.isNotBlank()) parts.put(JSONObject().put("text", text))
                    val tcs = m.optJSONArray("tool_calls")
                    if (tcs != null) {
                        for (j in 0 until tcs.length()) {
                            val tc = tcs.getJSONObject(j)
                            val fn = tc.getJSONObject("function")
                            val name = fn.getString("name")
                            callIdToName[tc.optString("id")] = name
                            val args = runCatching { JSONObject(fn.optString("arguments", "{}")) }.getOrDefault(JSONObject())
                            val fcPart = JSONObject().put("functionCall", JSONObject().put("name", name).put("args", args))
                            val sig = tc.optString("thoughtSignature", "")
                            if (sig.isNotBlank()) fcPart.put("thoughtSignature", sig)
                            parts.put(fcPart)
                        }
                    }
                    if (parts.length() > 0) appendOrMergeGemini(contents, "model", parts)
                }
                "tool" -> {
                    val name = callIdToName[m.optString("tool_call_id")] ?: "sh"
                    val part = JSONObject().put(
                        "functionResponse",
                        JSONObject()
                            .put("name", name)
                            .put("response", JSONObject().put("result", m.optString("content", "")))
                    )
                    appendOrMergeGemini(contents, "user", JSONArray().put(part))
                }
            }
        }
        return systemText to contents
    }

    /** Gemini requires strictly alternating user/model turns and grouped parallel functionResponse parts. */
    private fun appendOrMergeGemini(contents: JSONArray, role: String, parts: JSONArray) {
        if (contents.length() > 0) {
            val last = contents.getJSONObject(contents.length() - 1)
            if (last.optString("role") == role) {
                val arr = last.optJSONArray("parts")
                if (arr != null) {
                    for (i in 0 until parts.length()) arr.put(parts.get(i))
                    return
                }
            }
        }
        contents.put(JSONObject().put("role", role).put("parts", parts))
    }

    private fun chatGemini(
        config: RequestConfig,
        baseUrl: String,
        openAiMessages: JSONArray,
        openAiTools: JSONArray,
        onDelta: (StreamDelta) -> Unit,
        canRetry: () -> Boolean,
    ): ChatResponse {
        val (systemText, contents) = buildGeminiContents(openAiMessages)

        val decls = JSONArray()
        for (i in 0 until openAiTools.length()) {
            val fn = openAiTools.getJSONObject(i).getJSONObject("function")
            decls.put(
                JSONObject()
                    .put("name", fn.getString("name"))
                    .put("description", fn.optString("description", ""))
                    .put("parameters", fn.getJSONObject("parameters"))
            )
        }

        val body = JSONObject().apply {
            if (systemText.isNotBlank()) {
                put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemText))))
            }
            put("contents", contents)
            if (decls.length() > 0) {
                put("tools", JSONArray().put(JSONObject().put("functionDeclarations", decls)))
            }
            put("generationConfig", JSONObject().put("maxOutputTokens", 8192))
        }
        val headers = baseHeaders(config, acceptSse = config.stream).apply {
            put("x-goog-api-key", config.apiKey)
            if (config.provider != PROVIDER_GEMINI) {
                put("Authorization", "Bearer ${config.apiKey}")
            }
        }

        val startMs = System.currentTimeMillis()
        val streamUrl = "$baseUrl/models/${config.model}:streamGenerateContent?alt=sse"
        val nonStreamUrl = "$baseUrl/models/${config.model}:generateContent"

        if (!config.stream) {
            return httpPostStreaming(
                urlStr = nonStreamUrl,
                headers = headers,
                jsonBody = body.toString(),
                canRetry = canRetry,
                onSse = { reader -> parseGeminiSse(reader, config.model, startMs, onDelta) },
                onJson = { raw -> parseGeminiJson(raw, config.model, startMs) },
            )
        }

        return try {
            httpPostStreaming(
                urlStr = streamUrl,
                headers = headers,
                jsonBody = body.toString(),
                canRetry = canRetry,
                onSse = { reader -> parseGeminiSse(reader, config.model, startMs, onDelta) },
                onJson = { raw -> parseGeminiJson(raw, config.model, startMs) },
            )
        } catch (e: HttpStatusException) {
            if (e.statusCode == 404) {
                val fallbackHeaders = baseHeaders(config, acceptSse = false).apply {
                    put("x-goog-api-key", config.apiKey)
                    if (config.provider != PROVIDER_GEMINI) {
                        put("Authorization", "Bearer ${config.apiKey}")
                    }
                }
                httpPostStreaming(
                    urlStr = nonStreamUrl,
                    headers = fallbackHeaders,
                    jsonBody = body.toString(),
                    canRetry = canRetry,
                    onSse = { reader -> parseGeminiSse(reader, config.model, startMs, onDelta) },
                    onJson = { raw -> parseGeminiJson(raw, config.model, startMs) },
                )
            } else {
                throw e
            }
        }
    }

    private fun parseGeminiSse(
        reader: BufferedReader,
        model: String,
        startMs: Long,
        onDelta: (StreamDelta) -> Unit,
    ): ChatResponse {
        val textBuf = StringBuilder()
        val calls = mutableListOf<ToolCall>()
        val synthToolCalls = JSONArray()
        var inTok = 0
        var outTok = 0
        var cachedTok = 0
        var ttftMs = 0L

        fun markTtft() {
            if (ttftMs == 0L) ttftMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
        }

        readSseEvents(reader, isCancelled = { activeCancelled.get() }) { _, data ->
            val root = runCatching { JSONObject(data) }.getOrNull() ?: return@readSseEvents
            val cand = root.optJSONArray("candidates")?.optJSONObject(0)
            val parts = cand?.optJSONObject("content")?.optJSONArray("parts")
            if (parts != null) {
                for (i in 0 until parts.length()) {
                    val p = parts.getJSONObject(i)
                    val isThought = p.optBoolean("thought", false)
                    val text = p.optStringNonNull("text")
                    if (!text.isNullOrEmpty()) {
                        markTtft()
                        if (isThought) {
                            onDelta(StreamDelta.Thinking(text))
                        } else {
                            textBuf.append(text)
                            onDelta(StreamDelta.Text(text))
                        }
                    }
                    val fc = p.optJSONObject("functionCall")
                    if (fc != null) {
                        val idx = calls.size
                        val id = fc.optString("id", "").ifBlank { "call_gem_${UUID.randomUUID().toString().take(8)}" }
                        val name = fc.getString("name")
                        val args = fc.optJSONObject("args")?.toString() ?: "{}"
                        markTtft()
                        onDelta(StreamDelta.ToolCallStart(idx, id, name))
                        onDelta(StreamDelta.ToolCallArgsDelta(idx, id, args))
                        calls.add(ToolCall(id, name, args))
                        val tcObj = JSONObject()
                            .put("id", id)
                            .put("type", "function")
                            .put("function", JSONObject().put("name", name).put("arguments", args))
                        val thoughtSig = p.optString("thoughtSignature", "")
                        if (thoughtSig.isNotBlank()) tcObj.put("thoughtSignature", thoughtSig)
                        synthToolCalls.put(tcObj)
                    }
                }
            }

            val uObj = root.optJSONObject("usageMetadata")
            if (uObj != null) {
                inTok = uObj.optInt("promptTokenCount", inTok)
                outTok = uObj.optInt("candidatesTokenCount", outTok)
                cachedTok = uObj.optInt("cachedContentTokenCount", cachedTok)
                val usage = finalizeUsage(
                    model = model,
                    promptTokens = inTok,
                    completionTokens = outTok,
                    totalTokens = inTok + outTok,
                    providerCostUsd = 0.0,
                    cachedTokens = cachedTok,
                    ttftMs = ttftMs,
                    latencyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L),
                )
                onDelta(StreamDelta.UsageUpdate(usage))
            }
        }

        val joined = textBuf.toString().ifBlank { null }
        val synthMsg = JSONObject().put("role", "assistant").put("content", joined ?: JSONObject.NULL)
        if (synthToolCalls.length() > 0) synthMsg.put("tool_calls", synthToolCalls)

        val latencyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
        val usage = finalizeUsage(
            model = model,
            promptTokens = inTok,
            completionTokens = outTok,
            totalTokens = inTok + outTok,
            providerCostUsd = 0.0,
            cachedTokens = cachedTok,
            ttftMs = if (ttftMs > 0L) ttftMs else latencyMs,
            latencyMs = latencyMs,
        )
        return ChatResponse(joined, calls, synthMsg, usage)
    }

    private fun parseGeminiJson(respRaw: String, model: String, startMs: Long): ChatResponse {
        val trimmed = respRaw.trim()
        val roots = if (trimmed.startsWith("[")) {
            val arr = JSONArray(trimmed)
            List(arr.length()) { arr.getJSONObject(it) }
        } else {
            listOf(JSONObject(trimmed))
        }

        val textParts = mutableListOf<String>()
        val calls = mutableListOf<ToolCall>()
        val synthToolCalls = JSONArray()
        var inTok = 0
        var outTok = 0
        var cachedTok = 0

        for (root in roots) {
            val cand = root.optJSONArray("candidates")?.optJSONObject(0)
            val parts = cand?.optJSONObject("content")?.optJSONArray("parts") ?: JSONArray()
            for (i in 0 until parts.length()) {
                val p = parts.getJSONObject(i)
                val isThought = p.optBoolean("thought", false)
                if (!isThought && p.has("text")) {
                    val t = p.optStringNonNull("text")
                    if (!t.isNullOrEmpty()) textParts.add(t)
                }
                val fc = p.optJSONObject("functionCall")
                if (fc != null) {
                    val id = fc.optString("id", "").ifBlank { "call_gem_${UUID.randomUUID().toString().take(8)}" }
                    val name = fc.getString("name")
                    val args = fc.optJSONObject("args")?.toString() ?: "{}"
                    calls.add(ToolCall(id, name, args))
                    val tcObj = JSONObject()
                        .put("id", id)
                        .put("type", "function")
                        .put("function", JSONObject().put("name", name).put("arguments", args))
                    val thoughtSig = p.optString("thoughtSignature", "")
                    if (thoughtSig.isNotBlank()) tcObj.put("thoughtSignature", thoughtSig)
                    synthToolCalls.put(tcObj)
                }
            }
            val uObj = root.optJSONObject("usageMetadata")
            if (uObj != null) {
                inTok = uObj.optInt("promptTokenCount", inTok)
                outTok = uObj.optInt("candidatesTokenCount", outTok)
                cachedTok = uObj.optInt("cachedContentTokenCount", cachedTok)
            }
        }

        val joined = textParts.joinToString("").ifBlank { null }
        val synthMsg = JSONObject().put("role", "assistant").put("content", joined ?: JSONObject.NULL)
        if (synthToolCalls.length() > 0) synthMsg.put("tool_calls", synthToolCalls)
        val latencyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
        val usage = finalizeUsage(
            model = model,
            promptTokens = inTok,
            completionTokens = outTok,
            totalTokens = inTok + outTok,
            providerCostUsd = 0.0,
            cachedTokens = cachedTok,
            ttftMs = latencyMs,
            latencyMs = latencyMs,
        )
        return ChatResponse(joined, calls, synthMsg, usage)
    }

    private fun httpGet(urlStr: String): String {
        val request = Request.Builder()
            .url(urlStr)
            .get()
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json")
            .build()
        modelsClient.newCall(request).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw HttpStatusException(resp.code, formatHttpError(resp.code, text), resp.header("Retry-After"))
            }
            return text
        }
    }

    private fun httpPostStreaming(
        urlStr: String,
        headers: Map<String, String>,
        jsonBody: String,
        canRetry: () -> Boolean = { true },
        onSse: (BufferedReader) -> ChatResponse,
        onJson: (String) -> ChatResponse,
    ): ChatResponse {
        val requestBody = jsonBody.toByteArray(StandardCharsets.UTF_8).toRequestBody(JSON_MEDIA_TYPE)
        val request = Request.Builder()
            .url(urlStr)
            .apply {
                for ((k, v) in headers) {
                    header(k, v)
                }
            }
            .post(requestBody)
            .build()
        return SseStreamClient.executeWithRetry(
            maxAttempts = SseStreamClient.DEFAULT_MAX_ATTEMPTS,
            baseDelayMs = retryBaseDelayMs,
            maxDelayMs = SseStreamClient.MAX_RETRY_DELAY_MS,
            isCancelled = { activeCancelled.get() },
            canRetry = canRetry,
        ) {
            val call = httpClient.newCall(request)
            activeCall.set(call)
            try {
                if (activeCancelled.get()) {
                    call.cancel()
                    throw IOException("Request cancelled.")
                }
                call.execute().use { resp ->
                    if (!resp.isSuccessful) {
                        val text = resp.body?.string().orEmpty()
                        throw HttpStatusException(resp.code, formatHttpError(resp.code, text), resp.header("Retry-After"))
                    }
                    val contentType = resp.header("Content-Type").orEmpty().lowercase(Locale.ROOT)
                    val body = resp.body
                    val result = if (contentType.contains("text/event-stream")) {
                        val stream = body?.byteStream() ?: throw IOException("Empty SSE response body.")
                        BufferedReader(InputStreamReader(stream, StandardCharsets.UTF_8)).use { reader ->
                            onSse(reader)
                        }
                    } else {
                        onJson(body?.string().orEmpty())
                    }
                    if (activeCancelled.get()) {
                        throw IOException("Request cancelled.")
                    }
                    result
                }
            } finally {
                activeCall.compareAndSet(call, null)
            }
        }
    }

    private fun formatHttpError(code: Int, rawBody: String): String = when (code) {
        401 -> "Invalid API key (HTTP 401). Check your key in Settings."
        403 -> "Access denied for this model (HTTP 403)."
        429 -> "Rate limited (HTTP 429). Wait a moment or switch to a fast model."
        else -> "HTTP $code: ${extractErrorMessage(rawBody)}"
    }

    private fun extractErrorMessage(raw: String): String = runCatching {
        val obj = JSONObject(raw)
        obj.optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() }
            ?: obj.optString("message").takeIf { it.isNotBlank() }
            ?: raw.take(260)
    }.getOrDefault(raw.take(260))

    private fun stripOpenAiUnsupportedReasoningFields(messages: JSONArray): JSONArray {
        var needsCopy = false
        for (i in 0 until messages.length()) {
            val m = messages.optJSONObject(i) ?: continue
            if (m.optString("role") == "assistant" && (m.has("reasoning_content") || m.has("reasoning"))) {
                needsCopy = true
                break
            }
        }
        if (!needsCopy) return messages
        val out = JSONArray()
        for (i in 0 until messages.length()) {
            val m = messages.optJSONObject(i)
            if (m != null && m.optString("role") == "assistant" && (m.has("reasoning_content") || m.has("reasoning"))) {
                val copy = JSONObject(m.toString())
                copy.remove("reasoning_content")
                copy.remove("reasoning")
                out.put(copy)
            } else {
                out.put(messages.get(i))
            }
        }
        return out
    }

    private fun isOpenRouterAnthropicModel(model: String): Boolean {
        val m = model.trim().lowercase(Locale.ROOT)
        return m.startsWith("anthropic/") || m.startsWith("claude-")
    }

    private fun markAnthropicConversationCacheBreakpoint(anthropicMsgs: JSONArray) {
        for (i in anthropicMsgs.length() - 1 downTo 0) {
            val msg = anthropicMsgs.optJSONObject(i) ?: continue
            if (msg.optString("role") != "user") continue
            val content = msg.optJSONArray("content") ?: continue
            for (j in content.length() - 1 downTo 0) {
                val block = content.optJSONObject(j) ?: continue
                val eligible = when (block.optString("type")) {
                    "text" -> block.optString("text").isNotBlank()
                    "tool_result" -> block.optString("content").isNotBlank()
                    "image" -> !block.optJSONObject("source")?.optString("data").isNullOrBlank()
                    else -> false
                }
                if (eligible) {
                    block.put("cache_control", JSONObject().put("type", "ephemeral"))
                    return
                }
            }
        }
    }

    private fun JSONObject.optStringNonNull(key: String): String? =
        if (!has(key) || isNull(key)) null else optString(key)
}

interface LlmBackend {
    fun chat(
        config: ProviderClient.RequestConfig,
        messages: JSONArray,
        tools: JSONArray,
    ): ProviderClient.ChatResponse = chatStream(config, messages, tools) {}

    fun chatStream(
        config: ProviderClient.RequestConfig,
        messages: JSONArray,
        tools: JSONArray,
        onDelta: (StreamDelta) -> Unit = {},
    ): ProviderClient.ChatResponse = chat(config, messages, tools)

    fun cancelActive()
}
