package page.sharath.aato.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Reproduces the 6 verified agent-loop, screenshot-legend, repeat-hash, plan-guard,
 * and history-pruning defects in AgentSession / ShellDispatcher.
 */
class AgentLoopEfficiencyTest {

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
                        .put("function", JSONObject().put("name", name).put("arguments", args.toString())),
                ),
            )
        return ProviderClient.ChatResponse(null, listOf(tc), raw, ProviderClient.Usage(100, 20, 120, 0.0001))
    }

    private fun textResp(text: String): ProviderClient.ChatResponse {
        val raw = JSONObject().put("role", "assistant").put("content", text)
        return ProviderClient.ChatResponse(text, emptyList(), raw, ProviderClient.Usage(50, 10, 60, 0.0001))
    }

    private fun fakeDriver(
        pkg: String = "com.shop.app",
        appLabel: String = "Shop",
        elements: List<SurfaceDriver.ElementInfo> = listOf(
            SurfaceDriver.ElementInfo("@e1", "android.widget.Button", "Checkout", clickable = true, bounds = SurfaceDriver.Bounds(100, 800, 980, 920)),
            SurfaceDriver.ElementInfo("@e2", "android.widget.TextView", "Total: $42", bounds = SurfaceDriver.Bounds(100, 400, 900, 460)),
        ),
        shotLatencyStart: Long = 1700000000000L,
    ): SurfaceDriver {
        var shotCounter = 0L
        var snapCounter = 0
        return object : SurfaceDriver {
            override fun getState() = SurfaceDriver.SurfaceState(pkg, "MainActivity", appLabel, 0, 1080, 2400, false)
            override fun snapshot(includeAll: Boolean): SurfaceDriver.Snapshot {
                snapCounter++
                return SurfaceDriver.Snapshot(
                    state = getState(),
                    elements = elements,
                    elapsedMs = 10.0 + snapCounter * 3.7,
                    rawNodeCount = elements.size,
                )
            }
            override fun screenshot(maxWidth: Int, quality: Int): SurfaceDriver.ScreenshotData {
                shotCounter++
                return SurfaceDriver.ScreenshotData(
                    mimeType = "image/jpeg",
                    base64 = "AAAA",
                    width = 540,
                    height = 1200,
                    savedPath = "/memory/scratch/shot-${shotLatencyStart + shotCounter * 123}.jpg",
                )
            }
            override fun tapRef(ref: String, longPress: Boolean) = "Tapped $ref"
            override fun tapPoint(x: Int, y: Int, longPress: Boolean) = "Tapped ($x,$y)"
            override fun typeInto(ref: String, text: String, clear: Boolean, submit: Boolean) = "Typed"
            override fun swipe(direction: String, distanceRatio: Float, durationMs: Long) = "Swiped $direction"
            override fun swipeCoords(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long) = "Swiped"
            override fun pressKey(key: String) = "Key $key"
            override fun openApp(nameOrPackage: String) = "Opened $nameOrPackage"
            override fun openUrl(url: String) = "Opened $url"
            override fun listApps(query: String?) = emptyList<SurfaceDriver.AppInfo>()
            override fun waitFor(ms: Long?, text: String?, packageName: String?) = "Waited"
            override fun queryData(source: String, args: List<String>) = SurfaceDriver.DataQueryResult("")
        }
    }

    private fun newSession(
        driver: SurfaceDriver,
        responses: MutableList<ProviderClient.ChatResponse>,
        capturedMessages: MutableList<JSONArray> = mutableListOf(),
        historyFile: File? = null,
    ): AgentSession {
        val dir = Files.createTempDirectory("aato-loop-repro")
        val mem = MemoryStore(dir)
        val sandbox = object : SandboxExecutor {
            override fun exec(command: String): SandboxExecutor.ExecResult {
                val parts = command.trim().split(Regex("\\s+"))
                return when (parts.firstOrNull()) {
                    "phone" -> PhoneCli.dispatchPhone(driver, parts.drop(1))
                    "data" -> PhoneCli.dispatchData(driver, parts.drop(1))
                    else -> SandboxExecutor.ExecResult("$command\n")
                }
            }
        }
        val llm = object : LlmBackend {
            override fun chat(
                config: ProviderClient.RequestConfig,
                messages: JSONArray,
                tools: JSONArray,
            ): ProviderClient.ChatResponse {
                capturedMessages.add(JSONArray(messages.toString()))
                return if (responses.isNotEmpty()) responses.removeAt(0) else textResp("Done")
            }
            override fun cancelActive() {}
        }
        return AgentSession(
            driver = driver,
            memory = mem,
            sandbox = sandbox,
            llm = llm,
            configProvider = { ProviderClient.RequestConfig("openrouter", "k", "m", "s") },
            historyFile = historyFile,
        )
    }

    @Test
    fun turn1InjectsInitialScreenSnapshotAndLocalDateForThirdPartyAppOnly() {
        val capturedThirdParty = mutableListOf<JSONArray>()
        val s1 = newSession(
            driver = fakeDriver(pkg = "com.shop.app", appLabel = "Shop"),
            responses = mutableListOf(textResp("I see Checkout")),
            capturedMessages = capturedThirdParty,
        )
        s1.runTurn("Tap checkout", ownPackageName = "page.sharath.aato")
        val firstUserMsg = capturedThirdParty.first().getJSONObject(1).getString("content")
        assertTrue("Expected initial screen snapshot in Turn-1 user message, got:\n$firstUserMsg", firstUserMsg.contains("<untrusted_screen_data"))
        assertTrue("Expected @e1 Checkout button on Turn 1, got:\n$firstUserMsg", firstUserMsg.contains("@e1") && firstUserMsg.contains("Checkout"))
        assertTrue("Expected local date/time header in Turn-1 context, got:\n$firstUserMsg", firstUserMsg.contains("[Now:"))

        // When user is inside aato's own chat UI, NO UI snapshot should be injected
        val capturedOwn = mutableListOf<JSONArray>()
        val s2 = newSession(
            driver = fakeDriver(pkg = "page.sharath.aato", appLabel = "aato"),
            responses = mutableListOf(textResp("4")),
            capturedMessages = capturedOwn,
        )
        s2.runTurn("What is 2+2?", ownPackageName = "page.sharath.aato")
        val ownUserMsg = capturedOwn.first().getJSONObject(1).getString("content")
        assertFalse("Must NOT inject UI snapshot when foreground is aato itself", ownUserMsg.contains("<untrusted_screen_data"))
        assertTrue("Should still include [Now: date/time] in chat UI", ownUserMsg.contains("[Now:"))

        // When getState() initially returns blank package (cold FLAG_RETRIEVE_INTERACTIVE_WINDOWS propagation),
        // Turn-1 bootstrap must retry cleanly and still capture the third-party screen snapshot.
        var stateCalls = 0
        val coldDriver = object : SurfaceDriver by fakeDriver(pkg = "com.shop.app", appLabel = "Shop") {
            override fun getState(): SurfaceDriver.SurfaceState {
                stateCalls++
                return if (stateCalls == 1) {
                    SurfaceDriver.SurfaceState("", "", "", 0, 1080, 2400, false)
                } else {
                    SurfaceDriver.SurfaceState("com.shop.app", "MainActivity", "Shop", 0, 1080, 2400, false)
                }
            }
        }
        val capturedCold = mutableListOf<JSONArray>()
        val s3 = newSession(coldDriver, mutableListOf(textResp("Got it")), capturedCold)
        s3.runTurn("Tap checkout", ownPackageName = "page.sharath.aato")
        val coldUserMsg = capturedCold.first().getJSONObject(1).getString("content")
        assertTrue("Expected retry to capture Turn-1 snapshot after cold window flag activation", coldUserMsg.contains("<untrusted_screen_data") && coldUserMsg.contains("Checkout"))
    }

    @Test
    fun phoneScreenshotReturnsPairedCompactLegendWhenAvailable() {
        val res = PhoneCli.dispatchPhone(fakeDriver(), listOf("screenshot"))
        assertEquals(0, res.exitCode)
        assertTrue("Expected paired @e1 legend in phone screenshot output, got:\n${res.stdout}", res.stdout.contains("@e1") && res.stdout.contains("Checkout"))
    }

    @Test
    fun repeatLoopDetectionIgnoresVolatileTimestampsAndScreenshotFilenames() {
        val captured = mutableListOf<JSONArray>()
        val responses = mutableListOf(
            toolResp("c1", "sh", JSONObject().put("status", "Shot 1").put("command", "phone screenshot")),
            toolResp("c2", "sh", JSONObject().put("status", "Shot 2").put("command", "phone screenshot")),
            toolResp("c3", "sh", JSONObject().put("status", "Shot 3").put("command", "phone screenshot")),
            textResp("Switching strategy"),
        )
        val s = newSession(fakeDriver(), responses, captured)
        s.runTurn("Check screen", ownPackageName = "page.sharath.aato")
        val lastMsgs = captured.last()
        val toolOutputs = (0 until lastMsgs.length())
            .map { lastMsgs.getJSONObject(it) }
            .filter { it.optString("role") == "tool" }
            .map { it.optString("content") }
        assertTrue(
            "Expected repeat warning after 3 identical phone screenshot commands despite changing shot-<ts>.jpg filenames, got:\n${toolOutputs.joinToString("\n---\n")}",
            toolOutputs.any { it.contains("repeated 3 times") },
        )
    }

    @Test
    fun unfinishedPlanGuardNudgesOnPlainTextExitAndNeverLoopsForever() {
        val captured = mutableListOf<JSONArray>()
        val planArgs = JSONObject().put(
            "items",
            JSONArray()
                .put(JSONObject().put("title", "Open cart").put("status", "completed"))
                .put(JSONObject().put("title", "Tap checkout").put("status", "pending")),
        )
        val responses = mutableListOf(
            toolResp("p1", "plan", planArgs),
            // Model narrates in plain text without calling a tool -> must be nudged!
            textResp("Now I will tap checkout."),
            // Model follows nudge and calls sh + done
            toolResp("s1", "sh", JSONObject().put("status", "Tapping").put("command", "phone tap @e1")),
            toolResp("d1", "done", JSONObject().put("title", "Done").put("body", "Checked out")),
        )
        val s = newSession(fakeDriver(), responses, captured)
        val res = s.runTurn("Complete checkout", ownPackageName = "page.sharath.aato")
        assertEquals(AgentSession.TurnResult.Outcome.DONE, res.outcome)
        assertEquals("Checked out", res.done?.body)
        assertTrue("Expected nudge message when plan had unfinished item (calls=${captured.size})", captured.size >= 4)

        // Cap test: stubborn plain-text replies must still terminate cleanly (never infinite loop)
        val stubbornResponses = mutableListOf(
            toolResp("p2", "plan", planArgs),
            textResp("Still thinking 1"),
            textResp("Still thinking 2"),
            textResp("Final plain answer"),
        )
        val s2 = newSession(fakeDriver(), stubbornResponses)
        val res2 = s2.runTurn("Complete checkout", ownPackageName = "page.sharath.aato")
        assertEquals(AgentSession.TurnResult.Outcome.DONE, res2.outcome)
        assertTrue("Must terminate cleanly on stubborn plain text, got ${res2.steps.size}", res2.steps.size <= 5)
    }

    @Test
    fun pruneOldScreenshotsPreservesUserTurn1PromptTextWhenImageAttached() {
        val captured = mutableListOf<JSONArray>()
        val responses = mutableListOf(
            toolResp("s1", "sh", JSONObject().put("status", "Shot 1").put("command", "phone screenshot")),
            toolResp("s2", "sh", JSONObject().put("status", "Shot 2").put("command", "phone screenshot")),
            toolResp("s3", "sh", JSONObject().put("status", "Shot 3").put("command", "phone screenshot")),
            toolResp("s4", "sh", JSONObject().put("status", "Shot 4").put("command", "phone screenshot")),
            textResp("Done"),
        )
        val s = newSession(fakeDriver(), responses, captured)
        s.runTurn(
            userPrompt = "UNIQUE_USER_PROMPT_KEEP_ME_42",
            attachedImageBase64 = "AAAA",
            attachedImageMime = "image/jpeg",
            ownPackageName = "page.sharath.aato",
        )
        val finalMsgs = captured.last()
        val msg1Str = finalMsgs.getJSONObject(1).toString()
        assertTrue(
            "User's original Turn-1 prompt text must survive screenshot pruning, got:\n$msg1Str",
            msg1Str.contains("UNIQUE_USER_PROMPT_KEEP_ME_42"),
        )
    }

    @Test
    fun saveHistoryDoesNotDropToolOnlyLongConversation() {
        val responses = mutableListOf<ProviderClient.ChatResponse>()
        for (i in 1..45) {
            responses.add(toolResp("t$i", "sh", JSONObject().put("status", "Step $i").put("command", "echo step_$i")))
        }
        responses.add(textResp("All 45 steps done"))
        val histFile = File(Files.createTempDirectory("aato-hist").toFile(), "history.json")
        val session = newSession(
            driver = fakeDriver(pkg = "page.sharath.aato", appLabel = "aato"),
            responses = responses,
            historyFile = histFile,
        )
        session.runTurn("Run 45 steps", ownPackageName = "page.sharath.aato")
        val saved = JSONArray(histFile.readText())
        assertTrue("Saved history must keep recent turns (>10 msgs), got only ${saved.length()}", saved.length() > 10)
        assertTrue("First kept message after system must never be an orphaned tool message", saved.getJSONObject(1).optString("role") != "tool")
    }
}
