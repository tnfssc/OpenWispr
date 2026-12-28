package org.futo.voiceinput.shared

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.SensorPrivacyManager
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.MicrophoneDirection
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import com.konovalov.vad.Vad
import com.konovalov.vad.config.FrameSize
import com.konovalov.vad.config.Mode
import com.konovalov.vad.config.Model
import com.konovalov.vad.config.SampleRate
import com.konovalov.vad.models.VadModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.futo.voiceinput.shared.types.AudioRecognizerListener
import org.futo.voiceinput.shared.types.MagnitudeState
import org.futo.voiceinput.shared.ui.MicrophoneDeviceState
import java.nio.ShortBuffer
import kotlin.math.min

private fun getRecordingDeviceKind(type: Int): String {
    return when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "BUILTIN"
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> "BUILTIN"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "BLUETOOTH_SCO"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "BLUETOOTH_A2DP"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "WIRED_HEADSET"
        AudioDeviceInfo.TYPE_HDMI -> "HDMI"
        AudioDeviceInfo.TYPE_TELEPHONY -> "TELEPHONY"
        AudioDeviceInfo.TYPE_DOCK -> "DOCK"
        AudioDeviceInfo.TYPE_USB_ACCESSORY -> "USB_ACCESSORY"
        AudioDeviceInfo.TYPE_USB_DEVICE -> "USB_DEVICE"
        AudioDeviceInfo.TYPE_USB_HEADSET -> "USB_HEADSET"
        AudioDeviceInfo.TYPE_FM_TUNER -> "FM_TUNER"
        AudioDeviceInfo.TYPE_TV_TUNER -> "TV_TUNER"
        AudioDeviceInfo.TYPE_LINE_ANALOG -> "LINE_ANALOG"
        AudioDeviceInfo.TYPE_LINE_DIGITAL -> "LINE_DIGITAL"
        AudioDeviceInfo.TYPE_IP -> "IP"
        AudioDeviceInfo.TYPE_BUS -> "BUS"
        AudioDeviceInfo.TYPE_REMOTE_SUBMIX -> "REMOTE_SUBMIX"
        AudioDeviceInfo.TYPE_BLE_HEADSET -> "BLE_HEADSET"
        AudioDeviceInfo.TYPE_HDMI_ARC -> "HDMI_ARC"
        AudioDeviceInfo.TYPE_HDMI_EARC -> "HDMI_EARC"
        AudioDeviceInfo.TYPE_DOCK_ANALOG -> "DOCK_ANALOG"
        else -> "unknown@${type}"
    }
}

data class RecordingSettings(
    val preferBluetoothMic: Boolean,
    val requestAudioFocus: Boolean,
    val canExpandSpace: Boolean,
    /** Stop after this much silence once speech was heard; 0 disables auto-stop. */
    val silenceTimeoutMs: Int,
    /**
     * Wait to pause media until [AudioRecognizer.acquireAudioFocus] is called. Used by the
     * floating mic so touching the bubble to drag or long-press does not interrupt playback.
     */
    val deferAudioFocus: Boolean = false,
)

data class AudioRecognizerSettings(
    val transcriptionBackend: AudioTranscriptionBackend,
    val recordingConfiguration: RecordingSettings,
    val livePreview: AudioPreview? = null,
    val speechDetectorFactory: (() -> SpeechDetector)? = null,
    val onRecordingError: ((String) -> Unit)? = null,
)

