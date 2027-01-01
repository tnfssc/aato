package page.sharath.aato.service

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioRouting
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.core.content.ContextCompat
import page.sharath.aato.AatoApp
import page.sharath.aato.core.AsrClient
import page.sharath.aato.core.EnergyVad
import page.sharath.aato.core.SpeechAudioUtil
import page.sharath.aato.core.UtteranceFilter
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Unified high-speed voice controller powering dictation (`SINGLE_UTTERANCE`) and continuous
 * hands-free screen steering (`CONTINUOUS_LIVE`) across:
 * - **OpenAI Realtime WebSocket** (`gpt-4o-mini-transcribe` / `gpt-4o-transcribe`)
 * - **Deepgram Nova-3 Streaming WebSocket**
 * - **Groq Whisper Turbo / OpenAI HTTP / Custom OpenAI-compatible ASR** (VAD + HTTP/2 keep-alive)
 * - **On-Device Neural ASR (`sherpa-onnx`)** — NVIDIA Parakeet TDT 0.6B / Moonshine Base INT8
 * - **Android System `SpeechRecognizer`** (optional fallback)
 */
class AatoVoiceController(
    private val context: Context,
    private val onPartial: (String) -> Unit,
    private val onFinal: (String) -> Unit,
    private val onRms: (Float) -> Unit = {},
    private val onStateChanged: (Boolean) -> Unit = {},
    private val onError: (String) -> Unit = {},
    private val onStatus: (String) -> Unit = {},
    private val onMicChanged: (label: String, isBluetooth: Boolean, isExternal: Boolean) -> Unit = { _, _, _ -> },
    private val mode: Mode = Mode.SINGLE_UTTERANCE,
) {
    enum class Mode {
        SINGLE_UTTERANCE,
        CONTINUOUS_LIVE,
    }

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val transcribeExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "aato-asr-worker").apply { isDaemon = true }
    }
    private val interimExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "aato-asr-interim").apply { isDaemon = true }
    }
    private val interimInFlight = AtomicBoolean(false)
    @Volatile
    private var lastInterimDispatchMs = 0L

    private val sessionGen = AtomicInteger(0)
    private val flushAllowedGen = AtomicInteger(-1)
    private val pendingBatchCount = AtomicInteger(0)
    private val recordingActive = AtomicBoolean(false)
    @Volatile
    private var destroyed = false
    @Volatile
    private var listening = false

    // AudioRecord + hardware DSP effects + dynamic audio routing (Bluetooth SCO/BLE, USB, Wired, Built-in)
    @Volatile
    private var recordThread: Thread? = null
    @Volatile
    private var activeRecorder: AudioRecord? = null
    @Volatile
    private var activeRoute: AudioInputRouter.ActiveRoute? = null
    @Volatile
    private var deviceObserver: AutoCloseable? = null
    @Volatile
    private var pendingRerouteRunnable: Runnable? = null
    @Volatile
    private var activeVad: NeuralSileroVad? = null
    @Volatile
    private var activeStream: AsrClient.RealtimeStreamHandle? = null
    @Volatile
    private var activeEngine: String = AsrClient.ENGINE_SYSTEM

    // Android platform SpeechRecognizer fallback state
    private var sysRecognizer: SpeechRecognizer? = null
    @Volatile
    private var activeSysGen: Int = -1
    private var sysLastPartial: String = ""
    private var sysSuppressNextClientError: Boolean = false
    private var realtimeReconnectAttempts: Int = 0

    val isListening: Boolean
        get() = listening

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    private fun setListeningState(active: Boolean) {
        runOnMain {
            if (listening != active) {
                listening = active
                onStateChanged(active)
            }
        }
    }

    private fun emitStatus(status: String) {
        runOnMain { if (!destroyed) onStatus(status) }
    }

    private fun emitMicChanged(label: String, isBluetooth: Boolean, isExternal: Boolean) {
        runOnMain { if (!destroyed) onMicChanged(label, isBluetooth, isExternal) }
    }

    private fun emitError(message: String) {
        runOnMain {
            if (!destroyed) onError(message)
        }
    }

    /**
     * Resolves the best ready ASR engine from preferences. Never dead-ends the user on first tap:
     * if a cloud key or local neural model isn't configured yet, seamlessly falls back to Android's
     * built-in recognizer so Skydive voice works immediately out of the box.
     */
    private fun resolveEngineAndValidate(): Pair<String, String?> {
        val app = AatoApp.instance
        val prefs = app.prefs
        val eng = prefs.asrEngine
        val hasSystemFallback = SpeechRecognizer.isOnDeviceRecognitionAvailable(appContext) ||
            SpeechRecognizer.isRecognitionAvailable(appContext)

        fun fallbackOrError(setupMsg: String): Pair<String, String?> =
            if (hasSystemFallback) AsrClient.ENGINE_SYSTEM to null else eng to setupMsg

        return when (eng) {
            AsrClient.ENGINE_LOCAL_SHERPA -> {
                val modelId = prefs.asrLocalModelId
                if (app.localAsrModels.isInstalled(modelId)) {
                    eng to null
                } else {
                    val anyInstalled = app.localAsrModels.anyInstalledModelId()
                    if (anyInstalled != null) {
                        prefs.asrLocalModelId = anyInstalled
                        eng to null
                    } else {
                        val spec = LocalAsrModelManager.specFor(modelId)
                        fallbackOrError("Download ${spec.name} in Settings → Voice & ASR")
                    }
                }
            }

            AsrClient.ENGINE_OPENAI_REALTIME,
            AsrClient.ENGINE_OPENAI_HTTP,
            -> {
                if (prefs.getAsrApiKey(eng).isBlank()) {
                    fallbackOrError("Add OpenAI API key in Settings → Voice & ASR")
                } else {
                    eng to null
                }
            }

            AsrClient.ENGINE_GROQ -> {
                if (prefs.getAsrApiKey(eng).isBlank()) {
                    fallbackOrError("Add Groq API key in Settings → Voice & ASR")
                } else {
                    eng to null
                }
            }

            AsrClient.ENGINE_DEEPGRAM -> {
                if (prefs.getAsrApiKey(eng).isBlank()) {
                    fallbackOrError("Add Deepgram API key in Settings → Voice & ASR")
                } else {
                    eng to null
                }
            }

            AsrClient.ENGINE_CUSTOM -> {
                if (prefs.asrCustomBaseUrl.isBlank()) {
                    fallbackOrError("Set Custom ASR URL in Settings → Voice & ASR")
                } else {
                    eng to null
                }
            }

            else -> AsrClient.ENGINE_SYSTEM to null
        }
    }

    fun start(): Boolean {
        if (destroyed) return false
        val hasPerm = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasPerm) {
            emitError("Mic permission needed")
            return false
        }

        stopInternal(flushUtterance = false)

        val (engine, configErr) = resolveEngineAndValidate()
        if (configErr != null) {
            emitError(configErr)
            return false
        }

        activeEngine = engine
        val gen = sessionGen.incrementAndGet()

        return when {
            engine == AsrClient.ENGINE_SYSTEM -> startSystemRecognizer(gen)
            AsrClient.isStreamingEngine(engine) -> startRealtimeStreamingSession(gen, engine)
            else -> startVadBatchSession(gen, engine)
        }
    }

    fun stop(flushUtterance: Boolean = (mode == Mode.SINGLE_UTTERANCE)) {
        stopInternal(flushUtterance = flushUtterance)
    }

    fun destroy() {
        destroyed = true
        stopInternal(flushUtterance = false)
        runOnMain {
            sysSuppressNextClientError = true
            runCatching { sysRecognizer?.cancel() }
            runCatching { sysRecognizer?.destroy() }
            sysRecognizer = null
        }
        runCatching { transcribeExecutor.shutdownNow() }
        runCatching { interimExecutor.shutdownNow() }
    }

    private fun stopInternal(flushUtterance: Boolean) {
        val oldGen = sessionGen.get()
        val nextGen = sessionGen.incrementAndGet()
        flushAllowedGen.set(if (flushUtterance) oldGen else -1)
        recordingActive.set(false)
        runOnMain { onRms(0f) }

        pendingRerouteRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingRerouteRunnable = null
        val obs = deviceObserver
        deviceObserver = null
        if (obs != null) {
            runCatching { obs.close() }
        }

        val rec = activeRecorder
        activeRecorder = null
        if (rec != null) {
            runCatching { rec.stop() }
        }

        val route = activeRoute
        activeRoute = null
        if (route != null) {
            AudioInputRouter.releaseRoute(appContext, route)
        }

        val pendingStream = activeStream
        activeStream = null
        if (pendingStream != null) {
            if (flushUtterance) {
                runCatching { pendingStream.commit() }
                mainHandler.postDelayed({ runCatching { pendingStream.close() } }, 1200L)
            } else {
                runCatching { pendingStream.close() }
            }
        }

        val vad = activeVad
        activeVad = null
        if (flushUtterance && vad != null) {
            val tailSegs = vad.flush()
            vad.release()
            val engineSnapshot = activeEngine
            for (seg in tailSegs) {
                if (seg.isNotEmpty()) {
                    emitStatus("Transcribing…")
                    dispatchBatchTranscription(nextGen, engineSnapshot, seg, allowAfterStop = true)
                }
            }
        } else {
            vad?.release()
        }

        val t = recordThread
        recordThread = null
        if (t != null && t !== Thread.currentThread()) {
            runCatching { t.interrupt() }
        }

        if (activeEngine == AsrClient.ENGINE_SYSTEM) {
            runOnMain {
                sysSuppressNextClientError = true
                runCatching { sysRecognizer?.stopListening() }
            }
        }
        setListeningState(false)
    }

    // -------------------------------------------------------------------------
    // Path 1: Realtime WebSocket Streaming (OpenAI Realtime & Deepgram Nova-3)
    // -------------------------------------------------------------------------

    private fun startRealtimeStreamingSession(gen: Int, engine: String): Boolean {
        realtimeReconnectAttempts = 0
        val app = AatoApp.instance
        val cfg = app.prefs.toAsrConfig(engine)
        setListeningState(true)
        emitStatus("Connecting…")

        fun openSocket() {
            if (destroyed || sessionGen.get() != gen) return
            val handle = app.asrClient.openRealtimeStream(
                config = cfg,
                listener = object : AsrClient.RealtimeStreamListener {
                    override fun onConnected() {
                        if (destroyed || sessionGen.get() != gen) return
                        realtimeReconnectAttempts = 0
                        emitStatus(if (mode == Mode.CONTINUOUS_LIVE) "Live · listening" else "Listening…")
                    }

                    override fun onSpeechState(speaking: Boolean) {
                        if (destroyed || sessionGen.get() != gen) return
                        if (speaking) emitStatus("Hearing you…")
                    }

                    override fun onPartial(text: String) {
                        if (destroyed || sessionGen.get() != gen) return
                        runOnMain { onPartial(text) }
                    }

                    override fun onFinal(text: String) {
                        if (destroyed) return
                        val clean = UtteranceFilter.clean(text)
                        if (clean.isEmpty()) return
                        runOnMain { onFinal(clean) }
                        if (mode == Mode.SINGLE_UTTERANCE && sessionGen.get() == gen) {
                            stopInternal(flushUtterance = false)
                        } else if (sessionGen.get() == gen) {
                            emitStatus("Live · listening")
                        }
                    }

                    override fun onError(message: String) {
                        if (destroyed || sessionGen.get() != gen) return
                        Log.w("AatoVoice", "Realtime stream error ($engine): $message")
                        val isAuthErr = message.contains("401") || message.contains("403") || message.contains("invalid_api_key", ignoreCase = true)
                        if (mode == Mode.CONTINUOUS_LIVE && recordingActive.get() && !isAuthErr && realtimeReconnectAttempts < 4) {
                            realtimeReconnectAttempts++
                            emitStatus("Reconnecting…")
                            runCatching { activeStream?.close() }
                            activeStream = null
                            mainHandler.postDelayed({ openSocket() }, 650L * realtimeReconnectAttempts)
                            return
                        }
                        stopInternal(flushUtterance = false)
                        emitError(message)
                    }

                    override fun onClosed() {
                        if (destroyed || sessionGen.get() != gen) return
                        if (mode == Mode.CONTINUOUS_LIVE && recordingActive.get() && realtimeReconnectAttempts < 4) {
                            realtimeReconnectAttempts++
                            emitStatus("Reconnecting…")
                            activeStream = null
                            mainHandler.postDelayed({ openSocket() }, 550L * realtimeReconnectAttempts)
                            return
                        }
                        if (recordingActive.get()) {
                            stopInternal(flushUtterance = false)
                        }
                    }
                },
            )
            activeStream = handle
        }

        openSocket()

        return startAudioCaptureLoop(gen) { samples, readCount, rmsNorm ->
            runOnMain { if (!destroyed && listening) onRms(rmsNorm) }
            activeStream?.sendPcm16(samples, readCount, SpeechAudioUtil.DEFAULT_SAMPLE_RATE)
        }
    }

    // -------------------------------------------------------------------------
    // Path 2: Neural Silero VAD + Ultra-Fast Batch / On-Device ASR
    // (Moonshine Base EN, NVIDIA Parakeet 0.6B, Groq Whisper Turbo, OpenAI HTTP, Custom)
    // -------------------------------------------------------------------------

    private fun startVadBatchSession(gen: Int, engine: String): Boolean {
        val app = AatoApp.instance
        val prefs = app.prefs
        val localModelId = prefs.asrLocalModelId
        val localModelSpec = LocalAsrModelManager.specFor(localModelId)
        val localNeedsLoad = engine == AsrClient.ENGINE_LOCAL_SHERPA && !app.localAsrEngine.isModelLoaded(localModelId)

        val isLive = mode == Mode.CONTINUOUS_LIVE
        val vad = NeuralSileroVad(
            context = appContext,
            silenceDurationMs = prefs.asrSilenceMs,
            minSpeechDurationMs = if (isLive) 250 else 180,
            maxSpeechDurationSec = 22f,
            threshold = if (isLive) 0.58f else 0.45f,
            minSegmentRms = if (isLive) 0.012f else 0.005f,
        )
        activeVad = vad
        flushAllowedGen.set(-1)
        lastInterimDispatchMs = 0L
        interimInFlight.set(false)
        setListeningState(true)

        val readyLabel = if (engine == AsrClient.ENGINE_LOCAL_SHERPA) {
            "${localModelSpec.name} · ready"
        } else {
            "Live · ${AsrClient.engineDisplayName(engine)}"
        }

        if (localNeedsLoad) {
            emitStatus("Loading ${localModelSpec.name}…")
            app.localAsrEngine.warmUpAsync(localModelId) { res ->
                if (destroyed || sessionGen.get() != gen || !recordingActive.get()) return@warmUpAsync
                res.fold(
                    onSuccess = { emitStatus(readyLabel) },
                    onFailure = { err ->
                        val msg = err.message?.takeIf { it.isNotBlank() } ?: "Failed to load ${localModelSpec.name}"
                        emitStatus("Error: ${msg.take(40)}")
                        emitError(msg)
                    },
                )
            }
        } else {
            emitStatus(readyLabel)
        }

        // Skip speculative interim decode on large Parakeet transducer models to prevent CPU/lock contention and queued backlogs
        val supportsFastInterim = engine == AsrClient.ENGINE_GROQ ||
            engine == AsrClient.ENGINE_CUSTOM ||
            (engine == AsrClient.ENGINE_LOCAL_SHERPA && localModelSpec.arch == LocalAsrModelManager.ModelArch.MOONSHINE)

        return startAudioCaptureLoop(gen, frameSize = NeuralSileroVad.WINDOW_SAMPLES) { samples, readCount, _ ->
            val res = vad.process(samples, readCount)
            runOnMain { if (!destroyed && listening) onRms(res.rmsNormalized) }
            if (res.startedSpeech) {
                emitStatus("Hearing you…")
                lastInterimDispatchMs = System.currentTimeMillis()
            }

            // Progressive live captions: fast for cloud (600ms), gentle for on-device (>1.8s so short commands have zero lock contention!)
            val minInterimSpeechMs = if (engine == AsrClient.ENGINE_LOCAL_SHERPA) 1800 else 600
            if (res.isSpeech && res.activeSpeechMs >= minInterimSpeechMs && supportsFastInterim) {
                val canRunLocal = engine != AsrClient.ENGINE_LOCAL_SHERPA || app.localAsrEngine.isModelLoaded(localModelId)
                val now = System.currentTimeMillis()
                val intervalMs = if (engine == AsrClient.ENGINE_LOCAL_SHERPA) 1100L else 650L
                if (canRunLocal && now - lastInterimDispatchMs >= intervalMs && interimInFlight.compareAndSet(false, true)) {
                    val snap = vad.snapshotActiveSamples()
                    if (snap != null && snap.size >= 8_000) {
                        lastInterimDispatchMs = now
                        dispatchInterimTranscription(gen, engine, snap)
                    } else {
                        interimInFlight.set(false)
                    }
                }
            }

            if (res.completedSegments.isNotEmpty()) {
                for (seg in res.completedSegments) {
                    if (seg.isEmpty()) continue
                    emitStatus("Transcribing…")
                    if (mode == Mode.SINGLE_UTTERANCE) {
                        recordingActive.set(false)
                        runOnMain { onRms(0f) }
                        setListeningState(false)
                        dispatchBatchTranscription(gen, engine, seg, allowAfterStop = true)
                        break
                    } else {
                        dispatchBatchTranscription(gen, engine, seg, allowAfterStop = false)
                    }
                }
            }
        }
    }

    private fun floatSamplesToPcm16Le(samples: FloatArray): ByteArray {
        val shorts = ShortArray(samples.size) { i ->
            (samples[i].coerceIn(-1f, 1f) * 32767f).toInt().toShort()
        }
        return SpeechAudioUtil.shortArrayToPcm16Le(shorts)
    }

    private fun dispatchInterimTranscription(gen: Int, engine: String, samples: FloatArray) {
        val app = AatoApp.instance
        val prefs = app.prefs
        val localModelId = prefs.asrLocalModelId
        val cfg = prefs.toAsrConfig(engine)
        interimExecutor.execute {
            try {
                if (destroyed || sessionGen.get() != gen || !recordingActive.get()) return@execute
                val result = if (engine == AsrClient.ENGINE_LOCAL_SHERPA) {
                    app.localAsrEngine.transcribeFloatSamples(
                        modelId = localModelId,
                        samples = samples,
                        sampleRate = SpeechAudioUtil.DEFAULT_SAMPLE_RATE,
                    )
                } else {
                    val wav = SpeechAudioUtil.pcm16ToWav(floatSamplesToPcm16Le(samples), sampleRate = SpeechAudioUtil.DEFAULT_SAMPLE_RATE)
                    app.asrClient.transcribeWav(cfg, wav)
                }
                if (destroyed || sessionGen.get() != gen || !recordingActive.get()) return@execute
                val text = UtteranceFilter.clean(result.getOrDefault(""))
                if (text.isNotEmpty()) {
                    runOnMain { if (!destroyed && sessionGen.get() == gen) onPartial(text) }
                }
            } finally {
                interimInFlight.set(false)
            }
        }
    }

    private fun dispatchBatchTranscription(
        gen: Int,
        engine: String,
        samples: FloatArray,
        allowAfterStop: Boolean,
    ) {
        val app = AatoApp.instance
        val prefs = app.prefs
        val localModelId = prefs.asrLocalModelId
        val cfg = prefs.toAsrConfig(engine)
        val enqueuedAtMs = System.currentTimeMillis()
        pendingBatchCount.incrementAndGet()

        transcribeExecutor.execute {
            val remainingAfterPop = pendingBatchCount.decrementAndGet()
            if (destroyed) return@execute
            val allowedByFlush = flushAllowedGen.get() == gen
            if (!allowAfterStop && !allowedByFlush && sessionGen.get() != gen) return@execute
            // Drop stale queued segments if Parakeet/CPU fell behind so stopping speech never replays a backlog
            if (!allowAfterStop && !allowedByFlush && (remainingAfterPop > 1 || System.currentTimeMillis() - enqueuedAtMs > 4_500L)) {
                Log.i("AatoVoice", "Dropping stale queued audio segment (remaining=$remainingAfterPop)")
                return@execute
            }

            val result = if (engine == AsrClient.ENGINE_LOCAL_SHERPA) {
                app.localAsrEngine.transcribeFloatSamples(
                    modelId = localModelId,
                    samples = samples,
                    sampleRate = SpeechAudioUtil.DEFAULT_SAMPLE_RATE,
                )
            } else {
                val wav = SpeechAudioUtil.pcm16ToWav(floatSamplesToPcm16Le(samples), sampleRate = SpeechAudioUtil.DEFAULT_SAMPLE_RATE)
                app.asrClient.transcribeWav(cfg, wav)
            }

            if (destroyed) return@execute
            val stillAllowedByFlush = flushAllowedGen.get() == gen
            if (!allowAfterStop && !stillAllowedByFlush && sessionGen.get() != gen) return@execute

            result.fold(
                onSuccess = { text ->
                    val cleaned = UtteranceFilter.clean(text)
                    if (cleaned.isNotEmpty()) {
                        runOnMain { onFinal(cleaned) }
                    } else if (mode == Mode.SINGLE_UTTERANCE) {
                        emitError("No speech heard")
                    }
                    if (mode == Mode.CONTINUOUS_LIVE && sessionGen.get() == gen && recordingActive.get()) {
                        val readyLabel = if (engine == AsrClient.ENGINE_LOCAL_SHERPA) {
                            "${LocalAsrModelManager.specFor(localModelId).name} · ready"
                        } else {
                            "Live · ${AsrClient.engineDisplayName(engine)}"
                        }
                        emitStatus(readyLabel)
                    }
                },
                onFailure = { err ->
                    val msg = err.message?.takeIf { it.isNotBlank() } ?: "Transcription failed"
                    Log.e("AatoVoice", "Batch ASR failed ($engine): $msg", err)
                    val isFatal = engine == AsrClient.ENGINE_LOCAL_SHERPA ||
                        msg.contains("401") ||
                        msg.contains("403") ||
                        msg.contains("Invalid API", ignoreCase = true)
                    if (mode == Mode.SINGLE_UTTERANCE || isFatal) {
                        // Never silently swallow local ONNX model failures or auth failures!
                        emitError(msg)
                    } else {
                        emitStatus("ASR error: ${msg.take(36)}")
                    }
                },
            )
        }
    }

    private fun scheduleRouteCheckForHotPlug(gen: Int) {
        pendingRerouteRunnable?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable {
            pendingRerouteRunnable = null
            if (destroyed || !recordingActive.get() || sessionGen.get() != gen) return@Runnable
            val currentRoute = activeRoute ?: return@Runnable
            val pref = AatoApp.instance.prefs.asrMicDevice
            val desired = AudioInputRouter.peekSelection(appContext, pref)
            val desiredKey = desired.device?.stableKey ?: return@Runnable
            if (!desiredKey.equals(currentRoute.selectedKey, ignoreCase = true)) {
                Log.i("AatoVoice", "Audio device changed (${currentRoute.selectedKey} -> $desiredKey); switching mic route")
                emitStatus("Switching mic → ${desired.displayLabel}…")
                start()
            }
        }
        pendingRerouteRunnable = r
        mainHandler.postDelayed(r, 420L)
    }

    @SuppressLint("MissingPermission")
    private fun startAudioCaptureLoop(
        gen: Int,
        frameSize: Int = 320,
        forceSkipBluetooth: Boolean = false,
        preferVoiceRecForBt: Boolean = AudioInputRouter.isHuaweiOrHarmonyOs(),
        btAlternateTried: Boolean = false,
        onFrame: (samples: ShortArray, readCount: Int, rmsNormalized: Float) -> Unit,
    ): Boolean {
        val sampleRate = SpeechAudioUtil.DEFAULT_SAMPLE_RATE
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) {
            setListeningState(false)
            emitError("Microphone unavailable")
            return false
        }
        val bufferBytes = maxOf(minBuf * 4, sampleRate * 2) // >= 1s ring buffer (32 KB @ 16kHz PCM16)
        val micPref = AatoApp.instance.prefs.asrMicDevice

        recordingActive.set(true)
        val t = Thread(
            {
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
                var route: AudioInputRouter.ActiveRoute? = null
                var recorder: AudioRecord? = null
                var routingListener: AudioRouting.OnRoutingChangedListener? = null
                var primerTrack: AudioTrack? = null
                var aec: AcousticEchoCanceler? = null
                var ns: NoiseSuppressor? = null
                var retryAlternateBtSource = false
                var fallbackToBuiltIn = false
                try {
                    val peek = AudioInputRouter.peekSelection(appContext, micPref)
                    if (!forceSkipBluetooth && peek.useCommunicationRoute) {
                        emitStatus("Connecting ${peek.displayLabel}…")
                    }

                    route = AudioInputRouter.acquireRoute(
                        ctx = appContext,
                        preference = micPref,
                        forceSkipBluetooth = forceSkipBluetooth,
                        preferVoiceRecForBt = preferVoiceRecForBt,
                    )
                    if (!recordingActive.get() || destroyed || sessionGen.get() != gen) {
                        return@Thread
                    }
                    activeRoute = route
                    emitMicChanged(route.displayLabel, route.isBluetoothRoute, route.isExternalDevice)

                    fun openRecorder(source: Int): AudioRecord? = runCatching {
                        AudioRecord.Builder()
                            .setAudioSource(source)
                            .setAudioFormat(
                                AudioFormat.Builder()
                                    .setSampleRate(sampleRate)
                                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                                    .build(),
                            )
                            .setBufferSizeInBytes(bufferBytes)
                            .build()
                    }.getOrNull()?.takeIf { it.state == AudioRecord.STATE_INITIALIZED }

                    val sourcesToTry = listOf(route.audioSource) + route.fallbackSources
                    for (src in sourcesToTry) {
                        val candidate = openRecorder(src)
                        if (candidate != null) {
                            recorder = candidate
                            break
                        }
                    }

                    val rec = recorder
                    if (rec == null) {
                        emitError("Failed to open microphone")
                        return@Thread
                    }

                    // Pin preferred input device (BT SCO/BLE by family, USB headset/mic, wired headset, or forced built-in)
                    route.preferredInputDevice?.let { prefDev ->
                        val pinned = runCatching { rec.setPreferredDevice(prefDev) }.getOrDefault(false)
                        Log.i("AatoVoice", "AudioRecord.setPreferredDevice(${route.displayLabel}, id=${prefDev.id})=$pinned")
                    }

                    // Live trustworthy routedDevice verification (reports actual HAL mic in UI)
                    val activeRouteSnapshot = route
                    val rListener = AudioRouting.OnRoutingChangedListener { router ->
                        if (destroyed || sessionGen.get() != gen) return@OnRoutingChangedListener
                        val actual = runCatching { router.routedDevice }.getOrNull() ?: return@OnRoutingChangedListener
                        val actualIsBt = AudioInputRouter.isBluetoothDeviceType(actual.type)
                        val actualIsExt = actual.type != android.media.AudioDeviceInfo.TYPE_BUILTIN_MIC
                        val actualLabel = AudioInputRouter.formatRoutedDeviceLabel(actual, activeRouteSnapshot.displayLabel)
                        Log.i("AatoVoice", "onRoutingChanged -> type=${actual.type} label=$actualLabel")
                        emitMicChanged(actualLabel, actualIsBt, actualIsExt)
                    }
                    routingListener = rListener
                    runCatching { rec.addOnRoutingChangedListener(rListener, mainHandler) }

                    activeRecorder = rec

                    // Attach hardware echo cancellation & noise suppression on local/wired mics.
                    // Skip redundant software DSP on Bluetooth routes where headset DSP handles it.
                    if (!route.isBluetoothRoute) {
                        aec = runCatching {
                            if (AcousticEchoCanceler.isAvailable()) {
                                AcousticEchoCanceler.create(rec.audioSessionId)?.apply { enabled = true }
                            } else {
                                null
                            }
                        }.getOrNull()
                        ns = runCatching {
                            if (NoiseSuppressor.isAvailable()) {
                                NoiseSuppressor.create(rec.audioSessionId)?.apply { enabled = true }
                            } else {
                                null
                            }
                        }.getOrNull()
                    }

                    rec.startRecording()

                    // Start 3-second silence primer right AFTER startRecording() on stock Android / LE Audio
                    if (route.needsPostStartPrimer) {
                        primerTrack = AudioInputRouter.startPostRecordSilencePrimer()
                    }

                    val initialRouted = runCatching { rec.routedDevice }.getOrNull()
                    val initialLabel = AudioInputRouter.formatRoutedDeviceLabel(initialRouted, route.displayLabel)
                    Log.i(
                        "AatoVoice",
                        "Recording active: target=${route.displayLabel} (bt=${route.isBluetoothRoute}, huaweiRecipe=${route.usedHuaweiVoiceRecRecipe}), " +
                            "routed=${initialRouted?.productName} (type=${initialRouted?.type})",
                    )
                    if (route.isBluetoothRoute) {
                        emitStatus("Waiting for ${route.displayLabel}…")
                    } else if (route.isExternalDevice) {
                        emitStatus("Mic · $initialLabel")
                    }

                    // Re-check actual routedDevice at +800ms once audio HAL finishes switching
                    mainHandler.postDelayed(
                        {
                            if (destroyed || !recordingActive.get() || sessionGen.get() != gen) return@postDelayed
                            val liveRouted = runCatching { rec.routedDevice }.getOrNull() ?: return@postDelayed
                            val liveIsBt = AudioInputRouter.isBluetoothDeviceType(liveRouted.type)
                            val liveIsExt = liveRouted.type != android.media.AudioDeviceInfo.TYPE_BUILTIN_MIC
                            val liveLabel = AudioInputRouter.formatRoutedDeviceLabel(liveRouted, route.displayLabel)
                            Log.i("AatoVoice", "Live routedDevice (+800ms): type=${liveRouted.type} label=$liveLabel")
                            emitMicChanged(liveLabel, liveIsBt, liveIsExt)
                        },
                        800L,
                    )

                    // Watch for headset / Bluetooth / USB plug & unplug during active capture
                    if (recordingActive.get() && !destroyed && sessionGen.get() == gen) {
                        val obs = AudioInputRouter.registerDeviceObserver(appContext, mainHandler) {
                            scheduleRouteCheckForHotPlug(gen)
                        }
                        deviceObserver = obs
                    }

                    val frameBuf = ShortArray(frameSize)
                    var sawNonZeroPcm = !route.isBluetoothRoute
                    val captureStartMs = SystemClock.elapsedRealtime()
                    val firstSoundDeadlineMs = if (btAlternateTried) 5_500L else 4_500L

                    while (recordingActive.get() && !destroyed && sessionGen.get() == gen) {
                        var offset = 0
                        var failed = false
                        while (offset < frameSize && recordingActive.get() && !destroyed && sessionGen.get() == gen) {
                            val read = rec.read(frameBuf, offset, frameSize - offset, AudioRecord.READ_BLOCKING)
                            if (read > 0) {
                                offset += read
                            } else if (read < 0) {
                                failed = true
                                break
                            }
                        }
                        if (failed) break
                        if (offset > 0) {
                            if (!sawNonZeroPcm) {
                                var nonZero = false
                                for (i in 0 until offset) {
                                    if (frameBuf[i].toInt() != 0) {
                                        nonZero = true
                                        break
                                    }
                                }
                                if (nonZero) {
                                    sawNonZeroPcm = true
                                    // Stop silence primer as soon as real audio arrives from the headset
                                    AudioInputRouter.stopSilencePrimer(primerTrack)
                                    primerTrack = null
                                    val liveRouted = runCatching { rec.routedDevice }.getOrNull()
                                    val liveLabel = AudioInputRouter.formatRoutedDeviceLabel(liveRouted, route.displayLabel)
                                    val liveIsBt = AudioInputRouter.isBluetoothDeviceType(liveRouted?.type)
                                    val liveIsExt = liveRouted == null || liveRouted.type != android.media.AudioDeviceInfo.TYPE_BUILTIN_MIC
                                    emitMicChanged(liveLabel, liveIsBt, liveIsExt)
                                    emitStatus("Mic · $liveLabel")
                                } else {
                                    val waitedMs = SystemClock.elapsedRealtime() - captureStartMs
                                    if (waitedMs >= firstSoundDeadlineMs) {
                                        if (!btAlternateTried) {
                                            Log.w(
                                                "AatoVoice",
                                                "Bluetooth mic delivered ${waitedMs}ms of pure zeros (huaweiRecipe=${route.usedHuaweiVoiceRecRecipe}); trying alternate AudioSource",
                                            )
                                            retryAlternateBtSource = true
                                        } else {
                                            Log.w("AatoVoice", "Bluetooth mic delivered ${waitedMs}ms of pure zeros on both sources; falling back to built-in mic")
                                            fallbackToBuiltIn = true
                                        }
                                        break
                                    }
                                    continue
                                }
                            }
                            val rmsNorm = SpeechAudioUtil.computeNormalizedRms(frameBuf, offset)
                            onFrame(frameBuf, offset, rmsNorm)
                        }
                    }
                } catch (t: Throwable) {
                    if (recordingActive.get() && !destroyed && sessionGen.get() == gen) {
                        Log.w("AatoVoice", "AudioRecord loop error", t)
                        emitError(t.message ?: "Audio capture error")
                    }
                } finally {
                    val obs = deviceObserver
                    if (obs != null && sessionGen.get() == gen) {
                        deviceObserver = null
                        runCatching { obs.close() }
                    }
                    routingListener?.let { l -> runCatching { recorder?.removeOnRoutingChangedListener(l) } }
                    AudioInputRouter.stopSilencePrimer(primerTrack)
                    primerTrack = null
                    if (activeRecorder === recorder) activeRecorder = null
                    runCatching { recorder?.stop() }
                    runCatching { aec?.release() }
                    runCatching { ns?.release() }
                    runCatching { recorder?.release() }
                    if (activeRoute === route) activeRoute = null
                    AudioInputRouter.releaseRoute(appContext, route)
                    if (retryAlternateBtSource && recordingActive.get() && !destroyed && sessionGen.get() == gen) {
                        startAudioCaptureLoop(
                            gen = gen,
                            frameSize = frameSize,
                            forceSkipBluetooth = false,
                            preferVoiceRecForBt = !preferVoiceRecForBt,
                            btAlternateTried = true,
                            onFrame = onFrame,
                        )
                    } else if (fallbackToBuiltIn && recordingActive.get() && !destroyed && sessionGen.get() == gen) {
                        emitMicChanged("Built-in mic", false, false)
                        emitStatus("Fallback · Built-in mic")
                        startAudioCaptureLoop(
                            gen = gen,
                            frameSize = frameSize,
                            forceSkipBluetooth = true,
                            btAlternateTried = true,
                            onFrame = onFrame,
                        )
                    } else if (sessionGen.get() == gen) {
                        recordingActive.set(false)
                        runOnMain { onRms(0f) }
                        setListeningState(false)
                    }
                }
            },
            "aato-mic-capture-$gen",
        )
        recordThread = t
        t.start()
        return true
    }

    // -------------------------------------------------------------------------
    // Path 3: Android Platform SpeechRecognizer (Explicit Opt-In Fallback)
    // -------------------------------------------------------------------------

    private fun findExternalRecognitionComponent(): ComponentName? = runCatching {
        val intent = Intent(RecognitionService.SERVICE_INTERFACE)
        val services = appContext.packageManager.queryIntentServices(intent, 0)
        val external = services
            .mapNotNull { it.serviceInfo }
            .filter { it.packageName != appContext.packageName }
        // Prefer Google's system speech recognizer over random third-party providers
        val preferred = external.firstOrNull {
            it.packageName == "com.google.android.tts" ||
                it.packageName == "com.google.android.googlequicksearchbox" ||
                it.packageName == "com.google.android.as"
        } ?: external.firstOrNull()
        preferred?.let { ComponentName(it.packageName, it.name) }
    }.getOrNull()

    private fun ensureSystemRecognizerOnMain(): SpeechRecognizer? {
        if (destroyed) return null
        sysRecognizer?.let { return it }
        val created = runCatching {
            val externalComp = findExternalRecognitionComponent()
            when {
                SpeechRecognizer.isOnDeviceRecognitionAvailable(appContext) ->
                    SpeechRecognizer.createOnDeviceSpeechRecognizer(appContext)
                externalComp != null ->
                    SpeechRecognizer.createSpeechRecognizer(appContext, externalComp)
                SpeechRecognizer.isRecognitionAvailable(appContext) ->
                    SpeechRecognizer.createSpeechRecognizer(appContext)
                else -> null
            }
        }.getOrNull() ?: return null

        created.setRecognitionListener(
            object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    sysSuppressNextClientError = false
                    setListeningState(true)
                    emitStatus(if (mode == Mode.CONTINUOUS_LIVE) "Live · listening" else "Listening…")
                }

                override fun onBeginningOfSpeech() {}

                override fun onRmsChanged(rmsdB: Float) {
                    val normalized = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
                    onRms(normalized)
                }

                override fun onBufferReceived(buffer: ByteArray?) {}

                override fun onEndOfSpeech() {
                    onRms(0f)
                }

                private fun scheduleContinuousRestart(delayMs: Long) {
                    val expectedGen = activeSysGen
                    if (mode != Mode.CONTINUOUS_LIVE || expectedGen <= 0 || sessionGen.get() != expectedGen) return
                    mainHandler.postDelayed(
                        {
                            if (!destroyed && activeSysGen == expectedGen && sessionGen.get() == expectedGen) {
                                restartSystemListening()
                            }
                        },
                        delayMs,
                    )
                }

                override fun onError(error: Int) {
                    onRms(0f)
                    if (destroyed) return
                    val curGen = activeSysGen
                    val isLiveSession = mode == Mode.CONTINUOUS_LIVE && curGen > 0 && sessionGen.get() == curGen
                    if (sysSuppressNextClientError && error == SpeechRecognizer.ERROR_CLIENT) {
                        sysSuppressNextClientError = false
                        if (!isLiveSession) {
                            releaseSystemRouteIfCurrent()
                            setListeningState(false)
                        }
                        return
                    }
                    sysSuppressNextClientError = false
                    if ((error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) &&
                        sysLastPartial.isNotBlank()
                    ) {
                        val fallback = sysLastPartial
                        sysLastPartial = ""
                        onFinal(fallback)
                        if (isLiveSession) {
                            scheduleContinuousRestart(220L)
                            return
                        }
                        releaseSystemRouteIfCurrent()
                        setListeningState(false)
                        return
                    }
                    if (isLiveSession && (
                            error == SpeechRecognizer.ERROR_NO_MATCH ||
                            error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT ||
                            error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                            error == SpeechRecognizer.ERROR_CLIENT ||
                            error == SpeechRecognizer.ERROR_AUDIO
                        )
                    ) {
                        val backoff = if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) 420L else 280L
                        scheduleContinuousRestart(backoff)
                        return
                    }
                    releaseSystemRouteIfCurrent()
                    setListeningState(false)
                    onError(mapSystemError(error))
                }

                override fun onResults(results: Bundle?) {
                    onRms(0f)
                    if (destroyed) return
                    val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    val text = matches?.firstOrNull { !it.isNullOrBlank() }?.trim().orEmpty()
                        .ifBlank { sysLastPartial.trim() }
                    sysLastPartial = ""
                    if (text.isNotEmpty()) {
                        onFinal(text)
                    } else if (mode == Mode.SINGLE_UTTERANCE) {
                        onError("No speech heard")
                    }
                    val curGen = activeSysGen
                    if (mode == Mode.CONTINUOUS_LIVE && curGen > 0 && sessionGen.get() == curGen) {
                        scheduleContinuousRestart(220L)
                    } else {
                        releaseSystemRouteIfCurrent()
                        setListeningState(false)
                    }
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    if (destroyed) return
                    val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    val text = matches?.firstOrNull { !it.isNullOrBlank() }?.trim().orEmpty()
                    if (text.isNotEmpty()) {
                        sysLastPartial = text
                        onPartial(text)
                    }
                }

                override fun onEvent(eventType: Int, params: Bundle?) {}
            },
        )
        sysRecognizer = created
        return created
    }

    private fun buildSystemIntent(): Intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
        putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, appContext.packageName)
    }

    private fun restartSystemListening() {
        runCatching { sysRecognizer?.startListening(buildSystemIntent()) }
    }

    private fun releaseSystemRouteIfCurrent() {
        val route = activeRoute ?: return
        activeRoute = null
        AudioInputRouter.releaseRoute(appContext, route)
    }

    private fun startSystemRecognizer(gen: Int): Boolean {
        val available = SpeechRecognizer.isOnDeviceRecognitionAvailable(appContext) ||
            SpeechRecognizer.isRecognitionAvailable(appContext)
        if (!available) {
            emitError("Speech recognition unavailable")
            return false
        }
        val micPref = AatoApp.instance.prefs.asrMicDevice
        setListeningState(true)
        emitStatus("Connecting mic…")

        Thread(
            {
                val route = runCatching { AudioInputRouter.acquireRoute(appContext, micPref) }.getOrNull()
                if (destroyed || sessionGen.get() != gen) {
                    AudioInputRouter.releaseRoute(appContext, route)
                    return@Thread
                }
                activeRoute = route
                if (route != null) {
                    emitMicChanged(route.displayLabel, route.isBluetoothRoute, route.isExternalDevice)
                }
                runOnMain {
                    if (destroyed || sessionGen.get() != gen) {
                        releaseSystemRouteIfCurrent()
                        return@runOnMain
                    }
                    activeSysGen = gen
                    val sr = ensureSystemRecognizerOnMain()
                    if (sr == null) {
                        releaseSystemRouteIfCurrent()
                        setListeningState(false)
                        onError("Speech recognition unavailable")
                        return@runOnMain
                    }
                    sysLastPartial = ""
                    sysSuppressNextClientError = false
                    if (route != null && route.isExternalDevice) {
                        emitStatus("Mic · ${route.displayLabel}")
                    }
                    runCatching {
                        sr.startListening(buildSystemIntent())
                    }.onFailure { t ->
                        releaseSystemRouteIfCurrent()
                        setListeningState(false)
                        onError(t.message ?: "Failed to start microphone")
                    }
                }
            },
            "aato-sys-mic-route-$gen",
        ).start()
        return true
    }

    private fun mapSystemError(error: Int): String = when (error) {
        SpeechRecognizer.ERROR_AUDIO -> "Audio recording error"
        SpeechRecognizer.ERROR_CLIENT -> "Voice input stopped"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Mic permission needed"
        SpeechRecognizer.ERROR_NETWORK,
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Network error"
        SpeechRecognizer.ERROR_NO_MATCH,
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "No speech heard"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Voice engine busy"
        SpeechRecognizer.ERROR_SERVER,
        SpeechRecognizer.ERROR_SERVER_DISCONNECTED -> "Speech service unavailable"
        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
        SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> "Language not supported"
        else -> "Voice input failed ($error)"
    }
}
