package page.sharath.aato.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Pure-JVM POSIX shell IPC preamble builder & file-drop IPC bridge.
 *
 * Stock Android ships `toybox nc` + `toybox base64`, while OEM ROMs such as Huawei HarmonyOS
 * strip `nc` from `/system/bin/toybox`. When `nc` is unavailable, [ShellIpcBridge] uses an
 * atomic file-drop directory (`req_<id>.tmp -> req_<id>.json`, `res_<id>.tmp -> res_<id>.out`)
 * that relies only on POSIX shell built-ins plus basic coreutils (`mv`, `rm`, `cat`, `head`,
 * `tail`, `tr`, `sed`, `sleep`) — zero `nc`, zero `base64`, zero FIFOs (no write-side deadlocks
 * if a shell subprocess is killed).
 */
class ShellIpcBridge(
    val ipcDir: File,
    private val ipcToken: String,
    private val maxStdinBytes: Int = DEFAULT_MAX_STDIN_BYTES,
    private val handler: (Request) -> Response,
) {
    companion object {
        const val DEFAULT_MAX_STDIN_BYTES = 262_144
        private const val POLL_INTERVAL_MS = 12L

        /**
         * Builds the POSIX `/system/bin/sh` function preamble defining `phone`, `data`,
         * `history`, and `json`.
         *
         * When [useFileDrop] is true, uses `$AATO_IPC_DIR` atomic file-drop IPC with zero `nc`
         * or `base64` dependency. Otherwise uses TCP loopback via [ncCmd] and [base64Cmd].
         */
        fun buildShellPreamble(
            useFileDrop: Boolean,
            ncCmd: String = "toybox nc",
            base64Cmd: String = "toybox base64",
            fractionalSleepSupported: Boolean = true,
            maxStdinBytes: Int = DEFAULT_MAX_STDIN_BYTES,
        ): String {
            val d = "$"
            return if (useFileDrop) {
                val sleepCmd = if (fractionalSleepSupported) "sleep 0.02" else "sleep 1"
                val maxTries = if (fractionalSleepSupported) 1250 else 25
                """
_aato_ipc_seq=0
_aato_ipc() {
  _tool="${d}1"
  shift
  _req_tmp=${d}(mktemp "${d}AATO_IPC_DIR/req_${d}{_tool}_XXXXXX" 2>/dev/null || toybox mktemp "${d}AATO_IPC_DIR/req_${d}{_tool}_XXXXXX" 2>/dev/null || true)
  if [ -z "${d}_req_tmp" ]; then
    _aato_ipc_seq=${d}((_aato_ipc_seq + 1))
    _req_tmp="${d}AATO_IPC_DIR/req_${d}{_tool}_${d}${d}_${d}{_aato_ipc_seq}_${d}{RANDOM:-0}"
  fi
  _id="${d}{_req_tmp##*/req_}"
  _in_file=""
  if [ "${d}_tool" = "json" ]; then
    _in_file="${d}AATO_IPC_DIR/in_${d}{_id}.bin"
    head -c $maxStdinBytes > "${d}_in_file"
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
  _res="${d}AATO_IPC_DIR/res_${d}{_id}.out"
  _req="${d}AATO_IPC_DIR/req_${d}{_id}.json"
  if [ -n "${d}_in_file" ]; then
    printf '{"token":"%s","id":"%s","tool":"%s","args":[%s],"stdinFile":"%s"}\n' "${d}AATO_IPC_TOKEN" "${d}_id" "${d}_tool" "${d}_args" "${d}_in_file" > "${d}_req_tmp"
  else
    printf '{"token":"%s","id":"%s","tool":"%s","args":[%s]}\n' "${d}AATO_IPC_TOKEN" "${d}_id" "${d}_tool" "${d}_args" > "${d}_req_tmp"
  fi
  mv "${d}_req_tmp" "${d}_req"
  _tries=0
  while [ ! -f "${d}_res" ]; do
    _tries=${d}((_tries + 1))
    if [ "${d}_tries" -gt $maxTries ]; then
      rm -f "${d}_req" "${d}_in_file"
      printf 'IPC timeout waiting for %s\n' "${d}_tool" >&2
      return 124
    fi
    $sleepCmd
  done
  _rc=1
  if [ -s "${d}_res" ]; then
    IFS= read -r _hdr < "${d}_res"
    case "${d}_hdr" in
      EXIT:*)
        _rc="${d}{_hdr#EXIT:}"
        tail -n +2 "${d}_res"
        ;;
      *)
        _rc=0
        cat "${d}_res"
        ;;
    esac
  fi
  rm -f "${d}_res" "${d}_in_file"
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
            } else {
                """
_aato_ipc() {
  _tool="${d}1"
  shift
  _b64=""
  if [ "${d}_tool" = "json" ]; then
    _b64=${d}(head -c $maxStdinBytes | $base64Cmd | tr -d '\r\n')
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
  _tmp=${d}(mktemp "${d}TMPDIR/aato_ipc.XXXXXX" 2>/dev/null || toybox mktemp "${d}TMPDIR/aato_ipc.XXXXXX" 2>/dev/null || echo "${d}TMPDIR/aato_ipc_${d}${d}.out")
  if [ -n "${d}_b64" ]; then
    printf '{"token":"%s","tool":"%s","args":[%s],"stdinB64":"%s"}\n' "${d}AATO_IPC_TOKEN" "${d}_tool" "${d}_args" "${d}_b64" | $ncCmd -w 20 127.0.0.1 "${d}AATO_IPC_PORT" > "${d}_tmp"
  else
    printf '{"token":"%s","tool":"%s","args":[%s]}\n' "${d}AATO_IPC_TOKEN" "${d}_tool" "${d}_args" | $ncCmd -w 20 127.0.0.1 "${d}AATO_IPC_PORT" > "${d}_tmp"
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
        }
    }

    data class Request(
        val tool: String,
        val args: List<String>,
        val stdin: String,
    )

    data class Response(
        val exitCode: Int,
        val output: String,
    )

    private val closed = AtomicBoolean(false)
    private val activeConsumers = AtomicInteger(0)
    private val wakeLock = ReentrantLock()
    private val wakeCondition = wakeLock.newCondition()
    private val dispatchPool: ExecutorService = Executors.newCachedThreadPool()
    private val watcherThread: Thread

    init {
        ipcDir.mkdirs()
        watcherThread = Thread({ watchLoop() }, "aato-file-ipc").apply {
            isDaemon = true
            start()
        }
    }

    /** Activates polling while a shell subprocess is running; returns an AutoCloseable guard. */
    fun acquireActiveWindow(): AutoCloseable {
        val count = activeConsumers.incrementAndGet()
        if (count == 1) {
            wakeLock.withLock { wakeCondition.signalAll() }
        }
        return AutoCloseable {
            activeConsumers.decrementAndGet()
        }
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        wakeLock.withLock { wakeCondition.signalAll() }
        runCatching { watcherThread.interrupt() }
        dispatchPool.shutdownNow()
        runCatching {
            ipcDir.listFiles()?.forEach { it.delete() }
            ipcDir.delete()
        }
    }

    private fun watchLoop() {
        while (!closed.get()) {
            if (activeConsumers.get() <= 0) {
                wakeLock.withLock {
                    if (!closed.get() && activeConsumers.get() <= 0) {
                        runCatching { wakeCondition.await() }
                    }
                }
                continue
            }
            val found = scanOnce()
            if (!found) {
                runCatching { Thread.sleep(POLL_INTERVAL_MS) }
            }
        }
    }

    private fun scanOnce(): Boolean {
        val files = ipcDir.listFiles { _, name ->
            name.startsWith("req_") && name.endsWith(".json")
        } ?: return false
        if (files.isEmpty()) return false
        var claimed = false
        for (reqFile in files) {
            val claimFile = File(ipcDir, reqFile.name + ".busy")
            if (!reqFile.renameTo(claimFile)) continue
            claimed = true
            dispatchPool.execute {
                runCatching { handleRequestFile(claimFile) }
                    .onFailure { runCatching { claimFile.delete() } }
            }
        }
        return claimed
    }

    private fun handleRequestFile(claimFile: File) {
        val raw = runCatching { claimFile.readText(StandardCharsets.UTF_8) }.getOrNull()
        claimFile.delete()
        if (raw.isNullOrBlank()) return
        val obj = runCatching { JSONObject(raw.trim()) }.getOrNull() ?: return
        if (obj.optString("token") != ipcToken) return

        val reqId = obj.optString("id").trim()
        if (reqId.isEmpty() || reqId.contains('/') || reqId.contains("..")) return

        val tool = obj.optString("tool")
        val argsArr = obj.optJSONArray("args") ?: JSONArray()
        val args = buildList {
            for (i in 0 until argsArr.length()) add(argsArr.optString(i))
        }
        val stdinPath = obj.optString("stdinFile", "")
        val stdin = if (stdinPath.isNotBlank()) {
            readBoundedFile(File(stdinPath))
        } else {
            ""
        }

        val resp = runCatching { handler(Request(tool, args, stdin)) }.getOrElse { err ->
            Response(exitCode = 1, output = "IPC error: ${err.message ?: err.javaClass.simpleName}\n")
        }

        val resTmp = File(ipcDir, "res_${reqId}.tmp")
        val resFinal = File(ipcDir, "res_${reqId}.out")
        val framed = "EXIT:${resp.exitCode}\n${resp.output}"
        FileOutputStream(resTmp).use { fos ->
            fos.write(framed.toByteArray(StandardCharsets.UTF_8))
            fos.flush()
        }
        if (!resTmp.renameTo(resFinal)) {
            resTmp.delete()
        }
    }

    private fun readBoundedFile(file: File): String {
        if (!file.isFile) return ""
        return runCatching {
            // Restrict reads strictly to our own ipcDir
            val canonicalDir = ipcDir.canonicalPath
            val canonicalFile = file.canonicalPath
            if (!canonicalFile.startsWith(canonicalDir + File.separator)) return ""
            file.inputStream().use { input ->
                val buf = ByteArray(maxStdinBytes)
                var offset = 0
                while (offset < buf.size) {
                    val n = input.read(buf, offset, buf.size - offset)
                    if (n <= 0) break
                    offset += n
                }
                String(buf, 0, offset, StandardCharsets.UTF_8)
            }
        }.getOrDefault("")
    }
}
