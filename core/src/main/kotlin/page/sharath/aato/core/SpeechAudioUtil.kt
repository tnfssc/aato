package page.sharath.aato.core

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Pure-JVM audio encoding, resampling, RMS metering, adaptive Voice Activity Detection (VAD),
 * and ASR hallucination filtering. Zero Android imports so it runs in `<2s` under `:core:test`.
 */
object SpeechAudioUtil {
    const val DEFAULT_SAMPLE_RATE = 16_000
    const val OPENAI_REALTIME_SAMPLE_RATE = 24_000

    /** Converts signed 16-bit PCM shorts to little-endian PCM16 bytes. */
    fun shortArrayToPcm16Le(samples: ShortArray, count: Int = samples.size): ByteArray {
        val safeCount = count.coerceIn(0, samples.size)
        val out = ByteArray(safeCount * 2)
        for (i in 0 until safeCount) {
            val s = samples[i].toInt()
            out[i * 2] = (s and 0xFF).toByte()
            out[i * 2 + 1] = ((s ushr 8) and 0xFF).toByte()
        }
        return out
    }

    /** Converts little-endian PCM16 bytes to normalized float samples in `[-1f, 1f]` (for sherpa-onnx). */
    fun pcm16LeToFloatArray(pcm: ByteArray): FloatArray {
        val sampleCount = pcm.size / 2
        val out = FloatArray(sampleCount)
        for (i in 0 until sampleCount) {
            val lo = pcm[i * 2].toInt() and 0xFF
            val hi = pcm[i * 2 + 1].toInt()
            val sample = (hi shl 8) or lo
            out[i] = (sample / 32768.0f).coerceIn(-1.0f, 1.0f)
        }
        return out
    }

    /** Linear-interpolation resampler for mono PCM16 (e.g. 16 kHz -> 24 kHz for OpenAI Realtime). */
    fun resamplePcm16(
        samples: ShortArray,
        count: Int = samples.size,
        fromRate: Int,
        toRate: Int,
    ): ShortArray {
        val safeCount = count.coerceIn(0, samples.size)
        if (safeCount == 0 || fromRate <= 0 || toRate <= 0) return ShortArray(0)
        if (fromRate == toRate) return samples.copyOf(safeCount)
        val ratio = fromRate.toDouble() / toRate.toDouble()
        val outCount = ((safeCount.toDouble() * toRate.toDouble()) / fromRate.toDouble()).toInt().coerceAtLeast(1)
        val out = ShortArray(outCount)
        val lastIdx = safeCount - 1
        for (i in 0 until outCount) {
            val srcPos = i * ratio
            val idx0 = srcPos.toInt().coerceIn(0, lastIdx)
            val idx1 = min(idx0 + 1, lastIdx)
            val frac = srcPos - idx0
            val interpolated = samples[idx0] * (1.0 - frac) + samples[idx1] * frac
            out[i] = interpolated.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        return out
    }

    /** Wraps raw little-endian mono/stereo PCM16 bytes in a standard 44-byte RIFF/WAVE header. */
    fun pcm16ToWav(
        pcm: ByteArray,
        sampleRate: Int = DEFAULT_SAMPLE_RATE,
        channels: Int = 1,
    ): ByteArray {
        val bitsPerSample = 16
        val byteRate = sampleRate * channels * (bitsPerSample / 8)
        val blockAlign = channels * (bitsPerSample / 8)
        val dataSize = pcm.size
        val chunkSize = 36 + dataSize

        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray(Charsets.US_ASCII))
        header.putInt(chunkSize)
        header.put("WAVE".toByteArray(Charsets.US_ASCII))
        header.put("fmt ".toByteArray(Charsets.US_ASCII))
        header.putInt(16) // PCM fmt chunk size
        header.putShort(1) // AudioFormat = 1 (PCM)
        header.putShort(channels.toShort())
        header.putInt(sampleRate)
        header.putInt(byteRate)
        header.putShort(blockAlign.toShort())
        header.putShort(bitsPerSample.toShort())
        header.put("data".toByteArray(Charsets.US_ASCII))
        header.putInt(dataSize)

        val out = ByteArray(44 + dataSize)
        System.arraycopy(header.array(), 0, out, 0, 44)
        System.arraycopy(pcm, 0, out, 44, dataSize)
        return out
    }

