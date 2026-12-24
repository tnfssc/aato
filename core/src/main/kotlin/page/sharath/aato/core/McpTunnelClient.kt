package page.sharath.aato.core

import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Pure-JVM zero-dependency public HTTPS tunnel client implementing the
 * LocalTunnel HTTP-allocation + persistent TCP reverse-bridge protocol.
 */
class McpTunnelClient(
    private val localPort: Int,
    private val tunnelHost: String = DEFAULT_HOST,
    private val onStateChanged: (TunnelState) -> Unit,
) {
    companion object {
        const val DEFAULT_HOST = "https://localtunnel.me"
        private const val ALLOC_TIMEOUT_MS = 8_000
        private const val LOCAL_CONNECT_TIMEOUT_MS = 5_000
        private const val USER_AGENT = "aato-mcp/1.1"
        private val BACKOFF_MS = longArrayOf(500L, 2_000L, 5_000L)
    }

    sealed class TunnelState {
        data object Idle : TunnelState()
        data object Connecting : TunnelState()
        data class Connected(val publicUrl: String, val host: String) : TunnelState()
        data class Error(val message: String) : TunnelState()
    }

    private data class Allocation(
        val id: String,
        val remoteHost: String,
        val remotePort: Int,
        val maxConnCount: Int,
        val publicUrl: String,
    )

    private val running = AtomicBoolean(false)
    private val currentState = AtomicReference<TunnelState>(TunnelState.Idle)
    private val activeSockets = ConcurrentHashMap.newKeySet<Socket>()
    private val workerThreads = ConcurrentHashMap.newKeySet<Thread>()

    @Volatile
    private var coordinatorThread: Thread? = null

    fun state(): TunnelState = currentState.get()

    fun isRunning(): Boolean = running.get()

    fun start() {
        if (!running.compareAndSet(false, true)) return
        emitState(TunnelState.Connecting)
        val t = Thread({ coordinatorLoop() }, "aato-tunnel-coord")
        t.isDaemon = true
        coordinatorThread = t
        t.start()
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        val coord = coordinatorThread
        coordinatorThread = null

        for (s in activeSockets.toList()) {
            runCatching { s.close() }
        }
        activeSockets.clear()

        for (w in workerThreads.toList()) {
            w.interrupt()
        }
        coord?.interrupt()

        runCatching { coord?.join(1_500) }
        for (w in workerThreads.toList()) {
            runCatching { w.join(500) }
        }
        workerThreads.clear()
        emitState(TunnelState.Idle)
    }

    private fun emitState(newState: TunnelState) {
        currentState.set(newState)
        runCatching { onStateChanged(newState) }
    }

    private fun coordinatorLoop() {
        var allocAttempt = 0
        while (running.get() && !Thread.currentThread().isInterrupted) {
            val alloc = try {
                allocateTunnel()
            } catch (t: Throwable) {
                if (!running.get()) break
                emitState(TunnelState.Error(t.message ?: t.javaClass.simpleName))
                if (!sleepBackoff(allocAttempt++)) break
                if (running.get()) emitState(TunnelState.Connecting)
                continue
            }

            if (!running.get()) break
            allocAttempt = 0
            emitState(TunnelState.Connected(publicUrl = alloc.publicUrl, host = tunnelHost))

            val needsRealloc = AtomicBoolean(false)
            val consecutiveConnectFailures = AtomicInteger(0)
            val batchThreads = mutableListOf<Thread>()

            for (i in 0 until alloc.maxConnCount) {
                val worker = Thread(
                    {
                        workerLoop(
                            alloc = alloc,
                            needsRealloc = needsRealloc,
                            consecutiveConnectFailures = consecutiveConnectFailures,
                        )
                    },
                    "aato-tunnel-w$i",
                )
                worker.isDaemon = true
                workerThreads.add(worker)
                batchThreads.add(worker)
                worker.start()
            }

            // Wait for workers to finish (only happens on stop() or re-allocation trigger).
            for (worker in batchThreads) {
                while (running.get() && worker.isAlive && !needsRealloc.get()) {
                    try {
                        worker.join(250L)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }

            // Tear down any remaining workers from this allocation before re-allocating or exiting.
            if (needsRealloc.get() || !running.get()) {
                for (s in activeSockets.toList()) {
                    runCatching { s.close() }
                }
                for (worker in batchThreads) {
                    worker.interrupt()
                }
                for (worker in batchThreads) {
                    runCatching { worker.join(500L) }
                    workerThreads.remove(worker)
                }
            }

            if (!running.get()) break
            emitState(TunnelState.Connecting)
            if (!sleepBackoff(0)) break
        }
    }

    private fun allocateTunnel(): Allocation {
        val base = tunnelHost.trim().trimEnd('/')
        val parsedUri = URI.create(base)
        val remoteHost = parsedUri.host
            ?: throw IOException("Invalid tunnel host URL: $tunnelHost")
        val allocUrl = URI.create("$base/?new").toURL()
        val conn = allocUrl.openConnection() as HttpURLConnection
        conn.requestMethod = "GET"
        conn.connectTimeout = ALLOC_TIMEOUT_MS
        conn.readTimeout = ALLOC_TIMEOUT_MS
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("User-Agent", USER_AGENT)
        conn.setRequestProperty("Accept", "application/json")

        try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.use { it.readBytes().toString(StandardCharsets.UTF_8) }.orEmpty()
            if (code !in 200..299) {
                throw IOException("Tunnel allocation failed (HTTP $code): ${body.take(200)}")
            }
            val json = JSONObject(body)
            val id = json.optString("id", "")
            val remotePort = json.optInt("port", -1)
            val publicUrl = json.optString("url", "").trim()
            val maxConn = json.optInt("max_conn_count", 4).coerceIn(1, 4)
            if (remotePort <= 0 || publicUrl.isEmpty()) {
                throw IOException("Malformed tunnel allocation response: ${body.take(200)}")
            }
            return Allocation(
                id = id,
                remoteHost = remoteHost,
                remotePort = remotePort,
                maxConnCount = maxConn,
                publicUrl = publicUrl,
            )
        } finally {
            conn.disconnect()
        }
    }

    private fun workerLoop(
        alloc: Allocation,
        needsRealloc: AtomicBoolean,
        consecutiveConnectFailures: AtomicInteger,
    ) {
        var backoffAttempt = 0
        val firstBuf = ByteArray(16 * 1024)

        while (running.get() && !needsRealloc.get() && !Thread.currentThread().isInterrupted) {
            var remoteSocket: Socket? = null
            var localSocket: Socket? = null
            try {
                val remote = Socket()
                remoteSocket = remote
                activeSockets.add(remote)
                remote.tcpNoDelay = true
                remote.keepAlive = true
                remote.connect(InetSocketAddress(alloc.remoteHost, alloc.remotePort), ALLOC_TIMEOUT_MS)
                remote.soTimeout = 0 // Block cleanly while idle waiting for incoming tunnel traffic.

                consecutiveConnectFailures.set(0)
                backoffAttempt = 0

                val remoteIn = remote.getInputStream()
                val firstRead = remoteIn.read(firstBuf)
                if (firstRead <= 0) {
                    // Tunnel server closed idle slot; immediately cycle to keep pool warm.
                    continue
                }

                val local = Socket()
                localSocket = local
                activeSockets.add(local)
                local.tcpNoDelay = true
                local.connect(InetSocketAddress("127.0.0.1", localPort), LOCAL_CONNECT_TIMEOUT_MS)

                val localOut = local.getOutputStream()
                localOut.write(firstBuf, 0, firstRead)
                localOut.flush()

                bridgeSockets(remote, local)
            } catch (_: IOException) {
                if (!running.get() || needsRealloc.get()) break
                val connectedRemote = remoteSocket?.isConnected == true
                if (!connectedRemote) {
                    val failures = consecutiveConnectFailures.incrementAndGet()
                    if (failures >= (alloc.maxConnCount * 2).coerceAtLeast(3)) {
                        needsRealloc.set(true)
                        break
                    }
                }
                if (!sleepBackoff(backoffAttempt++)) break
            } finally {
                localSocket?.let { s ->
                    activeSockets.remove(s)
                    runCatching { s.close() }
                }
                remoteSocket?.let { s ->
                    activeSockets.remove(s)
                    runCatching { s.close() }
                }
            }
        }
    }

    private fun bridgeSockets(remote: Socket, local: Socket) {
        val localToRemote = Thread(
            {
                try {
                    pipe(local.getInputStream(), remote.getOutputStream())
                } catch (_: IOException) {
                    // Stream closed.
                } finally {
                    runCatching { remote.shutdownOutput() }
                    // Prevent remote reader from hanging forever if proxy keeps half-open socket.
                    runCatching { remote.soTimeout = 1_500 }
                }
            },
            "aato-tunnel-l2r",
        )
        localToRemote.isDaemon = true
        localToRemote.start()

        try {
            pipe(remote.getInputStream(), local.getOutputStream())
        } catch (_: IOException) {
            // Stream closed or timed out after local EOF.
        } finally {
            runCatching { local.shutdownOutput() }
        }

        runCatching { localToRemote.join(2_000L) }
    }

    private fun pipe(input: InputStream, output: OutputStream) {
        val buf = ByteArray(16 * 1024)
        while (running.get()) {
            val n = input.read(buf)
            if (n <= 0) break
            output.write(buf, 0, n)
            output.flush()
        }
    }

    private fun sleepBackoff(attempt: Int): Boolean {
        val base = BACKOFF_MS[attempt.coerceIn(0, BACKOFF_MS.lastIndex)]
        val jitter = ThreadLocalRandom.current().nextLong(-base / 5, base / 5 + 1)
        val total = (base + jitter).coerceAtLeast(100L)
        var remaining = total
        while (remaining > 0 && running.get()) {
            val step = remaining.coerceAtMost(150L)
            try {
                Thread.sleep(step)
            } catch (_: InterruptedException) {
                return false
            }
            remaining -= step
        }
        return running.get()
    }
}
