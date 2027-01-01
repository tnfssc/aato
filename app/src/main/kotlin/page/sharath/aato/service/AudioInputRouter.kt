package page.sharath.aato.service

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import page.sharath.aato.core.AudioInputSelector
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Android 12+ (API 31+) Bluetooth & external microphone router combining the two empirically
 * proven OSS recipes:
 *
 * 1. **Huawei / HarmonyOS 4.2+ (`AsterLight0626/BluetoothMicApp`):**
 *    Huawei enforces a VoIP call-recording whitelist ONLY on `AudioSource.VOICE_COMMUNICATION`
 *    (`[isBtScoRecordAllowed] allowed = false / cur app is not in whitelist`), silently feeding
 *    zeros or substituting the internal mic. Bypass: call `AudioManager.setCommunicationDevice(bt)`
 *    (WITHOUT `MODE_IN_COMMUNICATION` / `startBluetoothSco`), wait for callback + 700ms settle,
 *    record with **`AudioSource.VOICE_RECOGNITION`**, and pin `AudioRecord.setPreferredDevice(btInput)`.
 *
 * 2. **Stock Android 12–17 / Pixel / LE Audio (`jooray/android-bluetooth-microphone`):**
 *    Call `AudioManager.setCommunicationDevice(bt)`, wait for `OnCommunicationDeviceChangedListener`
 *    + 500ms settle, record with **`AudioSource.VOICE_COMMUNICATION`**, pin `setPreferredDevice`
 *    matching BT family (not strict address, for binaural TWS earbuds), and start a 3-second silent
 *    `AudioTrack(USAGE_VOICE_COMMUNICATION)` primer right AFTER `startRecording()` so LE Audio
 *    HALs establish the conversational uplink cleanly.
 *
 * 3. **Wired / USB headsets & Built-in mic:**
 *    Clear communication device and record with `VOICE_RECOGNITION` / `MIC` + `setPreferredDevice`.
 */
object AudioInputRouter {
    private const val TAG = "AatoAudioRoute"
    private const val COMM_ROUTE_WAIT_MS = 3_000L
    private const val HARMONY_SETTLE_MS = 700L
    private const val STOCK_SETTLE_MS = 500L
    private const val PRIMER_SAMPLE_RATE = 16_000
    private const val PRIMER_SECONDS = 3
    private const val TYPE_BLE_HEARING_AID_API37 = 33

    private val directExecutor = Executor { r -> r.run() }

    data class ActiveRoute(
        val audioSource: Int,
        val fallbackSources: List<Int>,
        val preferredInputDevice: AudioDeviceInfo?,
        val communicationDeviceSet: Boolean,
        val needsPostStartPrimer: Boolean,
        val usedHuaweiVoiceRecRecipe: Boolean,
        val selectedKey: String,
        val displayLabel: String,
        val isExternalDevice: Boolean,
        val isBluetoothRoute: Boolean,
    ) {
        private val released = AtomicBoolean(false)

        fun markReleased(): Boolean = released.compareAndSet(false, true)
    }

    fun isHuaweiOrHarmonyOs(): Boolean {
        val mfg = Build.MANUFACTURER.orEmpty().lowercase(Locale.ROOT)
        val brand = Build.BRAND.orEmpty().lowercase(Locale.ROOT)
        if (mfg.contains("huawei") || brand.contains("huawei") ||
            mfg.contains("honor") || brand.contains("honor")
        ) {
            return true
        }
        val display = Build.DISPLAY.orEmpty().lowercase(Locale.ROOT)
        if (display.contains("harmony")) return true
        return runCatching {
            Class.forName("com.huawei.system.BuildEx")
            true
        }.getOrDefault(false)
    }

    fun hasBluetoothConnectPermission(ctx: Context): Boolean =
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED

    fun isBluetoothDeviceType(type: Int?): Boolean =
        type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
            type == TYPE_BLE_HEARING_AID_API37

