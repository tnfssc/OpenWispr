package app.openwispr

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.PI
import kotlin.math.sin

class LocalVoiceAndGuardsTest {
    @Test
    fun `local provider requires installed model and no api key`() {
        val uninstalled = OpenWisprConfig(
            provider = OpenWisprProvider.LOCAL,
            localModelId = LocalAsrModelManager.MODEL_PARAKEET_V3,
            localModelInstalled = false,
        )
        assertFalse(uninstalled.isConfigured)
        assertFalse(OpenWisprProvider.LOCAL.isRemote)

        val installed = uninstalled.copy(localModelInstalled = true)
        assertTrue(installed.isConfigured)
        assertEquals("", installed.apiKey)
        assertEquals(LocalAsrModelManager.MODEL_PARAKEET_V3, installed.model)
    }

    @Test
    fun `local backend delegates to local transcriber and strips artifacts`() = runBlocking {
        var capturedModelId = ""
        var capturedCount = 0
        var capturedRate = 0
        val backend = OpenWisprTranscriptionBackend(
            config = OpenWisprConfig(
                provider = OpenWisprProvider.LOCAL,
                localModelId = LocalAsrModelManager.MODEL_PARAKEET_V3,
                localModelInstalled = true,
            ),
            localTranscriber = LocalSpeechTranscriber { modelId, _, sampleCount, sampleRateHz ->
                capturedModelId = modelId
                capturedCount = sampleCount
                capturedRate = sampleRateHz
                "  [BLANK_AUDIO] Hello   from Parakeet. (silence)  "
            },
        )

        val out = backend.transcribe(shortArrayOf(10, 20, 30), 3, 16_000)

        assertEquals("Hello from Parakeet.", out)
        assertEquals(LocalAsrModelManager.MODEL_PARAKEET_V3, capturedModelId)
        assertEquals(3, capturedCount)
        assertEquals(16_000, capturedRate)
    }

    @Test
    fun `local backend fails clearly when model is not installed`() = runBlocking {
        val backend = OpenWisprTranscriptionBackend(
            config = OpenWisprConfig(
                provider = OpenWisprProvider.LOCAL,
                localModelId = LocalAsrModelManager.MODEL_MOONSHINE_BASE,
                localModelInstalled = false,
            ),
        )

        val error = runCatching { backend.transcribe(shortArrayOf(1), 1, 16_000) }.exceptionOrNull()
        assertTrue(error is LocalAsrException)
        val message = speechFailureMessage(error as Exception)
        assertTrue(message.contains("Download"))
        assertTrue(message.contains("Moonshine"))
    }

    @Test
    fun `transcript filter strips artifacts while preserving legitimate dictation`() {
        assertEquals("", TranscriptFilter.clean("[BLANK_AUDIO]"))
        assertEquals("", TranscriptFilter.clean("  (music) ♪  "))
        assertEquals("", TranscriptFilter.clean("Thanks for watching!"))
        assertEquals("", TranscriptFilter.clean("Subtitles by the Amara.org community"))
        assertEquals("Thank you.", TranscriptFilter.clean("Thank you."))
        assertEquals("Bye", TranscriptFilter.clean("Bye"))
        assertEquals("Hello world", TranscriptFilter.clean("[NOISE] Hello   world (silence)"))
    }

    @Test
    fun `energy vad separates steady ambient noise from speech bursts`() {
        val vad = EnergyVad(sampleRate = 16_000, onsetMs = 60, silenceHangoverMs = 120)
        val quiet = ShortArray(320) { 25 } // 20 ms quiet room floor
        repeat(10) {
            assertFalse(vad.isSpeech(quiet))
        }

        // Loud 440 Hz tone simulating active speech
        val speech = ShortArray(320) { i -> (sin(2.0 * PI * 440.0 * i / 16_000.0) * 6000.0).toInt().toShort() }
        var detected = false
        repeat(6) {
            if (vad.isSpeech(speech)) detected = true
        }
        assertTrue(detected)

        // Trailing silence returns to non-speech after hangover
        var stillSpeech = true
        repeat(10) {
            stillSpeech = vad.isSpeech(quiet)
        }
        assertFalse(stillSpeech)
    }

    @Test
    fun `model manager tracks installation and deletion on disk`() {
        val tmpRoot = File.createTempFile("openwispr-models", "").apply {
            delete()
            mkdirs()
        }
        try {
            val manager = LocalAsrModelManager(tmpRoot)
            val spec = LocalAsrModelManager.specFor(LocalAsrModelManager.MODEL_PARAKEET_V3)

            assertFalse(manager.isInstalled(spec.id))
            assertNull(manager.anyInstalledModelId())

            val dir = manager.modelDir(spec.id).apply { mkdirs() }
            // Incomplete install should not count as installed
            File(dir, spec.files.first()).writeBytes(byteArrayOf(1, 2, 3))
            assertFalse(manager.isInstalled(spec.id))

            // Complete install
            spec.files.forEach { name -> File(dir, name).writeBytes(byteArrayOf(1, 2, 3, 4)) }
            assertTrue(manager.isInstalled(spec.id))
            assertEquals(spec.id, manager.anyInstalledModelId())
            assertTrue(manager.installedSizeBytes(spec.id) >= spec.files.size * 4L)

            var unloaded = false
            manager.deleteModel(spec.id) { unloaded = true }
            assertTrue(unloaded)
            assertFalse(manager.isInstalled(spec.id))
            assertNull(manager.anyInstalledModelId())
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    @Test
    fun `protected app matcher detects banking and authenticator apps without false positives`() {
        assertTrue(ProtectedAppMatcher.isProtected("com.emiratesnbd.android"))
        assertTrue(ProtectedAppMatcher.isProtected("com.snapwork.hdfc"))
        assertTrue(ProtectedAppMatcher.isProtected("com.phonepe.app"))
        assertTrue(ProtectedAppMatcher.isProtected("com.revolut.revolut"))
        assertTrue(ProtectedAppMatcher.isProtected("com.google.android.apps.authenticator2"))
        assertTrue(ProtectedAppMatcher.isProtected("com.chase.sig.android"))
        assertTrue(ProtectedAppMatcher.isProtected("com.example.mobilebanking"))

        assertFalse(ProtectedAppMatcher.isProtected("com.whatsapp"))
        assertFalse(ProtectedAppMatcher.isProtected("com.google.android.gm"))
        assertFalse(ProtectedAppMatcher.isProtected("app.openwispr.keyboard"))
        assertFalse(ProtectedAppMatcher.isProtected("com.android.systemui"))
        assertFalse(ProtectedAppMatcher.isProtected("com.example.powerbank.monitor"))
        assertFalse(ProtectedAppMatcher.isProtected("com.example.wordbank.game"))
    }
}
