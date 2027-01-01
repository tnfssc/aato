package page.sharath.aato.service

import android.annotation.SuppressLint
import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.core.app.ServiceCompat
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import page.sharath.aato.AatoApp
import page.sharath.aato.BuildConfig
import page.sharath.aato.R
import page.sharath.aato.core.McpBackend
import page.sharath.aato.core.McpCallEvent
import page.sharath.aato.core.McpConfig
import page.sharath.aato.core.McpServer
import page.sharath.aato.core.McpTunnelClient
import page.sharath.aato.core.MemoryStore
import page.sharath.aato.core.ShellResult
import page.sharath.aato.core.SurfaceDriver
import page.sharath.aato.driver.AndroidDataConnectors
import page.sharath.aato.driver.AndroidShellSandbox
import page.sharath.aato.driver.AndroidSurfaceDriver
import page.sharath.aato.ui.AndroidMarkdownFormatter
import page.sharath.aato.ui.AatoHaptics
import page.sharath.aato.ui.MainActivity
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Foreground service hosting Aato's on-device Streamable HTTP MCP server, optional public HTTPS
 * reverse tunnel, multi-interface network discovery (Public Tunnel / Tailscale / Wi-Fi LAN / ADB),
 * native approval overlay for remote `ask` calls, and Volume-Down hardware kill-switch support.
 */
class AatoMcpService : Service() {

    data class McpEndpoint(
        val kind: String,
        val label: String,
        val url: String,
        val detail: String,
        val isPublic: Boolean = false,
    )

    data class McpRuntimeState(
        val running: Boolean = false,
        val port: Int = 7337,
        val endpoints: List<McpEndpoint> = emptyList(),
        val tunnelState: McpTunnelClient.TunnelState = McpTunnelClient.TunnelState.Idle,
        val activeTool: String? = null,
        val recentCalls: List<McpCallEvent> = emptyList(),
        val totalCalls: Int = 0,
        val error: String? = null,
    )

    object NetworkAddressResolver {
        private val CELLULAR_PREFIXES = listOf("rmnet", "ccmni", "pdp", "seth_lte", "v4-rmnet", "clat")

        fun resolve(
            port: Int,
            tunnelState: McpTunnelClient.TunnelState = McpTunnelClient.TunnelState.Idle,
        ): List<McpEndpoint> {
            val tailscale = mutableListOf<McpEndpoint>()
            val lan = mutableListOf<McpEndpoint>()
            val seenIps = HashSet<String>()

            runCatching {
                val interfaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
                while (interfaces.hasMoreElements()) {
                    val nif = interfaces.nextElement()
                    val up = runCatching { nif.isUp && !nif.isLoopback }.getOrDefault(false)
                    if (!up) continue
                    val ifaceName = nif.name.orEmpty()
                    val lower = ifaceName.lowercase(Locale.ROOT)
                    val addrs = nif.inetAddresses
                    while (addrs.hasMoreElements()) {
                        val addr = addrs.nextElement()
                        if (addr !is Inet4Address) continue
                        if (addr.isLoopbackAddress || addr.isLinkLocalAddress) continue
                        val ip = addr.hostAddress?.trim().orEmpty()
                        if (ip.isEmpty() || !seenIps.add(ip)) continue

                        val bytes = addr.address
                        if (bytes.size != 4) continue
                        val b0 = bytes[0].toInt() and 0xFF
                        val b1 = bytes[1].toInt() and 0xFF

                        val isTailscaleIp = b0 == 100 && (b1 and 0xC0) == 64 // 100.64.0.0/10
                        val isTunnelIface = lower.contains("tailscale") ||
                            lower.contains("wg") ||
                            lower.contains("tun") ||
                            lower == "ts" ||
                            lower.startsWith("ts")
                        val isRfc1918 = (b0 == 192 && b1 == 168) ||
                            b0 == 10 ||
                            (b0 == 172 && b1 in 16..31)
                        val isCellularIface = CELLULAR_PREFIXES.any { lower.startsWith(it) }

                        when {
                            isTailscaleIp || isTunnelIface -> {
                                tailscale.add(
                                    McpEndpoint(
                                        kind = "tailscale",
                                        label = "Tailscale",
                                        url = "http://$ip:$port/mcp",
                                        detail = "Private mesh VPN · $ifaceName",
                                        isPublic = false,
                                    ),
                                )
                            }
                            isRfc1918 && !isCellularIface -> {
                                lan.add(
                                    McpEndpoint(
                                        kind = "lan",
                                        label = "Wi-Fi (LAN)",
                                        url = "http://$ip:$port/mcp",
                                        detail = "Same Wi-Fi network · $ifaceName",
                                        isPublic = false,
                                    ),
                                )
                            }
                        }
                    }
                }
            }

            val out = mutableListOf<McpEndpoint>()
            if (tunnelState is McpTunnelClient.TunnelState.Connected) {
                val base = tunnelState.publicUrl.trimEnd('/')
                out.add(
                    McpEndpoint(
                        kind = "tunnel",
                        label = "Public HTTPS",
                        url = "$base/mcp",
                        detail = "Public HTTPS · works anywhere",
                        isPublic = true,
                    ),
                )
            }
            out.addAll(tailscale)
            out.addAll(lan)
            out.add(
                McpEndpoint(
                    kind = "adb",
                    label = "USB / ADB",
                    url = "http://127.0.0.1:$port/mcp",
                    detail = "Run: adb forward tcp:$port tcp:$port",
                    isPublic = false,
                ),
            )
            return out.distinctBy { it.url }
        }
    }

