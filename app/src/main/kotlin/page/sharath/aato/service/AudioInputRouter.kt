package page.sharath.aato.service

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import page.sharath.aato.core.AudioInputSelector
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Android 12+ (API 31+) Voice-Call Mode audio router (same architecture as ChatGPT Voice /
 * LiveKit / WebRTC / WhatsApp / Signal).
 *
 * Why full Voice Call Mode is essential on Android 12–16 & HarmonyOS:
 * 1. Requests `AudioFocus` (`USAGE_VOICE_COMMUNICATION`, `AUDIOFOCUS_GAIN_TRANSIENT`) so the OS
 *    grants call-priority audio routing and ducks/pauses competing media.
 * 2. Sets `AudioManager.MODE_IN_COMMUNICATION` and starts a 0%-CPU looping silent `AudioTrack`
 *    (`USAGE_VOICE_COMMUNICATION`, `MODE_STATIC`). Many Android & HarmonyOS audio HALs refuse to
 *    switch Bluetooth earbuds from A2DP to HFP/SCO or LE Audio (or return pure digital zeros)
 *    unless an active `STRATEGY_PHONE` voice-call output track is running.
 * 3. Routes via `AudioManager.setCommunicationDevice()` (API 31+) AND falls back to legacy
 *    `startBluetoothSco()` + `isBluetoothScoOn = true` (waiting on `ACTION_SCO_AUDIO_STATE_UPDATED`)
 *    on Android 12 / HarmonyOS builds where `setCommunicationDevice()` alone does not open SCO.
 * 4. Always tears down cleanly on stop/mute/destroy (stops silent track, clears communication
 *    device, stops SCO, restores `MODE_NORMAL`, abandons audio focus) so media snaps back to A2DP.
 */
object AudioInputRouter {
    private const val TAG = "AatoAudioRoute"
    private const val COMM_ROUTE_WAIT_MS = 950L
    private const val LEGACY_SCO_WAIT_MS = 1_800L
    private const val KEEPALIVE_SAMPLE_RATE = 16_000
    private const val KEEPALIVE_FRAMES = 1_600 // 100ms silent PCM16 loop (3.2 KB)

    private val directExecutor = Executor { r -> r.run() }

    data class ActiveRoute(
        val audioSource: Int,
        val fallbackSources: List<Int>,
        val preferredInputDevice: AudioDeviceInfo?,
        val voiceCallModeActive: Boolean,
        val communicationDeviceSet: Boolean,
        val legacyScoStarted: Boolean,
        val previousAudioMode: Int?,
        val focusRequest: AudioFocusRequest?,
        val keepAliveTrack: AudioTrack?,
        val selectedKey: String,
        val displayLabel: String,
        val isExternalDevice: Boolean,
        val isBluetoothRoute: Boolean,
    ) {
        private val released = AtomicBoolean(false)

        fun markReleased(): Boolean = released.compareAndSet(false, true)
    }

    fun hasBluetoothConnectPermission(ctx: Context): Boolean =
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED

    /**
     * Returns deduplicated, priority-ordered microphone candidates currently attached to the device.
     */
    fun listAvailableMicrophones(ctx: Context): List<AudioInputSelector.CandidateDevice> {
        val am = ctx.getSystemService(AudioManager::class.java) ?: return emptyList()
        return AudioInputSelector.normalizeCandidates(collectRawCandidates(am))
    }

    /**
     * Resolves which microphone would currently be selected for [preference] without modifying
     * system audio state (safe for UI labels & hot-plug diffing).
     */
    fun peekSelection(ctx: Context, preference: String): AudioInputSelector.Selection {
        val am = ctx.getSystemService(AudioManager::class.java)
            ?: return AudioInputSelector.Selection(null, false, false, "Built-in mic")
        return AudioInputSelector.select(collectRawCandidates(am), preference)
    }

