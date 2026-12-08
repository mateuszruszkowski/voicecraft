package dev.voicecraft.app

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import org.json.JSONObject
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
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
        val retryable: Boolean = false,
        val canRetryRecording: Boolean = false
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

    suspend fun transcribeWithRecovery(
        context: Context,
        audio: CapturedAudio,
        onConnecting: () -> Unit
    ): Outcome {
        val urls = candidateUrls()
        val token = Prefs.relayToken
        val vpnBefore = TailscaleRecovery.vpn(context)
        val tailnetUrls = urls.filter(TailscaleRecovery::isTailnetRelay)
        if (urls.isEmpty()) return Outcome(error = "Brak adresu relay")
        // A MagicDNS short name can also resolve on a LAN. Only contact known
        // tailnet hosts on their VPN, even if a custom LAN backup is configured.
        val scoped = vpnBefore.network?.let { TailscaleRecovery.transport(client, it) }
        val reachable = urls.filter { scoped != null || !TailscaleRecovery.isKnownTailnetRelay(it) }
        val first = if (reachable.isEmpty()) {
            Outcome(error = "Brak połączenia z Tailscale", retryable = true, canRetryRecording = true)
        } else {
            upload(audio, reachable, token) { base ->
                if (scoped != null && TailscaleRecovery.isKnownTailnetRelay(base)) scoped else client
            }
        }
        if (!first.canRetryRecording || tailnetUrls.isEmpty()) return first

        return recoverUnsentRecording(
            first, vpnBefore.state, TailscaleRecovery.vpn(context).state, onConnecting,
            connect = { TailscaleRecovery.connect(context) },
            retryWhenReady = {
                val route = TailscaleRecovery.awaitRelay(context, tailnetUrls, token.isNotBlank(), client)
                route?.let { upload(audio, listOf(it.base), token) { _ -> it.client } }
            }
        )
    }

    private suspend fun upload(
        audio: CapturedAudio,
        urls: List<String>,
        token: String,
        transport: (String) -> OkHttpClient
    ): Outcome = withContext(Dispatchers.IO) {
        var allUnsent = true
        for ((index, base) in urls.withIndex()) {
            currentCoroutineContext().ensureActive()
            val form = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart(
                    "file",
                    audio.fileName,
                    audio.bytes.toRequestBody(audio.mimeType.toMediaType())
                )
                .build()

            // Prevent transparent replay after a lost response. An upload can be retried
            // automatically only while none of its multipart body has been written.
            var bodyStarted = false
            val uploadBody = object : RequestBody() {
                override fun contentType() = form.contentType()
                override fun contentLength() = form.contentLength()
                override fun isOneShot() = true
                override fun writeTo(sink: BufferedSink) {
                    bodyStarted = true
                    form.writeTo(sink)
                }
            }

            val builder = Request.Builder()
                .url("$base/v1/audio/transcriptions")
                .post(uploadBody)
            if (token.isNotBlank()) {
                builder.addHeader("Authorization", "Bearer $token")
            }
            val request = builder.build()

            try {
                transport(base).newCall(request).execute().use { response ->
                    allUnsent = false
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
            } catch (t: IOException) {
                val err = formatError(t)
                Log.w(TAG, "transcribe $base failed: $err")
                val unsent = !bodyStarted && isConnectFailure(t)
                allUnsent = allUnsent && unsent
                if (unsent && index + 1 < urls.size) {
                    Log.w(TAG, "failing over to backup relay")
                    continue
                }
                return@withContext Outcome(
                    error = if (allUnsent) "Nie można połączyć się z relayem" else err,
                    retryable = true, canRetryRecording = allUnsent
                )
            }
        }
        Outcome(error = "Brak sieci", retryable = true)
    }

    internal fun isConnectFailure(error: IOException): Boolean =
        error is UnknownHostException || error is ConnectException ||
            error is NoRouteToHostException || error is SocketTimeoutException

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
