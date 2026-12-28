package app.openwispr

import android.content.Context
import android.util.Log
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import org.futo.voiceinput.shared.SpeechDetector

/**
 * Neural Voice Activity Detector powered by bundled `assets/asr/silero_vad.onnx` via `sherpa-onnx`.
 *
 * Separates human speech from fans, AC hum, traffic, and mic gain variance far more accurately than
 * WebRTC GMM or fixed RMS thresholds. Falls back transparently to [EnergyVad] if native init fails.
 */
class NeuralSileroVad(
    context: Context,
    threshold: Float = 0.45f,
    minSpeechDurationSec: Float = 0.12f,
    minSilenceDurationSec: Float = 0.25f,
) : SpeechDetector {
    companion object {
        const val SAMPLE_RATE = 16_000
        const val WINDOW_SAMPLES = 512 // 32 ms @ 16 kHz (native Silero VAD window)
        private const val ASSET_PATH = "asr/silero_vad.onnx"
        private const val TAG = "OpenWisprSileroVad"
    }

    private var sileroVad: Vad? = null
    private var fallbackVad: EnergyVad? = null

    val isUsingNeuralSilero: Boolean
        get() = sileroVad != null

    init {
        sileroVad = runCatching {
            val config = VadModelConfig(
                sileroVadModelConfig = SileroVadModelConfig(
                    model = ASSET_PATH,
                    threshold = threshold,
                    minSilenceDuration = minSilenceDurationSec,
                    minSpeechDuration = minSpeechDurationSec,
                    windowSize = WINDOW_SAMPLES,
                    maxSpeechDuration = 30f,
                ),
                sampleRate = SAMPLE_RATE,
                numThreads = 1,
                provider = "cpu",
                debug = false,
            )
            Vad(assetManager = context.applicationContext.assets, config = config)
        }.onSuccess {
            Log.i(TAG, "Initialized neural Silero VAD (threshold=$threshold)")
        }.onFailure { err ->
            Log.w(TAG, "Failed to initialize Silero VAD; falling back to EnergyVad", err)
        }.getOrNull()

        if (sileroVad == null) {
            fallbackVad = EnergyVad(sampleRate = SAMPLE_RATE)
        }
    }

    override fun accept(samples: ShortArray, sampleCount: Int): Boolean {
        val safeCount = sampleCount.coerceIn(0, samples.size)
        if (safeCount == 0) return false
        val vad = sileroVad
        if (vad == null) {
            return fallbackVad?.isSpeech(samples, safeCount) ?: false
        }
        return runCatching {
            val floats = SpeechAudioUtil.shortsToFloatArray(samples, safeCount)
            vad.acceptWaveform(floats)
            // Drain completed segments so Silero's internal queue never grows during long-form dictation.
            // Track if a short utterance both started and finished within this chunk.
            var hadCompletedSegment = false
            while (!vad.empty()) {
                vad.pop()
                hadCompletedSegment = true
            }
            hadCompletedSegment || vad.isSpeechDetected()
        }.getOrElse { err ->
            Log.w(TAG, "Silero VAD failed at runtime; switching to EnergyVad", err)
            sileroVad = null
            runCatching { vad.release() }
            val fallback = fallbackVad ?: EnergyVad(sampleRate = SAMPLE_RATE).also { fallbackVad = it }
            fallback.isSpeech(samples, safeCount)
        }
    }

    override fun reset() {
        runCatching { sileroVad?.reset() }
        fallbackVad?.reset()
    }

    override fun close() {
        val vad = sileroVad
        sileroVad = null
        runCatching { vad?.release() }
        fallbackVad?.reset()
        fallbackVad = null
    }
}
