package dev.voicecraft.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.TimeUnit

enum class RelayProbe {
    UNKNOWN,
    READY,
    AUTH_REQUIRED,
    UNREACHABLE
}

data class TailscalePeer(
    val name: String,
    val fqdn: String,
    val ip: String,
    val probe: RelayProbe = RelayProbe.UNKNOWN,
    val authMode: String? = null
)

data class DiscoveryResult(
    val vpnActive: Boolean,
    val selfIp: String?,
    val domain: String?,
    val peers: List<TailscalePeer>
)

/**
 * Discovers Tailscale peers from the active VPN interface routes and MagicDNS PTR,
 * then probes `/health` concurrently so reachable VoiceCraft relays sort first.
 */
object TailscaleDiscovery {

    private const val TAG = "VoiceCraft.Tailscale"
    private const val TAILSCALE_DNS_IP = "100.100.100.100"

    private val probeClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(700, TimeUnit.MILLISECONDS)
        .readTimeout(900, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(false)
        .build()

    private val relayClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(1200, TimeUnit.MILLISECONDS)
        .readTimeout(1500, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(false)
        .build()

    private data class CandidatePeer(
        val name: String,
        val fqdn: String,
        val ip: String
    )

    fun isTailscaleV4(addr: Inet4Address): Boolean {
        val b = addr.address
        val b0 = b[0].toInt() and 0xFF
        val b1 = b[1].toInt() and 0xFF
        return b0 == 100 && (b1 and 0xC0) == 64
    }

    @Suppress("DEPRECATION")
    suspend fun discover(
        context: Context,
        port: Int,
        token: String = Prefs.relayToken
    ): DiscoveryResult = withContext(Dispatchers.IO) {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return@withContext DiscoveryResult(false, null, null, emptyList())

        var vpnNetwork: Network? = null
        var vpnLp: LinkProperties? = null
        for (net in cm.allNetworks) {
            val caps = cm.getNetworkCapabilities(net) ?: continue
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
            val lp = cm.getLinkProperties(net) ?: continue
            val hasTsAddr = lp.linkAddresses.any { la ->
                val addr = la.address
                addr is Inet4Address && isTailscaleV4(addr)
            }
            val hasTsDns = lp.dnsServers.any { it.hostAddress == TAILSCALE_DNS_IP }
            if (hasTsAddr || hasTsDns) {
                vpnNetwork = net
                vpnLp = lp
                break
            }
        }

        if (vpnNetwork == null || vpnLp == null) {
            Log.i(TAG, "tailscale VPN not active")
            return@withContext DiscoveryResult(false, null, null, emptyList())
        }

        val selfIp = vpnLp.linkAddresses
            .mapNotNull { it.address as? Inet4Address }
            .firstOrNull { isTailscaleV4(it) }
            ?.hostAddress

        val dnsServer = vpnLp.dnsServers
            .firstOrNull { it.hostAddress == TAILSCALE_DNS_IP }
            ?: runCatching { InetAddress.getByName(TAILSCALE_DNS_IP) }.getOrNull()

        val domain = vpnLp.domains
            ?.split(',', ' ')
            ?.map { it.trim().trim('.') }
            ?.firstOrNull { it.endsWith(".ts.net") || it.isNotBlank() }

        val routePeerIps = vpnLp.routes
            .asSequence()
            .mapNotNull { route ->
                val dest = route.destination
                val addr = dest.address as? Inet4Address ?: return@mapNotNull null
                if (dest.prefixLength != 32 || !isTailscaleV4(addr)) return@mapNotNull null
                addr.hostAddress
            }
            .filter { ip -> ip != TAILSCALE_DNS_IP && ip != selfIp }
            .distinct()
            .toList()

        val seedUrls = listOf(
            Prefs.relayBaseUrl,
            Prefs.fallbackRelayUrl,
            "http://studio:$port",
            "http://rogo:$port"
        ).map { it.trimEnd('/') }.filter { it.isNotBlank() }.distinct()

        var source = "routes"
        var candidates: List<CandidatePeer> = emptyList()

        if (routePeerIps.isNotEmpty()) {
            candidates = coroutineScope {
                routePeerIps.map { ip ->
                    async {
                        val fqdn = resolvePtrName(ip, dnsServer, vpnNetwork)
                            ?: runCatching { InetAddress.getByName(ip).canonicalHostName }
                                .getOrNull()
                                ?.trimEnd('.')
                                ?.takeIf { it.isNotBlank() && it != ip }
                            ?: ip
                        val name = fqdn.substringBefore('.').ifBlank { ip }
                        CandidatePeer(name = name, fqdn = fqdn, ip = ip)
                    }
                }.awaitAll()
            }
        } else {
            val fromRelay = fetchPeersFromRelay(seedUrls, token, selfIp)
            if (fromRelay.isNotEmpty()) {
                source = "relay"
                candidates = fromRelay
            } else {
                source = "dns"
                candidates = resolveDefaultHosts(selfIp)
            }
        }

        val resolved = coroutineScope {
            candidates.map { candidate ->
                async {
                    val (probe, authMode) = probeHealth(candidate.ip, port)
                    TailscalePeer(
                        name = candidate.name,
                        fqdn = candidate.fqdn,
                        ip = candidate.ip,
                        probe = probe,
                        authMode = authMode
                    )
                }
            }.awaitAll()
        }.sortedWith(
            compareBy<TailscalePeer>(
                { probeOrder(it.probe) },
                { it.name.lowercase() },
                { it.ip }
            )
        )

        val readyCount = resolved.count { it.probe == RelayProbe.READY }
        Log.i(TAG, "discovered ${resolved.size} peers ($readyCount ready) source=$source port=$port")
        DiscoveryResult(
            vpnActive = true,
            selfIp = selfIp,
            domain = domain,
            peers = resolved
        )
    }

    private fun fetchPeersFromRelay(
        seedUrls: List<String>,
        token: String,
        selfIp: String?
    ): List<CandidatePeer> {
        val primary = Prefs.relayBaseUrl.trimEnd('/')
        val fallback = Prefs.fallbackRelayUrl.trimEnd('/')
        for (seed in seedUrls) {
            val builder = Request.Builder().url("$seed/v1/tailscale/peers").get()
            if (token.isNotBlank() && (seed == primary || seed == fallback)) {
                builder.addHeader("Authorization", "Bearer $token")
            }
            val parsed = runCatching {
                relayClient.newCall(builder.build()).execute().use { resp ->
                    if (!resp.isSuccessful) return@use emptyList()
                    val body = resp.body?.string().orEmpty()
                    val arr = JSONObject(body).optJSONArray("peers") ?: return@use emptyList()
                    val out = ArrayList<CandidatePeer>(arr.length())
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val ip = obj.optString("ip", "").trim()
                        if (ip.isBlank() || ip == selfIp) continue
                        val fqdn = obj.optString("fqdn", ip).trim().ifBlank { ip }
                        val name = obj.optString("name", fqdn.substringBefore('.')).trim().ifBlank { ip }
                        out += CandidatePeer(name = name, fqdn = fqdn, ip = ip)
                    }
                    out
                }
            }.getOrNull().orEmpty()
            if (parsed.isNotEmpty()) return parsed
        }
        return emptyList()
    }

    private fun resolveDefaultHosts(selfIp: String?): List<CandidatePeer> {
        val hosts = listOf(
            Prefs.relayHost,
            Prefs.fallbackHost,
            Prefs.DEFAULT_RELAY_HOST,
            Prefs.DEFAULT_FALLBACK_HOST
        )
            .map { it.trim().removePrefix("http://").removePrefix("https://").substringBefore('/').substringBefore(':') }
            .filter { it.isNotBlank() }
            .distinct()

        val seenIps = HashSet<String>()
        val out = mutableListOf<CandidatePeer>()
        for (host in hosts) {
            val addr = runCatching {
                InetAddress.getAllByName(host).firstOrNull { it is Inet4Address }
            }.getOrNull() as? Inet4Address ?: continue
            val ip = addr.hostAddress ?: continue
            if (ip == selfIp || !seenIps.add(ip)) continue
            val fqdn = addr.canonicalHostName?.trimEnd('.')?.takeIf { it.isNotBlank() } ?: host
            val name = host.substringBefore('.').ifBlank { fqdn.substringBefore('.') }
            out += CandidatePeer(name = name, fqdn = fqdn, ip = ip)
        }
        return out
    }

    private fun probeOrder(probe: RelayProbe): Int = when (probe) {
        RelayProbe.READY -> 0
        RelayProbe.AUTH_REQUIRED -> 1
        RelayProbe.UNKNOWN -> 2
        RelayProbe.UNREACHABLE -> 3
    }

    // Probes every peer in the tailnet, so it never carries the relay token. A relay that
    // needs the token answers 401 and shows up as AUTH_REQUIRED.
    private fun probeHealth(ip: String, port: Int): Pair<RelayProbe, String?> {
        val builder = Request.Builder()
            .url("http://$ip:$port/health")
            .get()
        return try {
            probeClient.newCall(builder.build()).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                when {
                    resp.isSuccessful -> {
                        val auth = runCatching { JSONObject(body).optString("auth", "") }
                            .getOrDefault("")
                            .takeIf { it.isNotBlank() }
                        RelayProbe.READY to auth
                    }
                    resp.code == 401 -> RelayProbe.AUTH_REQUIRED to null
                    else -> RelayProbe.UNREACHABLE to null
                }
            }
        } catch (_: Throwable) {
            RelayProbe.UNREACHABLE to null
        }
    }

