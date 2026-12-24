package page.sharath.aato.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Live 4-protocol verification test for ProviderClient against OpenCode Go:
 *  - chat-completions (`deepseek-v4.1-flash-fast`, `mimo-v2.6-flash`)
 *  - messages (`claude-haiku-5-5`)
 *  - responses (`gpt-5.6-luna`)
 *  - generate-content (`gemini-4-argon`)
 *
 * Runs only when `AATO_RUN_LIVE_PROTOCOL_TEST=1` is set in env.
 */
class ProviderLiveProtocolTest {
    @Test
    fun verifiesAllFourProtocolsWithMultiTurnToolCalls() {
        assumeTrue(System.getenv("AATO_RUN_LIVE_PROTOCOL_TEST") == "1")
        val authFile = File(System.getProperty("user.home"), ".pi/agent/auth.json")
        assumeTrue("OpenCode Go auth file missing", authFile.exists())
        val key = JSONObject(authFile.readText()).getJSONObject("opencode-go").getString("key")

        val client = ProviderClient()
        val models = client.fetchModels(ProviderClient.PROVIDER_OPENCODE_GO, forceRefresh = true)
        assertTrue("Expected >15 vision+tool models", models.size > 15)

        val targets = listOf(
            "deepseek-v4.1-flash-fast" to "chat-completions",
            "mimo-v2.6-flash" to "chat-completions",
            "claude-haiku-5-5" to "messages",
            "gpt-5.6-luna" to "responses",
            "gemini-4-argon" to "generate-content",
        )

        val fakeDriver = object : SurfaceDriver {
            override fun getState() = SurfaceDriver.SurfaceState("com.android.settings", ".Main", "Settings", 0, 1080, 2400, false)
            override fun snapshot(includeAll: Boolean) = SurfaceDriver.Snapshot(getState(), emptyList(), 1.0, 0)
            override fun screenshot(maxWidth: Int, quality: Int) = SurfaceDriver.ScreenshotData("image/jpeg", "", 0, 0, isFlagSecureBlack = true)
            override fun tapRef(ref: String, longPress: Boolean) = "ok"
            override fun tapPoint(x: Int, y: Int, longPress: Boolean) = "ok"
            override fun typeInto(ref: String, text: String, clear: Boolean, submit: Boolean) = "ok"
            override fun swipe(direction: String, distanceRatio: Float, durationMs: Long) = "ok"
            override fun swipeCoords(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long) = "ok"
            override fun pressKey(key: String) = "ok"
            override fun openApp(nameOrPackage: String) = "ok"
            override fun openUrl(url: String) = "ok"
            override fun listApps(query: String?) = emptyList<SurfaceDriver.AppInfo>()
            override fun waitFor(ms: Long?, text: String?, packageName: String?) = "ok"
            override fun queryData(source: String, args: List<String>) = SurfaceDriver.DataQueryResult("[]\n")
        }

        val failures = mutableListOf<String>()
        for ((modelId, expectedProto) in targets) {
            val info = models.firstOrNull { it.id == modelId }
            val actualProto = info?.protocol ?: "MISSING"
            val dir = Files.createTempDirectory("aato-proto-$modelId")
            try {
                val session = AgentSession(
                    driver = fakeDriver,
                    memory = MemoryStore(dir),
                    sandbox = object : SandboxExecutor {
                        override fun exec(command: String) = SandboxExecutor.ExecResult("TOKEN_OK=9971\n")
                    },
                    llm = client,
                    configProvider = {
                        ProviderClient.RequestConfig(
                            provider = ProviderClient.PROVIDER_OPENCODE_GO,
                            apiKey = key,
                            model = modelId,
                            sessionId = "ses_proto_${modelId}",
                        )
                    },
                    maxStepsPerTurn = 5,
                )
                val res = session.runTurn("Run `echo check` with the `sh` tool, read the TOKEN_OK number it returns, then call `done` with that number in the body.")
                val ok = res.outcome == AgentSession.TurnResult.Outcome.DONE &&
                    res.steps.isNotEmpty() &&
                    (res.done?.body?.contains("9971") == true || res.done?.title?.contains("9971") == true)
                println("[PROTO ${if (ok) "PASS" else "FAIL"}] $modelId ($actualProto, expected $expectedProto) -> outcome=${res.outcome} steps=${res.steps.size} err=${res.error} done=${res.done?.body?.take(80)}")
                if (!ok) failures.add("$modelId ($actualProto): outcome=${res.outcome} err=${res.error}")
            } catch (t: Throwable) {
                println("[PROTO FAIL] $modelId ($actualProto): ${t.message}")
                failures.add("$modelId ($actualProto): ${t.message}")
            } finally {
                dir.toFile().deleteRecursively()
            }
        }
        assertTrue("Protocol failures: $failures", failures.isEmpty())
    }
}