    fun formatRoutedDeviceLabel(dev: AudioDeviceInfo?, fallback: String = "Built-in mic"): String {
        if (dev == null) return fallback
        val name = runCatching { dev.productName?.toString()?.trim() }.getOrNull().orEmpty()
        return when (dev.type) {
            AudioDeviceInfo.TYPE_BLE_HEADSET, TYPE_BLE_HEARING_AID_API37 ->
                name.ifBlank { "Bluetooth LE headset" }
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO ->
                name.ifBlank { "Bluetooth headset" }
            AudioDeviceInfo.TYPE_USB_HEADSET ->
                name.ifBlank { "USB headset" }
            AudioDeviceInfo.TYPE_USB_DEVICE ->
                name.ifBlank { "USB mic" }
            AudioDeviceInfo.TYPE_WIRED_HEADSET ->
                if (name.isNotBlank() && !name.startsWith("android", ignoreCase = true)) name else "Wired headset"
            AudioDeviceInfo.TYPE_BUILTIN_MIC -> "Built-in mic"
            else -> name.ifBlank { fallback }
        }
    }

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
     * Acquires audio routing for [preference] (`auto`, `builtin`, or a specific device key).
     * Must always be paired with [releaseRoute] when capture stops.
     *
     * @param forceSkipBluetooth Skips Bluetooth devices and routes to wired/USB/built-in mic.
     * @param preferVoiceRecForBt Overrides Huawei/HarmonyOS vs stock Android BT AudioSource recipe.
     */
    fun acquireRoute(
        ctx: Context,
        preference: String,
        forceSkipBluetooth: Boolean = false,
        preferVoiceRecForBt: Boolean = isHuaweiOrHarmonyOs(),
    ): ActiveRoute {
        val appCtx = ctx.applicationContext
        val am = appCtx.getSystemService(AudioManager::class.java)
            ?: return defaultBuiltInRoute()

        val raw = collectRawCandidates(am).let { list ->
            if (forceSkipBluetooth) list.filterNot { it.kind.needsCommunicationRoute } else list
        }
        val selection = AudioInputSelector.select(raw, preference)
        val chosen = selection.device

        // Explicit Built-in mic or non-Bluetooth device: clear any stale communication route
        if (chosen == null || !chosen.kind.needsCommunicationRoute || forceSkipBluetooth) {
            runCatching { am.clearCommunicationDevice() }
            return buildDirectRoute(am, selection)
        }

        // Bluetooth route (classic SCO or LE Audio): setCommunicationDevice() + callback + settle
        val commDev = findMatchingCommDevice(am, chosen)
        if (commDev != null) {
            val settleMs = if (preferVoiceRecForBt) HARMONY_SETTLE_MS else STOCK_SETTLE_MS
            val routed = activateCommDeviceAndSettle(am, commDev, settleMs)
            if (routed) {
                val inputs = runCatching { am.getDevices(AudioManager.GET_DEVICES_INPUTS) }.getOrNull().orEmpty()
                val btInput = findBtInputByFamily(inputs, commDev, chosen)
                val primarySource = if (preferVoiceRecForBt) {
                    MediaRecorder.AudioSource.VOICE_RECOGNITION
                } else {
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION
                }
                val fallbacks = if (preferVoiceRecForBt) {
                    listOf(MediaRecorder.AudioSource.MIC, MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                } else {
                    listOf(MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC)
                }
                Log.i(
                    TAG,
                    "BT route acquired: label=${chosen.displayLabel}, commType=${commDev.type}, " +
                        "inputId=${btInput?.id}, source=$primarySource, huaweiRecipe=$preferVoiceRecForBt",
                )
                return ActiveRoute(
                    audioSource = primarySource,
                    fallbackSources = fallbacks,
                    preferredInputDevice = btInput,
                    communicationDeviceSet = true,
                    // Stock Android / LE Audio needs a short silence primer right after startRecording();
                    // Huawei VOICE_RECOGNITION bypass works cleanly without triggering VOICE_COMMUNICATION.
                    needsPostStartPrimer = !preferVoiceRecForBt,
                    usedHuaweiVoiceRecRecipe = preferVoiceRecForBt,
                    selectedKey = chosen.stableKey,
                    displayLabel = chosen.displayLabel,
                    isExternalDevice = true,
                    isBluetoothRoute = true,
                )
            }
        }

        Log.w(TAG, "setCommunicationDevice unavailable for ${chosen.displayLabel}; falling back")
        val nonBtSelection = AudioInputSelector.select(
            raw.filterNot { it.kind.needsCommunicationRoute },
            if (preference == AudioInputSelector.PREF_BUILTIN) preference else AudioInputSelector.PREF_AUTO,
        )
        return buildDirectRoute(am, nonBtSelection)
    }

    /**
     * Starts a 3-second silent `AudioTrack(USAGE_VOICE_COMMUNICATION)` right AFTER
     * `AudioRecord.startRecording()` so stock Android / LE Audio HALs establish the conversational
     * uplink instead of delivering all-zero buffers (`jooray/android-bluetooth-microphone` recipe).
     */
    fun startPostRecordSilencePrimer(): AudioTrack? = runCatching {
        val bytes = PRIMER_SAMPLE_RATE * 2 * PRIMER_SECONDS
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(PRIMER_SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setBufferSizeInBytes(bytes)
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()
        if (track.state != AudioTrack.STATE_INITIALIZED) {
            track.release()
            return@runCatching null
        }
        track.write(ByteArray(bytes), 0, bytes)
        track.play()
        Log.i(TAG, "Started ${PRIMER_SECONDS}s post-record silence primer")
        track
    }.onFailure { Log.w(TAG, "Post-record silence primer failed", it) }.getOrNull()

    fun stopSilencePrimer(track: AudioTrack?) {
        if (track == null) return
        runCatching { track.stop() }
        runCatching { track.release() }
    }

    fun releaseRoute(ctx: Context, route: ActiveRoute?) {
        if (route == null || !route.markReleased()) return
        val am = ctx.applicationContext.getSystemService(AudioManager::class.java) ?: return
        if (route.communicationDeviceSet) {
            runCatching { am.clearCommunicationDevice() }
                .onFailure { Log.w(TAG, "clearCommunicationDevice failed", it) }
        }
        runCatching {
            if (am.mode == AudioManager.MODE_IN_COMMUNICATION) {
                am.mode = AudioManager.MODE_NORMAL
            }
        }
        Log.i(TAG, "Released audio route (${route.displayLabel})")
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
            ?: commDevices.firstOrNull { isBluetoothDeviceType(it.type) }
    }

    private fun activateCommDeviceAndSettle(
        am: AudioManager,
        commDev: AudioDeviceInfo,
        settleMs: Long,
    ): Boolean {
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
            val alreadyActive = runCatching {
                val cur = am.communicationDevice
                cur != null && cur.id == commDev.id
            }.getOrDefault(false)
            if (!alreadyActive) {
                val accepted = runCatching { am.setCommunicationDevice(commDev) }.getOrDefault(false)
                if (!accepted) {
                    Log.w(TAG, "setCommunicationDevice(${commDev.productName}, type=${commDev.type}) returned false")
                    return false
                }
                val signaled = runCatching { latch.await(COMM_ROUTE_WAIT_MS, TimeUnit.MILLISECONDS) }.getOrDefault(false)
                Log.i(TAG, "setCommunicationDevice callback signaled=$signaled (active=${am.communicationDevice?.type})")
            }
            // Wait settle window so SCO / LE Audio link reconfiguration finishes before AudioRecord opens
            if (settleMs > 0L) {
                runCatching { Thread.sleep(settleMs) }
            }
            true
        } catch (t: Throwable) {
            Log.w(TAG, "activateCommDeviceAndSettle failed", t)
            false
        } finally {
            if (registered) {
                runCatching { am.removeOnCommunicationDeviceChangedListener(listener) }
            }
        }
    }

    /**
     * Matches the Bluetooth input device by device family (LE Audio vs Classic SCO) without
     * requiring an exact MAC address match — binaural TWS earbuds & hearing aids frequently
     * expose different L/R addresses on input vs output.
     */
    private fun findBtInputByFamily(
        inputs: Array<out AudioDeviceInfo>,
        commDev: AudioDeviceInfo,
        chosen: AudioInputSelector.CandidateDevice,
    ): AudioDeviceInfo? {
        fun isLe(t: Int) = t == AudioDeviceInfo.TYPE_BLE_HEADSET || t == TYPE_BLE_HEARING_AID_API37
        fun sameFamily(d: AudioDeviceInfo): Boolean =
            if (isLe(commDev.type)) isLe(d.type) else d.type == commDev.type

        val sources = inputs.filter { it.isSource }
        if (chosen.inputDeviceId != null) {
            sources.firstOrNull { it.id == chosen.inputDeviceId }?.let { return it }
        }
        val commAddr = runCatching { commDev.address }.getOrNull().orEmpty()
        if (commAddr.isNotBlank()) {
            sources.firstOrNull { sameFamily(it) && it.address.equals(commAddr, ignoreCase = true) }?.let { return it }
        }
        return sources.firstOrNull { sameFamily(it) }
            ?: sources.firstOrNull { isBluetoothDeviceType(it.type) }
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
            communicationDeviceSet = false,
            needsPostStartPrimer = false,
            usedHuaweiVoiceRecRecipe = false,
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
        communicationDeviceSet = false,
        needsPostStartPrimer = false,
        usedHuaweiVoiceRecRecipe = false,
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
        val sources = inputs.filter { it.isSource }
        if (chosen.inputDeviceId != null) {
            sources.firstOrNull { it.id == chosen.inputDeviceId }?.let { return it }
        }
        if (chosen.address.isNotBlank()) {
            sources.firstOrNull {
                mapDeviceKind(it) == chosen.kind && it.address.equals(chosen.address, ignoreCase = true)
            }?.let { return it }
        }
        return sources.firstOrNull { mapDeviceKind(it) == chosen.kind }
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

        return out
    }

    private fun mapDeviceKind(dev: AudioDeviceInfo): AudioInputSelector.DeviceKind? = when (dev.type) {
        AudioDeviceInfo.TYPE_BLE_HEADSET, TYPE_BLE_HEARING_AID_API37 -> AudioInputSelector.DeviceKind.BLE_HEADSET
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> AudioInputSelector.DeviceKind.BLUETOOTH_SCO
        AudioDeviceInfo.TYPE_USB_HEADSET -> AudioInputSelector.DeviceKind.USB_HEADSET
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> AudioInputSelector.DeviceKind.WIRED_HEADSET
        AudioDeviceInfo.TYPE_USB_DEVICE -> if (dev.isSource) AudioInputSelector.DeviceKind.USB_MIC else null
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> AudioInputSelector.DeviceKind.BUILTIN_MIC
        else -> null
    }
}
