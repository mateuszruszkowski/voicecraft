package dev.voicecraft.app

import android.content.Context
import android.media.MediaRecorder
import android.os.Build
import java.io.File

data class CapturedAudio(
    val bytes: ByteArray,
    val fileName: String,
    val mimeType: String
)

/**
 * Records either Opus/WebM (API 29+) or PCM WAV. Falls back to WAV when Opus
 * is unavailable or MediaRecorder fails to start.
 */
class AudioCapture(private val context: Context) {

    private val wav = AudioRecorder()
    private var media: MediaRecorder? = null
    private var outFile: File? = null
    private var activeCodec: AudioCodec = AudioCodec.WAV

    @Volatile
    private var active = false

    val isRecording: Boolean get() = active

    fun start(preferred: AudioCodec): Boolean {
        if (active) return true
        val wantOpus = preferred == AudioCodec.OPUS_WEBM && Build.VERSION.SDK_INT >= 29
        if (wantOpus && startOpus()) {
            activeCodec = AudioCodec.OPUS_WEBM
            active = true
            return true
        }
        if (!wav.start()) return false
        activeCodec = AudioCodec.WAV
        active = true
        return true
    }

    fun stop(): CapturedAudio? {
        if (!active) return null
        active = false
        return when (activeCodec) {
            AudioCodec.OPUS_WEBM -> stopOpus()
            AudioCodec.WAV -> wav.stop()?.let {
                CapturedAudio(it, AudioCodec.WAV.fileName, AudioCodec.WAV.mimeType)
            }
        }
    }

    fun cancel() {
        active = false
        runCatching { media?.reset() }
        runCatching { media?.release() }
        media = null
        outFile?.delete()
        outFile = null
        wav.cancel()
    }

    private fun startOpus(): Boolean {
        val file = File(context.cacheDir, "voicecraft-rec-${System.currentTimeMillis()}.webm")
        val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(context)
        } else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }
        return try {
            recorder.setAudioSource(MediaRecorder.AudioSource.MIC)
            recorder.setOutputFormat(MediaRecorder.OutputFormat.WEBM)
            recorder.setAudioEncoder(MediaRecorder.AudioEncoder.OPUS)
            recorder.setAudioSamplingRate(16_000)
            recorder.setAudioEncodingBitRate(24_000)
            recorder.setOutputFile(file.absolutePath)
            recorder.prepare()
            recorder.start()
            media = recorder
            outFile = file
            true
        } catch (_: Throwable) {
            runCatching { recorder.reset() }
            runCatching { recorder.release() }
            file.delete()
            false
        }
    }

    private fun stopOpus(): CapturedAudio? {
        val file = outFile
        val recorder = media
        media = null
        outFile = null
        try {
            recorder?.stop()
        } catch (_: Throwable) {
            runCatching { recorder?.reset() }
            runCatching { recorder?.release() }
            file?.delete()
            return null
        }
        runCatching { recorder?.release() }
        // Tiny WebM containers can still be valid short clips; 64B rejects
        // only clearly broken files from an aborted MediaRecorder.stop().
        if (file == null || !file.exists() || file.length() < 64) {
            file?.delete()
            return null
        }
        val bytes = file.readBytes()
        file.delete()
        return CapturedAudio(bytes, AudioCodec.OPUS_WEBM.fileName, AudioCodec.OPUS_WEBM.mimeType)
    }
}
