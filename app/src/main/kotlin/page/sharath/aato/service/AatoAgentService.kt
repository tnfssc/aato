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
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.core.app.RemoteInput
import androidx.core.app.ServiceCompat
import page.sharath.aato.AatoApp
import page.sharath.aato.R
import page.sharath.aato.core.AgentSession
import page.sharath.aato.core.ProviderClient
import page.sharath.aato.data.StreamStore
import page.sharath.aato.driver.AndroidShellSandbox
import page.sharath.aato.driver.AndroidSurfaceDriver
import page.sharath.aato.ui.AndroidMarkdownFormatter
import page.sharath.aato.ui.MainActivity
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Foreground execution service owning per-chat Pi/OpenCode-inspired [AgentSession] instances.
 *
 * Notification architecture (ZERO spam, strictly ordered, inline-replyable, MessagingStyle):
 * - Slot 1 (`NOTIF_LIVE_ID`): Silent ongoing progress (Android 16 Promoted Live Update + ProgressStyle segments)
 *   with single `Stop` button; removed safely via `activeRunCount` only when the last run ends.
 * - Slot 2 (`chatNotifId(chatId)`): Strictly ONE `MessagingStyle` notification per chat, replaced in-place
 *   showing the last 5 non-whisper messages in exact chronological order.
 *   - On `ask()`: includes direct `RemoteInput` inline Reply + at most 1 short crisp button (`Continue` / `Approve`).
 *   - Cancelled automatically whenever the user opens that chat in MainActivity or the Floating Bubble.
 */