    /** Generates a tiny silent WAV clip (e.g. for ASR connection verification). */
    fun silentWav(durationMs: Int = 400, sampleRate: Int = DEFAULT_SAMPLE_RATE): ByteArray {
        val samples = ((sampleRate.toLong() * durationMs) / 1000L).toInt().coerceAtLeast(160)
        return pcm16ToWav(ByteArray(samples * 2), sampleRate = sampleRate, channels = 1)
    }

    /** Computes raw RMS amplitude in PCM16 units (`0f..32768f`). */
    fun computeRms(samples: ShortArray, count: Int = samples.size): Float {
        val safeCount = count.coerceIn(0, samples.size)
        if (safeCount == 0) return 0f
        var sumSq = 0.0
        for (i in 0 until safeCount) {
            val v = samples[i].toDouble()
            sumSq += v * v
        }
        return sqrt(sumSq / safeCount.toDouble()).toFloat()
    }

    /** Maps PCM16 RMS smoothly to `[0f, 1f]` for live Skydive waveform visualization (calibrated for phone mics). */
    fun computeNormalizedRms(samples: ShortArray, count: Int = samples.size): Float {
        val rms = computeRms(samples, count)
        return ((rms - 40f) / 2600f).coerceIn(0f, 1f)
    }
}

/**
 * Adaptive energy-based Voice Activity Detector calibrated for Android phone microphones
 * with pre-roll ring buffer (zero clipped first syllables) and live partial snapshot extraction
 * so progressive captions can stream while the user is still speaking.
 */
