package page.sharath.aato.service

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Manages on-demand downloading, integrity checks, and deletion of high-accuracy on-device
 * neural ASR models (NVIDIA Parakeet TDT 0.6B & Moonshine Base INT8) executed via `sherpa-onnx`.
 *
 * Models are stored privately under `filesDir/asr_models/<id>/` so the APK stays lean and users
 * only download the model they choose.
 */
class LocalAsrModelManager(context: Context) {
    enum class ModelArch {
        NEMO_TRANSDUCER,
        MOONSHINE,
    }

    data class LocalModelSpec(
        val id: String,
        val name: String,
        val subtitle: String,
        val sizeLabel: String,
        val approxBytes: Long,
        val arch: ModelArch,
        val baseUrl: String,
        val files: List<String>,
    )

    sealed class DownloadState {
        data object Idle : DownloadState()
        data class Downloading(
            val modelId: String,
            val fileIndex: Int,
            val totalFiles: Int,
            val fileName: String,
            val downloadedBytes: Long,
            val totalBytes: Long,
        ) : DownloadState() {
            val fraction: Float
                get() = if (totalBytes > 0L) (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
        }
        data class Error(val modelId: String, val message: String) : DownloadState()
    }

    companion object {
        const val MODEL_PARAKEET_V3 = "parakeet-tdt-0.6b-v3"
        const val MODEL_PARAKEET_V2 = "parakeet-tdt-0.6b-v2"
        const val MODEL_MOONSHINE_BASE = "moonshine-base-en"

        val CATALOG: List<LocalModelSpec> = listOf(
            LocalModelSpec(
                id = MODEL_PARAKEET_V3,
                name = "Parakeet TDT 0.6B v3",
                subtitle = "25 languages · SOTA accuracy · fast INT8",
                sizeLabel = "641 MB",
                approxBytes = 671_500_000L,
                arch = ModelArch.NEMO_TRANSDUCER,
                baseUrl = "https://huggingface.co/csukuangfj/sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8/resolve/main/",
                files = listOf("encoder.int8.onnx", "decoder.int8.onnx", "joiner.int8.onnx", "tokens.txt"),
            ),
            LocalModelSpec(
                id = MODEL_PARAKEET_V2,
                name = "Parakeet TDT 0.6B v2",
                subtitle = "English SOTA · ~1.6% WER · fast INT8",
                sizeLabel = "631 MB",
                approxBytes = 661_500_000L,
                arch = ModelArch.NEMO_TRANSDUCER,
                baseUrl = "https://huggingface.co/csukuangfj/sherpa-onnx-nemo-parakeet-tdt-0.6b-v2-int8/resolve/main/",
                files = listOf("encoder.int8.onnx", "decoder.int8.onnx", "joiner.int8.onnx", "tokens.txt"),
            ),
            LocalModelSpec(
                id = MODEL_MOONSHINE_BASE,
                name = "Moonshine Base EN",
                subtitle = "English · lighter footprint & ultra-fast",
                sizeLabel = "274 MB",
                approxBytes = 287_000_000L,
                arch = ModelArch.MOONSHINE,
                baseUrl = "https://huggingface.co/csukuangfj/sherpa-onnx-moonshine-base-en-int8/resolve/main/",
                files = listOf(
                    "preprocess.onnx",
                    "encode.int8.onnx",
                    "uncached_decode.int8.onnx",
                    "cached_decode.int8.onnx",
                    "tokens.txt",
                ),
            ),
        )

        fun specFor(modelId: String): LocalModelSpec =
            CATALOG.firstOrNull { it.id == modelId } ?: CATALOG.first()
    }

    private val rootDir = File(context.applicationContext.filesDir, "asr_models")
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val cancelRequested = AtomicBoolean(false)
    private val downloadingLock = Any()
    @Volatile
    private var activeThread: Thread? = null

    private val _downloadState = MutableStateFlow<DownloadState>(DownloadState.Idle)
    val downloadState: StateFlow<DownloadState> = _downloadState.asStateFlow()

    private val _catalogVersion = MutableStateFlow(0)
    val catalogVersion: StateFlow<Int> = _catalogVersion.asStateFlow()

    fun modelDir(modelId: String): File = File(rootDir, modelId)

    fun isInstalled(modelId: String): Boolean {
        val spec = specFor(modelId)
        val dir = modelDir(spec.id)
        return spec.files.all { name ->
            val f = File(dir, name)
            f.isFile && f.length() > 0L
        }
    }

    fun anyInstalledModelId(): String? =
        CATALOG.firstOrNull { isInstalled(it.id) }?.id