class AatoAgentService : Service() {
    companion object {
        const val CHANNEL_LIVE = "aato_live_progress"
        const val CHANNEL_NEEDS_YOU = "aato_needs_you"
        const val CHANNEL_UPDATES = "aato_updates"

        private const val NOTIF_LIVE_ID = 4101
        private const val NOTIF_CHAT_BASE_ID = 4300

        const val EXTRA_CHAT_ID = "chat_id"
        const val EXTRA_PROMPT = "prompt"
        const val EXTRA_IMAGE_B64 = "image_b64"
        const val EXTRA_IMAGE_MIME = "image_mime"
        const val EXTRA_APPROVE_NEXT = "approve_next"
        const val EXTRA_RESUMING_BG = "resuming_bg"
        const val EXTRA_ALREADY_APPENDED = "already_appended"
        const val EXTRA_ACTION = "action"
        const val ACTION_RUN = "run"
        const val ACTION_STOP = "stop"
        const val ACTION_RESET = "reset"

        fun chatNotifId(chatId: String): Int = NOTIF_CHAT_BASE_ID + ((chatId.hashCode() and 0x7FFF) % 500)

        fun cancelChatNotification(context: Context, chatId: String?) {
            val nm = context.getSystemService(NotificationManager::class.java)
            if (chatId.isNullOrBlank()) return
            nm.cancel(chatNotifId(chatId))
        }

        fun sendPrompt(
            context: Context,
            prompt: String,
            chatId: String? = null,
            imageBase64: String? = null,
            imageMime: String = "image/jpeg",
            approveNextAction: Boolean = false,
            resumingFromBackground: Boolean = false,
            alreadyAppended: Boolean = false,
        ) {
            val targetChatId = chatId?.takeIf { it.isNotBlank() } ?: AatoApp.instance.chats.activeChatId.value
            val app = AatoApp.instance
            val live = app.liveState.value

            // If Screen Control was paused for banking and neither Shizuku Zero-A11y nor On-Demand
            // auto-enable is active, queue the prompt so flipping Control back on auto-runs it!
            val shizukuReady = ShizukuControlClient.isReady()
            val onDemandReady = app.prefs.onDemandControlEnabled &&
                AatoControlManager.hasSecureSettingsPermission(context)
            if (!AatoAccessibilityService.connected.value && !shizukuReady && !onDemandReady && app.prefs.bankingPausedByUser) {
                if (!alreadyAppended) {
                    app.chats.append(
                        targetChatId,
                        StreamStore.Entry(
                            kind = StreamStore.Kind.USER,
                            body = prompt,
                            meta = if (imageBase64 != null) "image" else "",
                        ),
                    )
                }
                app.queuePendingPrompt(
                    AatoApp.PendingPrompt(
                        chatId = targetChatId,
                        prompt = prompt,
                        imageBase64 = imageBase64,
                        imageMime = imageMime,
                        approveNextAction = approveNextAction,
                    ),
                )
                return
            }

            // Pi-style mid-run steering: if this exact chat is already running, steer it in-place without killing!
            val svc = activeInstance
            if (svc != null && live.running && live.runningChatId == targetChatId && imageBase64 == null) {
                svc.steerChatImmediately(targetChatId, prompt, alreadyAppended = alreadyAppended)
                return
            }

            val intent = Intent(context, AatoAgentService::class.java).apply {
                putExtra(EXTRA_ACTION, ACTION_RUN)
                putExtra(EXTRA_CHAT_ID, targetChatId)
                putExtra(EXTRA_PROMPT, prompt)
                putExtra(EXTRA_APPROVE_NEXT, approveNextAction)
                putExtra(EXTRA_RESUMING_BG, resumingFromBackground)
                putExtra(EXTRA_ALREADY_APPENDED, alreadyAppended)
                if (imageBase64 != null) {
                    putExtra(EXTRA_IMAGE_B64, imageBase64)
                    putExtra(EXTRA_IMAGE_MIME, imageMime)
                }
            }
            try {
                context.startForegroundService(intent)
            } catch (_: ForegroundServiceStartNotAllowedException) {
                postBackgroundFallbackNotification(context, targetChatId, prompt)
            } catch (_: Throwable) {
                postBackgroundFallbackNotification(context, targetChatId, prompt)
            }
        }

        /**
         * Immediately re-posts the chat's `MessagingStyle` notification with `setOnlyAlertOnce(true)`
         * after an inline `RemoteInput` reply, clearing Android's inline spinner cleanly.
         */
        fun repostInlineReplyFeedback(context: Context, chatId: String) {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            ensureChannelsStatic(nm)
            val notifId = chatNotifId(chatId)
            val openPi = openChatPendingIntentStatic(context, chatId, notifId)
            val style = buildMessagingStyle(context, chatId, "Aato", "Working on your reply…")
            val n = NotificationCompat.Builder(context, CHANNEL_UPDATES)
                .setSmallIcon(R.drawable.ic_aato_notification)
                .setColor(0xFF34D399.toInt())
                .setStyle(style)
                .setWhen(System.currentTimeMillis())
                .setShowWhen(true)
                .setOnlyAlertOnce(true)
                .setAutoCancel(true)
                .setContentIntent(openPi)
                .build()
            nm.notify(notifId, n)
        }

        private fun postBackgroundFallbackNotification(context: Context, chatId: String, prompt: String) {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            ensureChannelsStatic(nm)
            val notifId = chatNotifId(chatId)
            val openPi = openChatPendingIntentStatic(context, chatId, notifId)
            val body = "Tap to open Aato and run: ${prompt.take(120)}"
            val n = NotificationCompat.Builder(context, CHANNEL_UPDATES)
                .setSmallIcon(R.drawable.ic_aato_notification)
                .setColor(0xFFFBBF24.toInt())
                .setContentTitle("Aato needs foreground to start")
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setWhen(System.currentTimeMillis())
                .setShowWhen(true)
                .setAutoCancel(true)
                .setContentIntent(openPi)
                .build()
            nm.notify(notifId, n)
        }

        private fun ensureChannelsStatic(nm: NotificationManager) {
            val live = NotificationChannel(CHANNEL_LIVE, "Live progress", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Silent ongoing progress while Aato works."
                setShowBadge(false)
            }
            val ask = NotificationChannel(CHANNEL_NEEDS_YOU, "Needs your input", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Urgent alerts when Aato pauses for password, OTP, approval, or a choice."
            }
            val updates = NotificationChannel(CHANNEL_UPDATES, "Updates & receipts", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Single latest status update per chat."
            }
            nm.createNotificationChannels(listOf(live, ask, updates))
        }

        private fun openChatPendingIntentStatic(context: Context, chatId: String, reqCode: Int): PendingIntent =
            PendingIntent.getActivity(
                context,
                reqCode,
                Intent(context, MainActivity::class.java)
                    .putExtra(EXTRA_CHAT_ID, chatId)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )

        internal fun buildMessagingStyle(
            @Suppress("UNUSED_PARAMETER") context: Context,
            chatId: String,
            fallbackTitle: String,
            fallbackBody: String,
        ): NotificationCompat.MessagingStyle {
            val userPerson = Person.Builder().setName("You").setKey("user").build()
            val aatoPerson = Person.Builder().setName("Aato").setKey("aato").build()
            val style = NotificationCompat.MessagingStyle(userPerson)
            val chatTitle = AatoApp.instance.chats.getChat(chatId)?.title
                ?.takeIf { it.isNotBlank() && it != "New chat" }
            if (chatTitle != null) {
                style.setConversationTitle(chatTitle)
            }
            val recent = AatoApp.instance.chats.entriesFor(chatId)
                .filter { it.kind != StreamStore.Kind.WHISPER }
                .takeLast(5)
            if (recent.isEmpty()) {
                val msg = AndroidMarkdownFormatter.formatNotificationMessage(
                    title = fallbackTitle,
                    body = fallbackBody.ifBlank { fallbackTitle.ifBlank { "Aato" } },
                )
                style.addMessage(msg, System.currentTimeMillis(), aatoPerson)
            } else {
                for (entry in recent) {
                    val sender = if (entry.kind == StreamStore.Kind.USER) userPerson else aatoPerson
                    val formatted: CharSequence = if (entry.kind == StreamStore.Kind.USER) {
                        entry.body.trim()
                    } else {
                        AndroidMarkdownFormatter.formatNotificationMessage(entry.title, entry.body)
                    }
                    if (formatted.isNotBlank()) {
                        style.addMessage(formatted, entry.timestampMs, sender)
                    }
                }
            }
            return style
        }

        @Volatile
        private var activeInstance: AatoAgentService? = null

        fun stopActiveRun(context: Context) {
            val svc = activeInstance
            if (svc != null) {
                svc.stopRunImmediately()
                return
            }
            val intent = Intent(context, AatoAgentService::class.java).apply {
                putExtra(EXTRA_ACTION, ACTION_STOP)
            }
            runCatching { context.startService(intent) }
        }

        fun resetChat(context: Context, chatId: String? = null) {
            val targetChatId = chatId?.takeIf { it.isNotBlank() } ?: AatoApp.instance.chats.activeChatId.value
            val svc = activeInstance
            if (svc != null) {
                svc.resetChatImmediately(targetChatId)
                return
            }
            AatoApp.instance.chats.clearChat(targetChatId)
            cancelChatNotification(context, targetChatId)
        }

        fun evictChatSession(chatId: String) {
            activeInstance?.sessions?.remove(chatId)?.reset()
        }
    }

