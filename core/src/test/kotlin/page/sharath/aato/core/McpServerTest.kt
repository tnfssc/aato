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
import java.io.IOException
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
import java.util.concurrent.atomic.AtomicBoolean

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
                    SurfaceDriver.ElementInfo(
                        ref = "@e2",
                        className = "android.widget.EditText",
                        text = "",
                        contentDesc = "Search settings",
                        viewId = "com.android.settings:id/search",
                        bounds = SurfaceDriver.Bounds(0, 240, 1080, 340),
                        clickable = true,
                        editable = true,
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

        override fun tapRef(ref: String, longPress: Boolean): String {
            calls.add("tapRef:$ref:$longPress")
            return "Tapped $ref"
        }

        override fun tapPoint(x: Int, y: Int, longPress: Boolean): String {
            calls.add("tapPoint:$x,$y:$longPress")
            return "Tapped ($x,$y)"
        }

        override fun typeInto(ref: String, text: String, clear: Boolean, submit: Boolean): String {
            calls.add("type:$ref:$text:$clear:$submit")
            return "Typed '$text' into $ref"
        }

        override fun swipe(direction: String, distanceRatio: Float, durationMs: Long): String {
            calls.add("swipe:$direction:$durationMs")
            return "Swiped $direction"
        }

        override fun swipeCoords(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): String {
            calls.add("swipeCoords:$x1,$y1,$x2,$y2")
            return "Swiped coords"
        }

        override fun pressKey(key: String): String {
            calls.add("key:$key")
            return "Pressed $key"
        }

        override fun openApp(nameOrPackage: String): String {
            calls.add("openApp:$nameOrPackage")
            return "Opened $nameOrPackage"
        }

        override fun openUrl(url: String): String {
            calls.add("openUrl:$url")
            return "Opened URL $url"
        }

        override fun listApps(query: String?): List<SurfaceDriver.AppInfo> = emptyList()

        override fun waitFor(ms: Long?, text: String?, packageName: String?): String {
            calls.add("wait:$ms")
            return "Waited"
        }

        override fun queryData(source: String, args: List<String>): SurfaceDriver.DataQueryResult =
            SurfaceDriver.DataQueryResult("[]")

        override fun tapText(query: String, exact: Boolean, scroll: Boolean): String {
            calls.add("tapText:$query")
            return "Tapped text '$query'"
        }

        override fun scrollToText(query: String, direction: String, maxSwipes: Int): String {
            calls.add("scrollTo:$query:$direction:$maxSwipes")
            return "Scrolled to $query"
        }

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
        val askCalls = CopyOnWriteArrayList<String>()

        override fun surfaceDriver(): SurfaceDriver = driverRef

        override fun runShell(command: String): ShellResult =
            ShellResult(exitCode = 0, output = "ran:$command\n")

        override fun queryData(kind: String, args: JSONObject): String = when (kind) {
            "device" -> """{"battery":91,"charging":true}"""
            "notifications" -> """[{"app":"Signal","title":"Alex","text":"Ping"}]"""
            "calendar" -> """[{"title":"Standup","start":"09:30"}]"""
            "contacts" -> """[{"name":"Alex","phone":"+15550100"}]"""
            "sms" -> """[{"sender":"Bank","body":"Paid 12.00"}]"""
            "clipboard" -> driverRef.clipboard
            else -> "[]"
        }

        override fun memory(): MemoryStore = mem

        override fun askUser(
            mode: String,
            title: String,
            body: String,
            choices: List<String>,
            timeoutMs: Long,
        ): String {
            askCalls.add("$mode|$title|$body|${choices.joinToString(",")}|$timeoutMs")
            return "Approved by user: ${choices.firstOrNull() ?: "done"}"
        }
    }

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("aato-mcp-test")
        memoryStore = MemoryStore(tempDir)
        driver = FakeDriver()
        backend = FakeBackend(driver, memoryStore)
        token = McpServer.generateToken()
        assertTrue(token.startsWith("aato_"))
        assertEquals(37, token.length)

        server = McpServer(
            initialConfig = McpConfig(port = 0, token = token, version = "1.1.0"),
            backend = backend,
        )
        port = server.start()
        assertTrue(port > 0)
        assertTrue(server.isRunning())
    }

    @After
    fun tearDown() {
        server.stop()
        assertFalse(server.isRunning())
        tempDir.toFile().deleteRecursively()
    }

    @Test
    fun healthEndpointSucceedsWithoutAuth() {
        val (code, _, body) = httpRequest("GET", "/health")
        assertEquals(200, code)
        val json = JSONObject(body)
        assertTrue(json.getBoolean("ok"))
        assertEquals("aato", json.getString("app"))
        assertEquals("1.1.0", json.getString("version"))
        assertEquals("mcp-streamable-http", json.getString("protocol"))
        assertEquals(17, json.getInt("tools"))
    }

    @Test
    fun authRejectsMissingOrWrongTokenAndAcceptsBearerOrQueryParam() {
        val pingBody = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", 1)
            .put("method", "ping")
            .toString()

        val (noAuthCode, _, _) = httpRequest("POST", "/mcp", body = pingBody)
        assertEquals(401, noAuthCode)

        val (wrongCode, _, _) = httpRequest(
            "POST",
            "/mcp",
            headers = mapOf("Authorization" to "Bearer aato_wrongtoken"),
            body = pingBody,
        )
        assertEquals(401, wrongCode)

        val (bearerCode, _, bearerResp) = httpRequest(
            "POST",
            "/mcp",
            headers = mapOf("Authorization" to "Bearer $token"),
            body = pingBody,
        )
        assertEquals(200, bearerCode)
        assertTrue(JSONObject(bearerResp).has("result"))

        val (queryCode, _, queryResp) = httpRequest(
            "POST",
            "/mcp?token=$token",
            body = pingBody,
        )
        assertEquals(200, queryCode)
        assertTrue(JSONObject(queryResp).has("result"))
    }

    @Test
    fun optionsReturns204WithCorsHeaders() {
        val (code, headers, _) = httpRequest("OPTIONS", "/mcp")
        assertEquals(204, code)
        assertEquals("*", headers["access-control-allow-origin"])
        assertTrue(headers["access-control-allow-methods"].orEmpty().contains("POST"))
        assertTrue(headers["access-control-allow-headers"].orEmpty().contains("Authorization"))
        assertTrue(headers["access-control-allow-headers"].orEmpty().contains("bypass-tunnel-reminder"))
        assertEquals("Mcp-Session-Id", headers["access-control-expose-headers"])
    }

    @Test
    fun initializeReturnsProtocolVersionServerInfoAndSessionId() {
        val req = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", "init-1")
            .put("method", "initialize")
            .put("params", JSONObject().put("protocolVersion", "2025-03-26"))
            .toString()

        val (code, headers, body) = httpRequest(
            "POST",
            "/mcp",
            headers = mapOf("Authorization" to "Bearer $token"),
            body = req,
        )
        assertEquals(200, code)
        val sessionId = headers["mcp-session-id"]
        assertNotNull(sessionId)
        assertTrue(sessionId!!.isNotBlank())

        val result = JSONObject(body).getJSONObject("result")
        assertEquals("2025-03-26", result.getString("protocolVersion"))
        assertEquals("aato", result.getJSONObject("serverInfo").getString("name"))
        assertEquals("1.1.0", result.getJSONObject("serverInfo").getString("version"))
        assertTrue(result.getString("instructions").contains("phone_snapshot"))

        // Notification returns 202 Accepted
        val notif = JSONObject()
            .put("jsonrpc", "2.0")
            .put("method", "notifications/initialized")
            .toString()
        val (notifCode, _, _) = httpRequest(
            "POST",
            "/mcp",
            headers = mapOf("Authorization" to "Bearer $token", "Mcp-Session-Id" to sessionId),
            body = notif,
        )
        assertEquals(202, notifCode)
    }

    @Test
    fun toolsListRespectsCapabilityFlags() {
        val allNames = listToolNames()
        assertTrue("phone_snapshot" in allNames)
        assertTrue("phone_notifications" in allNames)
        assertTrue("memory_read" in allNames)

        server.updateConfig(
            server.currentConfig().copy(allowScreenControl = false),
        )
        val withoutScreen = listToolNames()
        assertFalse("phone_snapshot" in withoutScreen)
        assertFalse("phone_tap" in withoutScreen)
        assertFalse("phone_ask_user" in withoutScreen)
        assertTrue("phone_notifications" in withoutScreen)
        assertTrue("memory_read" in withoutScreen)

        // Calling a disabled tool directly returns an MCP tool error
        val disabledCall = callTool("phone_snapshot", JSONObject())
        assertTrue(disabledCall.getBoolean("isError"))
    }

    @Test
    fun toolCallsWorkForScreenMemoryAndAskUser() {
        val startedTools = CopyOnWriteArrayList<String>()
        val finishedEvents = CopyOnWriteArrayList<McpCallEvent>()
        server.onCallStarted = { startedTools.add(it) }
        server.onCallFinished = { finishedEvents.add(it) }

        // 1. phone_snapshot (with screenshot)
        val snapResult = callTool("phone_snapshot", JSONObject().put("include_screenshot", true))
        assertFalse(snapResult.getBoolean("isError"))
        val snapContent = snapResult.getJSONArray("content")
        assertEquals(2, snapContent.length())
        assertEquals("text", snapContent.getJSONObject(0).getString("type"))
        assertTrue(snapContent.getJSONObject(0).getString("text").contains("Network & internet"))
        assertEquals("image", snapContent.getJSONObject(1).getString("type"))
        assertEquals("image/jpeg", snapContent.getJSONObject(1).getString("mimeType"))
        assertEquals(driver.screenshotBase64, snapContent.getJSONObject(1).getString("data"))

        // 2. phone_screenshot
        val shotResult = callTool("phone_screenshot", JSONObject())
        assertFalse(shotResult.getBoolean("isError"))
        val shotContent = shotResult.getJSONArray("content")
        assertEquals("image", shotContent.getJSONObject(0).getString("type"))
        assertEquals("image/jpeg", shotContent.getJSONObject(0).getString("mimeType"))
        assertEquals(driver.screenshotBase64, shotContent.getJSONObject(0).getString("data"))
        assertEquals("text", shotContent.getJSONObject(1).getString("type"))

        // 3. phone_tap by index
        val tapResult = callTool("phone_tap", JSONObject().put("index", 1).put("snapshot", true))
        assertFalse(tapResult.getBoolean("isError"))
        assertTrue(driver.calls.contains("tapRef:@e1:false"))
        val tapText = tapResult.getJSONArray("content").getJSONObject(0).getString("text")
        assertTrue(tapText.contains("Tapped @e1"))
        assertTrue(tapText.contains("Network & internet"))

        // 4. memory_write (full write + surgical edit), memory_read, memory_search
        val writeRes = callTool(
            "memory_write",
            JSONObject()
                .put("path", "notes/trip.md")
                .put("content", "# Tokyo Trip\nHotel: Shinjuku Granbell\nFlight: JL044\n"),
        )
        assertFalse(writeRes.getBoolean("isError"))

        val editRes = callTool(
            "memory_write",
            JSONObject()
                .put("path", "notes/trip.md")
                .put("find", "JL044")
                .put("replace", "NH212"),
        )
        assertFalse(editRes.getBoolean("isError"))

        val readRes = callTool("memory_read", JSONObject().put("path", "notes/trip.md"))
        assertFalse(readRes.getBoolean("isError"))
        val readText = readRes.getJSONArray("content").getJSONObject(0).getString("text")
        assertTrue(readText.contains("NH212"))
        assertFalse(readText.contains("JL044"))

        val searchRes = callTool("memory_search", JSONObject().put("query", "Shinjuku"))
        assertFalse(searchRes.getBoolean("isError"))
        val searchText = searchRes.getJSONArray("content").getJSONObject(0).getString("text")
        assertTrue(searchText.contains("/memory/notes/trip.md"))

        val listMemRes = callTool("memory_read", JSONObject())
        assertFalse(listMemRes.getBoolean("isError"))
        assertTrue(listMemRes.getJSONArray("content").getJSONObject(0).getString("text").contains("/memory/notes/trip.md"))

        // 4b. data connectors & shell
        val shellRes = callTool("phone_shell", JSONObject().put("command", "echo ok"))
        assertFalse(shellRes.getBoolean("isError"))
        assertTrue(shellRes.getJSONArray("content").getJSONObject(0).getString("text").contains("ran:echo ok"))

        val dataRes = callTool("phone_data", JSONObject().put("source", "calendar").put("days", 3))
        assertFalse(dataRes.getBoolean("isError"))
        assertTrue(dataRes.getJSONArray("content").getJSONObject(0).getString("text").contains("Standup"))

        val notifRes = callTool("phone_notifications", JSONObject().put("mode", "active"))
        assertFalse(notifRes.getBoolean("isError"))
        assertTrue(notifRes.getJSONArray("content").getJSONObject(0).getString("text").contains("Signal"))

        // 5. phone_ask_user
        val askRes = callTool(
            "phone_ask_user",
            JSONObject()
                .put("mode", "choice")
                .put("title", "Confirm payment")
                .put("body", "Pay $24.00 to Acme Coffee?")
                .put("choices", JSONArray().put("Approve").put("Cancel"))
                .put("timeout_sec", 60),
        )
        assertFalse(askRes.getBoolean("isError"))
        assertEquals(
            "Approved by user: Approve",
            askRes.getJSONArray("content").getJSONObject(0).getString("text"),
        )
        assertEquals(1, backend.askCalls.size)
        assertTrue(backend.askCalls[0].contains("choice|Confirm payment|Pay $24.00 to Acme Coffee?|Approve,Cancel|60000"))

        // Listener & ring buffer verified
        assertTrue(startedTools.contains("phone_tap"))
        assertTrue(finishedEvents.any { it.tool == "phone_ask_user" && it.ok })
        assertTrue(server.recentCalls().size >= 7)

        // Client config helper check
        val cfgJson = JSONObject(
            McpServer.buildClientConfigJson(
                url = "https://demo.loca.lt/mcp",
                token = token,
                includeBypassHeader = true,
            ),
        )
        val aatoCfg = cfgJson.getJSONObject("mcpServers").getJSONObject("aato")
        assertEquals("https://demo.loca.lt/mcp", aatoCfg.getString("url"))
        assertEquals("Bearer $token", aatoCfg.getJSONObject("headers").getString("Authorization"))
        assertEquals("true", aatoCfg.getJSONObject("headers").getString("bypass-tunnel-reminder"))
    }

    @Test
    fun chunkedPostSseGetAndDeleteSessionWork() {
        // Chunked Transfer-Encoding POST /mcp
        val rpcBody = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", 7)
            .put("method", "ping")
            .toString()
        val bodyBytes = rpcBody.toByteArray(StandardCharsets.UTF_8)
        val mid = bodyBytes.size / 2
        val part1 = bodyBytes.copyOfRange(0, mid)
        val part2 = bodyBytes.copyOfRange(mid, bodyBytes.size)

        Socket("127.0.0.1", port).use { s ->
            s.soTimeout = 5_000
            val out = s.getOutputStream()
            val reqHead = buildString {
                append("POST /mcp HTTP/1.1\r\n")
                append("Host: 127.0.0.1\r\n")
                append("Authorization: Bearer ").append(token).append("\r\n")
                append("Transfer-Encoding: chunked\r\n")
                append("Connection: close\r\n\r\n")
            }
            out.write(reqHead.toByteArray(StandardCharsets.US_ASCII))
            out.write("${part1.size.toString(16)}\r\n".toByteArray(StandardCharsets.US_ASCII))
            out.write(part1)
            out.write("\r\n".toByteArray(StandardCharsets.US_ASCII))
            out.write("${part2.size.toString(16)}\r\n".toByteArray(StandardCharsets.US_ASCII))
            out.write(part2)
            out.write("\r\n0\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
            out.flush()

            val resp = s.getInputStream().readBytes().toString(StandardCharsets.UTF_8)
            assertTrue(resp.startsWith("HTTP/1.1 200 OK"))
            val parsed = JSONObject(resp.substringAfter("\r\n\r\n"))
            assertEquals(7, parsed.getInt("id"))
            assertTrue(parsed.has("result"))
        }

        // GET /mcp SSE stream sends : connected
        Socket("127.0.0.1", port).use { s ->
            s.soTimeout = 5_000
            val req = "GET /mcp?token=$token HTTP/1.1\r\nHost: 127.0.0.1\r\nAccept: text/event-stream\r\n\r\n"
            s.getOutputStream().write(req.toByteArray(StandardCharsets.US_ASCII))
            s.getOutputStream().flush()
            val sb = StringBuilder()
            val buf = ByteArray(1024)
            val input = s.getInputStream()
            while (!sb.contains(": connected")) {
                val n = input.read(buf)
                if (n <= 0) break
                sb.append(String(buf, 0, n, StandardCharsets.UTF_8))
            }
            val head = sb.toString()
            assertTrue(head.contains("text/event-stream"))
            assertTrue(head.contains(": connected"))
        }

        // DELETE /mcp closes session
        val (delCode, _, delBody) = httpRequest(
            "DELETE",
            "/mcp",
            headers = mapOf("Authorization" to "Bearer $token"),
        )
        assertEquals(200, delCode)
        assertTrue(JSONObject(delBody).getBoolean("ok"))
    }

    @Test
    fun tunnelClientEndToEndTunnelsRealHttpRequestToMcpServer() {
        // Spin up a minimal local mock LocalTunnel server:
        // 1) HTTP allocation server handling GET /?new -> {"id","port","max_conn_count","url"}
        // 2) TCP bridge server accepting a tunnel worker socket and pairing it with a public HTTP client.
        val allocServer = ServerSocket(0)
        val tunnelTcpServer = ServerSocket(0)
        val mockRunning = AtomicBoolean(true)
        val workerSocketLatch = CountDownLatch(1)
        val workerSockets = CopyOnWriteArrayList<Socket>()

        val allocThread = Thread {
            while (mockRunning.get()) {
                val client = try {
                    allocServer.accept()
                } catch (_: IOException) {
                    break
                }
                try {
                    val input = BufferedInputStream(client.getInputStream())
                    // Drain HTTP request headers
                    val buf = ByteArray(2048)
                    input.read(buf)
                    val payload = JSONObject()
                        .put("id", "aato-test")
                        .put("port", tunnelTcpServer.localPort)
                        .put("max_conn_count", 2)
                        .put("url", "https://aato-test.loca.lt")
                        .toString()
                    val payloadBytes = payload.toByteArray(StandardCharsets.UTF_8)
                    val resp = buildString {
                        append("HTTP/1.1 200 OK\r\n")
                        append("Content-Type: application/json\r\n")
                        append("Content-Length: ").append(payloadBytes.size).append("\r\n")
                        append("Connection: close\r\n\r\n")
                    }
                    client.getOutputStream().write(resp.toByteArray(StandardCharsets.US_ASCII))
                    client.getOutputStream().write(payloadBytes)
                    client.getOutputStream().flush()
                } catch (_: IOException) {
                    // ignore
                } finally {
                    runCatching { client.close() }
                }
            }
        }
        allocThread.isDaemon = true
        allocThread.start()

        val tcpThread = Thread {
            while (mockRunning.get()) {
                val s = try {
                    tunnelTcpServer.accept()
                } catch (_: IOException) {
                    break
                }
                workerSockets.add(s)
                workerSocketLatch.countDown()
            }
        }
        tcpThread.isDaemon = true
        tcpThread.start()

        val connectedLatch = CountDownLatch(1)
        var connectedUrl: String? = null
        val tunnelClient = McpTunnelClient(
            localPort = port,
            tunnelHost = "http://127.0.0.1:${allocServer.localPort}",
            onStateChanged = { st ->
                if (st is McpTunnelClient.TunnelState.Connected) {
                    connectedUrl = st.publicUrl
                    connectedLatch.countDown()
                }
            },
        )

        try {
            tunnelClient.start()
            assertTrue("Tunnel should connect", connectedLatch.await(5, TimeUnit.SECONDS))
            assertEquals("https://aato-test.loca.lt", connectedUrl)
            assertTrue("Tunnel worker should connect TCP slot", workerSocketLatch.await(5, TimeUnit.SECONDS))

            // Send a real HTTP/1.1 POST /mcp request directly over the tunneled worker socket!
            val workerSide = workerSockets.first()
            workerSide.soTimeout = 5_000
            val rpcBody = JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", 42)
                .put("method", "initialize")
                .put("params", JSONObject())
                .toString()
            val bodyBytes = rpcBody.toByteArray(StandardCharsets.UTF_8)
            val rawHttpReq = buildString {
                append("POST /mcp HTTP/1.1\r\n")
                append("Host: aato-test.loca.lt\r\n")
                append("Authorization: Bearer ").append(token).append("\r\n")
                append("Content-Type: application/json\r\n")
                append("Content-Length: ").append(bodyBytes.size).append("\r\n")
                append("Connection: close\r\n\r\n")
            }
            workerSide.getOutputStream().write(rawHttpReq.toByteArray(StandardCharsets.US_ASCII))
            workerSide.getOutputStream().write(bodyBytes)
            workerSide.getOutputStream().flush()

            val responseBytes = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            val remoteIn = workerSide.getInputStream()
            while (true) {
                val n = remoteIn.read(buf)
                if (n <= 0) break
                responseBytes.write(buf, 0, n)
            }

            val rawResp = responseBytes.toString(StandardCharsets.UTF_8)
            assertTrue("Expected HTTP 200 over tunnel, got:\n$rawResp", rawResp.startsWith("HTTP/1.1 200 OK"))
            val bodyPart = rawResp.substringAfter("\r\n\r\n")
            val jsonResp = JSONObject(bodyPart)
            assertEquals(42, jsonResp.getInt("id"))
            assertEquals(
                "aato",
                jsonResp.getJSONObject("result").getJSONObject("serverInfo").getString("name"),
            )
        } finally {
            mockRunning.set(false)
            tunnelClient.stop()
            for (s in workerSockets) runCatching { s.close() }
            runCatching { allocServer.close() }
            runCatching { tunnelTcpServer.close() }
        }
    }

    private fun listToolNames(): Set<String> {
        val req = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", "list-1")
            .put("method", "tools/list")
            .toString()
        val (code, _, body) = httpRequest(
            "POST",
            "/mcp",
            headers = mapOf("Authorization" to "Bearer $token"),
            body = req,
        )
        assertEquals(200, code)
        val arr = JSONObject(body).getJSONObject("result").getJSONArray("tools")
        return buildSet {
            for (i in 0 until arr.length()) {
                add(arr.getJSONObject(i).getString("name"))
            }
        }
    }

    private fun callTool(name: String, arguments: JSONObject): JSONObject {
        val req = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", "call-$name")
            .put("method", "tools/call")
            .put(
                "params",
                JSONObject()
                    .put("name", name)
                    .put("arguments", arguments),
            )
            .toString()
        val (code, _, body) = httpRequest(
            "POST",
            "/mcp",
            headers = mapOf("Authorization" to "Bearer $token"),
            body = req,
        )
        assertEquals(200, code)
        return JSONObject(body).getJSONObject("result")
    }

    private fun httpRequest(
        method: String,
        pathAndQuery: String,
        headers: Map<String, String> = emptyMap(),
        body: String? = null,
    ): Triple<Int, Map<String, String>, String> {
        val url = URI.create("http://127.0.0.1:$port$pathAndQuery").toURL()
        val conn = url.openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 5_000
        conn.readTimeout = 5_000
        if (body != null) {
            conn.setRequestProperty("Content-Type", "application/json")
        }
        for ((k, v) in headers) {
            conn.setRequestProperty(k, v)
        }
        if (body != null) {
            conn.doOutput = true
            conn.outputStream.use { it.write(body.toByteArray(StandardCharsets.UTF_8)) }
        }
        val code = conn.responseCode
        val respHeaders = LinkedHashMap<String, String>()
        for ((k, v) in conn.headerFields) {
            if (k != null && v != null) {
                respHeaders[k.lowercase()] = v.joinToString(", ")
            }
        }
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val respBody = stream?.use { it.readBytes().toString(StandardCharsets.UTF_8) }.orEmpty()
        conn.disconnect()
        return Triple(code, respHeaders, respBody)
    }
}
