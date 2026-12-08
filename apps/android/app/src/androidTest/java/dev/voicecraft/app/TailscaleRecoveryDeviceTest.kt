package dev.voicecraft.app

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

class TailscaleRecoveryDeviceTest {
    // Opt-in live smoke. Supply a synthetic Polish WAV in the app cache and disconnect Tailscale first.
    @Test
    fun reconnectsAndTranscribesTheSuppliedClip() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("liveRecovery") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val expected = requireNotNull(args.getString("expectedWord"))
        val clip = CapturedAudio(File(context.cacheDir, "recovery-test.wav").readBytes(), "audio.wav", "audio/wav")
        Prefs.init(context)
        var connections = 0
        val result = runBlocking {
            withContext(Dispatchers.Main) {
                RelayApi.transcribeWithRecovery(context, clip) { connections++ }
            }
        }
        assertEquals("Expected the automatic recovery path", 1, connections)
        assertTrue(result.error ?: "Expected the fixture word", result.text.orEmpty().contains(expected, ignoreCase = true))
    }
}
