package app.openwispr

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Manages on-demand downloading, verification, and deletion of on-device neural ASR models
 * (NVIDIA Parakeet TDT 0.6B INT8 and Moonshine Base EN INT8) executed via `sherpa-onnx`.
 *
 * Models are stored in `noBackupFilesDir/asr_models/<id>/` so the APK stays lean and Android
 * Auto Backup never attempts to upload hundreds of megabytes of weights.
 */
class LocalAsrModelManager(
    private val rootDir: File,
    private val connectionFactory: (String) -> HttpURLConnection = {
        URL(it).openConnection() as HttpURLConnection
    },
    private val onDownloadCompleted: ((String) -> Unit)? = null,
) {
    constructor(
        context: Context,
        onDownloadCompleted: ((String) -> Unit)? = null,
    ) : this(
        rootDir = File(context.applicationContext.noBackupFilesDir, "asr_models"),
        onDownloadCompleted = onDownloadCompleted,
    )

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

        private const val MAX_REDIRECTS = 6
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 60_000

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

    private val cancelRequested = AtomicBoolean(false)
    private val downloadingLock = Any()
    @Volatile
    private var activeThread: Thread? = null
    @Volatile
    private var activeConnection: HttpURLConnection? = null

    private val _downloadState = MutableStateFlow<DownloadState>(DownloadState.Idle)
    val downloadState: StateFlow<DownloadState> = _downloadState.asStateFlow()

    private val _catalogVersion = MutableStateFlow(0)
    val catalogVersion: StateFlow<Int> = _catalogVersion.asStateFlow()

    fun modelDir(modelId: String): File = File(rootDir, modelId)

    fun isInstalled(modelId: String): Boolean {
        val spec = specFor(modelId)
        val dir = modelDir(spec.id)
        return spec.files.all { name ->
            val file = File(dir, name)
            file.isFile && file.length() > 0L
        }
    }

    fun anyInstalledModelId(): String? =
        CATALOG.firstOrNull { isInstalled(it.id) }?.id

    fun installedSizeBytes(modelId: String): Long {
        val dir = modelDir(modelId)
        if (!dir.isDirectory) return 0L
        return dir.listFiles()?.sumOf { if (it.isFile) it.length() else 0L } ?: 0L
    }

    fun startDownload(modelId: String, onCompleted: ((String) -> Unit)? = null) {
        val spec = specFor(modelId)
        synchronized(downloadingLock) {
            if (_downloadState.value is DownloadState.Downloading) return
            cancelRequested.set(false)
            _downloadState.value = DownloadState.Downloading(
                modelId = spec.id,
                fileIndex = 1,
                totalFiles = spec.files.size,
                fileName = spec.files.first(),
                downloadedBytes = 0L,
                totalBytes = spec.approxBytes,
            )
            val thread = Thread(
                { runDownloadBlocking(spec, onCompleted) },
                "openwispr-asr-dl-${spec.id}",
            )
            activeThread = thread
            thread.start()
        }
    }

    fun cancelDownload() {
        cancelRequested.set(true)
        runCatching { activeConnection?.disconnect() }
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

    private fun runDownloadBlocking(spec: LocalModelSpec, onCompleted: ((String) -> Unit)?) {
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
                val conn = openFollowingRedirects(spec.baseUrl + fileName)
                activeConnection = conn
                try {
                    val status = conn.responseCode
                    if (status !in 200..299) {
                        throw IOException("Download failed for $fileName (HTTP $status)")
                    }
                    val contentLen = conn.contentLengthLong
                    val estTotal = maxOf(spec.approxBytes, completedPrefixBytes + maxOf(0L, contentLen))
                    var fileBytes = 0L
                    var lastEmitMs = 0L
                    conn.inputStream.use { input ->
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
                } finally {
                    activeConnection = null
                    conn.disconnect()
                }
            }
            _downloadState.value = DownloadState.Idle
            _catalogVersion.value = _catalogVersion.value + 1
            onDownloadCompleted?.invoke(spec.id)
            onCompleted?.invoke(spec.id)
        } catch (_: InterruptedException) {
            cleanupPartialFiles(dir)
            _downloadState.value = DownloadState.Idle
        } catch (t: Throwable) {
            cleanupPartialFiles(dir)
            if (cancelRequested.get()) {
                _downloadState.value = DownloadState.Idle
            } else {
                _downloadState.value = DownloadState.Error(
                    modelId = spec.id,
                    message = t.message?.takeIf { it.isNotBlank() } ?: "Download failed",
                )
            }
        } finally {
            synchronized(downloadingLock) {
                activeThread = null
                activeConnection = null
            }
        }
    }

    private fun openFollowingRedirects(initialUrl: String): HttpURLConnection {
        var currentUrl = initialUrl
        for (hop in 0..MAX_REDIRECTS) {
            if (cancelRequested.get()) throw InterruptedException("Cancelled")
            val parsed = URL(currentUrl)
            if (!parsed.protocol.equals("https", ignoreCase = true)) {
                throw IOException("Refusing non-HTTPS model URL")
            }
            val conn = connectionFactory(currentUrl).apply {
                requestMethod = "GET"
                instanceFollowRedirects = false
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                setRequestProperty("User-Agent", "OpenWispr-Android/1.0")
            }
            val code = conn.responseCode
            if (code in setOf(301, 302, 303, 307, 308)) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank()) {
                    throw IOException("Redirect without Location header (HTTP $code)")
                }
                currentUrl = URL(parsed, location).toString()
                continue
            }
            return conn
        }
        throw IOException("Too many redirects while downloading model")
    }

    private fun cleanupPartialFiles(dir: File) {
        runCatching {
            dir.listFiles()?.filter { it.name.endsWith(".part") }?.forEach { it.delete() }
        }
    }
}
