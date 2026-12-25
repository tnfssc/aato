package page.sharath.aato.core

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Pure-JVM high-speed Automatic Speech Recognition (ASR) client supporting:
 * - **OpenAI Realtime WebSocket** (`wss://api.openai.com/v1/realtime?intent=transcription`)
 *   with `gpt-4o-mini-transcribe` / `gpt-4o-transcribe` + server VAD & live deltas
 * - **Groq Whisper Turbo** (`whisper-large-v3-turbo` over HTTP/2 keep-alive, ~150-300ms)
 * - **OpenAI Audio HTTP** (`gpt-4o-mini-transcribe` / `gpt-4o-transcribe` / `whisper-1`)
 * - **Deepgram Nova-3 Streaming WebSocket** (`wss://api.deepgram.com/v1/listen`)
 * - **Custom OpenAI-compatible ASR** (Fireworks, Together, self-hosted faster-whisper / speaches / whisper.cpp)
 */
class AsrClient(
    private val httpClient: OkHttpClient = defaultHttpClient(),
) {
    companion object {
        const val ENGINE_OPENAI_REALTIME = "openai-realtime"
        const val ENGINE_GROQ = "groq"
        const val ENGINE_OPENAI_HTTP = "openai"
        const val ENGINE_DEEPGRAM = "deepgram"
        const val ENGINE_LOCAL_SHERPA = "local-sherpa"
        const val ENGINE_CUSTOM = "custom"
        const val ENGINE_SYSTEM = "system"

        const val DEFAULT_OPENAI_REALTIME_MODEL = "gpt-4o-mini-transcribe"
        const val DEFAULT_GROQ_MODEL = "whisper-large-v3-turbo"
        const val DEFAULT_OPENAI_HTTP_MODEL = "gpt-4o-mini-transcribe"
        const val DEFAULT_DEEPGRAM_MODEL = "nova-3"
        const val DEFAULT_CUSTOM_MODEL = "whisper-large-v3-turbo"

        const val OPENAI_REALTIME_WS_URL = "wss://api.openai.com/v1/realtime?intent=transcription"
        const val GROQ_TRANSCRIPTION_URL = "https://api.groq.com/openai/v1/audio/transcriptions"
        const val OPENAI_TRANSCRIPTION_URL = "https://api.openai.com/v1/audio/transcriptions"
        const val DEEPGRAM_WS_BASE_URL = "wss://api.deepgram.com/v1/listen"
        const val DEEPGRAM_HTTP_BASE_URL = "https://api.deepgram.com/v1/listen"

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .pingInterval(15, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()

        fun defaultModelFor(engine: String): String = when (engine) {
            ENGINE_OPENAI_REALTIME -> DEFAULT_OPENAI_REALTIME_MODEL
            ENGINE_GROQ -> DEFAULT_GROQ_MODEL
            ENGINE_OPENAI_HTTP -> DEFAULT_OPENAI_HTTP_MODEL
            ENGINE_DEEPGRAM -> DEFAULT_DEEPGRAM_MODEL
            ENGINE_CUSTOM -> DEFAULT_CUSTOM_MODEL
            else -> ""
        }

        fun isStreamingEngine(engine: String): Boolean =
            engine == ENGINE_OPENAI_REALTIME || engine == ENGINE_DEEPGRAM

        fun isCloudEngine(engine: String): Boolean = when (engine) {
            ENGINE_OPENAI_REALTIME,
            ENGINE_GROQ,
            ENGINE_OPENAI_HTTP,
            ENGINE_DEEPGRAM,
            ENGINE_CUSTOM,
            -> true
            else -> false
        }

        fun engineDisplayName(engine: String): String = when (engine) {
            ENGINE_OPENAI_REALTIME -> "OpenAI Live"
            ENGINE_GROQ -> "Groq Turbo"
            ENGINE_OPENAI_HTTP -> "OpenAI API"
            ENGINE_DEEPGRAM -> "Deepgram Nova"
            ENGINE_LOCAL_SHERPA -> "On-Device AI"
            ENGINE_CUSTOM -> "Custom ASR"
            ENGINE_SYSTEM -> "Android STT"
            else -> engine
        }

        fun resolveBatchEndpoint(config: AsrConfig): String = when (config.engine) {
            ENGINE_GROQ -> GROQ_TRANSCRIPTION_URL
            ENGINE_OPENAI_HTTP, ENGINE_OPENAI_REALTIME -> OPENAI_TRANSCRIPTION_URL
            ENGINE_CUSTOM -> {
                val base = config.customBaseUrl.trim().trimEnd('/')
                when {
                    base.isBlank() -> throw IllegalArgumentException("Enter a Custom ASR base URL first.")
                    base.endsWith("/audio/transcriptions") -> base
                    base.endsWith("/transcriptions") -> base
                    base.endsWith("/v1") -> "$base/audio/transcriptions"
                    else -> "$base/v1/audio/transcriptions"
                }
            }
            else -> throw IllegalArgumentException("Batch HTTP transcription not supported for ${config.engine}")
        }

        fun buildOpenAiRealtimeSessionUpdateJson(
            model: String,
            language: String,
            silenceMs: Int,
            legacyPreviewSchema: Boolean = false,
        ): String {
            val cleanLang = normalizeLanguageCode(language)
            val clampedSilence = silenceMs.coerceIn(250, 2500)
            if (legacyPreviewSchema) {
                val transcription = JSONObject().put("model", model.ifBlank { DEFAULT_OPENAI_REALTIME_MODEL })
                if (cleanLang.isNotEmpty()) transcription.put("language", cleanLang)
                val turnDetection = JSONObject()
                    .put("type", "server_vad")
                    .put("threshold", 0.5)
                    .put("prefix_padding_ms", 300)
                    .put("silence_duration_ms", clampedSilence)
                val session = JSONObject()
                    .put("input_audio_format", "pcm16")
                    .put("input_audio_transcription", transcription)
                    .put("turn_detection", turnDetection)
                    .put("input_audio_noise_reduction", JSONObject().put("type", "near_field"))
                return JSONObject()
                    .put("type", "transcription_session.update")
                    .put("session", session)
                    .toString()
            }

            val transcription = JSONObject().put("model", model.ifBlank { DEFAULT_OPENAI_REALTIME_MODEL })
            if (cleanLang.isNotEmpty()) transcription.put("language", cleanLang)
            val turnDetection = JSONObject()
                .put("type", "server_vad")
                .put("threshold", 0.5)
                .put("prefix_padding_ms", 300)
                .put("silence_duration_ms", clampedSilence)
            val input = JSONObject()
                .put("format", JSONObject().put("type", "audio/pcm").put("rate", SpeechAudioUtil.OPENAI_REALTIME_SAMPLE_RATE))
                .put("noise_reduction", JSONObject().put("type", "near_field"))
                .put("transcription", transcription)
                .put("turn_detection", turnDetection)
            val session = JSONObject()
                .put("type", "transcription")
                .put("audio", JSONObject().put("input", input))
            return JSONObject()
                .put("type", "session.update")
                .put("session", session)
                .toString()
        }

        fun buildDeepgramWsUrl(model: String, language: String, silenceMs: Int): String {
            val m = URLEncoder.encode(model.ifBlank { DEFAULT_DEEPGRAM_MODEL }, StandardCharsets.UTF_8.name())
            val endpointing = silenceMs.coerceIn(200, 2000)
            val utteranceEnd = (endpointing + 450).coerceIn(1000, 3000)
            val sb = StringBuilder(DEEPGRAM_WS_BASE_URL)
                .append("?model=").append(m)
                .append("&encoding=linear16")
                .append("&sample_rate=").append(SpeechAudioUtil.DEFAULT_SAMPLE_RATE)
                .append("&channels=1")
                .append("&smart_format=true")
                .append("&interim_results=true")
                .append("&endpointing=").append(endpointing)
                .append("&utterance_end_ms=").append(utteranceEnd)
            val cleanLang = normalizeLanguageCode(language)
            if (cleanLang.isNotEmpty()) {
                sb.append("&language=").append(URLEncoder.encode(cleanLang, StandardCharsets.UTF_8.name()))
            } else {
                sb.append("&language=multi")
            }
            return sb.toString()
        }

        fun normalizeLanguageCode(language: String): String {
            val trimmed = language.trim().lowercase(Locale.ROOT)
            if (trimmed.isEmpty() || trimmed == "auto" || trimmed == "multi") return ""
            return trimmed.substringBefore('-').substringBefore('_')
        }

        /** Extracts transcript text from standard OpenAI/Groq JSON or plain-text responses. */
        fun parseBatchResponseText(body: String): String {
            val trimmed = body.trim()
            if (trimmed.isEmpty()) return ""
            return if (trimmed.startsWith("{")) {
                runCatching {
                    val obj = JSONObject(trimmed)
                    obj.optString("text", "")
                        .ifBlank {
                            obj.optJSONObject("results")
                                ?.optJSONArray("channels")
                                ?.optJSONObject(0)
                                ?.optJSONArray("alternatives")
                                ?.optJSONObject(0)
                                ?.optString("transcript", "")
                                .orEmpty()
                        }
                }.getOrDefault("")
            } else {
                trimmed
            }
        }
    }

    data class AsrConfig(
        val engine: String,
        val apiKey: String = "",
        val model: String = "",
        val customBaseUrl: String = "",
        val language: String = "auto",
        val silenceMs: Int = 650,
        val promptHint: String = "",
    ) {
        fun effectiveModel(): String = model.trim().ifBlank { defaultModelFor(engine) }
    }

    interface RealtimeStreamListener {
        fun onConnected() {}
        fun onSpeechState(speaking: Boolean) {}
        fun onPartial(text: String)
        fun onFinal(text: String)
        fun onError(message: String)
        fun onClosed() {}
    }

    interface RealtimeStreamHandle {
        /** Sends a mono 16kHz PCM16 frame (automatically resampled to 24kHz for OpenAI Realtime). */
        fun sendPcm16(samples: ShortArray, count: Int = samples.size, sampleRate: Int = SpeechAudioUtil.DEFAULT_SAMPLE_RATE)
        /** Flushes / commits buffered speech when the user manually stops. */
        fun commit()
        /** Cleanly closes the WebSocket stream. */
        fun close()
    }

    /**
     * Fast HTTP/2 multipart transcription for Groq Whisper Turbo, OpenAI Audio API, and Custom
     * OpenAI-compatible ASR endpoints.
     */
    fun transcribeWav(config: AsrConfig, wavBytes: ByteArray): Result<String> = runCatching {
        if (config.engine != ENGINE_CUSTOM && config.apiKey.isBlank()) {
            throw IllegalArgumentException("Enter an API key for ${engineDisplayName(config.engine)} in Voice & ASR settings.")
        }
        val url = resolveBatchEndpoint(config)
        val model = config.effectiveModel()
        val multipart = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart(
                "file",
                "audio.wav",
                wavBytes.toRequestBody("audio/wav".toMediaType()),
            )
            .addFormDataPart("model", model)
            .addFormDataPart("response_format", "json")
            .addFormDataPart("temperature", "0")
            .apply {
                val lang = normalizeLanguageCode(config.language)
                if (lang.isNotEmpty()) addFormDataPart("language", lang)
                if (config.promptHint.isNotBlank()) addFormDataPart("prompt", config.promptHint.take(200))
            }
            .build()

        val reqBuilder = Request.Builder()
            .url(url)
            .post(multipart)
            .header("User-Agent", "Aato/1.6")
        if (config.apiKey.isNotBlank()) {
            reqBuilder.header("Authorization", "Bearer ${config.apiKey.trim()}")
        }

        httpClient.newCall(reqBuilder.build()).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                val errMsg = extractApiError(raw, resp.code)
                throw IOException(errMsg)
            }
            UtteranceFilter.clean(parseBatchResponseText(raw))
        }
    }

    /**
     * Opens a live WebSocket transcription stream for OpenAI Realtime (`intent=transcription`)
     * or Deepgram Nova-3 (`v1/listen`).
     */
    fun openRealtimeStream(
        config: AsrConfig,
        listener: RealtimeStreamListener,
    ): RealtimeStreamHandle = when (config.engine) {
        ENGINE_OPENAI_REALTIME -> openOpenAiRealtimeStream(config, listener)
        ENGINE_DEEPGRAM -> openDeepgramRealtimeStream(config, listener)
        else -> throw IllegalArgumentException("${config.engine} is not a WebSocket streaming ASR engine")
    }

    /**
     * Quick settings verification call that tests authentication + endpoint latency.
     */
    fun verifyConnection(config: AsrConfig): Result<String> = runCatching {
        if (config.engine != ENGINE_CUSTOM && config.apiKey.isBlank()) {
            throw IllegalArgumentException("Enter an API key first.")
        }
        val t0 = System.currentTimeMillis()
        when (config.engine) {
            ENGINE_OPENAI_REALTIME -> verifyWebSocketHandshake(config, t0)
            ENGINE_DEEPGRAM -> verifyWebSocketHandshake(config, t0)
            ENGINE_GROQ, ENGINE_OPENAI_HTTP, ENGINE_CUSTOM -> {
                val wav = SpeechAudioUtil.silentWav(durationMs = 400)
                transcribeWav(config, wav).getOrThrow()
                val ms = System.currentTimeMillis() - t0
                "Connected (${ms}ms)"
            }
            else -> "Ready"
        }
    }

    private fun verifyWebSocketHandshake(config: AsrConfig, t0: Long): String {
        val latch = CountDownLatch(1)
        val errRef = AtomicReference<String?>(null)
        val okRef = AtomicBoolean(false)
        val handle = openRealtimeStream(
            config = config,
            listener = object : RealtimeStreamListener {
                override fun onConnected() {
                    okRef.set(true)
                    latch.countDown()
                }
                override fun onPartial(text: String) {}
                override fun onFinal(text: String) {}
                override fun onError(message: String) {
                    errRef.compareAndSet(null, message)
                    latch.countDown()
                }
            },
        )
        try {
            val completed = latch.await(8, TimeUnit.SECONDS)
            if (!completed) throw IOException("Timed out connecting to ${engineDisplayName(config.engine)}")
            errRef.get()?.let { throw IOException(it) }
            if (!okRef.get()) throw IOException("Connection closed before ready")
            val ms = System.currentTimeMillis() - t0
            return "Streaming ready (${ms}ms)"
        } finally {
            handle.close()
        }
    }

    private fun openOpenAiRealtimeStream(
        config: AsrConfig,
        listener: RealtimeStreamListener,
    ): RealtimeStreamHandle {
        if (config.apiKey.isBlank()) {
            listener.onError("Enter an OpenAI API key in Settings or Voice & ASR.")
            return NoOpStreamHandle
        }

        val closed = AtomicBoolean(false)
        val retriedLegacy = AtomicBoolean(false)
        val connectedNotified = AtomicBoolean(false)
        val itemDeltas = ConcurrentHashMap<String, StringBuilder>()
        val wsRef = AtomicReference<WebSocket?>(null)

        val request = Request.Builder()
            .url(OPENAI_REALTIME_WS_URL)
            .header("Authorization", "Bearer ${config.apiKey.trim()}")
            .header("OpenAI-Beta", "realtime=v1")
            .header("User-Agent", "Aato/1.6")
            .build()

        val ws = httpClient.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    if (closed.get()) {
                        webSocket.close(1000, "closed")
                        return
                    }
                    val updateJson = buildOpenAiRealtimeSessionUpdateJson(
                        model = config.effectiveModel(),
                        language = config.language,
                        silenceMs = config.silenceMs,
                        legacyPreviewSchema = false,
                    )
                    webSocket.send(updateJson)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (closed.get()) return
                    val event = runCatching { JSONObject(text) }.getOrNull() ?: return
                    when (event.optString("type")) {
                        "session.created",
                        "transcription_session.created",
                        "session.updated",
                        "transcription_session.updated",
                        -> {
                            if (connectedNotified.compareAndSet(false, true)) {
                                listener.onConnected()
                            }
                        }

                        "input_audio_buffer.speech_started" -> {
                            listener.onSpeechState(true)
                        }

                        "input_audio_buffer.speech_stopped" -> {
                            listener.onSpeechState(false)
                        }

                        "conversation.item.input_audio_transcription.delta" -> {
                            val itemId = event.optString("item_id", "default")
                            val delta = event.optString("delta", "")
                            if (delta.isNotEmpty()) {
                                val sb = itemDeltas.computeIfAbsent(itemId) { StringBuilder() }
                                synchronized(sb) {
                                    sb.append(delta)
                                    val partial = sb.toString().trim()
                                    if (partial.isNotEmpty()) listener.onPartial(partial)
                                }
                            }
                        }

                        "conversation.item.input_audio_transcription.completed" -> {
                            val itemId = event.optString("item_id", "default")
                            val accumulated = itemDeltas.remove(itemId)?.toString().orEmpty()
                            val transcript = event.optString("transcript", "").ifBlank { accumulated }
                            val cleaned = UtteranceFilter.clean(transcript)
                            if (cleaned.isNotEmpty()) {
                                listener.onFinal(cleaned)
                            }
                        }

                        "conversation.item.input_audio_transcription.failed" -> {
                            val errMsg = event.optJSONObject("error")?.optString("message")
                                ?.takeIf { it.isNotBlank() }
                                ?: "Transcription failed"
                            listener.onError(errMsg)
                        }

                        "error" -> {
                            val errObj = event.optJSONObject("error")
                            val msg = errObj?.optString("message")?.takeIf { it.isNotBlank() } ?: "Realtime error"
                            val param = errObj?.optString("param", "").orEmpty()
                            val isSchemaMismatch = !retriedLegacy.get() && (
                                msg.contains("unknown", ignoreCase = true) ||
                                    msg.contains("session.type", ignoreCase = true) ||
                                    param.contains("session", ignoreCase = true)
                                )
                            if (isSchemaMismatch && retriedLegacy.compareAndSet(false, true)) {
                                val legacyJson = buildOpenAiRealtimeSessionUpdateJson(
                                    model = config.effectiveModel(),
                                    language = config.language,
                                    silenceMs = config.silenceMs,
                                    legacyPreviewSchema = true,
                                )
                                webSocket.send(legacyJson)
                            } else {
                                listener.onError(msg)
                            }
                        }
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (closed.get()) return
                    val body = runCatching { response?.body?.string().orEmpty() }.getOrDefault("")
                    val code = response?.code ?: 0
                    val msg = if (code >= 400) {
                        extractApiError(body, code)
                    } else {
                        t.message ?: "OpenAI Realtime connection lost"
                    }
                    listener.onError(msg)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    if (!closed.getAndSet(true)) {
                        listener.onClosed()
                    }
                }
            },
        )
        wsRef.set(ws)

        return object : RealtimeStreamHandle {
            override fun sendPcm16(samples: ShortArray, count: Int, sampleRate: Int) {
                if (closed.get()) return
                val socket = wsRef.get() ?: return
                val resampled = if (sampleRate == SpeechAudioUtil.OPENAI_REALTIME_SAMPLE_RATE) {
                    if (count == samples.size) samples else samples.copyOf(count)
                } else {
                    SpeechAudioUtil.resamplePcm16(
                        samples = samples,
                        count = count,
                        fromRate = sampleRate,
                        toRate = SpeechAudioUtil.OPENAI_REALTIME_SAMPLE_RATE,
                    )
                }
                if (resampled.isEmpty()) return
                val pcmBytes = SpeechAudioUtil.shortArrayToPcm16Le(resampled)
                val b64 = Base64.getEncoder().encodeToString(pcmBytes)
                val payload = JSONObject()
                    .put("type", "input_audio_buffer.append")
                    .put("audio", b64)
                    .toString()
                socket.send(payload)
            }

            override fun commit() {
                if (closed.get()) return
                wsRef.get()?.send("""{"type":"input_audio_buffer.commit"}""")
            }

            override fun close() {
                if (closed.getAndSet(true)) return
                runCatching { wsRef.getAndSet(null)?.close(1000, "done") }
            }
        }
    }

    private fun openDeepgramRealtimeStream(
        config: AsrConfig,
        listener: RealtimeStreamListener,
    ): RealtimeStreamHandle {
        if (config.apiKey.isBlank()) {
            listener.onError("Enter a Deepgram API key in Voice & ASR settings.")
            return NoOpStreamHandle
        }

        val closed = AtomicBoolean(false)
        val wsRef = AtomicReference<WebSocket?>(null)
        val finalizedBuffer = StringBuilder()

        val url = buildDeepgramWsUrl(
            model = config.effectiveModel(),
            language = config.language,
            silenceMs = config.silenceMs,
        )
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Token ${config.apiKey.trim()}")
            .header("User-Agent", "Aato/1.6")
            .build()

        val ws = httpClient.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    if (closed.get()) {
                        webSocket.close(1000, "closed")
                        return
                    }
                    listener.onConnected()
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (closed.get()) return
                    val obj = runCatching { JSONObject(text) }.getOrNull() ?: return
                    when (obj.optString("type")) {
                        "Results" -> {
                            val transcript = obj.optJSONObject("channel")
                                ?.optJSONArray("alternatives")
                                ?.optJSONObject(0)
                                ?.optString("transcript", "")
                                ?.trim()
                                .orEmpty()
                            val isFinal = obj.optBoolean("is_final", false)
                            val speechFinal = obj.optBoolean("speech_final", false)
                            if (transcript.isNotEmpty()) {
                                listener.onSpeechState(true)
                            }
                            synchronized(finalizedBuffer) {
                                if (isFinal && transcript.isNotEmpty()) {
                                    if (finalizedBuffer.isNotEmpty()) finalizedBuffer.append(' ')
                                    finalizedBuffer.append(transcript)
                                }
                                val liveCombined = when {
                                    isFinal -> finalizedBuffer.toString().trim()
                                    finalizedBuffer.isNotEmpty() && transcript.isNotEmpty() ->
                                        "${finalizedBuffer.toString().trim()} $transcript"
                                    finalizedBuffer.isNotEmpty() -> finalizedBuffer.toString().trim()
                                    else -> transcript
                                }
                                if (speechFinal) {
                                    val full = UtteranceFilter.clean(finalizedBuffer.toString())
                                    finalizedBuffer.setLength(0)
                                    listener.onSpeechState(false)
                                    if (full.isNotEmpty()) listener.onFinal(full)
                                } else if (liveCombined.isNotEmpty()) {
                                    listener.onPartial(liveCombined)
                                }
                            }
                        }

                        "UtteranceEnd" -> {
                            synchronized(finalizedBuffer) {
                                val full = UtteranceFilter.clean(finalizedBuffer.toString())
                                finalizedBuffer.setLength(0)
                                listener.onSpeechState(false)
                                if (full.isNotEmpty()) listener.onFinal(full)
                            }
                        }

                        "Error" -> {
                            val msg = obj.optString("message", "").ifBlank {
                                obj.optString("description", "Deepgram stream error")
                            }
                            listener.onError(msg)
                        }
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (closed.get()) return
                    val body = runCatching { response?.body?.string().orEmpty() }.getOrDefault("")
                    val code = response?.code ?: 0
                    val msg = if (code >= 400) {
                        extractApiError(body, code)
                    } else {
                        t.message ?: "Deepgram connection lost"
                    }
                    listener.onError(msg)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    if (!closed.getAndSet(true)) {
                        listener.onClosed()
                    }
                }
            },
        )
        wsRef.set(ws)

        return object : RealtimeStreamHandle {
            override fun sendPcm16(samples: ShortArray, count: Int, sampleRate: Int) {
                if (closed.get()) return
                val socket = wsRef.get() ?: return
                val normalized = if (sampleRate == SpeechAudioUtil.DEFAULT_SAMPLE_RATE) {
                    if (count == samples.size) samples else samples.copyOf(count)
                } else {
                    SpeechAudioUtil.resamplePcm16(samples, count, sampleRate, SpeechAudioUtil.DEFAULT_SAMPLE_RATE)
                }
                if (normalized.isEmpty()) return
                val bytes = SpeechAudioUtil.shortArrayToPcm16Le(normalized)
                socket.send(ByteString.of(*bytes))
            }

            override fun commit() {
                if (closed.get()) return
                wsRef.get()?.send("""{"type":"Finalize"}""")
            }

            override fun close() {
                if (closed.getAndSet(true)) return
                val socket = wsRef.getAndSet(null) ?: return
                runCatching { socket.send("""{"type":"CloseStream"}""") }
                runCatching { socket.close(1000, "done") }
            }
        }
    }

    private fun extractApiError(rawBody: String, httpCode: Int): String {
        val parsed = runCatching {
            val obj = JSONObject(rawBody)
            obj.optJSONObject("error")?.optString("message")
                ?.takeIf { it.isNotBlank() }
                ?: obj.optString("message").takeIf { it.isNotBlank() }
                ?: obj.optString("err_msg").takeIf { it.isNotBlank() }
        }.getOrNull()
        return parsed ?: when (httpCode) {
            401 -> "Invalid API key (401)"
            403 -> "Access denied (403)"
            404 -> "ASR endpoint not found (404)"
            429 -> "Rate limit reached (429)"
            else -> "ASR request failed (HTTP $httpCode)"
        }
    }

    private object NoOpStreamHandle : RealtimeStreamHandle {
        override fun sendPcm16(samples: ShortArray, count: Int, sampleRate: Int) {}
        override fun commit() {}
        override fun close() {}
    }
}
