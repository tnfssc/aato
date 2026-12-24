package page.sharath.aato.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

data class McpConfig(
    val port: Int = 7337,
    val token: String,
    val allowScreenControl: Boolean = true,
    val allowDataConnectors: Boolean = true,
    val allowShellAndMemory: Boolean = true,
    val version: String = "1.1.0",
)

data class McpCallEvent(
    val id: String,
    val timestampMs: Long,
    val tool: String,
    val summary: String,
    val durationMs: Long,
    val ok: Boolean,
    val error: String = "",
)

data class ShellResult(
    val exitCode: Int,
    val output: String,
)

interface McpBackend {
    fun surfaceDriver(): SurfaceDriver?
    fun runShell(command: String): ShellResult
    fun queryData(kind: String, args: JSONObject): String
    fun memory(): MemoryStore
    fun askUser(
        mode: String,
        title: String,
        body: String,
        choices: List<String>,
        timeoutMs: Long,
    ): String
}

/**
 * Embedded pure-JVM HTTP/1.1 + MCP Streamable HTTP (2025-03-26 / 2024-11-05 compatible) server.
 * Zero Android imports and zero external HTTP dependencies.
 */
class McpServer(
    initialConfig: McpConfig,
    private val backend: McpBackend,
    @Volatile var onCallStarted: ((String) -> Unit)? = null,
    @Volatile var onCallFinished: ((McpCallEvent) -> Unit)? = null,
) {
    companion object {
        const val PROTOCOL_VERSION = "2025-03-26"
        private const val MAX_WORKERS = 12
        private const val SOCKET_READ_TIMEOUT_MS = 30_000
        private const val MAX_BODY_BYTES = 4 * 1024 * 1024
        private const val MAX_HEADER_LINE_BYTES = 16 * 1024
        private const val MAX_HEADERS = 128
        private const val SSE_PING_INTERVAL_MS = 15_000L
        private const val MAX_RECENT_CALLS = 100
        private const val SERVER_INSTRUCTIONS =
            "Aato on-device Android autonomous agent MCP server. Use phone_snapshot to inspect the current UI, " +
                "phone_tap/phone_type/phone_swipe to interact, phone_ask_user before logins/payments, " +
                "and memory_*/phone_data/phone_shell for local context."

        private val secureRandom = SecureRandom()

        fun generateToken(): String {
            val bytes = ByteArray(16)
            secureRandom.nextBytes(bytes)
            val hex = StringBuilder(32)
            for (b in bytes) {
                hex.append(String.format(Locale.ROOT, "%02x", b.toInt() and 0xFF))
            }
            return "aato_$hex"
        }

        fun buildClientConfigJson(
            url: String,
            token: String,
            includeBypassHeader: Boolean = false,
        ): String {
            val headers = JSONObject().put("Authorization", "Bearer $token")
            if (includeBypassHeader) {
                headers.put("bypass-tunnel-reminder", "true")
            }
            val serverEntry = JSONObject()
                .put("url", url.trim())
                .put("headers", headers)
            val mcpServers = JSONObject().put("aato", serverEntry)
            return JSONObject().put("mcpServers", mcpServers).toString(2)
        }
    }

    private enum class CapabilityGroup(val label: String) {
        SCREEN_CONTROL("Screen Control"),
        DATA_CONNECTORS("Data Connectors"),
        SHELL_AND_MEMORY("Shell & Memory"),
    }

    private data class ToolSpec(
        val name: String,
        val group: CapabilityGroup,
        val description: String,
        val inputSchema: JSONObject,
    )

    private data class ToolOutcome(
        val content: JSONArray,
        val isError: Boolean = false,
        val errorSummary: String = "",
    )

    private data class HttpRequest(
        val method: String,
        val path: String,
        val queryParams: Map<String, String>,
        val httpVersion: String,
        val headers: Map<String, String>,
        val body: ByteArray,
    )

    private class PayloadTooLargeException(message: String) : IOException(message)
    private class BadRequestException(message: String) : IOException(message)

    private val configRef = AtomicReference(initialConfig)
    private val running = AtomicBoolean(false)
    private val lifecycleLock = Any()
    private val callsLock = Any()

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var acceptThread: Thread? = null

    @Volatile
    private var executor: ExecutorService? = null

    private val activeSockets = ConcurrentHashMap.newKeySet<Socket>()
    private val activeCallThreads = ConcurrentHashMap<String, Thread>()
    private val activeSessions = ConcurrentHashMap.newKeySet<String>()
    private val recentCallDeque = ArrayDeque<McpCallEvent>()
    private val workerSeq = AtomicInteger(0)

    private val allTools: List<ToolSpec> = buildToolCatalog()
    private val toolsByName: Map<String, ToolSpec> = allTools.associateBy { it.name }

    fun start(): Int {
        synchronized(lifecycleLock) {
            if (running.get()) {
                return serverSocket?.localPort ?: configRef.get().port
            }
            val cfg = configRef.get()
            val sock = ServerSocket()
            sock.reuseAddress = true
            sock.bind(InetSocketAddress(cfg.port))
            val pool = Executors.newFixedThreadPool(MAX_WORKERS, DaemonThreadFactory("aato-mcp-worker"))
            serverSocket = sock
            executor = pool
            running.set(true)

            val thread = Thread({ acceptLoop(sock, pool) }, "aato-mcp-accept")
            thread.isDaemon = true
            acceptThread = thread
            thread.start()
            return sock.localPort
        }
    }

    fun stop() {
        val sockToClose: ServerSocket?
        val poolToShutdown: ExecutorService?
        val acceptToJoin: Thread?
        synchronized(lifecycleLock) {
            if (!running.getAndSet(false)) return
            sockToClose = serverSocket
            poolToShutdown = executor
            acceptToJoin = acceptThread
            serverSocket = null
            executor = null
            acceptThread = null
        }

        cancelActiveCalls()
        runCatching { sockToClose?.close() }
        for (client in activeSockets.toList()) {
            runCatching { client.close() }
        }
        activeSockets.clear()
        activeSessions.clear()

        poolToShutdown?.shutdownNow()
        runCatching { poolToShutdown?.awaitTermination(2, TimeUnit.SECONDS) }
        runCatching { acceptToJoin?.join(1_000) }
    }

    fun isRunning(): Boolean = running.get()

    fun boundPort(): Int = serverSocket?.localPort ?: -1

    fun updateConfig(newConfig: McpConfig) {
        configRef.set(newConfig)
    }

    fun currentConfig(): McpConfig = configRef.get()

    fun cancelActiveCalls() {
        for ((_, thread) in activeCallThreads.entries) {
            thread.interrupt()
        }
    }

    fun recentCalls(): List<McpCallEvent> = synchronized(callsLock) {
        recentCallDeque.toList()
    }

    private fun recordCall(event: McpCallEvent) {
        synchronized(callsLock) {
            if (recentCallDeque.size >= MAX_RECENT_CALLS) {
                recentCallDeque.removeFirst()
            }
            recentCallDeque.addLast(event)
        }
        runCatching { onCallFinished?.invoke(event) }
    }

    private fun acceptLoop(sock: ServerSocket, pool: ExecutorService) {
        while (running.get() && !sock.isClosed) {
            val client = try {
                sock.accept()
            } catch (_: SocketException) {
                break
            } catch (_: IOException) {
                if (!running.get()) break
                continue
            }

            if (!running.get()) {
                runCatching { client.close() }
                break
            }

            activeSockets.add(client)
            try {
                pool.execute { handleClientConnection(client) }
            } catch (_: Throwable) {
                activeSockets.remove(client)
                runCatching { client.close() }
            }
        }
    }

    private fun handleClientConnection(socket: Socket) {
        try {
            socket.tcpNoDelay = true
            socket.soTimeout = SOCKET_READ_TIMEOUT_MS
            val input = BufferedInputStream(socket.getInputStream(), 16 * 1024)
            val output = socket.getOutputStream()

            while (running.get() && !socket.isClosed) {
                val request = try {
                    readHttpRequest(input)
                } catch (_: EOFException) {
                    break
                } catch (_: SocketTimeoutException) {
                    break
                } catch (e: PayloadTooLargeException) {
                    writeJsonResponse(
                        output = output,
                        statusCode = 413,
                        statusText = "Payload Too Large",
                        body = JSONObject().put("error", e.message ?: "Payload too large").toString(),
                        closeConnection = true,
                    )
                    break
                } catch (e: BadRequestException) {
                    writeJsonResponse(
                        output = output,
                        statusCode = 400,
                        statusText = "Bad Request",
                        body = JSONObject().put("error", e.message ?: "Malformed HTTP request").toString(),
                        closeConnection = true,
                    )
                    break
                }

                val keepAlive = shouldKeepAlive(request)
                val keepOpen = dispatchHttpRequest(request, socket, output, keepAlive)
                if (!keepOpen || !keepAlive) {
                    break
                }
            }
        } catch (_: IOException) {
            // Client disconnected or server shutting down.
        } finally {
            activeSockets.remove(socket)
            runCatching { socket.close() }
        }
    }

    private fun shouldKeepAlive(request: HttpRequest): Boolean {
        val conn = request.headers["connection"]?.lowercase(Locale.ROOT).orEmpty()
        return if (request.httpVersion.equals("HTTP/1.0", ignoreCase = true)) {
            conn.contains("keep-alive")
        } else {
            !conn.contains("close")
        }
    }

    /**
     * Returns true if the TCP socket may be reused for subsequent HTTP/1.1 requests.
     */
    private fun dispatchHttpRequest(
        req: HttpRequest,
        socket: Socket,
        output: OutputStream,
        keepAlive: Boolean,
    ): Boolean {
        val method = req.method.uppercase(Locale.ROOT)
        val normalizedPath = normalizePath(req.path)

        if (method == "OPTIONS") {
            writeResponse(
                output = output,
                statusCode = 204,
                statusText = "No Content",
                contentType = null,
                bodyBytes = ByteArray(0),
                closeConnection = !keepAlive,
            )
            return keepAlive
        }

        if (method == "GET" && normalizedPath == "/health") {
            val cfg = configRef.get()
            val payload = JSONObject()
                .put("ok", true)
                .put("app", "aato")
                .put("version", cfg.version)
                .put("protocol", "mcp-streamable-http")
                .put("tools", enabledTools(cfg).size)
            writeJsonResponse(
                output = output,
                statusCode = 200,
                statusText = "OK",
                body = payload.toString(),
                closeConnection = !keepAlive,
            )
            return keepAlive
        }

        if (normalizedPath != "/mcp" && normalizedPath != "/") {
            writeJsonResponse(
                output = output,
                statusCode = 404,
                statusText = "Not Found",
                body = JSONObject().put("error", "Not found: ${req.path}").toString(),
                closeConnection = !keepAlive,
            )
            return keepAlive
        }

        val cfg = configRef.get()
        if (!isAuthorized(req, cfg.token)) {
            writeJsonResponse(
                output = output,
                statusCode = 401,
                statusText = "Unauthorized",
                body = JSONObject().put("error", "Unauthorized: missing or invalid bearer token").toString(),
                extraHeaders = mapOf("WWW-Authenticate" to "Bearer realm=\"aato-mcp\""),
                closeConnection = !keepAlive,
            )
            return keepAlive
        }

        return when (method) {
            "DELETE" -> {
                req.headers["mcp-session-id"]?.takeIf { it.isNotBlank() }?.let { activeSessions.remove(it) }
                writeJsonResponse(
                    output = output,
                    statusCode = 200,
                    statusText = "OK",
                    body = JSONObject().put("ok", true).toString(),
                    closeConnection = !keepAlive,
                )
                keepAlive
            }
            "GET" -> {
                handleSseStream(req, socket, output)
                false
            }
            "POST" -> {
                handleMcpPost(req, output, keepAlive)
                keepAlive
            }
            else -> {
                writeJsonResponse(
                    output = output,
                    statusCode = 405,
                    statusText = "Method Not Allowed",
                    body = JSONObject().put("error", "Method not allowed: $method").toString(),
                    extraHeaders = mapOf("Allow" to "GET, POST, DELETE, OPTIONS"),
                    closeConnection = !keepAlive,
                )
                keepAlive
            }
        }
    }

    private fun handleSseStream(req: HttpRequest, socket: Socket, output: OutputStream) {
        val sessionId = req.headers["mcp-session-id"]?.takeIf { it.isNotBlank() }
            ?: UUID.randomUUID().toString()
        activeSessions.add(sessionId)

        val initialFrame = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: text/event-stream; charset=utf-8\r\n")
            append("Cache-Control: no-cache\r\n")
            append("Connection: close\r\n")
            append("Mcp-Session-Id: ").append(sessionId).append("\r\n")
            appendCorsHeaders(this)
            append("\r\n")
            append(": connected\n\n")
        }
        output.write(initialFrame.toByteArray(StandardCharsets.UTF_8))
        output.flush()

        var elapsed = 0L
        while (running.get() && !socket.isClosed && !Thread.currentThread().isInterrupted) {
            try {
                Thread.sleep(250L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
            elapsed += 250L
            if (elapsed >= SSE_PING_INTERVAL_MS) {
                elapsed = 0L
                try {
                    output.write(": ping\n\n".toByteArray(StandardCharsets.UTF_8))
                    output.flush()
                } catch (_: IOException) {
                    break
                }
            }
        }
    }

    private fun handleMcpPost(req: HttpRequest, output: OutputStream, keepAlive: Boolean) {
        val bodyStr = String(req.body, StandardCharsets.UTF_8).trim()
        val json = try {
            if (bodyStr.isEmpty()) throw IllegalArgumentException("Empty request body")
            JSONObject(bodyStr)
        } catch (t: Throwable) {
            val err = jsonRpcError(JSONObject.NULL, -32700, "Parse error: ${t.message ?: "invalid JSON"}")
            writeJsonResponse(
                output = output,
                statusCode = 400,
                statusText = "Bad Request",
                body = err.toString(),
                closeConnection = !keepAlive,
            )
            return
        }

        val method = json.optString("method", "").trim()
        val params = json.optJSONObject("params") ?: JSONObject()
        val hasId = json.has("id") && !json.isNull("id")
        val id: Any? = if (hasId) json.get("id") else null

        val incomingSessionId = req.headers["mcp-session-id"]?.takeIf { it.isNotBlank() }
        val sessionId = incomingSessionId ?: UUID.randomUUID().toString()
        if (method == "initialize" || incomingSessionId != null) {
            activeSessions.add(sessionId)
        }
        val extraHeaders = mapOf("Mcp-Session-Id" to sessionId)

        // JSON-RPC notifications (no id) return 202 Accepted.
        if (!hasId) {
            if (method == "notifications/cancelled") {
                val reqId = params.opt("requestId")?.toString()
                if (!reqId.isNullOrBlank()) {
                    activeCallThreads[reqId]?.interrupt()
                }
            }
            writeResponse(
                output = output,
                statusCode = 202,
                statusText = "Accepted",
                contentType = null,
                bodyBytes = ByteArray(0),
                extraHeaders = extraHeaders,
                closeConnection = !keepAlive,
            )
            return
        }

        val responseJson = when (method) {
            "initialize" -> {
                val cfg = configRef.get()
                val result = JSONObject()
                    .put("protocolVersion", PROTOCOL_VERSION)
                    .put(
                        "capabilities",
                        JSONObject().put("tools", JSONObject().put("listChanged", false)),
                    )
                    .put(
                        "serverInfo",
                        JSONObject()
                            .put("name", "aato")
                            .put("version", cfg.version),
                    )
                    .put("instructions", SERVER_INSTRUCTIONS)
                jsonRpcResult(id, result)
            }
            "ping" -> jsonRpcResult(id, JSONObject())
            "tools/list" -> {
                val cfg = configRef.get()
                val toolsArr = JSONArray()
                for (tool in enabledTools(cfg)) {
                    toolsArr.put(
                        JSONObject()
                            .put("name", tool.name)
                            .put("description", tool.description)
                            .put("inputSchema", tool.inputSchema),
                    )
                }
                jsonRpcResult(id, JSONObject().put("tools", toolsArr))
            }
            "tools/call" -> handleToolsCall(id, params)
            else -> jsonRpcError(id, -32601, "Method not found: $method")
        }

        writeJsonResponse(
            output = output,
            statusCode = 200,
            statusText = "OK",
            body = responseJson.toString(),
            extraHeaders = extraHeaders,
            closeConnection = !keepAlive,
        )
    }

    private fun handleToolsCall(id: Any?, params: JSONObject): JSONObject {
        val toolName = params.optString("name", "").trim()
        val args = params.optJSONObject("arguments") ?: JSONObject()
        if (toolName.isEmpty()) {
            return jsonRpcError(id, -32602, "Missing required parameter: name")
        }
        val spec = toolsByName[toolName]
            ?: return jsonRpcError(id, -32602, "Unknown tool: $toolName")

        val cfg = configRef.get()
        val callId = id?.toString()?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()
        val startedAt = System.currentTimeMillis()
        val summary = summarizeCall(toolName, args)

        if (!isGroupEnabled(spec.group, cfg)) {
            val msg = "Tool '$toolName' is disabled in Aato MCP settings (${spec.group.label} is off)."
            recordCall(
                McpCallEvent(
                    id = callId,
                    timestampMs = startedAt,
                    tool = toolName,
                    summary = summary,
                    durationMs = 0L,
                    ok = false,
                    error = msg,
                ),
            )
            return jsonRpcResult(id, toolOutcomeToJson(textError(msg)))
        }

        runCatching { onCallStarted?.invoke(toolName) }
        val currentThread = Thread.currentThread()
        activeCallThreads[callId] = currentThread

        val outcome = try {
            executeTool(toolName, args)
        } catch (_: InterruptedException) {
            Thread.interrupted() // Clear interrupt flag on pooled worker thread.
            textError("Tool '$toolName' was cancelled.")
        } catch (t: Throwable) {
            textError("Tool '$toolName' failed: ${t.message ?: t.javaClass.simpleName}")
        } finally {
            activeCallThreads.remove(callId)
            // Ensure pooled worker thread is never left interrupted after cancellation.
            Thread.interrupted()
        }

        val durationMs = (System.currentTimeMillis() - startedAt).coerceAtLeast(0L)
        recordCall(
            McpCallEvent(
                id = callId,
                timestampMs = startedAt,
                tool = toolName,
                summary = summary,
                durationMs = durationMs,
                ok = !outcome.isError,
                error = if (outcome.isError) outcome.errorSummary else "",
            ),
        )
        return jsonRpcResult(id, toolOutcomeToJson(outcome))
    }

    private fun executeTool(name: String, args: JSONObject): ToolOutcome = when (name) {
        "phone_snapshot" -> {
            val driver = backend.surfaceDriver() ?: return driverUnavailable()
            val includeAll = args.optBoolean("include_all", false)
            val includeScreenshot = args.optBoolean("include_screenshot", false)
            val snap = driver.snapshot(includeAll = includeAll)
            val content = JSONArray().put(textBlock(snap.toCompactText()))
            if (includeScreenshot && !snap.blockedByPolicy) {
                val shot = driver.screenshot()
                when {
                    !shot.error.isNullOrBlank() ->
                        content.put(textBlock("Screenshot unavailable: ${shot.error}"))
                    shot.isFlagSecureBlack ->
                        content.put(textBlock("[FLAG_SECURE] ${shot.notice ?: "Screen pixels are hidden by the app's security policy."}"))
                    shot.base64.isNotBlank() ->
                        content.put(imageBlock(shot.base64, shot.mimeType.ifBlank { "image/jpeg" }))
                }
            }
            ToolOutcome(content = content)
        }

        "phone_screenshot" -> {
            val driver = backend.surfaceDriver() ?: return driverUnavailable()
            val maxWidth = args.optInt("max_width", 540).coerceIn(180, 1440)
            val quality = args.optInt("quality", 75).coerceIn(20, 100)
            val shot = driver.screenshot(maxWidth = maxWidth, quality = quality)
            when {
                !shot.error.isNullOrBlank() ->
                    textError("Screenshot unavailable: ${shot.error}")
                shot.isFlagSecureBlack ->
                    textOk("[FLAG_SECURE] ${shot.notice ?: "Screen pixels are hidden by the app's security policy."}")
                shot.base64.isBlank() ->
                    textError("Screenshot returned empty image data.")
                else -> {
                    val mime = shot.mimeType.ifBlank { "image/jpeg" }
                    val meta = "Screenshot captured (${shot.width}x${shot.height}, $mime)."
                    val content = JSONArray()
                        .put(imageBlock(shot.base64, mime))
                        .put(textBlock(meta))
                    ToolOutcome(content = content)
                }
            }
        }

        "phone_tap" -> {
            val driver = backend.surfaceDriver() ?: return driverUnavailable()
            val longPress = args.optBoolean("long_press", false)
            val wantSnap = args.optBoolean("snapshot", true)
            val refStr = args.optString("ref", "").trim()
            val text = args.optString("text", "").trim()

            val resultText = when {
                refStr.isNotEmpty() -> driver.tapRef(normalizeRef(refStr), longPress = longPress)
                hasNumber(args, "index") -> driver.tapRef("@e${args.getInt("index")}", longPress = longPress)
                text.isNotEmpty() -> driver.tapText(text, exact = false, scroll = false)
                hasNumber(args, "x") && hasNumber(args, "y") ->
                    driver.tapPoint(args.getInt("x"), args.getInt("y"), longPress = longPress)
                else -> return textError("Provide one of: index, ref, text, or x and y.")
            }
            textOk(maybeAppendSnapshot(driver, resultText, wantSnap))
        }

        "phone_type" -> {
            val driver = backend.surfaceDriver() ?: return driverUnavailable()
            val text = args.optString("text", "")
            if (text.isEmpty()) return textError("Missing required parameter: text")
            val refStr = args.optString("ref", "").trim()
            val ref = when {
                refStr.isNotEmpty() -> normalizeRef(refStr)
                hasNumber(args, "index") -> "@e${args.getInt("index")}"
                else -> "@focused"
            }
            val clear = args.optBoolean("clear", false)
            val submit = args.optBoolean("submit", false)
            val wantSnap = args.optBoolean("snapshot", true)
            val resultText = driver.typeInto(ref = ref, text = text, clear = clear, submit = submit)
            textOk(maybeAppendSnapshot(driver, resultText, wantSnap))
        }

        "phone_swipe" -> {
            val driver = backend.surfaceDriver() ?: return driverUnavailable()
            val durationMs = args.optLong("duration_ms", 320L).coerceIn(50L, 3000L)
            val wantSnap = args.optBoolean("snapshot", true)
            val direction = args.optString("direction", "").trim().lowercase(Locale.ROOT)
            val resultText = when {
                hasNumber(args, "x1") && hasNumber(args, "y1") &&
                    hasNumber(args, "x2") && hasNumber(args, "y2") ->
                    driver.swipeCoords(
                        args.getInt("x1"),
                        args.getInt("y1"),
                        args.getInt("x2"),
                        args.getInt("y2"),
                        durationMs,
                    )
                direction in setOf("up", "down", "left", "right") ->
                    driver.swipe(direction, 0.6f, durationMs)
                else -> return textError("Provide either direction (up|down|left|right) or x1, y1, x2, y2.")
            }
            textOk(maybeAppendSnapshot(driver, resultText, wantSnap))
        }

        "phone_scroll_to" -> {
            val driver = backend.surfaceDriver() ?: return driverUnavailable()
            val text = args.optString("text", "").trim()
            if (text.isEmpty()) return textError("Missing required parameter: text")
            val direction = args.optString("direction", "up").trim().lowercase(Locale.ROOT)
                .takeIf { it in setOf("up", "down", "left", "right") } ?: "up"
            val maxSwipes = args.optInt("max_swipes", 6).coerceIn(1, 20)
            val resultText = driver.scrollToText(query = text, direction = direction, maxSwipes = maxSwipes)
            val wantSnap = args.optBoolean("snapshot", false)
            textOk(maybeAppendSnapshot(driver, resultText, wantSnap))
        }

        "phone_key" -> {
            val driver = backend.surfaceDriver() ?: return driverUnavailable()
            val key = args.optString("key", "").trim().lowercase(Locale.ROOT)
            if (key !in setOf("back", "home", "recents", "enter")) {
                return textError("Invalid key '$key'. Expected one of: back, home, recents, enter.")
            }
            val wantSnap = args.optBoolean("snapshot", true)
            val resultText = driver.pressKey(key)
            textOk(maybeAppendSnapshot(driver, resultText, wantSnap))
        }

        "phone_open_app" -> {
            val driver = backend.surfaceDriver() ?: return driverUnavailable()
            val app = args.optString("app", "").trim()
            val settingsPanel = args.optString("settings_panel", "").trim()
            val action = args.optString("action", "").trim()
            val uri = args.optString("uri", "").trim()
            val wantSnap = args.optBoolean("snapshot", true)

            val resultText = when {
                settingsPanel.isNotEmpty() -> driver.openSettingsPanel(settingsPanel)
                uri.isNotEmpty() -> {
                    val isWebUrl = uri.startsWith("http://", ignoreCase = true) ||
                        uri.startsWith("https://", ignoreCase = true)
                    if (isWebUrl && app.isEmpty() && action.isEmpty()) {
                        driver.openUrl(uri)
                    } else {
                        driver.openIntent(uri, packageName = app.ifEmpty { null })
                    }
                }
                app.isNotEmpty() -> driver.openApp(app)
                action.isNotEmpty() -> driver.openIntent(action, packageName = null)
                else -> return textError("Provide at least one of: app, settings_panel, uri, or action.")
            }
            textOk(maybeAppendSnapshot(driver, resultText, wantSnap))
        }

        "phone_clipboard" -> {
            val action = args.optString("action", "read").trim().lowercase(Locale.ROOT)
            val driver = backend.surfaceDriver()
            when (action) {
                "read" -> {
                    val fromDriver = driver?.readClipboard().orEmpty()
                    val value = if (fromDriver.isNotEmpty()) fromDriver else backend.queryData("clipboard", args)
                    textOk(value.ifEmpty { "(clipboard empty)" })
                }
                "write" -> {
                    val text = args.optString("text", "")
                    if (text.isEmpty()) return textError("Missing required parameter: text for clipboard write.")
                    val res = if (driver != null) {
                        driver.writeClipboard(text)
                    } else {
                        backend.queryData("clipboard", args)
                    }
                    textOk(res.ifBlank { "Clipboard updated." })
                }
                else -> textError("Invalid clipboard action '$action'. Expected 'read' or 'write'.")
            }
        }

        "phone_device_info" -> {
            val fromBackend = backend.queryData("device", args).trim()
            val info = if (fromBackend.isNotEmpty() && fromBackend != "{}") {
                fromBackend
            } else {
                backend.surfaceDriver()?.getDeviceInfo()?.trim().takeUnless { it.isNullOrEmpty() } ?: fromBackend.ifEmpty { "{}" }
            }
            textOk(info)
        }

        "phone_ask_user" -> {
            val title = args.optString("title", "").trim()
            if (title.isEmpty()) return textError("Missing required parameter: title")
            val mode = args.optString("mode", "takeover").trim().lowercase(Locale.ROOT)
                .takeIf { it in setOf("takeover", "choice", "input") } ?: "takeover"
            val body = args.optString("body", "")
            val choicesArr = args.optJSONArray("choices")
            val choices = buildList {
                if (choicesArr != null) {
                    for (i in 0 until choicesArr.length()) {
                        val item = choicesArr.optString(i, "").trim()
                        if (item.isNotEmpty()) add(item)
                    }
                }
            }
            val timeoutMs = args.optInt("timeout_sec", 180).coerceIn(5, 600) * 1000L
            val reply = backend.askUser(
                mode = mode,
                title = title,
                body = body,
                choices = choices,
                timeoutMs = timeoutMs,
            )
            textOk(reply)
        }

        "phone_notifications" -> {
            val mode = args.optString("mode", "active").trim().lowercase(Locale.ROOT)
            when (mode) {
                "reply" -> {
                    val key = args.optString("key", "").trim()
                    val replyText = args.optString("reply_text", "")
                    if (key.isEmpty() || replyText.isEmpty()) {
                        return textError("Mode 'reply' requires non-empty 'key' and 'reply_text'.")
                    }
                    val driver = backend.surfaceDriver()
                    val res = if (driver != null) {
                        driver.replyNotification(key, replyText)
                    } else {
                        backend.queryData("notifications", args)
                    }
                    textOk(res)
                }
                "active", "ledger" -> {
                    val res = backend.queryData("notifications", args)
                    if (res.isBlank() && mode == "active") {
                        textOk(backend.surfaceDriver()?.getActiveNotifications() ?: "[]")
                    } else {
                        textOk(res.ifBlank { "[]" })
                    }
                }
                else -> textError("Invalid mode '$mode'. Expected one of: active, ledger, reply.")
            }
        }

        "phone_data" -> {
            val source = args.optString("source", "").trim().lowercase(Locale.ROOT)
            if (source !in setOf("calendar", "contacts", "sms")) {
                return textError("Invalid source '$source'. Expected one of: calendar, contacts, sms.")
            }
            val res = backend.queryData(source, args)
            textOk(res.ifBlank { "[]" })
        }

        "phone_shell" -> {
            val command = args.optString("command", "").trim()
            if (command.isEmpty()) return textError("Missing required parameter: command")
            val res = backend.runShell(command)
            if (res.exitCode != 0) {
                val msg = buildString {
                    append("Exit code ").append(res.exitCode)
                    if (res.output.isNotBlank()) {
                        append('\n').append(res.output.trimEnd())
                    }
                }
                textError(msg)
            } else {
                textOk(res.output.ifEmpty { "(no output)" })
            }
        }

        "memory_read" -> {
            val mem = backend.memory()
            val path = args.optString("path", "").trim()
            if (path.isEmpty()) {
                val files = mem.listFiles(includeScratch = true)
                val out = if (files.isEmpty()) {
                    "(memory empty)"
                } else {
                    files.joinToString("\n") { "/memory/$it" }
                }
                textOk(out)
            } else {
                val text = mem.readText(path)
                textOk(if (text.isEmpty()) "(file empty or not found: $path)" else text)
            }
        }

        "memory_write" -> {
            val mem = backend.memory()
            val path = args.optString("path", "").trim()
            if (path.isEmpty()) return textError("Missing required parameter: path")
            val find = if (args.has("find") && !args.isNull("find")) args.optString("find", "") else ""
            if (find.isNotEmpty()) {
                val replace = args.optString("replace", "")
                val replaceAll = args.optBoolean("replace_all", false)
                val res = mem.editText(path, oldText = find, newText = replace, replaceAll = replaceAll)
                if (res.startsWith("ERROR:")) textError(res) else textOk(res)
            } else if (args.has("content") && !args.isNull("content")) {
                val content = args.getString("content")
                mem.writeText(path, content)
                textOk("Wrote $path (${content.length} chars).")
            } else {
                textError("Provide either 'content' (full write) or 'find' + 'replace' (surgical edit).")
            }
        }

        "memory_search" -> {
            val query = args.optString("query", "").trim()
            if (query.isEmpty()) return textError("Missing required parameter: query")
            val pathPrefix = args.optString("path_prefix", "")
            val maxResults = args.optInt("max_results", 20).coerceIn(1, 100)
            textOk(backend.memory().search(query, pathPrefix = pathPrefix, maxResults = maxResults))
        }

        else -> textError("Unknown tool: $name")
    }

    private fun maybeAppendSnapshot(driver: SurfaceDriver, actionResult: String, wantSnap: Boolean): String {
        if (!wantSnap) return actionResult
        driver.waitFor(ms = 320L)
        val snapText = driver.snapshot(includeAll = false).toCompactText()
        return buildString {
            val base = actionResult.trimEnd()
            if (base.isNotEmpty()) {
                append(base)
                append("\n\n")
            }
            append(snapText)
        }
    }

    private fun normalizeRef(raw: String): String {
        val trimmed = raw.trim()
        return when {
            trimmed.startsWith("@") -> trimmed
            trimmed.startsWith("e", ignoreCase = true) && trimmed.drop(1).all { it.isDigit() } ->
                "@e${trimmed.drop(1)}"
            trimmed.all { it.isDigit() } -> "@e$trimmed"
            else -> "@$trimmed"
        }
    }

    private fun hasNumber(obj: JSONObject, key: String): Boolean {
        if (!obj.has(key) || obj.isNull(key)) return false
        return obj.opt(key) is Number
    }

    private fun driverUnavailable(): ToolOutcome =
        textError("Screen control unavailable: Aato Accessibility Service is not active on the device.")

    private fun textBlock(text: String): JSONObject =
        JSONObject().put("type", "text").put("text", text)

    private fun imageBlock(base64Data: String, mimeType: String): JSONObject =
        JSONObject()
            .put("type", "image")
            .put("data", base64Data)
            .put("mimeType", mimeType)

    private fun textOk(text: String): ToolOutcome =
        ToolOutcome(content = JSONArray().put(textBlock(text)), isError = false)

    private fun textError(message: String): ToolOutcome =
        ToolOutcome(content = JSONArray().put(textBlock(message)), isError = true, errorSummary = message)

    private fun toolOutcomeToJson(outcome: ToolOutcome): JSONObject = JSONObject()
        .put("content", outcome.content)
        .put("isError", outcome.isError)

    private fun jsonRpcResult(id: Any?, result: JSONObject): JSONObject = JSONObject()
        .put("jsonrpc", "2.0")
        .put("id", id ?: JSONObject.NULL)
        .put("result", result)

    private fun jsonRpcError(id: Any?, code: Int, message: String): JSONObject = JSONObject()
        .put("jsonrpc", "2.0")
        .put("id", id ?: JSONObject.NULL)
        .put("error", JSONObject().put("code", code).put("message", message))

    private fun enabledTools(cfg: McpConfig): List<ToolSpec> =
        allTools.filter { isGroupEnabled(it.group, cfg) }

    private fun isGroupEnabled(group: CapabilityGroup, cfg: McpConfig): Boolean = when (group) {
        CapabilityGroup.SCREEN_CONTROL -> cfg.allowScreenControl
        CapabilityGroup.DATA_CONNECTORS -> cfg.allowDataConnectors
        CapabilityGroup.SHELL_AND_MEMORY -> cfg.allowShellAndMemory
    }

    private fun isAuthorized(req: HttpRequest, expectedToken: String): Boolean {
        if (expectedToken.isBlank()) return false
        val authHeader = req.headers["authorization"]?.trim().orEmpty()
        val bearerToken = if (authHeader.regionMatches(0, "Bearer ", 0, 7, ignoreCase = true)) {
            authHeader.substring(7).trim()
        } else {
            null
        }
        val queryToken = req.queryParams["token"]?.trim()
        val candidate = bearerToken?.takeIf { it.isNotEmpty() } ?: queryToken?.takeIf { it.isNotEmpty() } ?: return false
        return MessageDigest.isEqual(
            expectedToken.toByteArray(StandardCharsets.UTF_8),
            candidate.toByteArray(StandardCharsets.UTF_8),
        )
    }

    private fun summarizeCall(toolName: String, args: JSONObject): String {
        val raw = when (toolName) {
            "phone_tap" -> when {
                args.optString("ref", "").isNotBlank() -> args.optString("ref")
                hasNumber(args, "index") -> "@e${args.getInt("index")}"
                args.optString("text", "").isNotBlank() -> "\"${args.optString("text")}\""
                hasNumber(args, "x") && hasNumber(args, "y") -> "(${args.getInt("x")},${args.getInt("y")})"
                else -> ""
            }
            "phone_type" -> "\"${args.optString("text", "").take(40)}\""
            "phone_swipe" -> args.optString("direction", "").ifBlank { "coords" }
            "phone_scroll_to" -> "\"${args.optString("text", "").take(40)}\""
            "phone_key" -> args.optString("key", "")
            "phone_open_app" -> args.optString("app", "")
                .ifBlank { args.optString("settings_panel", "") }
                .ifBlank { args.optString("uri", "") }
                .ifBlank { args.optString("action", "") }
            "phone_clipboard" -> args.optString("action", "read")
            "phone_ask_user" -> "${args.optString("mode", "takeover")}: ${args.optString("title", "")}"
            "phone_notifications" -> args.optString("mode", "active")
            "phone_data" -> args.optString("source", "")
            "phone_shell" -> args.optString("command", "")
            "memory_read" -> args.optString("path", "").ifBlank { "(list)" }
            "memory_write" -> args.optString("path", "")
            "memory_search" -> "\"${args.optString("query", "")}\""
            else -> ""
        }
        return raw.replace('\n', ' ').trim().take(80)
    }

    private fun normalizePath(rawPath: String): String {
        val trimmed = rawPath.trim()
        if (trimmed.isEmpty() || trimmed == "/") return "/"
        return trimmed.trimEnd('/')
    }

    private fun readHttpRequest(input: BufferedInputStream): HttpRequest {
        val requestLine = readAsciiLine(input) ?: throw EOFException("Connection closed before request line")
        if (requestLine.isEmpty()) throw BadRequestException("Empty request line")

        val parts = requestLine.split(' ')
        if (parts.size < 3) throw BadRequestException("Malformed request line: $requestLine")
        val method = parts[0]
        val rawTarget = parts[1]
        val httpVersion = parts[2]

        val qIdx = rawTarget.indexOf('?')
        val path = if (qIdx >= 0) rawTarget.substring(0, qIdx) else rawTarget
        val queryString = if (qIdx >= 0) rawTarget.substring(qIdx + 1) else ""
        val queryParams = parseQueryParams(queryString)

        val headers = LinkedHashMap<String, String>()
        var headerCount = 0
        while (true) {
            val line = readAsciiLine(input) ?: throw EOFException("Unexpected EOF in HTTP headers")
            if (line.isEmpty()) break
            headerCount++
            if (headerCount > MAX_HEADERS) throw BadRequestException("Too many HTTP headers")
            val colon = line.indexOf(':')
            if (colon <= 0) throw BadRequestException("Malformed header line")
            val name = line.substring(0, colon).trim().lowercase(Locale.ROOT)
            val value = line.substring(colon + 1).trim()
            val prev = headers[name]
            headers[name] = if (prev == null) value else "$prev, $value"
        }

        val transferEncoding = headers["transfer-encoding"]?.lowercase(Locale.ROOT).orEmpty()
        val body = when {
            transferEncoding.contains("chunked") -> readChunkedBody(input)
            headers.containsKey("content-length") -> {
                val len = headers["content-length"]?.trim()?.toLongOrNull()
                    ?: throw BadRequestException("Invalid Content-Length")
                if (len < 0) throw BadRequestException("Negative Content-Length")
                if (len > MAX_BODY_BYTES) throw PayloadTooLargeException("Request body exceeds ${MAX_BODY_BYTES / (1024 * 1024)}MB limit")
                readExactBytes(input, len.toInt())
            }
            else -> ByteArray(0)
        }

        return HttpRequest(
            method = method,
            path = path,
            queryParams = queryParams,
            httpVersion = httpVersion,
            headers = headers,
            body = body,
        )
    }

    private fun readAsciiLine(input: BufferedInputStream): String? {
        val baos = ByteArrayOutputStream(128)
        var sawAny = false
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (!sawAny) null else String(baos.toByteArray(), StandardCharsets.ISO_8859_1)
            }
            sawAny = true
            if (b == '\n'.code) {
                val raw = baos.toByteArray()
                val end = if (raw.isNotEmpty() && raw[raw.size - 1] == '\r'.code.toByte()) raw.size - 1 else raw.size
                return String(raw, 0, end, StandardCharsets.ISO_8859_1)
            }
            if (baos.size() >= MAX_HEADER_LINE_BYTES) {
                throw BadRequestException("HTTP header line too long")
            }
            baos.write(b)
        }
    }

    private fun readExactBytes(input: BufferedInputStream, length: Int): ByteArray {
        if (length == 0) return ByteArray(0)
        val out = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val n = input.read(out, offset, length - offset)
            if (n == -1) throw EOFException("Unexpected EOF while reading HTTP body")
            offset += n
        }
        return out
    }

    private fun readChunkedBody(input: BufferedInputStream): ByteArray {
        val out = ByteArrayOutputStream()
        while (true) {
            val sizeLine = readAsciiLine(input) ?: throw EOFException("Unexpected EOF in chunked body")
            val hexSize = sizeLine.substringBefore(';').trim()
            val chunkSize = hexSize.toIntOrNull(16)
                ?: throw BadRequestException("Invalid chunk size: $hexSize")
            if (chunkSize < 0) throw BadRequestException("Negative chunk size")
            if (chunkSize == 0) {
                // Consume optional trailer headers until blank line.
                while (true) {
                    val trailer = readAsciiLine(input) ?: break
                    if (trailer.isEmpty()) break
                }
                break
            }
            if (out.size() + chunkSize > MAX_BODY_BYTES) {
                throw PayloadTooLargeException("Chunked request body exceeds ${MAX_BODY_BYTES / (1024 * 1024)}MB limit")
            }
            val chunk = readExactBytes(input, chunkSize)
            out.write(chunk)
            // Consume trailing CRLF after chunk payload.
            readAsciiLine(input) ?: throw EOFException("Unexpected EOF after chunk payload")
        }
        return out.toByteArray()
    }

    private fun parseQueryParams(query: String): Map<String, String> {
        if (query.isEmpty()) return emptyMap()
        val map = LinkedHashMap<String, String>()
        for (pair in query.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            val rawKey = if (eq >= 0) pair.substring(0, eq) else pair
            val rawVal = if (eq >= 0) pair.substring(eq + 1) else ""
            val key = runCatching { URLDecoder.decode(rawKey, StandardCharsets.UTF_8) }.getOrDefault(rawKey)
            val value = runCatching { URLDecoder.decode(rawVal, StandardCharsets.UTF_8) }.getOrDefault(rawVal)
            map[key] = value
        }
        return map
    }

    private fun writeJsonResponse(
        output: OutputStream,
        statusCode: Int,
        statusText: String,
        body: String,
        extraHeaders: Map<String, String> = emptyMap(),
        closeConnection: Boolean = false,
    ) {
        writeResponse(
            output = output,
            statusCode = statusCode,
            statusText = statusText,
            contentType = "application/json; charset=utf-8",
            bodyBytes = body.toByteArray(StandardCharsets.UTF_8),
            extraHeaders = extraHeaders,
            closeConnection = closeConnection,
        )
    }

    private fun writeResponse(
        output: OutputStream,
        statusCode: Int,
        statusText: String,
        contentType: String?,
        bodyBytes: ByteArray,
        extraHeaders: Map<String, String> = emptyMap(),
        closeConnection: Boolean = false,
    ) {
        val sb = StringBuilder(256)
        sb.append("HTTP/1.1 ").append(statusCode).append(' ').append(statusText).append("\r\n")
        if (contentType != null) {
            sb.append("Content-Type: ").append(contentType).append("\r\n")
        }
        sb.append("Content-Length: ").append(bodyBytes.size).append("\r\n")
        sb.append("Connection: ").append(if (closeConnection) "close" else "keep-alive").append("\r\n")
        appendCorsHeaders(sb)
        for ((k, v) in extraHeaders) {
            sb.append(k).append(": ").append(v).append("\r\n")
        }
        sb.append("\r\n")
        output.write(sb.toString().toByteArray(StandardCharsets.US_ASCII))
        if (bodyBytes.isNotEmpty()) {
            output.write(bodyBytes)
        }
        output.flush()
    }

    private fun appendCorsHeaders(sb: StringBuilder) {
        sb.append("Access-Control-Allow-Origin: *\r\n")
        sb.append("Access-Control-Allow-Methods: GET, POST, DELETE, OPTIONS\r\n")
        sb.append(
            "Access-Control-Allow-Headers: Content-Type, Authorization, Accept, " +
                "Mcp-Session-Id, MCP-Protocol-Version, bypass-tunnel-reminder\r\n",
        )
        sb.append("Access-Control-Expose-Headers: Mcp-Session-Id\r\n")
    }

    private fun buildToolCatalog(): List<ToolSpec> = listOf(
        // Screen Control (11 tools)
        ToolSpec(
            name = "phone_snapshot",
            group = CapabilityGroup.SCREEN_CONTROL,
            description = "Inspect the current Android screen accessibility UI tree (refs like @e1, @e2, bounds, labels, active app). Optionally attach a JPEG screenshot.",
            inputSchema = schemaObj(
                props = linkedMapOf(
                    "include_screenshot" to prop("boolean", "Also capture and attach a JPEG screenshot image block (default false)."),
                    "include_all" to prop("boolean", "Include non-interactive layout nodes (default false)."),
                ),
            ),
        ),
        ToolSpec(
            name = "phone_screenshot",
            group = CapabilityGroup.SCREEN_CONTROL,
            description = "Capture the current Android screen as a JPEG image content block plus dimensions metadata.",
            inputSchema = schemaObj(
                props = linkedMapOf(
                    "max_width" to prop("integer", "Maximum screenshot width in pixels (default 540)."),
                    "quality" to prop("integer", "JPEG quality 20..100 (default 75)."),
                ),
            ),
        ),
        ToolSpec(
            name = "phone_tap",
            group = CapabilityGroup.SCREEN_CONTROL,
            description = "Tap an element by 1-based snapshot index (e.g. 1 for @e1), explicit ref, visible text, or x/y coordinates.",
            inputSchema = schemaObj(
                props = linkedMapOf(
                    "index" to prop("integer", "1-based element index from phone_snapshot (maps to @e<index>)."),
                    "ref" to prop("string", "Optional explicit element ref such as @e1."),
                    "text" to prop("string", "Visible text or content description to tap."),
                    "x" to prop("integer", "Normalized (0..1000) or pixel X coordinate."),
                    "y" to prop("integer", "Normalized (0..1000) or pixel Y coordinate."),
                    "long_press" to prop("boolean", "Perform a long press instead of a tap (default false)."),
                    "snapshot" to prop("boolean", "Return an updated UI snapshot after tapping (default true)."),
                ),
            ),
        ),
        ToolSpec(
            name = "phone_type",
            group = CapabilityGroup.SCREEN_CONTROL,
            description = "Type text into a specific element index/ref or the currently focused input field.",
            inputSchema = schemaObj(
                props = linkedMapOf(
                    "text" to prop("string", "Text to enter."),
                    "index" to prop("integer", "Optional 1-based element index from phone_snapshot (defaults to focused input)."),
                    "ref" to prop("string", "Optional explicit element ref such as @e3."),
                    "clear" to prop("boolean", "Clear existing text before typing (default false)."),
                    "submit" to prop("boolean", "Press Enter / IME action after typing (default false)."),
                    "snapshot" to prop("boolean", "Return an updated UI snapshot after typing (default true)."),
                ),
                required = listOf("text"),
            ),
        ),
        ToolSpec(
            name = "phone_swipe",
            group = CapabilityGroup.SCREEN_CONTROL,
            description = "Swipe in a cardinal direction or between explicit coordinates.",
            inputSchema = schemaObj(
                props = linkedMapOf(
                    "direction" to propEnum("string", listOf("up", "down", "left", "right"), "Swipe direction."),
                    "x1" to prop("integer", "Start X coordinate."),
                    "y1" to prop("integer", "Start Y coordinate."),
                    "x2" to prop("integer", "End X coordinate."),
                    "y2" to prop("integer", "End Y coordinate."),
                    "duration_ms" to prop("integer", "Gesture duration in milliseconds (default 320)."),
                    "snapshot" to prop("boolean", "Return an updated UI snapshot after swiping (default true)."),
                ),
            ),
        ),
        ToolSpec(
            name = "phone_scroll_to",
            group = CapabilityGroup.SCREEN_CONTROL,
            description = "Scroll until an element containing the requested text appears on screen.",
            inputSchema = schemaObj(
                props = linkedMapOf(
                    "text" to prop("string", "Target text to scroll into view."),
                    "direction" to propEnum("string", listOf("up", "down", "left", "right"), "Swipe direction while scrolling (default up)."),
                    "max_swipes" to prop("integer", "Maximum number of swipes (default 6)."),
                ),
                required = listOf("text"),
            ),
        ),
        ToolSpec(
            name = "phone_key",
            group = CapabilityGroup.SCREEN_CONTROL,
            description = "Press a system navigation or IME key.",
            inputSchema = schemaObj(
                props = linkedMapOf(
                    "key" to propEnum("string", listOf("back", "home", "recents", "enter"), "Key to press."),
                    "snapshot" to prop("boolean", "Return an updated UI snapshot after pressing the key (default true)."),
                ),
                required = listOf("key"),
            ),
        ),
        ToolSpec(
            name = "phone_open_app",
            group = CapabilityGroup.SCREEN_CONTROL,
            description = "Launch an installed app by name/package, open a system settings panel, or open a URL/deep-link intent.",
            inputSchema = schemaObj(
                props = linkedMapOf(
                    "app" to prop("string", "App display name or Android package name."),
                    "settings_panel" to prop("string", "Settings panel: wifi, bt, battery, location, display, app, notif, sound, accessibility."),
                    "action" to prop("string", "Intent action or URI."),
                    "uri" to prop("string", "Web URL or deep-link URI."),
                    "snapshot" to prop("boolean", "Return an updated UI snapshot after launching (default true)."),
                ),
            ),
        ),
        ToolSpec(
            name = "phone_clipboard",
            group = CapabilityGroup.SCREEN_CONTROL,
            description = "Read from or write to the Android clipboard.",
            inputSchema = schemaObj(
                props = linkedMapOf(
                    "action" to propEnum("string", listOf("read", "write"), "Clipboard operation."),
                    "text" to prop("string", "Text to copy to clipboard when action is 'write'."),
                ),
                required = listOf("action"),
            ),
        ),
        ToolSpec(
            name = "phone_device_info",
            group = CapabilityGroup.SCREEN_CONTROL,
            description = "Read device status metadata (battery, charging, connectivity, model, Android version).",
            inputSchema = schemaObj(props = emptyMap()),
        ),
        ToolSpec(
            name = "phone_ask_user",
            group = CapabilityGroup.SCREEN_CONTROL,
            description = "Prompt the user on-device for approval, takeover (logins/payments/OTP), multiple choice, or free-text input.",
            inputSchema = schemaObj(
                props = linkedMapOf(
                    "mode" to propEnum("string", listOf("takeover", "choice", "input"), "Prompt mode (default takeover)."),
                    "title" to prop("string", "Short prompt title shown to the user."),
                    "body" to prop("string", "Detailed context explaining what is needed."),
                    "choices" to JSONObject()
                        .put("type", "array")
                        .put("items", JSONObject().put("type", "string"))
                        .put("description", "Choice labels when mode is 'choice'."),
                    "timeout_sec" to prop("integer", "Seconds to wait for user response (default 180)."),
                ),
                required = listOf("title"),
            ),
        ),

        // Data Connectors (2 tools)
        ToolSpec(
            name = "phone_notifications",
            group = CapabilityGroup.DATA_CONNECTORS,
            description = "Read active notifications, search the local notification ledger, or send an inline notification reply.",
            inputSchema = schemaObj(
                props = linkedMapOf(
                    "mode" to propEnum("string", listOf("active", "ledger", "reply"), "Operation mode (default active)."),
                    "limit" to prop("integer", "Maximum notifications to return (default 25)."),
                    "query" to prop("string", "Optional keyword filter."),
                    "key" to prop("string", "Notification key when mode is 'reply'."),
                    "reply_text" to prop("string", "Inline reply text when mode is 'reply'."),
                ),
            ),
        ),
        ToolSpec(
            name = "phone_data",
            group = CapabilityGroup.DATA_CONNECTORS,
            description = "Query opt-in on-device personal data connectors (calendar events, contacts, or SMS messages).",
            inputSchema = schemaObj(
                props = linkedMapOf(
                    "source" to propEnum("string", listOf("calendar", "contacts", "sms"), "Data connector source."),
                    "query" to prop("string", "Optional search filter."),
                    "days" to prop("integer", "Lookahead/lookback days for calendar or SMS (default 7)."),
                    "limit" to prop("integer", "Maximum items to return (default 30)."),
                ),
                required = listOf("source"),
            ),
        ),

        // Shell & Memory (4 tools)
        ToolSpec(
            name = "phone_shell",
            group = CapabilityGroup.SHELL_AND_MEMORY,
            description = "Run a Unix shell pipeline inside Aato's sandboxed `/memory/` workspace.",
            inputSchema = schemaObj(
                props = linkedMapOf(
                    "command" to prop("string", "Shell command to execute."),
                ),
                required = listOf("command"),
            ),
        ),
        ToolSpec(
            name = "memory_read",
            group = CapabilityGroup.SHELL_AND_MEMORY,
            description = "List all files in `/memory/` when path is omitted, or read the UTF-8 contents of a specific `/memory/` file.",
            inputSchema = schemaObj(
                props = linkedMapOf(
                    "path" to prop("string", "Optional relative or `/memory/...` path. Omit to list memory files."),
                ),
            ),
        ),
        ToolSpec(
            name = "memory_write",
            group = CapabilityGroup.SHELL_AND_MEMORY,
            description = "Write a file under `/memory/` (full overwrite via `content`) or perform a surgical search-and-replace via `find` + `replace`.",
            inputSchema = schemaObj(
                props = linkedMapOf(
                    "path" to prop("string", "Target path under `/memory/` (e.g. `notes/todo.md`)."),
                    "content" to prop("string", "Full file content to write atomically."),
                    "find" to prop("string", "Exact existing text to replace surgically."),
                    "replace" to prop("string", "Replacement text when `find` is provided."),
                    "replace_all" to prop("boolean", "Replace all occurrences when using `find` (default false)."),
                ),
                required = listOf("path"),
            ),
        ),
        ToolSpec(
            name = "memory_search",
            group = CapabilityGroup.SHELL_AND_MEMORY,
            description = "Case-insensitive full-text search across `/memory/` files.",
            inputSchema = schemaObj(
                props = linkedMapOf(
                    "query" to prop("string", "Search query string."),
                    "path_prefix" to prop("string", "Optional subdirectory filter such as `notes/` or `ledger/`."),
                    "max_results" to prop("integer", "Maximum matching lines to return (default 20)."),
                ),
                required = listOf("query"),
            ),
        ),
    )

    private fun schemaObj(
        props: Map<String, JSONObject>,
        required: List<String> = emptyList(),
    ): JSONObject {
        val properties = JSONObject()
        for ((k, v) in props) {
            properties.put(k, v)
        }
        val schema = JSONObject()
            .put("type", "object")
            .put("properties", properties)
        if (required.isNotEmpty()) {
            schema.put("required", JSONArray(required))
        }
        return schema
    }

    private fun prop(type: String, description: String): JSONObject =
        JSONObject().put("type", type).put("description", description)

    private fun propEnum(type: String, values: List<String>, description: String): JSONObject =
        JSONObject()
            .put("type", type)
            .put("enum", JSONArray(values))
            .put("description", description)

    private inner class DaemonThreadFactory(private val prefix: String) : ThreadFactory {
        override fun newThread(r: Runnable): Thread {
            val t = Thread(r, "$prefix-${workerSeq.incrementAndGet()}")
            t.isDaemon = true
            return t
        }
    }
}
