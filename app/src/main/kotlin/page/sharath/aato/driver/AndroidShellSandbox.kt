package page.sharath.aato.driver

import android.content.Context
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import page.sharath.aato.AatoApp
import page.sharath.aato.core.ChatHistoryCli
import page.sharath.aato.core.MidChainGuard
import page.sharath.aato.core.PhoneCli
import page.sharath.aato.core.SandboxExecutor
import page.sharath.aato.core.ShellCommandParser
import page.sharath.aato.core.ShellIpcBridge
import page.sharath.aato.core.SurfaceDriver
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * On-device shell sandbox powered by Android's native `/system/bin/sh` + `toybox`
 * (`awk`, `sed`, `grep`, `sort`, `cut`, `find`, etc.) with zero WebView/V8 crash risk
 * and real Linux SELinux confinement (`u:r:untrusted_app`).
 *
 * Exposes `phone`, `data`, and `json` commands both as zero-overhead fast-paths and as POSIX shims
 * over a token-authenticated localhost socket with framed `EXIT:<code>\n` propagation so pipelines
 * (`data notifications | json count`) and `&&`/`||` chains behave identically to native binaries.
 */
class AndroidShellSandbox(
    private val context: Context,
    private val driver: SurfaceDriver,
) : SandboxExecutor {
    companion object {
        private const val TAG = "AndroidShellSandbox"
        private const val MAX_IPC_STDIN_BYTES = ShellIpcBridge.DEFAULT_MAX_STDIN_BYTES
        private const val IPC_SOCKET_TIMEOUT_MS = 25_000

        private data class ToolProbe(
            val ncCmd: String?,
            val base64Cmd: String?,
            val fractionalSleep: Boolean,
        )

        @Volatile
        private var cachedProbe: ToolProbe? = null

        private fun probeShellTools(): ToolProbe {
            cachedProbe?.let { return it }
            val toyboxApplets = runCatching {
                val p = ProcessBuilder("/system/bin/toybox", "--list").start()
                val out = BufferedReader(InputStreamReader(p.inputStream, StandardCharsets.UTF_8)).readText()
                p.waitFor(2, TimeUnit.SECONDS)
                out.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            }.getOrDefault(emptySet())

            val ncCmd = when {
                "nc" in toyboxApplets -> "toybox nc"
                File("/system/bin/nc").canExecute() -> "/system/bin/nc"
                else -> null
            }
            val base64Cmd = when {
                "base64" in toyboxApplets -> "toybox base64"
                File("/system/bin/base64").canExecute() -> "/system/bin/base64"
                else -> null
            }
            val fractionalSleep = runCatching {
                val p = ProcessBuilder("/system/bin/sh", "-c", "sleep 0.01").start()
                p.waitFor(2, TimeUnit.SECONDS) && p.exitValue() == 0
            }.getOrDefault(false)

            val probe = ToolProbe(ncCmd = ncCmd, base64Cmd = base64Cmd, fractionalSleep = fractionalSleep)
            cachedProbe = probe
            Log.i(TAG, "Shell IPC probe: nc=${probe.ncCmd ?: "none"}, base64=${probe.base64Cmd ?: "none"}, fractionalSleep=${probe.fractionalSleep}")
            return probe
        }
    }

    private val memoryDir = File(context.filesDir, "memory").apply { mkdirs() }
    private val chatsDir = File(context.filesDir, "chats").apply { mkdirs() }
    private val ipcToken = UUID.randomUUID().toString().replace("-", "")
    private val ipcPool = Executors.newCachedThreadPool()
    private val pendingShot = AtomicReference<SurfaceDriver.ScreenshotData?>(null)
    private val activeProcess = AtomicReference<Process?>(null)
    private val cancelled = AtomicBoolean(false)
    private val toolProbe = probeShellTools()
    private val useFileDropIpc = toolProbe.ncCmd == null || toolProbe.base64Cmd == null

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var ipcPort: Int = -1

    private var fileIpcBridge: ShellIpcBridge? = null

    init {
        if (useFileDropIpc) {
            startFileIpcBridge()
        } else {
            startIpcBridge()
        }
    }

    override fun exec(command: String): SandboxExecutor.ExecResult {
        val trimmed = command.trim()
        if (trimmed.isEmpty()) return SandboxExecutor.ExecResult("")
        cancelled.set(false)
        pendingShot.set(null)

        // Fast-path single `phone`/`data` calls AND simple `&&` chains of `phone`/`data` calls with zero subprocess overhead!
        tryFastPathChain(trimmed)?.let { return it }

        // Rewrite `/memory` references to actual app-private memoryDir cleanly
        val rewritten = trimmed.replace("/memory/", "${memoryDir.absolutePath}/")
            .replace(Regex("(?<=\\s|^)/memory(?=\\s|$)"), memoryDir.absolutePath)

        // Define phone/data/json as in-memory POSIX shell functions (100% W^X SELinux compliant on Android 15/16!)
        val script = buildShellPreamble() + "\n" + rewritten

        val pb = ProcessBuilder("/system/bin/sh", "-c", script).apply {
            directory(memoryDir)
            environment()["HOME"] = memoryDir.absolutePath
            environment()["TMPDIR"] = context.cacheDir.absolutePath
            environment()["AATO_MEMORY"] = memoryDir.absolutePath
            environment()["AATO_CHATS"] = chatsDir.absolutePath
            environment()["AATO_IPC_PORT"] = ipcPort.toString()
            environment()["AATO_IPC_TOKEN"] = ipcToken
            fileIpcBridge?.let { environment()["AATO_IPC_DIR"] = it.ipcDir.absolutePath }
            environment()["PATH"] = "/system/bin:/system/xbin"
        }

        val activeGuard = fileIpcBridge?.acquireActiveWindow()
        try {
            val proc = pb.start()
            activeProcess.set(proc)
            val stdoutBuf = ByteArrayOutputStream()
            val stderrBuf = ByteArrayOutputStream()
            val tOut = Thread { runCatching { proc.inputStream.copyTo(stdoutBuf) } }.apply { start() }
            val tErr = Thread { runCatching { proc.errorStream.copyTo(stderrBuf) } }.apply { start() }

            val finished = try {
                proc.waitFor(45, TimeUnit.SECONDS)
            } finally {
                activeProcess.compareAndSet(proc, null)
            }
            if (!finished) {
                proc.destroyForcibly()
            }
            tOut.join(1000)
            tErr.join(1000)

            val code = if (finished) proc.exitValue() else 124
            val outStr = stdoutBuf.toString(StandardCharsets.UTF_8.name())
            val errStr = stderrBuf.toString(StandardCharsets.UTF_8.name()) +
                if (!finished) "\nCommand timed out after 45s" else ""
            return SandboxExecutor.ExecResult(
                stdout = outStr,
                stderr = errStr,
                exitCode = code,
                screenshot = pendingShot.getAndSet(null),
            )
        } finally {
            runCatching { activeGuard?.close() }
        }
    }

    override fun cancelActive() {
        cancelled.set(true)
        activeProcess.getAndSet(null)?.let { p ->
            runCatching { p.destroyForcibly() }
        }
    }

    fun close() {
        cancelActive()
        runCatching { serverSocket?.close() }
        runCatching { fileIpcBridge?.close() }
        ipcPool.shutdownNow()
    }

    private fun startFileIpcBridge() {
        val dir = File(context.cacheDir, "aato_ipc_${ipcToken.take(12)}")
        fileIpcBridge = ShellIpcBridge(
            ipcDir = dir,
            ipcToken = ipcToken,
            maxStdinBytes = MAX_IPC_STDIN_BYTES,
        ) { req ->
            val res = dispatchIpcTool(req.tool, req.args, req.stdin)
            res.screenshot?.let { pendingShot.set(it) }
            val outText = if (res.exitCode == 0) res.stdout else (res.stdout + res.stderr)
            ShellIpcBridge.Response(exitCode = res.exitCode, output = outText)
        }
    }

    private fun startIpcBridge() {
        val ss = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        serverSocket = ss
        ipcPort = ss.localPort
        ipcPool.execute {
            while (!ss.isClosed) {
                val client = try {
                    ss.accept()
                } catch (_: Throwable) {
                    if (ss.isClosed) break
                    continue
                }
                ipcPool.execute {
                    runCatching { handleIpcClient(client) }
                }
            }
        }
    }

    private fun dispatchIpcTool(
        tool: String,
        args: List<String>,
        stdin: String,
    ): SandboxExecutor.ExecResult = when (tool) {
        "phone" -> PhoneCli.dispatchPhone(driver, args)
        "data" -> PhoneCli.dispatchData(driver, args)
        "history" -> dispatchHistory(args)
        "json" -> PhoneCli.dispatchJson(args, stdin)
        else -> SandboxExecutor.ExecResult("", "Unknown tool: $tool\n", 1)
    }

    private fun handleIpcClient(sock: Socket) {
        sock.soTimeout = IPC_SOCKET_TIMEOUT_MS
        sock.use { s ->
            val reader = BufferedReader(InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8))
            val reqLine = reader.readLine() ?: return
            val obj = runCatching { JSONObject(reqLine) }.getOrNull() ?: return
            if (obj.optString("token") != ipcToken) return
            val tool = obj.optString("tool")
            val argsArr = obj.optJSONArray("args") ?: JSONArray()
            val args = buildList {
                for (i in 0 until argsArr.length()) add(argsArr.optString(i))
            }
            val stdin = when {
                obj.has("stdinB64") -> decodeBoundedStdin(obj.optString("stdinB64", ""))
                else -> obj.optString("stdin", "")
            }
            val res = dispatchIpcTool(tool, args, stdin)
            res.screenshot?.let { pendingShot.set(it) }
            val outText = if (res.exitCode == 0) res.stdout else (res.stdout + res.stderr)
            val framed = "EXIT:${res.exitCode}\n$outText"
            s.getOutputStream().write(framed.toByteArray(StandardCharsets.UTF_8))
            s.getOutputStream().flush()
        }
    }

    private fun decodeBoundedStdin(b64: String): String {
        if (b64.isBlank()) return ""
        return runCatching {
            val decoded = Base64.decode(b64, Base64.DEFAULT)
            val len = decoded.size.coerceAtMost(MAX_IPC_STDIN_BYTES)
            String(decoded, 0, len, StandardCharsets.UTF_8)
        }.getOrDefault("")
    }

    private fun buildShellPreamble(): String = ShellIpcBridge.buildShellPreamble(
        useFileDrop = useFileDropIpc,
        ncCmd = toolProbe.ncCmd ?: "toybox nc",
        base64Cmd = toolProbe.base64Cmd ?: "toybox base64",
        fractionalSleepSupported = toolProbe.fractionalSleep,
        maxStdinBytes = MAX_IPC_STDIN_BYTES,
    )

    private fun tryFastPathChain(cmd: String): SandboxExecutor.ExecResult? {
        val chain = ShellCommandParser.parseFastPathChain(cmd) ?: return null
        val parts = chain.segments
        val parsed = chain.tokens

        val outBuf = StringBuilder()
        val errBuf = StringBuilder()
        var lastShot: SurfaceDriver.ScreenshotData? = null
        for ((idx, tokens) in parsed.withIndex()) {
            if (cancelled.get()) {
                return SandboxExecutor.ExecResult(outBuf.toString(), errBuf.toString() + "Cancelled\n", 130, lastShot)
            }
            val hasNext = idx + 1 < parsed.size
            val guardStep = hasNext && MidChainGuard.shouldCheckTransition(tokens, parsed[idx + 1])
            val beforeGuard = if (guardStep) runCatching { driver.peekWindowGuardState() }.getOrNull() else null

            val res = when (tokens[0]) {
                "phone" -> PhoneCli.dispatchPhone(driver, tokens.drop(1))
                "history" -> dispatchHistory(tokens.drop(1))
                else -> PhoneCli.dispatchData(driver, tokens.drop(1))
            }
            if (res.stdout.isNotEmpty()) outBuf.append(res.stdout)
            if (res.stderr.isNotEmpty()) errBuf.append(res.stderr)
            res.screenshot?.let { lastShot = it }
            if (cancelled.get()) {
                return SandboxExecutor.ExecResult(outBuf.toString(), errBuf.toString(), 130, lastShot)
            }
            if (res.exitCode != 0) {
                return SandboxExecutor.ExecResult(outBuf.toString(), errBuf.toString(), res.exitCode, lastShot)
            }

            if (guardStep && beforeGuard != null) {
                val nextTokens = parsed[idx + 1]
                val afterGuard = runCatching { driver.peekWindowGuardState() }.getOrNull()
                val abort = if (afterGuard != null) {
                    MidChainGuard.evaluateStepTransition(tokens, nextTokens, beforeGuard, afterGuard)
                } else {
                    null
                }
                if (abort != null) {
                    val skipped = parts.drop(idx + 1).joinToString(" && ")
                    Log.i("AatoMidChainGuard", "abort=${abort.message()} skipped=\"$skipped\"")
                    val freshSnap = runCatching { driver.snapshot(includeAll = false).toCompactText() }.getOrDefault("")
                    outBuf.append("\n[MID_CHAIN_ABORT] ${abort.message()}. Stopped before running: $skipped\n")
                    if (freshSnap.isNotEmpty()) {
                        outBuf.append("\n").append(freshSnap).append('\n')
                    }
                    return SandboxExecutor.ExecResult(outBuf.toString(), errBuf.toString(), 2, lastShot)
                }
            }
        }
        return SandboxExecutor.ExecResult(outBuf.toString(), errBuf.toString(), 0, lastShot)
    }

    private fun dispatchHistory(args: List<String>): SandboxExecutor.ExecResult {
        val currentId = runCatching {
            val app = AatoApp.instance
            app.chats.flushSync()
            app.liveState.value.runningChatId ?: app.chats.activeChatId.value
        }.getOrNull()
        return ChatHistoryCli.dispatch(chatsDir, args, currentChatId = currentId)
    }
}
