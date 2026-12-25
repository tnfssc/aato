package page.sharath.aato.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.nio.file.Files

class AgentSessionTest {
    private class FakeDriver : SurfaceDriver {
        override fun getState() = SurfaceDriver.SurfaceState("com.splitwise", ".Main", "Splitwise", 0, 1080, 2400, false)
        override fun snapshot(includeAll: Boolean) = SurfaceDriver.Snapshot(
            state = getState(),
            elements = listOf(
                SurfaceDriver.ElementInfo("@e1", "android.widget.Button", "Add expense", bounds = SurfaceDriver.Bounds(0, 0, 100, 50), clickable = true)
            ),
            elapsedMs = 12.0,
            rawNodeCount = 8,
        )
        override fun screenshot(maxWidth: Int, quality: Int) = SurfaceDriver.ScreenshotData("image/jpeg", "AAAA", 540, 1200)
        override fun tapRef(ref: String, longPress: Boolean) = "Tapped $ref"
        override fun tapPoint(x: Int, y: Int, longPress: Boolean) = "Tapped ($x,$y)"
        override fun typeInto(ref: String, text: String, clear: Boolean, submit: Boolean) = "Typed"
        override fun swipe(direction: String, distanceRatio: Float, durationMs: Long) = "Swiped $direction"
        override fun swipeCoords(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long) = "Swiped"
        override fun pressKey(key: String) = "Key $key"
        override fun openApp(nameOrPackage: String) = "Opened $nameOrPackage"
        override fun openUrl(url: String) = "Opened $url"
        override fun listApps(query: String?) = listOf(SurfaceDriver.AppInfo("com.splitwise", "Splitwise"))
        override fun waitFor(ms: Long?, text: String?, packageName: String?) = "Waited"
        override fun queryData(source: String, args: List<String>) =
            SurfaceDriver.DataQueryResult("""[{"app":"Chase","text":"Spent $84.50 at Omakase Sushi"}]""" + "\n")
    }

