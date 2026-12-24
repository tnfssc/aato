package page.sharath.aato.core

import java.io.BufferedReader
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.Locale
import java.util.concurrent.ThreadLocalRandom

/**
 * Real-time streaming deltas emitted by [LlmBackend.chatStream] across all supported protocols.
 */
sealed interface StreamDelta {
    data class Thinking(val text: String) : StreamDelta
    data class Text(val text: String) : StreamDelta
    data class ToolCallStart(val index: Int, val id: String, val name: String) : StreamDelta
    data class ToolCallArgsDelta(val index: Int, val id: String, val delta: String) : StreamDelta
    data class UsageUpdate(val usage: ProviderClient.Usage) : StreamDelta
}

/**
 * HTTP failure carrying status code and optional `Retry-After` header for backoff decisions.
 */
class HttpStatusException(
    val statusCode: Int,
    val friendlyMessage: String,
    val retryAfterHeader: String? = null,
) : IOException(friendlyMessage)

/**
 * Pure-JVM Server-Sent Events (SSE) parser conforming to the WHATWG EventSource format.
 *
 * Handles:
 * - CRLF (`\r\n`) and LF (`\n`) line endings (and optional UTF-8 BOM on first line)
 * - Comment lines starting with `:` (e.g., keep-alive pings)
 * - Multi-line `data:` concatenation separated by `\n`
 * - `[DONE]` stream termination sentinel
 * - Graceful EOF flush if the stream ends without a trailing blank line
 */
fun readSseEvents(
    reader: BufferedReader,
    onEvent: (event: String, data: String) -> Unit,
) {
    readSseEvents(reader, isCancelled = { false }, onEvent = onEvent)
}

/**
 * Pure-JVM SSE parser with cooperative cancellation check between lines.
 */
fun readSseEvents(
    reader: BufferedReader,
    isCancelled: () -> Boolean,
    onEvent: (event: String, data: String) -> Unit,
) {
    var eventName = "message"
    val dataLines = mutableListOf<String>()
    var firstLine = true

    fun dispatch(): Boolean {
        if (dataLines.isEmpty()) {
            eventName = "message"
            return true
        }
        val payload = dataLines.joinToString("\n")
        val currentEvent = eventName
        dataLines.clear()
        eventName = "message"
        if (payload.trim() == "[DONE]") {
            return false
        }
        onEvent(currentEvent, payload)
        return true
    }

    while (!isCancelled()) {
        val rawLine = reader.readLine() ?: break
        val line = if (firstLine) {
            firstLine = false
            rawLine.removePrefix("\uFEFF")
        } else {
            rawLine
        }

        if (line.isEmpty()) {
            if (!dispatch()) return
            continue
        }
        if (line.startsWith(":")) {
            continue
        }

        val colonIdx = line.indexOf(':')
        val field: String
        val value: String
        if (colonIdx < 0) {
            field = line
            value = ""
        } else {
            field = line.substring(0, colonIdx)
            val afterColon = line.substring(colonIdx + 1)
            value = if (afterColon.startsWith(" ")) afterColon.substring(1) else afterColon
        }

        when (field) {
            "event" -> eventName = value.ifBlank { "message" }
            "data" -> dataLines.add(value)
        }
    }

    if (!isCancelled()) {
        dispatch()
    }
}

/**
 * Retry and jittered exponential backoff utilities for transient LLM API errors.
 */
object SseStreamClient {
    const val DEFAULT_MAX_ATTEMPTS = 3
    const val DEFAULT_BASE_DELAY_MS = 500L
    const val MAX_RETRY_DELAY_MS = 6_000L

    fun isRetryableStatus(statusCode: Int): Boolean =
        statusCode == 429 || statusCode == 500 || statusCode == 502 || statusCode == 503 || statusCode == 504

    /**
     * Parses a numeric `Retry-After` header (seconds, integer or decimal) into milliseconds,
     * capped at [maxDelayMs]. Returns `null` if missing or non-numeric.
     */
    fun parseRetryAfterMs(headerValue: String?, maxDelayMs: Long = MAX_RETRY_DELAY_MS): Long? {
        val trimmed = headerValue?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val seconds = trimmed.toDoubleOrNull() ?: return null
        if (seconds.isNaN() || seconds.isInfinite() || seconds < 0.0) return null
        val ms = (seconds * 1_000.0).toLong()
        return ms.coerceIn(0L, maxDelayMs)
    }