    private fun resolvePtrName(ip: String, dnsServer: InetAddress?, vpnNetwork: Network): String? {
        val server = dnsServer ?: return null
        val query = buildPtrQuery(ip) ?: return null
        return runCatching {
            DatagramSocket().use { socket ->
                runCatching { vpnNetwork.bindSocket(socket) }
                socket.soTimeout = 1200
                socket.send(DatagramPacket(query, query.size, server, 53))
                val buf = ByteArray(1024)
                val reply = DatagramPacket(buf, buf.size)
                socket.receive(reply)
                parsePtrResponse(buf, reply.length)
            }
        }.getOrNull()
    }

    private fun buildPtrQuery(ip: String): ByteArray? {
        val parts = ip.split('.')
        if (parts.size != 4) return null
        val out = ByteArrayOutputStream(64)
        // Header: ID=0x5643 ("VC"), standard recursive query, 1 question.
        out.write(byteArrayOf(0x56, 0x43, 0x01, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00))
        val labels = parts.reversed() + listOf("in-addr", "arpa")
        for (label in labels) {
            val bytes = label.toByteArray(Charsets.US_ASCII)
            if (bytes.isEmpty() || bytes.size > 63) return null
            out.write(bytes.size)
            out.write(bytes)
        }
        out.write(0x00)
        // QTYPE = PTR (12), QCLASS = IN (1)
        out.write(byteArrayOf(0x00, 0x0C, 0x00, 0x01))
        return out.toByteArray()
    }

