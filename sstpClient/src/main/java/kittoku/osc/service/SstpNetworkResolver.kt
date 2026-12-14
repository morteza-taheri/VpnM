package kittoku.osc.service

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URL
import java.net.URLEncoder
import kotlin.coroutines.coroutineContext

internal fun parseSstpDnsJson(json: String): String? {
    val status = Regex("\"Status\"\\s*:\\s*(\\d+)")
        .find(json)?.groupValues?.get(1)?.toIntOrNull()
    if (status != null && status != 0) return null
    val answerStart = json.indexOf("\"Answer\"")
    if (answerStart < 0) return null
    val arrayStart = json.indexOf('[', answerStart)
    val arrayEnd = if (arrayStart >= 0) json.indexOf(']', arrayStart) else -1
    if (arrayStart < 0 || arrayEnd < 0) return null
    val array = json.substring(arrayStart + 1, arrayEnd)
    for (entry in array.split("},")) {
        val type = Regex("\"type\"\\s*:\\s*(\\d+)")
            .find(entry)?.groupValues?.get(1)?.toIntOrNull()
        if (type != 1) continue
        val value = Regex("\"data\"\\s*:\\s*\"([^\"]+)\"")
            .find(entry)?.groupValues?.get(1) ?: continue
        val address = parseSstpIpv4(value) ?: continue
        if (isGlobalSstpIpv4(address)) return address.hostAddress
    }
    return null
}

internal fun parseSstpIpv4(value: String): Inet4Address? {
    val parts = value.split('.')
    if (parts.size != 4 || parts.any { it.isEmpty() || it.length > 3 || it.any { c -> c !in '0'..'9' } }) return null
    val octets = parts.map { it.toIntOrNull()?.takeIf { n -> n in 0..255 } ?: return null }
    return InetAddress.getByAddress(octets.map(Int::toByte).toByteArray()) as Inet4Address
}

internal fun isSstpIpLiteral(value: String): Boolean {
    if (parseSstpIpv4(value) != null) return true
    return value.contains(':') &&
        runCatching { InetAddress.getByName(value) is Inet6Address }.getOrDefault(false)
}

internal fun isGlobalSstpIpv4(address: InetAddress): Boolean {
    if (address !is Inet4Address || address.isAnyLocalAddress ||
        address.isLoopbackAddress || address.isLinkLocalAddress ||
        address.isSiteLocalAddress || address.isMulticastAddress
    ) return false
    val b = address.address.map { it.toInt() and 0xff }
    val a = b[0]
    return when {
        a == 0 || a == 10 || a == 127 || a >= 224 -> false
        a == 100 && b[1] in 64..127 -> false
        a == 169 && b[1] == 254 -> false
        a == 172 && b[1] in 16..31 -> false
        a == 192 && b[1] == 168 -> false
        a == 192 && b[1] == 0 -> false
        a == 198 && b[1] in 18..19 -> false
        a == 198 && b[1] == 51 && b[2] == 100 -> false
        a == 203 && b[1] == 0 && b[2] == 113 -> false
        else -> true
    }
}

/**
 * Resolves an SSTP dial address only through an explicitly selected, non-VPN
 * Android Network. The returned IP is a transport target; TLS identity remains
 * the configured hostname.
 *
 * This class intentionally has no process-default DNS/HTTP fallback: if a
 * physical network cannot be selected, resolution fails closed and the caller
 * must not silently fall back to the process-default network.
 */
internal data class SstpResolvedEndpoint(val address: String, val network: Network)

internal class SstpNetworkResolver(context: Context) {
    private val connectivity = context.applicationContext
        .getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private val endpoints = listOf(
        "https://1.1.1.1/dns-query",
        "https://dns.google/resolve",
    )

    suspend fun resolve(hostname: String): SstpResolvedEndpoint? {
        val network = selectUnderlyingNetwork() ?: return null
        return resolve(hostname, network)
    }

    /** Resolve only on the caller-selected network; never switch implicitly. */
    suspend fun resolve(hostname: String, network: Network): SstpResolvedEndpoint? = withContext(Dispatchers.IO) {
        val host = hostname.trim()
        if (host.isEmpty() || isIpLiteral(host)) return@withContext null
        coroutineContext.ensureActive()

        val system = runCatching {
            network.getAllByName(host).firstOrNull(::isGlobalSstpIpv4)?.hostAddress
        }.getOrNull()
        if (system != null) return@withContext SstpResolvedEndpoint(system, network)

        for (endpoint in endpoints) {
            coroutineContext.ensureActive()
            val encoded = URLEncoder.encode(host, Charsets.UTF_8.name())
            val body = networkGet(network, "$endpoint?name=$encoded&type=A") ?: continue
            parseSstpDnsJson(body)?.let { return@withContext SstpResolvedEndpoint(it, network) }
        }
        null
    }

    /** Re-check immediately before publishing a bootstrap result to the service. */
    fun isEligibleNetwork(network: Network): Boolean {
        if (connectivity.allNetworks.none { it == network }) return false
        val caps = connectivity.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
    }

    fun selectUnderlyingNetwork(): Network? {
        val candidates = connectivity.allNetworks.mapNotNull { network ->
            val caps = connectivity.getNetworkCapabilities(network) ?: return@mapNotNull null
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
                !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            ) return@mapNotNull null
            network
        }
        val active = connectivity.activeNetwork
        return candidates.firstOrNull { it == active } ?: candidates.firstOrNull()
    }

    private suspend fun networkGet(network: Network, address: String): String? {
        var connection: HttpURLConnection? = null
        return try {
            connection = (network.openConnection(URL(address)) as HttpURLConnection).apply {
                connectTimeout = 4_000
                readTimeout = 4_000
                requestMethod = "GET"
                instanceFollowRedirects = false
                setRequestProperty("Accept", "application/dns-json")
            }
            coroutineContext[Job]?.invokeOnCompletion { cause ->
                if (cause is CancellationException) runCatching { connection?.disconnect() }
            }
            if (connection.responseCode !in 200..299) return null
            BufferedInputStream(connection.inputStream).use { input ->
                val bytes = ByteArray(16 * 1024)
                var count = 0
                while (count < bytes.size) {
                    coroutineContext.ensureActive()
                    val read = input.read(bytes, count, bytes.size - count)
                    if (read < 0) break
                    if (read > 0) count += read
                }
                if (count == bytes.size && input.read() >= 0) return null
                String(bytes, 0, count, Charsets.UTF_8)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        } finally {
            runCatching { connection?.disconnect() }
        }
    }

    private fun isIpLiteral(value: String): Boolean {
        return isSstpIpLiteral(value)
    }
}
