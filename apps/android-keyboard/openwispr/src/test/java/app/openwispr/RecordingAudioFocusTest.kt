package app.openwispr

import android.view.KeyEvent
import org.futo.voiceinput.shared.AudioFocusPlatform
import org.futo.voiceinput.shared.RecordingAudioFocus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordingAudioFocusTest {

    private class FakeAudioFocusPlatform(
        override val supportsForegroundPromotionForFocus: Boolean = false,
        private val focusResults: ArrayDeque<Boolean> = ArrayDeque(listOf(true)),
        var musicActive: Boolean = false,
        var promoteSucceeds: Boolean = true,
    ) : AudioFocusPlatform {
        val events = mutableListOf<String>()
        var foregroundPromoted = false

        override fun requestAudioFocus(): Boolean {
            val granted = if (focusResults.isEmpty()) false else focusResults.removeFirst()
            events += "requestFocus:$granted"
            return granted
        }

        override fun abandonAudioFocus() {
            events += "abandonFocus"
        }

        override fun isMusicActive(): Boolean = musicActive

        override fun dispatchMediaKey(keyCode: Int) {
            val name = when (keyCode) {
                KeyEvent.KEYCODE_MEDIA_PAUSE -> "PAUSE"
                KeyEvent.KEYCODE_MEDIA_PLAY -> "PLAY"
                else -> keyCode.toString()
            }
            events += "mediaKey:$name"
            if (keyCode == KeyEvent.KEYCODE_MEDIA_PAUSE) musicActive = false
            if (keyCode == KeyEvent.KEYCODE_MEDIA_PLAY) musicActive = true
        }

        override fun promoteForegroundForMic(): Boolean {
            events += "promoteFgs:$promoteSucceeds"
            if (promoteSucceeds) foregroundPromoted = true
            return promoteSucceeds
        }

        override fun demoteForeground() {
            events += "demoteFgs"
            foregroundPromoted = false
        }
    }

    @Test
    fun `direct audio focus grant pauses and resumes without fgs or media keys`() {
        val platform = FakeAudioFocusPlatform(
            supportsForegroundPromotionForFocus = true,
            focusResults = ArrayDeque(listOf(true)),
            musicActive = true,
        )
        val focus = RecordingAudioFocus(platform)

        focus.acquire()
        focus.acquire() // idempotent
        focus.release()
        focus.release() // idempotent

        assertEquals(listOf("requestFocus:true", "abandonFocus"), platform.events)
        assertFalse(platform.foregroundPromoted)
    }

    @Test
    fun `android 15 hardening denial promotes mic fgs and retries audio focus`() {
        val platform = FakeAudioFocusPlatform(
            supportsForegroundPromotionForFocus = true,
            focusResults = ArrayDeque(listOf(false, true)),
            musicActive = true,
        )
        val focus = RecordingAudioFocus(platform)

        focus.acquire()
        assertTrue(platform.foregroundPromoted)

        focus.release()
        assertFalse(platform.foregroundPromoted)
        assertEquals(
            listOf(
                "requestFocus:false",
                "promoteFgs:true",
                "requestFocus:true",
                "abandonFocus",
                "demoteFgs",
            ),
            platform.events,
        )
    }

    @Test
    fun `falls back to media pause and resume keys when audio focus remains denied`() {
        val platform = FakeAudioFocusPlatform(
            supportsForegroundPromotionForFocus = true,
            focusResults = ArrayDeque(listOf(false, false)),
            musicActive = true,
        )
        val focus = RecordingAudioFocus(platform)

        focus.acquire()
        assertFalse(platform.foregroundPromoted)
        assertFalse(platform.musicActive)

        focus.release()
        assertTrue(platform.musicActive)
        assertEquals(
            listOf(
                "requestFocus:false",
                "promoteFgs:true",
                "requestFocus:false",
                "demoteFgs",
                "mediaKey:PAUSE",
                "mediaKey:PLAY",
            ),
            platform.events,
        )
    }

    @Test
    fun `fallback skips media keys when nothing is playing`() {
        val platform = FakeAudioFocusPlatform(
            supportsForegroundPromotionForFocus = false,
            focusResults = ArrayDeque(listOf(false)),
            musicActive = false,
        )
        val focus = RecordingAudioFocus(platform)

        focus.acquire()
        focus.release()

        assertEquals(listOf("requestFocus:false"), platform.events)
    }

    @Test
    fun `fallback does not send play key if music already resumed before release`() {
        val platform = FakeAudioFocusPlatform(
            supportsForegroundPromotionForFocus = false,
            focusResults = ArrayDeque(listOf(false)),
            musicActive = true,
        )
        val focus = RecordingAudioFocus(platform)

        focus.acquire()
        platform.musicActive = true // user resumed playback manually mid-dictation
        focus.release()

        assertEquals(listOf("requestFocus:false", "mediaKey:PAUSE"), platform.events)
    }

    @Test
    fun `can acquire and release cleanly across back to back dictations`() {
        val platform = FakeAudioFocusPlatform(
            supportsForegroundPromotionForFocus = false,
            focusResults = ArrayDeque(listOf(true, true)),
        )
        val focus = RecordingAudioFocus(platform)

        focus.acquire()
        focus.release()
        focus.acquire()
        focus.release()

        assertEquals(
            listOf("requestFocus:true", "abandonFocus", "requestFocus:true", "abandonFocus"),
            platform.events,
        )
    }
}
