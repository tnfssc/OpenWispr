package org.futo.voiceinput.shared

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.SystemClock
import android.view.KeyEvent
import androidx.core.app.NotificationCompat

interface AudioFocusPlatform {
    val supportsForegroundPromotionForFocus: Boolean
    fun requestAudioFocus(): Boolean
    fun abandonAudioFocus()
    fun isMusicActive(): Boolean
    fun dispatchMediaKey(keyCode: Int)
    fun promoteForegroundForMic(): Boolean
    fun demoteForeground()
}

/**
 * Pauses active media while the microphone is listening and resumes it as soon as listening ends.
 *
 * 1. Requests exclusive transient speech audio focus (pausing Spotify, YouTube, browsers, etc.).
 * 2. On Android 15+ (API 35), background services like InputMethodService and AccessibilityService
 *    can be denied audio focus unless elevated to a microphone foreground service; if the direct
 *    request is rejected, briefly promote the host service and retry.
 * 3. If audio focus is still denied while media is playing, fall back to dispatching
 *    KEYCODE_MEDIA_PAUSE and resume with KEYCODE_MEDIA_PLAY on release.
 */
class RecordingAudioFocus(
    private val platform: AudioFocusPlatform,
) {
    private var active = false
    private var holdsAudioFocus = false
    private var promotedForeground = false
    private var pausedViaMediaKey = false

    @Synchronized
    fun acquire() {
        if (active) return
        active = true

        if (platform.requestAudioFocus()) {
            holdsAudioFocus = true
            return
        }

        if (platform.supportsForegroundPromotionForFocus && platform.promoteForegroundForMic()) {
            promotedForeground = true
            if (platform.requestAudioFocus()) {
                holdsAudioFocus = true
                return
            }
            promotedForeground = false
            platform.demoteForeground()
        }

        if (platform.isMusicActive()) {
            platform.dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE)
            pausedViaMediaKey = true
        }
    }

    @Synchronized
    fun release() {
        if (!active && !holdsAudioFocus && !promotedForeground && !pausedViaMediaKey) return
        active = false

        if (holdsAudioFocus) {
            holdsAudioFocus = false
            platform.abandonAudioFocus()
        }

        if (promotedForeground) {
            promotedForeground = false
            platform.demoteForeground()
        }

        if (pausedViaMediaKey) {
            pausedViaMediaKey = false
            if (!platform.isMusicActive()) {
                platform.dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY)
            }
        }
    }

    companion object {
        fun create(context: Context): RecordingAudioFocus =
            RecordingAudioFocus(AndroidAudioFocusPlatform(context))
    }
}

private class AndroidAudioFocusPlatform(
    private val context: Context,
) : AudioFocusPlatform {
    private val audioManager: AudioManager?
        get() = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    private val hostService: Service?
        get() = context.findService()

    private var focusRequest: AudioFocusRequest? = null
    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { }

    override val supportsForegroundPromotionForFocus: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM && hostService != null

    override fun requestAudioFocus(): Boolean {
        val manager = audioManager ?: return false
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val attributes = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
                val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                    .setAudioAttributes(attributes)
                    .setWillPauseWhenDucked(true)
                    .setOnAudioFocusChangeListener(focusChangeListener)
                    .build()
                val result = manager.requestAudioFocus(request)
                if (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                    focusRequest = request
                    true
                } else {
                    false
                }
            } else {
                @Suppress("DEPRECATION")
                manager.requestAudioFocus(
                    focusChangeListener,
                    AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE,
                ) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            }
        }.getOrDefault(false)
    }

    override fun abandonAudioFocus() {
        val manager = audioManager ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                focusRequest?.let { manager.abandonAudioFocusRequest(it) }
                focusRequest = null
            } else {
                @Suppress("DEPRECATION")
                manager.abandonAudioFocus(focusChangeListener)
            }
        }
    }

    override fun isMusicActive(): Boolean =
        runCatching { audioManager?.isMusicActive == true }.getOrDefault(false)

    override fun dispatchMediaKey(keyCode: Int) {
        val manager = audioManager ?: return
        runCatching {
            val now = SystemClock.uptimeMillis()
            manager.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
            manager.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0))
        }
    }

    override fun promoteForegroundForMic(): Boolean {
        val service = hostService ?: return false
        return runCatching {
            ensureNotificationChannel(service)
            val notification = buildListeningNotification(service)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                service.startForeground(
                    MIC_FGS_NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
                )
            } else {
                service.startForeground(MIC_FGS_NOTIFICATION_ID, notification)
            }
            true
        }.getOrDefault(false)
    }

    override fun demoteForeground() {
        val service = hostService ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                service.stopForeground(Service.STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                service.stopForeground(true)
            }
        }
    }

    private fun ensureNotificationChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(MIC_FGS_CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            MIC_FGS_CHANNEL_ID,
            "Voice input",
            NotificationManager.IMPORTANCE_MIN,
        ).apply {
            setShowBadge(false)
            setSound(null, null)
            enableVibration(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildListeningNotification(context: Context): Notification =
        NotificationCompat.Builder(context, MIC_FGS_CHANNEL_ID)
            .setSmallIcon(R.drawable.mic_2_)
            .setContentTitle("Listening for dictation")
            .setOngoing(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_DEFERRED)
            .build()

    private companion object {
        const val MIC_FGS_CHANNEL_ID = "openwispr_mic_recording"
        const val MIC_FGS_NOTIFICATION_ID = 49101
    }
}

private tailrec fun Context.findService(): Service? = when (this) {
    is Service -> this
    is ContextWrapper -> baseContext.findService()
    else -> null
}
