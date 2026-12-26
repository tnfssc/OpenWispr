package app.openwispr

import java.io.ByteArrayOutputStream
import java.util.Locale
import kotlin.math.sqrt

/** Pure-JVM audio conversion, RMS metering, fallback energy VAD, and artifact cleanup. */
object SpeechAudioUtil {
    const val DEFAULT_SAMPLE_RATE = 16_000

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

    /** Converts signed 16-bit PCM shorts to normalized float32 samples in [-1, 1] for sherpa-onnx. */
    fun shortsToFloatArray(samples: ShortArray, count: Int = samples.size): FloatArray {
        val safeCount = count.coerceIn(0, samples.size)
        return FloatArray(safeCount) { i -> (samples[i] / 32768.0f).coerceIn(-1.0f, 1.0f) }
    }

    /** Computes raw RMS amplitude in PCM16 units (0..32768). */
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

    /** Maps PCM16 RMS smoothly to [0, 1] calibrated for phone microphones. */
    fun computeNormalizedRms(samples: ShortArray, count: Int = samples.size): Float {
        val rms = computeRms(samples, count)
        return ((rms - 40f) / 2600f).coerceIn(0f, 1f)
    }
}

/**
 * Adaptive energy-based Voice Activity Detector calibrated for Android phone microphones.
 * Used as a transparent fallback if native Silero VAD initialization fails.
 */
class EnergyVad(
    private val sampleRate: Int = SpeechAudioUtil.DEFAULT_SAMPLE_RATE,
    private val onsetMs: Int = 60,
    private val silenceHangoverMs: Int = 320,
    initialNoiseFloorRms: Float = 65f,
) {
    private var noiseFloorRms = initialNoiseFloorRms.coerceIn(30f, 1600f)
    private var onsetAccumMs = 0
    private var inSpeech = false
    private var silenceDurationMs = 0

    fun reset() {
        onsetAccumMs = 0
        inSpeech = false
        silenceDurationMs = 0
    }

    fun isSpeech(samples: ShortArray, count: Int = samples.size): Boolean {
        val safeCount = count.coerceIn(0, samples.size)
        if (safeCount == 0) return inSpeech
        val frameMs = ((safeCount * 1000L) / sampleRate).toInt().coerceAtLeast(1)
        val rms = SpeechAudioUtil.computeRms(samples, safeCount)

        val enterThreshold = maxOf(noiseFloorRms * 2.1f, noiseFloorRms + 75f, 105f)
        val holdThreshold = maxOf(noiseFloorRms * 1.55f, noiseFloorRms + 45f, 70f)
        val isSpeechFrame = if (inSpeech) rms >= holdThreshold else rms >= enterThreshold

        if (!inSpeech) {
            if (isSpeechFrame) {
                onsetAccumMs += frameMs
                if (onsetAccumMs >= onsetMs) {
                    inSpeech = true
                    silenceDurationMs = 0
                    onsetAccumMs = 0
                }
            } else {
                onsetAccumMs = 0
                val clamped = rms.coerceIn(25f, 1600f)
                noiseFloorRms = (noiseFloorRms * 0.94f + clamped * 0.06f).coerceIn(30f, 1600f)
            }
            return inSpeech
        }

        if (isSpeechFrame) {
            silenceDurationMs = 0
        } else {
            silenceDurationMs += frameMs
            if (silenceDurationMs >= silenceHangoverMs) {
                inSpeech = false
                silenceDurationMs = 0
            }
        }
        return inSpeech
    }
}

/**
 * Strips non-speech ASR artifact tags and obvious subtitle hallucinations while preserving
 * legitimate short dictation phrases (such as "Thank you." or "Bye").
 */
object TranscriptFilter {
    private val BRACKET_TAG_REGEX = Regex(
        """\[(?:BLANK_AUDIO|MUSIC|SILENCE|NOISE|INAUDIBLE|APPLAUSE|LAUGHTER|BELL|BEEP|STATIC)]""",
        RegexOption.IGNORE_CASE,
    )
    private val PAREN_TAG_REGEX = Regex(
        """\((?:silence|music|inaudible|applause|laughter|sighs?|coughing|background noise|blank audio)\)""",
        RegexOption.IGNORE_CASE,
    )
    private val MULTI_SPACE_REGEX = Regex("""\s+""")

    private val ARTIFACT_HALLUCINATIONS = setOf(
        "thanks for watching",
        "thank you for watching",
        "please subscribe",
        "like and subscribe",
        "subtitles by the amara.org community",
        "amara.org",
        "mbc",
        "♪",
        "♫",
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
        if (normalized in ARTIFACT_HALLUCINATIONS || normalizedCore in ARTIFACT_HALLUCINATIONS) return ""
        val alnumOnly = normalized.filter { it.isLetterOrDigit() }
        if (alnumOnly.isEmpty()) return ""
        return stripped
    }
}