    private fun parsePtrResponse(buf: ByteArray, len: Int): String? {
        if (len < 12) return null
        val qdCount = u16(buf, 4)
        val anCount = u16(buf, 6)
        if (anCount == 0) return null

        var pos = 12
        for (i in 0 until qdCount) {
            pos = skipDnsName(buf, len, pos) ?: return null
            pos += 4
            if (pos > len) return null
        }

        for (i in 0 until anCount) {
            pos = skipDnsName(buf, len, pos) ?: return null
            if (pos + 10 > len) return null
            val rtype = u16(buf, pos)
            val rdlen = u16(buf, pos + 8)
            val rdataStart = pos + 10
            if (rdataStart + rdlen > len) return null
            if (rtype == 12) {
                val name = readDnsName(buf, len, rdataStart)?.trimEnd('.')
                if (!name.isNullOrBlank()) return name
            }
            pos = rdataStart + rdlen
        }
        return null
    }

    private fun u16(buf: ByteArray, off: Int): Int =
        ((buf[off].toInt() and 0xFF) shl 8) or (buf[off + 1].toInt() and 0xFF)

    private fun skipDnsName(buf: ByteArray, len: Int, start: Int): Int? {
        var pos = start
        var steps = 0
        while (pos < len && steps++ < 64) {
            val b = buf[pos].toInt() and 0xFF
            if (b == 0) return pos + 1
            if ((b and 0xC0) == 0xC0) {
                return if (pos + 2 <= len) pos + 2 else null
            }
            if (b > 63) return null
            pos += 1 + b
        }
        return null
    }

    private fun readDnsName(buf: ByteArray, len: Int, start: Int): String? {
        val labels = mutableListOf<String>()
        var pos = start
        var jumps = 0
        var steps = 0
        while (pos < len && steps++ < 128) {
            val b = buf[pos].toInt() and 0xFF
            if (b == 0) break
            if ((b and 0xC0) == 0xC0) {
                if (pos + 1 >= len || ++jumps > 16) return null
                pos = ((b and 0x3F) shl 8) or (buf[pos + 1].toInt() and 0xFF)
                continue
            }
            if (b > 63 || pos + 1 + b > len) return null
            labels += String(buf, pos + 1, b, Charsets.US_ASCII)
            pos += 1 + b
        }
        return if (labels.isEmpty()) null else labels.joinToString(".")
    }
}
