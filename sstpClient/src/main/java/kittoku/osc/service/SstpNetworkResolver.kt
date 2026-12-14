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
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.contentOrNull
import java.io.BufferedInputStream
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URL
import java.net.URLEncoder
import kotlin.coroutines.coroutineContext

internal fun parseSstpDnsJson(json: String): String? = runCatching {
    val root = kotlinx.serialization.json.Json.parseToJsonElement(json).jsonObject
    val statusPrimitive = root["Status"]?.jsonPrimitive ?: return@runCatching null
    if (statusPrimitive.isString || statusPrimitive.intOrNull != 0) return@runCatching null

    val answers = root["Answer"]?.jsonArray ?: return@runCatching null
    answers.firstNotNullOfOrNull { element ->
        val record = element.jsonObject
        val typePrimitive = record["type"]?.jsonPrimitive
        if (typePrimitive?.isString == true || typePrimitive?.intOrNull != 1) {
            null
        } else {
            val value = record["data"]?.jsonPrimitive?.contentOrNull
            val address = value?.let(::parseSstpIpv4)
            address?.takeIf(::isGlobalSstpIpv4)?.hostAddress
        }
    }
}.getOrNull()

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
        // IANA protocol assignments (192.0.0.0/24) and documentation (192.0.2.0/24); do not reject the entire 192.0.0.0/16.
        a == 192 && b[1] == 0 && (b[2] == 0 || b[2] == 2) -> false
        // Deprecated 6to4 relay anycast block (RFC 7526).
        a == 192 && b[1] == 88 && b[2] == 99 -> false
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
internal fun remainingSstpDohTimeoutMillis(deadlineNanos: Long, nowNanos: Long): Int {
    val remainingNanos = deadlineNanos - nowNanos
    if (remainingNanos <= 0L) {
        throw java.net.SocketTimeoutException("SSTP DoH request exceeded its absolute deadline")
    }
    return ((remainingNanos - 1L) / 1_000_000L + 1L)
        .coerceAtMost(DOH_IO_TIMEOUT_MS.toLong()).toInt()
}

private const val DOH_IO_TIMEOUT_MS = 4_000
private const val DOH_REQUEST_DEADLINE_MS = 8_000L
private const val MAX_DOH_RESPONSE_BYTES = 16 * 1024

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
        val deadlineNanos = System.nanoTime() + DOH_REQUEST_DEADLINE_MS * 1_000_000L

        fun remainingTimeoutMillis(): Int = remainingSstpDohTimeoutMillis(deadlineNanos, System.nanoTime())

        return try {
            val activeConnection = (network.openConnection(URL(address)) as HttpURLConnection).apply {
                connectTimeout = DOH_IO_TIMEOUT_MS
                readTimeout = remainingTimeoutMillis()
                requestMethod = "GET"
                instanceFollowRedirects = false
                setRequestProperty("Accept", "application/dns-json")
            }
            connection = activeConnection
            coroutineContext[Job]?.invokeOnCompletion { cause ->
                if (cause is CancellationException) runCatching { activeConnection.disconnect() }
            }
            activeConnection.readTimeout = remainingTimeoutMillis()
            if (activeConnection.responseCode !in 200..299) return null
            BufferedInputStream(activeConnection.inputStream).use { input ->
                val bytes = ByteArray(MAX_DOH_RESPONSE_BYTES)
                var count = 0
                while (count < bytes.size) {
                    coroutineContext.ensureActive()
                    activeConnection.readTimeout = remainingTimeoutMillis()
                    val read = input.read(bytes, count, bytes.size - count)
                    if (read < 0) break
                    if (read > 0) count += read
                }
                if (count == bytes.size) {
                    activeConnection.readTimeout = remainingTimeoutMillis()
                    if (input.read() >= 0) return null
                }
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
