package dev.voicecraft.app

import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

internal enum class VpnState { OFF, TAILSCALE, OTHER }

internal suspend fun recoverUnsentRecording(
    first: RelayApi.Outcome,
    before: VpnState,
    now: VpnState,
    onConnecting: () -> Unit,
    connect: () -> Boolean,
    retryWhenReady: suspend () -> RelayApi.Outcome?
): RelayApi.Outcome {
    if (!first.canRetryRecording) return first
    if (now == VpnState.OTHER) return first.copy(error = "Aktywny jest inny VPN. Połącz Tailscale.")
    if (before == VpnState.TAILSCALE && now == VpnState.TAILSCALE) {
        return first.copy(error = "Tailscale jest połączony. Sprawdź adres i dostępność relaya.")
    }
    if (now == VpnState.OFF && !connect()) {
        return first.copy(error = "Nie można uruchomić Tailscale. Otwórz aplikację Tailscale.")
    }
    onConnecting()
    return retryWhenReady() ?: first.copy(error = "Relay nadal jest niedostępny. Sprawdź Tailscale.")
}

internal object TailscaleRecovery {
    private const val PACKAGE = "com.tailscale.ipn"
    private const val ACTION = "$PACKAGE.CONNECT_VPN"
    private const val DNS = "100.100.100.100"
    private const val WAIT_MS = 25_000L

    data class Vpn(val state: VpnState, val network: Network? = null)
    data class Route(val base: String, val client: OkHttpClient)

    @Suppress("DEPRECATION")
    fun vpn(context: Context): Vpn {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        var foundVpn = false
        for (network in manager.allNetworks) {
            val caps = manager.getNetworkCapabilities(network) ?: continue
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
            foundVpn = true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && caps.ownerUid >= 0) {
                val owner = try {
                    context.packageManager.getApplicationInfo(PACKAGE, 0).uid
                } catch (_: PackageManager.NameNotFoundException) {
                    continue
                }
                if (caps.ownerUid == owner) return Vpn(VpnState.TAILSCALE, network)
                continue
            }
            // Android can redact the owner UID. A shared IPv4 CGNAT address by
            // itself is not evidence that Tailscale owns this VPN.
            val link = manager.getLinkProperties(network) ?: continue
            if (link.dnsServers.any { it.hostAddress == DNS } ||
                link.domains.orEmpty().split(',', ' ').any { it.trimEnd('.').endsWith(".ts.net") } ||
                link.linkAddresses.any { it.address.address.size == 16 && isPeerAddress(it.address) }
            ) return Vpn(VpnState.TAILSCALE, network)
        }
        return Vpn(if (foundVpn) VpnState.OTHER else VpnState.OFF)
    }

    private fun isPeerAddress(address: InetAddress): Boolean {
        val b = address.address
        return when (b.size) {
            4 -> b[0] == 100.toByte() && (b[1].toInt() and 0xc0) == 0x40
            16 -> b[0] == 0xfd.toByte() && b[1] == 0x7a.toByte() &&
                b[2] == 0x11.toByte() && b[3] == 0x5c.toByte() &&
                b[4] == 0xa1.toByte() && b[5] == 0xe0.toByte()
            else -> false
        }
    }

    fun isTailnetRelay(base: String): Boolean {
        val host = base.toHttpUrlOrNull()?.host?.trimEnd('.') ?: return false
        return isKnownTailnetRelay(base) ||
            (host != "localhost" && host.matches(Regex("[a-z0-9-]*[a-z][a-z0-9-]*")))
    }

    fun isKnownTailnetRelay(base: String): Boolean {
        val host = base.toHttpUrlOrNull()?.host?.trimEnd('.') ?: return false
        if (host == Prefs.DEFAULT_RELAY_HOST || host == Prefs.DEFAULT_FALLBACK_HOST || host.endsWith(".ts.net")) return true
        // Parse only numeric literals here. Never do a DNS lookup on the UI thread.
        return (host.contains(':') || host.matches(Regex("[0-9]+(\\.[0-9]+){3}"))) &&
            runCatching { isPeerAddress(InetAddress.getByName(host)) }.getOrDefault(false)
    }

    fun connect(context: Context): Boolean {
        val activity = Intent(ACTION)
            .setComponent(ComponentName(PACKAGE, "$PACKAGE.AutomationActivity"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            context.startActivity(activity)
            return true
        } catch (_: ActivityNotFoundException) {
            // Older clients expose the same action via a broadcast receiver only.
        } catch (_: SecurityException) {
            // The installed receiver may still be available.
        }
        val broadcast = Intent(ACTION)
            .setComponent(ComponentName(PACKAGE, "$PACKAGE.IPNReceiver"))
            .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
        return try {
            @Suppress("DEPRECATION")
            if (context.packageManager.queryBroadcastReceivers(broadcast, 0).isEmpty()) return false
            context.sendBroadcast(broadcast)
            true
        } catch (_: SecurityException) {
            false
        }
    }

    suspend fun awaitRelay(
        context: Context,
        urls: List<String>,
        hasToken: Boolean,
        client: OkHttpClient
    ): Route? = withContext(Dispatchers.IO) {
        withTimeoutOrNull(WAIT_MS) {
            var ready: Route? = null
            while (ready == null) {
                val vpn = vpn(context)
                if (vpn.state == VpnState.OTHER) break
                val network = vpn.network
                if (network != null) {
                    val scoped = transport(client, network)
                    for (base in urls) {
                        currentCoroutineContext().ensureActive()
                        if (isReady(scoped, base, hasToken)) {
                            ready = Route(base, scoped)
                            break
                        }
                    }
                }
                if (ready == null) delay(700)
            }
            ready
        }
    }

    // Resolve short names on the VPN and restrict addresses even if a LAN search suffix
    // returns an answer. Keep the readiness probe and upload on the same Android Network.
    fun transport(client: OkHttpClient, network: Network): OkHttpClient = client.newBuilder()
        .socketFactory(network.socketFactory)
        .dns(object : okhttp3.Dns {
            override fun lookup(hostname: String): List<InetAddress> =
                network.getAllByName(hostname).filter(::isPeerAddress).ifEmpty {
                    throw UnknownHostException("Not a Tailscale peer")
                }
        })
        .proxy(Proxy.NO_PROXY)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    private suspend fun isReady(client: OkHttpClient, base: String, hasToken: Boolean): Boolean =
        suspendCancellableCoroutine { result ->
            val call = client.newCall(Request.Builder().url("$base/health").build())
            call.timeout().timeout(1500, TimeUnit.MILLISECONDS)
            result.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = result.resume(false)

                override fun onResponse(call: Call, response: Response) {
                    val ready = response.use {
                        // Token-only relays protect /health too. The probe never sends the token.
                        when {
                            it.code == 401 -> hasToken
                            !it.isSuccessful -> false
                            else -> try {
                                val health = JSONObject(it.peekBody(4096).string())
                                health.optBoolean("ok") && health.has("dry_run") && health.has("version")
                            } catch (_: IOException) {
                                false
                            } catch (_: org.json.JSONException) {
                                false
                            }
                        }
                    }
                    result.resume(ready)
                }
            })
        }
}
