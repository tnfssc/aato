package page.sharath.aato.core

import com.sun.net.httpserver.HttpServer
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.internal.http2.ConnectionShutdownException
import okhttp3.internal.http2.ErrorCode
import okhttp3.internal.http2.StreamResetException
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.StringReader
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPOutputStream
import javax.net.ssl.SSLHandshakeException

class ProviderClientUnitTest {

    private fun withMockServer(
        handler: (path: String, query: String?, headers: Map<String, List<String>>, body: String) -> MockHttpResponse,
        block: (baseUrl: String) -> Unit,
    ) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val reqBody = exchange.requestBody.readBytes().toString(StandardCharsets.UTF_8)
            val resp = handler(
                exchange.requestURI.path,
                exchange.requestURI.rawQuery,
                exchange.requestHeaders,
                reqBody,
            )
            resp.headers.forEach { (k, v) -> exchange.responseHeaders.add(k, v) }
            exchange.responseHeaders.set("Content-Type", resp.contentType)
            val bytes = resp.body.toByteArray(StandardCharsets.UTF_8)
            exchange.sendResponseHeaders(resp.statusCode, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            block("http://127.0.0.1:${server.address.port}")
        } finally {
            server.stop(0)
        }
    }

    private data class MockHttpResponse(
        val statusCode: Int = 200,
        val contentType: String = "application/json",
        val body: String = "{}",
        val headers: Map<String, String> = emptyMap(),
    )

    private fun sampleMessages(): JSONArray = JSONArray()
        .put(JSONObject().put("role", "system").put("content", "You are aato."))
        .put(JSONObject().put("role", "user").put("content", "Check battery"))

    private fun sampleTools(): JSONArray = JSONArray().put(
        JSONObject()
            .put("type", "function")
            .put(
                "function",
                JSONObject()
                    .put("name", "sh")
                    .put("description", "Run shell command")
                    .put(
                        "parameters",
                        JSONObject()
                            .put("type", "object")
                            .put("properties", JSONObject().put("command", JSONObject().put("type", "string")))
                            .put("required", JSONArray().put("command"))
                    )
            )
    )

    @Test
    fun geminiContentsMergesConsecutiveUserAndToolTurnsAndPreservesThoughtSignature() {
        val client = ProviderClient()
        val msgs = JSONArray()
            .put(JSONObject().put("role", "system").put("content", "You are aato."))
            .put(JSONObject().put("role", "user").put("content", "Take a screenshot"))
            .put(
                JSONObject()
                    .put("role", "assistant")
                    .put("content", JSONObject.NULL)
                    .put(
                        "tool_calls",
                        JSONArray()
                            .put(
                                JSONObject()
                                    .put("id", "c1")
                                    .put("type", "function")
                                    .put("thoughtSignature", "sig_xyz_123")
                                    .put("function", JSONObject().put("name", "sh").put("arguments", """{"status":"Snap","command":"phone snap"}"""))
                            )
                            .put(
                                JSONObject()
                                    .put("id", "c2")
                                    .put("type", "function")
                                    .put("function", JSONObject().put("name", "read").put("arguments", """{"path":"/memory/values.md"}"""))
                            )
                    )
            )
            .put(JSONObject().put("role", "tool").put("tool_call_id", "c1").put("content", "Screen: Settings"))
            .put(JSONObject().put("role", "tool").put("tool_call_id", "c2").put("content", "values ok"))
            .put(
                JSONObject()
                    .put("role", "user")
                    .put(
                        "content",
                        JSONArray()
                            .put(JSONObject().put("type", "text").put("text", "Live capture"))
                            .put(JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", "data:image/jpeg;base64,AAAA")))
                    )
            )

        val (sys, contents) = client.buildGeminiContents(msgs)
        assertEquals("You are aato.", sys)
        // Must strictly alternate: user -> model -> user (merged 2 functionResponses + text + inlineData)
        assertEquals(3, contents.length())
        assertEquals("user", contents.getJSONObject(0).getString("role"))
        assertEquals("model", contents.getJSONObject(1).getString("role"))
        assertEquals("user", contents.getJSONObject(2).getString("role"))

        val modelParts = contents.getJSONObject(1).getJSONArray("parts")
        assertEquals(2, modelParts.length())
        assertEquals("sig_xyz_123", modelParts.getJSONObject(0).optString("thoughtSignature"))

        val mergedUserParts = contents.getJSONObject(2).getJSONArray("parts")
        assertEquals(4, mergedUserParts.length())
        assertTrue(mergedUserParts.getJSONObject(0).has("functionResponse"))
        assertTrue(mergedUserParts.getJSONObject(1).has("functionResponse"))
        assertTrue(mergedUserParts.getJSONObject(2).has("text"))
        assertTrue(mergedUserParts.getJSONObject(3).has("inlineData"))
    }

    @Test
    fun sseReaderHandlesCrLfMultilineCommentsAndDone() {
        val raw = buildString {
            append("\uFEFF: keep-alive ping\r\n")
            append("event: custom\r\n")
            append("data: line1\r\n")
            append("data: line2\r\n")
            append("\r\n")
            append("data: {\"ok\":true}\n\n")
            append("data: [DONE]\r\n\r\n")
            append("data: ignored_after_done\r\n\r\n")
        }
        val received = mutableListOf<Pair<String, String>>()
        readSseEvents(BufferedReader(StringReader(raw))) { ev, data ->
            received.add(ev to data)
        }
        assertEquals(2, received.size)
        assertEquals("custom" to "line1\nline2", received[0])
        assertEquals("message" to "{\"ok\":true}", received[1])
    }

    @Test
    fun chatCompletionsSseStreamsThinkingTextChunkedToolCallsAndUsage() {
        val capturedReq = AtomicReference<JSONObject>()
        val sseBody = buildString {
            append(": OPENROUTER PROCESSING\n\n")
            append("data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"Let me check \"}}]}\n\n")
            append("data: {\"choices\":[{\"delta\":{\"reasoning\":\"the screen.\"}}]}\n\n")
            append("data: {\"choices\":[{\"delta\":{\"content\":\"Checking \"}}]}\n\n")
            append("data: {\"choices\":[{\"delta\":{\"content\":\"now.\"}}]}\n\n")
            append("data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_abc\",\"type\":\"function\",\"function\":{\"name\":\"sh\",\"arguments\":\"{\\\"command\\\":\\\"\"}}]}}]}\n\n")
            append("data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"phone snap\\\"}\"}}]}}]}\n\n")
            append("data: {\"choices\":[],\"usage\":{\"prompt_tokens\":1000,\"completion_tokens\":200,\"total_tokens\":1200,\"prompt_tokens_details\":{\"cached_tokens\":400}}}\n\n")
            append("data: [DONE]\n\n")
        }

        withMockServer(
            handler = { path, _, _, body ->
                assertEquals("/chat/completions", path)
                capturedReq.set(JSONObject(body))
                MockHttpResponse(200, "text/event-stream; charset=utf-8", sseBody)
            }
        ) { baseUrl ->
            val client = ProviderClient(retryBaseDelayMs = 10L)
            val deltas = mutableListOf<StreamDelta>()
            val cfg = ProviderClient.RequestConfig(
                provider = ProviderClient.PROVIDER_OPENCODE_GO,
                apiKey = "test-key",
                model = "deepseek-v4.1-flash",
                sessionId = "ses_test",
                baseUrlOverride = baseUrl,
                stream = true,
            )

            val resp = client.chatStream(cfg, sampleMessages(), sampleTools()) { deltas.add(it) }

            assertTrue(capturedReq.get().getBoolean("stream"))
            assertTrue(capturedReq.get().getJSONObject("stream_options").getBoolean("include_usage"))

            assertEquals("Checking now.", resp.content)
            assertEquals(1, resp.toolCalls.size)
            assertEquals("call_abc", resp.toolCalls[0].id)
            assertEquals("sh", resp.toolCalls[0].name)
            assertEquals("""{"command":"phone snap"}""", resp.toolCalls[0].argumentsJson)

            assertEquals(1000, resp.usage.promptTokens)
            assertEquals(200, resp.usage.completionTokens)
            assertEquals(1200, resp.usage.totalTokens)
            assertEquals(400, resp.usage.cachedTokens)
            assertTrue(resp.usage.estCostUsd > 0.0)
            assertTrue(resp.usage.ttftMs >= 1L)

            val thinkingText = deltas.filterIsInstance<StreamDelta.Thinking>().joinToString("") { it.text }
            assertEquals("Let me check the screen.", thinkingText)
            assertEquals("Let me check the screen.", resp.rawAssistantMessage.optString("reasoning_content"))
            val streamedText = deltas.filterIsInstance<StreamDelta.Text>().joinToString("") { it.text }
            assertEquals("Checking now.", streamedText)
            assertEquals(1, deltas.filterIsInstance<StreamDelta.ToolCallStart>().size)
            assertEquals(
                """{"command":"phone snap"}""",
                deltas.filterIsInstance<StreamDelta.ToolCallArgsDelta>().joinToString("") { it.delta },
            )
            assertTrue(deltas.any { it is StreamDelta.UsageUpdate })
        }
    }

    @Test
    fun anthropicMessagesSseStreamsThinkingTextToolUseAndSendsPromptCacheControl() {
        val capturedReq = AtomicReference<JSONObject>()
        val sseBody = buildString {
            append("event: message_start\n")
            append("data: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":300,\"cache_read_input_tokens\":700,\"output_tokens\":1}}}\n\n")
            append("event: content_block_start\n")
            append("data: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"thinking\",\"thinking\":\"\"}}\n\n")
            append("event: content_block_delta\n")
            append("data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"thinking_delta\",\"thinking\":\"Planning step.\"}}\n\n")
            append("event: content_block_start\n")
            append("data: {\"type\":\"content_block_start\",\"index\":1,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n")
            append("event: content_block_delta\n")
            append("data: {\"type\":\"content_block_delta\",\"index\":1,\"delta\":{\"type\":\"text_delta\",\"text\":\"On it.\"}}\n\n")
            append("event: content_block_start\n")
            append("data: {\"type\":\"content_block_start\",\"index\":2,\"content_block\":{\"type\":\"tool_use\",\"id\":\"toolu_1\",\"name\":\"sh\",\"input\":{}}}\n\n")
            append("event: content_block_delta\n")
            append("data: {\"type\":\"content_block_delta\",\"index\":2,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"{\\\"command\\\":\"}}\n\n")
            append("event: content_block_delta\n")
            append("data: {\"type\":\"content_block_delta\",\"index\":2,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"\\\"phone state\\\"}\"}}\n\n")
            append("event: message_delta\n")
            append("data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"tool_use\"},\"usage\":{\"output_tokens\":45}}\n\n")
            append("event: message_stop\n")
            append("data: {\"type\":\"message_stop\"}\n\n")
        }

        withMockServer(
            handler = { path, _, _, body ->
                assertEquals("/messages", path)
                capturedReq.set(JSONObject(body))
                MockHttpResponse(200, "text/event-stream", sseBody)
            }
        ) { baseUrl ->
            val client = ProviderClient(retryBaseDelayMs = 10L)
            val deltas = mutableListOf<StreamDelta>()
            val cfg = ProviderClient.RequestConfig(
                provider = ProviderClient.PROVIDER_ANTHROPIC,
                apiKey = "sk-ant-test",
                model = "claude-sonnet-4-20250514",
                sessionId = "ses_ant",
                baseUrlOverride = baseUrl,
                promptCaching = true,
                stream = true,
            )

            val resp = client.chatStream(cfg, sampleMessages(), sampleTools()) { deltas.add(it) }

            val req = capturedReq.get()
            assertTrue(req.getBoolean("stream"))
            val sysArr = req.getJSONArray("system")
            assertEquals("ephemeral", sysArr.getJSONObject(0).getJSONObject("cache_control").getString("type"))

            assertEquals("On it.", resp.content)
            assertEquals(1, resp.toolCalls.size)
            assertEquals("toolu_1", resp.toolCalls[0].id)
            assertEquals("sh", resp.toolCalls[0].name)
            assertEquals("""{"command":"phone state"}""", resp.toolCalls[0].argumentsJson)
            assertEquals(1000, resp.usage.promptTokens)
            assertEquals(700, resp.usage.cachedTokens)
            assertEquals(45, resp.usage.completionTokens)
            assertTrue(resp.usage.estCostUsd > 0.0)

            assertEquals("Planning step.", deltas.filterIsInstance<StreamDelta.Thinking>().joinToString("") { it.text })
            assertEquals("On it.", deltas.filterIsInstance<StreamDelta.Text>().joinToString("") { it.text })
            assertEquals(1, deltas.filterIsInstance<StreamDelta.ToolCallStart>().size)
            assertEquals(2, deltas.filterIsInstance<StreamDelta.ToolCallArgsDelta>().size)
        }
    }

    @Test
    fun openAiResponsesSseStreamsReasoningTextFunctionCallAndUsage() {
        val capturedReq = AtomicReference<JSONObject>()
        val sseBody = buildString {
            append("event: response.reasoning_summary_text.delta\n")
            append("data: {\"type\":\"response.reasoning_summary_text.delta\",\"delta\":\"Thinking...\"}\n\n")
            append("event: response.output_text.delta\n")
            append("data: {\"type\":\"response.output_text.delta\",\"delta\":\"Running \"}\n\n")
            append("event: response.output_text.delta\n")
            append("data: {\"type\":\"response.output_text.delta\",\"delta\":\"command.\"}\n\n")
            append("event: response.output_item.added\n")
            append("data: {\"type\":\"response.output_item.added\",\"output_index\":1,\"item\":{\"id\":\"fc_item_1\",\"type\":\"function_call\",\"call_id\":\"call_resp_1\",\"name\":\"sh\",\"arguments\":\"\"}}\n\n")
            append("event: response.function_call_arguments.delta\n")
            append("data: {\"type\":\"response.function_call_arguments.delta\",\"output_index\":1,\"item_id\":\"fc_item_1\",\"delta\":\"{\\\"command\\\":\\\"\"}\n\n")
            append("event: response.function_call_arguments.delta\n")
            append("data: {\"type\":\"response.function_call_arguments.delta\",\"output_index\":1,\"item_id\":\"fc_item_1\",\"delta\":\"ls\\\"}\"}\n\n")
            append("event: response.completed\n")
            append("data: {\"type\":\"response.completed\",\"response\":{\"usage\":{\"input_tokens\":500,\"output_tokens\":80,\"input_tokens_details\":{\"cached_tokens\":200}}}}\n\n")
        }

        withMockServer(
            handler = { path, _, _, body ->
                assertEquals("/responses", path)
                capturedReq.set(JSONObject(body))
                MockHttpResponse(200, "text/event-stream", sseBody)
            }
        ) { baseUrl ->
            val client = ProviderClient(retryBaseDelayMs = 10L)
            val deltas = mutableListOf<StreamDelta>()
            val cfg = ProviderClient.RequestConfig(
                provider = ProviderClient.PROVIDER_OPENAI,
                apiKey = "sk-test",
                model = "gpt-5",
                sessionId = "ses_resp",
                baseUrlOverride = baseUrl,
                protocolOverride = "responses",
                reasoningEffort = "high",
                stream = true,
            )

            val resp = client.chatStream(cfg, sampleMessages(), sampleTools()) { deltas.add(it) }

            val req = capturedReq.get()
            assertTrue(req.getBoolean("stream"))
            assertEquals("high", req.getJSONObject("reasoning").getString("effort"))

            assertEquals("Running command.", resp.content)
            assertEquals(1, resp.toolCalls.size)
            assertEquals("call_resp_1", resp.toolCalls[0].id)
            assertEquals("sh", resp.toolCalls[0].name)
            assertEquals("""{"command":"ls"}""", resp.toolCalls[0].argumentsJson)
            assertEquals(500, resp.usage.promptTokens)
            assertEquals(80, resp.usage.completionTokens)
            assertEquals(200, resp.usage.cachedTokens)

            assertEquals("Thinking...", deltas.filterIsInstance<StreamDelta.Thinking>().joinToString("") { it.text })
            assertEquals("Running command.", deltas.filterIsInstance<StreamDelta.Text>().joinToString("") { it.text })
            assertEquals(1, deltas.filterIsInstance<StreamDelta.ToolCallStart>().size)
            assertEquals(2, deltas.filterIsInstance<StreamDelta.ToolCallArgsDelta>().size)
        }
    }

    @Test
    fun geminiStreamGenerateContentSsePreservesThoughtSignatureAndHandlesThinking() {
        val capturedPath = AtomicReference<String>()
        val capturedQuery = AtomicReference<String?>()
        val sseBody = buildString {
            append("data: {\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[{\"thought\":true,\"text\":\"Considering options.\"}]}}]}\n\n")
            append("data: {\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[{\"text\":\"Opening settings.\"}]}}]}\n\n")
            append("data: {\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[{\"functionCall\":{\"name\":\"sh\",\"args\":{\"command\":\"phone snap\"}},\"thoughtSignature\":\"sig_gem_999\"}]}}],\"usageMetadata\":{\"promptTokenCount\":600,\"candidatesTokenCount\":50,\"cachedContentTokenCount\":150}}\n\n")
        }

        withMockServer(
            handler = { path, query, _, _ ->
                capturedPath.set(path)
                capturedQuery.set(query)
                MockHttpResponse(200, "text/event-stream", sseBody)
            }
        ) { baseUrl ->
            val client = ProviderClient(retryBaseDelayMs = 10L)
            val deltas = mutableListOf<StreamDelta>()
            val cfg = ProviderClient.RequestConfig(
                provider = ProviderClient.PROVIDER_GEMINI,
                apiKey = "AIza-test",
                model = "gemini-2.5-flash",
                sessionId = "ses_gem",
                baseUrlOverride = baseUrl,
                stream = true,
            )

            val resp = client.chatStream(cfg, sampleMessages(), sampleTools()) { deltas.add(it) }

            assertEquals("/models/gemini-2.5-flash:streamGenerateContent", capturedPath.get())
            assertEquals("alt=sse", capturedQuery.get())

            assertEquals("Opening settings.", resp.content)
            assertEquals(1, resp.toolCalls.size)
            assertEquals("sh", resp.toolCalls[0].name)
            assertEquals("""{"command":"phone snap"}""", resp.toolCalls[0].argumentsJson)

            val rawTc = resp.rawAssistantMessage.getJSONArray("tool_calls").getJSONObject(0)
            assertEquals("sig_gem_999", rawTc.getString("thoughtSignature"))

            assertEquals(600, resp.usage.promptTokens)
            assertEquals(50, resp.usage.completionTokens)
            assertEquals(150, resp.usage.cachedTokens)

            assertEquals("Considering options.", deltas.filterIsInstance<StreamDelta.Thinking>().joinToString("") { it.text })
            assertEquals("Opening settings.", deltas.filterIsInstance<StreamDelta.Text>().joinToString("") { it.text })
        }
    }

    @Test
    fun chatStreamTransparentlyFallsBackWhenServerReturnsJson() {
        val jsonBody = JSONObject()
            .put(
                "choices",
                JSONArray().put(
                    JSONObject().put(
                        "message",
                        JSONObject().put("role", "assistant").put("content", "Plain JSON reply")
                    )
                )
            )
            .put("usage", JSONObject().put("prompt_tokens", 100).put("completion_tokens", 20).put("total_tokens", 120))
            .toString()

        withMockServer(
            handler = { _, _, _, _ ->
                MockHttpResponse(200, "application/json", jsonBody)
            }
        ) { baseUrl ->
            val client = ProviderClient(retryBaseDelayMs = 10L)
            val cfg = ProviderClient.RequestConfig(
                provider = ProviderClient.PROVIDER_OPENCODE_GO,
                apiKey = "mock-key",
                model = "deepseek-v4.1-flash",
                sessionId = "ses_mock",
                baseUrlOverride = baseUrl,
                stream = true, // Streaming enabled, but server returns plain application/json
            )

            val resp = client.chatStream(cfg, sampleMessages(), JSONArray())
            assertEquals("Plain JSON reply", resp.content)
            assertEquals(120, resp.usage.totalTokens)
            assertTrue(resp.usage.estCostUsd > 0.0)
        }
    }

    @Test
    fun retryOn429HonorsRetryAfterThenSucceedsAnd401FailsImmediately() {
        val attempts429 = AtomicInteger(0)
        val okJson = JSONObject()
            .put(
                "choices",
                JSONArray().put(
                    JSONObject().put(
                        "message",
                        JSONObject().put("role", "assistant").put("content", "Recovered after 429")
                    )
                )
            )
            .toString()

        withMockServer(
            handler = { _, _, _, _ ->
                if (attempts429.incrementAndGet() == 1) {
                    MockHttpResponse(
                        statusCode = 429,
                        contentType = "application/json",
                        body = """{"error":{"message":"Too many requests"}}""",
                        headers = mapOf("Retry-After" to "0"),
                    )
                } else {
                    MockHttpResponse(200, "application/json", okJson)
                }
            }
        ) { baseUrl ->
            val client = ProviderClient(retryBaseDelayMs = 10L)
            val cfg = ProviderClient.RequestConfig(
                provider = ProviderClient.PROVIDER_OPENCODE_GO,
                apiKey = "k",
                model = "deepseek-v4.1-flash",
                sessionId = "s",
                baseUrlOverride = baseUrl,
                stream = false,
            )
            val resp = client.chat(cfg, sampleMessages(), JSONArray())
            assertEquals("Recovered after 429", resp.content)
            assertEquals(2, attempts429.get())
        }

        val attempts401 = AtomicInteger(0)
        withMockServer(
            handler = { _, _, _, _ ->
                attempts401.incrementAndGet()
                MockHttpResponse(401, "application/json", """{"error":{"message":"Bad key"}}""")
            }
        ) { baseUrl ->
            val client = ProviderClient(retryBaseDelayMs = 10L)
            val cfg = ProviderClient.RequestConfig(
                provider = ProviderClient.PROVIDER_OPENAI,
                apiKey = "bad",
                model = "gpt-4o",
                sessionId = "s",
                baseUrlOverride = baseUrl,
                stream = false,
            )
            try {
                client.chat(cfg, sampleMessages(), JSONArray())
                fail("Expected HTTP 401 exception")
            } catch (e: IOException) {
                assertTrue(e.message.orEmpty().contains("Invalid API key (HTTP 401)"))
                assertEquals(1, attempts401.get())
            }
        }
    }

    @Test
    fun curatedModelsAndPricingFallbackWorkPureJvm() {
        val client = ProviderClient()
        val openAi = client.fetchModels(ProviderClient.PROVIDER_OPENAI)
        val anthropic = client.fetchModels(ProviderClient.PROVIDER_ANTHROPIC)
        val gemini = client.fetchModels(ProviderClient.PROVIDER_GEMINI)

        assertTrue(openAi.any { it.id == "gpt-5" && it.protocol == "responses" })
        assertTrue(anthropic.any { it.id.startsWith("claude-") && it.protocol == "messages" })
        assertTrue(gemini.any { it.id.startsWith("gemini-") && it.protocol == "generate-content" })

        assertEquals("muse-ember-1.1", ProviderClient.DEFAULT_OPENCODE_MODEL)
        assertEquals("meta/muse-ember-1.1", ProviderClient.DEFAULT_OPENROUTER_MODEL)
        assertEquals(0.07, ModelPricing.ratesFor("muse-ember-1.1")!!.inputPerMillion, 0.0001)
        assertEquals(0.07, ModelPricing.ratesFor("meta/muse-ember-1.1")!!.inputPerMillion, 0.0001)
        assertEquals(0.0, ModelPricing.ratesFor("muse-ember-1.1-free")!!.inputPerMillion, 0.0001)
        assertNotNull(ModelPricing.ratesFor("deepseek/deepseek-v4.1-flash"))
        assertNotNull(ModelPricing.ratesFor("claude-sonnet-4-20250514"))
        assertNotNull(ModelPricing.ratesFor("gpt-5"))
        assertNotNull(ModelPricing.ratesFor("gemini-2.5-flash"))
        assertNotNull(ModelPricing.ratesFor("kimi-k2"))
        assertNotNull(ModelPricing.ratesFor("glm-4.5"))
        assertNotNull(ModelPricing.ratesFor("qwen3-coder"))
        assertNotNull(ModelPricing.ratesFor("minimax-m2"))

        val cost = ModelPricing.estimateCostUsd("gpt-5", promptTokens = 1_000_000, completionTokens = 100_000, cachedTokens = 500_000)
        assertTrue(cost > 0.0)
        assertEquals(6_000L, SseStreamClient.parseRetryAfterMs("99"))
    }

    @Test
    fun openRouterAndAnthropicAndResponsesWirePromptCachingHeadersAndFields() {
        val seenHeaders = AtomicReference<Map<String, List<String>>>()
        val seenBody = AtomicReference<JSONObject>()

        val okCompatResp = """{"choices":[{"message":{"role":"assistant","content":"ok"}}],"usage":{"prompt_tokens":100,"completion_tokens":2,"total_tokens":102}}"""
        withMockServer(
            handler = { _, _, headers, body ->
                seenHeaders.set(headers)
                seenBody.set(JSONObject(body))
                MockHttpResponse(200, "application/json", okCompatResp)
            }
        ) { baseUrl ->
            val client = ProviderClient()
            // 1. OpenRouter Anthropic model: gets x-session-id, session_id, AND top-level cache_control
            client.chat(
                ProviderClient.RequestConfig(
                    provider = ProviderClient.PROVIDER_OPENROUTER,
                    apiKey = "k",
                    model = "anthropic/claude-haiku-4.5",
                    sessionId = "ses_or_123",
                    baseUrlOverride = baseUrl,
                    promptCaching = true,
                    stream = false,
                ),
                sampleMessages(),
                sampleTools(),
            )
            assertEquals("ses_or_123", seenHeaders.get()["X-session-id"]?.firstOrNull())
            assertEquals("ses_or_123", seenBody.get().optString("session_id"))
            assertEquals("ephemeral", seenBody.get().optJSONObject("cache_control")?.optString("type"))

            // 2. OpenRouter non-Anthropic model (even if slug mentions claude): gets session_id, omits Anthropic cache_control
            client.chat(
                ProviderClient.RequestConfig(
                    provider = ProviderClient.PROVIDER_OPENROUTER,
                    apiKey = "k",
                    model = "community/claude-style-7b",
                    sessionId = "ses_or_456",
                    baseUrlOverride = baseUrl,
                    promptCaching = true,
                    stream = false,
                ),
                sampleMessages(),
                sampleTools(),
            )
            assertEquals("ses_or_456", seenBody.get().optString("session_id"))
            assertTrue(!seenBody.get().has("cache_control"))
        }

        // 3. Direct Anthropic Messages API: caches BOTH system AND last eligible user block (skipping blank text & empty tool_result)
        val okAnthropicResp = """{"content":[{"type":"text","text":"ok"}],"usage":{"input_tokens":100,"output_tokens":2}}"""
        withMockServer(
            handler = { _, _, _, body ->
                seenBody.set(JSONObject(body))
                MockHttpResponse(200, "application/json", okAnthropicResp)
            }
        ) { baseUrl ->
            val client = ProviderClient()
            val multiTurn = JSONArray()
                .put(JSONObject().put("role", "system").put("content", "You are aato."))
                .put(JSONObject().put("role", "user").put("content", "First request"))
                .put(
                    JSONObject()
                        .put("role", "assistant")
                        .put("content", JSONObject.NULL)
                        .put(
                            "tool_calls",
                            JSONArray().put(
                                JSONObject()
                                    .put("id", "tc_empty")
                                    .put("type", "function")
                                    .put("function", JSONObject().put("name", "read").put("arguments", """{"path":"/memory/x.md"}"""))
                            )
                        )
                )
                .put(JSONObject().put("role", "tool").put("tool_call_id", "tc_empty").put("content", ""))
                .put(JSONObject().put("role", "user").put("content", "   "))
            client.chat(
                ProviderClient.RequestConfig(
                    provider = ProviderClient.PROVIDER_ANTHROPIC,
                    apiKey = "k",
                    model = "claude-sonnet-4-20250514",
                    sessionId = "ses_ant_1",
                    baseUrlOverride = baseUrl,
                    promptCaching = true,
                    stream = false,
                ),
                multiTurn,
                sampleTools(),
            )
            val msgs = seenBody.get().getJSONArray("messages")
            // Last user message has empty tool_result + whitespace text -> must skip both and place breakpoint on first user message
            val lastUserBlocks = msgs.getJSONObject(msgs.length() - 1).getJSONArray("content")
            for (k in 0 until lastUserBlocks.length()) {
                assertTrue("Empty tool_result or blank text must never receive cache_control", !lastUserBlocks.getJSONObject(k).has("cache_control"))
            }
            val firstUserBlocks = msgs.getJSONObject(0).getJSONArray("content")
            assertEquals("ephemeral", firstUserBlocks.getJSONObject(0).optJSONObject("cache_control")?.optString("type"))
        }

        // 4. OpenCode Zen / OpenAI Responses API: sends prompt_cache_key clamped to OpenAI's 64-char max
        val okResponsesResp = """{"output":[{"type":"message","content":[{"type":"output_text","text":"ok"}]}],"usage":{"input_tokens":100,"output_tokens":2}}"""
        val longSessionId = "ses_" + "a".repeat(100)
        withMockServer(
            handler = { _, _, _, body ->
                seenBody.set(JSONObject(body))
                MockHttpResponse(200, "application/json", okResponsesResp)
            }
        ) { baseUrl ->
            val client = ProviderClient()
            client.chat(
                ProviderClient.RequestConfig(
                    provider = ProviderClient.PROVIDER_OPENCODE_ZEN,
                    apiKey = "k",
                    model = "muse-ember-1.1",
                    sessionId = longSessionId,
                    baseUrlOverride = baseUrl,
                    protocolOverride = "responses",
                    promptCaching = true,
                    stream = false,
                ),
                sampleMessages(),
                sampleTools(),
            )
            val key = seenBody.get().optString("prompt_cache_key")
            assertEquals(64, key.length)
            assertEquals(longSessionId.take(64), key)
        }
    }

    @Test
    fun chatCompletionsSsePreservesReasoningKeyWhenOnlyReasoningEmitted() {
        val sseBody = buildString {
            append("data: {\"choices\":[{\"delta\":{\"reasoning\":\"Plan step 1. \"}}]}\n\n")
            append("data: {\"choices\":[{\"delta\":{\"reasoning\":\"Call tool.\"}}]}\n\n")
            append("data: {\"choices\":[{\"delta\":{\"content\":\"Done\"}}]}\n\n")
            append("data: [DONE]\n\n")
        }
        withMockServer(
            handler = { _, _, _, _ ->
                MockHttpResponse(200, "text/event-stream; charset=utf-8", sseBody)
            }
        ) { baseUrl ->
            val client = ProviderClient(retryBaseDelayMs = 10L)
            val cfg = ProviderClient.RequestConfig(
                provider = ProviderClient.PROVIDER_OPENROUTER,
                apiKey = "k",
                model = "deepseek/deepseek-r1-0528",
                sessionId = "ses_r",
                baseUrlOverride = baseUrl,
                stream = true,
            )
            val resp = client.chatStream(cfg, sampleMessages(), sampleTools()) {}
            assertEquals("Plan step 1. Call tool.", resp.rawAssistantMessage.optString("reasoning"))
            assertTrue(!resp.rawAssistantMessage.has("reasoning_content"))
        }
    }

    @Test
    fun openRouterSkipsColdModelMetadataWhileOpenCodeAggregatorsKeepIt() {
        val client = ProviderClient()
        assertTrue(!client.requiresColdModelMetadata(ProviderClient.PROVIDER_OPENROUTER))
        assertTrue(client.requiresColdModelMetadata(ProviderClient.PROVIDER_OPENCODE_ZEN))
        assertTrue(client.requiresColdModelMetadata(ProviderClient.PROVIDER_OPENCODE_GO))
        assertTrue(!client.requiresColdModelMetadata(ProviderClient.PROVIDER_OPENAI))
        assertTrue(!client.requiresColdModelMetadata(ProviderClient.PROVIDER_ANTHROPIC))
    }

    @Test
    fun retryRecoversPreHeaderTransportBlipsAndNeverDuplicatesAfterMidStreamDelta() {
        // 1. Pre-header ConnectException and EOFException recover cleanly on retry
        val connectAttempts = AtomicInteger(0)
        val recoveredConn = SseStreamClient.executeWithRetry(
            maxAttempts = 3,
            baseDelayMs = 1L,
            sleepFn = {},
        ) { attempt ->
            connectAttempts.incrementAndGet()
            if (attempt == 0) throw ConnectException("Wi-Fi to 5G handoff")
            if (attempt == 1) throw EOFException("Peer reset before headers")
            "recovered"
        }
        assertEquals("recovered", recoveredConn)
        assertEquals(3, connectAttempts.get())

        // 2. Non-transient TLS handshake errors never retry
        val sslAttempts = AtomicInteger(0)
        try {
            SseStreamClient.executeWithRetry(maxAttempts = 3, baseDelayMs = 1L, sleepFn = {}) {
                sslAttempts.incrementAndGet()
                throw SSLHandshakeException("Certificate invalid")
            }
            fail("Expected SSLHandshakeException")
        } catch (_: SSLHandshakeException) {
            assertEquals(1, sslAttempts.get())
        }

        // 3. Mid-stream timeout after delta emitted must NOT retry
        val midAttempts = AtomicInteger(0)
        val emitted = AtomicBoolean(false)
        try {
            SseStreamClient.executeWithRetry(
                maxAttempts = 3,
                baseDelayMs = 1L,
                canRetry = { !emitted.get() },
                sleepFn = {},
            ) {
                midAttempts.incrementAndGet()
                emitted.set(true)
                throw SocketTimeoutException("Mid-stream stall")
            }
            fail("Expected timeout IOException")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().contains("timed out"))
            assertEquals(1, midAttempts.get())
        }

        // 4. End-to-end ProviderClient.chatStream mid-stream socket reset emits delta once (no retry duplication)
        val serverAttempts = AtomicInteger(0)
        val firstDeltaReceived = CountDownLatch(1)
        val ss = ServerSocket(0)
        val port = ss.localPort
        val serverThread = Thread {
            try {
                while (!ss.isClosed) {
                    val sock = ss.accept()
                    serverAttempts.incrementAndGet()
                    try {
                        val reader = BufferedReader(sock.getInputStream().reader(StandardCharsets.UTF_8))
                        var line: String? = reader.readLine()
                        var contentLen = 0
                        while (line != null && line.isNotEmpty()) {
                            if (line.lowercase().startsWith("content-length:")) {
                                contentLen = line.substringAfter(":").trim().toInt()
                            }
                            line = reader.readLine()
                        }
                        if (contentLen > 0) {
                            val buf = CharArray(contentLen)
                            var read = 0
                            while (read < contentLen) {
                                val r = reader.read(buf, read, contentLen - read)
                                if (r < 0) break
                                read += r
                            }
                        }
                        val out = sock.getOutputStream()
                        val hdr = "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nTransfer-Encoding: chunked\r\n\r\n"
                        val chunk1 = "data: {\"choices\":[{\"delta\":{\"content\":\"Hello \"}}]}\n\n"
                        out.write(hdr.toByteArray(StandardCharsets.UTF_8))
                        out.write((Integer.toHexString(chunk1.length) + "\r\n" + chunk1 + "\r\n").toByteArray(StandardCharsets.UTF_8))
                        out.flush()
                        // Wait until client actually observes chunk1 before forcing TCP RST
                        firstDeltaReceived.await(5, TimeUnit.SECONDS)
                        sock.setSoLinger(true, 0)
                        sock.close()
                    } catch (_: Exception) {
                        runCatching { sock.close() }
                    }
                }
            } catch (_: Exception) {
            }
        }
        serverThread.isDaemon = true
        serverThread.start()
        try {
            val client = ProviderClient(retryBaseDelayMs = 10L)
            val cfg = ProviderClient.RequestConfig(
                provider = ProviderClient.PROVIDER_OPENAI,
                apiKey = "k",
                model = "gpt-4o",
                sessionId = "s",
                baseUrlOverride = "http://127.0.0.1:$port",
                protocolOverride = "chat-completions",
                stream = true,
            )
            val streamed = StringBuilder()
            try {
                client.chatStream(cfg, sampleMessages(), JSONArray()) { d ->
                    if (d is StreamDelta.Text) {
                        streamed.append(d.text)
                        firstDeltaReceived.countDown()
                    }
                }
                fail("Expected mid-stream IOException on TCP RST")
            } catch (_: IOException) {
                assertEquals("Hello ", streamed.toString())
                assertEquals("Must not retry after partial delta was streamed", 1, serverAttempts.get())
            }
        } finally {
            runCatching { ss.close() }
        }
    }

    @Test
    fun openAiChatCompletionsStripsUnsupportedReasoningFieldsWithoutMutatingHistory() {
        val seenBody = AtomicReference<JSONObject>()
        val okResp = """{"choices":[{"message":{"role":"assistant","content":"ok"}}],"usage":{"prompt_tokens":50,"completion_tokens":2,"total_tokens":52}}"""
        val historyWithReasoning = JSONArray()
            .put(JSONObject().put("role", "system").put("content", "You are aato."))
            .put(JSONObject().put("role", "user").put("content", "Check battery"))
            .put(
                JSONObject()
                    .put("role", "assistant")
                    .put("content", "Checking")
                    .put("reasoning_content", "Hidden chain of thought")
                    .put("reasoning", "Extra reasoning field")
            )
            .put(JSONObject().put("role", "user").put("content", "Continue"))

        withMockServer(
            handler = { _, _, _, body ->
                seenBody.set(JSONObject(body))
                MockHttpResponse(200, "application/json", okResp)
            }
        ) { baseUrl ->
            val client = ProviderClient()
            // 1. OpenAI chat-completions strips reasoning_content & reasoning without mutating original array
            client.chat(
                ProviderClient.RequestConfig(
                    provider = ProviderClient.PROVIDER_OPENAI,
                    apiKey = "k",
                    model = "gpt-4o",
                    sessionId = "ses_1",
                    baseUrlOverride = baseUrl,
                    stream = false,
                ),
                historyWithReasoning,
                JSONArray(),
            )
            val openAiAsst = seenBody.get().getJSONArray("messages").getJSONObject(2)
            assertTrue(!openAiAsst.has("reasoning_content"))
            assertTrue(!openAiAsst.has("reasoning"))
            // Original history stays intact for subsequent turns on reasoning models
            assertEquals("Hidden chain of thought", historyWithReasoning.getJSONObject(2).optString("reasoning_content"))

            // 2. OpenRouter preserves reasoning_content for multi-step reasoning models
            client.chat(
                ProviderClient.RequestConfig(
                    provider = ProviderClient.PROVIDER_OPENROUTER,
                    apiKey = "k",
                    model = "deepseek/deepseek-r1-0528",
                    sessionId = "ses_2",
                    baseUrlOverride = baseUrl,
                    stream = false,
                ),
                historyWithReasoning,
                JSONArray(),
            )
            val orAsst = seenBody.get().getJSONArray("messages").getJSONObject(2)
            assertEquals("Hidden chain of thought", orAsst.optString("reasoning_content"))
        }
    }

    @Test
    fun reusesPooledConnectionAcrossConsecutiveRequests() {
        val connectCount = AtomicInteger(0)
        val okResp = """{"choices":[{"message":{"role":"assistant","content":"ok"}}],"usage":{"prompt_tokens":10,"completion_tokens":2,"total_tokens":12}}"""
        val httpClient = ProviderClient.defaultHttpClient().newBuilder()
            .eventListener(
                object : EventListener() {
                    override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
                        connectCount.incrementAndGet()
                    }
                }
            )
            .build()

        try {
            withMockServer(
                handler = { _, _, _, _ -> MockHttpResponse(200, "application/json", okResp) }
            ) { baseUrl ->
                val client = ProviderClient(retryBaseDelayMs = 10L, httpClient = httpClient)
                val cfg = ProviderClient.RequestConfig(
                    provider = ProviderClient.PROVIDER_OPENAI,
                    apiKey = "k",
                    model = "gpt-4o",
                    sessionId = "ses_pool",
                    baseUrlOverride = baseUrl,
                    stream = false,
                )
                repeat(3) {
                    val resp = client.chat(cfg, sampleMessages(), JSONArray())
                    assertEquals("ok", resp.content)
                }
                assertEquals(1, connectCount.get())
            }
        } finally {
            httpClient.connectionPool.evictAll()
        }
    }

    @Test
    fun cancelActiveAbortsInFlightSseStreamPromptlyWithoutRetrying() {
        val serverAttempts = AtomicInteger(0)
        val streamOpen = CountDownLatch(1)
        val releaseServer = CountDownLatch(1)
        val ss = ServerSocket(0)
        val port = ss.localPort
        val serverThread = Thread {
            try {
                while (!ss.isClosed) {
                    val sock = ss.accept()
                    serverAttempts.incrementAndGet()
                    try {
                        val reader = BufferedReader(sock.getInputStream().reader(StandardCharsets.UTF_8))
                        var line: String? = reader.readLine()
                        var contentLen = 0
                        while (line != null && line.isNotEmpty()) {
                            if (line.lowercase().startsWith("content-length:")) {
                                contentLen = line.substringAfter(":").trim().toInt()
                            }
                            line = reader.readLine()
                        }
                        if (contentLen > 0) {
                            val buf = CharArray(contentLen)
                            var read = 0
                            while (read < contentLen) {
                                val r = reader.read(buf, read, contentLen - read)
                                if (r < 0) break
                                read += r
                            }
                        }
                        val out = sock.getOutputStream()
                        val hdr = "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nTransfer-Encoding: chunked\r\n\r\n"
                        val keepAlive = ": keep-alive\n\n"
                        out.write(hdr.toByteArray(StandardCharsets.UTF_8))
                        out.write((Integer.toHexString(keepAlive.length) + "\r\n" + keepAlive + "\r\n").toByteArray(StandardCharsets.UTF_8))
                        out.flush()
                        streamOpen.countDown()
                        releaseServer.await(5, TimeUnit.SECONDS)
                        sock.close()
                    } catch (_: Exception) {
                        runCatching { sock.close() }
                    }
                }
            } catch (_: Exception) {
            }
        }
        serverThread.isDaemon = true
        serverThread.start()

        val httpClient = ProviderClient.defaultHttpClient()
        try {
            val client = ProviderClient(retryBaseDelayMs = 10L, httpClient = httpClient)
            val cfg = ProviderClient.RequestConfig(
                provider = ProviderClient.PROVIDER_OPENAI,
                apiKey = "k",
                model = "gpt-4o",
                sessionId = "ses_cancel",
                baseUrlOverride = "http://127.0.0.1:$port",
                protocolOverride = "chat-completions",
                stream = true,
            )
            val canceller = Thread {
                if (streamOpen.await(5, TimeUnit.SECONDS)) {
                    Thread.sleep(50)
                    client.cancelActive()
                }
            }
            canceller.isDaemon = true
            canceller.start()

            val t0 = System.currentTimeMillis()
            try {
                client.chatStream(cfg, sampleMessages(), JSONArray()) {}
                fail("Expected cancelled IOException")
            } catch (e: IOException) {
                val elapsedMs = System.currentTimeMillis() - t0
                assertTrue("Expected prompt cancellation, took ${elapsedMs}ms", elapsedMs < 3_000L)
                assertTrue(e.message.orEmpty().lowercase().contains("cancelled"))
                assertEquals(1, serverAttempts.get())
            }
        } finally {
            releaseServer.countDown()
            runCatching { ss.close() }
            httpClient.connectionPool.evictAll()
        }
    }

    @Test
    fun retryHandlesHttp2ShutdownAndStreamResetWithCanRetryAndCancelGuards() {
        val preHeaderAttempts = AtomicInteger(0)
        val recordedDelays = mutableListOf<Long>()
        val recovered = SseStreamClient.executeWithRetry(
            maxAttempts = 3,
            baseDelayMs = 100L,
            sleepFn = { recordedDelays.add(it) },
        ) { attempt ->
            preHeaderAttempts.incrementAndGet()
            when (attempt) {
                0 -> throw ConnectionShutdownException()
                1 -> throw StreamResetException(ErrorCode.REFUSED_STREAM)
                else -> "h2-recovered"
            }
        }
        assertEquals("h2-recovered", recovered)
        assertEquals(3, preHeaderAttempts.get())
        assertEquals(1, recordedDelays.size)
        assertTrue(recordedDelays[0] >= 200L)

        val eofDelays = mutableListOf<Long>()
        val recoveredEof = SseStreamClient.executeWithRetry(
            maxAttempts = 3,
            baseDelayMs = 100L,
            sleepFn = { eofDelays.add(it) },
        ) { attempt ->
            when (attempt) {
                0 -> throw IOException("unexpected end of stream", EOFException())
                1 -> throw IOException("unexpected end of stream", EOFException())
                else -> "eof-recovered"
            }
        }
        assertEquals("eof-recovered", recoveredEof)
        assertEquals(1, eofDelays.size)
        assertTrue(eofDelays[0] >= 200L)

        val postDeltaErrors = listOf<IOException>(
            ConnectionShutdownException(),
            StreamResetException(ErrorCode.INTERNAL_ERROR),
        )
        for (err in postDeltaErrors) {
            val attempts = AtomicInteger(0)
            try {
                SseStreamClient.executeWithRetry(
                    maxAttempts = 3,
                    baseDelayMs = 1L,
                    canRetry = { false },
                    sleepFn = {},
                ) {
                    attempts.incrementAndGet()
                    throw err
                }
                fail("Expected ${err.javaClass.simpleName} without retry")
            } catch (thrown: IOException) {
                assertTrue(thrown === err)
                assertEquals(1, attempts.get())
            }
        }

        val cancelErrors = listOf<IOException>(
            ConnectionShutdownException(),
            StreamResetException(ErrorCode.CANCEL),
            IOException("Canceled"),
        )
        for (err in cancelErrors) {
            val attempts = AtomicInteger(0)
            val cancelled = AtomicBoolean(false)
            try {
                SseStreamClient.executeWithRetry(
                    maxAttempts = 3,
                    baseDelayMs = 1L,
                    isCancelled = { cancelled.get() },
                    canRetry = { true },
                    sleepFn = {},
                ) {
                    attempts.incrementAndGet()
                    cancelled.set(true)
                    throw err
                }
                fail("Expected cancelled IOException")
            } catch (thrown: IOException) {
                assertTrue(thrown.message.orEmpty().lowercase().contains("cancelled"))
                assertEquals(1, attempts.get())
            }
        }
    }

    @Test
    fun wireHeadersDisableCompressionForSseAndDecodeGzipForJsonAndModels() {
        fun gzip(text: String): ByteArray = ByteArrayOutputStream().use { bos ->
            GZIPOutputStream(bos).use { it.write(text.toByteArray(StandardCharsets.UTF_8)) }
            bos.toByteArray()
        }

        val capturedHeaders = AtomicReference<Map<String, List<String>>>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val reqBody = exchange.requestBody.readBytes().toString(StandardCharsets.UTF_8)
            val headerCopy = exchange.requestHeaders.entries.associate { (k, v) -> k.lowercase() to v.toList() }
            capturedHeaders.set(headerCopy)
            when (exchange.requestURI.path) {
                "/chat/completions" -> {
                    val isStream = JSONObject(reqBody).optBoolean("stream", false)
                    if (isStream) {
                        val sse = "data: {\"choices\":[{\"delta\":{\"content\":\"Streamed ok\"}}]}\n\ndata: [DONE]\n\n"
                        val bytes = sse.toByteArray(StandardCharsets.UTF_8)
                        exchange.responseHeaders.set("Content-Type", "text/event-stream; charset=utf-8")
                        exchange.sendResponseHeaders(200, bytes.size.toLong())
                        exchange.responseBody.use { it.write(bytes) }
                    } else {
                        val json = """{"choices":[{"message":{"role":"assistant","content":"Gzipped chat reply"}}],"usage":{"prompt_tokens":10,"completion_tokens":3,"total_tokens":13}}"""
                        val gz = gzip(json)
                        exchange.responseHeaders.set("Content-Type", "application/json")
                        exchange.responseHeaders.set("Content-Encoding", "gzip")
                        exchange.sendResponseHeaders(200, gz.size.toLong())
                        exchange.responseBody.use { it.write(gz) }
                    }
                }
                "/zen/go/v1/models" -> {
                    val catalog = """{"data":[{"id":"gzip-test-model","name":"Gzip Model","modalities":{"input":["text","image"]},"capabilities":{"tools":{"supported":true}},"api":{"chat-completions":{"base_url":"https://example.invalid/v1"}},"pricing":{"input":0.10}}]}"""
                    val gz = gzip(catalog)
                    exchange.responseHeaders.set("Content-Type", "application/json")
                    exchange.responseHeaders.set("Content-Encoding", "gzip")
                    exchange.sendResponseHeaders(200, gz.size.toLong())
                    exchange.responseBody.use { it.write(gz) }
                }
                else -> {
                    exchange.sendResponseHeaders(404, -1)
                    exchange.responseBody.close()
                }
            }
        }
        server.start()
        val baseUrl = "http://127.0.0.1:${server.address.port}"
        val redirectUrl = baseUrl.toHttpUrl()
        val httpClient = ProviderClient.defaultHttpClient().newBuilder()
            .addInterceptor(
                Interceptor { chain ->
                    val req = chain.request()
                    val rewritten = if (req.url.host == "opencode.ai") {
                        req.newBuilder()
                            .url(
                                req.url.newBuilder()
                                    .scheme(redirectUrl.scheme)
                                    .host(redirectUrl.host)
                                    .port(redirectUrl.port)
                                    .build()
                            )
                            .build()
                    } else {
                        req
                    }
                    chain.proceed(rewritten)
                }
            )
            .build()

        try {
            val client = ProviderClient(retryBaseDelayMs = 10L, httpClient = httpClient)
            val streamResp = client.chatStream(
                ProviderClient.RequestConfig(
                    provider = ProviderClient.PROVIDER_OPENAI,
                    apiKey = "k",
                    model = "gpt-4o",
                    sessionId = "ses_hdr_1",
                    baseUrlOverride = baseUrl,
                    stream = true,
                ),
                sampleMessages(),
                JSONArray(),
            ) {}
            assertEquals("Streamed ok", streamResp.content)
            val streamHdrs = capturedHeaders.get()
            assertEquals(listOf("identity"), streamHdrs["accept-encoding"])
            val streamCt = streamHdrs["content-type"].orEmpty()
            assertEquals(1, streamCt.size)
            assertTrue(streamCt[0].lowercase().startsWith("application/json"))

            val jsonResp = client.chat(
                ProviderClient.RequestConfig(
                    provider = ProviderClient.PROVIDER_OPENAI,
                    apiKey = "k",
                    model = "gpt-4o",
                    sessionId = "ses_hdr_2",
                    baseUrlOverride = baseUrl,
                    stream = false,
                ),
                sampleMessages(),
                JSONArray(),
            )
            assertEquals("Gzipped chat reply", jsonResp.content)
            val jsonHdrs = capturedHeaders.get()
            assertTrue(jsonHdrs["accept-encoding"].orEmpty().any { it.contains("gzip", ignoreCase = true) })
            assertEquals(1, jsonHdrs["content-type"].orEmpty().size)

            val models = client.fetchModels(ProviderClient.PROVIDER_OPENCODE_GO, forceRefresh = true)
            assertTrue(models.any { it.id == "gzip-test-model" })
            val modelHdrs = capturedHeaders.get()
            assertTrue(modelHdrs["accept-encoding"].orEmpty().any { it.contains("gzip", ignoreCase = true) })
        } finally {
            ProviderClient.clearModelCache(ProviderClient.PROVIDER_OPENCODE_GO)
            server.stop(0)
            httpClient.connectionPool.evictAll()
        }
    }

    @Test
    fun recoversFromStalePooledHttp11ConnectionOnPostAndModelsGet() {
        val acceptedSockets = AtomicInteger(0)
        val droppedReusedRequests = AtomicInteger(0)
        val postEofFailures = AtomicInteger(0)
        val server = java.net.ServerSocket(0, 10, java.net.InetAddress.getByName("127.0.0.1"))
        val serverThread = Thread {
            fun readHttpRequest(input: java.io.InputStream): String? {
                val buf = java.io.ByteArrayOutputStream()
                var matched = 0
                val marker = byteArrayOf('\r'.code.toByte(), '\n'.code.toByte(), '\r'.code.toByte(), '\n'.code.toByte())
                while (matched < 4) {
                    val b = input.read()
                    if (b < 0) return null
                    buf.write(b)
                    matched = if (b.toByte() == marker[matched]) matched + 1 else if (b.toByte() == marker[0]) 1 else 0
                }
                val headerText = buf.toString(StandardCharsets.UTF_8)
                val cl = headerText.lines()
                    .firstOrNull { it.lowercase().startsWith("content-length:") }
                    ?.substringAfter(":")
                    ?.trim()
                    ?.toIntOrNull()
                    ?: 0
                if (cl > 0) {
                    val body = ByteArray(cl)
                    var off = 0
                    while (off < cl) {
                        val r = input.read(body, off, cl - off)
                        if (r < 0) break
                        off += r
                    }
                }
                return headerText.lines().firstOrNull().orEmpty()
            }

            fun writeJson(out: java.io.OutputStream, json: String) {
                val payload = json.toByteArray(StandardCharsets.UTF_8)
                val head = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${payload.size}\r\nConnection: keep-alive\r\n\r\n"
                out.write(head.toByteArray(StandardCharsets.US_ASCII))
                out.write(payload)
                out.flush()
            }

            try {
                while (!server.isClosed) {
                    val sock = server.accept()
                    val idx = acceptedSockets.incrementAndGet()
                    sock.soTimeout = 5_000
                    sock.use { s ->
                        val reqLine = readHttpRequest(s.getInputStream()) ?: return@use
                        if (reqLine.contains("/zen/go/v1/models")) {
                            writeJson(
                                s.getOutputStream(),
                                """{"data":[{"id":"stale-recovered-$idx","name":"Recovered","modalities":{"input":["text","image"]},"capabilities":{"tools":{"supported":true}},"api":{"chat-completions":{"base_url":"https://example.invalid/v1"}},"pricing":{"input":0.0}}]}""",
                            )
                        } else {
                            writeJson(
                                s.getOutputStream(),
                                """{"choices":[{"message":{"role":"assistant","content":"ok-$idx"}}],"usage":{"prompt_tokens":5,"completion_tokens":2,"total_tokens":7}}""",
                            )
                            if (idx <= 2) {
                                val reusedReq = readHttpRequest(s.getInputStream())
                                if (reusedReq != null) {
                                    droppedReusedRequests.incrementAndGet()
                                }
                            }
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true; start() }

        val baseUrl = "http://127.0.0.1:${server.localPort}"
        val redirectUrl = baseUrl.toHttpUrl()
        val httpClient = ProviderClient.defaultHttpClient().newBuilder()
            .eventListener(
                object : EventListener() {
                    override fun callFailed(call: okhttp3.Call, ioe: IOException) {
                        if (call.request().method == "POST") {
                            var cur: Throwable? = ioe
                            while (cur != null) {
                                if (cur is java.io.EOFException) {
                                    postEofFailures.incrementAndGet()
                                    break
                                }
                                cur = cur.cause
                            }
                        }
                    }
                }
            )
            .addInterceptor(
                Interceptor { chain ->
                    val req = chain.request()
                    val rewritten = if (req.url.host == "opencode.ai") {
                        req.newBuilder()
                            .url(
                                req.url.newBuilder()
                                    .scheme(redirectUrl.scheme)
                                    .host(redirectUrl.host)
                                    .port(redirectUrl.port)
                                    .build()
                            )
                            .build()
                    } else {
                        req
                    }
                    chain.proceed(rewritten)
                }
            )
            .build()

        try {
            val client = ProviderClient(retryBaseDelayMs = 10L, httpClient = httpClient)
            val cfg = ProviderClient.RequestConfig(
                provider = ProviderClient.PROVIDER_OPENAI,
                apiKey = "k",
                model = "gpt-4o",
                sessionId = "ses_stale",
                baseUrlOverride = baseUrl,
                stream = false,
            )

            assertEquals("ok-1", client.chat(cfg, sampleMessages(), JSONArray()).content)
            assertEquals("ok-2", client.chat(cfg, sampleMessages(), JSONArray()).content)

            val models = client.fetchModels(ProviderClient.PROVIDER_OPENCODE_GO, forceRefresh = true)
            assertTrue(models.any { it.id == "stale-recovered-3" })
            assertEquals(2, droppedReusedRequests.get())
            assertEquals(1, postEofFailures.get())
            assertEquals(3, acceptedSockets.get())
        } finally {
            ProviderClient.clearModelCache(ProviderClient.PROVIDER_OPENCODE_GO)
            runCatching { server.close() }
            serverThread.join(1_000)
            httpClient.connectionPool.evictAll()
        }
    }
}
