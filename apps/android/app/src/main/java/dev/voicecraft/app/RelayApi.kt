package dev.voicecraft.app

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Talks to the Studio VoiceCraft relay over Tailscale (with optional backup relay).
 * Studio holds the Codex session; the phone never sees ChatGPT tokens.
 */
object RelayApi {

    private const val TAG = "VoiceCraft.Relay"
    private val FAILOVER_CODES = setOf(408, 500, 502, 503, 504)
    private val RETRYABLE = setOf(401, 408, 429, 500, 502, 503, 504)

    data class Outcome(
        val text: String? = null,
        val error: String? = null,
        val retryable: Boolean = false
    )

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .writeTimeout(45, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private fun candidateUrls(): List<String> =
        listOf(Prefs.relayBaseUrl.trimEnd('/'), Prefs.fallbackRelayUrl.trimEnd('/'))
            .filter { it.isNotBlank() }
            .distinct()

    private fun formatError(t: Throwable): String {
        val detail = t.message?.takeIf { it.isNotBlank() } ?: "Brak sieci Tailscale"
        return "${t.javaClass.simpleName}: $detail".take(160)
    }

    fun warmup() {
        val base = candidateUrls().firstOrNull() ?: return
        val token = Prefs.relayToken
        Thread {
            try {
                val builder = Request.Builder().url("$base/health").get()
                if (token.isNotBlank()) {
                    builder.addHeader("Authorization", "Bearer $token")
                }
                client.newCall(builder.build()).execute().use { resp ->
                    Log.i(TAG, "warmup $base -> HTTP ${resp.code}")
                }
            } catch (t: Throwable) {
                Log.w(TAG, "warmup $base failed: ${formatError(t)}")
            }
        }.apply { isDaemon = true }.start()
    }

    suspend fun ping(): Outcome = withContext(Dispatchers.IO) {
        val urls = candidateUrls()
        if (urls.isEmpty()) return@withContext Outcome(error = "Brak adresu relay")
        val token = Prefs.relayToken

        var firstError: String? = null
        for ((index, base) in urls.withIndex()) {
            val builder = Request.Builder()
                .url("$base/health")
                .get()
            if (token.isNotBlank()) {
                builder.addHeader("Authorization", "Bearer $token")
            }
            val request = builder.build()
            try {
                client.newCall(request).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    if (response.isSuccessful) {
                        val auth = runCatching { JSONObject(body).optString("auth", "") }
                            .getOrDefault("")
                        val authLabel = if (auth == "tailscale") " (Tailscale)" else ""
                        Log.i(TAG, "ping $base -> HTTP ${response.code} auth=$auth")
                        val msg = if (index == 0) {
                            "OK — $base$authLabel"
                        } else {
                            "OK (backup) — $base$authLabel (primary: $firstError)"
                        }
                        return@withContext Outcome(text = msg)
                    }
                    Log.w(TAG, "ping $base -> HTTP ${response.code}")
                    if (response.code == 401) {
                        return@withContext Outcome(error = "Relay wymaga tokenu (HTTP 401)")
                    }
                    val err = "HTTP ${response.code}"
                    if (index == 0) firstError = err
                    if (!(response.code in FAILOVER_CODES && index + 1 < urls.size)) {
                        return@withContext Outcome(error = err)
                    }
                }
            } catch (t: Throwable) {
                val err = formatError(t)
                Log.w(TAG, "ping $base failed: $err")
                if (index == 0) firstError = err
                if (index + 1 < urls.size) {
                    continue
                }
                return@withContext Outcome(error = err)
            }
        }
        Outcome(error = firstError ?: "Brak sieci Tailscale")
    }

    suspend fun transcribe(audio: CapturedAudio): Outcome = withContext(Dispatchers.IO) {
        val urls = candidateUrls()
        if (urls.isEmpty()) return@withContext Outcome(error = "Brak adresu relay")
        val token = Prefs.relayToken

        for ((index, base) in urls.withIndex()) {
            val form = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart(
                    "file",
                    audio.fileName,
                    audio.bytes.toRequestBody(audio.mimeType.toMediaType())
                )
                .build()

            val builder = Request.Builder()
                .url("$base/v1/audio/transcriptions")
                .post(form)
            if (token.isNotBlank()) {
                builder.addHeader("Authorization", "Bearer $token")
            }
            val request = builder.build()

            try {
                client.newCall(request).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    if (response.isSuccessful) {
                        Log.i(TAG, "transcribe $base (${audio.bytes.size}B ${audio.fileName}) -> HTTP ${response.code}")
                        val text = runCatching { JSONObject(body).optString("text", "") }
                            .getOrDefault("")
                            .trim()
                        return@withContext if (text.isEmpty()) {
                            Outcome(error = "Nic nie rozpoznano", retryable = false)
                        } else {
                            Outcome(text = text)
                        }
                    }
                    Log.w(TAG, "transcribe $base -> HTTP ${response.code}")
                    if (response.code in FAILOVER_CODES && index + 1 < urls.size) {
                        Log.w(TAG, "failing over to backup relay")
                    } else {
                        return@withContext Outcome(
                            error = describe(response.code, body),
                            retryable = response.code in RETRYABLE
                        )
                    }
                }
            } catch (t: Throwable) {
                val err = formatError(t)
                Log.w(TAG, "transcribe $base failed: $err")
                if (index + 1 < urls.size) {
                    Log.w(TAG, "failing over to backup relay")
                    continue
                }
                return@withContext Outcome(error = err, retryable = true)
            }
        }
        Outcome(error = "Brak sieci", retryable = true)
    }

    private fun describe(code: Int, body: String): String {
        val message = runCatching {
            JSONObject(body).optString("error").ifBlank {
                JSONObject(body).optJSONObject("error")?.optString("message").orEmpty()
            }
        }.getOrNull()
        return when {
            !message.isNullOrBlank() -> message.take(120)
            code == 401 -> "Token relay odrzucony"
            code == 503 -> "Studio: brak logowania Codex"
            else -> "HTTP $code"
        }
    }
}
