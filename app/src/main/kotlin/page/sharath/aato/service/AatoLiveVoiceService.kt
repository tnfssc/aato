package page.sharath.aato.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import page.sharath.aato.AatoApp
import page.sharath.aato.R
import page.sharath.aato.core.UtteranceFilter
import page.sharath.aato.ui.MainActivity
import page.sharath.aato.ui.SummonActivity

/**
 * Full-duplex Skydive Live Voice Foreground Service (`foregroundServiceType="microphone"`).
 *
 * Brings back the complete continuous hands-free Skydive voice experience with ZERO Accessibility
 * Service and ZERO overlay windows:
 * - Runs [AatoVoiceController] in [AatoVoiceController.Mode.CONTINUOUS_LIVE] continuously across
 *   any app (using on-device Sherpa-ONNX Parakeet/Moonshine + Silero VAD, OpenAI Realtime,
 *   Groq Whisper Turbo, Deepgram Nova-3, or System fallback).
 * - Full-duplex mid-run steering: speak while aato is working to course-correct immediately.
 * - Quick voice stop: say "stop" / "cancel" / "never mind" to halt the agent while staying live.
 * - Hands-free `ask()` answers: speak your reply/approval while staying in your current app.
 * - Live Promoted Notification in the shade showing real-time spoken partial captions + instant
 *   `Mute`/`Unmute`, `Stop` (when running) or `Ask` (`RemoteInput`), and `End` actions.
 */
class AatoLiveVoiceService : Service() {

    data class LiveVoiceState(
        val active: Boolean = false,
        val listening: Boolean = false,
        val muted: Boolean = false,
        val status: String = "",
        val partial: String = "",
        val lastUtterance: String = "",
        val activeMicLabel: String = "",
        val isBluetoothMic: Boolean = false,
        val isExternalMic: Boolean = false,
        val rms: Float = 0f,
        val error: String? = null,
    )