    companion object {
        const val CHANNEL_MCP = "aato_mcp"
        private const val NOTIF_MCP_ID = 4201
        private const val NOTIF_MCP_ASK_ID = 4202

        const val ACTION_START = "page.sharath.aato.MCP_START"
        const val ACTION_STOP = "page.sharath.aato.MCP_STOP"
        const val ACTION_REFRESH_CONFIG = "page.sharath.aato.MCP_REFRESH_CONFIG"
        const val ACTION_TOGGLE_TUNNEL = "page.sharath.aato.MCP_TOGGLE_TUNNEL"
        const val ACTION_ASK_RESPONSE = "page.sharath.aato.MCP_ASK_RESPONSE"

        const val EXTRA_TUNNEL_ENABLED = "tunnel_enabled"
        const val EXTRA_ASK_ID = "ask_id"
        const val EXTRA_ASK_CHOICE = "ask_choice"
        const val KEY_ASK_INLINE_REPLY = "key_mcp_ask_reply"

        private val _state = MutableStateFlow(McpRuntimeState())
        val state: StateFlow<McpRuntimeState> = _state.asStateFlow()

        @Volatile
        private var activeInstance: AatoMcpService? = null

        fun startServer(ctx: Context) {
            AatoApp.instance.prefs.mcpEnabled = true
            val intent = Intent(ctx, AatoMcpService::class.java).setAction(ACTION_START)
            try {
                ctx.startForegroundService(intent)
            } catch (e: ForegroundServiceStartNotAllowedException) {
                _state.value = _state.value.copy(
                    running = false,
                    error = "Foreground start restricted by Android — open Aato and try again.",
                )
            } catch (t: Throwable) {
                _state.value = _state.value.copy(
                    running = false,
                    error = t.message ?: "Failed to start MCP server",
                )
            }
        }

        fun stopServer(ctx: Context) {
            AatoApp.instance.prefs.mcpEnabled = false
            val svc = activeInstance
            if (svc != null) {
                svc.stopEverythingAndSelf(errorMessage = null)
                return
            }
            val intent = Intent(ctx, AatoMcpService::class.java).setAction(ACTION_STOP)
            runCatching { ctx.startService(intent) }
            val port = AatoApp.instance.prefs.mcpPort
            _state.value = _state.value.copy(
                running = false,
                port = port,
                endpoints = NetworkAddressResolver.resolve(port, McpTunnelClient.TunnelState.Idle),
                tunnelState = McpTunnelClient.TunnelState.Idle,
                activeTool = null,
                error = null,
            )
        }

        fun refreshConfig(ctx: Context) {
            val svc = activeInstance
            if (svc != null) {
                svc.applyLiveConfig()
            } else {
                val port = AatoApp.instance.prefs.mcpPort
                _state.value = _state.value.copy(
                    port = port,
                    endpoints = NetworkAddressResolver.resolve(port, McpTunnelClient.TunnelState.Idle),
                )
            }
        }

        fun refreshEndpoints(ctx: Context) {
            val svc = activeInstance
            if (svc != null) {
                svc.refreshEndpointsInternal()
            } else {
                val port = AatoApp.instance.prefs.mcpPort
                _state.value = _state.value.copy(
                    port = port,
                    endpoints = NetworkAddressResolver.resolve(port, _state.value.tunnelState),
                )
            }
        }

        fun toggleTunnel(ctx: Context, enabled: Boolean) {
            AatoApp.instance.prefs.mcpTunnelEnabled = enabled
            val svc = activeInstance
            if (svc != null) {
                svc.syncTunnelState(enabled)
            } else if (!enabled) {
                val port = AatoApp.instance.prefs.mcpPort
                _state.value = _state.value.copy(
                    tunnelState = McpTunnelClient.TunnelState.Idle,
                    endpoints = NetworkAddressResolver.resolve(port, McpTunnelClient.TunnelState.Idle),
                )
            }
        }

        fun stopFromKillSwitch(ctx: Context) {
            AatoApp.instance.prefs.mcpEnabled = false
            val svc = activeInstance
            if (svc != null) {
                svc.cancelPendingAsk("Cancelled by hardware kill switch")
                svc.stopEverythingAndSelf(errorMessage = "Stopped via Volume Down kill switch")
            } else {
                stopServer(ctx)
            }
        }
    }

