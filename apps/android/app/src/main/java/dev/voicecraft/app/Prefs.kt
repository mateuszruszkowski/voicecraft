package dev.voicecraft.app

import android.content.Context
import android.content.SharedPreferences
import java.net.URI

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

    const val DEFAULT_RELAY_HOST = "studio"
    const val DEFAULT_FALLBACK_HOST = "rogo"
    const val DEFAULT_RELAY_PORT = 8893

    /** Default Tailscale address of Studio voicecraft-relay. */
    const val DEFAULT_RELAY_URL = "http://studio:8893"

    /** Default Tailscale backup address (rogo) used on primary failure. */
    const val DEFAULT_FALLBACK_RELAY_URL = "http://rogo:8893"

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

    fun buildRelayUrl(host: String, port: Int): String {
        val trimmed = host.trim()
        if (trimmed.isEmpty()) return ""
        if (trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) {
            return trimmed.trimEnd('/')
        }
        val cleanHost = trimmed.trimEnd('/')
        return if (cleanHost.contains(':')) {
            "http://$cleanHost"
        } else {
            "http://$cleanHost:$port"
        }
    }

    private fun migrateHostFromUrl(url: String?, fallback: String): String {
        val raw = url?.trim().orEmpty()
        if (raw.isEmpty()) return fallback
        val parsedHost = runCatching { URI(raw).host }.getOrNull()?.trim().orEmpty()
        return when (parsedHost) {
            "" -> raw
            "100.110.110.100" -> "studio"
            "100.110.110.5" -> "rogo"
            else -> parsedHost
        }
    }

    private fun migratePortFromUrl(url: String?): Int? {
        val raw = url?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val port = runCatching { URI(raw).port }.getOrNull() ?: -1
        return port.takeIf { it in 1..65535 }
    }

    var relayPort: Int
        get() {
            val prefs = p()
            val stored = if (prefs.contains("relay_port")) {
                prefs.getInt("relay_port", DEFAULT_RELAY_PORT)
            } else {
                migratePortFromUrl(prefs.getString("relay_url", null)) ?: DEFAULT_RELAY_PORT
            }
            return stored.coerceIn(1, 65535)
        }
        set(value) = put { putInt("relay_port", value.coerceIn(1, 65535)) }

    var relayHost: String
        get() {
            val prefs = p()
            return if (prefs.contains("relay_host")) {
                prefs.getString("relay_host", DEFAULT_RELAY_HOST).orEmpty().trim()
            } else {
                migrateHostFromUrl(prefs.getString("relay_url", null), DEFAULT_RELAY_HOST)
            }
        }
        set(value) = put { putString("relay_host", value.trim()) }

    var fallbackHost: String
        get() {
            val prefs = p()
            return if (prefs.contains("fallback_host")) {
                prefs.getString("fallback_host", DEFAULT_FALLBACK_HOST).orEmpty().trim()
            } else {
                migrateHostFromUrl(
                    prefs.getString("fallback_relay_url", null),
                    DEFAULT_FALLBACK_HOST
                )
            }
        }
        set(value) = put { putString("fallback_host", value.trim()) }

    var relayBaseUrl: String
        get() = buildRelayUrl(relayHost, relayPort)
        set(value) = put {
            putString("relay_host", migrateHostFromUrl(value, ""))
            migratePortFromUrl(value)?.let { putInt("relay_port", it) }
        }

    var fallbackRelayUrl: String
        get() = buildRelayUrl(fallbackHost, relayPort)
        set(value) = put { putString("fallback_host", migrateHostFromUrl(value, "")) }

    var relayToken: String
        get() = p().getString("relay_token", "").orEmpty().trim()
        set(value) = put { putString("relay_token", value.trim()) }

    var trigger: Trigger
        get() = runCatching {
            Trigger.valueOf(p().getString("trigger", Trigger.HOLD.name)!!)
        }.getOrDefault(Trigger.HOLD)
        set(value) = put { putString("trigger", value.name) }

    var audioCodec: AudioCodec
        get() = runCatching {
            // WAV is the reliable default across vivo / ChatGPT transcribe.
            AudioCodec.valueOf(p().getString("codec", AudioCodec.WAV.name)!!)
        }.getOrDefault(AudioCodec.WAV)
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