    @Test
    fun runsShNotifyAndAskPreservingDollarAmounts() {
        val dir = Files.createTempDirectory("aato-session-test")
        try {
            val driver = FakeDriver()
            val memory = MemoryStore(dir)
            val sandbox = object : SandboxExecutor {
                override fun exec(command: String): SandboxExecutor.ExecResult {
                    val parts = command.trim().split(" ")
                    return when (parts.firstOrNull()) {
                        "data" -> PhoneCli.dispatchData(driver, parts.drop(1))
                        "phone" -> PhoneCli.dispatchPhone(driver, parts.drop(1))
                        else -> SandboxExecutor.ExecResult("ok\n")
                    }
                }
            }

            var callNum = 0
            val scriptedLlm = object : LlmBackend {
                override fun chat(
                    config: ProviderClient.RequestConfig,
                    messages: JSONArray,
                    tools: JSONArray,
                ): ProviderClient.ChatResponse {
                    callNum++
                    return when (callNum) {
                        1 -> toolResp(
                            "c1", "sh",
                            JSONObject().put("status", "Checking alerts").put("command", "data notifications")
                        )
                        2 -> toolResp(
                            "c2", "notify",
                            JSONObject().put("title", "Found Tokyo dinner").put("body", "Chase charge: $84.50")
                        )
                        else -> toolResp(
                            "c3", "ask",
                            JSONObject()
                                .put("title", "Split $84.50 three ways?")
                                .put("body", "Each person pays $28.17 in Splitwise.")
                                .put("choices", JSONArray().put("Approve").put("Take over"))
                        )
                    }
                }
                override fun cancelActive() {}
            }

            val notifications = mutableListOf<AgentSession.NotifyPayload>()
            val session = AgentSession(
                driver = driver,
                memory = memory,
                sandbox = sandbox,
                llm = scriptedLlm,
                configProvider = { ProviderClient.RequestConfig("opencode-go", "k", "deepseek-v4.1-flash", "s") },
            )
            val result = session.runTurn(
                "Split my Tokyo dinner",
                listener = object : AgentSession.Listener {
                    override fun onNotify(payload: AgentSession.NotifyPayload) {
                        notifications.add(payload)
                    }
                },
            )

            assertEquals(AgentSession.TurnResult.Outcome.ASK, result.outcome)
            assertEquals(1, notifications.size)
            assertEquals("Chase charge: $84.50", notifications[0].body)
            assertTrue(result.ask!!.title.contains("$84.50"))
            assertTrue(result.ask.body.contains("$28.17"))
            assertEquals(listOf("Approve", "Take over"), result.ask.choices)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun persistsHistoryAcrossProcessRestartAndSupportsUnlimitedSteps() {
        val dir = Files.createTempDirectory("aato-persist-test")
        try {
            val driver = FakeDriver()
            val memory = MemoryStore(dir)
            val historyFile = dir.resolve("session_messages.json").toFile()
            val sandbox = object : SandboxExecutor {
                override fun exec(command: String) = SandboxExecutor.ExecResult("ok\n")
            }

            // Session 1 runs 25 steps (proving no 20-step cap!) and finishes with done()
            var callCount = 0
            val llm1 = object : LlmBackend {
                override fun chat(config: ProviderClient.RequestConfig, messages: JSONArray, tools: JSONArray): ProviderClient.ChatResponse {
                    callCount++
                    return if (callCount <= 25) {
                        toolResp("c_$callCount", "sh", JSONObject().put("status", "Step $callCount").put("command", "echo step_$callCount"))
                    } else {
                        toolResp("c_done", "done", JSONObject().put("title", "Saved").put("body", "Remembered BANANA-42"))
                    }
                }
                override fun cancelActive() {}
            }
            val s1 = AgentSession(
                driver = driver,
                memory = memory,
                sandbox = sandbox,
                llm = llm1,
                configProvider = { ProviderClient.RequestConfig("opencode-go", "k", "deepseek-v4.1-flash", "s1") },
                historyFile = historyFile,
            )
            val r1 = s1.runTurn("Remember code BANANA-42")
            assertEquals(AgentSession.TurnResult.Outcome.DONE, r1.outcome)
            assertEquals(25, r1.steps.size)
            assertTrue(historyFile.exists())

            // Simulate process death: brand-new AgentSession reading same historyFile
            var sawPriorTurn = false
            val llm2 = object : LlmBackend {
                override fun chat(config: ProviderClient.RequestConfig, messages: JSONArray, tools: JSONArray): ProviderClient.ChatResponse {
                    val full = messages.toString()
                    sawPriorTurn = full.contains("BANANA-42")
                    return toolResp("c2_done", "done", JSONObject().put("title", "Recalled").put("body", "BANANA-42"))
                }
                override fun cancelActive() {}
            }
            val s2 = AgentSession(
                driver = driver,
                memory = memory,
                sandbox = sandbox,
                llm = llm2,
                configProvider = { ProviderClient.RequestConfig("opencode-go", "k", "deepseek-v4.1-flash", "s2") },
                historyFile = historyFile,
            )
            val r2 = s2.runTurn("What was the code?")
            assertEquals(AgentSession.TurnResult.Outcome.DONE, r2.outcome)
            assertTrue("Reloaded session must include prior conversation history", sawPriorTurn)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun supportsMidRunSteeringReadWriteToolsAndStaleToolPruning() {
        val dir = Files.createTempDirectory("aato-harness-test")
        try {
            val driver = FakeDriver()
            val memory = MemoryStore(dir)
            val bigSnap = "Screen: Splitwise\n" + (1..60).joinToString("\n") { "@e$it [Button] Item $it (100,${it * 10})" }
            val sandbox = object : SandboxExecutor {
                override fun exec(command: String) = SandboxExecutor.ExecResult(bigSnap)
            }

            lateinit var session: AgentSession
            var callNum = 0
            var sawSteering = false
            var sawPruned = false
            var sawStagnantHint = false
            val llm = object : LlmBackend {
                override fun chat(config: ProviderClient.RequestConfig, messages: JSONArray, tools: JSONArray): ProviderClient.ChatResponse {
                    callNum++
                    val dump = messages.toString()
                    if (dump.contains("[User steering while running]: Use Cash instead")) sawSteering = true
                    if (dump.contains("[pruned ")) sawPruned = true
                    if (dump.contains("Screen snapshot was identical")) sawStagnantHint = true

                    return when (callNum) {
                        1 -> {
                            // Queue steering mid-run during step 1
                            session.steer("Use Cash instead")
                            toolResp("c1", "write", JSONObject().put("path", "/memory/notes/bill.md").put("content", "# Bill\nTotal: $84.50\n"))
                        }
                        2 -> toolResp("c2", "read", JSONObject().put("path", "/memory/notes/bill.md"))
                        in 3..10 -> toolResp("c$callNum", "sh", JSONObject().put("status", "Snap $callNum").put("command", "phone snap"))
                        else -> toolResp(
                            "c_ask",
                            "ask",
                            JSONObject()
                                .put("mode", "takeover")
                                .put("title", "Enter bank PIN")
                                .put("body", "Type your PIN in the app, then tap Continue.")
                                .put("choices", JSONArray().put("Continue"))
                        )
                    }
                }
                override fun cancelActive() {}
            }

            val steeredEvents = mutableListOf<String>()
            session = AgentSession(
                driver = driver,
                memory = memory,
                sandbox = sandbox,
                llm = llm,
                configProvider = { ProviderClient.RequestConfig("opencode-go", "k", "deepseek-v4.1-flash", "s") },
            )
            val res = session.runTurn(
                userPrompt = "Check Splitwise",
                ownPackageName = "page.sharath.aato",
                listener = object : AgentSession.Listener {
                    override fun onSteered(message: String) {
                        steeredEvents.add(message)
                    }
                },
            )

            assertEquals(AgentSession.TurnResult.Outcome.ASK, res.outcome)
            assertEquals(AgentSession.AskMode.TAKEOVER, res.ask!!.mode)
            assertEquals("com.splitwise", res.ask.targetPackage)
            assertEquals(listOf("Use Cash instead"), steeredEvents)
            assertTrue("Steering message must be injected into LLM context", sawSteering)
            assertTrue("Stale bulky tool outputs must be pruned", sawPruned)
            assertTrue("Consecutive identical snaps must emit stagnant-screen hint", sawStagnantHint)
            assertTrue(memory.readText("notes/bill.md").contains("$84.50"))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun repairsUnansweredToolCallsAfterStopMidBatch() {
        val dir = Files.createTempDirectory("aato-repair-test")
        try {
            val driver = FakeDriver()
            val memory = MemoryStore(dir)
            val historyFile = dir.resolve("history.json").toFile()

            lateinit var session: AgentSession
            val sandbox = object : SandboxExecutor {
                override fun exec(command: String): SandboxExecutor.ExecResult {
                    // Simulate user hitting Stop right after tool 1 of 2 finishes
                    session.stop()
                    return SandboxExecutor.ExecResult("first ok\n")
                }
            }

            var callNum = 0
            var secondTurnSawRepairedToolReply = false
            val llm = object : LlmBackend {
                override fun chat(config: ProviderClient.RequestConfig, messages: JSONArray, tools: JSONArray): ProviderClient.ChatResponse {
                    callNum++
                    if (callNum == 1) {
                        val tc1 = ProviderClient.ToolCall("tc_1", "sh", JSONObject().put("status", "One").put("command", "echo 1").toString())
                        val tc2 = ProviderClient.ToolCall("tc_2", "sh", JSONObject().put("status", "Two").put("command", "echo 2").toString())
                        val raw = JSONObject()
                            .put("role", "assistant")
                            .put("content", JSONObject.NULL)
                            .put(
                                "tool_calls",
                                JSONArray()
                                    .put(JSONObject().put("id", "tc_1").put("type", "function").put("function", JSONObject().put("name", "sh").put("arguments", tc1.argumentsJson)))
                                    .put(JSONObject().put("id", "tc_2").put("type", "function").put("function", JSONObject().put("name", "sh").put("arguments", tc2.argumentsJson)))
                            )
                        return ProviderClient.ChatResponse(null, listOf(tc1, tc2), raw, ProviderClient.Usage(50, 20, 70, 0.0))
                    }
                    // Verify that tc_2 was repaired before turn 2 hit the API
                    for (i in 0 until messages.length()) {
                        val m = messages.optJSONObject(i) ?: continue
                        if (m.optString("role") == "tool" && m.optString("tool_call_id") == "tc_2") {
                            secondTurnSawRepairedToolReply = true
                        }
                    }
                    return toolResp("tc_done", "done", JSONObject().put("title", "Recovered").put("body", "Clean"))
                }
                override fun cancelActive() {}
            }

            session = AgentSession(
                driver = driver,
                memory = memory,
                sandbox = sandbox,
                llm = llm,
                configProvider = { ProviderClient.RequestConfig("opencode-go", "k", "deepseek-v4.1-flash", "s") },
                historyFile = historyFile,
            )
            val r1 = session.runTurn("Run two tools")
            assertEquals(AgentSession.TurnResult.Outcome.STOPPED, r1.outcome)

            val r2 = session.runTurn("Continue cleanly")
            assertEquals(AgentSession.TurnResult.Outcome.DONE, r2.outcome)
            assertTrue("Missing tool_call_id tc_2 must be repaired before next turn", secondTurnSawRepairedToolReply)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun planEditMemorySearchAndCallbacksWorkEndToEnd() {
        val dir = Files.createTempDirectory("aato-plan-edit-test")
        try {
            val driver = FakeDriver()
            val memory = MemoryStore(dir)
            val sandbox = object : SandboxExecutor {
                override fun exec(command: String) = SandboxExecutor.ExecResult(
                    stdout = "Screenshot captured (540x1200, saved to /tmp/snap1.jpg). Image attached below.\n",
                    screenshot = SurfaceDriver.ScreenshotData("image/jpeg", "AAAA", 540, 1200, savedPath = "/tmp/snap1.jpg"),
                )
            }

            var callNum = 0
            var sawSearchHit = false
            val llm = object : LlmBackend {
                override fun chatStream(
                    config: ProviderClient.RequestConfig,
                    messages: JSONArray,
                    tools: JSONArray,
                    onDelta: (StreamDelta) -> Unit,
                ): ProviderClient.ChatResponse {
                    callNum++
                    onDelta(StreamDelta.Thinking("step-$callNum "))
                    onDelta(StreamDelta.Text("ok-$callNum"))
                    if (messages.toString().contains("/memory/notes/trip.md:2: Hotel: Park Hyatt")) {
                        sawSearchHit = true
                    }
                    return when (callNum) {
                        1 -> toolResp(
                            "p1",
                            "plan",
                            JSONObject().put(
                                "items",
                                JSONArray()
                                    .put(JSONObject().put("id", "1").put("title", "Log trip").put("status", "in_progress"))
                                    .put(JSONObject().put("id", "2").put("title", "Verify hotel").put("status", "pending"))
                            )
                        )
                        2 -> toolResp(
                            "w1",
                            "write",
                            JSONObject().put("path", "/memory/notes/trip.md").put("content", "# Trip\nHotel: Draft\n")
                        )
                        3 -> toolResp(
                            "e1",
                            "edit",
                            JSONObject()
                                .put("path", "/memory/notes/trip.md")
                                .put("old_text", "Hotel: Draft")
                                .put("new_text", "Hotel: Park Hyatt")
                        )
                        4 -> toolResp(
                            "ms1",
                            "memory_search",
                            JSONObject().put("query", "park hyatt").put("path_prefix", "notes/")
                        )
                        5 -> toolResp(
                            "sh1",
                            "sh",
                            JSONObject().put("status", "Capturing receipt").put("command", "phone screenshot")
                        )
                        6 -> toolResp(
                            "p2",
                            "plan",
                            JSONObject().put(
                                "items",
                                JSONArray()
                                    .put(JSONObject().put("id", "1").put("title", "Log trip").put("status", "completed"))
                                    .put(JSONObject().put("id", "2").put("title", "Verify hotel").put("status", "completed"))
                            )
                        )
                        else -> toolResp("d1", "done", JSONObject().put("title", "Trip saved").put("body", "Park Hyatt recorded"))
                    }
                }
                override fun cancelActive() {}
            }

            val plans = mutableListOf<AgentSession.PlanState>()
            val artifacts = mutableListOf<AgentSession.Artifact>()
            val stepMetrics = mutableListOf<Pair<Int, ProviderClient.Usage>>()
            val thinkingBuf = StringBuilder()
            val textBuf = StringBuilder()

            val session = AgentSession(
                driver = driver,
                memory = memory,
                sandbox = sandbox,
                llm = llm,
                configProvider = { ProviderClient.RequestConfig("opencode-go", "k", "deepseek-v4.1-flash", "s") },
            )
            val res = session.runTurn(
                "Record my trip",
                listener = object : AgentSession.Listener {
                    override fun onPlanUpdated(plan: AgentSession.PlanState) { plans.add(plan) }
                    override fun onArtifact(artifact: AgentSession.Artifact) { artifacts.add(artifact) }
                    override fun onStepMetrics(step: Int, usage: ProviderClient.Usage) { stepMetrics.add(step to usage) }
                    override fun onThinkingDelta(delta: String) { thinkingBuf.append(delta) }
                    override fun onTextDelta(delta: String) { textBuf.append(delta) }
                },
            )

            assertEquals(AgentSession.TurnResult.Outcome.DONE, res.outcome)
            assertEquals(2, plans.size)
            assertEquals("0/2 · Log trip", plans[0].progressLabel())
            assertEquals("2/2 done", plans[1].progressLabel())
            assertEquals(2, plans[1].completedCount)
            assertNotNull(session.currentPlan)
            assertEquals(1, artifacts.size)
            assertEquals("/tmp/snap1.jpg", artifacts[0].path)
            assertEquals(7, stepMetrics.size)
            assertTrue(thinkingBuf.toString().contains("step-1"))
            assertTrue(textBuf.toString().contains("ok-1"))
            assertTrue("memory_search must return matched line to LLM", sawSearchHit)
            assertTrue(memory.readText("notes/trip.md").contains("Hotel: Park Hyatt"))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun malformedToolJsonTriggersSelfCorrectionErrorInsteadOfSilentExecution() {
        val dir = Files.createTempDirectory("aato-malformed-json-test")
        try {
            val driver = FakeDriver()
            val memory = MemoryStore(dir)
            var sandboxExecuted = false
            val sandbox = object : SandboxExecutor {
                override fun exec(command: String): SandboxExecutor.ExecResult {
                    sandboxExecuted = true
                    return SandboxExecutor.ExecResult("ran: $command\n")
                }
            }

            var callNum = 0
            var sawJsonError = false
            var sawMissingCommandError = false
            val llm = object : LlmBackend {
                override fun chat(config: ProviderClient.RequestConfig, messages: JSONArray, tools: JSONArray): ProviderClient.ChatResponse {
                    callNum++
                    val dump = messages.toString()
                    if (dump.contains("ERROR: Invalid JSON arguments for tool 'sh'")) sawJsonError = true
                    if (dump.contains("ERROR: Missing required field 'command' for tool 'sh'")) sawMissingCommandError = true

                    return when (callNum) {
                        1 -> {
                            val broken = "{not valid json"
                            val tc = ProviderClient.ToolCall("bad_1", "sh", broken)
                            val raw = JSONObject()
                                .put("role", "assistant")
                                .put("content", JSONObject.NULL)
                                .put(
                                    "tool_calls",
                                    JSONArray().put(
                                        JSONObject().put("id", "bad_1").put("type", "function")
                                            .put("function", JSONObject().put("name", "sh").put("arguments", broken))
                                    )
                                )
                            ProviderClient.ChatResponse(null, listOf(tc), raw, ProviderClient.Usage(10, 5, 15, 0.0))
                        }
                        2 -> toolResp("empty_cmd", "sh", JSONObject().put("status", "Oops"))
                        else -> toolResp("ok_done", "done", JSONObject().put("title", "Fixed").put("body", "Self-corrected"))
                    }
                }
                override fun cancelActive() {}
            }

            val session = AgentSession(
                driver = driver,
                memory = memory,
                sandbox = sandbox,
                llm = llm,
                configProvider = { ProviderClient.RequestConfig("opencode-go", "k", "deepseek-v4.1-flash", "s") },
            )
            val res = session.runTurn("Test strict validation")
            assertEquals(AgentSession.TurnResult.Outcome.DONE, res.outcome)
            assertTrue("Malformed JSON must NOT execute sandbox", !sandboxExecuted)
            assertTrue("Malformed JSON must feed error back to LLM", sawJsonError)
            assertTrue("Missing command field must feed error back to LLM", sawMissingCommandError)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun stagnantScreenDetectionIgnoresVaryingElapsedMsAndClockDigits() {
        val dir = Files.createTempDirectory("aato-stagnant-ms-test")
        try {
            val driver = FakeDriver()
            val memory = MemoryStore(dir)
            var snapCount = 0
            val sandbox = object : SandboxExecutor {
                override fun exec(command: String): SandboxExecutor.ExecResult {
                    snapCount++
                    val elapsed = 10.0 + snapCount * 3.7
                    val clock = "10:2$snapCount"
                    val snap = SurfaceDriver.Snapshot(
                        state = driver.getState(),
                        elements = listOf(
                            SurfaceDriver.ElementInfo("@e1", "android.widget.TextView", clock, bounds = SurfaceDriver.Bounds(10, 10, 100, 40)),
                            SurfaceDriver.ElementInfo("@e2", "android.widget.Button", "Add expense", bounds = SurfaceDriver.Bounds(0, 200, 300, 280), clickable = true),
                        ),
                        elapsedMs = elapsed,
                        rawNodeCount = 8,
                    )
                    return SandboxExecutor.ExecResult(snap.toCompactText() + "\n")
                }
            }

            // Also verify Snapshot.structuralFingerprint() directly
            val sA = SurfaceDriver.Snapshot(
                state = driver.getState(),
                elements = listOf(
                    SurfaceDriver.ElementInfo("@e1", "android.widget.TextView", "9:41", bounds = SurfaceDriver.Bounds(10, 10, 100, 40)),
                    SurfaceDriver.ElementInfo("@e2", "android.widget.Button", "Save", bounds = SurfaceDriver.Bounds(100, 200, 300, 260)),
                ),
                elapsedMs = 12.1,
                rawNodeCount = 10,
            )
            val sB = sA.copy(
                elapsedMs = 47.9,
                elements = listOf(
                    SurfaceDriver.ElementInfo("@e1", "android.widget.TextView", "9:42", bounds = SurfaceDriver.Bounds(10, 10, 100, 40)),
                    SurfaceDriver.ElementInfo("@e2", "android.widget.Button", "Save", bounds = SurfaceDriver.Bounds(100, 200, 300, 260)),
                ),
            )
            assertEquals(sA.structuralFingerprint(), sB.structuralFingerprint())

            var callNum = 0
            var sawStagnantHint = false
            val llm = object : LlmBackend {
                override fun chat(config: ProviderClient.RequestConfig, messages: JSONArray, tools: JSONArray): ProviderClient.ChatResponse {
                    callNum++
                    if (messages.toString().contains("Screen snapshot was identical")) sawStagnantHint = true
                    return if (callNum <= 3) {
                        toolResp("snap_$callNum", "sh", JSONObject().put("status", "Check screen $callNum").put("command", "phone snap"))
                    } else {
                        toolResp("done_1", "done", JSONObject().put("title", "Stopped").put("body", "Switched strategy"))
                    }
                }
                override fun cancelActive() {}
            }

            val session = AgentSession(
                driver = driver,
                memory = memory,
                sandbox = sandbox,
                llm = llm,
                configProvider = { ProviderClient.RequestConfig("opencode-go", "k", "deepseek-v4.1-flash", "s") },
            )
            val res = session.runTurn("Tap Add expense")
            assertEquals(AgentSession.TurnResult.Outcome.DONE, res.outcome)
            assertTrue("Varying elapsedMs and clock digits must still trigger stagnant-screen hint", sawStagnantHint)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun autoInjectsMatchingSkillAndKeepsSystemPromptStaticAcrossTurns() {
        val dir = Files.createTempDirectory("aato-autoskill-test")
        try {
            val driver = FakeDriver()
            val memory = MemoryStore(dir)
            memory.writeText("skills/splitwise.md", "# Splitwise Playbook\nAlways tap the green + button and verify currency.\n")
            val sandbox = object : SandboxExecutor {
                override fun exec(command: String) = SandboxExecutor.ExecResult("ok\n")
            }

            val seenSystemPrompts = mutableListOf<String>()
            var sawAutoSkill = false
            val llm = object : LlmBackend {
                override fun chat(config: ProviderClient.RequestConfig, messages: JSONArray, tools: JSONArray): ProviderClient.ChatResponse {
                    seenSystemPrompts.add(messages.getJSONObject(0).getString("content"))
                    val lastUser = (messages.length() - 1 downTo 0)
                        .map { messages.getJSONObject(it) }
                        .first { it.optString("role") == "user" }
                        .optString("content", "")
                    if (lastUser.contains("[Auto-loaded skill: /memory/skills/splitwise.md]") &&
                        lastUser.contains("Always tap the green + button")
                    ) {
                        sawAutoSkill = true
                    }
                    return toolResp("d", "done", JSONObject().put("title", "Ok").put("body", "Done"))
                }
                override fun cancelActive() {}
            }

            val session = AgentSession(
                driver = driver,
                memory = memory,
                sandbox = sandbox,
                llm = llm,
                configProvider = { ProviderClient.RequestConfig("opencode-go", "k", "deepseek-v4.1-flash", "s") },
            )
            session.runTurn("Add a dinner expense")
            // Mutate memory between turns and verify messages[0] stays byte-for-byte static for prompt caching
            memory.writeText("notes/new_note.md", "# Fresh Note\nHello\n")
            session.runTurn("Check total")

            assertTrue("Matching skill must be auto-injected into user turn", sawAutoSkill)
            assertEquals(2, seenSystemPrompts.size)
            assertEquals("System prompt in messages[0] must remain static across turns", seenSystemPrompts[0], seenSystemPrompts[1])
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun retriesOnceWithForcedCompactionOnHttp400ContextOverflow() {
        val dir = Files.createTempDirectory("aato-compact-retry-test")
        try {
            val driver = FakeDriver()
            val memory = MemoryStore(dir)
            val sandbox = object : SandboxExecutor {
                override fun exec(command: String) = SandboxExecutor.ExecResult("step output ok\n")
            }

            var stepCalls = 0
            var threwOverflow = false
            var sawCompactedAfterOverflow = false
            val llm = object : LlmBackend {
                override fun chat(config: ProviderClient.RequestConfig, messages: JSONArray, tools: JSONArray): ProviderClient.ChatResponse {
                    // Compaction call passes empty tools
                    if (tools.length() == 0) {
                        return ProviderClient.ChatResponse(
                            content = "Goal: finish task. Completed earlier sh steps. Next: finish cleanly.",
                            toolCalls = emptyList(),
                            rawAssistantMessage = JSONObject().put("role", "assistant").put("content", "Summary"),
                            usage = ProviderClient.Usage(20, 10, 30, 0.0),
                        )
                    }
                    stepCalls++
                    if (stepCalls <= 4) {
                        return toolResp("s_$stepCalls", "sh", JSONObject().put("status", "Step $stepCalls").put("command", "echo $stepCalls"))
                    }
                    if (!threwOverflow) {
                        threwOverflow = true
                        throw IOException("HTTP 400: maximum context length exceeded (too many tokens)")
                    }
                    if (messages.toString().contains("[Compacted earlier conversation")) {
                        sawCompactedAfterOverflow = true
                    }
                    return toolResp("done_after_compact", "done", JSONObject().put("title", "Recovered").put("body", "Compacted & finished"))
                }
                override fun cancelActive() {}
            }

            val session = AgentSession(
                driver = driver,
                memory = memory,
                sandbox = sandbox,
                llm = llm,
                configProvider = { ProviderClient.RequestConfig("opencode-go", "k", "deepseek-v4.1-flash", "s") },
            )
            val res = session.runTurn("Run long workflow")
            assertEquals(AgentSession.TurnResult.Outcome.DONE, res.outcome)
            assertTrue("HTTP 400 context overflow must trigger forced compaction and retry", sawCompactedAfterOverflow)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun steerInterruptsInFlightLlmCallAndPivotsImmediately() {
        val dir = Files.createTempDirectory("aato-skydive-steer-test")
        try {
            val driver = FakeDriver()
            val memory = MemoryStore(dir)
            val sandbox = object : SandboxExecutor {
                override fun exec(command: String) = SandboxExecutor.ExecResult("ok\n")
            }

            val firstCallStarted = java.util.concurrent.CountDownLatch(1)
            val firstCallCancelled = java.util.concurrent.CountDownLatch(1)
            var callCount = 0
            var sawSteerInSecondCall = false

            val llm = object : LlmBackend {
                override fun chat(config: ProviderClient.RequestConfig, messages: JSONArray, tools: JSONArray): ProviderClient.ChatResponse {
                    callCount++
                    if (callCount == 1) {
                        firstCallStarted.countDown()
                        val gotCancel = firstCallCancelled.await(2, java.util.concurrent.TimeUnit.SECONDS)
                        assertTrue("steer() must invoke llm.cancelActive() while in-flight", gotCancel)
                        throw IOException("Canceled")
                    }
                    sawSteerInSecondCall = messages.toString().contains("Actually open Spotify instead")
                    return toolResp(
                        "done_pivot",
                        "done",
                        JSONObject().put("title", "Pivoted").put("body", "Opened Spotify"),
                    )
                }

                override fun cancelActive() {
                    firstCallCancelled.countDown()
                }
            }

            val session = AgentSession(
                driver = driver,
                memory = memory,
                sandbox = sandbox,
                llm = llm,
                configProvider = { ProviderClient.RequestConfig("opencode-go", "k", "deepseek-v4.1-flash", "s") },
            )

            val steerThread = Thread {
                assertTrue(firstCallStarted.await(2, java.util.concurrent.TimeUnit.SECONDS))
                session.steer("Actually open Spotify instead")
            }
            steerThread.start()

            val res = session.runTurn("Open YouTube")
            steerThread.join(2_000)

            assertEquals(AgentSession.TurnResult.Outcome.DONE, res.outcome)
            assertEquals("Opened Spotify", res.done?.body)
            assertTrue("Second LLM call must include the spoken steering redirect", sawSteerInSecondCall)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    private fun toolResp(id: String, name: String, args: JSONObject): ProviderClient.ChatResponse {
        val tc = ProviderClient.ToolCall(id, name, args.toString())
        val raw = JSONObject()
            .put("role", "assistant")
            .put("content", JSONObject.NULL)
            .put(
                "tool_calls",
                JSONArray().put(
                    JSONObject()
                        .put("id", id)
                        .put("type", "function")
                        .put("function", JSONObject().put("name", name).put("arguments", args.toString()))
                )
            )
        return ProviderClient.ChatResponse(null, listOf(tc), raw, ProviderClient.Usage(100, 20, 120, 0.0001))
    }
}