    private val worker: ExecutorService = Executors.newSingleThreadExecutor()
    private val sessions = ConcurrentHashMap<String, AgentSession>()
    private val activeRunCount = AtomicInteger(0)
    private val activeWakeLock = AtomicReference<PowerManager.WakeLock?>(null)
    private lateinit var notifManager: NotificationManager
    private lateinit var driver: AndroidSurfaceDriver
    private lateinit var sandbox: AndroidShellSandbox

    @Volatile
    private var activeSession: AgentSession? = null

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        notifManager = getSystemService(NotificationManager::class.java)
        ensureChannelsStatic(notifManager)
        driver = AndroidSurfaceDriver(this)
        sandbox = AndroidShellSandbox(this, driver)
    }

    private fun sessionFor(chatId: String): AgentSession = sessions.computeIfAbsent(chatId) { id ->
        val app = AatoApp.instance
        AgentSession(
            driver = driver,
            memory = app.memory,
            sandbox = sandbox,
            llm = app.providerClient,
            configProvider = { app.prefs.toRequestConfig("ses_$id") },
            historyFile = app.chats.historyFile(id),
            sessionId = "ses_$id",
            harnessDir = java.io.File(filesDir, page.sharath.aato.core.HarnessProfile.HARNESS_DIR_NAME).toPath(),
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.getStringExtra(EXTRA_ACTION) ?: ACTION_RUN
        val chatId = intent?.getStringExtra(EXTRA_CHAT_ID)?.takeIf { it.isNotBlank() }
            ?: AatoApp.instance.chats.activeChatId.value
        when (action) {
            ACTION_STOP -> {
                stopRunImmediately()
                return START_NOT_STICKY
            }
            ACTION_RESET -> {
                resetChatImmediately(chatId)
                return START_NOT_STICKY
            }
            else -> {
                val prompt = intent?.getStringExtra(EXTRA_PROMPT)?.trim().orEmpty()
                if (prompt.isEmpty()) return START_NOT_STICKY
                val imgB64 = intent?.getStringExtra(EXTRA_IMAGE_B64)
                val imgMime = intent?.getStringExtra(EXTRA_IMAGE_MIME) ?: "image/jpeg"
                val approveNext = intent?.getBooleanExtra(EXTRA_APPROVE_NEXT, false) == true
                val resumingBg = intent?.getBooleanExtra(EXTRA_RESUMING_BG, false) == true
                val alreadyAppended = intent?.getBooleanExtra(EXTRA_ALREADY_APPENDED, false) == true

                val liveNow = AatoApp.instance.liveState.value
                if (liveNow.running && liveNow.runningChatId == chatId && imgB64 == null) {
                    steerChatImmediately(chatId, prompt, alreadyAppended = alreadyAppended)
                    return START_NOT_STICKY
                }

                val notif = buildLiveNotification(chatId, "Thinking…", 0, null)
                val hasMicPerm = androidx.core.content.ContextCompat.checkSelfPermission(
                    this,
                    android.Manifest.permission.RECORD_AUDIO,
                ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                startAgentForeground(notif, hasMicPerm)
                runPromptAsync(chatId, prompt, imgB64, imgMime, approveNext, resumingBg, alreadyAppended)
                return START_NOT_STICKY
            }
        }
    }

    // Manifest declares android:foregroundServiceType="specialUse|microphone"; AGP debug lint misses it across .dev suffix.
    @SuppressLint("ForegroundServiceType")
    private fun startAgentForeground(notif: Notification, hasMicPerm: Boolean) {
        if (Build.VERSION.SDK_INT >= 34) {
            val wantFgsType = if (hasMicPerm) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            }
            try {
                ServiceCompat.startForeground(this, NOTIF_LIVE_ID, notif, wantFgsType)
            } catch (_: RuntimeException) {
                ServiceCompat.startForeground(
                    this,
                    NOTIF_LIVE_ID,
                    notif,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                )
            }
        } else if (hasMicPerm) {
            try {
                ServiceCompat.startForeground(
                    this,
                    NOTIF_LIVE_ID,
                    notif,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
                )
            } catch (_: RuntimeException) {
                ServiceCompat.startForeground(this, NOTIF_LIVE_ID, notif, 0)
            }
        } else {
            ServiceCompat.startForeground(this, NOTIF_LIVE_ID, notif, 0)
        }
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        val app = AatoApp.instance
        val runningChatId = app.liveState.value.runningChatId
        driver.cancelled = true
        activeSession?.stop()
        activeWakeLock.getAndSet(null)?.let { wl ->
            runCatching { if (wl.isHeld) wl.release() }
        }
        if (!runningChatId.isNullOrBlank()) {
            app.chats.append(
                runningChatId,
                StreamStore.Entry(
                    kind = StreamStore.Kind.WHISPER,
                    title = "Paused",
                    body = "Background time limit reached — reply to continue.",
                )
            )
            postUpdateNotification(runningChatId, "Aato paused", "Background time limit reached — tap or reply to continue.")
        }
        AatoAccessibilityService.instance?.overlay?.onRunStopped()
        app.updateLiveState {
            it.copy(
                running = false,
                runningChatId = null,
                status = "",
                streamingText = "",
                thinkingText = "",
            )
        }
        activeRunCount.set(0)
        notifManager.cancel(NOTIF_LIVE_ID)
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        AatoControlManager.releaseAfterRunIfIdle(this)
        stopSelf(startId)
    }

    private fun steerChatImmediately(chatId: String, message: String, alreadyAppended: Boolean = false) {
        val trimmed = message.trim()
        if (trimmed.isEmpty()) return
        val session = sessions[chatId] ?: return
        session.steer(trimmed)
        if (!alreadyAppended) {
            AatoApp.instance.chats.append(
                chatId,
                StreamStore.Entry(
                    kind = StreamStore.Kind.USER,
                    body = trimmed,
                    meta = "steer",
                )
            )
        }
        AatoAccessibilityService.instance?.overlay?.onRunStatus(
            chatId,
            "Steering: ${trimmed.take(28)}",
            AatoApp.instance.liveState.value.step,
        )
    }

    private fun stopRunImmediately() {
        driver.cancelled = true
        activeSession?.stop()
        AatoAccessibilityService.instance?.overlay?.onRunStopped()
        AatoApp.instance.updateLiveState {
            it.copy(
                running = false,
                runningChatId = null,
                status = "",
                streamingText = "",
                thinkingText = "",
            )
        }
        if (activeRunCount.get() <= 0) {
            notifManager.cancel(NOTIF_LIVE_ID)
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            AatoControlManager.releaseAfterRunIfIdle(this)
            stopSelf()
        }
    }

    private fun resetChatImmediately(chatId: String) {
        if (AatoApp.instance.liveState.value.runningChatId == chatId) {
            stopRunImmediately()
        }
        sessions.remove(chatId)?.reset()
        AatoApp.instance.chats.clearChat(chatId)
        cancelChatNotification(this, chatId)
    }

    private fun finishRunForegroundSlot() {
        if (activeRunCount.decrementAndGet() <= 0) {
            activeRunCount.set(0)
            notifManager.cancel(NOTIF_LIVE_ID)
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            stopSelf()
        }
    }

    private fun runPromptAsync(
        chatId: String,
        prompt: String,
        imgB64: String?,
        imgMime: String,
        approveNext: Boolean,
        resumingFromBackground: Boolean,
        alreadyAppended: Boolean,
    ) {
        val app = AatoApp.instance
        activeRunCount.incrementAndGet()

        if (app.prefs.getApiKey().isBlank()) {
            app.chats.append(
                chatId,
                StreamStore.Entry(
                    kind = StreamStore.Kind.ERROR,
                    title = "API key needed",
                    body = "Open Settings and add your API key.",
                )
            )
            finishRunForegroundSlot()
            return
        }

        if (app.liveState.value.running) {
            driver.cancelled = true
            activeSession?.stop()
        }

        val chatBefore = app.chats.getChat(chatId)
        val wasPausedAsk = chatBefore?.pendingAsk == true
        val savedTargetPkg = chatBefore?.lastTargetPackage.orEmpty()

        app.chats.resolveAllAsks(chatId)
        if (!alreadyAppended) {
            app.chats.append(
                chatId,
                StreamStore.Entry(
                    kind = StreamStore.Kind.USER,
                    body = prompt,
                    meta = if (imgB64 != null) "image" else "",
                ),
            )
            cancelChatNotification(this, chatId)
        }
        AatoAccessibilityService.instance?.overlay?.dismissAskOverlay()

        worker.execute {
            val wakeLock = runCatching {
                (getSystemService(Context.POWER_SERVICE) as PowerManager)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "aato:agent_run")
                    .apply {
                        setReferenceCounted(false)
                        acquire(10 * 60 * 1000L)
                    }
            }.getOrNull()
            activeWakeLock.set(wakeLock)

            try {
                val session = sessionFor(chatId)
                activeSession = session
                driver.cancelled = false
                if (approveNext) driver.approvedForNextAction = true

                val turnStartMs = System.currentTimeMillis()
                val modelShort = app.prefs.getModel().substringAfterLast('/')
                var cliStepCount = 0
                var totalTokens = 0
                var totalCostUsd = 0.0
                var currentPlanState: AgentSession.PlanState? = session.currentPlan

                app.updateLiveState {
                    it.copy(
                        running = true,
                        runningChatId = chatId,
                        status = "Thinking…",
                        step = 0,
                        lastCommand = "",
                        recentCommands = emptyList(),
                        pendingAskId = null,
                        streamingText = "",
                        thinkingText = "",
                        plan = currentPlanState,
                        liveTokens = 0,
                        liveCostUsd = 0.0,
                        startedAtMs = turnStartMs,
                        latestArtifactPath = null,
                    )
                }
                AatoAccessibilityService.instance?.setAutomationProfileActive(true)
                AatoAccessibilityService.instance?.overlay?.onRunStarted(chatId, "Thinking…")

                // CRITICAL UX FIX: If the user resumed a paused ask() from inside Aato's MainActivity,
                // automatically return to the app the agent was previously controlling so it doesn't wake up stranded on Aato!
                if (wasPausedAsk && savedTargetPkg.isNotBlank() && savedTargetPkg != packageName && !resumingFromBackground) {
                    val fgNow = AatoAccessibilityService.instance?.getCurrentState()?.packageName.orEmpty()
                    if (fgNow == packageName || MainActivity.isForeground) {
                        app.updateLiveState { it.copy(status = "Returning to app…") }
                        runCatching {
                            val openRes = driver.openApp(savedTargetPkg)
                            if (openRes.startsWith("App not found") || openRes.startsWith("Could not")) {
                                driver.pressKey("back")
                            }
                            val deadline = System.currentTimeMillis() + 1800L
                            while (System.currentTimeMillis() < deadline) {
                                Thread.sleep(150L)
                                val pkg = AatoAccessibilityService.instance?.getCurrentState()?.packageName.orEmpty()
                                if (pkg.isNotBlank() && pkg != packageName) break
                            }
                        }
                    }
                }

                val res = session.runTurn(
                    userPrompt = prompt,
                    attachedImageBase64 = imgB64,
                    attachedImageMime = imgMime,
                    ownPackageName = packageName,
                    listener = object : AgentSession.Listener {
                        override fun onStatus(status: String, step: Int, maxSteps: Int) {
                            app.updateLiveState {
                                it.copy(
                                    status = status,
                                    step = step,
                                    maxSteps = maxSteps,
                                    streamingText = "",
                                )
                            }
                            AatoAccessibilityService.instance?.overlay?.onRunStatus(chatId, status, step)
                            notifManager.notify(NOTIF_LIVE_ID, buildLiveNotification(chatId, status, step, currentPlanState))
                        }

                        override fun onThinkingDelta(delta: String) {
                            app.updateLiveState {
                                it.copy(thinkingText = (it.thinkingText + delta).takeLast(4000))
                            }
                        }

                        override fun onTextDelta(delta: String) {
                            app.updateLiveState {
                                it.copy(streamingText = (it.streamingText + delta).takeLast(8000))
                            }
                        }

                        override fun onPlanUpdated(plan: AgentSession.PlanState) {
                            currentPlanState = plan
                            app.updateLiveState { it.copy(plan = plan) }
                            AatoAccessibilityService.instance?.overlay?.onRunPlan(
                                chatId,
                                plan.progressLabel(),
                                plan.completedCount,
                                plan.items.size,
                            )
                            val live = app.liveState.value
                            notifManager.notify(
                                NOTIF_LIVE_ID,
                                buildLiveNotification(
                                    chatId,
                                    plan.progressLabel().ifBlank { live.status },
                                    live.step,
                                    plan,
                                ),
                            )
                        }

                        override fun onArtifact(artifact: AgentSession.Artifact) {
                            app.updateLiveState { it.copy(latestArtifactPath = artifact.path) }
                            app.chats.append(
                                chatId,
                                StreamStore.Entry(
                                    kind = StreamStore.Kind.WHISPER,
                                    title = artifact.caption.ifBlank { "Captured ${artifact.kind}" },
                                    body = artifact.path,
                                    meta = "artifact|${artifact.kind}|${artifact.path}|${artifact.width}x${artifact.height}",
                                )
                            )
                        }

                        override fun onStepMetrics(step: Int, usage: ProviderClient.Usage) {
                            totalTokens += usage.totalTokens
                            totalCostUsd += usage.estCostUsd
                            app.updateLiveState {
                                it.copy(
                                    liveTokens = totalTokens,
                                    liveCostUsd = totalCostUsd,
                                )
                            }
                        }

                        override fun onCliLog(step: AgentSession.StepLog) {
                            cliStepCount++
                            app.updateLiveState {
                                it.copy(
                                    lastCommand = step.command,
                                    recentCommands = (it.recentCommands + "$ ${step.command}").takeLast(8),
                                )
                            }
                            AatoAccessibilityService.instance?.overlay?.onRunCli(step.command, step.outputPreview, step.exitCode)
                            app.chats.append(
                                chatId,
                                StreamStore.Entry(
                                    kind = StreamStore.Kind.WHISPER,
                                    title = step.status,
                                    body = step.command,
                                    meta = "${step.exitCode}|${step.durationMs}|${step.outputPreview}",
                                )
                            )
                        }

                        override fun onNotify(payload: AgentSession.NotifyPayload) {
                            app.chats.append(
                                chatId,
                                StreamStore.Entry(
                                    kind = StreamStore.Kind.NOTIFY,
                                    title = payload.title,
                                    body = payload.body,
                                    choices = listOfNotNull(payload.actionLabel),
                                )
                            )
                            AatoAccessibilityService.instance?.overlay?.onRunNotify(chatId, payload.title, payload.body)
                            postUpdateNotification(chatId, payload.title, payload.body)
                        }

                        override fun onAsk(payload: AgentSession.AskPayload) {
                            val choices = when {
                                payload.choices.isNotEmpty() -> payload.choices
                                payload.mode == AgentSession.AskMode.TAKEOVER -> listOf("Continue")
                                else -> listOf("Approve", "Cancel")
                            }
                            if (payload.targetPackage.isNotBlank() && payload.targetPackage != packageName) {
                                app.chats.setTargetPackage(chatId, payload.targetPackage)
                            }
                            val entry = app.chats.append(
                                chatId,
                                StreamStore.Entry(
                                    kind = StreamStore.Kind.ASK,
                                    title = payload.title,
                                    body = payload.body,
                                    choices = choices,
                                    meta = "${payload.mode.name}|${payload.targetPackage}",
                                )
                            )
                            app.updateLiveState { it.copy(pendingAskId = entry.id) }
                            postAskNotification(chatId, payload.title, payload.body, payload.mode, choices)
                        }

                        override fun onDone(payload: AgentSession.DonePayload) {
                            val durationMs = (System.currentTimeMillis() - turnStartMs).coerceAtLeast(1L)
                            val telemetryMeta = "$cliStepCount|$durationMs|$totalTokens|${String.format(Locale.ROOT, "%.4f", totalCostUsd)}|$modelShort"
                            app.chats.append(
                                chatId,
                                StreamStore.Entry(
                                    kind = StreamStore.Kind.DONE,
                                    title = payload.title,
                                    body = payload.body,
                                    meta = telemetryMeta,
                                )
                            )
                            // Only post completion notification if Aato isn't already visible in foreground
                            val fgNow = AatoAccessibilityService.instance?.getCurrentState()?.packageName.orEmpty()
                            if (fgNow != packageName && !MainActivity.isForeground) {
                                postUpdateNotification(chatId, payload.title, payload.body)
                            } else if (alreadyAppended) {
                                cancelChatNotification(this@AatoAgentService, chatId)
                            }
                        }

                        override fun onError(message: String) {
                            app.chats.append(
                                chatId,
                                StreamStore.Entry(
                                    kind = StreamStore.Kind.ERROR,
                                    title = "Stopped with error",
                                    body = message,
                                )
                            )
                        }

                        override fun onStopped() {
                            app.chats.append(
                                chatId,
                                StreamStore.Entry(
                                    kind = StreamStore.Kind.WHISPER,
                                    title = "Stopped",
                                    body = "Control returned to you.",
                                )
                            )
                        }
                    },
                )

                // Only clear live state if no newer run has taken over
                if (activeRunCount.get() <= 1) {
                    app.updateLiveState {
                        it.copy(
                            running = false,
                            runningChatId = null,
                            status = "",
                            streamingText = "",
                            thinkingText = "",
                        )
                    }
                }

                // Hand outcome cleanly to the Messenger-style Floating Bubble overlay
                val onDemandActive = app.prefs.onDemandControlEnabled &&
                    AatoControlManager.hasSecureSettingsPermission(this)
                val overlay = AatoAccessibilityService.instance?.overlay
                when (res.outcome) {
                    AgentSession.TurnResult.Outcome.ASK -> {
                        val ask = res.ask
                        if (ask != null && !onDemandActive) {
                            overlay?.onRunAsk(chatId, ask)
                        } else {
                            overlay?.onRunStopped()
                        }
                    }
                    AgentSession.TurnResult.Outcome.DONE -> {
                        if (!onDemandActive) {
                            overlay?.onRunDone(chatId, res.done?.title.orEmpty().ifBlank { "Done" }, res.done?.body.orEmpty())
                        } else {
                            overlay?.onRunStopped()
                        }
                    }
                    else -> overlay?.onRunStopped()
                }
            } finally {
                activeWakeLock.compareAndSet(wakeLock, null)
                runCatching { if (wakeLock?.isHeld == true) wakeLock.release() }
                AatoControlManager.releaseAfterRunIfIdle(this)
                finishRunForegroundSlot()
            }
        }
    }

    private fun buildLiveNotification(
        chatId: String,
        status: String,
        step: Int,
        plan: AgentSession.PlanState?,
    ): Notification {
        val openPi = openChatPendingIntentStatic(this, chatId, 100)
        val stopPi = PendingIntent.getBroadcast(
            this,
            101,
            Intent(this, AatoActionReceiver::class.java)
                .setAction(AatoActionReceiver.ACTION_STOP)
                .putExtra(AatoActionReceiver.EXTRA_CHAT_ID, chatId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        if (Build.VERSION.SDK_INT >= 36) {
            return runCatching {
                val style = Notification.ProgressStyle().setStyledByProgress(true)
                if (plan != null && plan.items.isNotEmpty()) {
                    val segments = plan.items.map { Notification.ProgressStyle.Segment(100) }
                    style.setProgressSegments(segments)
                    style.setProgress((plan.completedCount * 100).coerceIn(0, plan.items.size * 100))
                } else {
                    style.setProgressIndeterminate(true)
                }
                val shortChip = when {
                    plan != null && plan.items.isNotEmpty() -> "${plan.completedCount}/${plan.items.size}"
                    step > 0 -> "Step $step"
                    else -> "Aato"
                }
                Notification.Builder(this, CHANNEL_LIVE)
                    .setSmallIcon(R.drawable.ic_aato_notification)
                    .setColor(0xFF34D399.toInt())
                    .setContentTitle(if (step > 0) "Aato · Step $step" else "Aato")
                    .setContentText(status)
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
                    .addExtras(Bundle().apply { putBoolean("android.requestPromotedOngoing", true) })
                    .setShortCriticalText(shortChip)
                    .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
                    .setContentIntent(openPi)
                    .setStyle(style)
                    .addAction(Notification.Action.Builder(null, "Stop", stopPi).build())
                    .build()
            }.getOrElse { fallbackLiveNotification(status, step, plan, openPi, stopPi) }
        }
        return fallbackLiveNotification(status, step, plan, openPi, stopPi)
    }

    private fun fallbackLiveNotification(
        status: String,
        step: Int,
        plan: AgentSession.PlanState?,
        openPi: PendingIntent,
        stopPi: PendingIntent,
    ): Notification {
        val builder = NotificationCompat.Builder(this, CHANNEL_LIVE)
            .setSmallIcon(R.drawable.ic_aato_notification)
            .setColor(0xFF34D399.toInt())
            .setContentTitle(if (step > 0) "Aato · Step $step" else "Aato")
            .setContentText(status)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(openPi)
            .addAction(0, "Stop", stopPi)
        if (plan != null && plan.items.isNotEmpty()) {
            builder.setProgress(plan.items.size, plan.completedCount, false)
        } else {
            builder.setProgress(0, 0, true)
        }
        return builder.build()
    }

    /**
     * Strictly ONE `MessagingStyle` notification per chat, replaced in-place, ordered chronologically.
     * Always provides inline `RemoteInput` Reply (reply directly in shade without switching apps!)
     * and at most ONE short guaranteed-readable quick button (`Continue` or `Approve`).
     */
    private fun postAskNotification(
        chatId: String,
        title: String,
        body: String,
        mode: AgentSession.AskMode,
        choices: List<String>,
    ) {
        val notifId = chatNotifId(chatId)
        val openPi = openChatPendingIntentStatic(this, chatId, notifId)

        val remoteInput = RemoteInput.Builder(AatoActionReceiver.KEY_INLINE_REPLY)
            .setLabel("Reply to Aato…")
            .build()
        val replyPi = PendingIntent.getBroadcast(
            this,
            notifId + 1000,
            Intent(this, AatoActionReceiver::class.java)
                .setAction(AatoActionReceiver.ACTION_INLINE_REPLY)
                .putExtra(AatoActionReceiver.EXTRA_CHAT_ID, chatId),
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val replyAction = NotificationCompat.Action.Builder(0, "Reply", replyPi)
            .addRemoteInput(remoteInput)
            .setAllowGeneratedReplies(false)
            .build()

        // Avoid a duplicate heads-up colliding behind our own floating Takeover bar when it's already on screen
        val overlayWillHandleOnScreen = AatoAccessibilityService.instance != null &&
            !MainActivity.isForeground
        val channelId = if (overlayWillHandleOnScreen) CHANNEL_UPDATES else CHANNEL_NEEDS_YOU

        val cleanTitle = AndroidMarkdownFormatter.formatNotificationInline(title.ifBlank { "Needs you" })
        val previewBody = AndroidMarkdownFormatter.formatNotificationPreview(body)
        val builder = NotificationCompat.Builder(this, channelId)
            .setSmallIcon(R.drawable.ic_aato_notification)
            .setColor(0xFFFBBF24.toInt())
            .setContentTitle(cleanTitle)
            .setContentText(previewBody)
            .setStyle(buildMessagingStyle(this, chatId, title.ifBlank { "Needs you" }, body))
            .setPriority(if (overlayWillHandleOnScreen) NotificationCompat.PRIORITY_DEFAULT else NotificationCompat.PRIORITY_HIGH)
            .setWhen(System.currentTimeMillis())
            .setShowWhen(true)
            .setAutoCancel(true)
            .setContentIntent(openPi)
            .addAction(replyAction)

        // Keep at most ONE crisp short action button guaranteed never to truncate in the shade
        val quickLabel = when (mode) {
            AgentSession.AskMode.TAKEOVER -> "Continue"
            AgentSession.AskMode.CHOICE -> choices.firstOrNull()?.takeIf { it.length <= 12 }
            AgentSession.AskMode.INPUT -> null
        }
        if (quickLabel != null) {
            val choicePi = PendingIntent.getBroadcast(
                this,
                notifId + 2000,
                Intent(this, AatoActionReceiver::class.java)
                    .setAction(AatoActionReceiver.ACTION_CHOICE)
                    .putExtra(AatoActionReceiver.EXTRA_CHAT_ID, chatId)
                    .putExtra(AatoActionReceiver.EXTRA_CHOICE_TEXT, quickLabel),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            builder.addAction(0, quickLabel, choicePi)
        }

        notifManager.notify(notifId, builder.build())
    }

    /** Strictly replaces this chat's single notification slot in-place using `MessagingStyle`. */
    private fun postUpdateNotification(chatId: String, title: String, body: String) {
        val notifId = chatNotifId(chatId)
        val openPi = openChatPendingIntentStatic(this, chatId, notifId)
        val cleanTitle = AndroidMarkdownFormatter.formatNotificationInline(title.ifBlank { "Aato" })
        val previewBody = AndroidMarkdownFormatter.formatNotificationPreview(body)
        val n = NotificationCompat.Builder(this, CHANNEL_UPDATES)
            .setSmallIcon(R.drawable.ic_aato_notification)
            .setColor(0xFF34D399.toInt())
            .setContentTitle(cleanTitle)
            .setContentText(previewBody)
            .setStyle(buildMessagingStyle(this, chatId, title.ifBlank { "Aato" }, body))
            .setWhen(System.currentTimeMillis())
            .setShowWhen(true)
            .setOnlyAlertOnce(true)
            .setAutoCancel(true)
            .setContentIntent(openPi)
            .build()
        notifManager.notify(notifId, n)
    }

    override fun onDestroy() {
        if (activeInstance === this) activeInstance = null
        driver.cancelled = true
        activeSession?.stop()
        activeWakeLock.getAndSet(null)?.let { wl ->
            runCatching { if (wl.isHeld) wl.release() }
        }
        sandbox.close()
        worker.shutdownNow()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
