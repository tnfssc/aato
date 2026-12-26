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
        private const val MAX_IPC_STDIN_BYTES = 262_144
        private const val IPC_SOCKET_TIMEOUT_MS = 25_000
    }

    private val memoryDir = File(context.filesDir, "memory").apply { mkdirs() }
    private val chatsDir = File(context.filesDir, "chats").apply { mkdirs() }
    private val ipcToken = UUID.randomUUID().toString().replace("-", "")
    private val ipcPool = Executors.newCachedThreadPool()
    private val pendingShot = AtomicReference<SurfaceDriver.ScreenshotData?>(null)
    private val activeProcess = AtomicReference<Process?>(null)
    private val cancelled = AtomicBoolean(false)

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var ipcPort: Int = -1

    init {
        startIpcBridge()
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
            environment()["PATH"] = "/system/bin:/system/xbin"
        }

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
        ipcPool.shutdownNow()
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
            val res = when (tool) {
                "phone" -> PhoneCli.dispatchPhone(driver, args)
                "data" -> PhoneCli.dispatchData(driver, args)
                "history" -> dispatchHistory(args)
                "json" -> PhoneCli.dispatchJson(args, stdin)
                else -> SandboxExecutor.ExecResult("", "Unknown tool: $tool\n", 1)
            }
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

    private fun buildShellPreamble(): String {
        val d = "$"
        return """
_aato_ipc() {
  _tool="${d}1"
  shift
  _b64=""
  if [ "${d}_tool" = "json" ]; then
    _b64=${d}(head -c $MAX_IPC_STDIN_BYTES | toybox base64 | tr -d '\r\n')
  fi
  _args=""
  _first=1
  for _a in "${d}@"; do
    _esc=${d}(printf '%s' "${d}_a" | tr '\n\t' '  ' | sed 's/\\/\\\\/g; s/"/\\"/g')
    if [ "${d}_first" = "1" ]; then
      _args="\"${d}_esc\""
      _first=0
    else
      _args="${d}_args,\"${d}_esc\""
    fi
  done
  _tmp=${d}(toybox mktemp "${d}TMPDIR/aato_ipc.XXXXXX" 2>/dev/null || echo "${d}TMPDIR/aato_ipc_${d}${d}.out")
  if [ -n "${d}_b64" ]; then
    printf '{"token":"%s","tool":"%s","args":[%s],"stdinB64":"%s"}\n' "${d}AATO_IPC_TOKEN" "${d}_tool" "${d}_args" "${d}_b64" | toybox nc -w 20 127.0.0.1 "${d}AATO_IPC_PORT" > "${d}_tmp"
  else
    printf '{"token":"%s","tool":"%s","args":[%s]}\n' "${d}AATO_IPC_TOKEN" "${d}_tool" "${d}_args" | toybox nc -w 20 127.0.0.1 "${d}AATO_IPC_PORT" > "${d}_tmp"
  fi
  _rc=1
  if [ -s "${d}_tmp" ]; then
    IFS= read -r _hdr < "${d}_tmp"
    case "${d}_hdr" in
      EXIT:*)
        _rc="${d}{_hdr#EXIT:}"
        tail -n +2 "${d}_tmp"
        ;;
      *)
        _rc=0
        cat "${d}_tmp"
        ;;
    esac
  fi
  rm -f "${d}_tmp"
  case "${d}_rc" in
    ''|*[!0-9]*) _rc=1 ;;
  esac
  return "${d}_rc"
}
phone() { _aato_ipc phone "${d}@"; }
data() { _aato_ipc data "${d}@"; }
history() { _aato_ipc history "${d}@"; }
json() { _aato_ipc json "${d}@"; }
""".trimIndent()
    }

    private fun tryFastPathChain(cmd: String): SandboxExecutor.ExecResult? {
        // Only fast-path when there are no pipes, redirects, subshells, variables, semicolons, or newlines
        if (cmd.contains('|') || cmd.contains('>') || cmd.contains('<') ||
            cmd.contains(';') || cmd.contains('\n') || cmd.contains('$') || cmd.contains('`')
        ) return null
        // Reject background `&` (single ampersand) while allowing `&&` chains
        val parts = splitByLogicalAnd(cmd) ?: return null
        if (parts.isEmpty()) return null

        val parsed = parts.map { tokenizeSimple(it) }
        if (parsed.any { it.isEmpty() || (it[0] != "phone" && it[0] != "data" && it[0] != "history") }) return null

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
                val hadSnap = tokens.any { it == "--snap" }
                var afterGuard = runCatching { driver.peekWindowGuardState() }.getOrNull()
                var abort = if (afterGuard != null) {
                    MidChainGuard.evaluateStepTransition(tokens, nextTokens, beforeGuard, afterGuard)
                } else {
                    null
                }
                // Give a newly triggered popup/dialog up to 280ms (polled every 70ms) to attach when the step did not already settle via --snap.
                if (abort == null && !hadSnap && !cancelled.get()) {
                    repeat(4) {
                        if (abort != null || cancelled.get()) return@repeat
                        runCatching { Thread.sleep(70L) }
                        afterGuard = runCatching { driver.peekWindowGuardState() }.getOrNull()
                        if (afterGuard != null) {
                            abort = MidChainGuard.evaluateStepTransition(tokens, nextTokens, beforeGuard, afterGuard)
                        }
                    }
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

    private fun splitByLogicalAnd(cmd: String): List<String>? {
        val parts = mutableListOf<String>()
        val cur = StringBuilder()
        var quote: Char? = null
        var i = 0
        while (i < cmd.length) {
            val ch = cmd[i]
            when {
                quote != null -> {
                    if (ch == quote) quote = null
                    cur.append(ch)
                }
                ch == '\'' || ch == '"' -> {
                    quote = ch
                    cur.append(ch)
                }
                ch == '&' -> {
                    if (i + 1 < cmd.length && cmd[i + 1] == '&') {
                        val seg = cur.toString().trim()
                        if (seg.isEmpty()) return null
                        parts.add(seg)
                        cur.clear()
                        i += 2
                        continue
                    } else {
                        return null // single '&' background operator -> fall back to sh
                    }
                }
                else -> cur.append(ch)
            }
            i++
        }
        if (quote != null) return null
        val tail = cur.toString().trim()
        if (tail.isEmpty()) return null
        parts.add(tail)
        return parts
    }

    private fun tokenizeSimple(cmd: String): List<String> {
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        var quote: Char? = null
        for (ch in cmd) {
            when {
                quote != null -> if (ch == quote) quote = null else cur.append(ch)
                ch == '\'' || ch == '"' -> quote = ch
                ch.isWhitespace() -> if (cur.isNotEmpty()) {
                    out.add(cur.toString())
                    cur.clear()
                }
                else -> cur.append(ch)
            }
        }
        if (cur.isNotEmpty()) out.add(cur.toString())
        return out
    }
}