    companion object {
        private const val TAG = "AatoLiveVoice"
        const val CHANNEL_LIVE_VOICE = "aato_live_voice_v1"
        const val NOTIF_LIVE_VOICE_ID = 4102

        const val ACTION_START = "page.sharath.aato.LIVE_VOICE_START"
        const val ACTION_TOGGLE_MUTE = "page.sharath.aato.LIVE_VOICE_TOGGLE_MUTE"
        const val ACTION_STOP = "page.sharath.aato.LIVE_VOICE_STOP"

        private const val REQ_OPEN = 41201
        private const val REQ_MUTE = 41202
        private const val REQ_STOP_AGENT = 41203
        private const val REQ_END = 41205
        private const val NOTIF_THROTTLE_MS = 220L

        private val _state = MutableStateFlow(LiveVoiceState())
        val state: StateFlow<LiveVoiceState> = _state.asStateFlow()

        @Volatile
        private var activeInstance: AatoLiveVoiceService? = null

        val isActive: Boolean
            get() = _state.value.active

        /**
         * Starts Skydive continuous live voice. If `RECORD_AUDIO` isn't granted yet, or if Android
         * blocks background FGS start, transparently falls back to [SummonActivity] which requests
         * permission / foreground elevation and starts this service immediately.
         */
        fun startLive(context: Context): Boolean {
            val appCtx = context.applicationContext
            val hasMic = ContextCompat.checkSelfPermission(
                appCtx,
                Manifest.permission.RECORD_AUDIO,
            ) == PackageManager.PERMISSION_GRANTED
            if (!hasMic) {
                launchSummonForMicPermission(appCtx)
                return false
            }
            val svc = activeInstance
            if (svc != null && _state.value.active) {
                svc.ensureUnmuted()
                return true
            }
            val intent = Intent(appCtx, AatoLiveVoiceService::class.java).setAction(ACTION_START)
            return try {
                appCtx.startForegroundService(intent)
                true
            } catch (e: ForegroundServiceStartNotAllowedException) {
                Log.w(TAG, "Background FGS start blocked; routing through SummonActivity", e)
                launchSummonForMicPermission(appCtx)
                false
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to start AatoLiveVoiceService", t)
                launchSummonForMicPermission(appCtx)
                false
            }
        }

        fun toggleMute(context: Context) {
            val svc = activeInstance
            if (svc != null) {
                svc.toggleMuteInternal()
                return
            }
            val intent = Intent(context.applicationContext, AatoLiveVoiceService::class.java)
                .setAction(ACTION_TOGGLE_MUTE)
            runCatching { context.applicationContext.startService(intent) }
        }

        fun stopLive(context: Context) {
            val svc = activeInstance
            if (svc != null) {
                svc.stopEverythingAndSelf()
                return
            }
            _state.value = LiveVoiceState()
            val intent = Intent(context.applicationContext, AatoLiveVoiceService::class.java)
                .setAction(ACTION_STOP)
            runCatching { context.applicationContext.startService(intent) }
            AatoShadeController.sync(context.applicationContext)
        }

        fun switchMicDevice(context: Context, deviceKey: String) {
            val appCtx = context.applicationContext
            AatoApp.instance.prefs.asrMicDevice = deviceKey
            val peek = AudioInputRouter.peekSelection(appCtx, deviceKey)
            val svc = activeInstance
            if (svc != null && _state.value.active) {
                _state.value = _state.value.copy(
                    activeMicLabel = peek.displayLabel,
                    isBluetoothMic = peek.useCommunicationRoute,
                    isExternalMic = peek.forcePreferredDevice,
                    status = if (_state.value.muted) "Muted" else "Switching to ${peek.displayLabel}…",
                    error = null,
                )
                if (!_state.value.muted) {
                    svc.startContinuousMic()
                }
            }
        }

        private fun launchSummonForMicPermission(appCtx: Context) {
            val i = Intent(appCtx, SummonActivity::class.java)
                .putExtra(SummonActivity.EXTRA_START_VOICE, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            runCatching { appCtx.startActivity(i) }
        }

        fun ensureChannel(nm: NotificationManager) {
            val ch = NotificationChannel(
                CHANNEL_LIVE_VOICE,
                "Live voice (Skydive)",
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = "Continuous hands-free voice session with live captions and mute/stop controls."
                setShowBadge(false)
                enableLights(false)
                enableVibration(false)
                setSound(null, null)
            }
            nm.createNotificationChannel(ch)
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var notifManager: NotificationManager

    private var voiceController: AatoVoiceController? = null
    @Volatile
    private var allowMutedTailFinal = false
    private var lastNotifPostMs = 0L
    private var pendingNotifRunnable: Runnable? = null

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        notifManager = getSystemService(NotificationManager::class.java)
        ensureChannel(notifManager)

        // Mirror agent run state into the live voice card so Mute / Stop / Step progress stay in sync
        serviceScope.launch {
            AatoApp.instance.liveState.collectLatest {
                if (_state.value.active) {
                    scheduleNotificationRefresh(immediate = true)
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopEverythingAndSelf()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_MUTE -> {
                if (_state.value.active) {
                    toggleMuteInternal()
                } else {
                    stopEverythingAndSelf()
                }
                return START_NOT_STICKY
            }
            else -> {
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                    != PackageManager.PERMISSION_GRANTED
                ) {
                    stopEverythingAndSelf()
                    return START_NOT_STICKY
                }
                AatoShadeController.hideForActiveRun(this)
                _state.value = LiveVoiceState(
                    active = true,
                    listening = false,
                    muted = false,
                    status = "Starting live mic…",
                )
                startLiveVoiceForeground(buildNotification())
                startContinuousMic()
                return START_NOT_STICKY
            }
        }
    }

    @SuppressLint("ForegroundServiceType")
    private fun startLiveVoiceForeground(notif: Notification) {
        val fgsType = if (Build.VERSION.SDK_INT >= 30) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIF_LIVE_VOICE_ID, notif, fgsType)
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        stopEverythingAndSelf(stopStartId = startId)
    }

    override fun onDestroy() {
        pendingNotifRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingNotifRunnable = null
        serviceScope.cancel()
        runCatching { voiceController?.destroy() }
        voiceController = null
        if (activeInstance === this) activeInstance = null
        _state.value = LiveVoiceState()
        runCatching { notifManager.cancel(NOTIF_LIVE_VOICE_ID) }
        AatoShadeController.sync(this)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun ensureVoiceController(): AatoVoiceController {
        voiceController?.let { return it }
        val vc = AatoVoiceController(
            context = this,
            mode = AatoVoiceController.Mode.CONTINUOUS_LIVE,
            onPartial = { partial ->
                if (!_state.value.active || _state.value.muted) return@AatoVoiceController
                _state.value = _state.value.copy(
                    partial = partial,
                    error = null,
                )
                scheduleNotificationRefresh(immediate = false)
            },
            onFinal = { rawUtterance ->
                val st = _state.value
                if (!st.active) return@AatoVoiceController
                if (st.muted) {
                    if (!allowMutedTailFinal) return@AatoVoiceController
                    allowMutedTailFinal = false
                }
                _state.value = _state.value.copy(partial = "", error = null)
                handleUtterance(rawUtterance)
            },
            onRms = { rms ->
                if (_state.value.active && !_state.value.muted) {
                    _state.value = _state.value.copy(rms = rms)
                }
            },
            onStateChanged = { isListening ->
                val cur = _state.value
                if (!cur.active) return@AatoVoiceController
                _state.value = cur.copy(
                    listening = isListening,
                    rms = if (isListening) cur.rms else 0f,
                )
                scheduleNotificationRefresh(immediate = true)
            },
            onError = { errMsg ->
                val clean = errMsg.ifBlank { "Voice error" }
                Log.w(TAG, "Continuous live voice error: $clean")
                _state.value = _state.value.copy(
                    listening = false,
                    muted = true,
                    rms = 0f,
                    partial = "",
                    status = clean,
                    error = clean,
                )
                scheduleNotificationRefresh(immediate = true)
            },
            onStatus = { status ->
                val cur = _state.value
                if (!cur.active || cur.muted) return@AatoVoiceController
                _state.value = cur.copy(status = status)
                scheduleNotificationRefresh(immediate = false)
            },
            onMicChanged = { label, isBt, isExt ->
                val cur = _state.value
                if (!cur.active) return@AatoVoiceController
                _state.value = cur.copy(
                    activeMicLabel = label,
                    isBluetoothMic = isBt,
                    isExternalMic = isExt,
                )
                scheduleNotificationRefresh(immediate = true)
            },
        )
        voiceController = vc
        return vc
    }

    private fun startContinuousMic() {
        allowMutedTailFinal = false
        val peek = AudioInputRouter.peekSelection(this, AatoApp.instance.prefs.asrMicDevice)
        _state.value = _state.value.copy(
            active = true,
            muted = false,
            error = null,
            partial = "",
            activeMicLabel = peek.displayLabel,
            isBluetoothMic = peek.useCommunicationRoute,
            isExternalMic = peek.forcePreferredDevice,
            status = "Starting…",
        )
        val started = ensureVoiceController().start()
        if (!started) {
            _state.value = _state.value.copy(
                listening = false,
                muted = true,
                status = _state.value.error ?: "Could not start mic",
            )
        }
        scheduleNotificationRefresh(immediate = true)
    }

    private fun ensureUnmuted() {
        if (!_state.value.muted && _state.value.listening) return
        startContinuousMic()
    }

    private fun toggleMuteInternal() {
        val cur = _state.value
        if (!cur.active) return
        if (!cur.muted) {
            // Flush whatever the user just finished speaking right before muting!
            allowMutedTailFinal = true
            _state.value = cur.copy(
                muted = true,
                listening = false,
                rms = 0f,
                partial = "",
                status = "Muted",
                error = null,
            )
            voiceController?.stop(flushUtterance = true)
            scheduleNotificationRefresh(immediate = true)
        } else {
            startContinuousMic()
        }
    }

    private fun handleUtterance(rawText: String) {
        val text = UtteranceFilter.clean(rawText)
        if (text.isEmpty()) return

        val app = AatoApp.instance
        val live = app.liveState.value
        val pendingAskChat = app.chats.chats.value.firstOrNull { it.pendingAsk }?.id
        val targetChatId = pendingAskChat
            ?: live.runningChatId?.takeIf { it.isNotBlank() }
            ?: app.chats.activeChatId.value
        val wasRunning = live.running && live.runningChatId == targetChatId

        if (UtteranceFilter.isQuickStopCommand(text, agentRunning = wasRunning)) {
            AatoAgentService.stopActiveRun(this)
            _state.value = _state.value.copy(
                lastUtterance = text,
                status = if (_state.value.muted) "Stopped · muted" else "Stopped · listening",
            )
            scheduleNotificationRefresh(immediate = true)
            return
        }

        _state.value = _state.value.copy(
            lastUtterance = text,
            status = if (wasRunning) "Steering: ${text.take(36)}" else "Heard: ${text.take(36)}",
        )
        scheduleNotificationRefresh(immediate = true)

        AatoAgentService.sendPrompt(
            context = this,
            prompt = text,
            chatId = targetChatId,
            approveNextAction = pendingAskChat != null,
            resumingFromBackground = true,
        )
    }

    private fun stopEverythingAndSelf(stopStartId: Int? = null) {
        allowMutedTailFinal = false
        pendingNotifRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingNotifRunnable = null
        runCatching { voiceController?.destroy() }
        voiceController = null
        _state.value = LiveVoiceState()
        runCatching { notifManager.cancel(NOTIF_LIVE_VOICE_ID) }
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        AatoShadeController.sync(this)
        if (stopStartId != null) stopSelf(stopStartId) else stopSelf()
    }

    private fun scheduleNotificationRefresh(immediate: Boolean) {
        if (!_state.value.active) return
        val now = SystemClock.uptimeMillis()
        val elapsed = now - lastNotifPostMs
        if (immediate || elapsed >= NOTIF_THROTTLE_MS) {
            pendingNotifRunnable?.let { mainHandler.removeCallbacks(it) }
            pendingNotifRunnable = null
            lastNotifPostMs = now
            runCatching { notifManager.notify(NOTIF_LIVE_VOICE_ID, buildNotification()) }
        } else if (pendingNotifRunnable == null) {
            val delayMs = (NOTIF_THROTTLE_MS - elapsed).coerceAtLeast(40L)
            val r = Runnable {
                pendingNotifRunnable = null
                if (_state.value.active) {
                    lastNotifPostMs = SystemClock.uptimeMillis()
                    runCatching { notifManager.notify(NOTIF_LIVE_VOICE_ID, buildNotification()) }
                }
            }
            pendingNotifRunnable = r
            mainHandler.postDelayed(r, delayMs)
        }
    }

    private fun buildNotification(): Notification {
        val voice = _state.value
        val agent = AatoApp.instance.liveState.value
        val activeChatId = agent.runningChatId ?: AatoApp.instance.chats.activeChatId.value

        val openPi = PendingIntent.getActivity(
            this,
            REQ_OPEN,
            Intent(this, MainActivity::class.java)
                .putExtra(AatoAgentService.EXTRA_CHAT_ID, activeChatId)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val mutePi = PendingIntent.getService(
            this,
            REQ_MUTE,
            Intent(this, AatoLiveVoiceService::class.java).setAction(ACTION_TOGGLE_MUTE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val endPi = PendingIntent.getService(
            this,
            REQ_END,
            Intent(this, AatoLiveVoiceService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val title = when {
            voice.muted && agent.running -> "Live muted · Step ${agent.step.coerceAtLeast(1)}"
            voice.muted -> "Live voice · Muted"
            voice.partial.isNotBlank() -> "Hearing you…"
            agent.running && agent.step > 0 -> "Live · Step ${agent.step}"
            agent.running -> "Live · Working"
            else -> "Live voice"
        }

        val body = when {
            voice.partial.isNotBlank() -> "\"${voice.partial.take(110)}\""
            voice.error != null -> voice.error.take(110)
            agent.running -> agent.status.ifBlank { "Working… speak anytime to steer" }.take(110)
            voice.muted -> "Tap Unmute to speak hands-free"
            voice.lastUtterance.isNotBlank() -> "${voice.status.ifBlank { "Listening" }} · Last: \"${voice.lastUtterance.take(64)}\""
            else -> voice.status.ifBlank { "Speak anytime — say \"stop\" to halt" }
        }

        val muteLabel = if (voice.muted) "Unmute" else "Mute"
        val accentColor = if (voice.muted) 0xFFFBBF24.toInt() else 0xFF34D399.toInt()
        val stopAgentPi = if (agent.running) {
            PendingIntent.getBroadcast(
                this,
                REQ_STOP_AGENT,
                Intent(this, AatoActionReceiver::class.java)
                    .setAction(AatoActionReceiver.ACTION_STOP)
                    .putExtra(AatoActionReceiver.EXTRA_CHAT_ID, activeChatId),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        } else {
            null
        }

        if (Build.VERSION.SDK_INT >= 36) {
            return runCatching {
                val chip = when {
                    voice.muted -> "Muted"
                    agent.running && agent.step > 0 -> "Live · #${agent.step}"
                    else -> "Live"
                }
                val b = Notification.Builder(this, CHANNEL_LIVE_VOICE)
                    .setSmallIcon(R.drawable.ic_aato_notification)
                    .setColor(accentColor)
                    .setContentTitle(title)
                    .setContentText(body)
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
                    .setShowWhen(false)
                    .setCategory(Notification.CATEGORY_SERVICE)
                    .addExtras(Bundle().apply { putBoolean("android.requestPromotedOngoing", true) })
                    .setShortCriticalText(chip)
                    .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
                    .setContentIntent(openPi)
                    .addAction(Notification.Action.Builder(null, muteLabel, mutePi).build())
                if (stopAgentPi != null) {
                    b.addAction(Notification.Action.Builder(null, "Stop", stopAgentPi).build())
                }
                b.addAction(Notification.Action.Builder(null, "End", endPi).build())
                b.build()
            }.getOrElse { buildCompatNotification(title, body, accentColor, muteLabel, openPi, mutePi, stopAgentPi, endPi) }
        }
        return buildCompatNotification(title, body, accentColor, muteLabel, openPi, mutePi, stopAgentPi, endPi)
    }

    private fun buildCompatNotification(
        title: String,
        body: String,
        accentColor: Int,
        muteLabel: String,
        openPi: PendingIntent,
        mutePi: PendingIntent,
        stopAgentPi: PendingIntent?,
        endPi: PendingIntent,
    ): Notification {
        val builder = NotificationCompat.Builder(this, CHANNEL_LIVE_VOICE)
            .setSmallIcon(R.drawable.ic_aato_notification)
            .setColor(accentColor)
            .setContentTitle(title)
            .setContentText(body)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(openPi)
            .addAction(0, muteLabel, mutePi)
        if (stopAgentPi != null) {
            builder.addAction(0, "Stop", stopAgentPi)
        }
        builder.addAction(0, "End", endPi)
        return builder.build()
    }
}