class EnergyVad(
    private val sampleRate: Int = SpeechAudioUtil.DEFAULT_SAMPLE_RATE,
    preRollMs: Int = 300,
    private val onsetMs: Int = 60,
    private val silenceHangoverMs: Int = 480,
    private val minSpeechMs: Int = 200,
    private val maxUtteranceMs: Int = 28_000,
    initialNoiseFloorRms: Float = 65f,
) {
    data class FrameResult(
        val isSpeechFrame: Boolean,
        val inUtterance: Boolean,
        val rmsNormalized: Float,
        val startedSpeech: Boolean = false,
        val completedUtterancePcm: ByteArray? = null,
        val completedDurationMs: Int = 0,
        val activeSpeechMs: Int = 0,
    )

    private val preRollMaxBytes = ((sampleRate.toLong() * preRollMs) / 1000L).toInt() * 2
    private val preRollChunks = ArrayDeque<ByteArray>()
    private var preRollBytes = 0

    private val onsetBuffer = ByteArrayOutputStream()
    private val utteranceBuffer = ByteArrayOutputStream()

    private var noiseFloorRms = initialNoiseFloorRms.coerceIn(30f, 1600f)
    private var onsetAccumMs = 0
    private var inSpeech = false
    private var speechDurationMs = 0
    private var silenceDurationMs = 0
    private var totalUtteranceMs = 0

    fun reset() {
        preRollChunks.clear()
        preRollBytes = 0
        onsetBuffer.reset()
        utteranceBuffer.reset()
        onsetAccumMs = 0
        inSpeech = false
        speechDurationMs = 0
        silenceDurationMs = 0
        totalUtteranceMs = 0
    }

    /** Returns a snapshot of the currently buffered in-flight utterance for progressive live captions. */
    fun snapshotActiveUtterance(): ByteArray? {
        if (!inSpeech || speechDurationMs < minSpeechMs || utteranceBuffer.size() == 0) return null
        return utteranceBuffer.toByteArray()
    }

    /** Processes one PCM16 audio chunk and returns speech state + completed utterance when silence settles. */
    fun process(samples: ShortArray, count: Int = samples.size): FrameResult {
        val safeCount = count.coerceIn(0, samples.size)
        if (safeCount == 0) {
            return FrameResult(isSpeechFrame = false, inUtterance = inSpeech, rmsNormalized = 0f, activeSpeechMs = speechDurationMs)
        }
        val frameMs = ((safeCount * 1000L) / sampleRate).toInt().coerceAtLeast(1)
        val rms = SpeechAudioUtil.computeRms(samples, safeCount)
        val normRms = ((rms - 40f) / 2600f).coerceIn(0f, 1f)
        val pcmBytes = SpeechAudioUtil.shortArrayToPcm16Le(samples, safeCount)

        val enterThreshold = maxOf(noiseFloorRms * 2.1f, noiseFloorRms + 75f, 105f)
        val holdThreshold = maxOf(noiseFloorRms * 1.55f, noiseFloorRms + 45f, 70f)
        val isSpeechFrame = if (inSpeech) rms >= holdThreshold else rms >= enterThreshold

        if (!inSpeech) {
            if (isSpeechFrame) {
                onsetBuffer.write(pcmBytes)
                onsetAccumMs += frameMs
                if (onsetAccumMs >= onsetMs) {
                    inSpeech = true
                    utteranceBuffer.reset()
                    for (chunk in preRollChunks) {
                        utteranceBuffer.write(chunk)
                    }
                    utteranceBuffer.write(onsetBuffer.toByteArray())
                    onsetBuffer.reset()
                    preRollChunks.clear()
                    preRollBytes = 0
                    speechDurationMs = onsetAccumMs
                    totalUtteranceMs = onsetAccumMs
                    silenceDurationMs = 0
                    onsetAccumMs = 0
                    return FrameResult(
                        isSpeechFrame = true,
                        inUtterance = true,
                        rmsNormalized = normRms,
                        startedSpeech = true,
                        activeSpeechMs = speechDurationMs,
                    )
                }
                return FrameResult(isSpeechFrame = true, inUtterance = false, rmsNormalized = normRms)
            } else {
                // False click or quiet frame: fold onset back into pre-roll and adapt noise floor
                if (onsetBuffer.size() > 0) {
                    appendPreRoll(onsetBuffer.toByteArray())
                    onsetBuffer.reset()
                    onsetAccumMs = 0
                }
                appendPreRoll(pcmBytes)
                val clampedRms = rms.coerceIn(25f, 1600f)
                noiseFloorRms = (noiseFloorRms * 0.94f + clampedRms * 0.06f).coerceIn(30f, 1600f)
                return FrameResult(isSpeechFrame = false, inUtterance = false, rmsNormalized = normRms)
            }
        }

        // Currently inside an utterance
        utteranceBuffer.write(pcmBytes)
        totalUtteranceMs += frameMs
        if (isSpeechFrame) {
            speechDurationMs += frameMs
            silenceDurationMs = 0
        } else {
            silenceDurationMs += frameMs
        }

        val hitHangover = silenceDurationMs >= silenceHangoverMs
        val hitMaxLen = totalUtteranceMs >= maxUtteranceMs
        if (hitHangover || hitMaxLen) {
            val completed = if (speechDurationMs >= minSpeechMs) {
                utteranceBuffer.toByteArray()
            } else {
                null
            }
            val dur = totalUtteranceMs
            utteranceBuffer.reset()
            inSpeech = false
            speechDurationMs = 0
            silenceDurationMs = 0
            totalUtteranceMs = 0
            return FrameResult(
                isSpeechFrame = isSpeechFrame,
                inUtterance = false,
                rmsNormalized = normRms,
                completedUtterancePcm = completed,
                completedDurationMs = if (completed != null) dur else 0,
            )
        }

        return FrameResult(
            isSpeechFrame = isSpeechFrame,
            inUtterance = true,
            rmsNormalized = normRms,
            activeSpeechMs = speechDurationMs,
        )
    }

    /** Flushes any in-progress utterance (e.g. when the user taps Stop before silence hangover finishes). */
    fun flush(): ByteArray? {
        val result = if (inSpeech && speechDurationMs >= minSpeechMs && utteranceBuffer.size() > 0) {
            utteranceBuffer.toByteArray()
        } else {
            null
        }
        reset()
        return result
    }

    private fun appendPreRoll(chunk: ByteArray) {
        if (preRollMaxBytes <= 0) return
        preRollChunks.addLast(chunk)
        preRollBytes += chunk.size
        while (preRollBytes > preRollMaxBytes && preRollChunks.isNotEmpty()) {
            val removed = preRollChunks.removeFirst()
            preRollBytes -= removed.size
        }
    }
}

