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
    val version: String = "1.8.0",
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
    val screenshot: SurfaceDriver.ScreenshotData? = null,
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
 *
 * Exposes a single minimalist CLI tool (`cli`) that accepts one `command` string and executes it
 * through aato's on-device CLI (`phone ...`, `data ...`, `ask ...`, `json ...`, and sandboxed
 * `/memory/` shell pipelines), respecting per-capability safety toggles and returning JPEG
 * screenshots natively as MCP image blocks.
 */
class McpServer(
    initialConfig: McpConfig,
    private val backend: McpBackend,
    @Volatile var onCallStarted: ((String) -> Unit)? = null,
    @Volatile var onCallFinished: ((McpCallEvent) -> Unit)? = null,
) {
    companion object {
        const val PROTOCOL_VERSION = "2025-03-26"
        const val CLI_TOOL_NAME = "cli"
        private const val MAX_WORKERS = 12
        private const val SOCKET_READ_TIMEOUT_MS = 30_000
        private const val MAX_BODY_BYTES = 4 * 1024 * 1024
        private const val MAX_HEADER_LINE_BYTES = 16 * 1024
        private const val MAX_HEADERS = 128
        private const val SSE_PING_INTERVAL_MS = 15_000L
        private const val MAX_RECENT_CALLS = 100
        private const val SERVER_INSTRUCTIONS =
            "aato on-device Android autonomous agent MCP server. Call the single `cli` tool with a command string " +
                "(`phone snap`, `phone screenshot`, `phone tap @e1 --snap`, `phone type @e2 \"text\" --submit --snap`, " +
                "`phone open \"Gmail\" --snap`, `data calendar`, `history list`, `history search \"...\"`, `history tools`, " +
                "`ask --mode takeover --title \"Enter PIN\"`, or Unix pipes over /memory/)."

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
        for (client in activeSockets) {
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
        if (toolName != CLI_TOOL_NAME) {
            return jsonRpcError(id, -32602, "Unknown tool: $toolName. Use '$CLI_TOOL_NAME' with a command string.")
        }

        val cfg = configRef.get()
        val command = args.optString("command", "").trim()
        val callId = id?.toString()?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()
        val startedAt = System.currentTimeMillis()
        val summary = command.replace('\n', ' ').trim().take(80)

        if (command.isEmpty()) {
            val err = "Missing required parameter: command"
            recordCall(McpCallEvent(callId, startedAt, CLI_TOOL_NAME, summary, 0L, false, err))
            return jsonRpcResult(id, toolOutcomeToJson(textError(err)))
        }

        val deniedGroup = findDisallowedCapability(command, cfg)
        if (deniedGroup != null) {
            val msg = "Command blocked in aato MCP settings (${deniedGroup.label} is off)."
            recordCall(McpCallEvent(callId, startedAt, CLI_TOOL_NAME, summary, 0L, false, msg))
            return jsonRpcResult(id, toolOutcomeToJson(textError(msg)))
        }

        runCatching { onCallStarted?.invoke(summary.ifEmpty { CLI_TOOL_NAME }) }
        val currentThread = Thread.currentThread()
        activeCallThreads[callId] = currentThread

        val outcome = try {
            executeCliCommand(command)
        } catch (_: InterruptedException) {
            Thread.interrupted()
            textError("Command was cancelled.")
        } catch (t: Throwable) {
            textError("CLI command failed: ${t.message ?: t.javaClass.simpleName}")
        } finally {
            activeCallThreads.remove(callId)
            Thread.interrupted()
        }

        val durationMs = (System.currentTimeMillis() - startedAt).coerceAtLeast(0L)
        recordCall(
            McpCallEvent(
                id = callId,
                timestampMs = startedAt,
                tool = CLI_TOOL_NAME,
                summary = summary,
                durationMs = durationMs,
                ok = !outcome.isError,
                error = if (outcome.isError) outcome.errorSummary else "",
            ),
        )
        return jsonRpcResult(id, toolOutcomeToJson(outcome))
    }

    private fun executeCliCommand(command: String): ToolOutcome {
        val segments = splitShellSegments(command)
        val firstTokens = segments.mapNotNull { leadingCommandToken(it) }

        // Direct on-device approval / takeover prompt verb: `ask ...`
        if (segments.size == 1 && firstTokens.firstOrNull() == "ask") {
            return executeAskCli(segments.first())
        }

        // Ensure Accessibility Service is connected before running any `phone ...` command
        if (firstTokens.any { it == "phone" } && backend.surfaceDriver() == null) {
            return textError("Screen control unavailable: aato Accessibility Service is not active on the device.")
        }

        val res = backend.runShell(command)
        val shot = res.screenshot
        if (res.exitCode != 0) {
            val msg = buildString {
                append("Exit code ").append(res.exitCode)
                if (res.output.isNotBlank()) {
                    append('\n').append(res.output.trimEnd())
                }
            }
            return textError(msg)
        }

        if (shot != null && !shot.isFlagSecureBlack && shot.base64.isNotBlank()) {
            val mime = shot.mimeType.ifBlank { "image/jpeg" }
            val text = res.output.trim().ifEmpty { "Screenshot captured (${shot.width}x${shot.height}, $mime)." }
            val content = JSONArray()
                .put(imageBlock(shot.base64, mime))
                .put(textBlock(text))
            return ToolOutcome(content = content, isError = false)
        }

        return textOk(res.output.ifEmpty { "(no output)" })
    }

    private fun executeAskCli(rawCmd: String): ToolOutcome {
        val tokens = tokenizeShellArgs(rawCmd).drop(1)
        if (tokens.isEmpty()) {
            return textError("Usage: ask [--mode takeover|choice|input] [--title \"...\"] [--body \"...\"] [--choices \"A,B\"] [--timeout 180]")
        }
        var mode = "takeover"
        var title = ""
        var body = ""
        val choices = mutableListOf<String>()
        var timeoutSec = 180
        val positional = mutableListOf<String>()

        var i = 0
        while (i < tokens.size) {
            when (val tok = tokens[i]) {
                "--mode" -> if (i + 1 < tokens.size) mode = tokens[++i].lowercase(Locale.ROOT)
                "--title" -> if (i + 1 < tokens.size) title = tokens[++i]
                "--body" -> if (i + 1 < tokens.size) body = tokens[++i]
                "--choices" -> if (i + 1 < tokens.size) {
                    choices.addAll(tokens[++i].split(',').map { it.trim() }.filter { it.isNotEmpty() })
                }
                "--timeout" -> if (i + 1 < tokens.size) {
                    timeoutSec = tokens[++i].toIntOrNull() ?: timeoutSec
                }
                else -> positional.add(tok)
            }
            i++
        }

        if (title.isBlank() && positional.isNotEmpty()) {
            title = positional.joinToString(" ")
        }
        if (title.isBlank()) {
            return textError("Missing required title for `ask`.")
        }
        val safeMode = mode.takeIf { it in setOf("takeover", "choice", "input") } ?: "takeover"
        val reply = backend.askUser(
            mode = safeMode,
            title = title,
            body = body,
            choices = choices,
            timeoutMs = timeoutSec.coerceIn(5, 600) * 1000L,
        )
        return textOk(reply)
    }

    private fun findDisallowedCapability(command: String, cfg: McpConfig): CapabilityGroup? {
        val segments = splitShellSegments(command)
        if (segments.isEmpty()) return null
        for (seg in segments) {
            val verb = leadingCommandToken(seg) ?: continue
            val group = when (verb) {
                "phone", "ask" -> CapabilityGroup.SCREEN_CONTROL
                "data" -> CapabilityGroup.DATA_CONNECTORS
                else -> CapabilityGroup.SHELL_AND_MEMORY
            }
            if (!isGroupEnabled(group, cfg)) {
                return group
            }
        }
        return null
    }

    /** Splits a shell command string on top-level `&&`, `||`, `;`, `|`, and `\n` outside quotes. */
    private fun splitShellSegments(command: String): List<String> {
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        var inSingle = false
        var inDouble = false
        var escape = false
        var i = 0
        while (i < command.length) {
            val ch = command[i]
            if (escape) {
                cur.append(ch)
                escape = false
                i++
                continue
            }
            if (ch == '\\' && !inSingle) {
                cur.append(ch)
                escape = true
                i++
                continue
            }
            if (ch == '\'' && !inDouble) {
                inSingle = !inSingle
                cur.append(ch)
                i++
                continue
            }
            if (ch == '"' && !inSingle) {
                inDouble = !inDouble
                cur.append(ch)
                i++
                continue
            }
            if (!inSingle && !inDouble) {
                val twoChar = if (i + 1 < command.length) command.substring(i, i + 2) else ""
                if (twoChar == "&&" || twoChar == "||") {
                    val seg = cur.toString().trim()
                    if (seg.isNotEmpty()) out.add(seg)
                    cur.setLength(0)
                    i += 2
                    continue
                }
                if (ch == ';' || ch == '|' || ch == '\n') {
                    val seg = cur.toString().trim()
                    if (seg.isNotEmpty()) out.add(seg)
                    cur.setLength(0)
                    i++
                    continue
                }
            }
            cur.append(ch)
            i++
        }
        val tail = cur.toString().trim()
        if (tail.isNotEmpty()) out.add(tail)
        return out
    }

    private fun leadingCommandToken(segment: String): String? {
        val tokens = tokenizeShellArgs(segment)
        for (tok in tokens) {
            // Skip leading VAR=value env assignments
            if (tok.contains('=') && !tok.startsWith("-") && !tok.startsWith("=") &&
                tok.substringBefore('=').all { it.isLetterOrDigit() || it == '_' }
            ) {
                continue
            }
            return tok.substringAfterLast('/').lowercase(Locale.ROOT)
        }
        return null
    }

    private fun tokenizeShellArgs(line: String): List<String> {
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        var inSingle = false
        var inDouble = false
        var escape = false
        var hasToken = false
        for (ch in line) {
            if (escape) {
                cur.append(ch)
                escape = false
                hasToken = true
                continue
            }
            if (ch == '\\' && !inSingle) {
                escape = true
                hasToken = true
                continue
            }
            if (ch == '\'' && !inDouble) {
                inSingle = !inSingle
                hasToken = true
                continue
            }
            if (ch == '"' && !inSingle) {
                inDouble = !inDouble
                hasToken = true
                continue
            }
            if (ch.isWhitespace() && !inSingle && !inDouble) {
                if (hasToken) {
                    out.add(cur.toString())
                    cur.setLength(0)
                    hasToken = false
                }
                continue
            }
            cur.append(ch)
            hasToken = true
        }
        if (hasToken) out.add(cur.toString())
        return out
    }

    private fun enabledTools(cfg: McpConfig): List<ToolSpec> {
        if (!cfg.allowScreenControl && !cfg.allowDataConnectors && !cfg.allowShellAndMemory) {
            return emptyList()
        }
        return listOf(buildCliToolSpec(cfg))
    }

    private fun buildCliToolSpec(cfg: McpConfig): ToolSpec {
        val sections = mutableListOf<String>()
        if (cfg.allowScreenControl) {
            sections.add(
                "Screen (`phone` & `ask`): " +
                    "phone state | phone snap [--all] | phone find <query> | phone screenshot [--width 540] [--quality 75] | " +
                    "phone tap <@ref|x y> [--snap] | phone click <@ref> [--snap] | phone longpress <@ref|x y> [--snap] | " +
                    "phone tap_text <query> [--exact] [--scroll] [--snap] | phone type <@ref|@focused> <text> [--clear] [--submit] [--snap] | " +
                    "phone swipe [@ref] <up|down|left|right|x1 y1 x2 y2> [--snap] | phone scroll [@ref] <down|up|left|right> [--snap] | " +
                    "phone scroll_to [@ref] <query> [--dir down|up|left|right] [--max 5] | phone key <back|home|recents|enter> [--snap] | " +
                    "phone open <app|pkg|url> [--snap] | phone settings <wifi|bt|battery|location|display|app|notif|sound|accessibility> | " +
                    "phone clipboard [get|set <text>] | phone notif_reply <key> <text> | phone apps [query] | phone wait <ms|--text \"...\"|--app <pkg>> | " +
                    "ask --mode <takeover|choice|input> --title \"...\" [--body \"...\"] [--choices \"A,B\"]"
            )
        }
        if (cfg.allowDataConnectors) {
            sections.add(
                "Data (`data`): data notifications [--since 7d] [--query \"...\"] | data active_notifs | " +
                    "data calendar [--days 14] | data contacts [query] | data sms [--limit 40] [--query \"...\"] | data clipboard | data device"
            )
        }
        if (cfg.allowShellAndMemory) {
            sections.add(
                "Shell, History & Memory: `history list [--since 24h]`, `history show <chatId|latest> [--tools] [--raw]`, " +
                    "`history search <query> [--chat <id>] [--tools-only]`, `history tools [--since 24h]`, `history recent [--since 24h]`, " +
                    "plus Unix pipelines (`ls`, `cat`, `grep`, `awk`, `sed`, `json count`, `json sum <field>`) rooted at `/memory/`."
            )
        }
        val desc = "Execute an aato CLI command string on the Android device. Supports `&&` chains and pipes; `phone screenshot` returns an image block.\n" +
            sections.joinToString("\n")

        return ToolSpec(
            name = CLI_TOOL_NAME,
            description = desc,
            inputSchema = schemaObj(
                props = linkedMapOf(
                    "command" to prop(
                        "string",
                        "aato CLI command string to execute (e.g. `phone snap`, `phone open \"Gmail\" --snap`, `data calendar`, `ls /memory`).",
                    ),
                ),
                required = listOf("command"),
            ),
        )
    }

    private fun isGroupEnabled(group: CapabilityGroup, cfg: McpConfig): Boolean = when (group) {
        CapabilityGroup.SCREEN_CONTROL -> cfg.allowScreenControl
        CapabilityGroup.DATA_CONNECTORS -> cfg.allowDataConnectors
        CapabilityGroup.SHELL_AND_MEMORY -> cfg.allowShellAndMemory
    }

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
            val key = runCatching { URLDecoder.decode(rawKey, StandardCharsets.UTF_8.name()) }.getOrDefault(rawKey)
            val value = runCatching { URLDecoder.decode(rawVal, StandardCharsets.UTF_8.name()) }.getOrDefault(rawVal)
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

    private inner class DaemonThreadFactory(private val prefix: String) : ThreadFactory {
        override fun newThread(r: Runnable): Thread {
            val t = Thread(r, "$prefix-${workerSeq.incrementAndGet()}")
            t.isDaemon = true
            return t
        }
    }
}
