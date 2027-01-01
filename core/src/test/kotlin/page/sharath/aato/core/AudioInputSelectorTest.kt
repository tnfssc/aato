package page.sharath.aato.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioInputSelectorTest {

    private val builtInBottom = AudioInputSelector.CandidateDevice(
        inputDeviceId = 1,
        commDeviceId = null,
        kind = AudioInputSelector.DeviceKind.BUILTIN_MIC,
        productName = "Phone",
        address = "bottom",
        isBackFacingBuiltIn = false,
    )

    private val builtInBack = AudioInputSelector.CandidateDevice(
        inputDeviceId = 2,
        commDeviceId = null,
        kind = AudioInputSelector.DeviceKind.BUILTIN_MIC,
        productName = "Phone",
        address = "back",
        isBackFacingBuiltIn = true,
    )

    private val btScoInput = AudioInputSelector.CandidateDevice(
        inputDeviceId = 10,
        commDeviceId = null,
        kind = AudioInputSelector.DeviceKind.BLUETOOTH_SCO,
        productName = "FreeBuds Pro 3",
        address = "AA:BB:CC:DD:EE:FF",
    )

    private val btScoComm = AudioInputSelector.CandidateDevice(
        inputDeviceId = null,
        commDeviceId = 11,
        kind = AudioInputSelector.DeviceKind.BLUETOOTH_SCO,
        productName = "FreeBuds Pro 3",
        address = "AA:BB:CC:DD:EE:FF",
    )

    private val bleHeadset = AudioInputSelector.CandidateDevice(
        inputDeviceId = 20,
        commDeviceId = 21,
        kind = AudioInputSelector.DeviceKind.BLE_HEADSET,
        productName = "Pixel Buds Pro 2",
        address = "11:22:33:44:55:66",
    )

    private val wiredHeadset = AudioInputSelector.CandidateDevice(
        inputDeviceId = 30,
        commDeviceId = null,
        kind = AudioInputSelector.DeviceKind.WIRED_HEADSET,
        productName = "Wired Headset",
    )

    private val usbMic = AudioInputSelector.CandidateDevice(
        inputDeviceId = 40,
        commDeviceId = null,
        kind = AudioInputSelector.DeviceKind.USB_MIC,
        productName = "Shure MV7",
    )

    @Test
    fun autoPrefersBluetoothScoAndMergesInputWithCommEndpoint() {
        val sel = AudioInputSelector.select(
            rawCandidates = listOf(builtInBack, builtInBottom, btScoInput, btScoComm),
            preference = AudioInputSelector.PREF_AUTO,
        )
        val dev = sel.device!!
        assertEquals(AudioInputSelector.DeviceKind.BLUETOOTH_SCO, dev.kind)
        assertEquals(10, dev.inputDeviceId)
        assertEquals(11, dev.commDeviceId)
        assertTrue(sel.useCommunicationRoute)
        assertTrue(sel.forcePreferredDevice)
        assertEquals("FreeBuds Pro 3", sel.displayLabel)
    }

    @Test
    fun autoPrefersBleAudioOverClassicScoAndWired() {
        val sel = AudioInputSelector.select(
            rawCandidates = listOf(builtInBottom, wiredHeadset, btScoComm, bleHeadset),
            preference = AudioInputSelector.PREF_AUTO,
        )
        assertEquals(AudioInputSelector.DeviceKind.BLE_HEADSET, sel.device!!.kind)
        assertTrue(sel.useCommunicationRoute)
        assertEquals("Pixel Buds Pro 2", sel.displayLabel)
    }

    @Test
    fun wiredAndUsbMicsDoNotForceCallModeCommunicationRoute() {
        val selWired = AudioInputSelector.select(
            rawCandidates = listOf(builtInBottom, wiredHeadset),
            preference = AudioInputSelector.PREF_AUTO,
        )
        assertEquals(AudioInputSelector.DeviceKind.WIRED_HEADSET, selWired.device!!.kind)
        assertFalse(selWired.useCommunicationRoute)
        assertTrue(selWired.forcePreferredDevice)

        val selUsb = AudioInputSelector.select(
            rawCandidates = listOf(builtInBottom, usbMic),
            preference = AudioInputSelector.PREF_AUTO,
        )
        assertEquals(AudioInputSelector.DeviceKind.USB_MIC, selUsb.device!!.kind)
        assertFalse(selUsb.useCommunicationRoute)
        assertTrue(selUsb.forcePreferredDevice)
        assertEquals("Shure MV7", selUsb.displayLabel)
    }

    @Test
    fun builtinOnlyDoesNotForcePreferredDeviceOrCallMode() {
        val sel = AudioInputSelector.select(
            rawCandidates = listOf(builtInBack, builtInBottom),
            preference = AudioInputSelector.PREF_AUTO,
        )
        assertEquals(1, sel.device!!.inputDeviceId) // chose bottom mic over back mic
        assertFalse(sel.forcePreferredDevice)
        assertFalse(sel.useCommunicationRoute)
    }

    @Test
    fun explicitBuiltinPreferenceOverridesConnectedBluetoothHeadset() {
        val sel = AudioInputSelector.select(
            rawCandidates = listOf(builtInBack, builtInBottom, btScoInput, btScoComm),
            preference = AudioInputSelector.PREF_BUILTIN,
        )
        val dev = sel.device!!
        assertEquals(AudioInputSelector.DeviceKind.BUILTIN_MIC, dev.kind)
        assertEquals(1, dev.inputDeviceId)
        assertTrue(sel.forcePreferredDevice)
        assertFalse(sel.useCommunicationRoute)
    }

    @Test
    fun explicitExternalDeviceFallsBackToAutoWhenDisconnected() {
        val selConnected = AudioInputSelector.select(
            rawCandidates = listOf(builtInBottom, btScoComm, usbMic),
            preference = usbMic.stableKey,
        )
        assertEquals(AudioInputSelector.DeviceKind.USB_MIC, selConnected.device!!.kind)
        assertFalse(selConnected.useCommunicationRoute)

        val selDisconnected = AudioInputSelector.select(
            rawCandidates = listOf(builtInBottom, btScoComm),
            preference = usbMic.stableKey,
        )
        assertEquals(AudioInputSelector.DeviceKind.BLUETOOTH_SCO, selDisconnected.device!!.kind)
        assertTrue(selDisconnected.useCommunicationRoute)
    }
}
