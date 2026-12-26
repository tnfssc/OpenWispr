package org.futo.voiceinput.shared

import java.io.Closeable

/**
 * Voice Activity Detector fed 16 kHz mono PCM16 frames during recording.
 *
 * Implementations distinguish human speech from ambient noise so [AudioRecognizer] knows both
 * whether the user spoke at all and when trailing silence should stop recording.
 */
interface SpeechDetector : Closeable {
    /** Feed [sampleCount] mono 16 kHz PCM16 samples and return whether speech is active. */
    fun accept(samples: ShortArray, sampleCount: Int): Boolean

    /** Clear buffered detector state, e.g. after the start chime finishes. */
    fun reset() = Unit
}
