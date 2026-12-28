package app.openwispr

import android.content.Context
import android.util.Log
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineMoonshineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

fun interface LocalSpeechTranscriber {
    fun transcribe(modelId: String, samples: ShortArray, sampleCount: Int, sampleRateHz: Int): String
}

/**
 * On-device neural ASR engine backed by `sherpa-onnx` (NVIDIA Parakeet TDT 0.6B INT8 and
 * Moonshine Base EN INT8).
 *
 * Keeps the active [OfflineRecognizer] resident in memory so dictation decoding runs in
 * ~150-350 ms on modern ARM64 phones with zero network calls.
 */
class LocalSherpaAsrEngine(
    private val modelManager: LocalAsrModelManager,
) : LocalSpeechTranscriber {
    private val lock = Any()
    private val activeTranscriptions = AtomicInteger(0)
    private val warmExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "openwispr-sherpa-warm").apply { isDaemon = true }
    }

    @Volatile
    private var loadedModelId: String? = null
    private var recognizer: OfflineRecognizer? = null

    private val _warmModelId = MutableStateFlow<String?>(null)
    val warmModelId: StateFlow<String?> = _warmModelId.asStateFlow()

    fun isModelLoaded(modelId: String): Boolean = synchronized(lock) {
        recognizer != null && loadedModelId == modelId
    }

    /** Pre-loads the neural model in the background so the first dictation has zero cold-start lag. */
    fun warmUpAsync(modelId: String, onComplete: ((Result<Unit>) -> Unit)? = null) {
        if (!modelManager.isInstalled(modelId)) {
            onComplete?.invoke(Result.failure(LocalAsrException("Model not installed: $modelId")))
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
            }.onFailure { Log.e(TAG, "Warm-up failed for $modelId", it) }
            onComplete?.invoke(res)
        }
    }

    override fun transcribe(
        modelId: String,
        samples: ShortArray,
        sampleCount: Int,
        sampleRateHz: Int,
    ): String {
        val safeCount = sampleCount.coerceIn(0, samples.size)
        if (safeCount == 0) return ""
        val floats = SpeechAudioUtil.shortsToFloatArray(samples, safeCount)
        return transcribeFloatSamples(modelId, floats, sampleRateHz)
    }

    fun transcribeFloatSamples(
        modelId: String,
        samples: FloatArray,
        sampleRateHz: Int = SpeechAudioUtil.DEFAULT_SAMPLE_RATE,
    ): String {
        if (samples.isEmpty()) return ""
        activeTranscriptions.incrementAndGet()
        return try {
            val rec = ensureLoaded(modelId)
            val t0 = System.currentTimeMillis()
            val rawText = try {
                synchronized(lock) {
                    val stream = rec.createStream()
                    try {
                        stream.acceptWaveform(samples, sampleRateHz)
                        rec.decode(stream)
                        rec.getResult(stream).text
                    } finally {
                        runCatching { stream.release() }
                    }
                }
            } catch (error: OutOfMemoryError) {
                unload()
                throw LocalAsrException(
                    "Not enough memory to run on-device transcription. Close other apps or switch to a smaller model, then retry.",
                    error,
                )
            } catch (error: Throwable) {
                throw LocalAsrException("On-device transcription failed: ${error.message ?: "runtime error"}", error)
            }
            val elapsedMs = System.currentTimeMillis() - t0
            val audioMs = (samples.size * 1000L) / sampleRateHz.coerceAtLeast(1)
            Log.i(TAG, "Decoded ${audioMs}ms audio in ${elapsedMs}ms ($modelId)")
            TranscriptFilter.clean(rawText)
        } finally {
            activeTranscriptions.decrementAndGet()
        }
    }

    /**
     * Releases native ONNX weights on a background thread when the OS signals severe memory
     * pressure and no dictation is currently transcribing. Next dictation reloads seamlessly.
     */
    fun unloadIfIdle() {
        if (activeTranscriptions.get() > 0 || loadedModelId == null) return
        warmExecutor.execute {
            if (activeTranscriptions.get() == 0) {
                Log.i(TAG, "Unloading local ASR model ($loadedModelId) under memory pressure")
                unload()
            }
        }
    }

    fun unload(onlyIfModelId: String? = null) {
        synchronized(lock) {
            if (onlyIfModelId != null && loadedModelId != onlyIfModelId) return
            runCatching { recognizer?.release() }
            recognizer = null
            loadedModelId = null
            _warmModelId.value = null
        }
    }

    private fun ensureLoaded(modelId: String): OfflineRecognizer = synchronized(lock) {
        val spec = LocalAsrModelManager.specFor(modelId)
        val existing = recognizer
        if (existing != null && loadedModelId == spec.id) {
            return existing
        }
        runCatching { existing?.release() }
        recognizer = null
        loadedModelId = null
        _warmModelId.value = null

        if (!modelManager.isInstalled(spec.id)) {
            throw LocalAsrException("Download ${spec.name} in Speech provider settings first.")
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
        val created = try {
            OfflineRecognizer(assetManager = null, config = config)
        } catch (oom: OutOfMemoryError) {
            Log.w(TAG, "OOM loading ${spec.name}; running GC and retrying once", oom)
            System.gc()
            try {
                OfflineRecognizer(assetManager = null, config = config)
            } catch (retryError: Throwable) {
                throw LocalAsrException(
                    "Not enough memory to load ${spec.name}. Close other apps or switch to Moonshine Base, then retry.",
                    retryError,
                )
            }
        } catch (error: Throwable) {
            throw LocalAsrException("Could not load ${spec.name}: ${error.message ?: "model load error"}", error)
        }
        Log.i(TAG, "Loaded ${spec.name} ($threads threads) in ${System.currentTimeMillis() - t0}ms")
        recognizer = created
        loadedModelId = spec.id
        _warmModelId.value = spec.id
        created
    }

    private companion object {
        const val TAG = "OpenWisprLocalAsr"
    }
}

/** Process-wide holder so keyboard, floating mic, setup, and recovery share one warm local model. */
class LocalSpeechRuntime private constructor(context: Context) {
    val models: LocalAsrModelManager
    val engine: LocalSherpaAsrEngine

    init {
        lateinit var localEngine: LocalSherpaAsrEngine
        models = LocalAsrModelManager(context) { downloadedModelId ->
            localEngine.warmUpAsync(downloadedModelId)
        }
        localEngine = LocalSherpaAsrEngine(models)
        engine = localEngine
    }

    companion object {
        @Volatile
        private var instance: LocalSpeechRuntime? = null

        fun get(context: Context): LocalSpeechRuntime =
            instance ?: synchronized(this) {
                instance ?: LocalSpeechRuntime(context.applicationContext).also { instance = it }
            }
    }
}