class AudioRecognizer(
    private val context: Context,
    private val lifecycleScope: CoroutineScope,
    private val listener: AudioRecognizerListener,
    private val settings: AudioRecognizerSettings
) {
    private var isRecording = false
    private var recorder: AudioRecord? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null

    private val canExpandSpace = settings.recordingConfiguration.canExpandSpace
    private val useVAD = settings.recordingConfiguration.silenceTimeoutMs > 0
    // Each VAD frame is 480 samples, 30 ms at 16 kHz.
    private val silenceFramesBeforeStop = settings.recordingConfiguration.silenceTimeoutMs / 30

    private var pcmSamples: ShortBuffer = ShortBuffer.allocate(SAMPLE_RATE_HZ * 30)
    private var recorderJob: Job? = null
    private var modelJob: Job? = null
    private var speechDetected = false

    private val recordingAudioFocus = RecordingAudioFocus.create(context)
    @Volatile private var focusDeferred = settings.recordingConfiguration.deferAudioFocus

    private var communicationDevice = "unknown"
    private var communicationDeviceSet = false

    /**
     * Loud audio before this sample may be the start sound and does not count as talking. The
     * default assumes the sound plays as recording starts; see [startSoundPlayed].
     */
    @Volatile private var startSoundEndsAt = START_SOUND_SAMPLES

    private fun focusAudio() {
        if (!settings.recordingConfiguration.requestAudioFocus) return
        recordingAudioFocus.acquire()
    }

    private fun unfocusAudio() {
        recordingAudioFocus.release()
    }

    /**
     * Pauses active media when recording was started with [RecordingSettings.deferAudioFocus].
     * Safe to call more than once.
     */
    fun acquireAudioFocus() {
        focusDeferred = false
        if (isRecording) {
            focusAudio()
        }
    }

    private fun isBluetoothAvailable(): Boolean {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                val devices = audioManager.availableCommunicationDevices

                return devices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                } != null
            }
        } catch(_: Exception) {}

        return false
    }

    private fun setCommunicationDevice(preferBluetoothMic: Boolean): Pair<Boolean, String> {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                val devices = audioManager.availableCommunicationDevices
                val tgtDevice =
                    devices.firstOrNull { preferBluetoothMic && it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO } ?:
                    devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC } ?:
                    devices.firstOrNull { it.type != AudioDeviceInfo.TYPE_BLUETOOTH_SCO  } ?:
                    devices.first()

                if (!audioManager.setCommunicationDevice(tgtDevice)) {
                    audioManager.clearCommunicationDevice()
                    return Pair(false, "")
                } else {
                    communicationDeviceSet = true
                    return Pair(tgtDevice.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO, tgtDevice.productName.toString())
                }
            }
        } catch(_: Exception) {}
        return Pair(false, "")
    }

    private fun clearCommunicationDevice() {
        // Clearing when we set nothing would also drop a device another app (a call) chose.
        if (!communicationDeviceSet) return
        communicationDeviceSet = false
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            audioManager.clearCommunicationDevice()
        }
    }

    private fun releaseAudioEffects() {
        runCatching { echoCanceler?.release() }
        echoCanceler = null
        runCatching { noiseSuppressor?.release() }
        noiseSuppressor = null
    }

    fun reset() {
        settings.livePreview?.close()
        val activeRecorder = recorder
        recorder = null
        runCatching { activeRecorder?.stop() }
        recorderJob?.cancel()

        releaseAudioEffects()
        runCatching { activeRecorder?.release() }

        modelJob?.cancel()
        isRecording = false
        focusDeferred = settings.recordingConfiguration.deferAudioFocus

        settings.transcriptionBackend.cancel()
        speechDetected = false

        unfocusAudio()

        clearCommunicationDevice()
    }

    val isRecordingActive: Boolean
        get() = isRecording

    val isRunning: Boolean
        get() = isRecording || recorderJob?.isActive == true || modelJob?.isActive == true

    fun finish() {
        if(!isRecording) return
        onFinishRecording()
    }

    /**
     * The caller played the start sound now, or never will ([played] false). The mic may open
     * before the sound (on touch-down), and speech before a sound that never plays must count.
     */
    fun startSoundPlayed(played: Boolean = true) {
        startSoundEndsAt = if (played) pcmSamples.position() + START_SOUND_SAMPLES else 0
    }

    fun cancel() {
        reset()
        listener.cancelled()
    }

    fun openPermissionSettings() {
        val packageName = context.packageName
        val micPermissionRequester = Intent()
        micPermissionRequester.setClassName(context, "org.futo.inputmethod.latin.MicPermissionActivity")
        micPermissionRequester.setFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        )
        context.startActivity(micPermissionRequester)

        cancel()
    }

    fun start() {
        listener.loading()

        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermission()
        } else {
            startRecording()
        }
    }

    private fun requestPermission() {
        listener.needPermission { wasGranted ->
            if(wasGranted) {
                startRecording()
            }
        }
    }


    @Throws(SecurityException::class, IllegalStateException::class)
    private fun createAudioRecorder(): AudioRecord {
        fun open(source: Int): AudioRecord? {
            val candidate = runCatching {
                AudioRecord(
                    source,
                    SAMPLE_RATE_HZ,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    SAMPLE_RATE_HZ * 2 * 5,
                )
            }.getOrNull() ?: return null
            return if (candidate.state == AudioRecord.STATE_INITIALIZED) {
                candidate
            } else {
                runCatching { candidate.release() }
                null
            }
        }

        val recorder = open(MediaRecorder.AudioSource.VOICE_RECOGNITION)
            ?: open(MediaRecorder.AudioSource.MIC)
            ?: throw IllegalStateException("Microphone could not be initialized.")

        this.recorder = recorder

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                recorder.setPreferredMicrophoneDirection(MicrophoneDirection.MIC_DIRECTION_TOWARDS_USER)
            }
        }

        releaseAudioEffects()
        echoCanceler = runCatching {
            if (AcousticEchoCanceler.isAvailable()) {
                AcousticEchoCanceler.create(recorder.audioSessionId)?.apply { enabled = true }
            } else {
                null
            }
        }.getOrNull()
        noiseSuppressor = runCatching {
            if (NoiseSuppressor.isAvailable()) {
                NoiseSuppressor.create(recorder.audioSessionId)?.apply { enabled = true }
            } else {
                null
            }
        }.getOrNull()

        return recorder
    }

    private fun expandSpaceIfAllowed(): Boolean {
        if(canExpandSpace) {
            // Allocate an extra 30 seconds
            val newSampleBuffer = ShortBuffer.allocate(pcmSamples.capacity() + SAMPLE_RATE_HZ * 30)
            newSampleBuffer.put(pcmSamples.array(), 0, pcmSamples.position())
            pcmSamples = newSampleBuffer
            return true
        }
        return false
    }

    private suspend fun recordingJob(
        recorder: AudioRecord,
        vad: VadModel?,
        speechDetector: SpeechDetector?,
    ) {
        var hasTalked = false
        var anyNoiseAtAll = false

        val canMicBeBlocked = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (context.getSystemService(SensorPrivacyManager::class.java) as SensorPrivacyManager).supportsSensorToggle(
                SensorPrivacyManager.Sensors.MICROPHONE
            )
        } else {
            false
        }
        var isMicBlocked = false

        val vadSampleBuffer = ShortBuffer.allocate(480)
        var numConsecutiveNonSpeech = 0
        var numConsecutiveSpeech = 0
        var detectorNonSpeechMs = 0
        var lastResetStartSoundEndsAt = -1

        // Meter syllables every 20 ms; 100 ms chunks lose consonants and short pauses.
        val samples = ShortArray(SAMPLE_RATE_HZ / 50)
        var activeRecorder = recorder
        var reopenedAfterError = false

        while (isRecording) {
            yield()
            val nRead = activeRecorder.read(samples, 0, samples.size, AudioRecord.READ_BLOCKING)
            if (nRead <= 0) {
                if (!isRecording) break
                Log.w("AudioRecognizer", "AudioRecord.read returned $nRead (captured=${pcmSamples.position()})")
                // AudioFlinger can return ERROR_DEAD_OBJECT after device sleep or audio server restart.
                // Retry once on the built-in mic before giving up if nothing was captured yet.
                if (!reopenedAfterError && pcmSamples.position() == 0) {
                    reopenedAfterError = true
                    runCatching { activeRecorder.stop() }
                    releaseAudioEffects()
                    runCatching { activeRecorder.release() }
                    clearCommunicationDevice()
                    val recovered = runCatching {
                        createAudioRecorder().also { candidate ->
                            candidate.startRecording()
                            if (candidate.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                                runCatching { candidate.release() }
                                error("AudioRecord did not enter RECORDSTATE_RECORDING")
                            }
                        }
                    }.getOrNull()
                    if (recovered != null) {
                        activeRecorder = recovered
                        this.recorder = recovered
                        continue
                    }
                }
                if (hasTalked && pcmSamples.position() > 0) {
                    withContext(Dispatchers.Main) {
                        if (isRecording) finish()
                    }
                } else {
                    withContext(Dispatchers.Main) {
                        if (isRecording) {
                            reset()
                            settings.onRecordingError?.invoke(
                                "Microphone stopped unexpectedly. Close any app using the mic and try again."
                            )
                            listener.modelLoadingFailed()
                        }
                    }
                }
                return
            }
            yield()

            val isRunningOutOfSpace =
                (pcmSamples.remaining() < samples.size) && !expandSpaceIfAllowed()

            val hasNotTalkedRecently = hasTalked && useVAD && if (speechDetector != null) {
                detectorNonSpeechMs >= settings.recordingConfiguration.silenceTimeoutMs
            } else {
                numConsecutiveNonSpeech > silenceFramesBeforeStop
            }
            if (isRunningOutOfSpace || hasNotTalkedRecently) {
                yield()
                withContext(Dispatchers.Main) {
                    finish()
                }
                return
            }

            // Run VAD
            var detectorSpeech = false
            if (speechDetector != null) {
                val currentSoundEnd = startSoundEndsAt
                val willPassStartSound = (pcmSamples.position() + nRead) > currentSoundEnd
                if (willPassStartSound && currentSoundEnd > 0 && lastResetStartSoundEndsAt != currentSoundEnd) {
                    speechDetector.reset()
                    lastResetStartSoundEndsAt = currentSoundEnd
                }
                detectorSpeech = speechDetector.accept(samples, nRead)
            } else if (useVAD && vad != null) {
                var remainingSamples = nRead
                var offset = 0
                while (remainingSamples > 0) {
                    if (!vadSampleBuffer.hasRemaining()) {
                        val isSpeech = vad.isSpeech(vadSampleBuffer.array())
                        vadSampleBuffer.clear()
                        vadSampleBuffer.rewind()

                        if (!isSpeech) {
                            numConsecutiveNonSpeech++
                            numConsecutiveSpeech = 0
                        } else {
                            numConsecutiveNonSpeech = 0
                            numConsecutiveSpeech++
                        }
                    }

                    val samplesToRead = min(min(remainingSamples, 480), vadSampleBuffer.remaining())
                    for (i in 0 until samplesToRead) {
                        vadSampleBuffer.put(
                            samples[offset]
                        )
                        offset += 1
                        remainingSamples -= 1
                    }
                }
            }

            pcmSamples.put(samples, 0, nRead)
            settings.livePreview?.accept(samples, nRead)

            // Don't set hasTalked if the start sound may still be playing, otherwise on some
            // devices the rms just explodes and `hasTalked` is always true
            val startSoundPassed = (pcmSamples.position() > startSoundEndsAt)
            if (!startSoundPassed) {
                numConsecutiveSpeech = 0
                numConsecutiveNonSpeech = 0
                detectorNonSpeechMs = 0
            }

            val rms = pcmRms(samples, nRead)

            if (speechDetector != null) {
                val chunkMs = ((nRead * 1000L) / SAMPLE_RATE_HZ).toInt().coerceAtLeast(1)
                if (startSoundPassed) {
                    if (detectorSpeech) {
                        hasTalked = true
                        speechDetected = true
                        detectorNonSpeechMs = 0
                    } else if (hasTalked) {
                        detectorNonSpeechMs += chunkMs
                    }
                }
            } else if (startSoundPassed && ((rms > 0.01) || (numConsecutiveSpeech > 8))) {
                hasTalked = true
                speechDetected = true
            }

            if (rms > 0.0001) {
                anyNoiseAtAll = true
                isMicBlocked = false
            }

            // Check if mic is blocked
            val blockCheckTimePassed = (pcmSamples.position() > 2 * SAMPLE_RATE_HZ) // two seconds
            if (!anyNoiseAtAll && canMicBeBlocked && blockCheckTimePassed) {
                isMicBlocked = true
            }

            val magnitude = speechLevel(rms)

            val state = if (hasTalked) {
                MagnitudeState.TALKING
            } else if (isMicBlocked) {
                MagnitudeState.MIC_MAY_BE_BLOCKED
            } else {
                MagnitudeState.NOT_TALKED_YET
            }

            yield()
            withContext(Dispatchers.Main) {
                listener.updateMagnitude(magnitude, state)
            }

            // Skip ahead as much as possible, in case we are behind (taking more than
            // 100ms to process 100ms)
            while (true) {
                yield()
                val nRead2 = activeRecorder.read(
                    samples, 0, samples.size, AudioRecord.READ_NON_BLOCKING
                )
                if (nRead2 > 0) {
                    if (pcmSamples.remaining() < nRead2 && !expandSpaceIfAllowed()) {
                        yield()
                        withContext(Dispatchers.Main) {
                            finish()
                        }
                        break
                    }
                    pcmSamples.put(samples, 0, nRead2)
                    settings.livePreview?.accept(samples, nRead2)
                    if (speechDetector != null) {
                        val isSpeechDrain = speechDetector.accept(samples, nRead2)
                        val drainMs = ((nRead2 * 1000L) / SAMPLE_RATE_HZ).toInt().coerceAtLeast(1)
                        if (pcmSamples.position() > startSoundEndsAt) {
                            if (isSpeechDrain) {
                                hasTalked = true
                                speechDetected = true
                                detectorNonSpeechMs = 0
                            } else if (hasTalked) {
                                detectorNonSpeechMs += drainMs
                            }
                        }
                    }
                } else {
                    break
                }
            }
        }
        println("isRecording loop exited")
    }

    private fun createVad(): VadModel {
        return Vad.builder().setModel(Model.WEB_RTC_GMM).setMode(Mode.VERY_AGGRESSIVE)
            .setFrameSize(FrameSize.FRAME_SIZE_480).setSampleRate(SampleRate.SAMPLE_RATE_16K)
            .setSpeechDurationMs(150).setSilenceDurationMs(300).build()
    }

    @Throws(SecurityException::class)
    private fun createRecorderAndJob(preferBluetoothMic: Boolean): MicrophoneDeviceState {
        isRecording = false
        recorder?.stop()

        // Routing to a communication device sets up a call-style audio path, which delays the mic.
        // The built-in mic needs none, so only ask for one to reach a Bluetooth headset.
        val bluetoothInfo = if (preferBluetoothMic && isBluetoothAvailable()) setCommunicationDevice(true) else {
            clearCommunicationDevice()
            Pair(false, "")
        }

        val task = {
            runCatching { recorder?.release() }
            this.recorder = null

            val recorder = createAudioRecorder()

            try {
                recorder.startRecording()
                if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    throw IllegalStateException("Microphone did not start recording.")
                }
            } catch (error: Throwable) {
                releaseAudioEffects()
                runCatching { recorder.release() }
                this.recorder = null
                throw error
            }
            this.recorder = recorder

            isRecording = true

            recorderJob = lifecycleScope.launch {
                try {
                    withContext(Dispatchers.Default) {
                        val detectorFactory = settings.speechDetectorFactory
                        if (detectorFactory != null) {
                            detectorFactory().use { detector ->
                                recordingJob(recorder, null, detector)
                            }
                        } else if (useVAD) {
                            createVad().use { vad ->
                                recordingJob(recorder, vad, null)
                            }
                        } else {
                            recordingJob(recorder, null, null)
                        }
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (error: Throwable) {
                    Log.e("AudioRecognizer", "Recording loop failed", error)
                    withContext(Dispatchers.Main) {
                        if (isRecording) {
                            reset()
                            settings.onRecordingError?.invoke(
                                "Microphone failed while listening. Please try again."
                            )
                            listener.modelLoadingFailed()
                        }
                    }
                }
            }
        }

        // A finished job need not be waited for; launching would defer the mic by a main-loop turn.
        if(recorderJob?.isActive == true) {
            lifecycleScope.launch {
                recorderJob?.cancelAndJoin()
                task()
            }
        } else {
            task()
        }


        return MicrophoneDeviceState(
            bluetoothAvailable = bluetoothInfo.first || isBluetoothAvailable(),
            bluetoothActive = bluetoothInfo.first,
            deviceName = bluetoothInfo.second,
            bluetoothPreferredByUser = settings.recordingConfiguration.preferBluetoothMic,
            setBluetooth = {
                listener.recordingStarted(createRecorderAndJob(it))
            }
        )
    }

    private fun startRecording() {
        if (!lifecycleScope.isActive) {
            reset()
            settings.onRecordingError?.invoke("Keyboard session restarted. Tap the mic again.")
            listener.modelLoadingFailed()
            return
        }
        pcmSamples.clear()
        speechDetected = false
        startSoundEndsAt = START_SOUND_SAMPLES
        if (!focusDeferred) {
            focusAudio()
        }
        val device = try {
            createRecorderAndJob(settings.recordingConfiguration.preferBluetoothMic)
        } catch (e: SecurityException) {
            // It's possible we may have lost permission, so let's just ask for permission again
            unfocusAudio()
            clearCommunicationDevice()
            requestPermission()
            return
        } catch (error: Throwable) {
            Log.e("AudioRecognizer", "Failed to start microphone", error)
            reset()
            settings.onRecordingError?.invoke(
                "Could not start the microphone. Check if another app is using it and try again."
            )
            listener.modelLoadingFailed()
            return
        }

        if (!focusDeferred) {
            focusAudio()
        }
        settings.livePreview?.start(SAMPLE_RATE_HZ)

        listener.recordingStarted(device)
    }

    private suspend fun runModel() {
        yield()
        val outputText = try {
            settings.transcriptionBackend.transcribe(
                samples = pcmSamples.array(),
                sampleCount = pcmSamples.position(),
                sampleRateHz = SAMPLE_RATE_HZ,
            ).trim()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (error: Throwable) {
            Log.e("AudioRecognizer", "Transcription failed", error)
            if (!kotlinx.coroutines.currentCoroutineContext().isActive) return
            withContext(Dispatchers.Main) {
                reset()
                listener.modelLoadingFailed()
            }
            return
        }

        yield()
        withContext(Dispatchers.Main) {
            yield()
            listener.finished(outputText)
        }
    }

    private fun onFinishRecording() {
        if (!isRecording) {
            throw IllegalStateException("Should not call onFinishRecording when not recording")
        }

        isRecording = false
        val recording = recorderJob
        recording?.cancel()
        val activeRecorder = recorder
        recorder = null
        runCatching { activeRecorder?.stop() }
        settings.livePreview?.close()

        unfocusAudio()
        clearCommunicationDevice()

        listener.processing()

        modelJob = lifecycleScope.launch {
            try {
                // Freeze the final PCM snapshot before handing its reusable array to the provider.
                recording?.join()
            } finally {
                releaseAudioEffects()
                runCatching { activeRecorder?.release() }
            }
            if (!speechDetected) {
                listener.finished("")
            } else {
                withContext(Dispatchers.IO) { runModel() }
            }
        }
    }

    private companion object {
        const val SAMPLE_RATE_HZ = 16_000
        // start.wav lasts 0.56 s.
        const val START_SOUND_SAMPLES = SAMPLE_RATE_HZ * 6 / 10
    }
}
