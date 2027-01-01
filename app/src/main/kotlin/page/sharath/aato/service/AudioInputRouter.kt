package page.sharath.aato.service

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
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
 * Android 12+ (API 31+) audio input router handling Bluetooth LE Audio (`TYPE_BLE_HEADSET`),
 * Classic Bluetooth HFP/SCO (`TYPE_BLUETOOTH_SCO`), USB-C headsets/mics, wired headsets, and
 * built-in microphones cleanly without leaving the system stuck in call mode.
 *
 * Follows modern AOSP & OSS best practices (FUTO Voice Input, Signal, Telegram):
 * - Uses `AudioManager.setCommunicationDevice()` + `MODE_IN_COMMUNICATION` + `VOICE_COMMUNICATION`
 *   ONLY when routing to a Bluetooth headset (SCO / BLE Audio), waiting briefly for
 *   `OnCommunicationDeviceChangedListener` confirmation so the opening words aren't dropped.
 * - Uses `AudioRecord.setPreferredDevice()` + `VOICE_RECOGNITION` (without touching call mode)
 *   for wired/USB headsets and built-in mics so media playback is never degraded.
 * - Always clears communication routing and restores `AudioManager.mode` on stop/error.
 */
object AudioInputRouter {
    private const val TAG = "AatoAudioRoute"
    private const val COMM_ROUTE_WAIT_MS = 1_200L

    private val directExecutor = Executor { r -> r.run() }

