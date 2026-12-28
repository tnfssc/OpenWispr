package org.futo.inputmethod.latin.openwispr

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import app.openwispr.FailedSpeechStore
import app.openwispr.LocalSpeechRuntime
import app.openwispr.NeuralSileroVad
import app.openwispr.OpenWisprConfig
import app.openwispr.OpenWisprTranscriptionBackend
import app.openwispr.RecoverableSpeechBackend
import kotlinx.coroutines.CoroutineScope
import org.futo.inputmethod.latin.uix.AUDIO_FOCUS
import org.futo.inputmethod.latin.uix.CAN_EXPAND_SPACE
import org.futo.inputmethod.latin.uix.PREFER_BLUETOOTH
import org.futo.inputmethod.latin.uix.SettingsKey
import org.futo.inputmethod.latin.uix.getSetting
import org.futo.voiceinput.shared.AudioPreview
import org.futo.voiceinput.shared.AudioRecognizer
import org.futo.voiceinput.shared.AudioRecognizerSettings
import org.futo.voiceinput.shared.RecordingSettings
import org.futo.voiceinput.shared.types.AudioRecognizerListener

/** Silence before recording stops on its own; 0 keeps recording until the user taps stop. */
val VAD_SILENCE_TIMEOUT_MS = SettingsKey(
    key = intPreferencesKey("vad_silence_timeout_ms"),
    default = 5000
)

/**
 * Whether the floating mic bubble shows. Separate from the accessibility service being enabled,
 * which only Android settings can change, so the keyboard toolbar can switch the bubble quickly.
 */
val FLOATING_MIC_BUBBLE = SettingsKey(
    key = booleanPreferencesKey("floating_mic_bubble"),
    default = true
)

/** Auto-hide the floating bubble in banking, UPI, wallet, and authenticator apps. */
val FLOATING_MIC_HIDE_IN_BANKING_APPS = SettingsKey(
    key = booleanPreferencesKey("floating_mic_hide_in_banking_apps"),
    default = true
)

/**
 * A recognizer that records with the user's voice settings and transcribes through the configured
 * provider (on-device sherpa-onnx or remote). Audio that fails to transcribe is kept in
 * [failedSpeech]; [onFailure] gets the reason.
 */
fun openWisprRecognizer(
    context: Context,
    scope: CoroutineScope,
    listener: AudioRecognizerListener,
    config: OpenWisprConfig,
    failedSpeech: FailedSpeechStore,
    livePreview: AudioPreview? = null,
    deferAudioFocus: Boolean = false,
    onFailure: (String) -> Unit,
) = AudioRecognizer(
    context = context,
    lifecycleScope = scope,
    listener = listener,
    settings = AudioRecognizerSettings(
        transcriptionBackend = RecoverableSpeechBackend(
            OpenWisprTranscriptionBackend(
                config = config,
                localTranscriber = LocalSpeechRuntime.get(context).engine,
            ),
            failedSpeech,
            onFailure,
        ),
        recordingConfiguration = RecordingSettings(
            preferBluetoothMic = context.getSetting(PREFER_BLUETOOTH),
            requestAudioFocus = context.getSetting(AUDIO_FOCUS),
            canExpandSpace = context.getSetting(CAN_EXPAND_SPACE),
            silenceTimeoutMs = context.getSetting(VAD_SILENCE_TIMEOUT_MS),
            deferAudioFocus = deferAudioFocus,
        ),
        livePreview = livePreview,
        speechDetectorFactory = { NeuralSileroVad(context) },
        onRecordingError = onFailure,
    ),
)
