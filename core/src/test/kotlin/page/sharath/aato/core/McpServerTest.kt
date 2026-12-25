package page.sharath.aato.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class McpServerTest {
    private lateinit var tempDir: Path
    private lateinit var memoryStore: MemoryStore
    private lateinit var driver: FakeDriver
    private lateinit var backend: FakeBackend
    private lateinit var server: McpServer
    private lateinit var token: String
    private var port: Int = -1

    private class FakeDriver : SurfaceDriver {
        val calls = CopyOnWriteArrayList<String>()
        var clipboard = "initial-clip"
        var screenshotBase64 = "/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDAA=="

        override fun getState() = SurfaceDriver.SurfaceState(
            packageName = "com.android.settings",
            activityName = ".Settings",
            appLabel = "Settings",
            displayId = 0,
            width = 1080,
            height = 2400,
            imeVisible = false,
        )

        override fun snapshot(includeAll: Boolean): SurfaceDriver.Snapshot {
            calls.add("snapshot:$includeAll")
            return SurfaceDriver.Snapshot(
                state = getState(),
                elements = listOf(
                    SurfaceDriver.ElementInfo(
                        ref = "@e1",
                        className = "android.widget.TextView",
                        text = "Network & internet",
                        contentDesc = "Wi-Fi",
                        viewId = "com.android.settings:id/network",
                        bounds = SurfaceDriver.Bounds(0, 100, 1080, 220),
                        clickable = true,
                    ),
                ),
                elapsedMs = 11.5,
                rawNodeCount = 8,
            )
        }

        override fun screenshot(maxWidth: Int, quality: Int): SurfaceDriver.ScreenshotData {
            calls.add("screenshot:$maxWidth:$quality")
            return SurfaceDriver.ScreenshotData(
                mimeType = "image/jpeg",
                base64 = screenshotBase64,
                width = maxWidth,
                height = 1200,
            )
        }

        override fun tapRef(ref: String, longPress: Boolean): String = "Tapped $ref"
        override fun tapPoint(x: Int, y: Int, longPress: Boolean): String = "Tapped ($x,$y)"
        override fun typeInto(ref: String, text: String, clear: Boolean, submit: Boolean): String = "Typed '$text' into $ref"
        override fun swipe(direction: String, distanceRatio: Float, durationMs: Long): String = "Swiped $direction"
        override fun swipeCoords(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): String = "Swiped coords"
        override fun pressKey(key: String): String = "Pressed $key"
        override fun openApp(nameOrPackage: String): String = "Opened $nameOrPackage"
        override fun openUrl(url: String): String = "Opened URL $url"
        override fun listApps(query: String?): List<SurfaceDriver.AppInfo> = emptyList()
        override fun waitFor(ms: Long?, text: String?, packageName: String?): String = "Waited"
        override fun queryData(source: String, args: List<String>): SurfaceDriver.DataQueryResult = SurfaceDriver.DataQueryResult("[]")
        override fun readClipboard(): String = clipboard
        override fun writeClipboard(text: String): String {
            clipboard = text
            return "Clipboard set"
        }
        override fun getDeviceInfo(): String = """{"battery":91,"model":"Pixel 9"}"""
    }

    private class FakeBackend(
        private val driverRef: FakeDriver,
        private val mem: MemoryStore,
    ) : McpBackend {
        val shellCalls = CopyOnWriteArrayList<String>()
        val askCalls = CopyOnWriteArrayList<String>()
        var driverEnabled = true
        var customShellHandler: ((String) -> ShellResult)? = null

        override fun surfaceDriver(): SurfaceDriver? = if (driverEnabled) driverRef else null

        override fun runShell(command: String): ShellResult {
            shellCalls.add(command)
            customShellHandler?.let { return it(command) }
            if (command.startsWith("phone screenshot")) {
                val shot = driverRef.screenshot(540, 75)
                return ShellResult(
                    exitCode = 0,
                    output = "Screenshot captured (${shot.width}x${shot.height}).\n",
                    screenshot = shot,
                )
            }
            if (command.startsWith("phone snap")) {
                return ShellResult(exitCode = 0, output = driverRef.snapshot(false).toCompactText())
            }
            if (command.startsWith("fail_cmd")) {
                return ShellResult(exitCode = 2, output = "boom")
            }
            return ShellResult(exitCode = 0, output = "ran:$command\n")
        }

        override fun queryData(kind: String, args: JSONObject): String = "[]"

        override fun memory(): MemoryStore = mem

        override fun askUser(
            mode: String,
            title: String,
            body: String,
            choices: List<String>,
            timeoutMs: Long,
        ): String {
            askCalls.add("$mode|$title|$body|${choices.joinToString(",")}")
            return "User selected: ${choices.firstOrNull() ?: "Continue"}"
        }
    }

    private fun freePort(): Int = ServerSocket(0).use { it.localPort }

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("aato-mcp-cli-test")
        memoryStore = MemoryStore(tempDir)
        driver = FakeDriver()
        backend = FakeBackend(driver, memoryStore)
        token = McpServer.generateToken()
        port = freePort()
        server = McpServer(
            initialConfig = McpConfig(
                port = port,
                token = token,
                allowScreenControl = true,
                allowDataConnectors = true,
                allowShellAndMemory = true,
                version = "1.7.0",
            ),
            backend = backend,
        )
        server.start()
    }

    @After
    fun tearDown() {
        server.stop()
        tempDir.toFile().deleteRecursively()
    }

    private fun postRpc(
        body: JSONObject,
        authToken: String? = token,
        query: String = "",
    ): Pair<Int, String> {
        val url = URI("http://127.0.0.1:$port/mcp$query").toURL()
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 4000
            readTimeout = 4000
            setRequestProperty("Content-Type", "application/json")
            if (authToken != null) {
                setRequestProperty("Authorization", "Bearer $authToken")
            }
        }
        conn.outputStream.use { it.write(body.toString().toByteArray(StandardCharsets.UTF_8)) }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.readBytes()?.toString(StandardCharsets.UTF_8).orEmpty()
        conn.disconnect()
        return code to text
    }

    private fun callCli(id: Int, command: String): JSONObject {
        val req = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", id)
            .put("method", "tools/call")
            .put(
                "params",
                JSONObject()
                    .put("name", McpServer.CLI_TOOL_NAME)
                    .put("arguments", JSONObject().put("command", command)),
            )
        val (code, text) = postRpc(req)
        assertEquals(200, code)
        return JSONObject(text)
    }

    @Test
    fun exposesSingleCliToolAndHealthReportsOneTool() {
        val healthConn = URI("http://127.0.0.1:$port/health").toURL().openConnection() as HttpURLConnection
        assertEquals(200, healthConn.responseCode)
        val health = JSONObject(healthConn.inputStream.readBytes().toString(StandardCharsets.UTF_8))
        assertTrue(health.getBoolean("ok"))
        assertEquals(1, health.getInt("tools"))
        healthConn.disconnect()

        val (initCode, initBody) = postRpc(JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", "initialize"))
        assertEquals(200, initCode)
        val initResult = JSONObject(initBody).getJSONObject("result")
        assertEquals(McpServer.PROTOCOL_VERSION, initResult.getString("protocolVersion"))
        assertEquals("aato", initResult.getJSONObject("serverInfo").getString("name"))

        val (listCode, listBody) = postRpc(JSONObject().put("jsonrpc", "2.0").put("id", 2).put("method", "tools/list"))
        assertEquals(200, listCode)
        val tools = JSONObject(listBody).getJSONObject("result").getJSONArray("tools")
        assertEquals("MCP must expose exactly ONE CLI tool", 1, tools.length())
        val cliTool = tools.getJSONObject(0)
        assertEquals("cli", cliTool.getString("name"))
        val schema = cliTool.getJSONObject("inputSchema")
        val props = schema.getJSONObject("properties")
        assertEquals(1, props.length())
        assertEquals("string", props.getJSONObject("command").getString("type"))
        assertEquals("command", schema.getJSONArray("required").getString(0))
    }

    @Test
    fun enforcesBearerAndQueryAuthentication() {
        val (noAuthCode, _) = postRpc(
            JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", "ping"),
            authToken = null,
        )
        assertEquals(401, noAuthCode)

        val (badAuthCode, _) = postRpc(
            JSONObject().put("jsonrpc", "2.0").put("id", 2).put("method", "ping"),
            authToken = "aato_wrong_token",
        )
        assertEquals(401, badAuthCode)

        val (queryAuthCode, _) = postRpc(
            JSONObject().put("jsonrpc", "2.0").put("id", 3).put("method", "ping"),
            authToken = null,
            query = "?token=$token",
        )
        assertEquals(200, queryAuthCode)
    }

    @Test
    fun executesPhoneDataShellAskAndScreenshotThroughSingleCliTool() {
        // 1. phone snap
        val snapRes = callCli(1, "phone snap").getJSONObject("result")
        assertFalse(snapRes.getBoolean("isError"))
        assertTrue(snapRes.getJSONArray("content").getJSONObject(0).getString("text").contains("Network & internet"))

        // 2. phone screenshot returns both MCP image block and text metadata
        val shotRes = callCli(2, "phone screenshot").getJSONObject("result")
        assertFalse(shotRes.getBoolean("isError"))
        val shotContent = shotRes.getJSONArray("content")
        assertEquals(2, shotContent.length())
        assertEquals("image", shotContent.getJSONObject(0).getString("type"))
        assertEquals("image/jpeg", shotContent.getJSONObject(0).getString("mimeType"))
        assertEquals(driver.screenshotBase64, shotContent.getJSONObject(0).getString("data"))
        assertEquals("text", shotContent.getJSONObject(1).getString("type"))

        // 3. data connector + shell pipeline
        val dataRes = callCli(3, "data calendar --days 7 | json count").getJSONObject("result")
        assertFalse(dataRes.getBoolean("isError"))
        assertTrue(dataRes.getJSONArray("content").getJSONObject(0).getString("text").contains("ran:data calendar --days 7 | json count"))

        // 4. ask verb routes to on-device approval prompt
        val askRes = callCli(4, "ask --mode choice --title \"Pay bill?\" --body \"INR 500\" --choices \"Approve,Cancel\"").getJSONObject("result")
        assertFalse(askRes.getBoolean("isError"))
        assertEquals("User selected: Approve", askRes.getJSONArray("content").getJSONObject(0).getString("text"))
        assertEquals("choice|Pay bill?|INR 500|Approve,Cancel", backend.askCalls.last())

        // 5. non-zero exit code marks isError=true
        val errRes = callCli(5, "fail_cmd").getJSONObject("result")
        assertTrue(errRes.getBoolean("isError"))
        assertTrue(errRes.getJSONArray("content").getJSONObject(0).getString("text").contains("Exit code 2"))

        // 6. Audit log captures commands under `cli`
        val calls = server.recentCalls()
        assertEquals(5, calls.size)
        assertEquals("cli", calls[0].tool)
        assertEquals("phone snap", calls[0].summary)
        assertFalse(calls.last().ok)
    }

    @Test
    fun enforcesCapabilityTogglesIncludingChainedCommandsAndDriverAvailability() {
        // Turn off Screen Control
        server.updateConfig(server.currentConfig().copy(allowScreenControl = false))
        val blockedPhone = callCli(10, "phone snap").getJSONObject("result")
        assertTrue(blockedPhone.getBoolean("isError"))
        assertTrue(blockedPhone.getJSONArray("content").getJSONObject(0).getString("text").contains("Screen Control is off"))

        val blockedChained = callCli(11, "ls /memory && phone tap @e1").getJSONObject("result")
        assertTrue(blockedChained.getBoolean("isError"))
        assertTrue(blockedChained.getJSONArray("content").getJSONObject(0).getString("text").contains("Screen Control is off"))

        // Data still allowed
        val okData = callCli(12, "data device").getJSONObject("result")
        assertFalse(okData.getBoolean("isError"))

        // Turn off Data Connectors
        server.updateConfig(server.currentConfig().copy(allowDataConnectors = false))
        val blockedData = callCli(13, "data sms").getJSONObject("result")
        assertTrue(blockedData.getBoolean("isError"))
        assertTrue(blockedData.getJSONArray("content").getJSONObject(0).getString("text").contains("Data Connectors is off"))

        // Turn off Shell & Memory -> all 3 disabled -> tools/list is empty
        server.updateConfig(server.currentConfig().copy(allowShellAndMemory = false))
        val (_, listBody) = postRpc(JSONObject().put("jsonrpc", "2.0").put("id", 14).put("method", "tools/list"))
        assertEquals(0, JSONObject(listBody).getJSONObject("result").getJSONArray("tools").length())

        // Re-enable Screen Control but disable Accessibility driver
        server.updateConfig(server.currentConfig().copy(allowScreenControl = true))
        backend.driverEnabled = false
        val noDriver = callCli(15, "phone snap").getJSONObject("result")
        assertTrue(noDriver.getBoolean("isError"))
        assertTrue(noDriver.getJSONArray("content").getJSONObject(0).getString("text").contains("Accessibility Service"))
    }

    @Test
    fun rejectsLegacyPerToolNamesWithClearHint() {
        val req = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", 20)
            .put("method", "tools/call")
            .put("params", JSONObject().put("name", "phone_tap").put("arguments", JSONObject().put("text", "OK")))
        val (code, text) = postRpc(req)
        assertEquals(200, code)
        val err = JSONObject(text).getJSONObject("error")
        assertEquals(-32602, err.getInt("code"))
        assertTrue(err.getString("message").contains("cli"))
    }

    @Test
    fun supportsCancellationSseStreamAndClientConfigHelper() {
        val started = CountDownLatch(1)
        backend.customShellHandler = {
            started.countDown()
            Thread.sleep(5_000L)
            ShellResult(0, "never")
        }

        var cancelResp: JSONObject? = null
        val t = Thread {
            cancelResp = callCli(99, "sleep 5")
        }.apply { start() }

        assertTrue(started.await(2, TimeUnit.SECONDS))
        server.cancelActiveCalls()
        t.join(3_000L)
        assertNotNull(cancelResp)
        assertTrue(cancelResp!!.getJSONObject("result").getBoolean("isError"))

        // Verify SSE endpoint returns text/event-stream and Mcp-Session-Id
        Socket("127.0.0.1", port).use { sock ->
            sock.soTimeout = 3000
            val req = "GET /mcp HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nAuthorization: Bearer $token\r\nAccept: text/event-stream\r\n\r\n"
            sock.getOutputStream().write(req.toByteArray(StandardCharsets.US_ASCII))
            sock.getOutputStream().flush()
            val buf = ByteArray(512)
            val n = BufferedInputStream(sock.getInputStream()).read(buf)
            val head = String(buf, 0, n.coerceAtLeast(0), StandardCharsets.UTF_8)
            assertTrue(head.contains("200 OK"))
            assertTrue(head.contains("text/event-stream"))
            assertTrue(head.contains("Mcp-Session-Id:"))
        }

        val cfgJson = JSONObject(McpServer.buildClientConfigJson("https://aato.example/mcp", token, includeBypassHeader = true))
        val headers = cfgJson.getJSONObject("mcpServers").getJSONObject("aato").getJSONObject("headers")
        assertEquals("Bearer $token", headers.getString("Authorization"))
        assertEquals("true", headers.getString("bypass-tunnel-reminder"))
    }
}