    private data class PendingAsk(
        val id: String,
        val deferred: CompletableDeferred<String>,
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val lifecycleExec = Executors.newSingleThreadExecutor()
    private val totalCallCounter = AtomicInteger(0)
    private val pendingAskRef = AtomicReference<PendingAsk?>(null)

    private lateinit var notifManager: NotificationManager
    private lateinit var dataConnectors: AndroidDataConnectors
    private lateinit var driver: AndroidSurfaceDriver
    private lateinit var sandbox: AndroidShellSandbox

    @Volatile
    private var mcpServer: McpServer? = null

    @Volatile
    private var tunnelClient: McpTunnelClient? = null

    @Volatile
    private var activeTunnelHost: String = ""

    @Volatile
    private var activeAskOverlayView: View? = null

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        notifManager = getSystemService(NotificationManager::class.java)
        ensureNotificationChannels()
        dataConnectors = AndroidDataConnectors(this)
        driver = AndroidSurfaceDriver(this, dataConnectors)
        sandbox = AndroidShellSandbox(this, driver)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                AatoApp.instance.prefs.mcpEnabled = false
                stopEverythingAndSelf(errorMessage = null)
                return START_NOT_STICKY
            }
            ACTION_REFRESH_CONFIG -> {
                applyLiveConfig()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_TUNNEL -> {
                val enabled = intent.getBooleanExtra(EXTRA_TUNNEL_ENABLED, AatoApp.instance.prefs.mcpTunnelEnabled)
                AatoApp.instance.prefs.mcpTunnelEnabled = enabled
                syncTunnelState(enabled)
                return START_NOT_STICKY
            }
            ACTION_ASK_RESPONSE -> {
                handleAskNotificationResponse(intent)
                return START_NOT_STICKY
            }
            else -> {
                val port = AatoApp.instance.prefs.mcpPort
                startMcpForeground(
                    buildForegroundNotification(port, _state.value.endpoints, _state.value.activeTool),
                )
                startOrUpdateServerAsync()
                return START_NOT_STICKY
            }
        }
    }

    // Manifest declares android:foregroundServiceType="specialUse"; AGP debug lint misses it across .dev suffix.
    @SuppressLint("ForegroundServiceType")
    private fun startMcpForeground(notif: Notification) {
        val fgsType = if (Build.VERSION.SDK_INT >= 34) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIF_MCP_ID, notif, fgsType)
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        AatoApp.instance.prefs.mcpEnabled = false
        cancelPendingAsk("Stopped: Android background time limit reached")
        stopEverythingAndSelf(errorMessage = "Stopped by Android background time limit", stopStartId = startId)
    }

    override fun onDestroy() {
        cancelPendingAsk("MCP server stopped")
        runCatching { tunnelClient?.stop() }
        tunnelClient = null
        runCatching { mcpServer?.cancelActiveCalls() }
        runCatching { mcpServer?.stop() }
        mcpServer = null
        driver.cancelled = true
        runCatching { sandbox.close() }
        runCatching { lifecycleExec.shutdownNow() }
        if (activeInstance === this) activeInstance = null
        AatoControlManager.releaseAfterRunIfIdle(this)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startOrUpdateServerAsync() {
        lifecycleExec.execute {
            val prefs = AatoApp.instance.prefs
            val desiredPort = prefs.mcpPort
            val config = buildMcpConfig()

            val existing = mcpServer
            if (existing != null && existing.isRunning()) {
                if (_state.value.port == desiredPort) {
                    existing.updateConfig(config)
                    refreshEndpointsInternal()
                    syncTunnelState(prefs.mcpTunnelEnabled)
                    return@execute
                } else {
                    // Port changed: cleanly restart server & tunnel on new port
                    runCatching { tunnelClient?.stop() }
                    tunnelClient = null
                    runCatching { existing.cancelActiveCalls() }
                    runCatching { existing.stop() }
                    mcpServer = null
                }
            }

            try {
                driver.cancelled = false
                val server = McpServer(
                    initialConfig = config,
                    backend = createMcpBackend(),
                    onCallStarted = { toolName ->
                        _state.value = _state.value.copy(activeTool = toolName)
                        updateForegroundNotification()
                    },
                    onCallFinished = { event ->
                        val total = totalCallCounter.incrementAndGet()
                        val recent = mcpServer?.recentCalls()
                            ?: (listOf(event) + _state.value.recentCalls).take(30)
                        _state.value = _state.value.copy(
                            activeTool = null,
                            recentCalls = recent,
                            totalCalls = total,
                        )
                        updateForegroundNotification()
                    },
                )
                val boundPort = server.start()
                mcpServer = server
                val tunnelSt = McpTunnelClient.TunnelState.Idle
                val endpoints = NetworkAddressResolver.resolve(boundPort, tunnelSt)
                _state.value = _state.value.copy(
                    running = true,
                    port = boundPort,
                    endpoints = endpoints,
                    tunnelState = tunnelSt,
                    activeTool = null,
                    error = null,
                )
                AatoAccessibilityService.instance?.setAutomationProfileActive(true)
                updateForegroundNotification()
                if (prefs.mcpTunnelEnabled) {
                    syncTunnelState(true)
                }
            } catch (t: Throwable) {
                AatoApp.instance.prefs.mcpEnabled = false
                _state.value = _state.value.copy(
                    running = false,
                    port = desiredPort,
                    endpoints = NetworkAddressResolver.resolve(desiredPort, McpTunnelClient.TunnelState.Idle),
                    tunnelState = McpTunnelClient.TunnelState.Idle,
                    activeTool = null,
                    error = t.message ?: "Failed to bind port $desiredPort",
                )
                mainHandler.post {
                    runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                    stopSelf()
                }
            }
        }
    }

    private fun applyLiveConfig() {
        lifecycleExec.execute {
            val prefs = AatoApp.instance.prefs
            val server = mcpServer
            if (server == null || !server.isRunning()) {
                val port = prefs.mcpPort
                _state.value = _state.value.copy(
                    port = port,
                    endpoints = NetworkAddressResolver.resolve(port, _state.value.tunnelState),
                )
                return@execute
            }
            if (_state.value.port != prefs.mcpPort) {
                startOrUpdateServerAsync()
                return@execute
            }
            server.updateConfig(buildMcpConfig())
            refreshEndpointsInternal()
            syncTunnelState(prefs.mcpTunnelEnabled)
        }
    }

    private fun refreshEndpointsInternal() {
        val cur = _state.value
        val endpoints = NetworkAddressResolver.resolve(cur.port, cur.tunnelState)
        _state.value = cur.copy(endpoints = endpoints)
        if (cur.running) {
            updateForegroundNotification()
        }
    }

    private fun syncTunnelState(enabled: Boolean) {
        lifecycleExec.execute {
            val server = mcpServer
            if (!enabled || server == null || !server.isRunning()) {
                runCatching { tunnelClient?.stop() }
                tunnelClient = null
                activeTunnelHost = ""
                val cur = _state.value
                val idle = McpTunnelClient.TunnelState.Idle
                _state.value = cur.copy(
                    tunnelState = idle,
                    endpoints = NetworkAddressResolver.resolve(cur.port, idle),
                )
                if (cur.running) updateForegroundNotification()
                return@execute
            }

            val host = AatoApp.instance.prefs.mcpTunnelHost
            val port = _state.value.port
            if (tunnelClient != null && activeTunnelHost == host &&
                (_state.value.tunnelState is McpTunnelClient.TunnelState.Connected ||
                    _state.value.tunnelState is McpTunnelClient.TunnelState.Connecting)
            ) {
                return@execute
            }

            runCatching { tunnelClient?.stop() }
            tunnelClient = null
            activeTunnelHost = host

            val client = McpTunnelClient(
                localPort = port,
                tunnelHost = host,
                onStateChanged = { nextState ->
                    val cur = _state.value
                    val updatedEndpoints = NetworkAddressResolver.resolve(cur.port, nextState)
                    _state.value = cur.copy(
                        tunnelState = nextState,
                        endpoints = updatedEndpoints,
                    )
                    if (cur.running) updateForegroundNotification()
                },
            )
            tunnelClient = client
            client.start()
        }
    }

    private fun stopEverythingAndSelf(errorMessage: String?, stopStartId: Int? = null) {
        cancelPendingAsk("MCP server stopped")
        driver.cancelled = true
        val tunnelToStop = tunnelClient
        tunnelClient = null
        activeTunnelHost = ""
        val serverToStop = mcpServer
        mcpServer = null

        val port = AatoApp.instance.prefs.mcpPort
        val idle = McpTunnelClient.TunnelState.Idle
        _state.value = _state.value.copy(
            running = false,
            port = port,
            endpoints = NetworkAddressResolver.resolve(port, idle),
            tunnelState = idle,
            activeTool = null,
            error = errorMessage,
        )

        // Close sockets & worker pools off the Main/Binder thread so onKeyEvent never stalls
        Thread({
            runCatching { sandbox.cancelActive() }
            runCatching { tunnelToStop?.stop() }
            runCatching { serverToStop?.cancelActiveCalls() }
            runCatching { serverToStop?.stop() }
        }, "aato-mcp-stop").apply { isDaemon = true }.start()

        mainHandler.post {
            notifManager.cancel(NOTIF_MCP_ID)
            notifManager.cancel(NOTIF_MCP_ASK_ID)
            AatoControlManager.releaseAfterRunIfIdle(this)
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            if (stopStartId != null) stopSelf(stopStartId) else stopSelf()
        }
    }

    private fun buildMcpConfig(): McpConfig {
        val prefs = AatoApp.instance.prefs
        return McpConfig(
            port = prefs.mcpPort,
            token = prefs.mcpToken,
            allowScreenControl = prefs.mcpAllowScreen,
            allowDataConnectors = prefs.mcpAllowData,
            allowShellAndMemory = prefs.mcpAllowShell,
            version = BuildConfig.VERSION_NAME.ifBlank { "1.1.0" },
        )
    }

    private fun createMcpBackend(): McpBackend = object : McpBackend {
        override fun surfaceDriver(): SurfaceDriver? {
            if (ShizukuControlClient.isEnabledInPrefs()) {
                if (ShizukuControlClient.ensureService(this@AatoMcpService) == null) return null
                return driver
            }
            if (AatoControlManager.ensureConnectedForRun(this@AatoMcpService) == null) return null
            return driver
        }

        override fun runShell(command: String): ShellResult {
            val res = sandbox.exec(command)
            val combined = buildString {
                if (res.stdout.isNotEmpty()) append(res.stdout)
                if (res.stderr.isNotEmpty()) {
                    if (isNotEmpty() && !endsWith('\n')) append('\n')
                    append(res.stderr)
                }
            }
            return ShellResult(
                exitCode = res.exitCode,
                output = combined,
                screenshot = res.screenshot,
            )
        }

        override fun queryData(kind: String, args: JSONObject): String =
            routeDataQuery(kind, args)

        override fun memory(): MemoryStore = AatoApp.instance.memory

        override fun askUser(
            mode: String,
            title: String,
            body: String,
            choices: List<String>,
            timeoutMs: Long,
        ): String = requestUserApprovalBlocking(mode, title, body, choices, timeoutMs)
    }

    private fun routeDataQuery(kind: String, args: JSONObject): String {
        return when (kind.trim().lowercase(Locale.ROOT)) {
            "notifications", "notifs" -> {
                val action = args.optString("action").ifBlank { args.optString("mode") }.lowercase(Locale.ROOT)
                when (action) {
                    "active" -> AatoNotificationListener.listActiveJson()
                    "reply" -> {
                        val key = args.optString("key").trim()
                        val text = args.optString("reply_text").ifBlank { args.optString("text") }.trim()
                        AatoNotificationListener.replyToKey(key, text)
                    }
                    else -> {
                        val cliArgs = buildList {
                            args.optString("since").takeIf { it.isNotBlank() }?.let { add("--since"); add(it) }
                            args.optString("app").takeIf { it.isNotBlank() }?.let { add("--app"); add(it) }
                            args.optString("query").takeIf { it.isNotBlank() }?.let { add("--query"); add(it) }
                            val limit = args.optInt("limit", -1)
                            if (limit > 0) {
                                add("--limit")
                                add(limit.toString())
                            }
                        }
                        formatDataResult(dataConnectors.query("notifications", cliArgs))
                    }
                }
            }
            "active_notifs", "active_notifications" -> AatoNotificationListener.listActiveJson()
            "notif_reply", "reply_notification" -> AatoNotificationListener.replyToKey(
                args.optString("key").trim(),
                args.optString("reply_text").ifBlank { args.optString("text") }.trim(),
            )
            "calendar", "cal" -> {
                val cliArgs = buildList {
                    val days = args.optInt("days", -1)
                    if (days > 0) {
                        add("--days")
                        add(days.toString())
                    }
                    args.optString("query").takeIf { it.isNotBlank() }?.let { add("--query"); add(it) }
                }
                formatDataResult(dataConnectors.query("calendar", cliArgs))
            }
            "contacts" -> {
                val cliArgs = buildList {
                    args.optString("query").takeIf { it.isNotBlank() }?.let { add("--query"); add(it) }
                }
                formatDataResult(dataConnectors.query("contacts", cliArgs))
            }
            "sms" -> {
                val cliArgs = buildList {
                    args.optString("since").takeIf { it.isNotBlank() }?.let { add("--since"); add(it) }
                    args.optString("query").takeIf { it.isNotBlank() }?.let { add("--query"); add(it) }
                    val limit = args.optInt("limit", -1)
                    if (limit > 0) {
                        add("--limit")
                        add(limit.toString())
                    }
                }
                formatDataResult(dataConnectors.query("sms", cliArgs))
            }
            "device" -> dataConnectors.getDeviceInfo()
            "clipboard" -> {
                val action = args.optString("action").lowercase(Locale.ROOT)
                val text = args.optString("text", "")
                if (action == "write" || action == "set" || (action.isEmpty() && args.has("text") && text.isNotEmpty())) {
                    driver.writeClipboard(text)
                } else {
                    driver.readClipboard()
                }
            }
            else -> formatDataResult(dataConnectors.query(kind, emptyList()))
        }
    }

    private fun formatDataResult(res: SurfaceDriver.DataQueryResult): String =
        if (res.exitCode == 0) res.stdout.trimEnd() else "ERROR: ${res.stderr.trim().ifBlank { res.stdout.trim() }}"

    // -------------------------------------------------------------------------
    // Remote MCP Ask / Takeover Approval Surface (Accessibility Overlay + Notification)
    // -------------------------------------------------------------------------

    private fun requestUserApprovalBlocking(
        mode: String,
        title: String,
        body: String,
        choices: List<String>,
        timeoutMs: Long,
    ): String {
        val askId = UUID.randomUUID().toString().take(8)
        val deferred = CompletableDeferred<String>()
        pendingAskRef.getAndSet(PendingAsk(askId, deferred))?.deferred?.complete("Superseded by newer prompt")

        val normalizedMode = mode.trim().lowercase(Locale.ROOT)
        val effectiveChoices = when {
            choices.isNotEmpty() -> choices.take(4)
            normalizedMode == "takeover" -> listOf("Continue", "Cancel")
            normalizedMode == "input" -> emptyList()
            else -> listOf("Approve", "Cancel")
        }
        val cleanTitle = title.ifBlank {
            when (normalizedMode) {
                "takeover" -> "Your turn in app"
                "input" -> "Remote agent needs input"
                else -> "Approve remote action"
            }
        }

        val overlayShown = showAskOverlay(askId, normalizedMode, cleanTitle, body, effectiveChoices)
        if (!overlayShown) {
            postAskNotification(askId, normalizedMode, cleanTitle, body, effectiveChoices)
        }

        val effectiveTimeout = timeoutMs.coerceIn(5_000L, 600_000L)
        return try {
            runBlocking {
                withTimeoutOrNull(effectiveTimeout) { deferred.await() }
                    ?: "Timed out waiting for user response"
            }
        } finally {
            pendingAskRef.compareAndSet(pendingAskRef.get()?.takeIf { it.id == askId }, null)
            dismissAskOverlay()
            notifManager.cancel(NOTIF_MCP_ASK_ID)
        }
    }

    private fun resolvePendingAsk(askId: String?, response: String, approveAction: Boolean) {
        val current = pendingAskRef.get() ?: return
        if (askId != null && current.id != askId) return
        if (approveAction) {
            driver.approvedForNextAction = true
        }
        current.deferred.complete(response)
        pendingAskRef.compareAndSet(current, null)
        dismissAskOverlay()
        notifManager.cancel(NOTIF_MCP_ASK_ID)
    }

    private fun cancelPendingAsk(reason: String) {
        val prev = pendingAskRef.getAndSet(null)
        prev?.deferred?.complete(reason)
        dismissAskOverlay()
        runCatching { notifManager.cancel(NOTIF_MCP_ASK_ID) }
    }

    private fun handleAskNotificationResponse(intent: Intent) {
        val askId = intent.getStringExtra(EXTRA_ASK_ID)
        val inlineReply = RemoteInput.getResultsFromIntent(intent)
            ?.getCharSequence(KEY_ASK_INLINE_REPLY)
            ?.toString()
            ?.trim()
            .orEmpty()
        if (inlineReply.isNotEmpty()) {
            resolvePendingAsk(askId, inlineReply, approveAction = true)
            return
        }
        val choice = intent.getStringExtra(EXTRA_ASK_CHOICE)?.trim().orEmpty()
        if (choice.isNotEmpty()) {
            val isApprove = isApprovalLabel(choice)
            resolvePendingAsk(askId, choice, approveAction = isApprove)
        }
    }

    private fun isApprovalLabel(label: String): Boolean =
        label.contains("approve", ignoreCase = true) ||
            label.contains("continue", ignoreCase = true) ||
            label.contains("confirm", ignoreCase = true) ||
            label.equals("yes", ignoreCase = true) ||
            label.equals("ok", ignoreCase = true)

    private fun showAskOverlay(
        askId: String,
        mode: String,
        title: String,
        body: String,
        choices: List<String>,
    ): Boolean {
        val a11y = AatoAccessibilityService.instance ?: return false
        val wm = runCatching { a11y.getSystemService(Context.WINDOW_SERVICE) as WindowManager }.getOrNull() ?: return false
        val dp = a11y.resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()
        val hairlinePx = maxOf(1, (0.75f * dp).toInt())
        val isInputMode = mode == "input"
        val isTakeover = mode == "takeover"

        mainHandler.post {
            dismissAskOverlayOnMain()
            val wrap = LinearLayout(a11y).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(px(14), px(6), px(14), px(12))
            }
            val card = LinearLayout(a11y).apply {
                orientation = LinearLayout.VERTICAL
                elevation = 14f * dp
                setPadding(px(16), px(14), px(16), px(14))
                background = GradientDrawable().apply {
                    setColor(0xFA14141B.toInt())
                    cornerRadius = 22f * dp
                    setStroke(hairlinePx, 0x52FBBF24)
                }
            }

            val headRow = LinearLayout(a11y).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val amberDot = View(a11y).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(0xFFFBBF24.toInt())
                }
            }
            headRow.addView(amberDot, LinearLayout.LayoutParams(px(8), px(8)).apply { marginEnd = px(9) })

            val titleCol = LinearLayout(a11y).apply {
                orientation = LinearLayout.VERTICAL
            }
            titleCol.addView(
                TextView(a11y).apply {
                    text = "REMOTE MCP"
                    setTextColor(0xFFFBBF24.toInt())
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                    letterSpacing = 0.08f
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                },
            )
            titleCol.addView(
                TextView(a11y).apply {
                    text = AndroidMarkdownFormatter.formatOverlayInline(title, AndroidMarkdownFormatter.DARK_FALLBACK)
                    setTextColor(0xFFF5F5F7.toInt())
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    maxLines = 2
                },
            )
            headRow.addView(titleCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

            val cancelBtn = TextView(a11y).apply {
                text = "✕"
                setTextColor(0xFF9898A6.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(0x18FFFFFF)
                }
                setOnClickListener { v ->
                    AatoHaptics.tick(v)
                    resolvePendingAsk(askId, "Cancelled by user", approveAction = false)
                }
            }
            headRow.addView(cancelBtn, LinearLayout.LayoutParams(px(28), px(28)))
            card.addView(headRow)

            if (body.isNotBlank()) {
                card.addView(
                    TextView(a11y).apply {
                        text = AndroidMarkdownFormatter.formatOverlaySpannable(body, AndroidMarkdownFormatter.DARK_FALLBACK)
                        setTextColor(0xFFC8C8D4.toInt())
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                        setLineSpacing(2.5f * dp, 1f)
                        setPadding(0, px(7), 0, px(12))
                        maxLines = 6
                        ellipsize = TextUtils.TruncateAt.END
                    },
                )
            } else {
                card.addView(View(a11y), LinearLayout.LayoutParams(1, px(10)))
            }

            if (isInputMode) {
                val input = EditText(a11y).apply {
                    hint = "Type response…"
                    setHintTextColor(0xFF646474.toInt())
                    setTextColor(0xFFF4F4F7.toInt())
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    inputType = InputType.TYPE_CLASS_TEXT
                    setPadding(px(12), px(10), px(12), px(10))
                    background = GradientDrawable().apply {
                        setColor(0xFF0D0D11.toInt())
                        cornerRadius = 12f * dp
                        setStroke(hairlinePx, 0x22FFFFFF)
                    }
                }
                card.addView(
                    input,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = px(10) },
                )
                val submitRow = LinearLayout(a11y).apply {
                    orientation = LinearLayout.HORIZONTAL
                }
                val sendChip = buildOverlayChip(a11y, "Send", primary = true, dp = dp) { v ->
                    AatoHaptics.confirm(v)
                    val txt = input.text?.toString()?.trim().orEmpty()
                    resolvePendingAsk(askId, txt.ifBlank { "Approved" }, approveAction = true)
                }
                val cancelChip = buildOverlayChip(a11y, "Cancel", primary = false, dp = dp) { v ->
                    AatoHaptics.tick(v)
                    resolvePendingAsk(askId, "Cancelled by user", approveAction = false)
                }
                submitRow.addView(sendChip, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                submitRow.addView(
                    cancelChip,
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = px(8) },
                )
                card.addView(submitRow)
            } else {
                val rows = choices.chunked(2)
                rows.forEachIndexed { rowIndex, rowItems ->
                    val btnRow = LinearLayout(a11y).apply {
                        orientation = LinearLayout.HORIZONTAL
                    }
                    rowItems.forEachIndexed { idx, label ->
                        val isPrimary = rowIndex == 0 && idx == 0
                        val chip = buildOverlayChip(a11y, label, primary = isPrimary, dp = dp) { v ->
                            if (isPrimary) AatoHaptics.confirm(v) else AatoHaptics.tick(v)
                            val approve = isPrimary || isApprovalLabel(label)
                            val response = if (isTakeover && label.equals("Continue", ignoreCase = true)) {
                                "Done — continue from the current screen."
                            } else {
                                label
                            }
                            resolvePendingAsk(askId, response, approveAction = approve)
                        }
                        btnRow.addView(
                            chip,
                            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                                if (idx > 0) marginStart = px(8)
                            },
                        )
                    }
                    card.addView(
                        btnRow,
                        LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                        ).apply {
                            if (rowIndex > 0) topMargin = px(8)
                        },
                    )
                }
            }

            wrap.addView(card)

            val flags = if (isInputMode) {
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
            } else {
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
            }
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                flags,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = if (isTakeover) Gravity.TOP else Gravity.BOTTOM
                y = px(if (isTakeover) 42 else 28)
            }

            runCatching {
                wm.addView(wrap, lp)
                activeAskOverlayView = wrap
            }.onFailure {
                postAskNotification(askId, mode, title, body, choices)
            }
        }
        return true
    }

    private fun buildOverlayChip(
        ctx: Context,
        label: String,
        primary: Boolean,
        dp: Float,
        onClick: (View) -> Unit,
    ): TextView = TextView(ctx).apply {
        text = label
        setTextColor(if (primary) 0xFF09090B.toInt() else 0xFFF2F2F7.toInt())
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        typeface = Typeface.create("sans-serif-medium", if (primary) Typeface.BOLD else Typeface.NORMAL)
        gravity = Gravity.CENTER
        maxLines = 2
        setPadding((14 * dp).toInt(), (10 * dp).toInt(), (14 * dp).toInt(), (10 * dp).toInt())
        background = GradientDrawable().apply {
            setColor(if (primary) 0xFFF4F4F6.toInt() else 0xFF262630.toInt())
            cornerRadius = 99f * dp
        }
        setOnClickListener(onClick)
    }

    private fun dismissAskOverlay() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            dismissAskOverlayOnMain()
        } else {
            mainHandler.post { dismissAskOverlayOnMain() }
        }
    }

    private fun dismissAskOverlayOnMain() {
        val view = activeAskOverlayView ?: return
        activeAskOverlayView = null
        val a11y = AatoAccessibilityService.instance
        val wm = runCatching {
            (a11y ?: this).getSystemService(Context.WINDOW_SERVICE) as WindowManager
        }.getOrNull()
        if (view.isAttachedToWindow) {
            runCatching { wm?.removeViewImmediate(view) }
        }
    }

    private fun postAskNotification(
        askId: String,
        mode: String,
        title: String,
        body: String,
        choices: List<String>,
    ) {
        val openPi = openMcpPendingIntent(210)
        val fallbackBody = body.ifBlank { "A remote agent is waiting for your confirmation." }
        val cleanTitle = AndroidMarkdownFormatter.formatNotificationInline("Remote MCP · $title")
        val previewBody = AndroidMarkdownFormatter.formatNotificationPreview(fallbackBody)
        val styledBody = AndroidMarkdownFormatter.formatForNotification(fallbackBody)
        val builder = NotificationCompat.Builder(this, AatoAgentService.CHANNEL_NEEDS_YOU)
            .setSmallIcon(R.drawable.ic_aato_notification)
            .setColor(0xFFFBBF24.toInt())
            .setContentTitle(cleanTitle)
            .setContentText(previewBody)
            .setStyle(NotificationCompat.BigTextStyle().bigText(styledBody))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(openPi)

        if (mode == "input") {
            val remoteInput = RemoteInput.Builder(KEY_ASK_INLINE_REPLY)
                .setLabel("Reply to remote agent…")
                .build()
            val replyPi = PendingIntent.getService(
                this,
                211,
                Intent(this, AatoMcpService::class.java)
                    .setAction(ACTION_ASK_RESPONSE)
                    .putExtra(EXTRA_ASK_ID, askId),
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            builder.addAction(
                NotificationCompat.Action.Builder(0, "Reply", replyPi)
                    .addRemoteInput(remoteInput)
                    .build(),
            )
        } else {
            choices.take(2).forEachIndexed { idx, choice ->
                val pi = PendingIntent.getService(
                    this,
                    212 + idx,
                    Intent(this, AatoMcpService::class.java)
                        .setAction(ACTION_ASK_RESPONSE)
                        .putExtra(EXTRA_ASK_ID, askId)
                        .putExtra(EXTRA_ASK_CHOICE, choice),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
                builder.addAction(0, choice, pi)
            }
        }
        notifManager.notify(NOTIF_MCP_ASK_ID, builder.build())
    }

    // -------------------------------------------------------------------------
    // Persistent Foreground Notification
    // -------------------------------------------------------------------------

    private fun ensureNotificationChannels() {
        val mcpChannel = NotificationChannel(
            CHANNEL_MCP,
            "Remote Control (MCP)",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Persistent status while Aato's local MCP server is listening for remote agents."
            setShowBadge(false)
        }
        val askChannel = NotificationChannel(
            AatoAgentService.CHANNEL_NEEDS_YOU,
            "Needs your input",
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = "Urgent alerts when Aato pauses for password, OTP, approval, or a choice."
        }
        notifManager.createNotificationChannels(listOf(mcpChannel, askChannel))
    }

    private fun openMcpPendingIntent(reqCode: Int): PendingIntent =
        PendingIntent.getActivity(
            this,
            reqCode,
            Intent(this, MainActivity::class.java)
                .putExtra(MainActivity.EXTRA_OPEN_SHEET, "mcp")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    private fun buildForegroundNotification(
        port: Int,
        endpoints: List<McpEndpoint>,
        activeTool: String?,
    ): Notification {
        val openPi = openMcpPendingIntent(201)
        val stopPi = PendingIntent.getService(
            this,
            202,
            Intent(this, AatoMcpService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val primaryUrl = endpoints.firstOrNull()?.url ?: "http://127.0.0.1:$port/mcp"
        val title = if (activeTool != null) {
            "Aato MCP · Running $activeTool"
        } else {
            "Aato MCP · Listening on :$port"
        }
        val subtitle = if (activeTool != null) {
            "$primaryUrl · Volume Down to stop"
        } else {
            primaryUrl
        }
        return NotificationCompat.Builder(this, CHANNEL_MCP)
            .setSmallIcon(R.drawable.ic_aato_notification)
            .setColor(0xFF34D399.toInt())
            .setContentTitle(title)
            .setContentText(subtitle)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(openPi)
            .addAction(0, "Stop", stopPi)
            .build()
    }

    private fun updateForegroundNotification() {
        val cur = _state.value
        if (!cur.running) return
        notifManager.notify(
            NOTIF_MCP_ID,
            buildForegroundNotification(cur.port, cur.endpoints, cur.activeTool),
        )
    }
}
