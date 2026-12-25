package page.sharath.aato.service

import android.content.Context
import android.util.Log
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import page.sharath.aato.core.EnergyVad
import page.sharath.aato.core.SpeechAudioUtil

/**
 * Neural Voice Activity Detector powered by bundled `assets/asr/silero_vad.onnx` via `sherpa-onnx`.
 *
 * Unlike amplitude/RMS heuristics, Silero VAD accurately separates human speech from room fans,
 * AC hum, background noise, and varying smartphone microphone gains so end-of-speech fires
 * reliably within `silenceDurationMs` (~350–480ms) on every device.
 *
 * Falls back transparently to [EnergyVad] only if native initialization fails.
 */
class NeuralSileroVad(
    context: Context,
    silenceDurationMs: Int = 480,
    minSpeechDurationMs: Int = 180,
    maxSpeechDurationSec: Float = 22f,
    threshold: Float = 0.45f,
    private val minSegmentRms: Float = 0.0f,
) {
    companion object {
        const val SAMPLE_RATE = 16_000
        const val WINDOW_SAMPLES = 512 // 32ms @ 16kHz (exact native Silero VAD window)
        private const val ASSET_PATH = "asr/silero_vad.onnx"
        private const val TAG = "AatoSileroVad"
    }

    data class StepResult(
        val isSpeech: Boolean,
        val startedSpeech: Boolean,
        val rmsNormalized: Float,
        val activeSpeechMs: Int,
        val completedSegments: List<FloatArray> = emptyList(),
    )

    private var sileroVad: Vad? = null
    private var fallbackVad: EnergyVad? = null

    private var wasSpeech = false
    private var activeSpeechMs = 0
    private val activeFloatChunks = ArrayList<FloatArray>(64)
    private var activeFloatCount = 0

    val isUsingNeuralSilero: Boolean
        get() = sileroVad != null

    init {
        val safeSilenceSec = (silenceDurationMs.coerceIn(250, 1800)) / 1000f
        val safeMinSpeechSec = (minSpeechDurationMs.coerceIn(100, 600)) / 1000f
        sileroVad = runCatching {
            val cfg = VadModelConfig(
                sileroVadModelConfig = SileroVadModelConfig(
                    model = ASSET_PATH,
                    threshold = threshold,
                    minSilenceDuration = safeSilenceSec,
                    minSpeechDuration = safeMinSpeechSec,
                    windowSize = WINDOW_SAMPLES,
                    maxSpeechDuration = maxSpeechDurationSec,
                ),
                sampleRate = SAMPLE_RATE,
                numThreads = 1,
                provider = "cpu",
                debug = false,
            )
            Vad(assetManager = context.applicationContext.assets, config = cfg)
        }.onSuccess {
            Log.i(TAG, "Initialized neural Silero VAD (threshold=$threshold, silence=${safeSilenceSec}s)")
        }.onFailure { err ->
            Log.w(TAG, "Failed to initialize Silero VAD; falling back to EnergyVad", err)
        }.getOrNull()

        if (sileroVad == null) {
            fallbackVad = EnergyVad(
                sampleRate = SAMPLE_RATE,
                preRollMs = 300,
                onsetMs = 60,
                silenceHangoverMs = silenceDurationMs,
                minSpeechMs = minSpeechDurationMs,
                maxUtteranceMs = (maxSpeechDurationSec * 1000f).toInt(),
            )
        }
    }

    /** Processes one 16kHz PCM16 frame (ideally 512 samples = 32ms) and emits any completed speech segments. */
    fun process(samples: ShortArray, count: Int = samples.size): StepResult {
        val safeCount = count.coerceIn(0, samples.size)
        if (safeCount == 0) {
            return StepResult(
                isSpeech = wasSpeech,
                startedSpeech = false,
                rmsNormalized = 0f,
                activeSpeechMs = activeSpeechMs,
            )
        }

        val rmsNorm = SpeechAudioUtil.computeNormalizedRms(samples, safeCount)
        val vad = sileroVad
        if (vad == null) {
            val fb = requireNotNull(fallbackVad)
            val res = fb.process(samples, safeCount)
            val segs = res.completedUtterancePcm?.let { pcm ->
                listOf(SpeechAudioUtil.pcm16LeToFloatArray(pcm))
            } ?: emptyList()
            wasSpeech = res.inUtterance
            activeSpeechMs = res.activeSpeechMs
            return StepResult(
                isSpeech = res.inUtterance,
                startedSpeech = res.startedSpeech,
                rmsNormalized = res.rmsNormalized,
                activeSpeechMs = res.activeSpeechMs,
                completedSegments = segs,
            )
        }

        val floats = FloatArray(safeCount) { i -> samples[i] / 32768f }
        vad.acceptWaveform(floats)

        val nowSpeech = vad.isSpeechDetected()
        val started = nowSpeech && !wasSpeech
        val frameMs = ((safeCount * 1000L) / SAMPLE_RATE).toInt().coerceAtLeast(1)

        if (nowSpeech) {
            if (started) {
                activeFloatChunks.clear()
                activeFloatCount = 0
                activeSpeechMs = 0
            }
            activeSpeechMs += frameMs
            if (activeFloatCount < SAMPLE_RATE * 15) {
                activeFloatChunks.add(floats)
                activeFloatCount += floats.size
            }
        } else if (wasSpeech) {
            // Silero holds a short silence hangover before popping the segment; keep buffer until segment emits
        }
        wasSpeech = nowSpeech

        val completed = drainCompletedSegments(vad)
        if (completed.isNotEmpty()) {
            activeFloatChunks.clear()
            activeFloatCount = 0
            activeSpeechMs = 0
        }

        return StepResult(
            isSpeech = nowSpeech,
            startedSpeech = started,
            rmsNormalized = rmsNorm,
            activeSpeechMs = activeSpeechMs,
            completedSegments = completed,
        )
    }

    /** Returns an interim snapshot of the active utterance for long-sentence live captions. */
    fun snapshotActiveSamples(): FloatArray? {
        if (sileroVad == null) {
            val pcm = fallbackVad?.snapshotActiveUtterance() ?: return null
            return SpeechAudioUtil.pcm16LeToFloatArray(pcm)
        }
        if (!wasSpeech || activeFloatCount < SAMPLE_RATE / 2) return null
        val out = FloatArray(activeFloatCount)
        var off = 0
        for (chunk in activeFloatChunks) {
            System.arraycopy(chunk, 0, out, off, chunk.size)
            off += chunk.size
        }
        return out
    }

    /** Flushes any in-progress utterance (e.g. when manually stopping single-utterance dictation). */
    fun flush(): List<FloatArray> {
        val vad = sileroVad
        if (vad == null) {
            val pcm = fallbackVad?.flush() ?: return emptyList()
            return listOf(SpeechAudioUtil.pcm16LeToFloatArray(pcm))
        }
        vad.flush()
        activeFloatChunks.clear()
        activeFloatCount = 0
        activeSpeechMs = 0
        wasSpeech = false
        return drainCompletedSegments(vad)
    }

    fun reset() {
        runCatching { sileroVad?.reset() }
        fallbackVad?.reset()
        activeFloatChunks.clear()
        activeFloatCount = 0
        activeSpeechMs = 0
        wasSpeech = false
    }

    fun release() {
        val v = sileroVad
        sileroVad = null
        runCatching { v?.release() }
        fallbackVad?.reset()
        fallbackVad = null
        activeFloatChunks.clear()
        activeFloatCount = 0
        activeSpeechMs = 0
        wasSpeech = false
    }

    private fun drainCompletedSegments(vad: Vad): List<FloatArray> {
        if (vad.empty()) return emptyList()
        val list = ArrayList<FloatArray>(2)
        while (!vad.empty()) {
            val seg = vad.front()
            vad.pop()
            if (seg.samples.isNotEmpty()) {
                if (minSegmentRms > 0f && computeFloatRms(seg.samples) < minSegmentRms) {
                    continue
                }
                list.add(seg.samples)
            }
        }
        return list
    }

    private fun computeFloatRms(samples: FloatArray): Float {
        if (samples.isEmpty()) return 0f
        var sumSq = 0.0
        for (s in samples) {
            val d = s.toDouble()
            sumSq += d * d
        }
        return kotlin.math.sqrt(sumSq / samples.size).toFloat()
    }
}
