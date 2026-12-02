package dev.voicecraft.app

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
 * Talks to the Studio VoiceCraft relay over Tailscale.
 * Studio holds the Codex session; the phone never sees ChatGPT tokens.
 */
object RelayApi {

    data class Outcome(
        val text: String? = null,
        val error: String? = null,
        val retryable: Boolean = false
    )

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(45, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    fun warmup() {
        val base = Prefs.relayBaseUrl.trimEnd('/')
        if (base.isBlank()) return
        Thread {
            runCatching {
                val req = Request.Builder().url("$base/health").get().build()
                client.newCall(req).execute().close()
            }
        }.apply { isDaemon = true }.start()
    }

    suspend fun ping(): Outcome = withContext(Dispatchers.IO) {
        val base = Prefs.relayBaseUrl.trimEnd('/')
        if (base.isBlank()) return@withContext Outcome(error = "Brak adresu Studio")
        val token = Prefs.relayToken
        if (token.isBlank()) return@withContext Outcome(error = "Brak tokenu relay")
        val request = Request.Builder()
            .url("$base/health")
            .addHeader("Authorization", "Bearer $token")
            .get()
            .build()
        try {
            client.newCall(request).execute().use { response ->
                if (response.isSuccessful) {
                    Outcome(text = "ok")
                } else {
                    Outcome(error = "HTTP ${response.code}")
                }
            }
        } catch (t: Throwable) {
            Outcome(error = t.message ?: "Brak sieci Tailscale")
        }
    }

    suspend fun transcribe(audio: CapturedAudio): Outcome = withContext(Dispatchers.IO) {
        val base = Prefs.relayBaseUrl.trimEnd('/')
        if (base.isBlank()) return@withContext Outcome(error = "Brak adresu Studio")
        val token = Prefs.relayToken
        if (token.isBlank()) return@withContext Outcome(error = "Brak tokenu relay")

        val form = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart(
                "file",
                audio.fileName,
                audio.bytes.toRequestBody(audio.mimeType.toMediaType())
            )

        val request = Request.Builder()
            .url("$base/v1/audio/transcriptions")
            .addHeader("Authorization", "Bearer $token")
            .post(form.build())
            .build()

        try {
            client.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (response.isSuccessful) {
                    val text = runCatching { JSONObject(body).optString("text", "") }
                        .getOrDefault("")
                        .trim()
                    if (text.isEmpty()) {
                        Outcome(error = "Nic nie rozpoznano", retryable = false)
                    } else {
                        Outcome(text = text)
                    }
                } else {
                    Outcome(
                        error = describe(response.code, body),
                        retryable = response.code in RETRYABLE
                    )
                }
            }
        } catch (t: Throwable) {
            Outcome(error = t.message ?: "Brak sieci", retryable = true)
        }
    }

    private val RETRYABLE = setOf(401, 408, 429, 500, 502, 503, 504)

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
