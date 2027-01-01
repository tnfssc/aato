package page.sharath.aato.core

import java.util.Locale

/**
 * Pure-JVM microphone routing & priority selector modeled after best-in-class Android 12+ OSS
 * voice/communication apps (FUTO Voice Input, Signal, Telegram, Android Telecom):
 *
 * Priority in `auto` mode:
 *   1. `BLE_HEADSET`   (Bluetooth LE Audio — wideband, low latency, requires communication route)
 *   2. `BLUETOOTH_SCO` (Classic Bluetooth HFP/SCO earbuds/headset, requires communication route)
 *   3. `USB_HEADSET`   (USB-C headset with mic — direct `setPreferredDevice`, no call-mode switch)
 *   4. `WIRED_HEADSET` (3.5mm headset with mic — direct `setPreferredDevice`, no call-mode switch)
 *   5. `USB_MIC`       (External USB microphone — direct `setPreferredDevice`, no call-mode switch)
 *   6. `BUILTIN_MIC`   (Device primary built-in mic — default HAL `VOICE_RECOGNITION` path)
 */
object AudioInputSelector {
    const val PREF_AUTO = "auto"
    const val PREF_BUILTIN = "builtin"

    enum class DeviceKind(
        val autoPriority: Int,
        val needsCommunicationRoute: Boolean,
        val shortTypeLabel: String,
    ) {
        BLE_HEADSET(100, true, "LE Audio"),
        BLUETOOTH_SCO(90, true, "Bluetooth"),
        USB_HEADSET(80, false, "USB Headset"),
        WIRED_HEADSET(75, false, "Wired Headset"),
        USB_MIC(70, false, "USB Mic"),
        BUILTIN_MIC(10, false, "Built-in mic"),
    }

    data class CandidateDevice(
        val inputDeviceId: Int?,
        val commDeviceId: Int?,
        val kind: DeviceKind,
        val productName: String,
        val address: String = "",
        val isBackFacingBuiltIn: Boolean = false,
    ) {
        val stableKey: String
            get() {
                if (kind == DeviceKind.BUILTIN_MIC) return PREF_BUILTIN
                val idPart = address.trim().ifBlank { productName.trim() }
                    .lowercase(Locale.ROOT)
                    .replace(Regex("[^a-z0-9:_-]+"), "_")
                return "${kind.name.lowercase(Locale.ROOT)}:$idPart"
            }

        val displayLabel: String
            get() {
                if (kind == DeviceKind.BUILTIN_MIC) return "Built-in mic"
                val cleanName = productName.trim()
                if (cleanName.isEmpty()) return kind.shortTypeLabel
                val lower = cleanName.lowercase(Locale.ROOT)
                // Avoid generic Android model names on wired headsets or redundant suffixes
                if (kind == DeviceKind.WIRED_HEADSET && lower.startsWith("android")) {
                    return kind.shortTypeLabel
                }
                return cleanName
            }
    }

    data class Selection(
        val device: CandidateDevice?,
        val forcePreferredDevice: Boolean,
        val useCommunicationRoute: Boolean,
        val displayLabel: String,
    )

    /**
     * Merges raw input devices and communication devices into a deduplicated, user-presentable
     * list sorted from highest to lowest priority (at most one `BUILTIN_MIC` entry).
     */
    fun normalizeCandidates(raw: List<CandidateDevice>): List<CandidateDevice> {
        if (raw.isEmpty()) return emptyList()

        val externals = LinkedHashMap<String, CandidateDevice>()
        var bestBuiltIn: CandidateDevice? = null

        for (c in raw) {
            if (c.kind == DeviceKind.BUILTIN_MIC) {
                val cur = bestBuiltIn
                if (cur == null || (cur.isBackFacingBuiltIn && !c.isBackFacingBuiltIn)) {
                    bestBuiltIn = c
                }
                continue
            }
            val key = c.stableKey
            val prev = externals[key]
            if (prev == null) {
                externals[key] = c
            } else {
                // Merge inputDeviceId & commDeviceId from GET_DEVICES_INPUTS and availableCommunicationDevices
                externals[key] = prev.copy(
                    inputDeviceId = prev.inputDeviceId ?: c.inputDeviceId,
                    commDeviceId = prev.commDeviceId ?: c.commDeviceId,
                    productName = prev.productName.ifBlank { c.productName },
                    address = prev.address.ifBlank { c.address },
                )
            }
        }

        val result = ArrayList<CandidateDevice>(externals.size + 1)
        result.addAll(
            externals.values.sortedWith(
                compareByDescending<CandidateDevice> { it.kind.autoPriority }
                    .thenBy { it.displayLabel.lowercase(Locale.ROOT) },
            ),
        )
        if (bestBuiltIn != null) {
            result.add(bestBuiltIn)
        }
        return result
    }

    /**
     * Selects the active microphone routing target based on [preference] (`auto`, `builtin`, or
     * a device's [CandidateDevice.stableKey]) and currently connected [candidates].
     */
    fun select(
        rawCandidates: List<CandidateDevice>,
        preference: String = PREF_AUTO,
    ): Selection {
        val candidates = normalizeCandidates(rawCandidates)
        if (candidates.isEmpty()) {
            return Selection(
                device = null,
                forcePreferredDevice = false,
                useCommunicationRoute = false,
                displayLabel = "Built-in mic",
            )
        }

        val pref = preference.trim().ifBlank { PREF_AUTO }
        val hasExternal = candidates.any { it.kind != DeviceKind.BUILTIN_MIC }
        val builtIn = candidates.firstOrNull { it.kind == DeviceKind.BUILTIN_MIC }

        if (pref == PREF_BUILTIN) {
            return Selection(
                device = builtIn,
                // Explicitly pin AudioRecord to built-in mic when external headsets are connected
                forcePreferredDevice = builtIn != null && hasExternal,
                useCommunicationRoute = false,
                displayLabel = "Built-in mic",
            )
        }

        val chosen = if (pref != PREF_AUTO) {
            candidates.firstOrNull { it.stableKey.equals(pref, ignoreCase = true) }
                ?: pickAutoBest(candidates)
        } else {
            pickAutoBest(candidates)
        }

        if (chosen == null) {
            return Selection(
                device = null,
                forcePreferredDevice = false,
                useCommunicationRoute = false,
                displayLabel = "Built-in mic",
            )
        }

        val isExternal = chosen.kind != DeviceKind.BUILTIN_MIC
        val needsComm = chosen.kind.needsCommunicationRoute && chosen.commDeviceId != null
        return Selection(
            device = chosen,
            forcePreferredDevice = isExternal,
            useCommunicationRoute = needsComm,
            displayLabel = chosen.displayLabel,
        )
    }

    private fun pickAutoBest(candidates: List<CandidateDevice>): CandidateDevice? {
        // For Bluetooth devices, only auto-select if a communication endpoint or input endpoint exists
        return candidates.firstOrNull { c ->
            if (c.kind.needsCommunicationRoute) {
                c.commDeviceId != null || c.inputDeviceId != null
            } else {
                c.inputDeviceId != null
            }
        } ?: candidates.firstOrNull()
    }
}
