package dev.voicecraft.app

import android.content.Context
import android.content.SharedPreferences

enum class Trigger { HOLD, TAP }
enum class ThemeMode { AUTO, LIGHT, DARK }

/** Upload codec. Opus/WebM needs API 29+; WAV always works. */
enum class AudioCodec {
    OPUS_WEBM,
    WAV;

    val fileName: String
        get() = when (this) {
            OPUS_WEBM -> "audio.webm"
            WAV -> "audio.wav"
        }

    val mimeType: String
        get() = when (this) {
            OPUS_WEBM -> "audio/webm"
            WAV -> "audio/wav"
        }
}

/**
 * Thin wrapper over SharedPreferences. Services always read the latest values.
 */
object Prefs {

    private const val FILE = "voicecraft_prefs"

    /** Default Tailscale address of Studio voicecraft-relay. */
    const val DEFAULT_RELAY_URL = "http://100.110.110.100:8893"

    @Volatile
    private var sp: SharedPreferences? = null

    fun init(ctx: Context) {
        if (sp == null) {
            sp = ctx.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        }
    }

    private fun p(): SharedPreferences = sp ?: error("Prefs.init not called")

    private fun put(block: SharedPreferences.Editor.() -> Unit) {
        val e = p().edit()
        e.block()
        e.apply()
    }

    var relayBaseUrl: String
        get() = p().getString("relay_url", DEFAULT_RELAY_URL).orEmpty().trim()
        set(value) = put { putString("relay_url", value.trim()) }

    var relayToken: String
        get() = p().getString("relay_token", "").orEmpty()
        set(value) = put { putString("relay_token", value.trim()) }

    var trigger: Trigger
        get() = runCatching {
            Trigger.valueOf(p().getString("trigger", Trigger.HOLD.name)!!)
        }.getOrDefault(Trigger.HOLD)
        set(value) = put { putString("trigger", value.name) }

    var audioCodec: AudioCodec
        get() = runCatching {
            AudioCodec.valueOf(p().getString("codec", AudioCodec.OPUS_WEBM.name)!!)
        }.getOrDefault(AudioCodec.OPUS_WEBM)
        set(value) = put { putString("codec", value.name) }

    var onlyWhenFocused: Boolean
        get() = p().getBoolean("only_focused", true)
        set(value) = put { putBoolean("only_focused", value) }

    /** How long the bubble must be held before it starts listening. */
    var pressDelayMs: Int
        get() = p().getInt("press_delay", 150).coerceIn(0, 1000)
        set(value) = put { putInt("press_delay", value.coerceIn(0, 1000)) }

    var themeMode: ThemeMode
        get() = runCatching {
            ThemeMode.valueOf(p().getString("theme", ThemeMode.AUTO.name)!!)
        }.getOrDefault(ThemeMode.AUTO)
        set(value) = put { putString("theme", value.name) }

    var running: Boolean
        get() = p().getBoolean("running", false)
        set(value) = put { putBoolean("running", value) }

    var bubbleX: Int
        get() = p().getInt("bx", -1)
        set(value) = put { putInt("bx", value) }

    var bubbleY: Int
        get() = p().getInt("by", -1)
        set(value) = put { putInt("by", value) }
}