    data class ActiveRoute(
        val audioSource: Int,
        val fallbackSources: List<Int>,
        val preferredInputDevice: AudioDeviceInfo?,
        val communicationRouteActive: Boolean,
        val previousAudioMode: Int?,
        val selectedKey: String,
        val displayLabel: String,
        val isExternalDevice: Boolean,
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
     * Acquires the optimal audio input route for [preference] (`auto`, `builtin`, or a specific
     * device key). Must be paired with [releaseRoute] when capture stops.
     */
    fun acquireRoute(ctx: Context, preference: String): ActiveRoute {
        val am = ctx.getSystemService(AudioManager::class.java)
            ?: return defaultBuiltInRoute()

        val raw = collectRawCandidates(am)
        val selection = AudioInputSelector.select(raw, preference)
        val chosen = selection.device

        if (selection.useCommunicationRoute && chosen != null) {
            val commRoute = tryActivateBluetoothRoute(am, chosen)
            if (commRoute != null) {
                return commRoute
            }
            Log.w(TAG, "Bluetooth communication route unavailable for ${chosen.displayLabel}; falling back")
            val nonBtSelection = AudioInputSelector.select(
                raw.filterNot { it.kind.needsCommunicationRoute },
                if (preference == AudioInputSelector.PREF_BUILTIN) preference else AudioInputSelector.PREF_AUTO,
            )
            return buildDirectRoute(am, nonBtSelection)
        }

        return buildDirectRoute(am, selection)
    }

    fun releaseRoute(ctx: Context, route: ActiveRoute?) {
        if (route == null || !route.markReleased()) return
        if (!route.communicationRouteActive) return
        val am = ctx.getSystemService(AudioManager::class.java) ?: return
        runCatching { am.clearCommunicationDevice() }
            .onFailure { Log.w(TAG, "clearCommunicationDevice failed", it) }
        val prevMode = route.previousAudioMode
        if (prevMode != null && prevMode != AudioManager.MODE_IN_COMMUNICATION) {
            runCatching {
                if (am.mode == AudioManager.MODE_IN_COMMUNICATION) {
                    am.mode = prevMode
                }
            }.onFailure { Log.w(TAG, "Restoring AudioManager.mode=$prevMode failed", it) }
        }
        Log.i(TAG, "Released communication route (${route.displayLabel})")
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

    private fun isRelevantAudioDevice(info: AudioDeviceInfo): Boolean = mapDeviceKind(info) != null

    private fun tryActivateBluetoothRoute(
        am: AudioManager,
        chosen: AudioInputSelector.CandidateDevice,
    ): ActiveRoute? {
        val commDevices = runCatching { am.availableCommunicationDevices }.getOrDefault(emptyList())
        val commDev = commDevices.firstOrNull { it.id == chosen.commDeviceId }
            ?: commDevices.firstOrNull {
                mapDeviceKind(it) == chosen.kind &&
                    (chosen.address.isBlank() || it.address.equals(chosen.address, ignoreCase = true))
            }
            ?: commDevices.firstOrNull { mapDeviceKind(it) == chosen.kind }
            ?: return null

        val previousMode = runCatching { am.mode }.getOrDefault(AudioManager.MODE_NORMAL)
        val latch = CountDownLatch(1)
        val listener = AudioManager.OnCommunicationDeviceChangedListener { active ->
            if (active != null && (active.id == commDev.id || active.type == commDev.type)) {
                latch.countDown()
            }
        }

        var listenerRegistered = false
        try {
            runCatching {
                am.addOnCommunicationDeviceChangedListener(directExecutor, listener)
                listenerRegistered = true
            }
            if (previousMode != AudioManager.MODE_IN_COMMUNICATION) {
                runCatching { am.mode = AudioManager.MODE_IN_COMMUNICATION }
            }
            val accepted = runCatching { am.setCommunicationDevice(commDev) }.getOrDefault(false)
            if (!accepted) {
                restoreAudioModeOnFailure(am, previousMode)
                return null
            }

            val alreadyRouted = runCatching {
                val cur = am.communicationDevice
                cur != null && (cur.id == commDev.id || cur.type == commDev.type)
            }.getOrDefault(false)

            if (!alreadyRouted) {
                runCatching { latch.await(COMM_ROUTE_WAIT_MS, TimeUnit.MILLISECONDS) }
            }

            // Re-query input devices now that the BT communication link is active so we can also
            // hint AudioRecord.setPreferredDevice() with the exact input endpoint.
            val matchedInput = findMatchingInputDevice(am, chosen)
            Log.i(
                TAG,
                "Activated BT communication route: ${chosen.displayLabel} (type=${commDev.type}, inputId=${matchedInput?.id})",
            )
            return ActiveRoute(
                audioSource = MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                fallbackSources = listOf(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    MediaRecorder.AudioSource.MIC,
                ),
                preferredInputDevice = matchedInput,
                communicationRouteActive = true,
                previousAudioMode = previousMode,
                selectedKey = chosen.stableKey,
                displayLabel = chosen.displayLabel,
                isExternalDevice = true,
            )
        } catch (t: Throwable) {
            Log.w(TAG, "Failed activating BT communication route for ${chosen.displayLabel}", t)
            restoreAudioModeOnFailure(am, previousMode)
            return null
        } finally {
            if (listenerRegistered) {
                runCatching { am.removeOnCommunicationDeviceChangedListener(listener) }
            }
        }
    }

    private fun restoreAudioModeOnFailure(am: AudioManager, previousMode: Int) {
        runCatching { am.clearCommunicationDevice() }
        if (previousMode != AudioManager.MODE_IN_COMMUNICATION) {
            runCatching {
                if (am.mode == AudioManager.MODE_IN_COMMUNICATION) {
                    am.mode = previousMode
                }
            }
        }
    }

    private fun buildDirectRoute(
        am: AudioManager,
        selection: AudioInputSelector.Selection,
    ): ActiveRoute {
        val chosen = selection.device
        val preferredInput = if (selection.forcePreferredDevice && chosen != null) {
            findMatchingInputDevice(am, chosen)
        } else {
            null
        }
        val isExternal = chosen != null && chosen.kind != AudioInputSelector.DeviceKind.BUILTIN_MIC
        return ActiveRoute(
            audioSource = MediaRecorder.AudioSource.VOICE_RECOGNITION,
            fallbackSources = listOf(MediaRecorder.AudioSource.MIC),
            preferredInputDevice = preferredInput,
            communicationRouteActive = false,
            previousAudioMode = null,
            selectedKey = chosen?.stableKey ?: AudioInputSelector.PREF_BUILTIN,
            displayLabel = selection.displayLabel,
            isExternalDevice = isExternal,
        )
    }

    private fun defaultBuiltInRoute(): ActiveRoute = ActiveRoute(
        audioSource = MediaRecorder.AudioSource.VOICE_RECOGNITION,
        fallbackSources = listOf(MediaRecorder.AudioSource.MIC),
        preferredInputDevice = null,
        communicationRouteActive = false,
        previousAudioMode = null,
        selectedKey = AudioInputSelector.PREF_BUILTIN,
        displayLabel = "Built-in mic",
        isExternalDevice = false,
    )

    private fun findMatchingInputDevice(
        am: AudioManager,
        chosen: AudioInputSelector.CandidateDevice,
    ): AudioDeviceInfo? {
        val inputs = runCatching { am.getDevices(AudioManager.GET_DEVICES_INPUTS) }.getOrNull().orEmpty()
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
        val out = ArrayList<AudioInputSelector.CandidateDevice>(8)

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

        // Also scan availableCommunicationDevices so connected Bluetooth SCO / LE Audio headsets
        // are discovered even before SCO is opened (required on Android 12–16 & HarmonyOS).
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
        AudioDeviceInfo.TYPE_BLE_HEADSET -> AudioInputSelector.DeviceKind.BLE_HEADSET
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> AudioInputSelector.DeviceKind.BLUETOOTH_SCO
        AudioDeviceInfo.TYPE_USB_HEADSET -> AudioInputSelector.DeviceKind.USB_HEADSET
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> AudioInputSelector.DeviceKind.WIRED_HEADSET
        AudioDeviceInfo.TYPE_USB_DEVICE -> if (dev.isSource) AudioInputSelector.DeviceKind.USB_MIC else null
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> AudioInputSelector.DeviceKind.BUILTIN_MIC
        else -> null
    }
}
