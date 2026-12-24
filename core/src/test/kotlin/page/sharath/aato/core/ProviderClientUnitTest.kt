package page.sharath.aato.core

import com.sun.net.httpserver.HttpServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.BufferedReader
import java.io.IOException
import java.io.StringReader
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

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
        .put(JSONObject().put("role", "system").put("content", "You are Aato."))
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
            .put(JSONObject().put("role", "system").put("content", "You are Aato."))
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
        assertEquals("You are Aato.", sys)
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
}