    /**
     * Computes jittered exponential backoff delay for retry [attempt] (0-indexed),
     * preferring numeric `Retry-After` when present and capping at [maxDelayMs].
     */
    fun computeBackoffDelayMs(
        attempt: Int,
        retryAfterHeader: String? = null,
        baseDelayMs: Long = DEFAULT_BASE_DELAY_MS,
        maxDelayMs: Long = MAX_RETRY_DELAY_MS,
    ): Long {
        parseRetryAfterMs(retryAfterHeader, maxDelayMs)?.let { return it }
        val shift = attempt.coerceIn(0, 10)
        val expDelay = (baseDelayMs * (1L shl shift)).coerceAtMost(maxDelayMs)
        val jitterBound = (expDelay / 4L).coerceAtLeast(1L)
        val jitter = ThreadLocalRandom.current().nextLong(0L, jitterBound + 1L)
        return (expDelay + jitter).coerceIn(0L, maxDelayMs)
    }

    /**
     * Executes [block] with up to [maxAttempts] attempts on retryable HTTP statuses
     * (`429`, `500`, `502`, `503`, `504`) or [SocketTimeoutException].
     * Never retries when [isCancelled] returns true.
     */
    fun <T> executeWithRetry(
        maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
        baseDelayMs: Long = DEFAULT_BASE_DELAY_MS,
        maxDelayMs: Long = MAX_RETRY_DELAY_MS,
        isCancelled: () -> Boolean = { false },
        sleepFn: (Long) -> Unit = { Thread.sleep(it) },
        block: (attempt: Int) -> T,
    ): T {
        val totalAttempts = maxAttempts.coerceAtLeast(1)
        var lastErr: IOException? = null
        for (attempt in 0 until totalAttempts) {
            if (isCancelled()) {
                throw IOException("Request cancelled.")
            }
            try {
                return block(attempt)
            } catch (e: HttpStatusException) {
                lastErr = e
                val canRetry = !isCancelled() && isRetryableStatus(e.statusCode) && attempt + 1 < totalAttempts
                if (!canRetry) throw e
                val delayMs = computeBackoffDelayMs(attempt, e.retryAfterHeader, baseDelayMs, maxDelayMs)
                sleepBeforeRetry(delayMs, isCancelled, sleepFn, e)
            } catch (e: SocketTimeoutException) {
                val timeoutErr = IOException("Request timed out. Check your connection and retry.", e)
                lastErr = timeoutErr
                val canRetry = !isCancelled() && attempt + 1 < totalAttempts
                if (!canRetry) throw timeoutErr
                val delayMs = computeBackoffDelayMs(attempt, null, baseDelayMs, maxDelayMs)
                sleepBeforeRetry(delayMs, isCancelled, sleepFn, timeoutErr)
            }
        }
        throw lastErr ?: IOException("Request failed.")
    }

    private fun sleepBeforeRetry(
        delayMs: Long,
        isCancelled: () -> Boolean,
        sleepFn: (Long) -> Unit,
        cause: IOException,
    ) {
        if (delayMs <= 0L) return
        try {
            sleepFn(delayMs)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            if (isCancelled()) throw IOException("Request cancelled.")
            throw cause
        }
        if (isCancelled()) {
            throw IOException("Request cancelled.")
        }
    }
}

/**
 * Pure-JVM fallback cost estimator (USD per 1M tokens) for common LLM families
 * when a provider response omits explicit billing cost.
 */
object ModelPricing {
    data class Rates(
        val inputPerMillion: Double,
        val outputPerMillion: Double,
        val cachedInputPerMillion: Double = inputPerMillion * 0.25,
    )