    /**
     * Enters Voice Call audio routing for [preference] (`auto`, `builtin`, or a specific device
     * key). Must always be paired with [releaseRoute] when capture stops.
     *
     * When [forceSkipBluetooth] is true (e.g. after a dead-zero Bluetooth HAL watchdog fallback),
     * skips Bluetooth routes and falls back directly to wired/USB/built-in mic.
     */
    fun acquireRoute(
        ctx: Context,
        preference: String,
        forceSkipBluetooth: Boolean = false,
    ): ActiveRoute {
        val appCtx = ctx.applicationContext
        val am = appCtx.getSystemService(AudioManager::class.java)
            ?: return defaultBuiltInRoute()

        val initialRaw = collectRawCandidates(am)
        val filteredInitial = if (forceSkipBluetooth) {
            initialRaw.filterNot { it.kind.needsCommunicationRoute }
        } else {
            initialRaw
        }
        val initialSelection = AudioInputSelector.select(filteredInitial, preference)

        // If user explicitly forced Built-in mic, don't drag Bluetooth earbuds into call mode!
        if (preference.equals(AudioInputSelector.PREF_BUILTIN, ignoreCase = true)) {
            return buildDirectRoute(am, initialSelection)
        }

        // Enter Voice Call Mode (AudioFocus + MODE_IN_COMMUNICATION + silent USAGE_VOICE_COMMUNICATION AudioTrack)
        // just like ChatGPT Voice / LiveKit / WhatsApp so Android & HarmonyOS activate HFP/SCO/BLE call routing.
        val focusReq = requestVoiceCallFocus(am)
        val previousMode = runCatching { am.mode }.getOrDefault(AudioManager.MODE_NORMAL)
        if (previousMode != AudioManager.MODE_IN_COMMUNICATION) {
            runCatching { am.mode = AudioManager.MODE_IN_COMMUNICATION }
                .onFailure { Log.w(TAG, "Setting MODE_IN_COMMUNICATION failed", it) }
        }

        // Re-scan after entering MODE_IN_COMMUNICATION because some OEM ROMs (including HarmonyOS)
        // only expose Bluetooth SCO / LE Audio endpoints in availableCommunicationDevices once in comm mode.
        val raw = collectRawCandidates(am).let { list ->
            if (forceSkipBluetooth) list.filterNot { it.kind.needsCommunicationRoute } else list
        }
        val selection = AudioInputSelector.select(raw, preference)
        val chosen = selection.device

        var commDeviceSet = false
        var legacyScoStarted = false
        var routedCommDevice: AudioDeviceInfo? = null
        var isBluetoothActive = false

        val btChosen = if (!forceSkipBluetooth && chosen != null && chosen.kind.needsCommunicationRoute) {
            chosen
        } else {
            null
        }
        val hasConnectedBtOutput = !forceSkipBluetooth && hasConnectedBluetoothAudioOutput(am)

        if (btChosen != null) {
            val (commOk, dev) = trySetCommunicationDevice(am, btChosen)
            commDeviceSet = commOk
            routedCommDevice = dev
            isBluetoothActive = commOk

            // On Android 12 / HarmonyOS, setCommunicationDevice() can return true without
            // actually bringing up classic SCO unless startBluetoothSco() is also called.
            val activeCommType = runCatching { am.communicationDevice?.type }.getOrNull()
            @Suppress("DEPRECATION")
            val scoActiveNow = runCatching { am.isBluetoothScoOn }.getOrDefault(false)
            val btLinkReallyUp = activeCommType == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                (activeCommType == AudioDeviceInfo.TYPE_BLUETOOTH_SCO && scoActiveNow)
            if (!btLinkReallyUp && btChosen.kind == AudioInputSelector.DeviceKind.BLUETOOTH_SCO) {
                legacyScoStarted = tryStartLegacyBluetoothSco(appCtx, am)
                if (legacyScoStarted) isBluetoothActive = true
            }
        } else if (!forceSkipBluetooth && preference == AudioInputSelector.PREF_AUTO && hasConnectedBtOutput &&
            (chosen == null || chosen.kind == AudioInputSelector.DeviceKind.BUILTIN_MIC)
        ) {
            // Connected Bluetooth earbuds (A2DP-only visible before SCO starts) -> kick SCO/comm route!
            val btComm = findAnyBluetoothCommDevice(am)
            if (btComm != null) {
                val ok = activateCommDeviceAndWait(am, btComm)
                commDeviceSet = ok
                if (ok) {
                    routedCommDevice = btComm
                    isBluetoothActive = true
                }
            }
            if (!isBluetoothActive) {
                legacyScoStarted = tryStartLegacyBluetoothSco(appCtx, am)
                if (legacyScoStarted) isBluetoothActive = true
            }
        } else if (chosen != null &&
            (chosen.kind == AudioInputSelector.DeviceKind.USB_HEADSET ||
                chosen.kind == AudioInputSelector.DeviceKind.WIRED_HEADSET)
        ) {
            val commDev = findMatchingCommDevice(am, chosen)
            if (commDev != null) {
                commDeviceSet = activateCommDeviceAndWait(am, commDev)
                if (commDeviceSet) routedCommDevice = commDev
            }
        }

        // Start silent USAGE_VOICE_COMMUNICATION AudioTrack keepalive so AudioPolicyManager keeps
        // STRATEGY_PHONE & Bluetooth HFP/LE Audio active (prevents all-zero HAL buffers).
        val keepAliveTrack = startVoiceCallKeepAliveTrack(routedCommDevice)

        // Re-query input devices AFTER call mode + BT route activation to pin the exact input endpoint.
        val refreshedInputs = runCatching { am.getDevices(AudioManager.GET_DEVICES_INPUTS) }.getOrNull().orEmpty()
        val matchedInput = when {
            isBluetoothActive -> {
                val targetKind = chosen?.kind ?: AudioInputSelector.DeviceKind.BLUETOOTH_SCO
                findMatchingInputDevice(refreshedInputs, chosen)
                    ?: refreshedInputs.firstOrNull { mapDeviceKind(it) == AudioInputSelector.DeviceKind.BLE_HEADSET }
                    ?: refreshedInputs.firstOrNull { mapDeviceKind(it) == AudioInputSelector.DeviceKind.BLUETOOTH_SCO }
                    ?: refreshedInputs.firstOrNull { mapDeviceKind(it) == targetKind }
            }
            selection.forcePreferredDevice && chosen != null -> findMatchingInputDevice(refreshedInputs, chosen)
            else -> null
        }

        val finalLabel = when {
            isBluetoothActive -> {
                chosen?.displayLabel?.takeIf { it.isNotBlank() && it != "Built-in mic" }
                    ?: routedCommDevice?.productName?.toString()?.trim()?.takeIf { it.isNotBlank() }
                    ?: matchedInput?.productName?.toString()?.trim()?.takeIf { it.isNotBlank() }
                    ?: "Bluetooth headset"
            }
            else -> selection.displayLabel
        }
        val finalKey = when {
            isBluetoothActive && chosen != null && chosen.kind.needsCommunicationRoute -> chosen.stableKey
            isBluetoothActive && matchedInput != null -> {
                val kind = mapDeviceKind(matchedInput) ?: AudioInputSelector.DeviceKind.BLUETOOTH_SCO
                AudioInputSelector.CandidateDevice(
                    inputDeviceId = matchedInput.id,
                    commDeviceId = routedCommDevice?.id,
                    kind = kind,
                    productName = matchedInput.productName?.toString().orEmpty(),
                    address = runCatching { matchedInput.address }.getOrNull().orEmpty(),
                ).stableKey
            }
            else -> chosen?.stableKey ?: AudioInputSelector.PREF_BUILTIN
        }

        Log.i(
            TAG,
            "Voice Call route acquired: label=$finalLabel, bt=$isBluetoothActive, commSet=$commDeviceSet, " +
                "legacySco=$legacyScoStarted, keepAlive=${keepAliveTrack != null}, inputId=${matchedInput?.id}",
        )

        return ActiveRoute(
            audioSource = MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            fallbackSources = listOf(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MediaRecorder.AudioSource.MIC,
            ),
            preferredInputDevice = matchedInput,
            voiceCallModeActive = true,
            communicationDeviceSet = commDeviceSet,
            legacyScoStarted = legacyScoStarted,
            previousAudioMode = previousMode,
            focusRequest = focusReq,
            keepAliveTrack = keepAliveTrack,
            selectedKey = finalKey,
            displayLabel = finalLabel,
            isExternalDevice = isBluetoothActive || (chosen != null && chosen.kind != AudioInputSelector.DeviceKind.BUILTIN_MIC),
            isBluetoothRoute = isBluetoothActive,
        )
    }

