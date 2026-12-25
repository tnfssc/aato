package page.sharath.aato.service

import android.util.Log
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineMoonshineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import page.sharath.aato.core.SpeechAudioUtil
import page.sharath.aato.core.UtteranceFilter
import java.io.File
import java.util.concurrent.Executors

/**
 * High-accuracy on-device neural ASR runtime backed by `sherpa-onnx` (NVIDIA Parakeet TDT 0.6B
 * INT8 or Moonshine Base INT8).
 *
 * Keeps the active [OfflineRecognizer] warm in memory on a dedicated serialized worker thread
 * so utterance decoding completes in ~150-350ms on modern ARM64 phones with zero network calls.
 */
class LocalSherpaAsrEngine(
    private val modelManager: LocalAsrModelManager,
) {
    private val lock = Any()
    private val warmExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "aato-sherpa-warm").apply { isDaemon = true }
    }

    @Volatile
    private var loadedModelId: String? = null
    private var recognizer: OfflineRecognizer? = null

    fun isModelLoaded(modelId: String): Boolean = synchronized(lock) {
        recognizer != null && loadedModelId == modelId
    }

    /** Pre-loads the neural model in the background so the first utterance has zero cold-start lag. */
    fun warmUpAsync(modelId: String, onComplete: ((Result<Unit>) -> Unit)? = null) {
        if (!modelManager.isInstalled(modelId)) {
            onComplete?.invoke(Result.failure(IllegalStateException("Model not installed: $modelId")))
            return
        }
        if (isModelLoaded(modelId)) {
            onComplete?.invoke(Result.success(Unit))
            return
        }
        warmExecutor.execute {
            val res = runCatching {
                ensureLoaded(modelId)
                Unit
            }.onFailure { Log.e("AatoLocalAsr", "Warm-up failed for $modelId", it) }
            onComplete?.invoke(res)
        }
    }

    /** Synchronously decodes normalized float32 [-1, 1] mono audio into cleaned transcript text. */
    fun transcribeFloatSamples(
        modelId: String,
        samples: FloatArray,
        sampleRate: Int = SpeechAudioUtil.DEFAULT_SAMPLE_RATE,
    ): Result<String> = runCatching {
        if (samples.isEmpty()) return@runCatching ""
        val rec = ensureLoaded(modelId)
        val t0 = System.currentTimeMillis()
        val rawText = synchronized(lock) {
            val stream = rec.createStream()
            try {
                stream.acceptWaveform(samples, sampleRate)
                rec.decode(stream)
                rec.getResult(stream).text
            } finally {
                runCatching { stream.release() }
            }
        }
        val elapsedMs = System.currentTimeMillis() - t0
        val audioMs = (samples.size * 1000L) / sampleRate.coerceAtLeast(1)
        Log.i("AatoLocalAsr", "Decoded ${audioMs}ms audio in ${elapsedMs}ms ($modelId) -> \"${rawText.take(80)}\"")
        UtteranceFilter.clean(rawText)
    }

    /** Synchronously decodes little-endian 16kHz mono PCM16 audio into cleaned transcript text. */
    fun transcribePcm16(
        modelId: String,
        pcm16: ByteArray,
        sampleRate: Int = SpeechAudioUtil.DEFAULT_SAMPLE_RATE,
    ): Result<String> {
        val floats = SpeechAudioUtil.pcm16LeToFloatArray(pcm16)
        return transcribeFloatSamples(modelId, floats, sampleRate)
    }

    fun unload() {
        synchronized(lock) {
            runCatching { recognizer?.release() }
            recognizer = null
            loadedModelId = null
        }
    }

    private fun ensureLoaded(modelId: String): OfflineRecognizer = synchronized(lock) {
        val existing = recognizer
        if (existing != null && loadedModelId == modelId) {
            return existing
        }
        runCatching { existing?.release() }
        recognizer = null
        loadedModelId = null

        val spec = LocalAsrModelManager.specFor(modelId)
        if (!modelManager.isInstalled(spec.id)) {
            throw IllegalStateException("Download ${spec.name} in Voice & ASR settings first.")
        }
        val dir = modelManager.modelDir(spec.id)
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)

        val modelConfig = when (spec.arch) {
            LocalAsrModelManager.ModelArch.NEMO_TRANSDUCER -> OfflineModelConfig(
                transducer = OfflineTransducerModelConfig(
                    encoder = File(dir, "encoder.int8.onnx").absolutePath,
                    decoder = File(dir, "decoder.int8.onnx").absolutePath,
                    joiner = File(dir, "joiner.int8.onnx").absolutePath,
                ),
                tokens = File(dir, "tokens.txt").absolutePath,
                modelType = "nemo_transducer",
                numThreads = threads,
                provider = "cpu",
                debug = false,
            )

            LocalAsrModelManager.ModelArch.MOONSHINE -> OfflineModelConfig(
                moonshine = OfflineMoonshineModelConfig(
                    preprocessor = File(dir, "preprocess.onnx").absolutePath,
                    encoder = File(dir, "encode.int8.onnx").absolutePath,
                    uncachedDecoder = File(dir, "uncached_decode.int8.onnx").absolutePath,
                    cachedDecoder = File(dir, "cached_decode.int8.onnx").absolutePath,
                ),
                tokens = File(dir, "tokens.txt").absolutePath,
                numThreads = threads,
                provider = "cpu",
                debug = false,
            )
        }

        val featureDim = when (spec.arch) {
            LocalAsrModelManager.ModelArch.NEMO_TRANSDUCER -> 128 // NVIDIA Parakeet TDT 0.6B v2 & v3 require 128 mel bins
            LocalAsrModelManager.ModelArch.MOONSHINE -> 80
        }
        val config = OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = 16_000, featureDim = featureDim),
            modelConfig = modelConfig,
            decodingMethod = "greedy_search",
        )

        val t0 = System.currentTimeMillis()
        val created = OfflineRecognizer(assetManager = null, config = config)
        Log.i("AatoLocalAsr", "Loaded ${spec.name} (${threads} threads) in ${System.currentTimeMillis() - t0}ms")
        recognizer = created
        loadedModelId = spec.id
        created
    }
}