    fun installedSizeBytes(modelId: String): Long {
        val dir = modelDir(modelId)
        if (!dir.isDirectory) return 0L
        return dir.listFiles()?.sumOf { if (it.isFile) it.length() else 0L } ?: 0L
    }

    fun startDownload(modelId: String) {
        val spec = specFor(modelId)
        synchronized(downloadingLock) {
            if (_downloadState.value is DownloadState.Downloading) return
            cancelRequested.set(false)
            _downloadState.value = DownloadState.Downloading(
                modelId = spec.id,
                fileIndex = 0,
                totalFiles = spec.files.size,
                fileName = spec.files.first(),
                downloadedBytes = 0L,
                totalBytes = spec.approxBytes,
            )
            val t = Thread(
                {
                    runDownloadBlocking(spec)
                },
                "aato-asr-dl-${spec.id}",
            )
            activeThread = t
            t.start()
        }
    }

    fun cancelDownload() {
        cancelRequested.set(true)
        runCatching { activeThread?.interrupt() }
    }

    fun deleteModel(modelId: String, onBeforeDelete: () -> Unit = {}) {
        val cur = _downloadState.value
        if (cur is DownloadState.Downloading && cur.modelId == modelId) {
            cancelDownload()
        }
        onBeforeDelete()
        runCatching { modelDir(modelId).deleteRecursively() }
        if (_downloadState.value is DownloadState.Error) {
            _downloadState.value = DownloadState.Idle
        }
        _catalogVersion.value = _catalogVersion.value + 1
    }

    private fun runDownloadBlocking(spec: LocalModelSpec) {
        val dir = modelDir(spec.id)
        try {
            dir.mkdirs()
            var completedPrefixBytes = 0L
            for ((idx, fileName) in spec.files.withIndex()) {
                if (cancelRequested.get()) throw InterruptedException("Cancelled")
                val targetFile = File(dir, fileName)
                if (targetFile.isFile && targetFile.length() > 0L) {
                    completedPrefixBytes += targetFile.length()
                    continue
                }
                val partFile = File(dir, "$fileName.part")
                val req = Request.Builder()
                    .url(spec.baseUrl + fileName)
                    .header("User-Agent", "Aato/1.6")
                    .build()

                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        throw IOException("Download failed for $fileName (HTTP ${resp.code})")
                    }
                    val body = resp.body ?: throw IOException("Empty response for $fileName")
                    val contentLen = body.contentLength()
                    val estTotal = maxOf(spec.approxBytes, completedPrefixBytes + maxOf(0L, contentLen))
                    var fileBytes = 0L
                    var lastEmitMs = 0L
                    body.byteStream().use { input ->
                        FileOutputStream(partFile).use { output ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                if (cancelRequested.get()) throw InterruptedException("Cancelled")
                                val read = input.read(buf)
                                if (read < 0) break
                                output.write(buf, 0, read)
                                fileBytes += read
                                val now = System.currentTimeMillis()
                                if (now - lastEmitMs >= 120L) {
                                    lastEmitMs = now
                                    val totalDone = completedPrefixBytes + fileBytes
                                    _downloadState.value = DownloadState.Downloading(
                                        modelId = spec.id,
                                        fileIndex = idx + 1,
                                        totalFiles = spec.files.size,
                                        fileName = fileName,
                                        downloadedBytes = totalDone,
                                        totalBytes = maxOf(estTotal, totalDone),
                                    )
                                }
                            }
                            output.flush()
                        }
                    }
                    if (!partFile.renameTo(targetFile)) {
                        partFile.copyTo(targetFile, overwrite = true)
                        partFile.delete()
                    }
                    completedPrefixBytes += fileBytes
                }
            }
            _downloadState.value = DownloadState.Idle
            _catalogVersion.value = _catalogVersion.value + 1
            // Auto-activate and pre-warm the downloaded model immediately
            runCatching {
                val app = page.sharath.aato.AatoApp.instance
                app.prefs.asrEngine = page.sharath.aato.core.AsrClient.ENGINE_LOCAL_SHERPA
                app.prefs.asrLocalModelId = spec.id
                app.localAsrEngine.warmUpAsync(spec.id)
            }
        } catch (_: InterruptedException) {
            cleanupPartialFiles(dir)
            _downloadState.value = DownloadState.Idle
        } catch (t: Throwable) {
            cleanupPartialFiles(dir)
            _downloadState.value = DownloadState.Error(
                modelId = spec.id,
                message = t.message?.takeIf { it.isNotBlank() } ?: "Download failed",
            )
        } finally {
            synchronized(downloadingLock) {
                activeThread = null
            }
        }
    }

    private fun cleanupPartialFiles(dir: File) {
        runCatching {
            dir.listFiles()?.filter { it.name.endsWith(".part") }?.forEach { it.delete() }
        }
    }
}