    fun releaseRoute(ctx: Context, route: ActiveRoute?) {
        if (route == null || !route.markReleased()) return
        val am = ctx.applicationContext.getSystemService(AudioManager::class.java)

        route.keepAliveTrack?.let { track ->
            runCatching { track.stop() }
            runCatching { track.release() }
        }

        if (am != null) {
            if (route.legacyScoStarted) {
                @Suppress("DEPRECATION")
                runCatching {
                    am.isBluetoothScoOn = false
                    am.stopBluetoothSco()
                }.onFailure { Log.w(TAG, "stopBluetoothSco failed", it) }
            }
            if (route.communicationDeviceSet) {
                runCatching { am.clearCommunicationDevice() }
                    .onFailure { Log.w(TAG, "clearCommunicationDevice failed", it) }
            }
            if (route.voiceCallModeActive) {
                val restoreMode = route.previousAudioMode
                    ?.takeIf { it != AudioManager.MODE_IN_COMMUNICATION }
                    ?: AudioManager.MODE_NORMAL
                runCatching {
                    if (am.mode == AudioManager.MODE_IN_COMMUNICATION) {
                        am.mode = restoreMode
                    }
                }.onFailure { Log.w(TAG, "Restoring AudioManager.mode=$restoreMode failed", it) }
            }
            route.focusRequest?.let { req ->
                runCatching { am.abandonAudioFocusRequest(req) }
            }
        }
        Log.i(TAG, "Released Voice Call route (${route.displayLabel})")
    }