/**
 * Cleans ASR output and suppresses well-known Whisper/neural-ASR silence hallucinations so
 * continuous hands-free voice mode never sends phantom ambient noise to the agent.
 */
object UtteranceFilter {
    private val BRACKET_TAG_REGEX = Regex("""\[(?:BLANK_AUDIO|MUSIC|SILENCE|NOISE|INAUDIBLE|APPLAUSE|LAUGHTER)]""", RegexOption.IGNORE_CASE)
    private val PAREN_TAG_REGEX = Regex("""\((?:silence|music|inaudible|applause|laughter|sighs?|coughing|background noise)\)""", RegexOption.IGNORE_CASE)
    private val MULTI_SPACE_REGEX = Regex("""\s+""")

    private val HALLUCINATIONS = setOf(
        "thank you",
        "thank you.",
        "thank you!",
        "thank you very much",
        "thank you very much.",
        "thanks for watching",
        "thanks for watching.",
        "thanks for watching!",
        "thank you for watching",
        "thank you for watching.",
        "please subscribe",
        "like and subscribe",
        "you",
        "you.",
        "...",
        "..",
        ".",
        "bye",
        "bye.",
        "bye-bye",
        "bye-bye.",
        "uh",
        "uh.",
        "um",
        "um.",
        "hmm",
        "hmm.",
        "hm",
        "hm.",
        "mm",
        "mm.",
        "mm-hmm",
        "mm-hmm.",
        "mhm",
        "mhm.",
        "ah",
        "ah.",
        "eh",
        "eh.",
        "huh",
        "huh.",
        "shh",
        "shh.",
        "oof",
        "ugh",
        "subtitles by the amara.org community",
        "amara.org",
        "mbc",
        "♪",
        "♫",
    )

    private val QUICK_STOP_PHRASES = setOf(
        "stop aato",
        "aato stop",
        "stop auto",
        "auto stop",
        "cancel aato",
        "aato cancel",
        "halt aato",
        "abort aato",
    )

    private val RUNNING_QUICK_STOP_PHRASES = setOf(
        "stop",
        "cancel",
        "abort",
        "halt",
        "never mind",
        "nevermind",
        "hold on",
    )

    fun clean(raw: String): String {
        val stripped = raw
            .replace(BRACKET_TAG_REGEX, " ")
            .replace(PAREN_TAG_REGEX, " ")
            .replace(MULTI_SPACE_REGEX, " ")
            .trim()
        if (stripped.isEmpty()) return ""
        val normalized = stripped.lowercase(Locale.ROOT)
        val normalizedCore = normalized.trimEnd('.', '!', '?', ',', '…', ';', ':').trim()
        if (normalized in HALLUCINATIONS || normalizedCore in HALLUCINATIONS) return ""
        val alnumOnly = normalized.filter { it.isLetterOrDigit() }
        if (alnumOnly.isEmpty()) return ""
        // Drop single-letter non-numeric noise bursts (e.g., "a.", "i", "m") emitted by neural ASR on faint taps/breaths
        if (alnumOnly.length == 1 && !alnumOnly[0].isDigit()) return ""
        return stripped
    }

    fun isQuickStopCommand(cleanedText: String, agentRunning: Boolean = false): Boolean {
        val norm = cleanedText
            .lowercase(Locale.ROOT)
            .replace(Regex("""[^\p{L}\p{N}\s]"""), " ")
            .replace(MULTI_SPACE_REGEX, " ")
            .trim()
        if (norm in QUICK_STOP_PHRASES) return true
        return agentRunning && norm in RUNNING_QUICK_STOP_PHRASES
    }
}