    private val rules: List<Pair<(String) -> Boolean, Rates>> = listOf(
        // Meta Muse
        ({ id: String -> id.contains("muse-ember") && id.contains("free") }) to Rates(0.0, 0.0, 0.0),
        ({ id: String -> id.contains("muse-ember") }) to Rates(0.07, 0.35, 0.002),
        ({ id: String -> id.contains("muse-glimmer") }) to Rates(0.30, 1.20, 0.03),
        ({ id: String -> id.contains("muse-spark") }) to Rates(1.25, 5.0, 0.125),

        // DeepSeek
        ({ id: String -> id.contains("deepseek") && id.contains("flash") }) to Rates(0.14, 0.55, 0.035),
        ({ id: String -> id.contains("deepseek") && (id.contains("r1") || id.contains("reasoner")) }) to Rates(0.55, 2.19, 0.14),
        ({ id: String -> id.contains("deepseek") }) to Rates(0.27, 1.10, 0.07),

        // Claude (Anthropic)
        ({ id: String -> id.contains("claude") && id.contains("opus") }) to Rates(15.0, 75.0, 1.50),
        ({ id: String -> id.contains("claude") && id.contains("haiku") }) to Rates(0.80, 4.00, 0.08),
        ({ id: String -> id.contains("claude") }) to Rates(3.00, 15.0, 0.30),

        // GPT-5 / GPT-6 / GPT-4o / o-series (OpenAI)
        ({ id: String -> (id.contains("gpt-5") || id.contains("gpt-6")) && id.contains("nano") }) to Rates(0.05, 0.40, 0.005),
        ({ id: String -> (id.contains("gpt-5") || id.contains("gpt-6")) && id.contains("mini") }) to Rates(0.25, 2.00, 0.025),
        ({ id: String -> id.contains("gpt-5") || id.contains("gpt-6") }) to Rates(1.25, 10.0, 0.125),
        ({ id: String -> id.contains("gpt-4o-mini") }) to Rates(0.15, 0.60, 0.075),
        ({ id: String -> id.contains("gpt-4o") }) to Rates(2.50, 10.0, 1.25),
        ({ id: String -> id.startsWith("o4-mini") || id.startsWith("o3-mini") }) to Rates(1.10, 4.40, 0.275),
        ({ id: String -> id == "o3" || id.startsWith("o3-") }) to Rates(2.00, 8.00, 0.50),

        // Gemini (Google)
        ({ id: String -> id.contains("gemini") && id.contains("lite") }) to Rates(0.075, 0.30, 0.01875),
        ({ id: String -> id.contains("gemini") && id.contains("flash") }) to Rates(0.15, 0.60, 0.0375),
        ({ id: String -> id.contains("gemini") }) to Rates(1.25, 10.0, 0.3125),

        // Kimi (Moonshot)
        ({ id: String -> id.contains("kimi") }) to Rates(0.60, 2.50, 0.15),

        // GLM (Zhipu / Z.ai)
        ({ id: String -> id.contains("glm") && (id.contains("flash") || id.contains("air")) }) to Rates(0.20, 0.80, 0.05),
        ({ id: String -> id.contains("glm") }) to Rates(0.60, 2.20, 0.15),

        // Qwen
        ({ id: String -> id.contains("qwen") && (id.contains("flash") || id.contains("turbo")) }) to Rates(0.10, 0.40, 0.025),
        ({ id: String -> id.contains("qwen") }) to Rates(0.40, 1.60, 0.10),

        // MiniMax
        ({ id: String -> id.contains("minimax") }) to Rates(0.30, 1.20, 0.075),
    )

    fun ratesFor(modelId: String): Rates? {
        val normalized = modelId.trim().lowercase(Locale.ROOT).substringAfterLast('/')
        if (normalized.isEmpty()) return null
        return rules.firstOrNull { (matcher, _) -> matcher(normalized) }?.second
    }

    fun estimateCostUsd(
        modelId: String,
        promptTokens: Int,
        completionTokens: Int,
        cachedTokens: Int = 0,
    ): Double {
        if (promptTokens <= 0 && completionTokens <= 0) return 0.0
        val rates = ratesFor(modelId) ?: return 0.0
        val cached = cachedTokens.coerceIn(0, promptTokens.coerceAtLeast(0))
        val uncachedPrompt = (promptTokens - cached).coerceAtLeast(0)
        val output = completionTokens.coerceAtLeast(0)
        return (
            uncachedPrompt * rates.inputPerMillion +
                cached * rates.cachedInputPerMillion +
                output * rates.outputPerMillion
            ) / 1_000_000.0
    }
}