    /**
     * Registers a hot-plug observer on [AudioManager] that fires [onDevicesChanged] whenever
     * an external input/communication audio device is added or removed.
     */
    fun registerDeviceObserver(
        ctx: Context,
        handler: Handler = Handler(Looper.getMainLooper()),
        onDevicesChanged: () -> Unit,
    ): AutoCloseable {
        val am = ctx.getSystemService(AudioManager::class.java) ?: return AutoCloseable {}
        val callback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                if (addedDevices.any { isRelevantAudioDevice(it) }) {
                    onDevicesChanged()
                }
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                if (removedDevices.any { isRelevantAudioDevice(it) }) {
                    onDevicesChanged()
                }
            }
        }
        runCatching { am.registerAudioDeviceCallback(callback, handler) }
        return AutoCloseable {
            runCatching { am.unregisterAudioDeviceCallback(callback) }
        }
    }

    private fun isRelevantAudioDevice(info: AudioDeviceInfo): Boolean =
        mapDeviceKind(info) != null || info.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP

    private fun requestVoiceCallFocus(am: AudioManager): AudioFocusRequest? = runCatching {
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(attrs)
            .setOnAudioFocusChangeListener { /* session managed by user mute/stop */ }
            .build()
        val res = am.requestAudioFocus(req)
        Log.i(TAG, "requestAudioFocus(USAGE_VOICE_COMMUNICATION) -> $res")
        req
    }.onFailure { Log.w(TAG, "requestAudioFocus failed", it) }.getOrNull()

    private fun startVoiceCallKeepAliveTrack(preferredOutput: AudioDeviceInfo?): AudioTrack? = runCatching {
        val minOutBuf = AudioTrack.getMinBufferSize(
            KEEPALIVE_SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        val rawBytes = maxOf(KEEPALIVE_FRAMES * 2, if (minOutBuf > 0) minOutBuf else KEEPALIVE_FRAMES * 2)
        val byteCount = if (rawBytes % 2 == 0) rawBytes else rawBytes + 1
        val frames = byteCount / 2
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(KEEPALIVE_SAMPLE_RATE)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setBufferSizeInBytes(byteCount)
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()
        if (track.state != AudioTrack.STATE_INITIALIZED) {
            track.release()
            return@runCatching null
        }
        val silence = ByteArray(byteCount)
        track.write(silence, 0, silence.size)
        track.setLoopPoints(0, frames, -1)
        if (preferredOutput != null) {
            runCatching { track.setPreferredDevice(preferredOutput) }
        }
        track.play()
        Log.i(TAG, "Voice call keepalive AudioTrack started (frames=$frames, bytes=$byteCount, playState=${track.playState})")
        track
    }.onFailure { Log.w(TAG, "Voice call keepalive AudioTrack failed", it) }.getOrNull()

    private fun findMatchingCommDevice(
        am: AudioManager,
        chosen: AudioInputSelector.CandidateDevice,
    ): AudioDeviceInfo? {
        val commDevices = runCatching { am.availableCommunicationDevices }.getOrDefault(emptyList())
        return commDevices.firstOrNull { it.id == chosen.commDeviceId }
            ?: commDevices.firstOrNull {
                mapDeviceKind(it) == chosen.kind &&
                    (chosen.address.isBlank() || it.address.equals(chosen.address, ignoreCase = true))
            }
            ?: commDevices.firstOrNull { mapDeviceKind(it) == chosen.kind }
    }

    private fun findAnyBluetoothCommDevice(am: AudioManager): AudioDeviceInfo? {
        val commDevices = runCatching { am.availableCommunicationDevices }.getOrDefault(emptyList())
        return commDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLE_HEADSET }
            ?: commDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
    }

    private fun trySetCommunicationDevice(
        am: AudioManager,
        chosen: AudioInputSelector.CandidateDevice,
    ): Pair<Boolean, AudioDeviceInfo?> {
        val commDev = findMatchingCommDevice(am, chosen) ?: return false to null
        val ok = activateCommDeviceAndWait(am, commDev)
        return ok to if (ok) commDev else null
    }

    private fun activateCommDeviceAndWait(am: AudioManager, commDev: AudioDeviceInfo): Boolean {
        val latch = CountDownLatch(1)
        val listener = AudioManager.OnCommunicationDeviceChangedListener { active ->
            if (active != null && (active.id == commDev.id || active.type == commDev.type)) {
                latch.countDown()
            }
        }
        var registered = false
        return try {
            runCatching {
                am.addOnCommunicationDeviceChangedListener(directExecutor, listener)
                registered = true
            }
            val accepted = runCatching { am.setCommunicationDevice(commDev) }.getOrDefault(false)
            if (!accepted) {
                Log.w(TAG, "setCommunicationDevice(${commDev.productName}, type=${commDev.type}) returned false")
                return false
            }
            val alreadyActive = runCatching {
                val cur = am.communicationDevice
                cur != null && (cur.id == commDev.id || cur.type == commDev.type)
            }.getOrDefault(false)
            if (!alreadyActive) {
                runCatching { latch.await(COMM_ROUTE_WAIT_MS, TimeUnit.MILLISECONDS) }
            }
            true
        } catch (t: Throwable) {
            Log.w(TAG, "activateCommDeviceAndWait failed", t)
            false
        } finally {
            if (registered) {
                runCatching { am.removeOnCommunicationDeviceChangedListener(listener) }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun tryStartLegacyBluetoothSco(appCtx: Context, am: AudioManager): Boolean {
        val avail = runCatching { am.isBluetoothScoAvailableOffCall }.getOrDefault(false)
        if (!avail) return false
        val latch = CountDownLatch(1)
        val connected = AtomicBoolean(false)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, intent: Intent?) {
                val state = intent?.getIntExtra(
                    AudioManager.EXTRA_SCO_AUDIO_STATE,
                    AudioManager.SCO_AUDIO_STATE_DISCONNECTED,
                ) ?: return
                if (state == AudioManager.SCO_AUDIO_STATE_CONNECTED) {
                    connected.set(true)
                    latch.countDown()
                }
            }
        }
        var registered = false
        return try {
            runCatching {
                ContextCompat.registerReceiver(
                    appCtx,
                    receiver,
                    IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED),
                    ContextCompat.RECEIVER_EXPORTED,
                )
                registered = true
            }
            am.isSpeakerphoneOn = false
            am.startBluetoothSco()
            am.isBluetoothScoOn = true
            runCatching { latch.await(LEGACY_SCO_WAIT_MS, TimeUnit.MILLISECONDS) }
            val ok = connected.get() || runCatching { am.isBluetoothScoOn }.getOrDefault(false)
            Log.i(TAG, "Legacy startBluetoothSco fallback result=$ok (broadcastConnected=${connected.get()})")
            if (!ok) {
                runCatching {
                    am.isBluetoothScoOn = false
                    am.stopBluetoothSco()
                }
            }
            ok
        } catch (t: Throwable) {
            Log.w(TAG, "Legacy startBluetoothSco failed", t)
            runCatching {
                am.isBluetoothScoOn = false
                am.stopBluetoothSco()
            }
            false
        } finally {
            if (registered) {
                runCatching { appCtx.unregisterReceiver(receiver) }
            }
        }
    }

    private fun hasConnectedBluetoothAudioOutput(am: AudioManager): Boolean {
        val outputs = runCatching { am.getDevices(AudioManager.GET_DEVICES_OUTPUTS) }.getOrNull().orEmpty()
        return outputs.any {
            it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
        }
    }

    private fun buildDirectRoute(
        am: AudioManager,
        selection: AudioInputSelector.Selection,
    ): ActiveRoute {
        val chosen = selection.device
        val inputs = runCatching { am.getDevices(AudioManager.GET_DEVICES_INPUTS) }.getOrNull().orEmpty()
        val preferredInput = if (selection.forcePreferredDevice && chosen != null) {
            findMatchingInputDevice(inputs, chosen)
        } else {
            null
        }
        val isExternal = chosen != null && chosen.kind != AudioInputSelector.DeviceKind.BUILTIN_MIC
        return ActiveRoute(
            audioSource = MediaRecorder.AudioSource.VOICE_RECOGNITION,
            fallbackSources = listOf(MediaRecorder.AudioSource.MIC),
            preferredInputDevice = preferredInput,
            voiceCallModeActive = false,
            communicationDeviceSet = false,
            legacyScoStarted = false,
            previousAudioMode = null,
            focusRequest = null,
            keepAliveTrack = null,
            selectedKey = chosen?.stableKey ?: AudioInputSelector.PREF_BUILTIN,
            displayLabel = selection.displayLabel,
            isExternalDevice = isExternal,
            isBluetoothRoute = false,
        )
    }

    private fun defaultBuiltInRoute(): ActiveRoute = ActiveRoute(
        audioSource = MediaRecorder.AudioSource.VOICE_RECOGNITION,
        fallbackSources = listOf(MediaRecorder.AudioSource.MIC),
        preferredInputDevice = null,
        voiceCallModeActive = false,
        communicationDeviceSet = false,
        legacyScoStarted = false,
        previousAudioMode = null,
        focusRequest = null,
        keepAliveTrack = null,
        selectedKey = AudioInputSelector.PREF_BUILTIN,
        displayLabel = "Built-in mic",
        isExternalDevice = false,
        isBluetoothRoute = false,
    )

    private fun findMatchingInputDevice(
        inputs: Array<out AudioDeviceInfo>,
        chosen: AudioInputSelector.CandidateDevice?,
    ): AudioDeviceInfo? {
        if (chosen == null) return null
        if (chosen.inputDeviceId != null) {
            inputs.firstOrNull { it.id == chosen.inputDeviceId }?.let { return it }
        }
        if (chosen.address.isNotBlank()) {
            inputs.firstOrNull {
                mapDeviceKind(it) == chosen.kind && it.address.equals(chosen.address, ignoreCase = true)
            }?.let { return it }
        }
        return inputs.firstOrNull { mapDeviceKind(it) == chosen.kind }
    }

    private fun collectRawCandidates(am: AudioManager): List<AudioInputSelector.CandidateDevice> {
        val out = ArrayList<AudioInputSelector.CandidateDevice>(10)

        val inputs = runCatching { am.getDevices(AudioManager.GET_DEVICES_INPUTS) }.getOrNull().orEmpty()
        for (dev in inputs) {
            if (!dev.isSource) continue
            val kind = mapDeviceKind(dev) ?: continue
            val addr = runCatching { dev.address }.getOrNull().orEmpty()
            val name = runCatching { dev.productName?.toString() }.getOrNull().orEmpty()
            val isBack = kind == AudioInputSelector.DeviceKind.BUILTIN_MIC &&
                (addr.contains("back", ignoreCase = true) || name.contains("back", ignoreCase = true))
            out.add(
                AudioInputSelector.CandidateDevice(
                    inputDeviceId = dev.id,
                    commDeviceId = null,
                    kind = kind,
                    productName = name,
                    address = addr,
                    isBackFacingBuiltIn = isBack,
                ),
            )
        }

        // Scan availableCommunicationDevices so connected Bluetooth SCO / LE Audio headsets
        // are discovered even before SCO is opened (Android 12–16 & HarmonyOS).
        val commDevices = runCatching { am.availableCommunicationDevices }.getOrDefault(emptyList())
        for (dev in commDevices) {
            val kind = mapDeviceKind(dev) ?: continue
            if (!kind.needsCommunicationRoute) continue
            val addr = runCatching { dev.address }.getOrNull().orEmpty()
            val name = runCatching { dev.productName?.toString() }.getOrNull().orEmpty()
            out.add(
                AudioInputSelector.CandidateDevice(
                    inputDeviceId = null,
                    commDeviceId = dev.id,
                    kind = kind,
                    productName = name,
                    address = addr,
                ),
            )
        }

        // Also scan GET_DEVICES_OUTPUTS for Bluetooth SCO / BLE headsets (on HarmonyOS / Android 12
        // some earbuds show up on outputs before SCO activates in inputs).
        val outputs = runCatching { am.getDevices(AudioManager.GET_DEVICES_OUTPUTS) }.getOrNull().orEmpty()
        for (dev in outputs) {
            val kind = when (dev.type) {
                AudioDeviceInfo.TYPE_BLE_HEADSET -> AudioInputSelector.DeviceKind.BLE_HEADSET
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> AudioInputSelector.DeviceKind.BLUETOOTH_SCO
                else -> null
            } ?: continue
            val addr = runCatching { dev.address }.getOrNull().orEmpty()
            val name = runCatching { dev.productName?.toString() }.getOrNull().orEmpty()
            out.add(
                AudioInputSelector.CandidateDevice(
                    inputDeviceId = null,
                    commDeviceId = dev.id,
                    kind = kind,
                    productName = name,
                    address = addr,
                ),
            )
        }

        return out
    }

    private fun mapDeviceKind(dev: AudioDeviceInfo): AudioInputSelector.DeviceKind? = when (dev.type) {
        AudioDeviceInfo.TYPE_BLE_HEADSET -> AudioInputSelector.DeviceKind.BLE_HEADSET
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> AudioInputSelector.DeviceKind.BLUETOOTH_SCO
        AudioDeviceInfo.TYPE_USB_HEADSET -> AudioInputSelector.DeviceKind.USB_HEADSET
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> AudioInputSelector.DeviceKind.WIRED_HEADSET
        AudioDeviceInfo.TYPE_USB_DEVICE -> if (dev.isSource) AudioInputSelector.DeviceKind.USB_MIC else null
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> AudioInputSelector.DeviceKind.BUILTIN_MIC
        else -> null
    }
}
