package page.sharath.aato

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import page.sharath.aato.service.LocalAsrModelManager
import page.sharath.aato.service.LocalSherpaAsrEngine
import page.sharath.aato.service.NeuralSileroVad
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * End-to-end Android instrumentation test proving:
 * 1. Bundled neural Silero VAD (`assets/asr/silero_vad.onnx`) ignores RMS ~300 room noise
 *    and accurately segments consecutive spoken commands within ~480ms silence.
 * 2. On-device Moonshine Base EN (`LocalSherpaAsrEngine`) loads cleanly and transcribes
 *    real spoken commands ("Open Gmail", "Search for flight tickets") quickly and accurately.
 */
@RunWith(AndroidJUnit4::class)
class SileroMoonshineLiveTest {
    private val tag = "SileroMoonshineTest"

    private fun readWavPcm16(file: File): ShortArray {
        val bytes = file.readBytes()
        require(bytes.size > 44) { "Invalid WAV: ${file.absolutePath}" }
        // Locate "data" chunk cleanly in case ffmpeg added metadata chunks
        var pos = 12
        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4, Charsets.US_ASCII)
            val size = ByteBuffer.wrap(bytes, pos + 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
            if (id == "data") {
                val start = pos + 8
                val avail = minOf(size, bytes.size - start)
                val count = avail / 2
                val out = ShortArray(count)
                val bb = ByteBuffer.wrap(bytes, start, count * 2).order(ByteOrder.LITTLE_ENDIAN)
                for (i in 0 until count) out[i] = bb.short
                return out
            }
            pos += 8 + size + (size and 1)
        }
        error("WAV missing data chunk: ${file.absolutePath}")
    }

    @Test
    fun sileroVadSegmentsNoisyCommandsAndMoonshineDecodesAccurately() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val wavFile = File(ctx.filesDir, "test_noisy_two_commands.wav")
        assumeTrue("Push test_noisy_two_commands.wav into filesDir to run live audio test", wavFile.isFile)

        val pcm = readWavPcm16(wavFile)
        val vad = NeuralSileroVad(
            context = ctx,
            silenceDurationMs = 480,
            minSpeechDurationMs = 180,
            maxSpeechDurationSec = 22f,
            threshold = 0.45f,
        )
        try {
            assertTrue("Expected real bundled neural Silero VAD (not fallback EnergyVad)", vad.isUsingNeuralSilero)

            // First 1.0s (16,000 samples) is pure RMS ~300 ambient noise — must NEVER trigger speech!
            val segments = mutableListOf<FloatArray>()
            val frame = ShortArray(NeuralSileroVad.WINDOW_SAMPLES)
            var idx = 0
            var falseTriggersDuringNoise = 0
            while (idx < pcm.size) {
                val n = minOf(frame.size, pcm.size - idx)
                System.arraycopy(pcm, idx, frame, 0, n)
                val res = vad.process(frame, n)
                if (idx < 14_000 && res.isSpeech) {
                    falseTriggersDuringNoise++
                }
                if (res.completedSegments.isNotEmpty()) {
                    segments.addAll(res.completedSegments)
                }
                idx += n
            }

            Log.i(tag, "Silero VAD finished stream: falseNoiseFrames=$falseTriggersDuringNoise, segments=${segments.size}")
            assertEquals("Ambient room noise (RMS ~300) must not latch Silero VAD", 0, falseTriggersDuringNoise)
            assertEquals("Expected exactly 2 segmented commands without needing flush", 2, segments.size)

            for ((i, seg) in segments.withIndex()) {
                val ms = seg.size * 1000 / 16_000
                Log.i(tag, "Segment #$i duration=${ms}ms (${seg.size} samples)")
                assertTrue("Segment #$i should be concise speech (<4000ms), got ${ms}ms", ms in 300..4000)
            }

            // Now decode both segments with Moonshine Base EN if installed in app's filesDir!
            val manager = LocalAsrModelManager(ctx)
            assumeTrue(
                "Push Moonshine Base EN files into filesDir/asr_models/moonshine-base-en to verify live decode",
                manager.isInstalled(LocalAsrModelManager.MODEL_MOONSHINE_BASE),
            )
            val engine = LocalSherpaAsrEngine(manager)
            try {
                val t0 = System.currentTimeMillis()
                val r1 = engine.transcribeFloatSamples(LocalAsrModelManager.MODEL_MOONSHINE_BASE, segments[0])
                val ms1 = System.currentTimeMillis() - t0
                val t1 = System.currentTimeMillis()
                val r2 = engine.transcribeFloatSamples(LocalAsrModelManager.MODEL_MOONSHINE_BASE, segments[1])
                val ms2 = System.currentTimeMillis() - t1

                assertTrue("Moonshine decode #1 failed: ${r1.exceptionOrNull()}", r1.isSuccess)
                assertTrue("Moonshine decode #2 failed: ${r2.exceptionOrNull()}", r2.isSuccess)

                val text1 = r1.getOrThrow()
                val text2 = r2.getOrThrow()
                Log.i(tag, "Moonshine #1 (${ms1}ms, cold load included): \"$text1\"")
                Log.i(tag, "Moonshine #2 (${ms2}ms, warm): \"$text2\"")

                assertFalse("Decode #1 must not be blank", text1.isBlank())
                assertFalse("Decode #2 must not be blank", text2.isBlank())
                assertTrue("Expected 'open' in \"$text1\"", text1.contains("open", ignoreCase = true))
                assertTrue("Expected 'gmail' in \"$text1\"", text1.contains("gmail", ignoreCase = true))
                assertTrue("Expected 'search' in \"$text2\"", text2.contains("search", ignoreCase = true))
                assertTrue("Expected 'tickets' in \"$text2\"", text2.contains("tickets", ignoreCase = true))
            } finally {
                engine.unload()
            }
        } finally {
            vad.release()
        }
    }

    @Test
    fun renderLiveSkydiveBarWithMarkdownAnswerCard() {
        var svc = page.sharath.aato.service.AatoAccessibilityService.instance
        val deadline = System.currentTimeMillis() + 6_000L
        while (svc == null && System.currentTimeMillis() < deadline) {
            Thread.sleep(200L)
            svc = page.sharath.aato.service.AatoAccessibilityService.instance
        }
        assumeTrue("AatoAccessibilityService must be enabled for overlay UI test", svc != null)
        val overlay = requireNotNull(svc).overlay
        val chatId = AatoApp.instance.chats.activeChatId.value
        overlay.openSkydiveBar(startVoice = true, focusInlineType = false)
        Thread.sleep(700L)
        overlay.onRunDone(
            chatId = chatId,
            title = "Today's Schedule",
            body = """
                ## 3 events coming up
                - **10:00 AM** — Design Sync (`Meet`)
                - **2:30 PM** — Emirates check-in (`EK 204`)
                - **6:30 PM** — Dinner with Maya at **Osteria**
            """.trimIndent(),
        )
        Thread.sleep(3_500L)
        assertTrue("Expected Skydive Bar + Answer Card overlay attached", overlay.isAnyOverlayAttached())
    }
}
