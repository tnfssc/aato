package page.sharath.aato.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class AsrCoreTest {
    @Test
    fun pcm16ToWavProducesValidRiffHeaderAndPayload() {
        val samples = ShortArray(160) { i -> (sin(2.0 * PI * i / 20.0) * 8000).toInt().toShort() }
        val pcm = SpeechAudioUtil.shortArrayToPcm16Le(samples)
        val wav = SpeechAudioUtil.pcm16ToWav(pcm, sampleRate = 16_000, channels = 1)

        assertEquals(44 + pcm.size, wav.size)
        assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(wav, 8, 4, Charsets.US_ASCII))
        assertEquals("fmt ", String(wav, 12, 4, Charsets.US_ASCII))
        assertEquals("data", String(wav, 36, 4, Charsets.US_ASCII))

        val floats = SpeechAudioUtil.pcm16LeToFloatArray(pcm)
        assertEquals(160, floats.size)
        assertTrue(floats.any { it > 0.2f })
        assertTrue(floats.any { it < -0.2f })
    }

    @Test
    fun resample16kTo24kPreservesDurationAndAmplitude() {
        val input = ShortArray(160) { i -> (sin(2.0 * PI * 440.0 * i / 16_000.0) * 10_000).toInt().toShort() }
        val output = SpeechAudioUtil.resamplePcm16(input, input.size, 16_000, 24_000)
        assertEquals(240, output.size)
        val inRms = SpeechAudioUtil.computeRms(input)
        val outRms = SpeechAudioUtil.computeRms(output)
        assertTrue("Expected RMS close to $inRms, got $outRms", kotlin.math.abs(inRms - outRms) < 800f)
    }

    @Test
    fun energyVadCapturesSpeechWithPreRollAndFinalizesAfterSilence() {
        val vad = EnergyVad(
            sampleRate = 16_000,
            preRollMs = 200,
            onsetMs = 60,
            silenceHangoverMs = 300,
            minSpeechMs = 160,
            initialNoiseFloorRms = 120f,
        )
        // 20ms frame = 320 samples at 16kHz
        val quietFrame = ShortArray(320) { 30 }
        val speechFrame = ShortArray(320) { i -> (sin(2.0 * PI * i / 16.0) * 6000).toInt().toShort() }

        // 15 frames (300ms) of quiet ambient noise
        repeat(15) {
            val res = vad.process(quietFrame)
            assertFalse(res.inUtterance)
            assertNull(res.completedUtterancePcm)
        }

        // 15 frames (300ms) of speech
        var startedSeen = false
        repeat(15) {
            val res = vad.process(speechFrame)
            if (res.startedSpeech) startedSeen = true
            assertNull(res.completedUtterancePcm)
        }
        assertTrue("Expected VAD to trigger speech start", startedSeen)

        // 16 frames (320ms) of silence -> triggers completion at 300ms hangover
        var completedPcm: ByteArray? = null
        repeat(16) {
            val res = vad.process(quietFrame)
            if (res.completedUtterancePcm != null) {
                completedPcm = res.completedUtterancePcm
            }
        }
        assertNotNull("Expected completed utterance after silence hangover", completedPcm)
        val utteranceBytes = requireNotNull(completedPcm)
        // Should include pre-roll + speech + hangover (> 300ms = > 9600 bytes)
        assertTrue("Expected pre-roll + utterance bytes > 12000, got ${utteranceBytes.size}", utteranceBytes.size > 12_000)
    }

    @Test
    fun energyVadIgnoresShortTransientClick() {
        val vad = EnergyVad(
            sampleRate = 16_000,
            onsetMs = 80,
            silenceHangoverMs = 200,
            minSpeechMs = 200,
            initialNoiseFloorRms = 120f,
        )
        val quiet = ShortArray(320) { 20 }
        val click = ShortArray(320) { 5000 }

        // 1 frame (20ms) loud click followed by silence -> should never emit utterance
        vad.process(click)
        repeat(15) {
            val res = vad.process(quiet)
            assertNull(res.completedUtterancePcm)
        }
    }

    @Test
    fun energyVadDetectsNormalConversationalSpeechAndExposesActiveSnapshot() {
        val vad = EnergyVad(sampleRate = 16_000, silenceHangoverMs = 480)
        // Conversational smartphone mic speech (~280 RMS) over quiet room (~25 RMS)
        val quiet = ShortArray(320) { 25 }
        val conversational = ShortArray(320) { i -> (sin(2.0 * PI * i / 16.0) * 380).toInt().toShort() }

        repeat(8) { vad.process(quiet) }
        assertNull(vad.snapshotActiveUtterance())

        var started = false
        var lastActiveSpeechMs = 0
        repeat(20) {
            val res = vad.process(conversational)
            if (res.startedSpeech) started = true
            lastActiveSpeechMs = res.activeSpeechMs
        }
        assertTrue("Conversational speech (~270 RMS) must trigger calibrated EnergyVad", started)
        assertTrue("Active speech duration should advance", lastActiveSpeechMs >= 300)
        val snapshot = vad.snapshotActiveUtterance()
        assertNotNull("Expected live interim snapshot while speaking", snapshot)
        assertTrue("Snapshot should contain captured audio", requireNotNull(snapshot).size > 8_000)
    }

    @Test
    fun utteranceFilterDropsHallucinationsButPreservesShortCommands() {
        assertEquals("", UtteranceFilter.clean("Thank you."))
        assertEquals("", UtteranceFilter.clean("  [BLANK_AUDIO]  "))
        assertEquals("", UtteranceFilter.clean("Thanks for watching!"))
        assertEquals("", UtteranceFilter.clean("..."))
        assertEquals("Stop", UtteranceFilter.clean("  Stop  "))
        assertEquals("Tap the second one", UtteranceFilter.clean("Tap the second one [MUSIC]"))
        assertTrue(UtteranceFilter.isQuickStopCommand("Stop Aato."))
        assertTrue(UtteranceFilter.isQuickStopCommand("aato stop!"))
        assertFalse(UtteranceFilter.isQuickStopCommand("Stop the music"))
    }

    @Test
    fun asrClientBuildsValidOpenAiRealtimeAndDeepgramConfigs() {
        val gaJson = JSONObject(
            AsrClient.buildOpenAiRealtimeSessionUpdateJson(
                model = "gpt-4o-mini-transcribe",
                language = "en-US",
                silenceMs = 550,
                legacyPreviewSchema = false,
            ),
        )
        assertEquals("session.update", gaJson.getString("type"))
        val session = gaJson.getJSONObject("session")
        assertEquals("transcription", session.getString("type"))
        val input = session.getJSONObject("audio").getJSONObject("input")
        assertEquals(24_000, input.getJSONObject("format").getInt("rate"))
        assertEquals("gpt-4o-mini-transcribe", input.getJSONObject("transcription").getString("model"))
        assertEquals("en", input.getJSONObject("transcription").getString("language"))
        assertEquals(550, input.getJSONObject("turn_detection").getInt("silence_duration_ms"))

        val dgUrl = AsrClient.buildDeepgramWsUrl("nova-3", "auto", 450)
        assertTrue(dgUrl.contains("model=nova-3"))
        assertTrue(dgUrl.contains("endpointing=450"))
        assertTrue(dgUrl.contains("language=multi"))
        assertTrue(dgUrl.contains("sample_rate=16000"))

        assertEquals(
            "https://my.asr.local/v1/audio/transcriptions",
            AsrClient.resolveBatchEndpoint(
                AsrClient.AsrConfig(engine = AsrClient.ENGINE_CUSTOM, customBaseUrl = "https://my.asr.local"),
            ),
        )
        assertEquals(
            "https://api.groq.com/openai/v1/audio/transcriptions",
            AsrClient.resolveBatchEndpoint(AsrClient.AsrConfig(engine = AsrClient.ENGINE_GROQ)),
        )
        assertEquals("Open Spotify", AsrClient.parseBatchResponseText("""{"text":"Open Spotify"}"""))
    }
}
